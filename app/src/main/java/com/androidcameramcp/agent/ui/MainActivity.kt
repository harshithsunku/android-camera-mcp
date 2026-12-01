package com.androidcameramcp.agent.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.androidcameramcp.agent.R
import com.androidcameramcp.agent.agent.DeviceHealth
import com.androidcameramcp.agent.databinding.ActivityMainBinding
import com.androidcameramcp.agent.discovery.GatewayDiscovery
import com.androidcameramcp.agent.log.TraceLog
import com.androidcameramcp.agent.service.CameraAgentService
import com.androidcameramcp.agent.service.CameraAgentService.Phase
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * UI only. The camera, the gateway connection and the agent live in
 * [CameraAgentService]; this Activity starts/stops it and shows its status,
 * the last picture and the trace log.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var service: CameraAgentService? = null
    private var statusJob: Job? = null
    private var connectAfterPermission = false
    private var shownImageVersion = -1
    private var lastStatus = CameraAgentService.Status()
    private var healthText = ""
    private var healthReadAt = 0L
    private val prefs by lazy { getSharedPreferences("agent", Context.MODE_PRIVATE) }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results[Manifest.permission.CAMERA] == true || hasCameraPermission()
        if (!granted) {
            connectAfterPermission = false
            TraceLog.w(TAG, "Camera permission denied")
            Toast.makeText(this, R.string.permission_camera_rationale, Toast.LENGTH_LONG).show()
        } else if (connectAfterPermission) {
            connectAfterPermission = false
            connect()
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = (binder as CameraAgentService.LocalBinder).service
            service = s
            statusJob?.cancel()
            statusJob = lifecycleScope.launch { s.status.collect { render(it) } }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            statusJob?.cancel()
            render(lastStatus.copy(running = false, phase = Phase.STOPPED, busy = ""))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsets()

        binding.toolbar.subtitle = "v" + appVersion()
        prefs.getString(PREF_HOST, null)?.let { binding.editHost.setText(it) }
        val savedPort = try {
            prefs.getInt(PREF_PORT, CameraAgentService.DEFAULT_PORT)
        } catch (_: ClassCastException) {
            prefs.getString(PREF_PORT, null)?.toIntOrNull() ?: CameraAgentService.DEFAULT_PORT
        }
        binding.editPort.setText(savedPort.toString())

        binding.btnConnect.setOnClickListener { connect() }
        binding.btnDiscover.setOnClickListener { discoverGateway() }
        binding.btnDisconnect.setOnClickListener { disconnect() }
        binding.btnCapture.setOnClickListener { testCapture() }
        binding.btnBattery.setOnClickListener { openBatterySettings() }
        binding.btnOpenLogs.setOnClickListener { startActivity(Intent(this, LogActivity::class.java)) }
        binding.btnClearLog.setOnClickListener { TraceLog.clearScreen() }

        render(lastStatus)
        observeLog()
        startTicker()
        showLastCrashIfAny()
        requestPermissionsIfNeeded()
    }

    override fun onStart() {
        super.onStart()
        // Flag 0: attach to the service when it runs, but do not create it.
        bindService(Intent(this, CameraAgentService::class.java), serviceConnection, 0)
    }

    override fun onResume() {
        super.onResume()
        binding.groupBattery.isVisible = !ignoringBatteryOptimizations()
    }

    override fun onStop() {
        statusJob?.cancel()
        statusJob = null
        try {
            unbindService(serviceConnection)
        } catch (_: IllegalArgumentException) {
        }
        service = null
        super.onStop()
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            binding.appBar.updatePadding(top = bars.top)
            binding.root.updatePadding(left = bars.left, right = bars.right)
            binding.scroll.updatePadding(bottom = maxOf(bars.bottom, ime.bottom))
            insets
        }
    }

    // ---- Permissions / battery ----

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestPermissionsIfNeeded(): Boolean {
        val needed = mutableListOf<String>()
        if (!hasCameraPermission()) needed.add(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isEmpty()) return false
        permissionLauncher.launch(needed.toTypedArray())
        return true
    }

    private fun ignoringBatteryOptimizations(): Boolean = try {
        getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) ?: true
    } catch (_: Exception) {
        true
    }

    @SuppressLint("BatteryLife")
    private fun openBatterySettings() {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(Uri.parse("package:$packageName"))
        try {
            startActivity(direct)
        } catch (_: ActivityNotFoundException) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e: ActivityNotFoundException) {
                TraceLog.w(TAG, "No battery optimization settings screen", e)
            }
        }
    }

    // ---- Actions ----

    private fun discoverGateway() {
        if (lastStatus.running) {
            Toast.makeText(this, "Disconnect first", Toast.LENGTH_SHORT).show()
            return
        }
        binding.btnDiscover.isEnabled = false
        binding.btnDiscover.text = getString(R.string.discovering)
        lifecycleScope.launch {
            try {
                val found = withContext(Dispatchers.IO) {
                    GatewayDiscovery(this@MainActivity).discover(4_000L)
                }
                if (found.isEmpty()) {
                    Toast.makeText(this@MainActivity, R.string.discover_none, Toast.LENGTH_LONG).show()
                    return@launch
                }
                if (found.size == 1) {
                    val g = found[0]
                    binding.editHost.setText(g.host)
                    binding.editPort.setText(g.port.toString())
                    Toast.makeText(this@MainActivity, "${g.name} @ ${g.host}:${g.port}", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val labels = found.map { "${it.name}  ${it.host}:${it.port}" }.toTypedArray()
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle(R.string.discover_pick)
                    .setItems(labels) { _, which ->
                        val g = found[which]
                        binding.editHost.setText(g.host)
                        binding.editPort.setText(g.port.toString())
                    }
                    .show()
            } catch (e: Exception) {
                TraceLog.w(TAG, "Discover failed: ${e.message}")
                Toast.makeText(this@MainActivity, R.string.discover_none, Toast.LENGTH_LONG).show()
            } finally {
                binding.btnDiscover.isEnabled = !lastStatus.running
                binding.btnDiscover.setText(R.string.discover)
            }
        }
    }

    private fun connect() {
        val host = binding.editHost.text?.toString()?.trim().orEmpty()
        binding.layoutHost.error = null
        binding.layoutPort.error = null
        if (host.isEmpty()) {
            binding.layoutHost.error = getString(R.string.error_host)
            return
        }
        val port = binding.editPort.text?.toString()?.trim()?.toIntOrNull()
        if (port == null || port !in 1..65535) {
            binding.layoutPort.error = getString(R.string.error_port)
            return
        }
        if (!hasCameraPermission()) {
            connectAfterPermission = true
            requestPermissionsIfNeeded()
            return
        }
        prefs.edit().putString(PREF_HOST, host).putInt(PREF_PORT, port).apply()
        TraceLog.i(TAG, "Connect pressed: $host:$port")
        try {
            ContextCompat.startForegroundService(this, CameraAgentService.connectIntent(this, host, port))
        } catch (e: Exception) {
            TraceLog.e(TAG, "Cannot start agent service", e)
            Toast.makeText(this, "Cannot start agent: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun disconnect() {
        TraceLog.i(TAG, "Disconnect pressed")
        try {
            startService(CameraAgentService.stopIntent(this))
        } catch (e: Exception) {
            TraceLog.e(TAG, "Cannot stop agent service", e)
        }
    }

    private fun testCapture() {
        val s = service
        if (s == null || !s.status.value.running) {
            Toast.makeText(this, R.string.connect_first, Toast.LENGTH_LONG).show()
            return
        }
        binding.btnCapture.isEnabled = false
        binding.progressCapture.isVisible = true
        lifecycleScope.launch {
            try {
                s.localCapture() // the image arrives through the status flow
            } catch (e: Exception) {
                TraceLog.w(TAG, "Test capture failed: ${e.message}")
                Toast.makeText(this@MainActivity, "Capture error: ${e.message}", Toast.LENGTH_LONG).show()
            } finally {
                binding.btnCapture.isEnabled = true
                binding.progressCapture.isVisible = false
            }
        }
    }

    // ---- Log ----

    private fun observeLog() {
        val warn = ContextCompat.getColor(this, R.color.log_warn)
        val error = ContextCompat.getColor(this, R.color.log_error)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // StateFlow drops intermediate values while we sleep, which throttles redraws.
                TraceLog.entries.collect { entries ->
                    renderLog(entries, warn, error)
                    delay(LOG_REFRESH_MS) // at most a few redraws per second
                }
            }
        }
    }

    private fun renderLog(entries: List<TraceLog.Entry>, warn: Int, error: Int) {
        if (entries.isEmpty()) {
            binding.txtLog.setText(R.string.log_empty)
            return
        }
        val scroll = binding.logScroll
        val child = scroll.getChildAt(0)
        val atBottom = child == null || scroll.scrollY + scroll.height >= child.height - 48
        val sb = SpannableStringBuilder()
        for (e in entries.takeLast(LOG_LINES)) {
            val start = sb.length
            sb.append(e.format()).append('\n')
            val color = when (e.level) {
                TraceLog.Level.WARN -> warn
                TraceLog.Level.ERROR -> error
                else -> null
            }
            if (color != null) {
                sb.setSpan(ForegroundColorSpan(color), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        binding.txtLog.text = sb
        if (atBottom) scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun showLastCrashIfAny() {
        val report = TraceLog.lastCrash() ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.crash_title)
            .setMessage(report.lineSequence().take(12).joinToString("\n"))
            .setPositiveButton(R.string.crash_copy) { _, _ ->
                getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("camera-agent-crash", report))
                TraceLog.clearCrash()
            }
            .setNegativeButton(R.string.crash_dismiss) { _, _ -> TraceLog.clearCrash() }
            .setNeutralButton(R.string.log_open_all) { _, _ ->
                TraceLog.clearCrash() // already imported into the log database
                startActivity(Intent(this, LogActivity::class.java))
            }
            .show()
    }

    // ---- Status ----

    private fun startTicker() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    renderTimes(lastStatus)
                    delay(1_000)
                }
            }
        }
    }

    private fun render(status: CameraAgentService.Status) {
        lastStatus = status
        val (label, colorRes) = when (status.phase) {
            Phase.STOPPED -> R.string.status_stopped to R.color.status_idle
            Phase.STARTING -> R.string.status_starting to R.color.status_busy
            Phase.CONNECTING -> R.string.status_connecting to R.color.status_busy
            Phase.CONNECTED -> R.string.status_connected to R.color.status_busy
            Phase.REGISTERED -> R.string.status_online to R.color.status_online
            Phase.WAITING -> R.string.status_waiting to R.color.status_error
        }
        binding.txtStatus.setText(label)
        binding.statusDot.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
        binding.txtStatusDetail.text = status.detail
        binding.txtStatusDetail.isVisible = status.detail.isNotEmpty()
        binding.txtBusy.text = getString(R.string.busy_now, status.busy)
        binding.txtBusy.isVisible = status.busy.isNotEmpty()
        binding.txtWarning.text = status.cameraError
        binding.txtWarning.isVisible = status.cameraError.isNotEmpty()

        binding.valDevice.text = status.deviceId.ifEmpty { "—" }
        binding.valGateway.text = status.gateway.ifEmpty { "—" }
        binding.valCommands.text = getString(R.string.commands_count, status.commandsOk, status.commandsFailed)
        binding.valLastCommand.text = status.lastCommand.ifEmpty { "—" }
        binding.valStream.text = status.stream.ifEmpty { getString(R.string.stream_off) }
        if (status.cameras.isNotEmpty()) binding.txtCaps.text = status.cameras

        binding.btnConnect.isEnabled = !status.running
        binding.btnDiscover.isEnabled = !status.running
        binding.btnDisconnect.isEnabled = status.running
        binding.editHost.isEnabled = !status.running
        binding.editPort.isEnabled = !status.running
        binding.btnCapture.isEnabled = status.running && !binding.progressCapture.isVisible

        renderImage(status)
        renderTimes(status)
    }

    private fun renderTimes(status: CameraAgentService.Status) {
        val now = SystemClock.elapsedRealtime()
        binding.txtUptime.text = if (status.phase == Phase.REGISTERED && status.onlineSince > 0) {
            getString(R.string.online_for, duration(now - status.onlineSince))
        } else {
            ""
        }
        binding.valLastContact.text = if (status.running && status.lastRxAt > 0) {
            getString(R.string.seconds_ago, ((now - status.lastRxAt) / 1000).toInt())
        } else {
            "—"
        }
        if (now - healthReadAt > HEALTH_REFRESH_MS || healthText.isEmpty()) {
            healthReadAt = now
            healthText = try {
                DeviceHealth.summary(this)
            } catch (_: Throwable) {
                ""
            }
        }
        binding.valPhone.text = healthText.ifEmpty { "—" }
    }

    private fun renderImage(status: CameraAgentService.Status) {
        if (status.imageVersion == shownImageVersion) return
        val image = service?.lastImage ?: return
        shownImageVersion = status.imageVersion
        binding.txtImageInfo.text = status.imageInfo
        binding.txtImageInfo.isVisible = status.imageInfo.isNotEmpty()
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.Default) {
                try {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(image.jpeg, 0, image.jpeg.size, bounds)
                    var sample = 1
                    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= PREVIEW_DECODE_MAX) sample *= 2
                    BitmapFactory.decodeByteArray(
                        image.jpeg, 0, image.jpeg.size,
                        BitmapFactory.Options().apply { inSampleSize = sample },
                    )
                } catch (e: Throwable) {
                    TraceLog.w(TAG, "Cannot show image: ${e.message}")
                    null
                }
            }
            if (bmp != null) {
                binding.imgPreview.setImageBitmap(bmp)
                binding.txtNoImage.isVisible = false
            }
        }
    }

    private fun duration(ms: Long): String {
        val s = ms / 1000
        return when {
            s < 60 -> "${s}s"
            s < 3600 -> "${s / 60}m ${s % 60}s"
            else -> "${s / 3600}h ${(s % 3600) / 60}m"
        }
    }

    private fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (_: Exception) {
        "?"
    }

    companion object {
        private const val TAG = "UI"
        private const val PREF_HOST = "host"
        private const val PREF_PORT = "port"
        private const val LOG_LINES = 200
        private const val LOG_REFRESH_MS = 300L
        private const val HEALTH_REFRESH_MS = 15_000L
        private const val PREVIEW_DECODE_MAX = 1200
    }
}
