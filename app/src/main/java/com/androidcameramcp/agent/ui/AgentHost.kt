package com.androidcameramcp.agent.ui

import com.androidcameramcp.agent.service.CameraAgentService
import kotlinx.coroutines.flow.StateFlow

/**
 * Shared contract implemented by [MainActivity] so tabs can observe service
 * status and trigger connection / navigation / permission actions cleanly.
 */
interface AgentHost {
    val service: CameraAgentService?
    val statusFlow: StateFlow<CameraAgentService.Status>

    fun connectWithSavedConfig()
    fun connectTo(host: String, port: Int)
    fun disconnect()
    fun openSettingsTab()
    fun openHistoryTab()
    fun openBatterySettings()
    fun isIgnoringBatteryOptimizations(): Boolean
    fun hasCameraPermission(): Boolean
    fun requestPermissions()
}
