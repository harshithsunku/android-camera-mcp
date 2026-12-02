package com.androidcameramcp.agent

import android.app.Application
import android.os.Build
import com.androidcameramcp.agent.history.ActionHistory
import com.androidcameramcp.agent.log.TraceLog

class AgentApp : Application() {
    override fun onCreate() {
        super.onCreate()
        TraceLog.init(this)
        TraceLog.installCrashHandler()
        ActionHistory.init(this)
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Exception) {
            "?"
        }
        TraceLog.i(
            "App",
            "Started v$version on ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
        )
    }
}
