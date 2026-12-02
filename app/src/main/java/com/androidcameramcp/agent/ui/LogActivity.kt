package com.androidcameramcp.agent.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.MenuItem
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.NestedScrollView
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.androidcameramcp.agent.R
import com.androidcameramcp.agent.databinding.ActivityLogsBinding
import com.androidcameramcp.agent.log.LogStore
import com.androidcameramcp.agent.log.TraceLog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant

/**
 * Log viewer backed by the SQLite log database.
 *
 * Newest rows first, filter by level / text / this app run / request id,
 * older rows load while scrolling, new rows appear live (pause stops that).
 * Tap a row for the full message and stack trace.
 */
class LogActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLogsBinding
    private lateinit var layoutManager: LinearLayoutManager
    private val adapter = LogAdapter { showDetail(it) }
    private val loadLock = Mutex() // one DB load at a time, so pages never overlap
    private var query = LogStore.Query(limit = PAGE_SIZE)
    private var paused = false
    private var reachedEnd = false
    private var loadingOlder = false
    private var searchJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityLogsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsets()

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.setOnMenuItemClickListener { onMenu(it) }

        layoutManager = LinearLayoutManager(this)
        binding.recycler.layoutManager = layoutManager
        binding.recycler.adapter = adapter
        binding.recycler.addItemDecoration(DividerItemDecoration(this, DividerItemDecoration.VERTICAL))
        binding.recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                binding.fabNewest.isVisible = layoutManager.findFirstVisibleItemPosition() > 5
                if (layoutManager.findLastVisibleItemPosition() >= adapter.itemCount - 20) loadOlder()
            }
        })
        binding.fabNewest.setOnClickListener {
            binding.recycler.scrollToPosition(0)
            binding.fabNewest.isVisible = false
        }

        binding.chipsLevel.setOnCheckedStateChangeListener { _, ids ->
            val min = when (ids.firstOrNull()) {
                R.id.chipInfo -> Log.INFO
                R.id.chipWarn -> Log.WARN
                R.id.chipError -> Log.ERROR
                else -> 0
            }
            setQuery(query.copy(minLevel = min))
        }
        binding.chipSession.setOnCheckedChangeListener { _, checked ->
            setQuery(query.copy(session = if (checked) TraceLog.sessionId else null))
        }
        binding.chipRequest.setOnCloseIconClickListener { setQuery(query.copy(requestId = null)) }
        binding.editSearch.doAfterTextChanged { text ->
            searchJob?.cancel()
            searchJob = lifecycleScope.launch {
                delay(SEARCH_DEBOUNCE_MS)
                setQuery(query.copy(text = text?.toString().orEmpty()))
            }
        }

        val initialRequestId = intent?.getStringExtra(EXTRA_REQUEST_ID)?.takeIf { it.isNotBlank() }
        if (initialRequestId != null) {
            query = query.copy(requestId = initialRequestId)
            binding.chipRequest.text = initialRequestId
            binding.chipRequest.isVisible = true
        }

        observeLive()
        reload()
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottom = maxOf(bars.bottom, ime.bottom)
            binding.appBar.updatePadding(top = bars.top)
            binding.root.updatePadding(left = bars.left, right = bars.right)
            binding.recycler.updatePadding(bottom = bottom)
            binding.fabNewest.translationY = -bottom.toFloat()
            insets
        }
    }

    private fun setQuery(q: LogStore.Query) {
        query = q
        binding.chipRequest.text = q.requestId.orEmpty()
        binding.chipRequest.isVisible = q.requestId != null
        reload()
    }

    // ---- Loading ----

    private fun db(): LogStore? = TraceLog.database()

    private fun reload() {
        lifecycleScope.launch {
            loadLock.withLock {
                val q = query.copy(beforeId = null, afterId = null)
                val (rows, total) = withContext(Dispatchers.IO) {
                    val d = db() ?: return@withContext (emptyList<LogStore.Row>() to 0L)
                    safe { d.query(q) to d.count() } ?: (emptyList<LogStore.Row>() to 0L)
                }
                adapter.replace(rows)
                reachedEnd = rows.size < PAGE_SIZE
                binding.recycler.scrollToPosition(0)
                renderCount(total)
            }
        }
    }

    private fun loadOlder() {
        if (loadingOlder || reachedEnd || adapter.itemCount == 0) return
        loadingOlder = true
        lifecycleScope.launch {
            try {
                loadLock.withLock {
                    val last = adapter.items.lastOrNull()?.id ?: return@withLock
                    val q = query.copy(beforeId = last, afterId = null)
                    val rows = withContext(Dispatchers.IO) { safe { db()?.query(q) }.orEmpty() }
                    adapter.append(rows)
                    reachedEnd = rows.size < PAGE_SIZE
                    renderCount(null)
                }
            } finally {
                loadingOlder = false
            }
        }
    }

    /** New rows since the list top. Called when the database changes. */
    private suspend fun loadNewer() {
        loadLock.withLock {
            val top = adapter.items.firstOrNull()?.id
            if (top == null) {
                val q = query.copy(beforeId = null, afterId = null)
                val rows = withContext(Dispatchers.IO) { safe { db()?.query(q) }.orEmpty() }
                if (rows.isNotEmpty()) {
                    adapter.replace(rows)
                    reachedEnd = rows.size < PAGE_SIZE
                }
            } else {
                val q = query.copy(beforeId = null, afterId = top, limit = LIVE_BATCH)
                val rows = withContext(Dispatchers.IO) { safe { db()?.query(q) }.orEmpty() }
                if (rows.isEmpty()) return@withLock
                val atTop = layoutManager.findFirstVisibleItemPosition() <= 0
                adapter.prepend(rows)
                if (adapter.itemCount > MAX_IN_LIST) {
                    adapter.trimTo(MAX_IN_LIST)
                    reachedEnd = false
                }
                if (atTop) binding.recycler.scrollToPosition(0)
            }
            val total = withContext(Dispatchers.IO) { safe { db()?.count() } }
            renderCount(total)
        }
    }

    private fun observeLive() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // StateFlow skips versions while we sleep, so this throttles refreshes.
                TraceLog.dbVersion.collect {
                    if (!paused) loadNewer()
                    delay(LIVE_REFRESH_MS)
                }
            }
        }
    }

    private var lastTotal = 0L

    private fun renderCount(total: Long?) {
        if (total != null) lastTotal = total
        binding.txtCount.text = getString(R.string.logs_count, lastTotal, adapter.itemCount) +
            if (paused) " · " + getString(R.string.logs_paused) else ""
        binding.txtEmpty.isVisible = adapter.itemCount == 0
    }

    // ---- Menu ----

    private fun onMenu(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.actionPause -> {
                paused = !paused
                item.setTitle(if (paused) R.string.logs_resume else R.string.logs_pause)
                if (!paused) lifecycleScope.launch { loadNewer() } else renderCount(null)
            }
            R.id.actionShare -> exportFiltered { text ->
                val send = Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, "Camera Agent log")
                    .putExtra(Intent.EXTRA_TEXT, text)
                try {
                    startActivity(Intent.createChooser(send, getString(R.string.log_share)))
                } catch (e: Exception) {
                    TraceLog.w(TAG, "Share failed", e)
                }
            }
            R.id.actionCopy -> exportFiltered { text ->
                getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("camera-agent-log", text))
                Toast.makeText(this, R.string.log_copied, Toast.LENGTH_SHORT).show()
            }
            R.id.actionClear -> MaterialAlertDialogBuilder(this)
                .setTitle(R.string.logs_clear_all)
                .setMessage(R.string.logs_clear_confirm)
                .setPositiveButton(R.string.logs_clear_all) { _, _ ->
                    TraceLog.clearDatabase { runOnUiThread { reload() } }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            else -> return false
        }
        return true
    }

    /** Rows matching the current filters (up to [EXPORT_ROWS]) as text. */
    private fun exportFiltered(use: (String) -> Unit) {
        lifecycleScope.launch {
            val q = query.copy(beforeId = null, afterId = null, limit = EXPORT_ROWS)
            val text = withContext(Dispatchers.IO) {
                val body = TraceLog.format(safe { db()?.query(q) }.orEmpty())
                val trimmed = if (body.length > EXPORT_MAX_CHARS) body.takeLast(EXPORT_MAX_CHARS) else body
                header() + trimmed
            }
            use(text)
        }
    }

    private fun header(): String = buildString {
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Exception) {
            "?"
        }
        append("Camera Agent v").append(version)
        append(" · ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
        append(" · Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
        append("session ").append(TraceLog.sessionId)
        append(" · filter level>=").append(query.minLevel)
        if (query.text.isNotBlank()) append(" text='").append(query.text).append('\'')
        query.requestId?.let { append(" request=").append(it) }
        query.session?.let { append(" session=").append(it) }
        append("\n--- log ---\n")
    }

    // ---- Detail ----

    private fun showDetail(r: LogStore.Row) {
        val level = TraceLog.Level.of(r.level)
        val text = buildString {
            append(TraceLog.FULL_TIME.format(Instant.ofEpochMilli(r.ts))).append('\n')
            append("level ").append(level.name).append(" · tag ").append(r.tag).append('\n')
            append("thread ").append(r.thread ?: "?").append(" · session ").append(r.session)
            if (r.session == TraceLog.sessionId) append(" (this run)")
            append('\n')
            r.requestId?.let { append("request ").append(it).append('\n') }
            append('\n').append(r.message)
            r.stack?.let { append("\n\n").append(it) }
        }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val body = TextView(this).apply {
            setText(text)
            setTextIsSelectable(true)
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setPadding(pad, pad / 2, pad, 0)
        }
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("${level.name} · ${r.tag}")
            .setView(NestedScrollView(this).apply { addView(body) })
            .setPositiveButton(R.string.log_copy) { _, _ ->
                getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("camera-agent-log-row", text))
                Toast.makeText(this, R.string.log_copied, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.logs_close, null)
        val request = r.requestId
        if (request != null && query.requestId != request) {
            builder.setNeutralButton(R.string.logs_filter_request) { _, _ ->
                setQuery(query.copy(requestId = request))
            }
        }
        builder.show()
    }

    private inline fun <T> safe(block: () -> T): T? = try {
        block()
    } catch (e: Exception) {
        Log.w("CamAgent.$TAG", "Log query failed", e)
        null
    }

    companion object {
        const val EXTRA_REQUEST_ID = "request_id"
        private const val TAG = "LogView"
        private const val PAGE_SIZE = 300
        private const val LIVE_BATCH = 500
        private const val MAX_IN_LIST = 3_000
        private const val LIVE_REFRESH_MS = 700L
        private const val SEARCH_DEBOUNCE_MS = 300L
        private const val EXPORT_ROWS = 5_000
        private const val EXPORT_MAX_CHARS = 150_000
    }
}
