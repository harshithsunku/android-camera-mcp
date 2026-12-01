package com.androidcameramcp.agent.log

import android.content.Context
import android.database.Cursor
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * SQLite store for app logs (databases/logs.db).
 *
 * One row per log line, all levels (DEBUG, INFO, WARN, ERROR). Writes are
 * batched by [TraceLog] on its own thread; reads may run on any background
 * thread (WAL mode lets them run while a batch is written).
 *
 * The `synced` column and [unsynced] / [markSynced] are there for a later
 * upload to the server: send rows with synced = 0 in id order, then mark
 * them. Nothing uploads yet.
 */
class LogStore(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    init {
        setWriteAheadLoggingEnabled(true)
    }

    /** A row to insert. */
    data class NewRow(
        val ts: Long,
        val level: Int,
        val tag: String,
        val message: String,
        val stack: String?,
        val requestId: String?,
        val session: String,
        val thread: String,
    )

    /** A stored row. [level] is the android.util.Log priority (3 = DEBUG ... 6 = ERROR). */
    data class Row(
        val id: Long,
        val ts: Long,
        val level: Int,
        val tag: String,
        val message: String,
        val stack: String?,
        val requestId: String?,
        val session: String,
        val thread: String?,
    )

    /**
     * Filter for [query]. Results are newest first.
     * beforeId: page to older rows. afterId: rows newer than the list top.
     */
    data class Query(
        val minLevel: Int = 0,
        val text: String = "",
        val requestId: String? = null,
        val session: String? = null,
        val beforeId: Long? = null,
        val afterId: Long? = null,
        val limit: Int = 300,
    )

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ts INTEGER NOT NULL,
                level INTEGER NOT NULL,
                tag TEXT NOT NULL,
                message TEXT NOT NULL,
                stack TEXT,
                request_id TEXT,
                session TEXT NOT NULL,
                thread TEXT,
                synced INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_logs_ts ON logs(ts)")
        db.execSQL("CREATE INDEX idx_logs_level ON logs(level)")
        db.execSQL("CREATE INDEX idx_logs_request ON logs(request_id)")
        db.execSQL("CREATE INDEX idx_logs_session ON logs(session)")
        db.execSQL("CREATE INDEX idx_logs_synced ON logs(synced)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Only one schema version exists so far.
        db.execSQL("DROP TABLE IF EXISTS logs")
        onCreate(db)
    }

    fun insert(rows: List<NewRow>) {
        if (rows.isEmpty()) return
        val db = writableDatabase
        val stmt = db.compileStatement(
            "INSERT INTO logs(ts, level, tag, message, stack, request_id, session, thread) VALUES (?,?,?,?,?,?,?,?)"
        )
        db.beginTransaction()
        try {
            for (r in rows) {
                stmt.clearBindings()
                stmt.bindLong(1, r.ts)
                stmt.bindLong(2, r.level.toLong())
                stmt.bindString(3, r.tag)
                stmt.bindString(4, r.message)
                if (r.stack != null) stmt.bindString(5, r.stack) else stmt.bindNull(5)
                if (r.requestId != null) stmt.bindString(6, r.requestId) else stmt.bindNull(6)
                stmt.bindString(7, r.session)
                stmt.bindString(8, r.thread)
                stmt.executeInsert()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
            stmt.close()
        }
    }

    fun query(q: Query): List<Row> {
        val where = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (q.minLevel > 0) {
            where += "level >= ?"
            args += q.minLevel.toString()
        }
        q.requestId?.let {
            where += "request_id = ?"
            args += it
        }
        q.session?.let {
            where += "session = ?"
            args += it
        }
        q.beforeId?.let {
            where += "id < ?"
            args += it.toString()
        }
        q.afterId?.let {
            where += "id > ?"
            args += it.toString()
        }
        val text = q.text.trim()
        if (text.isNotEmpty()) {
            val pattern = "%" + escapeLike(text) + "%"
            where += "(message LIKE ? ESCAPE '\\' OR tag LIKE ? ESCAPE '\\' OR request_id LIKE ? ESCAPE '\\')"
            args += pattern
            args += pattern
            args += pattern
        }
        val sql = buildString {
            append("SELECT $COLUMNS FROM logs")
            if (where.isNotEmpty()) append(" WHERE ").append(where.joinToString(" AND "))
            append(" ORDER BY id DESC LIMIT ").append(q.limit.coerceIn(1, 10_000))
        }
        return readableDatabase.rawQuery(sql, args.toTypedArray()).use { readRows(it) }
    }

    fun count(): Long = DatabaseUtils.queryNumEntries(readableDatabase, "logs")

    fun clear() {
        writableDatabase.delete("logs", null, null)
    }

    /** Drop rows older than [maxAgeMs], then keep at most [maxRows] newest rows. */
    fun prune(maxAgeMs: Long, maxRows: Long): Int {
        val db = writableDatabase
        var n = db.delete("logs", "ts < ?", arrayOf((System.currentTimeMillis() - maxAgeMs).toString()))
        val stmt = db.compileStatement("DELETE FROM logs WHERE id <= (SELECT MAX(id) FROM logs) - ?")
        try {
            stmt.bindLong(1, maxRows)
            n += stmt.executeUpdateDelete()
        } finally {
            stmt.close()
        }
        return n
    }

    // ---- For the future server sync ----

    /** Oldest rows not uploaded yet. */
    fun unsynced(limit: Int = 500): List<Row> =
        readableDatabase.rawQuery(
            "SELECT $COLUMNS FROM logs WHERE synced = 0 ORDER BY id ASC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { readRows(it) }

    fun markSynced(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (chunk in ids.chunked(500)) {
                db.execSQL(
                    "UPDATE logs SET synced = 1 WHERE id IN (${chunk.joinToString(",") { "?" }})",
                    chunk.map { it.toString() }.toTypedArray(),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun readRows(c: Cursor): List<Row> {
        val out = ArrayList<Row>(c.count.coerceAtLeast(0))
        while (c.moveToNext()) {
            out += Row(
                id = c.getLong(0),
                ts = c.getLong(1),
                level = c.getInt(2),
                tag = c.getString(3),
                message = c.getString(4),
                stack = if (c.isNull(5)) null else c.getString(5),
                requestId = if (c.isNull(6)) null else c.getString(6),
                session = c.getString(7),
                thread = if (c.isNull(8)) null else c.getString(8),
            )
        }
        return out
    }

    private fun escapeLike(s: String): String =
        s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    companion object {
        const val DB_NAME = "logs.db"
        private const val DB_VERSION = 1
        private const val COLUMNS = "id, ts, level, tag, message, stack, request_id, session, thread"
    }
}
