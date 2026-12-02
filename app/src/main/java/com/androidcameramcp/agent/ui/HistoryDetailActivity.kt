package com.androidcameramcp.agent.ui

import android.content.ContentValues
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.MenuItem
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.androidcameramcp.agent.R
import com.androidcameramcp.agent.databinding.ActivityHistoryDetailBinding
import com.androidcameramcp.agent.history.ActionHistory
import com.androidcameramcp.agent.history.ActionHistoryStore
import com.androidcameramcp.agent.log.TraceLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Detailed view of a single AI operation / captured image from history.
 */
class HistoryDetailActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHistoryDetailBinding
    private var entry: ActionHistoryStore.Entry? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityHistoryDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsets()

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.setOnMenuItemClickListener { onMenu(it) }

        val id = intent.getLongExtra(EXTRA_ENTRY_ID, -1L)
        if (id <= 0L) {
            finish()
            return
        }
        loadEntry(id)
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            binding.appBar.updatePadding(top = bars.top)
            binding.root.updatePadding(left = bars.left, right = bars.right)
            binding.scrollDetail.updatePadding(bottom = bars.bottom)
            insets
        }
    }

    private fun loadEntry(id: Long) {
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) { ActionHistory.database()?.getById(id) }
            if (loaded == null) {
                finish()
                return@launch
            }
            entry = loaded
            bindEntry(loaded)
        }
    }

    private fun bindEntry(e: ActionHistoryStore.Entry) {
        binding.toolbar.title = e.source
        binding.valAction.text = e.action
        binding.valStatus.text = if (e.ok) {
            getString(R.string.history_status_ok)
        } else {
            e.errorCode ?: getString(R.string.history_status_error)
        }
        binding.valTime.text = FULL_TIME.format(Instant.ofEpochMilli(e.ts))
        binding.valDuration.text = "${e.durationMs} ms"
        binding.valCamera.text = e.cameraId ?: "—"

        val hasImg = e.hasImage
        binding.rowImage.isVisible = hasImg
        binding.toolbar.menu.findItem(R.id.actionShareImage)?.isVisible = hasImg
        binding.toolbar.menu.findItem(R.id.actionSaveGallery)?.isVisible = hasImg
        if (hasImg) {
            binding.valImage.text = "${e.width}×${e.height} · ${HistoryAdapter.formatSize(e.imageBytes.toLong())}"
            loadFullImage(e.imageFile!!)
        }

        val reqId = e.requestId
        binding.rowRequest.isVisible = !reqId.isNullOrBlank()
        binding.btnViewLogs.isVisible = !reqId.isNullOrBlank()
        if (!reqId.isNullOrBlank()) {
            binding.valRequest.text = reqId
            binding.btnViewLogs.setOnClickListener {
                startActivity(
                    Intent(this, LogActivity::class.java)
                        .putExtra(LogActivity.EXTRA_REQUEST_ID, reqId)
                )
            }
        }

        val detail = e.detail
        binding.cardDetail.isVisible = !detail.isNullOrBlank()
        if (!detail.isNullOrBlank()) binding.txtDetailBody.text = detail

        val params = e.paramsSummary
        binding.cardParams.isVisible = !params.isNullOrBlank()
        if (!params.isNullOrBlank()) binding.txtParamsBody.text = params
    }

    private fun loadFullImage(filename: String) {
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                val f = ActionHistory.imageFile(this@HistoryDetailActivity, filename)
                if (!f.exists()) return@withContext null
                try {
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(f.absolutePath, opts)
                    var sample = 1
                    while (maxOf(opts.outWidth, opts.outHeight) / (sample * 2) >= FULL_DECODE_MAX) sample *= 2
                    BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
                } catch (e: Throwable) {
                    TraceLog.w(TAG, "Decode failed: ${e.message}")
                    null
                }
            }
            if (bmp != null) {
                binding.imgFull.setImageBitmap(bmp)
                binding.imageContainer.isVisible = true
            }
        }
    }

    private fun onMenu(item: MenuItem): Boolean {
        val e = entry ?: return false
        return when (item.itemId) {
            R.id.actionShareImage -> {
                shareImage(e)
                true
            }
            R.id.actionSaveGallery -> {
                saveToGallery(e)
                true
            }
            R.id.actionDeleteEntry -> {
                ActionHistory.deleteEntry(this, e.id) {
                    runOnUiThread {
                        Toast.makeText(this, R.string.history_deleted, Toast.LENGTH_SHORT).show()
                        finish()
                    }
                }
                true
            }
            else -> false
        }
    }

    private fun shareImage(e: ActionHistoryStore.Entry) {
        val filename = e.imageFile ?: return
        val file = ActionHistory.imageFile(this, filename)
        if (!file.exists()) return
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val send = Intent(Intent.ACTION_SEND)
                .setType("image/jpeg")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(send, getString(R.string.history_share)))
        } catch (ex: Exception) {
            TraceLog.w(TAG, "Share image failed", ex)
        }
    }

    private fun saveToGallery(e: ActionHistoryStore.Entry) {
        val filename = e.imageFile ?: return
        val src = ActionHistory.imageFile(this, filename)
        if (!src.exists()) return
        lifecycleScope.launch {
            val err = withContext(Dispatchers.IO) { copyToMediaStore(src, e.action, e.ts) }
            if (err == null) {
                Toast.makeText(this@HistoryDetailActivity, R.string.history_saved_gallery, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(
                    this@HistoryDetailActivity,
                    getString(R.string.history_save_failed, err),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun copyToMediaStore(src: File, action: String, ts: Long): String? {
        return try {
            val stamp = FILE_TIME.format(Instant.ofEpochMilli(ts))
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "android_cam_${action}_$stamp.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/AndroidCameraMCP")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return "MediaStore returned null URI"
            resolver.openOutputStream(uri)?.use { out ->
                src.inputStream().use { input -> input.copyTo(out) }
            } ?: return "Could not open output stream"
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            null
        } catch (e: Exception) {
            TraceLog.w(TAG, "Save to gallery failed", e)
            e.message ?: e.javaClass.simpleName
        }
    }

    companion object {
        const val EXTRA_ENTRY_ID = "entry_id"
        private const val TAG = "HistoryDetail"
        private const val FULL_DECODE_MAX = 2048
        private val FULL_TIME: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
        private val FILE_TIME: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss").withZone(ZoneId.systemDefault())
    }
}
