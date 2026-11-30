package com.androidcameramcp.agent.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.androidcameramcp.agent.R
import com.androidcameramcp.agent.agent.AgentCore
import com.androidcameramcp.agent.camera.CameraController
import com.androidcameramcp.agent.databinding.ActivityMainBinding
import com.androidcameramcp.agent.service.CameraAgentService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private lateinit var cameraController: CameraController
    private var agent: AgentCore? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results[Manifest.permission.CAMERA] == true
        if (granted) {
            onCameraPermissionGranted()
        } else {
            Toast.makeText(this, "Camera permission is required", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        cameraController = CameraController(this, cameraExecutor)

        binding.btnConnect.setOnClickListener { connect() }
        binding.btnDisconnect.setOnClickListener { disconnect() }
        binding.btnCapture.setOnClickListener { testCapture() }

        ensurePermissions()
    }

    private fun ensurePermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            onCameraPermissionGranted()
        }
    }

    private fun onCameraPermissionGranted() {
        lifecycleScope.launch {
            try {
                cameraController.bind(this@MainActivity)
                val caps = cameraController.discoverCapabilities()
                binding.txtCaps.text = "Capabilities:\n$caps"
            } catch (e: Exception) {
                binding.txtDetail.text = "Camera bind error: ${e.message}"
            }
        }
    }

    private fun connect() {
        val host = binding.editHost.text?.toString()?.trim().orEmpty()
        val portStr = binding.editPort.text?.toString()?.trim().orEmpty()
        if (host.isEmpty()) {
            Toast.makeText(this, "Enter gateway host", Toast.LENGTH_SHORT).show()
            return
        }
        val port = portStr.toIntOrNull() ?: 8765

        agent?.stop()
        agent = AgentCore(
            context = applicationContext,
            scope = lifecycleScope,
            camera = cameraController,
            lifecycleOwner = this,
            onStatus = { status ->
                runOnUiThread {
                    binding.txtStatus.text = status
                    binding.txtDetail.text = status
                }
            },
        )
        agent?.start(host, port)

        val intent = Intent(this, CameraAgentService::class.java)
        ContextCompat.startForegroundService(this, intent)

        binding.btnConnect.isEnabled = false
        binding.btnDisconnect.isEnabled = true
    }

    private fun disconnect() {
        agent?.stop()
        agent = null
        stopService(Intent(this, CameraAgentService::class.java))
        binding.btnConnect.isEnabled = true
        binding.btnDisconnect.isEnabled = false
        binding.txtStatus.text = getString(R.string.status_disconnected)
    }

    private fun testCapture() {
        lifecycleScope.launch {
            try {
                binding.txtDetail.text = "Capturing…"
                val result = withContext(Dispatchers.Default) {
                    agent?.localCapture() ?: cameraController.capture(90)
                }
                val bmp = BitmapFactory.decodeByteArray(result.jpeg, 0, result.jpeg.size)
                binding.imgPreview.setImageBitmap(bmp)
                binding.txtDetail.text =
                    "Captured ${result.width}x${result.height} (${result.jpeg.size} bytes)"
            } catch (e: Exception) {
                binding.txtDetail.text = "Capture error: ${e.message}"
                Toast.makeText(this@MainActivity, e.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        agent?.stop()
        cameraController.unbind()
        cameraExecutor.shutdown()
    }
}
