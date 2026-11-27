package com.moakete

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * سجل الأحداث والأعطال الدائم للتطبيق.
 *
 * - events.log: سطر لكل حدث مهم (إطلاق منبه، بدء أذان، خطأ تشغيل، تغيّر توقيت...).
 * - crashes/: ملف لكل انهيار غير متوقع (يُكتب قبل أن يُغلق التطبيق).
 * - heartbeat (SharedPreferences "health_prefs"): آخر وقت حدث فيه كل شيء مهم.
 *
 * كل الدوال هنا لا ترمي استثناءات أبداً — التشخيص لا يجب أن يُسقط التطبيق.
 */
object HealthLog {

    private const val TAG = "HealthLog"
    private const val PREFS = "health_prefs"
    private const val MAX_EVENT_LINES = 400
    private const val MAX_CRASH_FILES = 30

    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ENGLISH)

    fun dir(ctx: Context): File = File(ctx.filesDir, "health").apply { mkdirs() }

    fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ── الأحداث ─────────────────────────────────────────────────────────────

    @Synchronized
    fun event(ctx: Context, key: String, msg: String) {
        try {
            val f = File(dir(ctx), "events.log")
            f.appendText("${fmt.format(Date())} | $key | $msg\n", Charsets.UTF_8)
            if (f.length() > 200_000L) {
                val lines = f.readLines(Charsets.UTF_8).takeLast(MAX_EVENT_LINES)
                f.writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "event write failed", e)
        }
    }

    fun error(ctx: Context, key: String, msg: String) {
        event(ctx, "ERROR:$key", msg)
    }

    fun recentEvents(ctx: Context, count: Int = 80): List<String> = try {
        val f = File(dir(ctx), "events.log")
        if (f.exists()) f.readLines(Charsets.UTF_8).takeLast(count) else emptyList()
    } catch (_: Throwable) { emptyList() }

    // ── نبضات (آخر وقت حدث فيه شيء) ───────────────────────────────────────

    fun beat(ctx: Context, key: String) {
        try { prefs(ctx).edit().putLong("beat_$key", System.currentTimeMillis()).apply() } catch (_: Throwable) {}
    }

    fun lastBeat(ctx: Context, key: String): Long =
        try { prefs(ctx).getLong("beat_$key", 0L) } catch (_: Throwable) { 0L }

    /** يسجّل وقت إطلاق منبه أذان معيّن (بالاسم العربي للصلاة). */
    fun alarmFired(ctx: Context, prayerName: String) {
        beat(ctx, "fired_$prayerName")
        event(ctx, "alarm_fired", prayerName)
    }

    fun lastAlarmFired(ctx: Context, prayerName: String): Long = lastBeat(ctx, "fired_$prayerName")

    /** يسجّل جدول الأوقات المجدولة: JSON بالشكل {"الفجر": millis, ...}. */
    fun recordSchedule(ctx: Context, json: String) {
        try {
            prefs(ctx).edit()
                .putString("schedule_json", json)
                .putLong("schedule_at", System.currentTimeMillis())
                .apply()
        } catch (_: Throwable) {}
    }

    fun scheduleJson(ctx: Context): String? =
        try { prefs(ctx).getString("schedule_json", null) } catch (_: Throwable) { null }

    fun scheduleAt(ctx: Context): Long =
        try { prefs(ctx).getLong("schedule_at", 0L) } catch (_: Throwable) { 0L }

    // ── الأعطال غير المتوقعة ────────────────────────────────────────────────

    /** يثبّت معالج الانهيار: يكتب تفاصيل الانهيار إلى ملف ثم يمرّره للمعالج الأصلي. */
    fun installCrashHandler(app: Context) {
        try {
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                try {
                    writeCrash(app, thread.name, throwable)
                } catch (_: Throwable) {
                    // لا شيء — لا نريد انهياراً داخل معالج الانهيار
                }
                previous?.uncaughtException(thread, throwable)
            }
        } catch (_: Throwable) {}
    }

    private fun writeCrash(ctx: Context, threadName: String, t: Throwable) {
        val crashDir = File(dir(ctx), "crashes").apply { mkdirs() }
        val stamp = fmt.format(Date()).replace(":", "-").replace(" ", "_")
        val sw = java.io.StringWriter()
        t.printStackTrace(java.io.PrintWriter(sw))
        val body = buildString {
            append("time: ").append(fmt.format(Date())).append('\n')
            append("thread: ").append(threadName).append('\n')
            append("exception: ").append(t.javaClass.name).append(": ").append(t.message ?: "").append('\n')
            append("device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" | android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
            append("---\n")
            append(sw.toString())
        }
        File(crashDir, "crash_$stamp.txt").writeText(body, Charsets.UTF_8)
        crashDir.listFiles()?.sortedBy { it.name }?.dropLast(MAX_CRASH_FILES)?.forEach { it.delete() }
        // نسخة مختصرة في السجل أيضاً
        File(dir(ctx), "events.log").appendText(
            "${fmt.format(Date())} | CRASH | ${t.javaClass.simpleName}: ${t.message ?: ""}\n", Charsets.UTF_8
        )
    }

    /** أسماء ملفات الانهيار مع أول سطر من كل ملف (للتقرير). */
    fun crashSummaries(ctx: Context): List<String> = try {
        File(dir(ctx), "crashes").listFiles()?.sortedByDescending { it.name }?.map { f ->
            val lines = f.readLines(Charsets.UTF_8)
            "${f.name}: " + (lines.getOrNull(2) ?: "")
        } ?: emptyList()
    } catch (_: Throwable) { emptyList() }
}
