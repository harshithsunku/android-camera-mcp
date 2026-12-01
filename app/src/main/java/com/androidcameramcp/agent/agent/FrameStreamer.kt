package com.androidcameramcp.agent.agent

import android.os.PowerManager
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import com.androidcameramcp.agent.camera.CameraController
import com.androidcameramcp.agent.camera.CameraOpException
import com.androidcameramcp.agent.log.TraceLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Temporary low-FPS JPEG stream to the gateway.
 *
 * - Frames come from the camera's analysis stream; at most one frame per
 *   1/fps is encoded.
 * - While a frame is still being written to the socket, newer frames are
 *   dropped, so a slow network never builds a backlog.
 * - The stream stops by itself after its duration, when the phone gets too
 *   hot, or when the connection drops.
 */
class FrameStreamer(
    private val scope: CoroutineScope,
    private val camera: CameraController,
    private val sendFrame: suspend (JSONObject, ByteArray) -> Unit,
    private val sendJson: suspend (JSONObject) -> Unit,
    private val thermalStatus: () -> Int,
    private val onChange: (String?) -> Unit,
) {
    data class Config(val fps: Double, val maxDimension: Int, val quality: Int, val durationS: Double)

    private val tag = "Stream"

    private inner class Session(val id: String, val cfg: Config) {
        val intervalMs = (1000.0 / cfg.fps).toLong().coerceAtLeast(100)
        val startedAt = SystemClock.elapsedRealtime()
        val sending = AtomicBoolean(false)
        val sent = AtomicInteger(0)
        val dropped = AtomicInteger(0)
        @Volatile var nextDueAt = 0L
        var watchdog: Job? = null

        fun summary(): String =
            "$id · ${"%.1f".format(cfg.fps)} fps · ${sent.get()} sent · ${dropped.get()} dropped"

        fun json(): JSONObject = JSONObject().apply {
            put("stream_id", id)
            put("fps", cfg.fps)
            put("max_dimension", cfg.maxDimension)
            put("duration_s", cfg.durationS)
            put("frames_sent", sent.get())
            put("frames_dropped", dropped.get())
            put("running_s", (SystemClock.elapsedRealtime() - startedAt) / 1000)
        }
    }

    @Volatile private var active: Session? = null

    val activeId: String? get() = active?.id

    fun info(): JSONObject? = active?.json()

    /** Start (or replace) the stream. Main thread. */
    fun start(cfg: Config): JSONObject {
        if (!camera.previewFramesAvailable) {
            throw CameraOpException(
                CameraController.UNSUPPORTED_CONTROL,
                "Camera ${camera.activeCameraId} cannot deliver live frames; streaming unavailable",
            )
        }
        val thermal = thermalStatus()
        if (thermal >= PowerManager.THERMAL_STATUS_SEVERE) {
            throw CameraOpException(
                "THERMAL_LIMIT",
                "Phone is too hot (thermal ${DeviceHealth.thermalName(thermal)}); streaming refused",
            )
        }
        stop("replaced by a new stream", notify = false)

        val s = Session("st-" + UUID.randomUUID().toString().take(8), cfg)
        active = s
        camera.setFrameSink { img -> onFrame(s, img) }
        s.watchdog = scope.launch {
            val endAt = s.startedAt + (cfg.durationS * 1000).toLong()
            while (isActive && active === s) {
                delay(1_000)
                if (active !== s) break
                if (SystemClock.elapsedRealtime() >= endAt) {
                    stop("duration_elapsed")
                    break
                }
                if (thermalStatus() >= PowerManager.THERMAL_STATUS_SEVERE) {
                    stop("thermal_limit")
                    break
                }
            }
        }
        TraceLog.i(
            tag,
            "Stream ${s.id} started: ${cfg.fps} fps, ${cfg.maxDimension}px, q${cfg.quality}, ${cfg.durationS}s",
        )
        onChange(s.summary())
        return s.json()
    }

    /** Called on the camera frame thread. The caller closes [img]. */
    private fun onFrame(s: Session, img: ImageProxy) {
        if (active !== s) return
        val now = SystemClock.elapsedRealtime()
        if (now < s.nextDueAt) return
        s.nextDueAt = now + s.intervalMs
        if (s.sending.get()) {
            s.dropped.incrementAndGet()
            return
        }
        val frame = camera.encodeFrame(img, s.cfg.quality, s.cfg.maxDimension, camera.activeCameraId)
        val seq = s.sent.incrementAndGet()
        val meta = JSONObject().apply {
            put("type", "stream_frame")
            put("stream_id", s.id)
            put("sequence", seq)
            put("timestamp_ms", System.currentTimeMillis())
            put("width", frame.width)
            put("height", frame.height)
            put("camera_id", frame.cameraId ?: JSONObject.NULL)
            put("encode_ms", frame.encodeMs)
            put("dropped", s.dropped.get())
            put("payload_follows", true)
        }
        s.sending.set(true)
        scope.launch(Dispatchers.IO) {
            try {
                sendFrame(meta, frame.jpeg)
            } catch (e: Exception) {
                TraceLog.d(tag, "Stream frame #$seq not sent: ${e.message}")
            } finally {
                s.sending.set(false)
            }
        }
        if (seq % 10 == 1) {
            TraceLog.d(tag, "Stream ${s.id} frame #$seq ${frame.jpeg.size}B encode ${frame.encodeMs}ms")
            onChange(s.summary())
        }
    }

    /** Stop the stream if one is active. Idempotent. */
    fun stop(reason: String, notify: Boolean = true): Boolean {
        val s = active ?: return false
        active = null
        camera.setFrameSink(null)
        s.watchdog?.cancel()
        TraceLog.i(tag, "Stream ${s.id} stopped ($reason): ${s.sent.get()} sent, ${s.dropped.get()} dropped")
        onChange(null)
        if (notify) {
            scope.launch {
                try {
                    sendJson(
                        JSONObject().apply {
                            put("type", "stream_stopped")
                            put("stream_id", s.id)
                            put("reason", reason)
                            put("frames_sent", s.sent.get())
                        }
                    )
                } catch (e: Exception) {
                    TraceLog.d(tag, "stream_stopped not sent: ${e.message}")
                }
            }
        }
        return true
    }
}
