package com.androidcameramcp.agent.log

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * App-wide trace log.
 *
 * Every line (DEBUG, INFO, WARN, ERROR) goes to:
 * - logcat, tag prefix "CamAgent.";
 * - the SQLite log database ([LogStore], databases/logs.db), written in
 *   batches on a background thread, kept 7 days / 100k rows;
 * - INFO and above also to a small in-memory ring for the main screen.
 *
 * Crashes: the dying process cannot be trusted to finish a database write,
 * so an uncaught exception is written to files/logs/crash.txt. The next
 * launch imports it into the database (tag "Crash", level ERROR) and the main
 * screen shows it once.
 */
object TraceLog {
    enum class Level(val letter: Char, val priority: Int) {
        DEBUG('D', Log.DEBUG),
        INFO('I', Log.INFO),
        WARN('W', Log.WARN),
        ERROR('E', Log.ERROR);

        companion object {
            fun of(priority: Int): Level = values().lastOrNull { priority >= it.priority } ?: DEBUG
        }
    }

    data class Entry(val timeMs: Long, val level: Level, val tag: String, val message: String) {
        fun format(): String = "${TIME.format(Instant.ofEpochMilli(timeMs))} ${level.letter}/$tag: $message"
    }

    /** Identifies one app process run; stored with every row. */
    val sessionId: String = UUID.randomUUID().toString().take(8)

    private const val LOGCAT_PREFIX = "CamAgent."
    private const val MAX_ENTRIES = 300
    private const val FLUSH_DELAY_MS = 300L
    private const val MAX_BATCH = 2_000
    private const val MAX_AGE_MS = 7L * 24 * 3600 * 1000
    private const val MAX_ROWS = 100_000L
    private const val PRUNE_EVERY_ROWS = 2_000
    private val TIME: DateTimeFormatter =
        DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault())
    val FULL_TIME: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault())
    private val REQUEST_ID = Regex("""\[(req-[0-9a-f]{6,})\]""")

    private val lock = Any()
    private val ring = ArrayDeque<Entry>(MAX_ENTRIES)
    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    private val _dbVersion = MutableStateFlow(0L)

    /** Bumped after each batch is written; the log screen refreshes on it. */
    val dbVersion: StateFlow<Long> = _dbVersion.asStateFlow()

    private val io = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "trace-log").apply { isDaemon = true }
    }
    private val pending = ConcurrentLinkedQueue<LogStore.NewRow>()
    private val flushScheduled = AtomicBoolean(false)
    private var insertedSincePrune = 0 // io thread only
    @Volatile private var dir: File? = null
    @Volatile private var store: LogStore? = null

    fun init(context: Context) {
        val d = File(context.filesDir, "logs").apply { mkdirs() }
        dir = d
        store = try {
            LogStore(context.applicationContext)
        } catch (e: Throwable) {
            Log.e(LOGCAT_PREFIX + "TraceLog", "LogStore init failed", e)
            null
        }
        io.execute {
            importCrash(d)
            try {
                store?.prune(MAX_AGE_MS, MAX_ROWS)
            } catch (e: Exception) {
                Log.w(LOGCAT_PREFIX + "TraceLog", "Log prune failed", e)
            }
            // 0.3.0 wrote plain log files; they are replaced by the database.
            File(d, "agent.log").delete()
            File(d, "agent.log.1").delete()
        }
        scheduleFlush() // lines logged before init are already queued
    }

    /** The log database, or null before [init]. Query it off the main thread. */
    fun database(): LogStore? = store

    fun d(tag: String, message: String) = log(Level.DEBUG, tag, message, null)
    fun i(tag: String, message: String) = log(Level.INFO, tag, message, null)
    fun w(tag: String, message: String, t: Throwable? = null) = log(Level.WARN, tag, message, t)
    fun e(tag: String, message: String, t: Throwable? = null) = log(Level.ERROR, tag, message, t)

    fun log(level: Level, tag: String, message: String, t: Throwable?) {
        val now = System.currentTimeMillis()
        val stack = t?.let { stackTrace(it) }
        Log.println(level.priority, LOGCAT_PREFIX + tag, if (stack != null) "$message\n$stack" else message)

        if (level != Level.DEBUG) {
            val text = if (t != null) "$message: ${t.javaClass.simpleName}: ${t.message}" else message
            synchronized(lock) {
                if (ring.size >= MAX_ENTRIES) ring.removeFirst()
                ring.addLast(Entry(now, level, tag, text))
                _entries.value = ring.toList()
            }
        }
        pending.add(
            LogStore.NewRow(
                ts = now,
                level = level.priority,
                tag = tag,
                message = if (t != null) "$message: ${t.javaClass.simpleName}: ${t.message}" else message,
                stack = stack,
                requestId = REQUEST_ID.find(message)?.groupValues?.get(1),
                session = sessionId,
                thread = Thread.currentThread().name,
            )
        )
        scheduleFlush()
    }

    /** Clear the main-screen list only; the database keeps everything. */
    fun clearScreen() {
        synchronized(lock) {
            ring.clear()
            _entries.value = emptyList()
        }
    }

    /** Delete every stored row. */
    fun clearDatabase(onDone: () -> Unit = {}) {
        io.execute {
            try {
                store?.clear()
            } catch (e: Exception) {
                Log.w(LOGCAT_PREFIX + "TraceLog", "Log clear failed", e)
            }
            _dbVersion.value++
            onDone()
        }
    }

    /** Plain-text form of stored rows (oldest first) for copy/share. */
    fun format(rows: List<LogStore.Row>): String = buildString {
        for (r in rows.sortedBy { it.id }) {
            append(FULL_TIME.format(Instant.ofEpochMilli(r.ts))).append(' ')
            append(Level.of(r.level).letter).append('/').append(r.tag)
            append(" [").append(r.thread ?: "?").append("]: ").append(r.message).append('\n')
            r.stack?.let { append(it).append('\n') }
        }
    }

    // ---- Crash ----

    /** Report of the last crash, or null. */
    fun lastCrash(): String? {
        val f = dir?.let { File(it, CRASH_FILE) } ?: return null
        return try {
            if (f.exists()) f.readText().takeIf { it.isNotBlank() } else null
        } catch (_: Exception) {
            null
        }
    }

    fun clearCrash() {
        dir?.let {
            File(it, CRASH_FILE).delete()
            File(it, CRASH_IMPORTED).delete()
        }
    }

    fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val d = dir
                if (d != null) {
                    val report = buildString {
                        append("Crash at ").append(FULL_TIME.format(Instant.now()))
                        append(" on thread ").append(thread.name)
                        append(" (session ").append(sessionId).append(")\n")
                        append(stackTrace(error)).append('\n')
                        append("--- recent log ---\n")
                        append(synchronized(lock) { ring.joinToString("\n") { it.format() } })
                    }
                    File(d, CRASH_IMPORTED).delete()
                    File(d, CRASH_FILE).writeText(report)
                }
                Log.e(LOGCAT_PREFIX + "Crash", "Uncaught exception on ${thread.name}", error)
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun importCrash(d: File) {
        val crash = File(d, CRASH_FILE)
        val marker = File(d, CRASH_IMPORTED)
        if (!crash.exists() || marker.exists()) return
        try {
            val report = crash.readText()
            val firstLine = report.lineSequence().firstOrNull().orEmpty()
            store?.insert(
                listOf(
                    LogStore.NewRow(
                        ts = crash.lastModified(),
                        level = Log.ERROR,
                        tag = "Crash",
                        message = "App crashed: $firstLine",
                        stack = report,
                        requestId = null,
                        session = sessionId,
                        thread = "crash-import",
                    )
                )
            )
            marker.createNewFile()
        } catch (e: Exception) {
            Log.w(LOGCAT_PREFIX + "TraceLog", "Crash import failed", e)
        }
    }

    // ---- Writer ----

    private fun scheduleFlush() {
        if (flushScheduled.compareAndSet(false, true)) {
            try {
                io.schedule(Runnable { flush() }, FLUSH_DELAY_MS, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                flushScheduled.set(false)
            }
        }
    }

    private fun flush() {
        flushScheduled.set(false)
        val s = store ?: return // not initialised yet: keep the queue
        val batch = ArrayList<LogStore.NewRow>()
        while (batch.size < MAX_BATCH) batch.add(pending.poll() ?: break)
        if (batch.isNotEmpty()) {
            try {
                s.insert(batch)
                insertedSincePrune += batch.size
                if (insertedSincePrune >= PRUNE_EVERY_ROWS) {
                    insertedSincePrune = 0
                    s.prune(MAX_AGE_MS, MAX_ROWS)
                }
                _dbVersion.value++
            } catch (e: Exception) {
                // Never let logging break the app; the lines stay in logcat.
                Log.w(LOGCAT_PREFIX + "TraceLog", "Log write failed (${batch.size} rows lost)", e)
            }
        }
        if (pending.isNotEmpty()) scheduleFlush()
    }

    private fun stackTrace(t: Throwable): String {
        val sw = StringWriter()
        t.printStackTrace(PrintWriter(sw))
        return sw.toString()
    }

    private const val CRASH_FILE = "crash.txt"
    private const val CRASH_IMPORTED = "crash.imported"
}
