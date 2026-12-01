package com.androidcameramcp.agent.agent

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.androidcameramcp.agent.camera.CameraController
import com.androidcameramcp.agent.camera.CameraOpException
import com.androidcameramcp.agent.log.TraceLog
import com.androidcameramcp.agent.transport.TcpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** What the agent reports to the service / UI. */
sealed interface AgentEvent {
    data class Connection(val state: TcpClient.State, val detail: String?) : AgentEvent
    data class CommandStarted(val action: String, val requestId: String) : AgentEvent
    data class CommandFinished(
        val action: String,
        val requestId: String,
        val ok: Boolean,
        val code: String?,
        val totalMs: Long,
    ) : AgentEvent
    data class Image(val source: String, val result: CameraController.CaptureResult) : AgentEvent
    data class Stream(val summary: String?) : AgentEvent
    data object HeartbeatAck : AgentEvent
}

/**
 * High-level agent: registration, heartbeat, command dispatch.
 *
 * - Camera operations are serialized via [cameraMutex].
 * - Every command runs under the deadline the gateway sends (timeout_ms), so
 *   a stuck camera call is abandoned instead of blocking later commands.
 * - Replies carry timing_ms (queue / capture / encode / total) for tracing.
 * - All work runs in an own supervisor scope with an exception handler: an
 *   unexpected error is logged, it does not crash the app.
 */
class AgentCore(
    private val context: Context,
    parentScope: CoroutineScope,
    private val camera: CameraController,
    private val onEvent: (AgentEvent) -> Unit,
) {
    private val tag = "Agent"
    private val scope = CoroutineScope(
        SupervisorJob(parentScope.coroutineContext[Job]) +
            Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, t -> TraceLog.e(tag, "Unexpected error in agent task", t) }
    )
    private val cameraMutex = Mutex()
    private val captureBusy = AtomicBoolean(false)
    private val handled = AtomicInteger(0)
    private val startedAt = SystemClock.elapsedRealtime()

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

    private val streamer = FrameStreamer(
        scope = scope,
        camera = camera,
        sendFrame = { meta, jpeg -> tcp?.sendJsonThenJpeg(meta, jpeg) ?: throw IllegalStateException("not connected") },
        sendJson = { msg -> tcp?.sendJson(msg) },
        thermalStatus = { DeviceHealth.thermalStatus(context) },
        onChange = { summary -> onEvent(AgentEvent.Stream(summary)) },
    )

    /** Time per stage of one command, sent back as timing_ms. */
    private class Timing {
        val receivedAt = SystemClock.elapsedRealtime()
        var queueMs = 0L
        var captureMs = 0L
        var encodeMs = 0L
        fun elapsed() = SystemClock.elapsedRealtime() - receivedAt
        fun toJson(): JSONObject = JSONObject()
            .put("queue", queueMs)
            .put("capture", captureMs)
            .put("encode", encodeMs)
            .put("total", elapsed())
    }

    /** Result of a command: JSON data, plus an image when payload_follows. */
    private class Reply(
        val data: JSONObject,
        val image: CameraController.CaptureResult? = null,
        val source: String = "",
    )

    fun start(host: String, port: Int) {
        TraceLog.i(tag, "Starting agent $deviceId -> $host:$port")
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
        TraceLog.i(tag, "Stopping agent")
        heartbeatJob?.cancel()
        heartbeatJob = null
        streamer.stop("agent stopped", notify = false)
        tcp?.disconnect()
        tcp = null
        scope.cancel()
    }

    /** The phone has a usable default network again. */
    fun onNetworkAvailable() {
        tcp?.kickReconnect()
    }

    /** The default network changed; the old socket is likely dead. */
    fun onNetworkChanged() {
        tcp?.let {
            it.dropConnection("default network changed")
            it.kickReconnect()
        }
    }

    fun onNetworkLost() {
        tcp?.dropConnection("network lost")
    }

    val lastRxAt: Long get() = tcp?.lastRxAt ?: 0L

    private fun onConnectionState(state: TcpClient.State, detail: String?) {
        onEvent(AgentEvent.Connection(state, detail))
        when (state) {
            TcpClient.State.CONNECTED -> scope.launch { register() }
            TcpClient.State.DISCONNECTED -> {
                heartbeatJob?.cancel()
                heartbeatJob = null
                streamer.stop("connection lost", notify = false)
            }
            else -> Unit
        }
    }

    private fun capabilitiesJson(): JSONObject = camera.capabilities().apply {
        put(
            "features",
            JSONArray(
                buildList {
                    add("timeout_ms")
                    add("health")
                    add("timing")
                    if (camera.previewFramesAvailable) {
                        add("preview_frame")
                        add("stream")
                    }
                }
            ),
        )
    }

    private suspend fun register() {
        val msg = JSONObject().apply {
            put("type", "register")
            put("protocol_version", 1)
            put("device_id", deviceId)
            put("device_name", android.os.Build.MODEL ?: "Android Camera")
            put("app_version", appVersion)
            put("platform", "android")
            put("capabilities", capabilitiesJson())
        }
        try {
            tcp?.sendJson(msg)
            TraceLog.i(tag, "Register sent (camera ${camera.activeCameraId}, live frames ${camera.previewFramesAvailable})")
            startHeartbeat()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TraceLog.e(tag, "Register failed", e)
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
                            put("state", currentState())
                            put("health", DeviceHealth.snapshot(context))
                        }
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    TraceLog.w(tag, "Heartbeat failed: ${e.message}")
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
                    put("capabilities", capabilitiesJson())
                }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TraceLog.w(tag, "Capabilities update failed: ${e.message}")
        }
    }

    private suspend fun handleControl(msg: JSONObject) {
        when (msg.optString("type")) {
            "command" -> handleCommand(msg)
            "response" -> {
                if (msg.optString("request_id") == "register" && msg.optBoolean("success")) {
                    tcp?.markRegistered()
                    TraceLog.i(tag, "Registered as $deviceId")
                }
            }
            "heartbeat_ack" -> onEvent(AgentEvent.HeartbeatAck)
            else -> TraceLog.d(tag, "Unhandled message: $msg")
        }
    }

    private fun currentState(): String = when {
        captureBusy.get() -> "capturing"
        streamer.activeId != null -> "streaming"
        else -> "idle"
    }

    private suspend fun handleCommand(msg: JSONObject) {
        val requestId = msg.optString("request_id")
        val action = msg.optString("action")
        val params = msg.optJSONObject("params") ?: JSONObject()
        val budgetMs = msg.optLong("timeout_ms", DEFAULT_COMMAND_TIMEOUT_MS)
            .let { if (it <= 0) DEFAULT_COMMAND_TIMEOUT_MS else it }
            .coerceIn(MIN_COMMAND_TIMEOUT_MS, MAX_COMMAND_TIMEOUT_MS)
        val timing = Timing()
        handled.incrementAndGet()
        TraceLog.i(tag, "-> $action [$requestId] ${compact(params)} budget ${budgetMs}ms")
        onEvent(AgentEvent.CommandStarted(action, requestId))

        var errorCode: String? = null
        try {
            val reply = withTimeout(budgetMs) { execute(action, params, timing) }
            reply.data.put("timing_ms", timing.toJson())
            if (!sendReply(requestId, reply)) errorCode = "SEND_FAILED"
            reply.image?.let { onEvent(AgentEvent.Image(reply.source, it)) }
        } catch (e: TimeoutCancellationException) {
            errorCode = "REQUEST_TIMEOUT"
            replyError(requestId, errorCode, "Phone gave up on $action after $budgetMs ms")
        } catch (e: CancellationException) {
            throw e
        } catch (e: CameraOpException) {
            errorCode = e.code
            replyError(requestId, e.code, e.message ?: e.code)
        } catch (e: JSONException) {
            errorCode = "INVALID_ARGUMENT"
            replyError(requestId, errorCode, e.message ?: "bad params")
        } catch (e: OutOfMemoryError) {
            errorCode = "INTERNAL_ERROR"
            TraceLog.e(tag, "Out of memory in $action", e)
            replyError(requestId, errorCode, "Phone ran out of memory; use a smaller image size")
        } catch (e: Exception) {
            errorCode = "INTERNAL_ERROR"
            TraceLog.e(tag, "Command $action failed", e)
            replyError(requestId, errorCode, e.message ?: e.javaClass.simpleName)
        } finally {
            val ms = timing.elapsed()
            if (errorCode == null) {
                TraceLog.i(
                    tag,
                    "<- $action [$requestId] OK ${ms}ms (wait ${timing.queueMs}, camera ${timing.captureMs}, encode ${timing.encodeMs})",
                )
            } else {
                TraceLog.w(tag, "<- $action [$requestId] $errorCode ${ms}ms")
            }
            onEvent(AgentEvent.CommandFinished(action, requestId, errorCode == null, errorCode, ms))
        }
    }

    private suspend fun execute(action: String, params: JSONObject, timing: Timing): Reply = when (action) {
        "get_status" -> Reply(statusJson())
        "capture" -> doCapture(params, timing)
        "preview_frame" -> {
            val maxDim = params.optInt("max_dimension", 640).coerceIn(160, 1280)
            val quality = params.optInt("quality", 70).coerceIn(1, 100)
            val r = withCamera(timing) { camera.grabFrame(quality, maxDim) }
            timing.captureMs = r.captureMs
            timing.encodeMs = r.encodeMs
            Reply(imageMeta(r), r, "AI preview")
        }
        "set_zoom" -> {
            if (!params.has("zoom_ratio")) throw invalid("zoom_ratio is required")
            val ratio = params.getDouble("zoom_ratio").toFloat()
            val applied = withCamera(timing) { camera.setZoom(ratio) }
            Reply(JSONObject().put("zoom_ratio", applied.toDouble()))
        }
        "set_torch" -> {
            val enabled = params.optBoolean("enabled", false)
            withCamera(timing) { camera.setTorch(enabled) }
            Reply(JSONObject().put("enabled", enabled))
        }
        "set_flash" -> {
            val mode = params.optString("mode", "off")
            withCamera(timing) { camera.setFlashMode(mode) }
            Reply(JSONObject().put("mode", mode))
        }
        "set_focus" -> {
            val mode = params.optString("mode", "continuous")
            val distance = if (params.has("distance")) params.getDouble("distance").toFloat() else null
            Reply(withCamera(timing) { camera.setFocus(mode, distance) })
        }
        "set_exposure" -> {
            val steps = params.optInt("exposure_compensation", 0)
            val applied = withCamera(timing) { camera.setExposure(steps) }
            Reply(JSONObject().put("exposure_compensation", applied))
        }
        "select_camera" -> {
            val camId = params.optString("camera_id", "")
            if (camId.isEmpty()) throw invalid("camera_id is required")
            withCamera(timing) { camera.selectCamera(camId) }
            sendCapabilities()
            Reply(
                JSONObject().apply {
                    put("camera_id", camera.activeCameraId)
                    put("capabilities", capabilitiesJson())
                }
            )
        }
        "stream_start" -> {
            val cfg = FrameStreamer.Config(
                fps = params.optDouble("fps", 1.0).let { if (it.isNaN()) 1.0 else it }.coerceIn(0.2, 5.0),
                maxDimension = params.optInt("max_dimension", 640).coerceIn(160, 1280),
                quality = params.optInt("quality", 70).coerceIn(1, 100),
                durationS = params.optDouble("duration_s", 60.0).let { if (it.isNaN()) 60.0 else it }.coerceIn(5.0, 300.0),
            )
            Reply(withCamera(timing) { streamer.start(cfg) })
        }
        "stream_stop" -> {
            val was = streamer.stop("stopped by gateway", notify = false)
            Reply(JSONObject().put("stopped", was))
        }
        else -> throw CameraOpException("UNKNOWN_ACTION", "Unknown action: $action")
    }

    private suspend fun <T> withCamera(timing: Timing?, block: suspend () -> T): T {
        val waitStart = SystemClock.elapsedRealtime()
        return cameraMutex.withLock {
            timing?.queueMs = SystemClock.elapsedRealtime() - waitStart
            camera.ensureStarted()
            block()
        }
    }

    private suspend fun doCapture(params: JSONObject, timing: Timing): Reply {
        if (!captureBusy.compareAndSet(false, true)) {
            throw CameraOpException("CAMERA_BUSY", "Camera is currently processing another capture")
        }
        try {
            val quality = params.optInt("quality", 90).coerceIn(1, 100)
            val maxDim = optPositiveInt(params, "max_dimension")
            val maxW = listOfNotNull(optPositiveInt(params, "width"), maxDim).minOrNull()
            val maxH = listOfNotNull(optPositiveInt(params, "height"), maxDim).minOrNull()
            val wantedCamera = params.optString("camera_id", "")

            var cameraChanged = false
            val result = withCamera(timing) {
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
            timing.captureMs = result.captureMs
            timing.encodeMs = result.encodeMs
            if (cameraChanged) sendCapabilities()
            return Reply(imageMeta(result), result, "AI capture")
        } finally {
            captureBusy.set(false)
        }
    }

    private fun imageMeta(r: CameraController.CaptureResult) = JSONObject().apply {
        put("mime_type", "image/jpeg")
        put("width", r.width)
        put("height", r.height)
        put("camera_id", r.cameraId ?: JSONObject.NULL)
        put("bytes", r.jpeg.size)
        put("payload_follows", true)
    }

    private fun statusJson() = JSONObject().apply {
        put("state", currentState())
        put("device_id", deviceId)
        put("camera_id", camera.activeCameraId ?: JSONObject.NULL)
        put("app_version", appVersion)
        put("uptime_s", (SystemClock.elapsedRealtime() - startedAt) / 1000)
        put("commands_handled", handled.get())
        put("preview_frames", camera.previewFramesAvailable)
        put("health", DeviceHealth.snapshot(context))
        put("stream", streamer.info() ?: JSONObject.NULL)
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

    /** @return false if the reply could not be written (not connected / socket error). */
    private suspend fun sendReply(requestId: String, reply: Reply): Boolean {
        val client = tcp
        if (client == null) {
            TraceLog.w(tag, "Reply [$requestId] dropped: not connected")
            return false
        }
        return try {
            val image = reply.image
            if (image != null) {
                val t0 = SystemClock.elapsedRealtime()
                client.sendJsonThenJpeg(responseJson(requestId, reply.data), image.jpeg)
                TraceLog.d(tag, "Sent ${image.jpeg.size} bytes for [$requestId] in ${SystemClock.elapsedRealtime() - t0} ms")
            } else {
                client.sendJson(responseJson(requestId, reply.data))
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TraceLog.w(tag, "Reply [$requestId] not sent: ${e.message}")
            false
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
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TraceLog.w(tag, "Error reply [$requestId] not sent: ${e.message}")
        }
    }

    private fun compact(params: JSONObject): String {
        val s = params.toString()
        return if (s.length > 160) s.take(157) + "..." else s
    }

    /** Capture for the on-phone "Test capture" button. */
    suspend fun localCapture(): CameraController.CaptureResult {
        if (!captureBusy.compareAndSet(false, true)) {
            throw CameraOpException("CAMERA_BUSY", "A capture is already running")
        }
        try {
            val t0 = SystemClock.elapsedRealtime()
            val r = withCamera(null) { camera.capture(95, LOCAL_PREVIEW_MAX, LOCAL_PREVIEW_MAX) }
            TraceLog.i(tag, "Local test capture ${r.width}x${r.height} in ${SystemClock.elapsedRealtime() - t0} ms")
            onEvent(AgentEvent.Image("Test capture", r))
            return r
        } finally {
            captureBusy.set(false)
        }
    }

    companion object {
        private const val HEARTBEAT_INTERVAL_MS = 10_000L
        private const val DEFAULT_COMMAND_TIMEOUT_MS = 30_000L
        private const val MIN_COMMAND_TIMEOUT_MS = 1_000L
        private const val MAX_COMMAND_TIMEOUT_MS = 120_000L
        const val LOCAL_PREVIEW_MAX = 1600
    }
}
