package com.androidcameramcp.agent.history

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * SQLite store for AI operation & capture history (databases/history.db).
 *
 * Image JPEGs are saved as files under files/history_images/ and referenced
 * by [Entry.imageFile]. Whenever rows are pruned or deleted, the caller removes
 * the returned filenames from disk.
 */
class ActionHistoryStore(context: Context) :
    SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    init {
        setWriteAheadLoggingEnabled(true)
    }

    enum class Filter { ALL, IMAGES, CONTROLS, ERRORS }

    data class NewEntry(
        val ts: Long,
        val action: String,
        val source: String,
        val requestId: String?,
        val ok: Boolean,
        val errorCode: String?,
        val durationMs: Long,
        val cameraId: String?,
        val width: Int,
        val height: Int,
        val imageBytes: Int,
        val imageFile: String?,
        val paramsSummary: String?,
        val detail: String?,
    )

    data class Entry(
        val id: Long,
        val ts: Long,
        val action: String,
        val source: String,
        val requestId: String?,
        val ok: Boolean,
        val errorCode: String?,
        val durationMs: Long,
        val cameraId: String?,
        val width: Int,
        val height: Int,
        val imageBytes: Int,
        val imageFile: String?,
        val paramsSummary: String?,
        val detail: String?,
    ) {
        val hasImage: Boolean get() = !imageFile.isNullOrEmpty()
    }

    data class Stats(
        val totalCount: Long,
        val imageCount: Long,
        val totalImageBytes: Long,
    )

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ts INTEGER NOT NULL,
                action TEXT NOT NULL,
                source TEXT NOT NULL,
                request_id TEXT,
                ok INTEGER NOT NULL,
                error_code TEXT,
                duration_ms INTEGER NOT NULL,
                camera_id TEXT,
                width INTEGER NOT NULL DEFAULT 0,
                height INTEGER NOT NULL DEFAULT 0,
                image_bytes INTEGER NOT NULL DEFAULT 0,
                image_file TEXT,
                params_summary TEXT,
                detail TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_history_ts ON history(ts)")
        db.execSQL("CREATE INDEX idx_history_ok ON history(ok)")
        db.execSQL("CREATE INDEX idx_history_img ON history(image_file)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS history")
        onCreate(db)
    }

    fun insert(entry: NewEntry): Long {
        val cv = ContentValues().apply {
            put("ts", entry.ts)
            put("action", entry.action)
            put("source", entry.source)
            put("request_id", entry.requestId)
            put("ok", if (entry.ok) 1 else 0)
            put("error_code", entry.errorCode)
            put("duration_ms", entry.durationMs)
            put("camera_id", entry.cameraId)
            put("width", entry.width)
            put("height", entry.height)
            put("image_bytes", entry.imageBytes)
            put("image_file", entry.imageFile)
            put("params_summary", entry.paramsSummary)
            put("detail", entry.detail)
        }
        return writableDatabase.insert("history", null, cv)
    }

    fun query(filter: Filter = Filter.ALL, limit: Int = 500): List<Entry> {
        val where = when (filter) {
            Filter.ALL -> null
            Filter.IMAGES -> "image_file IS NOT NULL AND image_file != ''"
            Filter.CONTROLS -> "(image_file IS NULL OR image_file = '') AND ok = 1"
            Filter.ERRORS -> "ok = 0"
        }
        val sql = buildString {
            append("SELECT $COLUMNS FROM history")
            if (where != null) append(" WHERE ").append(where)
            append(" ORDER BY id DESC LIMIT ").append(limit.coerceIn(1, 5000))
        }
        return readableDatabase.rawQuery(sql, null).use { readEntries(it) }
    }

    fun getById(id: Long): Entry? =
        readableDatabase.rawQuery(
            "SELECT $COLUMNS FROM history WHERE id = ? LIMIT 1",
            arrayOf(id.toString()),
        ).use { c -> if (c.moveToFirst()) readEntry(c) else null }

    /**
     * Keep at most [maxRows] newest rows.
     * @return list of image filenames belonging to deleted rows (for disk cleanup).
     */
    fun pruneToMax(maxRows: Int): List<String> {
        val keep = maxRows.coerceAtLeast(1)
        val db = writableDatabase
        val removedFiles = mutableListOf<String>()
        db.beginTransaction()
        try {
            val cutoffId = db.rawQuery(
                "SELECT id FROM history ORDER BY id DESC LIMIT 1 OFFSET ?",
                arrayOf(keep.toString()),
            ).use { c -> if (c.moveToFirst()) c.getLong(0) else null }

            if (cutoffId != null) {
                db.rawQuery(
                    "SELECT image_file FROM history WHERE id <= ? AND image_file IS NOT NULL AND image_file != ''",
                    arrayOf(cutoffId.toString()),
                ).use { c ->
                    while (c.moveToNext()) {
                        removedFiles += c.getString(0)
                    }
                }
                db.delete("history", "id <= ?", arrayOf(cutoffId.toString()))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return removedFiles
    }

    /** Delete a single entry and return its image filename if any. */
    fun deleteById(id: Long): String? {
        val db = writableDatabase
        var file: String? = null
        db.beginTransaction()
        try {
            db.rawQuery(
                "SELECT image_file FROM history WHERE id = ? LIMIT 1",
                arrayOf(id.toString()),
            ).use { c ->
                if (c.moveToFirst() && !c.isNull(0)) file = c.getString(0)
            }
            db.delete("history", "id = ?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return file
    }

    /** Delete every row and return all image filenames. */
    fun clear(): List<String> {
        val db = writableDatabase
        val files = mutableListOf<String>()
        db.beginTransaction()
        try {
            db.rawQuery(
                "SELECT image_file FROM history WHERE image_file IS NOT NULL AND image_file != ''",
                null,
            ).use { c ->
                while (c.moveToNext()) files += c.getString(0)
            }
            db.delete("history", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return files
    }

    fun stats(): Stats {
        val db = readableDatabase
        val total = DatabaseUtils.queryNumEntries(db, "history")
        var images = 0L
        var bytes = 0L
        db.rawQuery(
            "SELECT COUNT(*), COALESCE(SUM(image_bytes), 0) FROM history WHERE image_file IS NOT NULL AND image_file != ''",
            null,
        ).use { c ->
            if (c.moveToFirst()) {
                images = c.getLong(0)
                bytes = c.getLong(1)
            }
        }
        return Stats(totalCount = total, imageCount = images, totalImageBytes = bytes)
    }

    private fun readEntries(c: Cursor): List<Entry> {
        val out = ArrayList<Entry>(c.count.coerceAtLeast(0))
        while (c.moveToNext()) out += readEntry(c)
        return out
    }

    private fun readEntry(c: Cursor): Entry = Entry(
        id = c.getLong(0),
        ts = c.getLong(1),
        action = c.getString(2),
        source = c.getString(3),
        requestId = if (c.isNull(4)) null else c.getString(4),
        ok = c.getInt(5) != 0,
        errorCode = if (c.isNull(6)) null else c.getString(6),
        durationMs = c.getLong(7),
        cameraId = if (c.isNull(8)) null else c.getString(8),
        width = c.getInt(9),
        height = c.getInt(10),
        imageBytes = c.getInt(11),
        imageFile = if (c.isNull(12)) null else c.getString(12),
        paramsSummary = if (c.isNull(13)) null else c.getString(13),
        detail = if (c.isNull(14)) null else c.getString(14),
    )

    companion object {
        const val DB_NAME = "history.db"
        private const val DB_VERSION = 1
        private const val COLUMNS =
            "id, ts, action, source, request_id, ok, error_code, duration_ms, " +
                "camera_id, width, height, image_bytes, image_file, params_summary, detail"
    }
}
