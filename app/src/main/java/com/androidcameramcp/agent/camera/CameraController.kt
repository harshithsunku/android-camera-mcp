package com.androidcameramcp.agent.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.SystemClock
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.concurrent.futures.await
import androidx.lifecycle.LifecycleOwner
import com.androidcameramcp.agent.log.TraceLog
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A camera operation failed with a protocol error code. */
class CameraOpException(val code: String, message: String) : Exception(message)

/** What one camera (CameraX logical camera) supports. */
data class CameraCaps(
    val id: String,
    val facing: String,
    val hasFlash: Boolean,
    val zoomMin: Float,
    val zoomMax: Float,
    val exposureMin: Int,
    val exposureMax: Int,
    val exposureStep: Double,
    val autofocus: Boolean,
    val manualFocus: Boolean,
    val minFocusDiopters: Float,
    val focalLengthsMm: List<Float>,
    val maxJpegWidth: Int,
    val maxJpegHeight: Int,
) {
    val controls: List<String>
        get() = buildList {
            if (zoomMax > zoomMin) add("zoom")
            if (hasFlash) {
                add("torch")
                add("flash")
            }
            if (autofocus) add("autofocus")
            if (manualFocus) add("manual_focus")
            if (exposureMax > exposureMin) add("exposure")
        }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("facing", facing)
        put("controls", JSONArray(controls))
        put("flash", hasFlash)
        put("zoom_range", JSONObject().put("min", zoomMin.toDouble()).put("max", zoomMax.toDouble()))
        put(
            "exposure_compensation_range",
            JSONObject().put("min", exposureMin).put("max", exposureMax).put("step_ev", exposureStep),
        )
        put("autofocus", autofocus)
        put("manual_focus", manualFocus)
        put("focal_lengths_mm", JSONArray(focalLengthsMm.map { it.toDouble() }))
        put("max_jpeg_width", maxJpegWidth)
        put("max_jpeg_height", maxJpegHeight)
    }
}

/**
 * CameraX wrapper with per-camera capability discovery and controls.
 *
 * Two use cases are bound:
 * - ImageCapture for full-quality stills.
 * - ImageAnalysis (~1280x960 YUV) for fast preview frames and streaming. If a
 *   camera cannot run both, it falls back to ImageCapture only and preview
 *   frames are reported as unavailable.
 *
 * Camera ids are CameraX/Camera2 logical camera ids. Only cameras that CameraX
 * can open are reported, so every reported id can actually be selected.
 * Lifecycle and control calls must come from the main thread.
 */
@androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
class CameraController(
    private val context: Context,
    private val executor: Executor,
    private val onCameraError: (String) -> Unit = {},
) {
    private val tag = "Camera"
    private var provider: ProcessCameraProvider? = null
    private var lifecycleOwner: LifecycleOwner? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    @Volatile private var imageAnalysis: ImageAnalysis? = null
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "camera-frames")
    }
    private var flashMode: Int = ImageCapture.FLASH_MODE_OFF
    @Volatile private var targetRotation: Int = Surface.ROTATION_0
    private var orientationListener: OrientationEventListener? = null

    /** One-shot frame request (preview_frame). Runs on the analysis thread. */
    private val pendingGrab = AtomicReference<((ImageProxy) -> Unit)?>(null)

    /** Continuous frame consumer while streaming. Runs on the analysis thread. */
    @Volatile private var frameSink: ((ImageProxy) -> Unit)? = null

    @Volatile var activeCameraId: String? = null
        private set

    /** True when the active camera delivers live frames (preview_frame / stream). */
    val previewFramesAvailable: Boolean get() = imageAnalysis != null

    /**
     * Normalized crop rectangle in upright image coordinates (0..1).
     * x/y = top-left; w/h = size. Applied on-device before JPEG encode so the
     * gateway only receives the region of interest.
     */
    data class CropRect(
        val x: Float,
        val y: Float,
        val w: Float,
        val h: Float,
    ) {
        fun clamped(): CropRect {
            val cx = x.coerceIn(0f, 0.99f)
            val cy = y.coerceIn(0f, 0.99f)
            val cw = w.coerceIn(0.02f, 1f - cx)
            val ch = h.coerceIn(0.02f, 1f - cy)
            return CropRect(cx, cy, cw, ch)
        }
    }

    data class CaptureResult(
        val jpeg: ByteArray,
        val width: Int,
        val height: Int,
        val cameraId: String?,
        val captureMs: Long = 0,
        val encodeMs: Long = 0,
        /** Applied crop in upright normalized coords, if any. */
        val crop: CropRect? = null,
    )

    private val analyzer = ImageAnalysis.Analyzer { image ->
        try {
            pendingGrab.getAndSet(null)?.invoke(image)
            frameSink?.invoke(image)
        } catch (t: Throwable) {
            TraceLog.e(tag, "Frame handler failed", t)
        } finally {
            image.close()
        }
    }

    // ---- Lifecycle ----

    suspend fun start(owner: LifecycleOwner) {
        lifecycleOwner = owner
        ensureStarted()
        startOrientationListener()
    }

    /** Bind the camera if it is not bound (e.g. after an earlier failure). */
    suspend fun ensureStarted() {
        if (camera != null) return
        val owner = lifecycleOwner
            ?: throw CameraOpException(CAMERA_UNAVAILABLE, "Camera not started")
        val p = provider ?: ProcessCameraProvider.getInstance(context).await().also { provider = it }
        val id = activeCameraId?.takeIf { wanted -> p.availableCameraInfos.any { idOf(it) == wanted } }
            ?: defaultCameraId(p)
            ?: throw CameraOpException(CAMERA_UNAVAILABLE, "No usable camera found")
        bindTo(p, owner, id)
    }

    fun stop() {
        orientationListener?.disable()
        orientationListener = null
        frameSink = null
        pendingGrab.set(null)
        val owner = lifecycleOwner
        camera?.let { cam ->
            try {
                if (cam.cameraInfo.hasFlashUnit()) cam.cameraControl.enableTorch(false)
            } catch (_: Exception) {
            }
            if (owner != null) cam.cameraInfo.cameraState.removeObservers(owner)
        }
        imageAnalysis?.clearAnalyzer()
        provider?.unbindAll()
        camera = null
        imageCapture = null
        imageAnalysis = null
        TraceLog.i(tag, "Camera closed")
    }

    /** Free the frame thread. Call once, when the owner is destroyed. */
    fun release() {
        analysisExecutor.shutdown()
    }

    /**
     * Drop the current binding so the next command reopens the camera.
     * Used when the camera stops answering.
     */
    fun invalidate(reason: String) {
        TraceLog.w(tag, "Reopening camera on next command: $reason")
        val owner = lifecycleOwner
        camera?.let { cam -> if (owner != null) cam.cameraInfo.cameraState.removeObservers(owner) }
        imageAnalysis?.clearAnalyzer()
        try {
            provider?.unbindAll()
        } catch (e: Exception) {
            TraceLog.w(tag, "unbindAll failed", e)
        }
        camera = null
        imageCapture = null
        imageAnalysis = null
    }

    fun setFrameSink(sink: ((ImageProxy) -> Unit)?) {
        frameSink = sink
    }

    private fun startOrientationListener() {
        if (orientationListener != null) return
        val listener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return // lying flat: keep last
                val rotation = when (orientation) {
                    in 45..134 -> Surface.ROTATION_270
                    in 135..224 -> Surface.ROTATION_180
                    in 225..314 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                if (rotation != targetRotation) {
                    targetRotation = rotation
                    imageCapture?.targetRotation = rotation
                    imageAnalysis?.targetRotation = rotation
                }
            }
        }
        if (listener.canDetectOrientation()) listener.enable()
        orientationListener = listener
    }

    private fun bindTo(p: ProcessCameraProvider, owner: LifecycleOwner, id: String) {
        val info = p.availableCameraInfos.firstOrNull { idOf(it) == id }
            ?: throw CameraOpException(
                INVALID_ARGUMENT,
                "Unknown camera_id '$id'. Available: ${p.availableCameraInfos.map { idOf(it) }}",
            )
        val t0 = SystemClock.elapsedRealtime()

        camera?.cameraInfo?.cameraState?.removeObservers(owner)
        imageAnalysis?.clearAnalyzer()
        p.unbindAll()
        camera = null
        imageCapture = null
        imageAnalysis = null

        val ic = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setJpegQuality(95)
            .setFlashMode(if (info.hasFlashUnit()) flashMode else ImageCapture.FLASH_MODE_OFF)
            .setTargetRotation(targetRotation)
            .build()
        val ia = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            ANALYSIS_SIZE,
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
                        )
                    )
                    .build()
            )
            .setTargetRotation(targetRotation)
            .build()
        val selector = CameraSelector.Builder()
            .addCameraFilter { infos -> infos.filter { idOf(it) == id } }
            .build()

        val cam = try {
            ia.setAnalyzer(analysisExecutor, analyzer)
            p.bindToLifecycle(owner, selector, ic, ia).also { imageAnalysis = ia }
        } catch (e: Exception) {
            // Some cameras cannot run stills and a YUV stream together.
            TraceLog.w(tag, "Camera $id: live frames unavailable (${e.message}); stills only")
            ia.clearAnalyzer()
            p.unbindAll()
            p.bindToLifecycle(owner, selector, ic)
        }

        var lastType: CameraState.Type? = null
        cam.cameraInfo.cameraState.observe(owner) { state ->
            if (state.type != lastType) {
                lastType = state.type
                TraceLog.d(tag, "Camera $id state ${state.type}")
            }
            state.error?.let { err ->
                val msg = "Camera $id error: ${errorName(err.code)}"
                TraceLog.w(tag, msg, err.cause)
                onCameraError(msg)
            }
        }
        camera = cam
        imageCapture = ic
        activeCameraId = id
        val res = imageAnalysis?.resolutionInfo?.resolution
        TraceLog.i(
            tag,
            "Camera $id bound in ${SystemClock.elapsedRealtime() - t0} ms" +
                (res?.let { ", live frames ${it.width}x${it.height}" } ?: ", stills only"),
        )
    }

    private fun errorName(code: Int): String = when (code) {
        CameraState.ERROR_CAMERA_IN_USE -> "in use by another app"
        CameraState.ERROR_MAX_CAMERAS_IN_USE -> "too many cameras open"
        CameraState.ERROR_OTHER_RECOVERABLE_ERROR -> "recoverable error"
        CameraState.ERROR_STREAM_CONFIG -> "stream configuration failed"
        CameraState.ERROR_CAMERA_DISABLED -> "disabled by policy"
        CameraState.ERROR_CAMERA_FATAL_ERROR -> "fatal error"
        CameraState.ERROR_DO_NOT_DISTURB_MODE_ENABLED -> "do-not-disturb blocks camera"
        else -> "code $code"
    }

    private fun defaultCameraId(p: ProcessCameraProvider): String? {
        val infos = p.availableCameraInfos
        val back = infos.firstOrNull { describe(it).facing == "back" }
        return idOf(back ?: infos.firstOrNull() ?: return null)
    }

    private fun idOf(info: CameraInfo): String = Camera2CameraInfo.from(info).cameraId

    private fun requireCamera(): Camera =
        camera ?: throw CameraOpException(CAMERA_UNAVAILABLE, "Camera is not open")

    // ---- Capabilities ----

    fun cameras(): List<CameraCaps> = provider?.availableCameraInfos.orEmpty().map { describe(it) }

    fun activeCaps(): CameraCaps? = camera?.let { describe(it.cameraInfo) }

    fun capabilities(): JSONObject {
        val all = cameras()
        val active = all.firstOrNull { it.id == activeCameraId }
        return JSONObject().apply {
            put("camera_ids", JSONArray(all.map { it.id }))
            put("cameras", JSONArray(all.map { it.toJson() }))
            put("active_camera_id", activeCameraId ?: JSONObject.NULL)
            put("image_formats", JSONArray(listOf("jpeg")))
            put("preview_frames", previewFramesAvailable)
            // Top-level controls/ranges describe the active camera only.
            put("controls", JSONArray(active?.controls.orEmpty()))
            if (active != null) {
                val a = active.toJson()
                put("zoom_range", a.get("zoom_range"))
                put("exposure_compensation_range", a.get("exposure_compensation_range"))
                put("max_jpeg_width", active.maxJpegWidth)
                put("max_jpeg_height", active.maxJpegHeight)
            }
        }
    }

    private fun describe(info: CameraInfo): CameraCaps {
        val c2 = Camera2CameraInfo.from(info)
        fun <T> ch(key: CameraCharacteristics.Key<T>): T? = try {
            c2.getCameraCharacteristic(key)
        } catch (e: Exception) {
            null
        }

        val facing = when (ch(CameraCharacteristics.LENS_FACING)) {
            CameraCharacteristics.LENS_FACING_FRONT -> "front"
            CameraCharacteristics.LENS_FACING_BACK -> "back"
            CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
            else -> "unknown"
        }

        var zoomMin = 1f
        var zoomMax = ch(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ch(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let {
                zoomMin = it.lower
                zoomMax = it.upper
            }
        }

        val ae = ch(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val aeStep = ch(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toDouble() ?: 0.0
        val afModes = ch(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
        val autofocus = afModes.any {
            it == CameraCharacteristics.CONTROL_AF_MODE_AUTO ||
                it == CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        }
        val minFocus = ch(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val reqCaps = ch(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val manualFocus = minFocus > 0f &&
            reqCaps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
        val maxSize = ch(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.JPEG)
            ?.maxByOrNull { it.width.toLong() * it.height }

        return CameraCaps(
            id = c2.cameraId,
            facing = facing,
            hasFlash = info.hasFlashUnit(),
            zoomMin = zoomMin,
            zoomMax = zoomMax,
            exposureMin = ae?.lower ?: 0,
            exposureMax = ae?.upper ?: 0,
            exposureStep = aeStep,
            autofocus = autofocus,
            manualFocus = manualFocus,
            minFocusDiopters = minFocus,
            focalLengthsMm = ch(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList().orEmpty(),
            maxJpegWidth = maxSize?.width ?: 0,
            maxJpegHeight = maxSize?.height ?: 0,
        )
    }

    // ---- Controls ----

    suspend fun selectCamera(cameraId: String) {
        val owner = lifecycleOwner ?: throw CameraOpException(CAMERA_UNAVAILABLE, "Camera not started")
        val p = provider ?: ProcessCameraProvider.getInstance(context).await().also { provider = it }
        if (cameraId == activeCameraId && camera != null) return
        bindTo(p, owner, cameraId)
    }

    /** @return the zoom ratio actually applied. */
    suspend fun setZoom(ratio: Float): Float {
        val cam = requireCamera()
        val state = cam.cameraInfo.zoomState.value
        if (state == null || state.maxZoomRatio <= state.minZoomRatio) {
            if (ratio == 1f) return 1f
            throw CameraOpException(UNSUPPORTED_CONTROL, "Camera $activeCameraId has no zoom")
        }
        val clamped = ratio.coerceIn(state.minZoomRatio, state.maxZoomRatio)
        cam.cameraControl.setZoomRatio(clamped).awaitSafely()
        return clamped
    }

    suspend fun setTorch(enabled: Boolean) {
        val cam = requireCamera()
        if (!cam.cameraInfo.hasFlashUnit()) {
            if (!enabled) return
            throw CameraOpException(UNSUPPORTED_CONTROL, "Camera $activeCameraId has no flash/torch")
        }
        cam.cameraControl.enableTorch(enabled).awaitSafely()
    }

    fun setFlashMode(mode: String) {
        val newMode = when (mode.lowercase()) {
            "off" -> ImageCapture.FLASH_MODE_OFF
            "on" -> ImageCapture.FLASH_MODE_ON
            "auto" -> ImageCapture.FLASH_MODE_AUTO
            else -> throw CameraOpException(INVALID_ARGUMENT, "flash mode must be off | auto | on")
        }
        val cam = requireCamera()
        if (newMode != ImageCapture.FLASH_MODE_OFF && !cam.cameraInfo.hasFlashUnit()) {
            throw CameraOpException(UNSUPPORTED_CONTROL, "Camera $activeCameraId has no flash")
        }
        flashMode = newMode
        imageCapture?.flashMode = newMode
    }

    /**
     * continuous: default CameraX continuous AF.
     * auto: one AF scan at the center.
     * manual: fixed focus. distance 0.0 = infinity ... 1.0 = closest focus distance.
     */
    suspend fun setFocus(mode: String, distance: Float?): JSONObject {
        val cam = requireCamera()
        val caps = describe(cam.cameraInfo)
        val c2 = Camera2CameraControl.from(cam.cameraControl)
        return when (mode.lowercase()) {
            "continuous" -> {
                c2.clearCaptureRequestOptions().awaitSafely()
                cam.cameraControl.cancelFocusAndMetering().awaitSafely()
                JSONObject().put("mode", "continuous")
            }
            "auto" -> {
                if (!caps.autofocus) {
                    throw CameraOpException(UNSUPPORTED_CONTROL, "Camera ${caps.id} has no autofocus")
                }
                c2.clearCaptureRequestOptions().awaitSafely()
                val point = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(0.5f, 0.5f)
                val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF)
                    .setAutoCancelDuration(5, TimeUnit.SECONDS)
                    .build()
                val result = cam.cameraControl.startFocusAndMetering(action).awaitSafely(5_000)
                JSONObject().put("mode", "auto").put("focused", result?.isFocusSuccessful ?: false)
            }
            "manual" -> {
                if (!caps.manualFocus) {
                    throw CameraOpException(
                        UNSUPPORTED_CONTROL,
                        "Camera ${caps.id} does not support manual focus distance",
                    )
                }
                val d = distance
                    ?: throw CameraOpException(INVALID_ARGUMENT, "manual focus needs distance 0.0-1.0")
                val diopters = d.coerceIn(0f, 1f) * caps.minFocusDiopters
                c2.setCaptureRequestOptions(
                    CaptureRequestOptions.Builder()
                        .setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                        .setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, diopters)
                        .build()
                ).awaitSafely()
                JSONObject()
                    .put("mode", "manual")
                    .put("distance", d.coerceIn(0f, 1f).toDouble())
                    .put("diopters", diopters.toDouble())
            }
            else -> throw CameraOpException(INVALID_ARGUMENT, "focus mode must be continuous | auto | manual")
        }
    }

    /** @return the exposure compensation index actually applied. */
    suspend fun setExposure(steps: Int): Int {
        val cam = requireCamera()
        val state = cam.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) {
            if (steps == 0) return 0
            throw CameraOpException(UNSUPPORTED_CONTROL, "Camera $activeCameraId has no exposure compensation")
        }
        val clamped = steps.coerceIn(state.exposureCompensationRange.lower, state.exposureCompensationRange.upper)
        cam.cameraControl.setExposureCompensationIndex(clamped).awaitSafely()
        return clamped
    }

    /**
     * Wait for a CameraX control future. These futures fail when a newer
     * request replaces them, and some never settle on odd devices, so a
     * failure or timeout is logged rather than failing the command.
     */
    private suspend fun <T> ListenableFuture<T>.awaitSafely(timeoutMs: Long = 3_000): T? =
        try {
            // Many control futures are ListenableFuture<Void> and complete with null,
            // so track completion separately from the value.
            var done = false
            val value = withTimeoutOrNull(timeoutMs) { await().also { done = true } }
            if (!done) TraceLog.w(tag, "Camera control did not finish within $timeoutMs ms")
            value
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TraceLog.w(tag, "Camera control did not complete: ${e.message}")
            null
        }

    // ---- Capture ----

    /**
     * Capture a still. The result fits within maxWidth x maxHeight (either may
     * be null), keeps the aspect ratio, is never upscaled, and has the pixels
     * rotated upright so it does not depend on EXIF orientation.
     *
     * If the camera does not deliver within [CAPTURE_TIMEOUT_MS], the binding
     * is dropped so the next command reopens the camera instead of hanging.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun capture(quality: Int, maxWidth: Int?, maxHeight: Int?, crop: CropRect? = null): CaptureResult {
        val ic = imageCapture ?: throw CameraOpException(CAMERA_UNAVAILABLE, "Camera is not open")
        ic.targetRotation = targetRotation
        val cameraId = activeCameraId
        val t0 = SystemClock.elapsedRealtime()

        val abandoned = AtomicBoolean(false)
        val pending = CompletableDeferred<ImageProxy>()
        ic.takePicture(executor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                if (abandoned.get() || !pending.complete(image)) image.close()
            }

            override fun onError(exception: ImageCaptureException) {
                pending.completeExceptionally(
                    CameraOpException(
                        CAPTURE_FAILED,
                        "${exception.message ?: "capture error"} (code ${exception.imageCaptureError})",
                    )
                )
            }
        })
        // Release a picture nobody waits for any more; ImageCapture only has a
        // few buffers and a leaked one stalls later captures.
        fun abandon() {
            abandoned.set(true)
            pending.cancel()
            // The picture may have landed between the timeout and cancel().
            if (pending.isCompleted && !pending.isCancelled) {
                try {
                    pending.getCompleted().close()
                } catch (_: Exception) {
                }
            }
        }
        val image = try {
            withTimeoutOrNull(CAPTURE_TIMEOUT_MS) { pending.await() }
        } catch (e: CancellationException) {
            // The command deadline (timeout_ms) expired first.
            abandon()
            throw e
        }
        if (image == null) {
            abandon()
            invalidate("still capture timed out after ${CAPTURE_TIMEOUT_MS / 1000}s")
            throw CameraOpException(
                CAPTURE_FAILED,
                "Camera did not return a picture within ${CAPTURE_TIMEOUT_MS / 1000}s; " +
                    "it will be reopened. Try again.",
            )
        }
        val captureMs = SystemClock.elapsedRealtime() - t0

        val t1 = SystemClock.elapsedRealtime()
        val result = withContext(Dispatchers.Default) {
            try {
                encode(image, quality.coerceIn(1, 100), maxWidth, maxHeight, cameraId, crop)
            } finally {
                image.close()
            }
        }
        return result.copy(captureMs = captureMs, encodeMs = SystemClock.elapsedRealtime() - t1)
    }

    /**
     * One frame from the live analysis stream: no shutter sequence, so it is
     * much faster than [capture]. Quality is lower (video pipeline, ~1 MP).
     */
    suspend fun grabFrame(quality: Int, maxDimension: Int, timeoutMs: Long = FRAME_TIMEOUT_MS, crop: CropRect? = null): CaptureResult {
        if (imageAnalysis == null) {
            throw CameraOpException(
                UNSUPPORTED_CONTROL,
                "Live frames are not available on camera $activeCameraId; use capture",
            )
        }
        val t0 = SystemClock.elapsedRealtime()
        val deferred = CompletableDeferred<CaptureResult>()
        val handler: (ImageProxy) -> Unit = { img ->
            try {
                deferred.complete(encodeFrame(img, quality, maxDimension, activeCameraId, crop))
            } catch (t: Throwable) {
                deferred.completeExceptionally(
                    t as? CameraOpException
                        ?: CameraOpException(CAPTURE_FAILED, "Frame encode failed: ${t.javaClass.simpleName} ${t.message}")
                )
            }
        }
        pendingGrab.set(handler)
        try {
            val r = withTimeoutOrNull(timeoutMs) { deferred.await() }
                ?: throw CameraOpException(
                    CAPTURE_FAILED,
                    "No live frame within $timeoutMs ms (camera closed or in use by another app?)",
                )
            return r.copy(captureMs = SystemClock.elapsedRealtime() - t0 - r.encodeMs)
        } finally {
            pendingGrab.compareAndSet(handler, null)
        }
    }

    /** Encode an analysis frame as an upright JPEG. Call on the analysis thread. */
    fun encodeFrame(
        image: ImageProxy,
        quality: Int,
        maxDimension: Int,
        cameraId: String?,
        crop: CropRect? = null,
    ): CaptureResult {
        val t0 = SystemClock.elapsedRealtime()
        val src = image.toBitmap()
        val rotation = image.imageInfo.rotationDegrees
        val matrix = Matrix().apply {
            if (rotation != 0) postRotate(rotation.toFloat())
        }
        var upright = if (matrix.isIdentity) src else Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
        try {
            val applied = crop?.clamped()
            if (applied != null) {
                val cropped = cropBitmap(upright, applied)
                if (upright !== src) upright.recycle()
                upright = cropped
            }
            val longEdge = max(upright.width, upright.height)
            val scale = min(1f, maxDimension.toFloat() / longEdge)
            val out = if (scale >= 1f) {
                upright
            } else {
                Bitmap.createScaledBitmap(
                    upright,
                    max(1, (upright.width * scale).toInt()),
                    max(1, (upright.height * scale).toInt()),
                    true,
                )
            }
            try {
                val baos = ByteArrayOutputStream(64 * 1024)
                out.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), baos)
                return CaptureResult(
                    baos.toByteArray(), out.width, out.height, cameraId,
                    encodeMs = SystemClock.elapsedRealtime() - t0,
                    crop = applied,
                )
            } finally {
                if (out !== upright) out.recycle()
            }
        } finally {
            if (upright !== src) upright.recycle()
            src.recycle()
        }
    }

    /** Crop [src] using normalized upright coords. Caller owns recycling of the result. */
    private fun cropBitmap(src: Bitmap, crop: CropRect): Bitmap {
        val c = crop.clamped()
        val left = (c.x * src.width).toInt().coerceIn(0, src.width - 1)
        val top = (c.y * src.height).toInt().coerceIn(0, src.height - 1)
        val width = (c.w * src.width).toInt().coerceIn(1, src.width - left)
        val height = (c.h * src.height).toInt().coerceIn(1, src.height - top)
        return Bitmap.createBitmap(src, left, top, width, height)
    }

    private fun encode(
        image: ImageProxy,
        quality: Int,
        maxWidth: Int?,
        maxHeight: Int?,
        cameraId: String?,
        crop: CropRect? = null,
    ): CaptureResult {
        if (image.format != ImageFormat.JPEG || image.planes.isEmpty()) {
            throw CameraOpException(CAPTURE_FAILED, "Unexpected image format ${image.format}")
        }
        val buffer = image.planes[0].buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) throw CameraOpException(CAPTURE_FAILED, "Camera returned an unreadable JPEG")

        val rotation = image.imageInfo.rotationDegrees
        val appliedCrop = crop?.clamped()
        val swap = rotation % 180 != 0
        val uprightW = if (swap) srcH else srcW
        val uprightH = if (swap) srcW else srcH

        // When cropping, max_dimension applies to the *cropped* region so the
        // AI can zoom into a ROI without downloading the full sensor image.
        val cropW = if (appliedCrop != null) max(1, (uprightW * appliedCrop.w).roundToInt()) else uprightW
        val cropH = if (appliedCrop != null) max(1, (uprightH * appliedCrop.h).roundToInt()) else uprightH
        val scale = minOf(
            1.0,
            maxWidth?.let { it.toDouble() / cropW } ?: 1.0,
            maxHeight?.let { it.toDouble() / cropH } ?: 1.0,
        )
        if (scale >= 1.0 && rotation == 0 && quality >= 95 && appliedCrop == null) {
            return CaptureResult(bytes, uprightW, uprightH, cameraId)
        }

        // Decode at a resolution that still has enough pixels for the crop+scale.
        // target is in sensor orientation before rotation.
        val targetUprightW = max(1, (cropW * scale).roundToInt())
        val targetUprightH = max(1, (cropH * scale).roundToInt())
        // Need enough source pixels so that after crop we still have target size.
        val needW = if (appliedCrop != null) max(1, (targetUprightW / appliedCrop.w).roundToInt()) else targetUprightW
        val needH = if (appliedCrop != null) max(1, (targetUprightH / appliedCrop.h).roundToInt()) else targetUprightH
        val needSrcW = if (swap) needH else needW
        val needSrcH = if (swap) needW else needH
        var sample = 1
        while (srcW / (sample * 2) >= needSrcW && srcH / (sample * 2) >= needSrcH) sample *= 2

        repeat(3) { attempt ->
            val s = sample shl attempt
            try {
                return transform(bytes, s, targetUprightW, targetUprightH, rotation, quality, cameraId, appliedCrop)
            } catch (e: OutOfMemoryError) {
                TraceLog.w(tag, "Out of memory processing ${srcW}x$srcH (sample $s); retrying smaller")
            }
        }
        throw CameraOpException(
            CAPTURE_FAILED,
            "Not enough memory to process a ${srcW}x$srcH picture; use a smaller max_dimension or tighter crop",
        )
    }

    private fun transform(
        bytes: ByteArray,
        sample: Int,
        targetW: Int,
        targetH: Int,
        rotation: Int,
        quality: Int,
        cameraId: String?,
        crop: CropRect?,
    ): CaptureResult {
        val decoded = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: throw CameraOpException(CAPTURE_FAILED, "Could not decode JPEG")
        try {
            // Rotate upright first so crop coords match what the AI saw in preview.
            val rotated = if (rotation == 0) {
                decoded
            } else {
                val m = Matrix().apply { postRotate(rotation.toFloat()) }
                Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
            }
            try {
                val cropped = if (crop != null) cropBitmap(rotated, crop) else rotated
                try {
                    val sx = min(1f, targetW.toFloat() / cropped.width)
                    val sy = min(1f, targetH.toFloat() / cropped.height)
                    val scale = min(sx, sy)
                    val out = if (scale >= 1f) {
                        cropped
                    } else {
                        Bitmap.createScaledBitmap(
                            cropped,
                            max(1, (cropped.width * scale).toInt()),
                            max(1, (cropped.height * scale).toInt()),
                            true,
                        )
                    }
                    try {
                        val baos = ByteArrayOutputStream()
                        out.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                        return CaptureResult(
                            baos.toByteArray(), out.width, out.height, cameraId, crop = crop,
                        )
                    } finally {
                        if (out !== cropped) out.recycle()
                    }
                } finally {
                    if (cropped !== rotated) cropped.recycle()
                }
            } finally {
                if (rotated !== decoded) rotated.recycle()
            }
        } finally {
            decoded.recycle()
        }
    }

    companion object {
        const val CAMERA_UNAVAILABLE = "CAMERA_UNAVAILABLE"
        const val UNSUPPORTED_CONTROL = "UNSUPPORTED_CONTROL"
        const val INVALID_ARGUMENT = "INVALID_ARGUMENT"
        const val CAPTURE_FAILED = "CAPTURE_FAILED"

        /** Longest wait for a still before the camera is considered stuck. */
        const val CAPTURE_TIMEOUT_MS = 20_000L
        const val FRAME_TIMEOUT_MS = 4_000L
        private val ANALYSIS_SIZE = Size(1280, 960)
    }
}
