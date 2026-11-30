package com.androidcameramcp.agent.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.androidcameramcp.agent.R
import com.androidcameramcp.agent.agent.AgentCore
import com.androidcameramcp.agent.camera.CameraController
import com.androidcameramcp.agent.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Foreground service that owns the camera, the gateway connection and the agent.
 *
 * CameraX is bound to this service's lifecycle, not to the Activity, so the
 * phone keeps answering capture requests with the screen off, the app in the
 * background, or after a screen rotation. A partial wake lock and a Wi-Fi lock
 * keep the CPU and network awake while connected.
 *
 * Control: start with [connectIntent] (via startForegroundService) and stop
 * with [stopIntent]. The Activity binds to observe [status] and to run a local
 * test capture.
 */
class CameraAgentService : LifecycleService() {

    data class Status(
        val running: Boolean = false,
        val connection: String = "Disconnected",
        val detail: String = "",
        val deviceId: String = "",
        val capabilities: String = "",
    )

    inner class LocalBinder : Binder() {
        val service: CameraAgentService get() = this@CameraAgentService
    }

    private val tag = "CameraAgentService"
    private val binder = LocalBinder()
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var camera: CameraController
    private var agent: AgentCore? = null
    private var connectJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        cameraExecutor = Executors.newSingleThreadExecutor()
        camera = CameraController(this, cameraExecutor) { err ->
            _status.update { it.copy(detail = err) }
        }
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_CONNECT -> {
                val host = intent.getStringExtra(EXTRA_HOST).orEmpty()
                val port = intent.getIntExtra(EXTRA_PORT, DEFAULT_PORT)
                if (startInForeground() && host.isNotEmpty()) {
                    connect(host, port)
                } else {
                    shutdown()
                }
            }
            ACTION_STOP -> shutdown()
            // Restarted by the system without our intent: nothing to resume.
            else -> shutdown()
        }
        return START_NOT_STICKY
    }

    private fun startInForeground(): Boolean = try {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
        true
    } catch (e: Exception) {
        // e.g. camera permission missing, or started from the background.
        Log.e(tag, "startForeground failed", e)
        _status.update { it.copy(running = false, detail = "Cannot start service: ${e.message}") }
        false
    }

    private fun connect(host: String, port: Int) {
        connectJob?.cancel()
        connectJob = lifecycleScope.launch {
            agent?.stop()
            agent = null
            _status.update { it.copy(running = true, connection = "Starting camera…", detail = "") }

            try {
                camera.start(this@CameraAgentService)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Keep going: the agent retries opening the camera on each command.
                Log.e(tag, "Camera start failed", e)
                _status.update { it.copy(detail = "Camera error: ${e.message}") }
            }
            _status.update { it.copy(capabilities = capabilitySummary()) }

            acquireLocks()
            val a = AgentCore(applicationContext, lifecycleScope, camera) { line ->
                _status.update { it.copy(connection = line) }
            }
            agent = a
            _status.update { it.copy(deviceId = a.deviceId) }
            a.start(host, port)
        }
    }

    private fun shutdown() {
        connectJob?.cancel()
        connectJob = null
        agent?.stop()
        agent = null
        camera.stop()
        releaseLocks()
        _status.update { Status(deviceId = it.deviceId, capabilities = it.capabilities) }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Local test capture for the Activity. Only valid while the service runs. */
    suspend fun localCapture(): CameraController.CaptureResult {
        val a = agent ?: throw IllegalStateException("Agent is not running. Press Connect first.")
        return a.localCapture()
    }

    private fun capabilitySummary(): String {
        val cams = camera.cameras()
        if (cams.isEmpty()) return "No cameras reported"
        return cams.joinToString("\n") { c ->
            val active = if (c.id == camera.activeCameraId) " (active)" else ""
            "camera ${c.id} ${c.facing}$active: zoom ${"%.1f".format(c.zoomMin)}-${"%.1f".format(c.zoomMax)}x, " +
                "${c.maxJpegWidth}x${c.maxJpegHeight}, controls=${c.controls.joinToString(",")}"
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AndroidCameraMCP:agent").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "AndroidCameraMCP:agent").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        try {
            wifiLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
        wifiLock = null
    }

    override fun onDestroy() {
        connectJob?.cancel()
        connectJob = null
        agent?.stop()
        agent = null
        camera.stop()
        releaseLocks()
        cameraExecutor.shutdown()
        _status.update { it.copy(running = false) }
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val channelId = "camera_agent"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, channelId)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val NOTIFICATION_ID = 42
        private const val ACTION_CONNECT = "com.androidcameramcp.agent.CONNECT"
        private const val ACTION_STOP = "com.androidcameramcp.agent.STOP"
        private const val EXTRA_HOST = "host"
        private const val EXTRA_PORT = "port"
        const val DEFAULT_PORT = 8765

        fun connectIntent(context: Context, host: String, port: Int): Intent =
            Intent(context, CameraAgentService::class.java)
                .setAction(ACTION_CONNECT)
                .putExtra(EXTRA_HOST, host)
                .putExtra(EXTRA_PORT, port)

        fun stopIntent(context: Context): Intent =
            Intent(context, CameraAgentService::class.java).setAction(ACTION_STOP)
    }
}
