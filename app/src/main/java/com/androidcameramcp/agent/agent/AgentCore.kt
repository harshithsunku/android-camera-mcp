package com.androidcameramcp.agent.agent

import android.content.Context
import android.provider.Settings
import android.util.Log
import androidx.lifecycle.LifecycleOwner
import com.androidcameramcp.agent.camera.CameraController
import com.androidcameramcp.agent.transport.TcpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * High-level agent: registration, heartbeat, serialized command dispatch.
 *
 * Camera operations are strictly serialized via [cameraMutex] so concurrent
 * MCP requests cannot crash or deadlock the CameraX session.
 */
class AgentCore(
    private val context: Context,
    private val scope: CoroutineScope,
    private val camera: CameraController,
    private val lifecycleOwner: LifecycleOwner,
    private val onStatus: (String) -> Unit,
) {
    private val tag = "AgentCore"
    private val cameraMutex = Mutex()
    private val busy = AtomicBoolean(false)

    val deviceId: String by lazy {
        val androidId = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID
        ) ?: UUID.randomUUID().toString()
        "android-$androidId"
    }

    private var tcp: TcpClient? = null
    private var heartbeatJob: Job? = null
    private var capabilities: JSONObject = JSONObject()

    fun start(host: String, port: Int) {
        capabilities = camera.discoverCapabilities()
        tcp = TcpClient(
            scope = scope,
            onControlMessage = { msg -> scope.launch { handleControl(msg) } },
            onConnectionState = { state, detail ->
                onStatus("${state.name}${detail?.let { ": $it" } ?: ""}")
                if (state == TcpClient.State.CONNECTED) {
                    scope.launch { register() }
                }
            },
        )
        tcp?.connect(host, port)
    }

    fun stop() {
        heartbeatJob?.cancel()
        tcp?.disconnect()
        tcp = null
        scope.launch {
            cameraMutex.withLock {
                camera.unbind()
            }
        }
    }

    private suspend fun register() {
        val msg = JSONObject().apply {
            put("type", "register")
            put("protocol_version", 1)
            put("device_id", deviceId)
            put("device_name", android.os.Build.MODEL ?: "Android Camera")
            put("app_version", "0.1.0")
            put("platform", "android")
            put("capabilities", capabilities)
        }
        try {
            tcp?.sendJson(msg)
            tcp?.markRegistered()
            startHeartbeat()
            onStatus("Registered as $deviceId")
        } catch (e: Exception) {
            Log.e(tag, "Register failed", e)
            onStatus("Register failed: ${e.message}")
        }
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(10_000)
                try {
                    val hb = JSONObject().apply {
                        put("type", "heartbeat")
                        put("device_id", deviceId)
                        put("timestamp_ms", System.currentTimeMillis())
                    }
                    tcp?.sendJson(hb)
                } catch (e: Exception) {
                    Log.w(tag, "Heartbeat failed: ${e.message}")
                }
            }
        }
    }

    private suspend fun handleControl(msg: JSONObject) {
        when (msg.optString("type")) {
            "command" -> handleCommand(msg)
            "response" -> {
                if (msg.optString("request_id") == "register" && msg.optBoolean("success")) {
                    tcp?.markRegistered()
                }
            }
            else -> Log.d(tag, "Unhandled: $msg")
        }
    }

    private suspend fun handleCommand(msg: JSONObject) {
        val requestId = msg.optString("request_id")
        val action = msg.optString("action")
        val params = msg.optJSONObject("params") ?: JSONObject()

        Log.i(tag, "Command $action id=$requestId params=$params")

        // Fast reject if camera is mid-operation (extra safety beyond mutex)
        if (action == "capture" && busy.get()) {
            replyError(requestId, "CAMERA_BUSY", "Camera is currently processing another request")
            return
        }

        try {
            when (action) {
                "get_status" -> replySuccess(requestId, JSONObject().apply {
                    put("state", if (busy.get()) "capturing" else "idle")
                    put("device_id", deviceId)
                    put("busy", busy.get())
                })
                "capture" -> doCapture(requestId, params)
                "set_zoom" -> {
                    val ratio = params.optDouble("zoom_ratio", 1.0).toFloat()
                    val applied = cameraMutex.withLock { camera.setZoom(ratio) }
                    replySuccess(requestId, JSONObject().put("zoom_ratio", applied.toDouble()))
                }
                "set_torch" -> {
                    val enabled = params.optBoolean("enabled", false)
                    cameraMutex.withLock { camera.setTorch(enabled) }
                    replySuccess(requestId, JSONObject().put("enabled", enabled))
                }
                "set_flash" -> {
                    val mode = params.optString("mode", "off")
                    cameraMutex.withLock { camera.setFlashMode(mode) }
                    replySuccess(requestId, JSONObject().put("mode", mode))
                }
                "set_focus" -> {
                    val mode = params.optString("mode", "auto")
                    val distance = if (params.has("distance")) params.getDouble("distance").toFloat() else null
                    cameraMutex.withLock { camera.setFocusMode(mode, distance) }
                    replySuccess(requestId, JSONObject().apply {
                        put("mode", mode)
                        if (distance != null) put("distance", distance.toDouble())
                    })
                }
                "set_exposure" -> {
                    cameraMutex.withLock {
                        if (params.optBoolean("auto", true) && !params.has("exposure_compensation")) {
                            camera.resetExposureAuto()
                        } else {
                            val steps = params.optInt("exposure_compensation", 0)
                            camera.setExposureCompensation(steps)
                        }
                    }
                    replySuccess(requestId, JSONObject().apply {
                        put("exposure_compensation", params.optInt("exposure_compensation", 0))
                        put("auto", params.optBoolean("auto", true))
                    })
                }
                "select_camera" -> {
                    val camId = params.optString("camera_id", "0")
                    cameraMutex.withLock {
                        camera.selectCamera(lifecycleOwner, camId)
                    }
                    replySuccess(requestId, JSONObject().put("camera_id", camId))
                }
                "stream_start" -> {
                    // MVP: acknowledge with a synthetic stream id; full streaming in later phase
                    val streamId = "stream-${System.currentTimeMillis()}"
                    replySuccess(requestId, JSONObject().apply {
                        put("stream_id", streamId)
                        put("note", "Streaming frames not fully implemented in this build; use capture/preview")
                    })
                }
                "stream_stop" -> {
                    replySuccess(requestId, JSONObject().put("stopped", true))
                }
                else -> replyError(requestId, "UNKNOWN_ACTION", "Unknown action: $action")
            }
        } catch (e: Exception) {
            Log.e(tag, "Command failed", e)
            replyError(requestId, "INTERNAL_ERROR", e.message ?: "unknown")
        }
    }

    private suspend fun doCapture(requestId: String, params: JSONObject) {
        if (!busy.compareAndSet(false, true)) {
            replyError(requestId, "CAMERA_BUSY", "Camera is currently processing another request")
            return
        }
        try {
            cameraMutex.withLock {
                val quality = params.optInt("quality", 90).coerceIn(1, 100)
                val width = if (params.has("width")) params.getInt("width") else null
                val height = if (params.has("height")) params.getInt("height") else null

                if (params.has("zoom_ratio")) {
                    camera.setZoom(params.getDouble("zoom_ratio").toFloat())
                }
                if (params.has("torch")) {
                    camera.setTorch(params.getBoolean("torch"))
                }
                if (params.has("flash_mode")) {
                    camera.setFlashMode(params.getString("flash_mode"))
                }
                if (params.has("focus_mode")) {
                    camera.setFocusMode(params.getString("focus_mode"))
                }
                if (params.has("exposure_compensation")) {
                    camera.setExposureCompensation(params.getInt("exposure_compensation"))
                }

                val result = try {
                    camera.capture(quality = quality, targetWidth = width, targetHeight = height)
                } catch (e: Exception) {
                    replyError(requestId, "CAPTURE_FAILED", e.message ?: "capture error")
                    return
                }

                val meta = JSONObject().apply {
                    put("mime_type", "image/jpeg")
                    put("width", result.width)
                    put("height", result.height)
                    put("payload_follows", true)
                }
                replySuccess(requestId, meta)
                try {
                    tcp?.sendJpeg(result.jpeg)
                } catch (e: Exception) {
                    Log.e(tag, "Failed to send JPEG", e)
                }
            }
        } finally {
            busy.set(false)
        }
    }

    private suspend fun replySuccess(requestId: String, data: JSONObject) {
        val resp = JSONObject().apply {
            put("type", "response")
            put("request_id", requestId)
            put("success", true)
            put("data", data)
        }
        try {
            tcp?.sendJson(resp)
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

    suspend fun localCapture(): CameraController.CaptureResult {
        return cameraMutex.withLock {
            camera.capture(quality = 90)
        }
    }
}
