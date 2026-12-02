package com.androidcameramcp.agent.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.androidcameramcp.agent.AgentPrefs
import com.androidcameramcp.agent.R
import com.androidcameramcp.agent.databinding.FragmentHistoryBinding
import com.androidcameramcp.agent.history.ActionHistory
import com.androidcameramcp.agent.history.ActionHistoryStore
import com.androidcameramcp.agent.history.ActionHistoryStore.Filter
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Tab displaying the configurable history of AI camera operations and captured
 * images (default 200 most recent operations).
 */
class HistoryFragment : Fragment() {

    private var _binding: FragmentHistoryBinding? = null
    private val binding get() = _binding!!

    private lateinit var adapter: HistoryAdapter
    private var currentFilter = Filter.ALL

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentHistoryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = HistoryAdapter(requireContext(), viewLifecycleOwner.lifecycleScope) { entry ->
            startActivity(
                Intent(requireContext(), HistoryDetailActivity::class.java)
                    .putExtra(HistoryDetailActivity.EXTRA_ENTRY_ID, entry.id)
            )
        }
        binding.recyclerHistory.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerHistory.adapter = adapter

        binding.chipsFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            currentFilter = when (checkedIds.firstOrNull()) {
                R.id.chipImages -> Filter.IMAGES
                R.id.chipControls -> Filter.CONTROLS
                R.id.chipErrors -> Filter.ERRORS
                else -> Filter.ALL
            }
            reload()
        }

        binding.btnClearHistory.setOnClickListener { confirmClear() }

        observeHistory()
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun observeHistory() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                ActionHistory.version.collect {
                    reload()
                    delay(250L)
                }
            }
        }
    }

    private fun reload() {
        val ctx = context ?: return
        val maxEntries = AgentPrefs.getHistoryMaxEntries(ctx)
        val filter = currentFilter
        viewLifecycleOwner.lifecycleScope.launch {
            val (entries, stats) = withContext(Dispatchers.IO) {
                val db = ActionHistory.database()
                    ?: return@withContext (emptyList<ActionHistoryStore.Entry>() to ActionHistoryStore.Stats(0, 0, 0))
                db.query(filter = filter, limit = maxEntries.coerceAtLeast(200)) to db.stats()
            }
            val b = _binding ?: return@launch
            adapter.replace(entries)
            b.txtEmpty.isVisible = entries.isEmpty()
            b.btnClearHistory.isEnabled = stats.totalCount > 0
            b.txtSummary.text = getString(
                R.string.history_summary,
                stats.totalCount.toInt(),
                maxEntries,
                HistoryAdapter.formatSize(stats.totalImageBytes),
            )
        }
    }

    private fun confirmClear() {
        val ctx = context ?: return
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.history_clear_title)
            .setMessage(R.string.history_clear_confirm)
            .setPositiveButton(R.string.history_clear) { _, _ ->
                ActionHistory.clearAll(ctx) {
                    activity?.runOnUiThread {
                        if (isAdded) {
                            Toast.makeText(ctx, R.string.history_cleared, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
