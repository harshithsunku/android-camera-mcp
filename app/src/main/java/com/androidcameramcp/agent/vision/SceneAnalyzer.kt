package com.androidcameramcp.agent.vision

import android.graphics.Bitmap
import android.graphics.Rect
import com.androidcameramcp.agent.log.TraceLog
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Lightweight on-device scene analysis so the AI gets structured signals
 * (OCR, barcodes, exposure/sharpness) without downloading a large image.
 *
 * Bounding boxes are normalized 0..1 in upright bitmap coordinates — the same
 * space as [CameraController.CropRect] — so the AI can pass them straight to
 * camera_capture(crop_*).
 */
class SceneAnalyzer {

    private val tag = "Vision"
    private val textRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }
    private val barcodeScanner by lazy {
        BarcodeScanning.getClient()
    }

    data class Options(
        val ocr: Boolean = true,
        val barcodes: Boolean = true,
        val stats: Boolean = true,
        /** Max text blocks returned (largest first). */
        val maxTextBlocks: Int = 40,
    )

    /**
     * Analyze [bitmap] (already upright). Never throws to the caller for ML
     * failures: missing results are empty lists and a warning is logged.
     */
    suspend fun analyze(bitmap: Bitmap, options: Options = Options()): JSONObject =
        withContext(Dispatchers.Default) {
            val t0 = System.currentTimeMillis()
            val w = bitmap.width
            val h = bitmap.height
            coroutineScope {
                val textJob = async {
                    if (options.ocr) runOcr(bitmap, w, h, options.maxTextBlocks) else emptyList()
                }
                val barcodeJob = async {
                    if (options.barcodes) runBarcodes(bitmap, w, h) else emptyList()
                }
                val statsJob = async {
                    if (options.stats) imageStats(bitmap) else null
                }
                val texts = textJob.await()
                val barcodes = barcodeJob.await()
                val stats = statsJob.await()
                val ms = System.currentTimeMillis() - t0
                TraceLog.i(
                    tag,
                    "analyze ${w}x$h: ${texts.size} text, ${barcodes.size} barcodes, ${ms}ms",
                )
                JSONObject().apply {
                    put("width", w)
                    put("height", h)
                    put("analyze_ms", ms)
                    put("text_blocks", JSONArray().also { arr -> texts.forEach { arr.put(it) } })
                    put("text", texts.joinToString("\n") { it.getString("text") })
                    put("barcodes", JSONArray().also { arr -> barcodes.forEach { arr.put(it) } })
                    if (stats != null) put("stats", stats)
                    put(
                        "summary",
                        buildSummary(texts, barcodes, stats),
                    )
                }
            }
        }

    private suspend fun runOcr(
        bitmap: Bitmap,
        imgW: Int,
        imgH: Int,
        maxBlocks: Int,
    ): List<JSONObject> = try {
        val image = InputImage.fromBitmap(bitmap, 0)
        val result = textRecognizer.process(image).await()
        result.textBlocks
            .mapNotNull { block ->
                val box = block.boundingBox ?: return@mapNotNull null
                val text = block.text.trim()
                if (text.isEmpty()) return@mapNotNull null
                boxToJson(text, box, imgW, imgH, "text")
            }
            .sortedByDescending { it.optDouble("area", 0.0) }
            .take(maxBlocks.coerceIn(1, 100))
    } catch (e: Exception) {
        TraceLog.w(tag, "OCR failed: ${e.message}")
        emptyList()
    }

    private suspend fun runBarcodes(bitmap: Bitmap, imgW: Int, imgH: Int): List<JSONObject> = try {
        val image = InputImage.fromBitmap(bitmap, 0)
        val codes = barcodeScanner.process(image).await()
        codes.mapNotNull { code ->
            val raw = code.rawValue?.trim().orEmpty()
            if (raw.isEmpty()) return@mapNotNull null
            val box = code.boundingBox
            val obj = JSONObject().apply {
                put("text", raw)
                put("format", formatName(code.format))
                put("value_type", valueTypeName(code.valueType))
            }
            if (box != null) {
                val n = normalize(box, imgW, imgH)
                obj.put("x", n[0])
                obj.put("y", n[1])
                obj.put("w", n[2])
                obj.put("h", n[3])
                obj.put("area", n[2] * n[3])
            }
            obj
        }
    } catch (e: Exception) {
        TraceLog.w(tag, "Barcode scan failed: ${e.message}")
        emptyList()
    }

    /**
     * Cheap exposure / sharpness hints so the AI can decide torch, refocus, or
     * move closer without another full vision round-trip.
     */
    private fun imageStats(bitmap: Bitmap): JSONObject {
        val stepX = max(1, bitmap.width / 64)
        val stepY = max(1, bitmap.height / 64)
        var sum = 0.0
        var sumSq = 0.0
        var n = 0
        var edgeAcc = 0.0
        var edgeN = 0
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val p = bitmap.getPixel(x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                // Rec. 601 luma
                val yv = 0.299 * r + 0.587 * g + 0.114 * b
                sum += yv
                sumSq += yv * yv
                n++
                if (x + stepX < bitmap.width && y + stepY < bitmap.height) {
                    val p2 = bitmap.getPixel(x + stepX, y)
                    val p3 = bitmap.getPixel(x, y + stepY)
                    val y2 = 0.299 * ((p2 shr 16) and 0xFF) + 0.587 * ((p2 shr 8) and 0xFF) + 0.114 * (p2 and 0xFF)
                    val y3 = 0.299 * ((p3 shr 16) and 0xFF) + 0.587 * ((p3 shr 8) and 0xFF) + 0.114 * (p3 and 0xFF)
                    edgeAcc += kotlin.math.abs(yv - y2) + kotlin.math.abs(yv - y3)
                    edgeN++
                }
                x += stepX
            }
            y += stepY
        }
        val mean = if (n > 0) sum / n else 0.0
        val variance = if (n > 0) (sumSq / n) - mean * mean else 0.0
        val std = sqrt(max(0.0, variance))
        val sharpness = if (edgeN > 0) edgeAcc / edgeN else 0.0
        val exposure = when {
            mean < 40 -> "dark"
            mean > 210 -> "bright"
            else -> "ok"
        }
        val focusHint = when {
            sharpness < 8 -> "blurry"
            sharpness < 18 -> "soft"
            else -> "sharp"
        }
        return JSONObject().apply {
            put("brightness", (mean / 255.0 * 1000).roundToInt() / 1000.0)
            put("contrast", (std / 255.0 * 1000).roundToInt() / 1000.0)
            put("sharpness", (sharpness * 100).roundToInt() / 100.0)
            put("exposure", exposure)
            put("focus", focusHint)
            put(
                "hints",
                JSONArray().also { arr ->
                    if (exposure == "dark") arr.put("scene looks dark — try torch=true or higher exposure_compensation")
                    if (exposure == "bright") arr.put("scene looks overexposed — lower exposure_compensation or avoid torch")
                    if (focusHint == "blurry") arr.put("image looks blurry — refocus (focus_mode=auto) or hold the phone steady")
                    if (focusHint == "soft") arr.put("image looks soft — consider focus_mode=auto before capture")
                },
            )
        }
    }

    private fun boxToJson(text: String, box: Rect, imgW: Int, imgH: Int, kind: String): JSONObject {
        val n = normalize(box, imgW, imgH)
        return JSONObject().apply {
            put("text", text)
            put("kind", kind)
            put("x", n[0])
            put("y", n[1])
            put("w", n[2])
            put("h", n[3])
            put("area", n[2] * n[3])
        }
    }

    /** left, top, width, height as 0..1 fractions. */
    private fun normalize(box: Rect, imgW: Int, imgH: Int): DoubleArray {
        val l = box.left.coerceIn(0, imgW - 1).toDouble() / imgW
        val t = box.top.coerceIn(0, imgH - 1).toDouble() / imgH
        val r = box.right.coerceIn(1, imgW).toDouble() / imgW
        val b = box.bottom.coerceIn(1, imgH).toDouble() / imgH
        val w = max(0.01, min(1.0, r - l))
        val h = max(0.01, min(1.0, b - t))
        return doubleArrayOf(
            (l * 10000).roundToInt() / 10000.0,
            (t * 10000).roundToInt() / 10000.0,
            (w * 10000).roundToInt() / 10000.0,
            (h * 10000).roundToInt() / 10000.0,
        )
    }

    private fun buildSummary(
        texts: List<JSONObject>,
        barcodes: List<JSONObject>,
        stats: JSONObject?,
    ): String {
        val parts = mutableListOf<String>()
        if (texts.isNotEmpty()) {
            val joined = texts.take(12).joinToString(" | ") {
                it.getString("text").replace("\n", " ").take(80)
            }
            parts.add("text(${texts.size}): $joined")
        } else {
            parts.add("text: (none)")
        }
        if (barcodes.isNotEmpty()) {
            parts.add(
                "barcodes: " + barcodes.joinToString(", ") {
                    "${it.optString("format")}:${it.optString("text").take(40)}"
                },
            )
        }
        stats?.let {
            parts.add(
                "stats: exposure=${it.optString("exposure")} focus=${it.optString("focus")} " +
                    "brightness=${it.optDouble("brightness")}",
            )
        }
        return parts.joinToString(" · ")
    }

    private fun formatName(format: Int): String = when (format) {
        Barcode.FORMAT_QR_CODE -> "qr"
        Barcode.FORMAT_AZTEC -> "aztec"
        Barcode.FORMAT_DATA_MATRIX -> "data_matrix"
        Barcode.FORMAT_PDF417 -> "pdf417"
        Barcode.FORMAT_CODE_128 -> "code128"
        Barcode.FORMAT_CODE_39 -> "code39"
        Barcode.FORMAT_CODE_93 -> "code93"
        Barcode.FORMAT_CODABAR -> "codabar"
        Barcode.FORMAT_EAN_13 -> "ean13"
        Barcode.FORMAT_EAN_8 -> "ean8"
        Barcode.FORMAT_ITF -> "itf"
        Barcode.FORMAT_UPC_A -> "upc_a"
        Barcode.FORMAT_UPC_E -> "upc_e"
        else -> "unknown"
    }

    private fun valueTypeName(type: Int): String = when (type) {
        Barcode.TYPE_URL -> "url"
        Barcode.TYPE_WIFI -> "wifi"
        Barcode.TYPE_CONTACT_INFO -> "contact"
        Barcode.TYPE_EMAIL -> "email"
        Barcode.TYPE_PHONE -> "phone"
        Barcode.TYPE_SMS -> "sms"
        Barcode.TYPE_TEXT -> "text"
        Barcode.TYPE_PRODUCT -> "product"
        Barcode.TYPE_GEO -> "geo"
        Barcode.TYPE_CALENDAR_EVENT -> "calendar"
        Barcode.TYPE_DRIVER_LICENSE -> "driver_license"
        else -> "unknown"
    }

    fun close() {
        try {
            textRecognizer.close()
        } catch (_: Exception) {
        }
        try {
            barcodeScanner.close()
        } catch (_: Exception) {
        }
    }
}
