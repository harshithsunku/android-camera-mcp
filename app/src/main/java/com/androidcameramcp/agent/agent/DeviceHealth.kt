package com.androidcameramcp.agent.agent

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import org.json.JSONObject

/** Battery and thermal snapshot, sent with heartbeats and get_status. */
object DeviceHealth {

    fun snapshot(context: Context): JSONObject {
        val json = JSONObject()
        try {
            val bm = context.getSystemService(BatteryManager::class.java)
            val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            if (pct in 0..100) json.put("battery_pct", pct)
            json.put("charging", bm?.isCharging ?: false)
        } catch (_: Exception) {
        }
        try {
            // Sticky broadcast: returns the last value without registering a receiver.
            val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tenths = sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            if (tenths != null && tenths != Int.MIN_VALUE) json.put("battery_temp_c", tenths / 10.0)
        } catch (_: Exception) {
        }
        val status = thermalStatus(context)
        json.put("thermal", thermalName(status))
        json.put("thermal_level", status)
        try {
            json.put("power_save", context.getSystemService(PowerManager::class.java)?.isPowerSaveMode ?: false)
        } catch (_: Exception) {
        }
        return json
    }

    fun thermalStatus(context: Context): Int = try {
        context.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: -1
    } catch (_: Exception) {
        -1
    }

    fun thermalName(status: Int): String = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "none"
        PowerManager.THERMAL_STATUS_LIGHT -> "light"
        PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
        PowerManager.THERMAL_STATUS_SEVERE -> "severe"
        PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
        else -> "unknown"
    }

    /** Short text for the UI, e.g. "87% charging · 31.5°C · thermal none". */
    fun summary(context: Context): String {
        val h = snapshot(context)
        return buildList {
            if (h.has("battery_pct")) {
                add("${h.getInt("battery_pct")}%" + if (h.optBoolean("charging")) " charging" else "")
            }
            if (h.has("battery_temp_c")) add("%.1f°C".format(h.getDouble("battery_temp_c")))
            add("thermal ${h.optString("thermal")}")
            if (h.optBoolean("power_save")) add("power saver ON")
        }.joinToString(" · ")
    }
}
