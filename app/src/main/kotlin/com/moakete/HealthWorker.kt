package com.moakete

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** يشغّل الفحص الشامل كاملاً. يُستدعى من العامل اليومي ومن زر "فحص الآن". */
object HealthRunner {
    suspend fun runFull(ctx: Context): HealthReport = withContext(Dispatchers.IO) {
        val checks = mutableListOf<Check>()
        try { checks += HealthChecksSystem.run(ctx) } catch (e: Throwable) {
            checks += Check("عام", "فحص النظام", Status.FAIL, e.toString())
        }
        try { checks += HealthChecksData.run(ctx) } catch (e: Throwable) {
            checks += Check("عام", "فحص البيانات", Status.FAIL, e.toString())
        }
        try { checks += HealthChecksData.firestoreProbe(ctx) } catch (e: Throwable) {
            checks += Check("عام", "فحص القاعدة المشتركة", Status.FAIL, e.toString())
        }
        // تجميع الفحوص حسب المجموعة لتظهر كل مجموعة مرة واحدة
        val report = HealthReport(System.currentTimeMillis(), checks.groupBy { it.group }.values.flatten())
        HealthStore.save(ctx, report)
        HealthLog.event(ctx, "health_run", "overall=${report.overall.name} ok=${report.count(Status.OK)} " +
                "warn=${report.count(Status.WARN)} fail=${report.count(Status.FAIL)}")
        report
    }
}

/** فحص شامل مرة كل 24 ساعة، حتى لو التطبيق مغلق. */
class HealthWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        const val UNIQUE_NAME = "daily_health_check"
        private const val ONE_TIME_NAME = "health_check_now"
        private const val CHANNEL_ID = "health_alerts_channel"
        private const val NOTIFICATION_ID = 2001

        fun schedulePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<HealthWorker>(24, TimeUnit.HOURS).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_NAME, ExistingPeriodicWorkPolicy.KEEP, request
            )
        }

        fun runNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<HealthWorker>().build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                ONE_TIME_NAME, ExistingWorkPolicy.REPLACE, request
            )
        }
    }

    override suspend fun doWork(): Result {
        return try {
            val report = HealthRunner.runFull(applicationContext)
            if (report.overall == Status.FAIL) notifyFailure(report)
            Result.success()
        } catch (e: Throwable) {
            // لا نعيد المحاولة في حلقة — الفحص التالي بعد 24 ساعة
            HealthLog.error(applicationContext, "health_worker", e.toString())
            Result.success()
        }
    }

    @SuppressLint("MissingPermission")
    private fun notifyFailure(report: HealthReport) {
        try {
            val ctx = applicationContext
            if (!NotificationManagerCompat.from(ctx).areNotificationsEnabled()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = ctx.getSystemService(NotificationManager::class.java)
                nm?.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "تقارير تشخيص التطبيق", NotificationManager.IMPORTANCE_LOW)
                )
            }
            val open = PendingIntent.getActivity(
                ctx, 2002, Intent(ctx, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("تشخيص مواقيتي: يوجد ${report.count(Status.FAIL)} عطل")
                .setContentText("افتح الإعدادات ← تشخيص التطبيق لرؤية التفاصيل")
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            NotificationManagerCompat.from(ctx).notify(NOTIFICATION_ID, n)
        } catch (e: Throwable) {
            HealthLog.error(applicationContext, "health_notify", e.toString())
        }
    }
}
