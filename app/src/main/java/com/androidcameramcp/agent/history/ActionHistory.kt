package com.androidcameramcp.agent.history

import android.content.Context
import com.androidcameramcp.agent.AgentPrefs
import com.androidcameramcp.agent.camera.CameraController
import com.androidcameramcp.agent.log.TraceLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * App-wide manager for AI operation & capture history.
 *
 * Writes run asynchronously on a dedicated background thread so camera
 * commands and UI threads are never blocked by SQLite or JPEG disk I/O.
 * Retention is capped by [AgentPrefs.getHistoryMaxEntries] (default 200).
 */
object ActionHistory {
    private const val TAG = "History"
    private const val IMAGES_DIR = "history_images"

    private val seq = AtomicLong(0L)
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "action-history").apply { isDaemon = true }
    }

    @Volatile private var appContext: Context? = null
    @Volatile private var store: ActionHistoryStore? = null

    private val _version = MutableStateFlow(0L)
    /** Incremented whenever the history database changes. */
    val version: StateFlow<Long> = _version.asStateFlow()

    fun init(context: Context) {
        if (store != null) return
        val app = context.applicationContext
        appContext = app
        store = ActionHistoryStore(app)
        imageDir(app).mkdirs()
    }

    fun database(): ActionHistoryStore? = store

    fun imageDir(context: Context): File = File(context.applicationContext.filesDir, IMAGES_DIR)

    fun imageFile(context: Context, filename: String): File = File(imageDir(context), filename)

    /**
     * Record one completed operation (and optionally its JPEG image) asynchronously.
     */
    fun record(
        action: String,
        source: String,
        requestId: String?,
        ok: Boolean,
        errorCode: String?,
        durationMs: Long,
        cameraId: String?,
        image: CameraController.CaptureResult?,
        paramsSummary: String?,
        detail: String?,
    ) {
        val ctx = appContext ?: return
        val db = store ?: return
        if (!AgentPrefs.isHistoryEnabled(ctx)) return

        val saveImage = image != null && (
            action == "capture" ||
                action == "test_capture" ||
                AgentPrefs.isSavePreviewImages(ctx)
            )
        val jpegCopy = if (saveImage && image != null) image.jpeg else null
        val imgW = image?.width ?: 0
        val imgH = image?.height ?: 0
        val imgCam = cameraId ?: image?.cameraId
        val ts = System.currentTimeMillis()

        writer.execute {
            try {
                var filename: String? = null
                var bytes = 0
                if (jpegCopy != null && jpegCopy.isNotEmpty()) {
                    val dir = imageDir(ctx)
                    dir.mkdirs()
                    val name = "h_${ts}_${seq.incrementAndGet()}.jpg"
                    val out = File(dir, name)
                    out.writeBytes(jpegCopy)
                    filename = name
                    bytes = jpegCopy.size
                }
                db.insert(
                    ActionHistoryStore.NewEntry(
                        ts = ts,
                        action = action,
                        source = source,
                        requestId = requestId,
                        ok = ok,
                        errorCode = errorCode,
                        durationMs = durationMs,
                        cameraId = imgCam,
                        width = imgW,
                        height = imgH,
                        imageBytes = bytes,
                        imageFile = filename,
                        paramsSummary = paramsSummary?.takeIf { it.isNotBlank() },
                        detail = detail?.takeIf { it.isNotBlank() },
                    )
                )
                val maxEntries = AgentPrefs.getHistoryMaxEntries(ctx)
                val pruned = db.pruneToMax(maxEntries)
                deleteFiles(ctx, pruned)
                _version.value = _version.value + 1
            } catch (e: Exception) {
                TraceLog.w(TAG, "Failed to save history entry ($action): ${e.message}")
            }
        }
    }

    /** Update max retention limit and prune older entries + image files immediately. */
    fun applyMaxEntries(context: Context, maxEntries: Int, onDone: ((Int) -> Unit)? = null) {
        val clamped = AgentPrefs.setHistoryMaxEntries(context, maxEntries)
        val db = store
        if (db == null) {
            onDone?.invoke(clamped)
            return
        }
        val app = context.applicationContext
        writer.execute {
            try {
                val pruned = db.pruneToMax(clamped)
                deleteFiles(app, pruned)
                _version.value = _version.value + 1
            } catch (e: Exception) {
                TraceLog.w(TAG, "Prune failed: ${e.message}")
            } finally {
                onDone?.invoke(clamped)
            }
        }
    }

    fun deleteEntry(context: Context, id: Long, onDone: (() -> Unit)? = null) {
        val db = store ?: return
        val app = context.applicationContext
        writer.execute {
            try {
                val file = db.deleteById(id)
                if (file != null) deleteFiles(app, listOf(file))
                _version.value = _version.value + 1
            } catch (e: Exception) {
                TraceLog.w(TAG, "Delete entry $id failed: ${e.message}")
            } finally {
                onDone?.invoke()
            }
        }
    }

    fun clearAll(context: Context, onDone: (() -> Unit)? = null) {
        val db = store ?: return
        val app = context.applicationContext
        writer.execute {
            try {
                val files = db.clear()
                deleteFiles(app, files)
                // Also remove any orphaned files in the history images folder
                imageDir(app).listFiles()?.forEach { f ->
                    try {
                        f.delete()
                    } catch (_: Exception) {
                    }
                }
                _version.value = _version.value + 1
            } catch (e: Exception) {
                TraceLog.w(TAG, "Clear history failed: ${e.message}")
            } finally {
                onDone?.invoke()
            }
        }
    }

    private fun deleteFiles(context: Context, names: List<String>) {
        if (names.isEmpty()) return
        val dir = imageDir(context)
        for (name in names) {
            try {
                File(dir, name).delete()
            } catch (_: Exception) {
            }
        }
    }
}
