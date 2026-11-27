package com.moakete

import android.app.Application

/**
 * نقطة بدء التطبيق (قبل أي Activity أو Receiver أو Service).
 * تثبّت مسجّل الأعطال وتجدول الفحص الشامل اليومي.
 */
class MoaketeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        HealthLog.installCrashHandler(this)
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Throwable) { "?" }
        HealthLog.event(this, "app_start", "version=$version")
        try {
            HealthWorker.schedulePeriodic(this)
        } catch (e: Throwable) {
            HealthLog.error(this, "schedule_health_worker", e.toString())
        }
    }
}
