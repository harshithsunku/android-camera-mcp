package com.androidcameramcp.agent.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.androidcameramcp.agent.AgentPrefs
import com.androidcameramcp.agent.R
import com.androidcameramcp.agent.databinding.ActivityMainBinding
import com.androidcameramcp.agent.log.TraceLog
import com.androidcameramcp.agent.service.CameraAgentService
import com.androidcameramcp.agent.service.CameraAgentService.Phase
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Navigation shell hosting 4 dedicated tabs via BottomNavigationView:
 *  - Camera (HomeFragment): connection status & spacious latest capture preview
 *  - History (HistoryFragment): configurable history of AI actions & captured images
 *  - Logs (LogsFragment): full-screen live SQLite log feed
 *  - Settings (SettingsFragment): gateway host/port, mDNS, history limit, device info
 *
 * The camera, TCP connection and agent continue to live in [CameraAgentService].
 */
class MainActivity : AppCompatActivity(), AgentHost {

    private lateinit var binding: ActivityMainBinding
    private var boundService: CameraAgentService? = null
    private var statusJob: Job? = null
    private var pendingConnect: Pair<String, Int>? = null
    private var activeTabId: Int = R.id.nav_home

    private val _statusFlow = MutableStateFlow(CameraAgentService.Status())
    override val statusFlow: StateFlow<CameraAgentService.Status> = _statusFlow.asStateFlow()
    override val service: CameraAgentService? get() = boundService

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results[Manifest.permission.CAMERA] == true || hasCameraPermission()
        val pending = pendingConnect
        pendingConnect = null
        if (!granted) {
            TraceLog.w(TAG, "Camera permission denied")
            Toast.makeText(this, R.string.permission_camera_rationale, Toast.LENGTH_LONG).show()
        } else if (pending != null) {
            connectTo(pending.first, pending.second)
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = (binder as CameraAgentService.LocalBinder).service
            boundService = s
            statusJob?.cancel()
            statusJob = lifecycleScope.launch {
                s.status.collect { _statusFlow.value = it }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            boundService = null
            statusJob?.cancel()
            _statusFlow.value = _statusFlow.value.copy(running = false, phase = Phase.STOPPED, busy = "")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsets()

        binding.toolbar.subtitle = "v" + appVersion()

        activeTabId = savedInstanceState?.getInt(STATE_TAB, R.id.nav_home) ?: R.id.nav_home
        if (savedInstanceState == null) {
            selectTab(activeTabId)
        } else {
            updateToolbarTitle(activeTabId)
        }
        binding.bottomNav.selectedItemId = activeTabId
        binding.bottomNav.setOnItemSelectedListener { item ->
            if (item.itemId != activeTabId || supportFragmentManager.findFragmentByTag(tagForTab(item.itemId)) == null) {
                selectTab(item.itemId)
            }
            true
        }

        showLastCrashIfAny()
        requestPermissionsIfNeeded()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_TAB, activeTabId)
    }

    override fun onStart() {
        super.onStart()
        // Flag 0: attach to the service when it runs, but do not create it.
        bindService(Intent(this, CameraAgentService::class.java), serviceConnection, 0)
    }

    override fun onStop() {
        statusJob?.cancel()
        statusJob = null
        try {
            unbindService(serviceConnection)
        } catch (_: IllegalArgumentException) {
        }
        boundService = null
        super.onStop()
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            binding.appBar.updatePadding(top = bars.top)
            binding.root.updatePadding(left = bars.left, right = bars.right)
            val imeVisible = ime.bottom > 0
            binding.bottomNav.isVisible = !imeVisible
            binding.bottomNav.updatePadding(bottom = bars.bottom)
            binding.fragmentContainer.updatePadding(bottom = if (imeVisible) ime.bottom else 0)
            insets
        }
    }

    // ---- Tabs ----

    private fun selectTab(tabId: Int) {
        activeTabId = tabId
        val targetTag = tagForTab(tabId)
        val fm = supportFragmentManager
        val tx = fm.beginTransaction()

        for (id in ALL_TABS) {
            val tag = tagForTab(id)
            val existing = fm.findFragmentByTag(tag)
            if (id == tabId) {
                if (existing == null) {
                    tx.add(R.id.fragmentContainer, createFragment(id), tag)
                } else {
                    tx.show(existing)
                }
            } else if (existing != null && !existing.isHidden) {
                tx.hide(existing)
            }
        }
        tx.commit()
        updateToolbarTitle(tabId)
    }

    private fun updateToolbarTitle(tabId: Int) {
        val titleRes = when (tabId) {
            R.id.nav_history -> R.string.history_title
            R.id.nav_logs -> R.string.logs_title
            R.id.nav_settings -> R.string.nav_settings
            else -> R.string.app_title
        }
        binding.toolbar.setTitle(titleRes)
    }

    private fun tagForTab(tabId: Int): String = "tab_$tabId"

    private fun createFragment(tabId: Int): Fragment = when (tabId) {
        R.id.nav_history -> HistoryFragment()
        R.id.nav_logs -> LogsFragment()
        R.id.nav_settings -> SettingsFragment()
        else -> HomeFragment()
    }

    override fun openSettingsTab() {
        binding.bottomNav.selectedItemId = R.id.nav_settings
    }

    override fun openHistoryTab() {
        binding.bottomNav.selectedItemId = R.id.nav_history
    }

    // ---- Connection ----

    override fun connectWithSavedConfig() {
        val host = AgentPrefs.getHost(this)
        val port = AgentPrefs.getPort(this)
        if (host.isEmpty()) {
            Toast.makeText(this, R.string.configure_gateway_first, Toast.LENGTH_LONG).show()
            openSettingsTab()
            return
        }
        connectTo(host, port)
    }

    override fun connectTo(host: String, port: Int) {
        if (!hasCameraPermission()) {
            pendingConnect = host to port
            requestPermissionsIfNeeded()
            return
        }
        AgentPrefs.setGateway(this, host, port)
        TraceLog.i(TAG, "Connect pressed: $host:$port")
        try {
            ContextCompat.startForegroundService(this, CameraAgentService.connectIntent(this, host, port))
        } catch (e: Exception) {
            TraceLog.e(TAG, "Cannot start agent service", e)
            Toast.makeText(this, "Cannot start agent: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun disconnect() {
        TraceLog.i(TAG, "Disconnect pressed")
        try {
            startService(CameraAgentService.stopIntent(this))
        } catch (e: Exception) {
            TraceLog.e(TAG, "Cannot stop agent service", e)
        }
    }

    // ---- Permissions / battery ----

    override fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    override fun requestPermissions() {
        requestPermissionsIfNeeded()
    }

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

    override fun isIgnoringBatteryOptimizations(): Boolean = try {
        getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) ?: true
    } catch (_: Exception) {
        true
    }

    @SuppressLint("BatteryLife")
    override fun openBatterySettings() {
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

    // ---- Crash report ----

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
                TraceLog.clearCrash()
                startActivity(Intent(this, LogActivity::class.java))
            }
            .show()
    }

    private fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (_: Exception) {
        "?"
    }

    companion object {
        private const val TAG = "UI"
        private const val STATE_TAB = "active_tab"
        private val ALL_TABS = intArrayOf(
            R.id.nav_home,
            R.id.nav_history,
            R.id.nav_logs,
            R.id.nav_settings,
        )
    }
}
