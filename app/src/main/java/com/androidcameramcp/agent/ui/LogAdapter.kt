package com.androidcameramcp.agent.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.androidcameramcp.agent.R
import com.androidcameramcp.agent.databinding.ItemLogBinding
import com.androidcameramcp.agent.log.LogStore
import com.androidcameramcp.agent.log.TraceLog
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Log rows, newest first. */
class LogAdapter(
    private val onClick: (LogStore.Row) -> Unit,
) : RecyclerView.Adapter<LogAdapter.Holder>() {

    private val rows = ArrayList<LogStore.Row>()

    val items: List<LogStore.Row> get() = rows

    class Holder(val b: ItemLogBinding) : RecyclerView.ViewHolder(b.root)

    fun replace(newRows: List<LogStore.Row>) {
        rows.clear()
        rows.addAll(newRows)
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    /** Newer rows go on top. */
    fun prepend(newer: List<LogStore.Row>) {
        if (newer.isEmpty()) return
        rows.addAll(0, newer)
        notifyItemRangeInserted(0, newer.size)
    }

    /** Older rows go at the bottom. */
    fun append(older: List<LogStore.Row>) {
        if (older.isEmpty()) return
        val start = rows.size
        rows.addAll(older)
        notifyItemRangeInserted(start, older.size)
    }

    /** Keep the list bounded while live rows keep arriving. */
    fun trimTo(max: Int) {
        if (rows.size <= max) return
        val removed = rows.size - max
        rows.subList(max, rows.size).clear()
        notifyItemRangeRemoved(max, removed)
    }

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemLogBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val r = rows[position]
        val b = holder.b
        val level = TraceLog.Level.of(r.level)
        val ctx = b.root.context
        val color = ContextCompat.getColor(
            ctx,
            when (level) {
                TraceLog.Level.DEBUG -> R.color.level_debug
                TraceLog.Level.INFO -> R.color.level_info
                TraceLog.Level.WARN -> R.color.level_warn
                TraceLog.Level.ERROR -> R.color.level_error
            },
        )
        b.txtLevel.text = level.letter.toString()
        b.txtLevel.setTextColor(color)
        b.txtTime.text = TIME.format(Instant.ofEpochMilli(r.ts))
        b.txtTag.text = r.tag
        b.txtRequest.text = r.requestId.orEmpty()
        b.txtRequest.isVisible = r.requestId != null
        b.txtMessage.text = if (r.stack != null) "${r.message}  ⋯" else r.message
        if (level == TraceLog.Level.WARN || level == TraceLog.Level.ERROR) {
            b.txtMessage.setTextColor(color)
        } else {
            b.txtMessage.setTextColor(b.txtTag.currentTextColor)
        }
        b.root.setOnClickListener { onClick(r) }
    }

    companion object {
        private val TIME: DateTimeFormatter =
            DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault())
    }
}
