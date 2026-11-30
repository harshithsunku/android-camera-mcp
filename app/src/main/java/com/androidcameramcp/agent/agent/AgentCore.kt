package com.androidcameramcp.agent.agent

import android.content.Context
import android.provider.Settings
import android.util.Log
import com.androidcameramcp.agent.camera.CameraController
import com.androidcameramcp.agent.camera.CameraOpException
import com.androidcameramcp.agent.transport.TcpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONException
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * High-level agent: registration, heartbeat, serialized command dispatch.
 *
 * Camera operations are serialized via [cameraMutex]. [scope] must run on the
 * main thread (CameraX binding requirement); network I/O is moved to IO
 * threads inside [TcpClient].
 */
class AgentCore(
    private val context: Context,
    private val scope: CoroutineScope,
    private val camera: CameraController,
    private val onStatus: (String) -> Unit,
) {
    private val tag = "AgentCore"
    private val cameraMutex = Mutex()
    private val captureBusy = AtomicBoolean(false)

    val deviceId: String by lazy {
        val androidId = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID,
        ) ?: UUID.randomUUID().toString()
        "android-$androidId"
    }

    private val appVersion: String by lazy {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.0.0"
        } catch (_: Exception) {
            "0.0.0"
        }
    }

    private var tcp: TcpClient? = null
    private var heartbeatJob: Job? = null

    fun start(host: String, port: Int) {
        val client = TcpClient(
            scope = scope,
            onControlMessage = { msg -> scope.launch { handleControl(msg) } },
            onConnectionState = { state, detail ->
                scope.launch { onConnectionState(state, detail) }
            },
        )
        tcp = client
        client.connect(host, port)
    }

    fun stop() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        tcp?.disconnect()
        tcp = null
    }

    private fun onConnectionState(state: TcpClient.State, detail: String?) {
        onStatus("${state.name}${detail?.let { ": $it" } ?: ""}")
        when (state) {
            TcpClient.State.CONNECTED -> scope.launch { register() }
            TcpClient.State.DISCONNECTED -> {
                heartbeatJob?.cancel()
                heartbeatJob = null
            }
            else -> Unit
        }
    }

    private suspend fun register() {
        val msg = JSONObject().apply {
            put("type", "register")
            put("protocol_version", 1)
            put("device_id", deviceId)
            put("device_name", android.os.Build.MODEL ?: "Android Camera")
            put("app_version", appVersion)
            put("platform", "android")
            put("capabilities", camera.capabilities())
        }
        try {
            tcp?.sendJson(msg)
            startHeartbeat()
        } catch (e: Exception) {
            Log.e(tag, "Register failed", e)
            onStatus("Register failed: ${e.message}")
        }
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(HEARTBEAT_INTERVAL_MS)
                try {
                    tcp?.sendJson(
                        JSONObject().apply {
                            put("type", "heartbeat")
                            put("device_id", deviceId)
                            put("timestamp_ms", System.currentTimeMillis())
                        }
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(tag, "Heartbeat failed: ${e.message}")
                }
            }
        }
    }

    private suspend fun sendCapabilities() {
        try {
            tcp?.sendJson(
                JSONObject().apply {
                    put("type", "capabilities")
                    put("device_id", deviceId)
                    put("camera_id", camera.activeCameraId ?: JSONObject.NULL)
                    put("capabilities", camera.capabilities())
                }
            )
        } catch (e: Exception) {
            Log.w(tag, "Capabilities update failed: ${e.message}")
        }
    }

    private suspend fun handleControl(msg: JSONObject) {
        when (msg.optString("type")) {
            "command" -> handleCommand(msg)
            "response" -> {
                if (msg.optString("request_id") == "register" && msg.optBoolean("success")) {
                    tcp?.markRegistered()
                    onStatus("REGISTERED as $deviceId")
                }
            }
            "heartbeat_ack" -> Unit // liveness only; any received frame resets the read timeout
            else -> Log.d(tag, "Unhandled: $msg")
        }
    }

    private suspend fun handleCommand(msg: JSONObject) {
        val requestId = msg.optString("request_id")
        val action = msg.optString("action")
        val params = msg.optJSONObject("params") ?: JSONObject()
        Log.i(tag, "Command $action id=$requestId params=$params")

        try {
            when (action) {
                "get_status" -> replySuccess(requestId, JSONObject().apply {
                    put("state", if (captureBusy.get()) "capturing" else "idle")
                    put("device_id", deviceId)
                    put("camera_id", camera.activeCameraId ?: JSONObject.NULL)
                })
                "capture" -> doCapture(requestId, params)
                "set_zoom" -> {
                    if (!params.has("zoom_ratio")) throw invalid("zoom_ratio is required")
                    val ratio = params.getDouble("zoom_ratio").toFloat()
                    val applied = withCamera { camera.setZoom(ratio) }
                    replySuccess(requestId, JSONObject().put("zoom_ratio", applied.toDouble()))
                }
                "set_torch" -> {
                    val enabled = params.optBoolean("enabled", false)
                    withCamera { camera.setTorch(enabled) }
                    replySuccess(requestId, JSONObject().put("enabled", enabled))
                }
                "set_flash" -> {
                    val mode = params.optString("mode", "off")
                    withCamera { camera.setFlashMode(mode) }
                    replySuccess(requestId, JSONObject().put("mode", mode))
                }
                "set_focus" -> {
                    val mode = params.optString("mode", "continuous")
                    val distance = if (params.has("distance")) params.getDouble("distance").toFloat() else null
                    val data = withCamera { camera.setFocus(mode, distance) }
                    replySuccess(requestId, data)
                }
                "set_exposure" -> {
                    val steps = params.optInt("exposure_compensation", 0)
                    val applied = withCamera { camera.setExposure(steps) }
                    replySuccess(requestId, JSONObject().put("exposure_compensation", applied))
                }
                "select_camera" -> {
                    val camId = params.optString("camera_id", "")
                    if (camId.isEmpty()) throw invalid("camera_id is required")
                    withCamera { camera.selectCamera(camId) }
                    sendCapabilities()
                    replySuccess(requestId, JSONObject().apply {
                        put("camera_id", camera.activeCameraId)
                        put("capabilities", camera.capabilities())
                    })
                }
                else -> replyError(requestId, "UNKNOWN_ACTION", "Unknown action: $action")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: CameraOpException) {
            replyError(requestId, e.code, e.message ?: e.code)
        } catch (e: JSONException) {
            replyError(requestId, "INVALID_ARGUMENT", e.message ?: "bad params")
        } catch (e: Exception) {
            Log.e(tag, "Command failed", e)
            replyError(requestId, "INTERNAL_ERROR", e.message ?: e.javaClass.simpleName)
        }
    }

    private suspend fun <T> withCamera(block: suspend () -> T): T = cameraMutex.withLock {
        camera.ensureStarted()
        block()
    }

    private suspend fun doCapture(requestId: String, params: JSONObject) {
        if (!captureBusy.compareAndSet(false, true)) {
            replyError(requestId, "CAMERA_BUSY", "Camera is currently processing another request")
            return
        }
        try {
            val quality = params.optInt("quality", 90).coerceIn(1, 100)
            val maxDim = optPositiveInt(params, "max_dimension")
            val maxW = listOfNotNull(optPositiveInt(params, "width"), maxDim).minOrNull()
            val maxH = listOfNotNull(optPositiveInt(params, "height"), maxDim).minOrNull()
            val wantedCamera = params.optString("camera_id", "")

            var cameraChanged = false
            val result = withCamera {
                if (wantedCamera.isNotEmpty() && wantedCamera != camera.activeCameraId) {
                    camera.selectCamera(wantedCamera)
                    cameraChanged = true
                }
                if (params.has("zoom_ratio")) camera.setZoom(params.getDouble("zoom_ratio").toFloat())
                if (params.has("torch")) camera.setTorch(params.getBoolean("torch"))
                if (params.has("flash_mode")) camera.setFlashMode(params.getString("flash_mode"))
                if (params.has("focus_mode")) camera.setFocus(params.getString("focus_mode"), null)
                if (params.has("exposure_compensation")) {
                    camera.setExposure(params.getInt("exposure_compensation"))
                }
                camera.capture(quality, maxW, maxH)
            }
            if (cameraChanged) sendCapabilities()

            val meta = JSONObject().apply {
                put("mime_type", "image/jpeg")
                put("width", result.width)
                put("height", result.height)
                put("camera_id", result.cameraId ?: JSONObject.NULL)
                put("payload_follows", true)
            }
            try {
                val client = tcp
                if (client != null) {
                    client.sendJsonThenJpeg(responseJson(requestId, meta), result.jpeg)
                } else {
                    Log.w(tag, "Capture done but not connected")
                }
            } catch (e: Exception) {
                Log.e(tag, "Failed to send JPEG", e)
            }
        } finally {
            captureBusy.set(false)
        }
    }

    private fun optPositiveInt(params: JSONObject, key: String): Int? {
        if (!params.has(key) || params.isNull(key)) return null
        val v = params.getInt(key)
        if (v <= 0) throw invalid("$key must be positive")
        return v
    }

    private fun invalid(message: String) = CameraOpException("INVALID_ARGUMENT", message)

    private fun responseJson(requestId: String, data: JSONObject) = JSONObject().apply {
        put("type", "response")
        put("request_id", requestId)
        put("success", true)
        put("data", data)
    }

    private suspend fun replySuccess(requestId: String, data: JSONObject) {
        try {
            tcp?.sendJson(responseJson(requestId, data))
        } catch (e: Exception) {
            Log.e(tag, "Reply send failed", e)
        }
    }

    private suspend fun replyError(requestId: String, code: String, message: String) {
        val resp = JSONObject().apply {
            put("type", "response")
            put("request_id", requestId)
            put("success", false)
            put("error", JSONObject().apply {
                put("code", code)
                put("message", message)
            })
        }
        try {
            tcp?.sendJson(resp)
        } catch (e: Exception) {
            Log.e(tag, "Error reply send failed", e)
        }
    }

    /** Capture for the on-phone "Test Capture" button. */
    suspend fun localCapture(): CameraController.CaptureResult =
        withCamera { camera.capture(95, LOCAL_PREVIEW_MAX, LOCAL_PREVIEW_MAX) }

    companion object {
        private const val HEARTBEAT_INTERVAL_MS = 10_000L
        const val LOCAL_PREVIEW_MAX = 1600
    }
}
