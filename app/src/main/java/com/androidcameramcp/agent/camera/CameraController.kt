package com.androidcameramcp.agent.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.util.Log
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.concurrent.futures.await
import androidx.lifecycle.LifecycleOwner
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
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
 * Camera ids are CameraX/Camera2 logical camera ids. Only cameras that CameraX
 * can open are reported, so every reported id can actually be selected.
 * Must be used from the main thread (CameraX binding requirement).
 */
@androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
class CameraController(
    private val context: Context,
    private val executor: Executor,
    private val onCameraError: (String) -> Unit = {},
) {
    private val tag = "CameraController"
    private var provider: ProcessCameraProvider? = null
    private var lifecycleOwner: LifecycleOwner? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var flashMode: Int = ImageCapture.FLASH_MODE_OFF
    private var targetRotation: Int = Surface.ROTATION_0
    private var orientationListener: OrientationEventListener? = null

    var activeCameraId: String? = null
        private set

    data class CaptureResult(
        val jpeg: ByteArray,
        val width: Int,
        val height: Int,
        val cameraId: String?,
    )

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
        val owner = lifecycleOwner
        camera?.let { cam ->
            try {
                if (cam.cameraInfo.hasFlashUnit()) cam.cameraControl.enableTorch(false)
            } catch (_: Exception) {
            }
            if (owner != null) cam.cameraInfo.cameraState.removeObservers(owner)
        }
        provider?.unbindAll()
        camera = null
        imageCapture = null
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

        camera?.cameraInfo?.cameraState?.removeObservers(owner)
        p.unbindAll()
        camera = null
        imageCapture = null

        val ic = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setJpegQuality(95)
            .setFlashMode(if (info.hasFlashUnit()) flashMode else ImageCapture.FLASH_MODE_OFF)
            .setTargetRotation(targetRotation)
            .build()
        val selector = CameraSelector.Builder()
            .addCameraFilter { infos -> infos.filter { idOf(it) == id } }
            .build()

        val cam = p.bindToLifecycle(owner, selector, ic)
        cam.cameraInfo.cameraState.observe(owner) { state ->
            state.error?.let { err ->
                val msg = "Camera $id error code ${err.code}"
                Log.w(tag, msg, err.cause)
                onCameraError(msg)
            }
        }
        camera = cam
        imageCapture = ic
        activeCameraId = id
        Log.i(tag, "Camera bound id=$id")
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
            withTimeoutOrNull(timeoutMs) { await() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(tag, "Camera control did not complete: ${e.message}")
            null
        }

    // ---- Capture ----

    /**
     * Capture a still. The result fits within maxWidth x maxHeight (either may
     * be null), keeps the aspect ratio, is never upscaled, and has the pixels
     * rotated upright so it does not depend on EXIF orientation.
     */
    suspend fun capture(quality: Int, maxWidth: Int?, maxHeight: Int?): CaptureResult {
        val ic = imageCapture ?: throw CameraOpException(CAMERA_UNAVAILABLE, "Camera is not open")
        ic.targetRotation = targetRotation
        val cameraId = activeCameraId

        val image: ImageProxy = suspendCancellableCoroutine { cont ->
            ic.takePicture(executor, object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    if (cont.isActive) cont.resume(image) else image.close()
                }

                override fun onError(exception: ImageCaptureException) {
                    if (cont.isActive) {
                        cont.resumeWithException(
                            CameraOpException(CAPTURE_FAILED, exception.message ?: "capture error")
                        )
                    }
                }
            })
        }
        return withContext(Dispatchers.Default) {
            try {
                encode(image, quality.coerceIn(1, 100), maxWidth, maxHeight, cameraId)
            } finally {
                image.close()
            }
        }
    }

    private fun encode(
        image: ImageProxy,
        quality: Int,
        maxWidth: Int?,
        maxHeight: Int?,
        cameraId: String?,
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
        val swap = rotation % 180 != 0
        val uprightW = if (swap) srcH else srcW
        val uprightH = if (swap) srcW else srcH
        val scale = minOf(
            1.0,
            maxWidth?.let { it.toDouble() / uprightW } ?: 1.0,
            maxHeight?.let { it.toDouble() / uprightH } ?: 1.0,
        )
        if (scale >= 1.0 && rotation == 0 && quality >= 95) {
            return CaptureResult(bytes, uprightW, uprightH, cameraId)
        }

        // Target size in sensor (unrotated) orientation.
        val targetW = max(1, (srcW * scale).roundToInt())
        val targetH = max(1, (srcH * scale).roundToInt())
        var sample = 1
        while (srcW / (sample * 2) >= targetW && srcH / (sample * 2) >= targetH) sample *= 2

        val decoded = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: throw CameraOpException(CAPTURE_FAILED, "Could not decode JPEG")

        val matrix = Matrix().apply {
            postScale(targetW.toFloat() / decoded.width, targetH.toFloat() / decoded.height)
            if (rotation != 0) postRotate(rotation.toFloat())
        }
        val out = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (out !== decoded) decoded.recycle()
        val baos = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, quality, baos)
        val result = CaptureResult(baos.toByteArray(), out.width, out.height, cameraId)
        out.recycle()
        return result
    }

    companion object {
        const val CAMERA_UNAVAILABLE = "CAMERA_UNAVAILABLE"
        const val UNSUPPORTED_CONTROL = "UNSUPPORTED_CONTROL"
        const val INVALID_ARGUMENT = "INVALID_ARGUMENT"
        const val CAPTURE_FAILED = "CAPTURE_FAILED"
    }
}
