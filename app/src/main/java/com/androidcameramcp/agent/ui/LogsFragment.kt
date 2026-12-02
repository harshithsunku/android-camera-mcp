package com.androidcameramcp.agent.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.androidcameramcp.agent.R
import com.androidcameramcp.agent.databinding.FragmentLogsBinding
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
 * Dedicated Logs tab backed directly by the SQLite log database, giving the
 * user a full-screen live activity feed without cramped nested scroll boxes.
 */
class LogsFragment : Fragment() {

    private var _binding: FragmentLogsBinding? = null
    private val binding get() = _binding!!

    private lateinit var layoutManager: LinearLayoutManager
    private val adapter = LogAdapter { showDetail(it) }
    private val loadLock = Mutex()
    private var query = LogStore.Query(limit = PAGE_SIZE)
    private var paused = false
    private var reachedEnd = false
    private var loadingOlder = false
    private var lastTotal = 0L
    private var searchJob: Job? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentLogsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        layoutManager = LinearLayoutManager(requireContext())
        binding.recycler.layoutManager = layoutManager
        binding.recycler.adapter = adapter
        binding.recycler.addItemDecoration(
            DividerItemDecoration(requireContext(), DividerItemDecoration.VERTICAL)
        )
        binding.recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (layoutManager.findLastVisibleItemPosition() >= adapter.itemCount - 20) loadOlder()
            }
        })

        binding.chipsLevel.setOnCheckedStateChangeListener { _, ids ->
            val min = when (ids.firstOrNull()) {
                R.id.chipInfo -> Log.INFO
                R.id.chipWarn -> Log.WARN
                R.id.chipError -> Log.ERROR
                else -> 0
            }
            query = query.copy(minLevel = min)
            reload()
        }
        binding.chipSession.setOnCheckedChangeListener { _, checked ->
            query = query.copy(session = if (checked) TraceLog.sessionId else null)
            reload()
        }
        binding.editSearch.doAfterTextChanged { text ->
            searchJob?.cancel()
            searchJob = viewLifecycleOwner.lifecycleScope.launch {
                delay(SEARCH_DEBOUNCE_MS)
                query = query.copy(text = text?.toString().orEmpty())
                reload()
            }
        }
        binding.btnPause.setOnClickListener {
            paused = !paused
            binding.btnPause.setText(if (paused) R.string.logs_resume else R.string.logs_pause)
            if (!paused) {
                viewLifecycleOwner.lifecycleScope.launch { loadNewer() }
            } else {
                renderCount(null)
            }
        }
        binding.btnFullLogs.setOnClickListener {
            startActivity(Intent(requireContext(), LogActivity::class.java))
        }

        observeLive()
        reload()
    }

    override fun onDestroyView() {
        searchJob?.cancel()
        searchJob = null
        super.onDestroyView()
        _binding = null
    }

    private fun db(): LogStore? = TraceLog.database()

    private fun reload() {
        viewLifecycleOwner.lifecycleScope.launch {
            loadLock.withLock {
                val q = query.copy(beforeId = null, afterId = null)
                val (rows, total) = withContext(Dispatchers.IO) {
                    val d = db() ?: return@withContext (emptyList<LogStore.Row>() to 0L)
                    safe { d.query(q) to d.count() } ?: (emptyList<LogStore.Row>() to 0L)
                }
                if (_binding == null) return@withLock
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
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                loadLock.withLock {
                    val last = adapter.items.lastOrNull()?.id ?: return@withLock
                    val q = query.copy(beforeId = last, afterId = null)
                    val rows = withContext(Dispatchers.IO) { safe { db()?.query(q) }.orEmpty() }
                    if (_binding == null) return@withLock
                    adapter.append(rows)
                    reachedEnd = rows.size < PAGE_SIZE
                    renderCount(null)
                }
            } finally {
                loadingOlder = false
            }
        }
    }

    private suspend fun loadNewer() {
        loadLock.withLock {
            val top = adapter.items.firstOrNull()?.id
            if (top == null) {
                val q = query.copy(beforeId = null, afterId = null)
                val rows = withContext(Dispatchers.IO) { safe { db()?.query(q) }.orEmpty() }
                if (_binding == null) return@withLock
                if (rows.isNotEmpty()) {
                    adapter.replace(rows)
                    reachedEnd = rows.size < PAGE_SIZE
                }
            } else {
                val q = query.copy(beforeId = null, afterId = top, limit = LIVE_BATCH)
                val rows = withContext(Dispatchers.IO) { safe { db()?.query(q) }.orEmpty() }
                if (_binding == null || rows.isEmpty()) return@withLock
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
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                TraceLog.dbVersion.collect {
                    if (!paused) loadNewer()
                    delay(LIVE_REFRESH_MS)
                }
            }
        }
    }

    private fun renderCount(total: Long?) {
        val b = _binding ?: return
        if (total != null) lastTotal = total
        b.txtCount.text = getString(R.string.logs_count, lastTotal, adapter.itemCount) +
            if (paused) " · " + getString(R.string.logs_paused) else ""
        b.txtEmpty.isVisible = adapter.itemCount == 0
    }

    private fun showDetail(r: LogStore.Row) {
        val ctx = context ?: return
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
        val body = TextView(ctx).apply {
            setText(text)
            setTextIsSelectable(true)
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setPadding(pad, pad / 2, pad, 0)
        }
        val builder = MaterialAlertDialogBuilder(ctx)
            .setTitle("${level.name} · ${r.tag}")
            .setView(NestedScrollView(ctx).apply { addView(body) })
            .setPositiveButton(R.string.log_copy) { _, _ ->
                ctx.getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("camera-agent-log-row", text))
                Toast.makeText(ctx, R.string.log_copied, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.logs_close, null)
        val request = r.requestId
        if (!request.isNullOrBlank()) {
            builder.setNeutralButton(R.string.logs_filter_request) { _, _ ->
                startActivity(
                    Intent(ctx, LogActivity::class.java)
                        .putExtra(LogActivity.EXTRA_REQUEST_ID, request)
                )
            }
        }
        builder.show()
    }

    private inline fun <T> safe(block: () -> T): T? = try {
        block()
    } catch (e: Exception) {
        Log.w("CamAgent.LogsTab", "Log query failed", e)
        null
    }

    companion object {
        private const val PAGE_SIZE = 200
        private const val LIVE_BATCH = 300
        private const val MAX_IN_LIST = 2_000
        private const val LIVE_REFRESH_MS = 700L
        private const val SEARCH_DEBOUNCE_MS = 300L
    }
}
