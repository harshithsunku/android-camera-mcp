package com.androidcameramcp.agent.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.androidcameramcp.agent.R
import com.androidcameramcp.agent.databinding.ActivityMainBinding
import com.androidcameramcp.agent.service.CameraAgentService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * UI only. The camera, the gateway connection and the agent live in
 * [CameraAgentService]; this Activity starts/stops it and shows its status.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var service: CameraAgentService? = null
    private var statusJob: Job? = null
    private var connectAfterPermission = false
    private val prefs by lazy { getSharedPreferences("agent", Context.MODE_PRIVATE) }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results[Manifest.permission.CAMERA] == true || hasCameraPermission()
        if (!granted) {
            connectAfterPermission = false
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
            render(CameraAgentService.Status())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs.getString(PREF_HOST, null)?.let { binding.editHost.setText(it) }
        binding.editPort.setText(prefs.getInt(PREF_PORT, CameraAgentService.DEFAULT_PORT).toString())

        binding.btnConnect.setOnClickListener { connect() }
        binding.btnDisconnect.setOnClickListener { disconnect() }
        binding.btnCapture.setOnClickListener { testCapture() }

        requestPermissionsIfNeeded()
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
        service = null
        super.onStop()
    }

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

    private fun connect() {
        val host = binding.editHost.text?.toString()?.trim().orEmpty()
        if (host.isEmpty()) {
            Toast.makeText(this, "Enter gateway host", Toast.LENGTH_SHORT).show()
            return
        }
        val port = binding.editPort.text?.toString()?.trim()?.toIntOrNull()
        if (port == null || port !in 1..65535) {
            Toast.makeText(this, "Port must be 1-65535", Toast.LENGTH_SHORT).show()
            return
        }
        if (!hasCameraPermission()) {
            connectAfterPermission = true
            requestPermissionsIfNeeded()
            return
        }
        prefs.edit().putString(PREF_HOST, host).putInt(PREF_PORT, port).apply()
        ContextCompat.startForegroundService(this, CameraAgentService.connectIntent(this, host, port))
    }

    private fun disconnect() {
        startService(CameraAgentService.stopIntent(this))
    }

    private fun testCapture() {
        val s = service
        if (s == null || !s.status.value.running) {
            Toast.makeText(this, "Press Connect first (the camera runs in the agent service)", Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch {
            try {
                binding.txtDetail.text = "Capturing…"
                val result = s.localCapture()
                val bmp = withContext(Dispatchers.Default) {
                    BitmapFactory.decodeByteArray(result.jpeg, 0, result.jpeg.size)
                }
                binding.imgPreview.setImageBitmap(bmp)
                binding.txtDetail.text =
                    "Captured ${result.width}x${result.height} (${result.jpeg.size} bytes), camera ${result.cameraId}"
            } catch (e: Exception) {
                binding.txtDetail.text = "Capture error: ${e.message}"
            }
        }
    }

    private fun render(status: CameraAgentService.Status) {
        binding.txtStatus.text = if (status.running) status.connection else getString(R.string.status_disconnected)
        binding.txtDetail.text = listOf(
            status.detail,
            status.deviceId.takeIf { it.isNotEmpty() }?.let { "device_id: $it" }.orEmpty(),
        ).filter { it.isNotEmpty() }.joinToString("\n")
        if (status.capabilities.isNotEmpty()) binding.txtCaps.text = status.capabilities
        binding.btnConnect.isEnabled = !status.running
        binding.btnDisconnect.isEnabled = status.running
    }

    companion object {
        private const val PREF_HOST = "host"
        private const val PREF_PORT = "port"
    }
}
