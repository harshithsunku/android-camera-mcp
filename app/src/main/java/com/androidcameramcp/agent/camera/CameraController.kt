package com.androidcameramcp.agent.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Log
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * CameraX wrapper with capability discovery and advanced controls.
 */
class CameraController(
    private val context: Context,
    private val executor: Executor,
) {
    private val tag = "CameraController"
    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null
    private var provider: ProcessCameraProvider? = null
    private var boundFacing: Int = CameraSelector.LENS_FACING_BACK
    private var currentFlashMode: Int = ImageCapture.FLASH_MODE_OFF

    data class CaptureResult(
        val jpeg: ByteArray,
        val width: Int,
        val height: Int,
    )

    fun discoverCapabilities(): JSONObject {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val ids = cm.cameraIdList
        val controls = mutableSetOf<String>()
        var maxW = 0
        var maxH = 0
        var minZoom = 1.0
        var maxZoom = 1.0
        var aeMin = 0
        var aeMax = 0
        val cameraDetails = JSONArray()

        for (id in ids) {
            try {
                val chars = cm.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                val facingStr = when (facing) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "front"
                    CameraCharacteristics.LENS_FACING_BACK -> "back"
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
                    else -> "unknown"
                }

                val maxDigital = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
                if (maxDigital != null && maxDigital > 1f) {
                    controls.add("zoom")
                    if (maxDigital > maxZoom) maxZoom = maxDigital.toDouble()
                }

                val flash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)
                if (flash == true) {
                    controls.add("torch")
                    controls.add("flash")
                }

                val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                if (afModes != null && afModes.isNotEmpty()) {
                    controls.add("autofocus")
                    controls.add("focus")
                }

                val aeComp = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
                if (aeComp != null) {
                    controls.add("exposure")
                    aeMin = aeComp.lower
                    aeMax = aeComp.upper
                }

                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val sizes = map?.getOutputSizes(ImageFormat.JPEG)
                var camMaxW = 0
                var camMaxH = 0
                sizes?.forEach { s ->
                    if (s.width * s.height > camMaxW * camMaxH) {
                        camMaxW = s.width
                        camMaxH = s.height
                    }
                    if (s.width * s.height > maxW * maxH) {
                        maxW = s.width
                        maxH = s.height
                    }
                }

                cameraDetails.put(JSONObject().apply {
                    put("id", id)
                    put("facing", facingStr)
                    put("max_jpeg_width", camMaxW)
                    put("max_jpeg_height", camMaxH)
                    put("max_digital_zoom", maxDigital?.toDouble() ?: 1.0)
                    put("flash", flash == true)
                })
            } catch (e: Exception) {
                Log.w(tag, "Caps for $id: ${e.message}")
            }
        }

        return JSONObject().apply {
            put("camera_ids", JSONArray(ids.toList()))
            put("controls", JSONArray(controls.toList()))
            put("image_formats", JSONArray(listOf("jpeg")))
            put("max_jpeg_width", maxW)
            put("max_jpeg_height", maxH)
            put("zoom_range", JSONObject().apply {
                put("min", minZoom)
                put("max", maxZoom)
            })
            put("exposure_compensation_range", JSONObject().apply {
                put("min", aeMin)
                put("max", aeMax)
            })
            put("cameras", cameraDetails)
        }
    }

    suspend fun bind(
        lifecycleOwner: LifecycleOwner,
        lensFacing: Int = CameraSelector.LENS_FACING_BACK,
    ) {
        val future = ProcessCameraProvider.getInstance(context)
        provider = suspendCancellableCoroutine { cont ->
            future.addListener({
                try {
                    cont.resume(future.get())
                } catch (e: Exception) {
                    cont.resumeWithException(e)
                }
            }, ContextCompat.getMainExecutor(context))
        }

        val p = provider ?: return
        p.unbindAll()

        imageCapture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setJpegQuality(92)
            .setFlashMode(currentFlashMode)
            .build()

        val selector = CameraSelector.Builder()
            .requireLensFacing(lensFacing)
            .build()

        camera = p.bindToLifecycle(lifecycleOwner, selector, imageCapture)
        boundFacing = lensFacing
        Log.i(tag, "Camera bound facing=$lensFacing")
    }

    fun unbind() {
        try {
            camera?.cameraControl?.enableTorch(false)
        } catch (_: Exception) {
        }
        provider?.unbindAll()
        imageCapture = null
        camera = null
    }

    fun setZoom(ratio: Float): Float {
        val c = camera ?: return ratio
        val state = c.cameraInfo.zoomState.value ?: return ratio
        val clamped = ratio.coerceIn(state.minZoomRatio, state.maxZoomRatio)
        c.cameraControl.setZoomRatio(clamped)
        return clamped
    }

    fun setTorch(enabled: Boolean) {
        camera?.cameraControl?.enableTorch(enabled)
    }

    fun setFlashMode(mode: String) {
        currentFlashMode = when (mode.lowercase()) {
            "on" -> ImageCapture.FLASH_MODE_ON
            "auto" -> ImageCapture.FLASH_MODE_AUTO
            else -> ImageCapture.FLASH_MODE_OFF
        }
        imageCapture?.flashMode = currentFlashMode
    }

    fun setFocusMode(mode: String, distance: Float? = null) {
        val c = camera ?: return
        when (mode.lowercase()) {
            "manual" -> {
                // CameraX limited manual focus; use metering cancel as best-effort
                c.cameraControl.cancelFocusAndMetering()
            }
            "continuous", "auto" -> {
                // Trigger a single AF cycle at center by default
                // Full continuous AF is typically already active via CameraX defaults
                try {
                    val factory = androidx.camera.core.SurfaceOrientedMeteringPointFactory(1f, 1f)
                    val point = factory.createPoint(0.5f, 0.5f)
                    val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF)
                        .setAutoCancelDuration(3, TimeUnit.SECONDS)
                        .build()
                    c.cameraControl.startFocusAndMetering(action)
                } catch (e: Exception) {
                    Log.w(tag, "AF trigger failed: ${e.message}")
                }
            }
        }
    }

    fun setExposureCompensation(steps: Int) {
        val c = camera ?: return
        val state = c.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) return
        val range = state.exposureCompensationRange
        val clamped = steps.coerceIn(range.lower, range.upper)
        c.cameraControl.setExposureCompensationIndex(clamped)
    }

    fun resetExposureAuto() {
        setExposureCompensation(0)
    }

    /**
     * Switch camera by logical id. MVP maps "0"/back and "1"/front heuristically;
     * for multi-camera phones the agent may re-bind by facing.
     */
    suspend fun selectCamera(lifecycleOwner: LifecycleOwner, cameraId: String) {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val facing = try {
            val chars = cm.getCameraCharacteristics(cameraId)
            chars.get(CameraCharacteristics.LENS_FACING)
                ?: CameraSelector.LENS_FACING_BACK
        } catch (_: Exception) {
            if (cameraId == "1") CameraSelector.LENS_FACING_FRONT
            else CameraSelector.LENS_FACING_BACK
        }
        bind(lifecycleOwner, facing)
    }

    suspend fun capture(
        quality: Int = 90,
        targetWidth: Int? = null,
        targetHeight: Int? = null,
    ): CaptureResult = suspendCancellableCoroutine { cont ->
        val capture = imageCapture
        if (capture == null) {
            cont.resumeWithException(IllegalStateException("Camera not bound"))
            return@suspendCancellableCoroutine
        }

        capture.takePicture(
            executor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    try {
                        val jpeg = imageProxyToJpeg(image, quality, targetWidth, targetHeight)
                        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
                        cont.resume(
                            CaptureResult(
                                jpeg = jpeg,
                                width = opts.outWidth,
                                height = opts.outHeight,
                            )
                        )
                    } catch (e: Exception) {
                        cont.resumeWithException(e)
                    } finally {
                        image.close()
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    cont.resumeWithException(exception)
                }
            }
        )
    }

    private fun imageProxyToJpeg(
        image: ImageProxy,
        quality: Int,
        targetWidth: Int?,
        targetHeight: Int?,
    ): ByteArray {
        val planes = image.planes
        if (image.format == ImageFormat.JPEG && planes.isNotEmpty()) {
            val buffer = planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            return maybeDownscale(bytes, quality, targetWidth, targetHeight)
        }
        throw IllegalStateException("Non-JPEG ImageProxy format ${image.format} not supported in MVP")
    }

    private fun maybeDownscale(
        jpeg: ByteArray,
        quality: Int,
        targetWidth: Int?,
        targetHeight: Int?,
    ): ByteArray {
        if (targetWidth == null || targetHeight == null) return jpeg
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
        if (opts.outWidth <= targetWidth && opts.outHeight <= targetHeight) return jpeg

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(opts, targetWidth, targetHeight)
        }
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, decodeOpts) ?: return jpeg
        val scaled = Bitmap.createScaledBitmap(bmp, targetWidth, targetHeight, true)
        val baos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), baos)
        return baos.toByteArray()
    }

    private fun calculateInSampleSize(options: BitmapFactory.Options, reqW: Int, reqH: Int): Int {
        val (h, w) = options.outHeight to options.outWidth
        var inSampleSize = 1
        if (h > reqH || w > reqW) {
            var halfH = h / 2
            var halfW = w / 2
            while (halfH / inSampleSize >= reqH && halfW / inSampleSize >= reqW) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }
}
