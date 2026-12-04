package com.androidcameramcp.agent.agent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.os.SystemClock
import com.androidcameramcp.agent.camera.CameraController
import com.androidcameramcp.agent.camera.CameraOpException
import com.androidcameramcp.agent.log.TraceLog
import com.androidcameramcp.agent.vision.NormPoint
import com.androidcameramcp.agent.vision.NormRect
import com.androidcameramcp.agent.vision.ml.Detection2D
import com.androidcameramcp.agent.vision.ml.HandInfo
import com.androidcameramcp.agent.vision.ml.MlCapabilityProbe
import com.androidcameramcp.agent.vision.ml.MlEngine
import com.androidcameramcp.agent.vision.ml.ModelCatalog
import com.androidcameramcp.agent.vision.ml.ModelStore
import com.androidcameramcp.agent.vision.ml.SegMask
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Glue between the agent protocol and the optional on-device models:
 * model management (`ml` action), detections for `analyze`, face blur,
 * object cut-out, and waits driven by hands / gestures.
 */
class MlOps(private val context: Context, private val camera: CameraController) {
    private val tag = "MlOps"
    val store = ModelStore(context)
    val engine = MlEngine(context, store)

    /** Compact summary for the capabilities message. */
    fun capabilitiesJson(): JSONObject {
        val p = MlCapabilityProbe.profile(context)
        return JSONObject().apply {
            put("tier", p.tier.label)
            put("ready", JSONArray(ModelCatalog.ALL.filter { store.isEnabled(it) && store.isReady(it) }.map { it.id }))
            put("always_blur_faces", store.alwaysBlurFaces)
        }
    }

    // ---- ml action ----

    /** op: status | enable | disable | download | benchmark | delete | blur_faces. */
    suspend fun manage(params: JSONObject): JSONObject {
        val op = params.optString("op", "status").lowercase()
        if (op == "status") return engine.status()
        if (op == "blur_faces") {
            val on = params.optBoolean("enabled", true)
            if (on) requireModel(ModelCatalog.FACES)
            store.alwaysBlurFaces = on
            return engine.status()
        }
        val id = params.optString("model", "")
        val spec = ModelCatalog.byId(id)
            ?: throw CameraOpException("INVALID_ARGUMENT", "Unknown model '$id'. Known: ${ModelCatalog.ALL.map { it.id }}")
        when (op) {
            "enable" -> {
                if (!store.isReady(spec)) store.download(spec)
                store.setEnabled(spec, true)
                if (store.benchmark(spec) == null && params.optBoolean("benchmark", true)) {
                    try {
                        engine.benchmark(spec)
                    } catch (e: CameraOpException) {
                        TraceLog.w(tag, "Benchmark of ${spec.id} failed: ${e.message}")
                    }
                }
            }
            "disable" -> {
                store.setEnabled(spec, false)
                engine.unloadAll()
            }
            "download" -> store.download(spec)
            "benchmark" -> engine.benchmark(spec)
            "delete" -> {
                engine.unloadAll()
                store.delete(spec)
                if (spec == ModelCatalog.FACES) store.alwaysBlurFaces = false
            }
            else -> throw CameraOpException(
                "INVALID_ARGUMENT",
                "op must be status | enable | disable | download | benchmark | delete | blur_faces",
            )
        }
        return engine.status()
    }

    private fun requireModel(spec: com.androidcameramcp.agent.vision.ml.ModelSpec) {
        if (!store.isEnabled(spec) || !store.isReady(spec)) {
            throw CameraOpException(
                "ML_NOT_ENABLED",
                "Model '${spec.id}' must be enabled first: camera_ml(action=\"enable\", model=\"${spec.id}\")",
            )
        }
    }

    // ---- analyze: detections ----

    /** Run the requested detectors on an analysed bitmap; coordinates are 0..1 of that bitmap. */
    suspend fun detect(bitmap: Bitmap, kinds: List<String>): JSONObject {
        val out = JSONObject()
        for (kind in kinds.map { it.trim().lowercase() }.distinct()) {
            val t0 = SystemClock.elapsedRealtime()
            when (kind) {
                "hands", "gestures" -> out.put("hands", JSONArray(engine.hands(bitmap).map { handJson(it) }))
                "faces" -> out.put("faces", JSONArray(engine.faces(bitmap).map { detJson(it) }))
                "objects" -> out.put("objects", JSONArray(engine.objects(bitmap).map { detJson(it) }))
                else -> throw CameraOpException("INVALID_ARGUMENT", "detect items must be hands | faces | objects")
            }
            out.put("${kind}_ms", SystemClock.elapsedRealtime() - t0)
        }
        return out
    }

    // ---- face blur ----

    /** True when images must be blurred: asked for, or the "always blur faces" setting is on. */
    fun wantsBlur(params: JSONObject): Boolean =
        params.optBoolean("privacy_blur", false) ||
            (store.alwaysBlurFaces && store.isEnabled(ModelCatalog.FACES) && store.isReady(ModelCatalog.FACES))

    /** Pixelate every detected face in a JPEG. Returns the new JPEG and the face count. */
    suspend fun blurFaces(jpeg: ByteArray, quality: Int): Pair<ByteArray, Int> {
        requireModel(ModelCatalog.FACES)
        val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            ?: throw CameraOpException("CAPTURE_FAILED", "Could not decode image for face blur")
        val bmp = src.copy(Bitmap.Config.ARGB_8888, true).also { src.recycle() }
        try {
            val faces = engine.faces(bmp)
            if (faces.isEmpty()) return jpeg to 0
            withContext(Dispatchers.Default) {
                val canvas = Canvas(bmp)
                for (f in faces) {
                    val r = expand(f.box, 0.2f).toRect(bmp.width, bmp.height)
                    if (r.width() < 2 || r.height() < 2) continue
                    val region = Bitmap.createBitmap(bmp, r.left, r.top, r.width(), r.height())
                    val small = Bitmap.createScaledBitmap(region, max(1, r.width() / 16), max(1, r.height() / 16), true)
                    canvas.drawBitmap(small, null, r, Paint())
                    small.recycle()
                    region.recycle()
                }
            }
            return encode(bmp, quality) to faces.size
        } finally {
            bmp.recycle()
        }
    }

    // ---- cut-out ----

    /**
     * Isolate the object at [point] (0..1 of the captured image) and replace
     * the background. Returns metadata and the composed image.
     */
    suspend fun cutout(
        image: Bitmap,
        point: NormPoint,
        background: String,
        tight: Boolean,
        quality: Int,
    ): Pair<JSONObject, CameraController.CaptureResult> {
        requireModel(ModelCatalog.SEGMENTER)
        val t0 = SystemClock.elapsedRealtime()
        val mask = engine.segmentAt(image, point)
        val segMs = SystemClock.elapsedRealtime() - t0
        return withContext(Dispatchers.Default) {
            val w = image.width
            val h = image.height
            val alpha = maskBitmap(mask, w, h)
            val box = maskBox(mask)
                ?: throw CameraOpException("ML_FAILED", "Nothing was segmented at that point; try a point on the object itself")
            val area = mask.values.count { it >= 0.5f }.toDouble() / mask.values.size
            val composed = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(composed)
            when (background) {
                "black" -> canvas.drawColor(Color.BLACK)
                "blur" -> {
                    val small = Bitmap.createScaledBitmap(image, max(1, w / 24), max(1, h / 24), true)
                    canvas.drawBitmap(small, null, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
                    small.recycle()
                }
                "dim" -> {
                    canvas.drawBitmap(image, 0f, 0f, null)
                    canvas.drawColor(Color.argb(170, 0, 0, 0))
                }
                else -> canvas.drawColor(Color.WHITE)
            }
            // Foreground = image with the mask as alpha, drawn over the background.
            val fg = image.copy(Bitmap.Config.ARGB_8888, true)
            Canvas(fg).drawBitmap(alpha, 0f, 0f, Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) })
            canvas.drawBitmap(fg, 0f, 0f, null)
            fg.recycle()
            alpha.recycle()
            val out = if (tight) {
                val r = expand(box, 0.08f).toRect(w, h)
                Bitmap.createBitmap(composed, r.left, r.top, max(1, r.width()), max(1, r.height())).also {
                    if (it !== composed) composed.recycle()
                }
            } else {
                composed
            }
            val result = CameraController.CaptureResult(
                encode(out, quality), out.width, out.height, camera.activeCameraId,
            )
            out.recycle()
            val meta = JSONObject().apply {
                put("object_box", rectJson(box))
                put("area_fraction", round3(area))
                put("point", JSONObject().put("x", round3(point.x.toDouble())).put("y", round3(point.y.toDouble())))
                put("background", background)
                put("tight", tight)
                put("segment_ms", segMs)
            }
            meta to result
        }
    }

    // ---- waits on hands ----

    /**
     * mode: hands_clear (no hand visible for [stableMs]), gesture (a hand shows
     * [gesture]), pointing (a pointing finger held still for [stableMs]).
     * Returns metadata and the last frame (with the pointed spot marked).
     */
    suspend fun waitHands(
        mode: String,
        gesture: String,
        stableMs: Long,
        timeoutMs: Long,
        includeImage: Boolean,
        maxDimension: Int,
        quality: Int,
    ): Pair<JSONObject, CameraController.CaptureResult?> {
        requireModel(ModelCatalog.GESTURES)
        val start = SystemClock.elapsedRealtime()
        var since: Long? = null
        var lastTip: NormPoint? = null
        var checks = 0
        var last: Bitmap? = null
        var lastHands: List<HandInfo> = emptyList()
        var reason = "timeout"
        try {
            while (SystemClock.elapsedRealtime() - start < timeoutMs) {
                val bmp = camera.grabBitmap(maxDimension)
                last?.recycle()
                last = bmp
                val hands = engine.hands(bmp)
                lastHands = hands
                checks++
                val now = SystemClock.elapsedRealtime()
                val met = when (mode) {
                    "hands_clear" -> hands.isEmpty()
                    "gesture" -> hands.any { it.gesture.equals(gesture, ignoreCase = true) && it.gestureScore >= 0.6f }
                    else -> {
                        val p = hands.firstOrNull { it.pointing }
                        val steady = p != null && lastTip?.let { hypot((it.x - p.indexTip.x).toDouble(), (it.y - p.indexTip.y).toDouble()) < 0.03 } == true
                        lastTip = p?.indexTip
                        p != null && (steady || stableMs <= 0)
                    }
                }
                if (met) {
                    if (since == null) since = now
                    val needed = if (mode == "gesture") 0L else stableMs
                    if (now - since!! >= needed) {
                        reason = mode
                        break
                    }
                } else {
                    since = null
                }
                delay(120)
            }
            val elapsed = SystemClock.elapsedRealtime() - start
            val pointing = lastHands.firstOrNull { it.pointing }
            val meta = JSONObject().apply {
                put("triggered", reason != "timeout")
                put("reason", reason)
                put("mode", mode)
                put("elapsed_ms", elapsed)
                put("checks", checks)
                put("hands", JSONArray(lastHands.map { handJson(it) }))
                if (mode == "pointing" && pointing != null) {
                    put("point", JSONObject().put("x", round3(pointing.indexTip.x.toDouble())).put("y", round3(pointing.indexTip.y.toDouble())))
                }
                if (mode == "gesture") put("gesture", gesture)
            }
            val img = last
            if (!includeImage || img == null) return meta to null
            val image = withContext(Dispatchers.Default) {
                val marked = img.copy(Bitmap.Config.ARGB_8888, true)
                if (pointing != null) {
                    val c = Canvas(marked)
                    val r = max(8f, min(marked.width, marked.height) * 0.035f)
                    val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.rgb(255, 40, 40)
                        style = Paint.Style.STROKE
                        strokeWidth = r / 3
                    }
                    c.drawCircle(pointing.indexTip.x * marked.width, pointing.indexTip.y * marked.height, r, ring)
                }
                CameraController.CaptureResult(encode(marked, quality), marked.width, marked.height, camera.activeCameraId)
                    .also { marked.recycle() }
            }
            return meta to image
        } finally {
            last?.recycle()
        }
    }

    // ---- helpers ----

    private fun handJson(h: HandInfo) = JSONObject().apply {
        put("handedness", h.handedness)
        put("score", round3(h.score.toDouble()))
        put("gesture", h.gesture ?: JSONObject.NULL)
        put("gesture_score", round3(h.gestureScore.toDouble()))
        put("box", rectJson(h.box))
        put("index_tip", JSONObject().put("x", round3(h.indexTip.x.toDouble())).put("y", round3(h.indexTip.y.toDouble())))
        put("pointing", h.pointing)
    }

    private fun detJson(d: Detection2D) = JSONObject().apply {
        put("label", d.label ?: JSONObject.NULL)
        put("score", round3(d.score.toDouble()))
        put("box", rectJson(d.box))
    }

    /** Mask (any size) -> ALPHA bitmap at w x h, smoothly scaled. */
    private fun maskBitmap(mask: SegMask, w: Int, h: Int): Bitmap {
        val pixels = IntArray(mask.width * mask.height) { i ->
            val a = (mask.values[i] * 255f).roundToInt().coerceIn(0, 255)
            Color.argb(a, 255, 255, 255)
        }
        val small = Bitmap.createBitmap(pixels, mask.width, mask.height, Bitmap.Config.ARGB_8888)
        val scaled = Bitmap.createScaledBitmap(small, w, h, true)
        if (scaled !== small) small.recycle()
        return scaled
    }

    private fun maskBox(mask: SegMask): NormRect? {
        var minX = mask.width
        var minY = mask.height
        var maxX = -1
        var maxY = -1
        for (y in 0 until mask.height) for (x in 0 until mask.width) {
            if (mask.values[y * mask.width + x] >= 0.5f) {
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
        if (maxX < 0) return null
        return NormRect(
            minX.toFloat() / mask.width, minY.toFloat() / mask.height,
            (maxX - minX + 1).toFloat() / mask.width, (maxY - minY + 1).toFloat() / mask.height,
        )
    }

    private fun expand(r: NormRect, by: Float): NormRect {
        val dx = r.w * by
        val dy = r.h * by
        val x = (r.x - dx).coerceAtLeast(0f)
        val y = (r.y - dy).coerceAtLeast(0f)
        return NormRect(x, y, min(1f - x, r.w + 2 * dx), min(1f - y, r.h + 2 * dy))
    }

    private fun NormRect.toRect(w: Int, h: Int) = Rect(
        (x * w).toInt().coerceIn(0, w - 1),
        (y * h).toInt().coerceIn(0, h - 1),
        ((x + this.w) * w).toInt().coerceIn(1, w),
        ((y + this.h) * h).toInt().coerceIn(1, h),
    )

    private fun encode(bmp: Bitmap, quality: Int): ByteArray {
        val baos = ByteArrayOutputStream(256 * 1024)
        bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), baos)
        return baos.toByteArray()
    }

    private fun rectJson(r: NormRect) = JSONObject()
        .put("x", round3(r.x.toDouble()))
        .put("y", round3(r.y.toDouble()))
        .put("w", round3(r.w.toDouble()))
        .put("h", round3(r.h.toDouble()))

    private fun round3(v: Double) = Math.round(v * 1000) / 1000.0

    fun close() = engine.close()
}
