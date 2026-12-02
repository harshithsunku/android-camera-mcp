package com.androidcameramcp.agent.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.androidcameramcp.agent.R
import com.androidcameramcp.agent.databinding.ItemHistoryBinding
import com.androidcameramcp.agent.history.ActionHistory
import com.androidcameramcp.agent.history.ActionHistoryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class HistoryAdapter(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onClick: (ActionHistoryStore.Entry) -> Unit,
) : RecyclerView.Adapter<HistoryAdapter.Holder>() {

    private val entries = ArrayList<ActionHistoryStore.Entry>()

    // ~8 MB in-memory thumbnail cache so scrolling 200+ entries stays silky smooth.
    private val thumbCache = object : LruCache<String, Bitmap>(8 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    class Holder(val binding: ItemHistoryBinding) : RecyclerView.ViewHolder(binding.root) {
        var boundFile: String? = null
    }

    fun replace(newEntries: List<ActionHistoryStore.Entry>) {
        entries.clear()
        entries.addAll(newEntries)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = entries.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val b = ItemHistoryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(b)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val e = entries[position]
        val b = holder.binding

        b.txtTitle.text = e.source
        if (e.ok) {
            b.txtStatus.setText(R.string.history_status_ok)
            b.txtStatus.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(context, R.color.status_online))
        } else {
            b.txtStatus.text = e.errorCode ?: context.getString(R.string.history_status_error)
            b.txtStatus.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(context, R.color.status_error))
        }

        val timeStr = TIME_FMT.format(Instant.ofEpochMilli(e.ts))
        b.txtMeta.text = buildString {
            append(timeStr)
            append(" · ").append(e.durationMs).append(" ms")
            if (e.width > 0 && e.height > 0) append(" · ").append(e.width).append('×').append(e.height)
            if (e.imageBytes > 0) append(" · ").append(formatSize(e.imageBytes.toLong()))
            e.cameraId?.let { append(" · cam ").append(it) }
        }

        val detailText = e.detail ?: e.paramsSummary
        b.txtDetail.text = detailText.orEmpty()
        b.txtDetail.isVisible = !detailText.isNullOrBlank()

        val filename = e.imageFile
        holder.boundFile = filename
        if (!filename.isNullOrEmpty()) {
            val cached = thumbCache.get(filename)
            if (cached != null) {
                b.imgThumb.setImageBitmap(cached)
                b.imgThumb.isVisible = true
                b.txtBadge.isVisible = false
            } else {
                b.imgThumb.setImageDrawable(null)
                b.imgThumb.isVisible = false
                b.txtBadge.text = shortTag(e.action)
                b.txtBadge.isVisible = true
                scope.launch {
                    val bmp = withContext(Dispatchers.IO) { decodeThumb(filename) }
                    if (bmp != null) {
                        thumbCache.put(filename, bmp)
                        if (holder.boundFile == filename) {
                            b.imgThumb.setImageBitmap(bmp)
                            b.imgThumb.isVisible = true
                            b.txtBadge.isVisible = false
                        }
                    }
                }
            }
        } else {
            b.imgThumb.setImageDrawable(null)
            b.imgThumb.isVisible = false
            b.txtBadge.text = shortTag(e.action)
            b.txtBadge.isVisible = true
        }

        b.root.setOnClickListener { onClick(e) }
    }

    private fun decodeThumb(filename: String): Bitmap? = try {
        val f = ActionHistory.imageFile(context, filename)
        if (!f.exists()) null
        else {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.absolutePath, opts)
            var sample = 1
            while (maxOf(opts.outWidth, opts.outHeight) / (sample * 2) >= THUMB_MAX_PX) sample *= 2
            BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
        }
    } catch (_: Throwable) {
        null
    }

    private fun shortTag(action: String): String = when (action) {
        "capture" -> "PHOTO"
        "preview_frame" -> "PREV"
        "analyze" -> "OCR"
        "test_capture" -> "TEST"
        "set_zoom" -> "ZOOM"
        "set_torch" -> "TORCH"
        "set_flash" -> "FLASH"
        "set_focus" -> "FOCUS"
        "set_exposure" -> "EV"
        "select_camera" -> "LENS"
        "stream_start" -> "STRM+"
        "stream_stop" -> "STRM-"
        "get_status" -> "STAT"
        else -> action.take(6).uppercase()
    }

    companion object {
        private const val THUMB_MAX_PX = 240
        private val TIME_FMT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())

        fun formatSize(bytes: Long): String = when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> "${bytes / 1024} KB"
            else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
        }
    }
}
