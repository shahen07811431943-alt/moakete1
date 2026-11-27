package com.moakete

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import android.app.ActivityManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.WorkManager
import org.json.JSONObject
import java.util.Calendar
import java.util.TimeZone

/** فحوص النظام: الجهاز، الأذونات، المنبهات، الخلفية. كل فحص محمي ولا يُسقط التطبيق. */
object HealthChecksSystem {

    private const val MIN = 60_000L
    private const val HOUR = 60 * MIN

    private inline fun guard(group: String, title: String, block: () -> Check): Check =
        try { block() } catch (e: Throwable) {
            Check(group, title, Status.FAIL, "الفحص نفسه فشل: ${e.javaClass.simpleName}: ${e.message}")
        }

    fun run(ctx: Context): List<Check> {
        val out = mutableListOf<Check>()
        out += device(ctx)
        out += permissions(ctx)
        out += alarms(ctx)
        out += background(ctx)
        return out
    }

    // ── الجهاز والنظام ───────────────────────────────────────────────────────
    private fun device(ctx: Context): List<Check> {
        val g = "الجهاز والنظام"
        val list = mutableListOf<Check>()
        list += guard(g, "الجهاز ونسخة أندرويد") {
            Check(g, "الجهاز ونسخة أندرويد", Status.INFO,
                "${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        }
        list += guard(g, "نسخة التطبيق") {
            val v = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
            Check(g, "نسخة التطبيق", Status.INFO, "versionName=$v, minSdk=23, targetSdk=34")
        }
        list += guard(g, "المنطقة الزمنية") {
            val tz = TimeZone.getDefault()
            val offH = tz.getOffset(System.currentTimeMillis()) / 3_600_000.0
            val prev = HealthLog.prefs(ctx).getString("last_tz", null)
            val now = "${tz.id} (UTC%+.1f)".format(offH)
            HealthLog.prefs(ctx).edit().putString("last_tz", now).apply()
            if (prev != null && prev != now)
                Check(g, "المنطقة الزمنية", Status.WARN, "تغيّرت منذ آخر فحص: $prev → $now")
            else Check(g, "المنطقة الزمنية", Status.OK, now)
        }
        list += guard(g, "ساعة الجهاز") {
            val last = HealthLog.lastBeat(ctx, "health_run")
            val now = System.currentTimeMillis()
            if (last > 0 && now < last - MIN)
                Check(g, "ساعة الجهاز", Status.FAIL, "الساعة رجعت للخلف عن آخر فحص — المنبهات ستتأخر/تتقدم")
            else Check(g, "ساعة الجهاز", Status.OK, "")
        }
        list += guard(g, "مساحة التخزين") {
            val st = StatFs(ctx.filesDir.path)
            val freeMb = st.availableBytes / (1024 * 1024)
            when {
                freeMb < 10 -> Check(g, "مساحة التخزين", Status.FAIL, "المساحة الحرة ${freeMb}MB — قد تفشل الكتابة")
                freeMb < 50 -> Check(g, "مساحة التخزين", Status.WARN, "المساحة الحرة ${freeMb}MB")
                else -> Check(g, "مساحة التخزين", Status.OK, "المساحة الحرة ${freeMb}MB")
            }
        }
        list += guard(g, "وضع توفير الطاقة") {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isPowerSaveMode)
                Check(g, "وضع توفير الطاقة", Status.WARN, "مفعّل — النظام قد يؤخر المنبهات والخدمات")
            else Check(g, "وضع توفير الطاقة", Status.OK, "")
        }
        list += guard(g, "الاتصال بالإنترنت") {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            val ok = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            if (ok) Check(g, "الاتصال بالإنترنت", Status.OK, "")
            else Check(g, "الاتصال بالإنترنت", Status.WARN, "لا يوجد اتصال الآن (الحساب والمزامنة يحتاجانه)")
        }
        list += guard(g, "مستشعر البوصلة (القبلة)") {
            val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
            if (sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) != null)
                Check(g, "مستشعر البوصلة (القبلة)", Status.OK, "")
            else Check(g, "مستشعر البوصلة (القبلة)", Status.WARN, "الجهاز بلا مستشعر دوران — شاشة القبلة لن تعمل")
        }
        return list
    }

    // ── الأذونات والإعدادات ─────────────────────────────────────────────────
    private fun permissions(ctx: Context): List<Check> {
        val g = "الأذونات والإعدادات"
        val list = mutableListOf<Check>()
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        list += guard(g, "إذن الإشعارات") {
            val granted = Build.VERSION.SDK_INT < 33 ||
                    ContextCompat.checkSelfPermission(ctx, "android.permission.POST_NOTIFICATIONS") == 0
            if (granted) Check(g, "إذن الإشعارات", Status.OK, "")
            else Check(g, "إذن الإشعارات", Status.FAIL, "غير ممنوح — لن يظهر تنبيه الأذان")
        }
        list += guard(g, "الإشعارات مفعّلة للتطبيق") {
            if (NotificationManagerCompat.from(ctx).areNotificationsEnabled())
                Check(g, "الإشعارات مفعّلة للتطبيق", Status.OK, "")
            else Check(g, "الإشعارات مفعّلة للتطبيق", Status.FAIL, "متوقفة من إعدادات الهاتف")
        }
        list += guard(g, "قناة تنبيهات الأذان") {
            if (Build.VERSION.SDK_INT < 26) return@guard Check(g, "قناة تنبيهات الأذان", Status.OK, "")
            val ch = nm.getNotificationChannel("prayer_alerts_channel")
            when {
                ch == null -> Check(g, "قناة تنبيهات الأذان", Status.INFO, "القناة لم تُنشأ بعد (تُنشأ عند أول أذان)")
                ch.importance == NotificationManager.IMPORTANCE_NONE ->
                    Check(g, "قناة تنبيهات الأذان", Status.FAIL, "المستخدم أوقف القناة — لن يظهر الأذان")
                else -> Check(g, "قناة تنبيهات الأذان", Status.OK, "الأهمية=${ch.importance}")
            }
        }
        list += guard(g, "المنبهات الدقيقة") {
            if (Build.VERSION.SDK_INT < 31) return@guard Check(g, "المنبهات الدقيقة", Status.OK, "غير مطلوبة")
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            if (am.canScheduleExactAlarms()) Check(g, "المنبهات الدقيقة", Status.OK, "")
            else Check(g, "المنبهات الدقيقة", Status.FAIL, "غير ممنوحة — الأذان قد يتأخر أو لا يُجدول")
        }
        list += guard(g, "إذن شاشة القفل (Full-screen)") {
            if (Build.VERSION.SDK_INT < 34) return@guard Check(g, "إذن شاشة القفل (Full-screen)", Status.OK, "غير مطلوب قبل Android 14")
            if (nm.canUseFullScreenIntent()) Check(g, "إذن شاشة القفل (Full-screen)", Status.OK, "")
            else Check(g, "إذن شاشة القفل (Full-screen)", Status.WARN, "غير ممنوح — شاشة الأذان لن تفتح تلقائياً فوق القفل")
        }
        list += guard(g, "تجاهل تحسين البطارية") {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(ctx.packageName)) Check(g, "تجاهل تحسين البطارية", Status.OK, "")
            else Check(g, "تجاهل تحسين البطارية", Status.FAIL, "مفعّل التحسين — النظام قد يقتل الخدمة أو يؤجل المنبهات")
        }
        list += guard(g, "تقييد الخلفية") {
            if (Build.VERSION.SDK_INT < 28) return@guard Check(g, "تقييد الخلفية", Status.OK, "")
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            if (am.isBackgroundRestricted)
                Check(g, "تقييد الخلفية", Status.FAIL, "التطبيق مقيّد بالخلفية من إعدادات الهاتف — هذا يقتل الأذان")
            else Check(g, "تقييد الخلفية", Status.OK, "")
        }
        list += guard(g, "فئة الاستخدام (App Standby)") {
            if (Build.VERSION.SDK_INT < 28) return@guard Check(g, "فئة الاستخدام (App Standby)", Status.OK, "")
            val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val b = usm.appStandbyBucket
            val name = when (b) {
                5 -> "مستثنى (EXEMPTED)"; 10 -> "نشط (ACTIVE)"; 20 -> "مجموعة العمل"; 30 -> "متكرر"
                40 -> "نادر (RARE)"; 45 -> "مقيّد (RESTRICTED)"; 50 -> "مُعطّل (NEVER)"
                else -> "غير معروف ($b)"
            }
            when {
                b >= 45 -> Check(g, "فئة الاستخدام (App Standby)", Status.FAIL, "$name — النظام يجمّد المنبهات والخدمة")
                b >= 40 -> Check(g, "فئة الاستخدام (App Standby)", Status.WARN, "$name — قد تتأخر المنبهات")
                else -> Check(g, "فئة الاستخدام (App Standby)", Status.OK, name)
            }
        }
        list += guard(g, "وصول سياسة الإشعارات (الصامت التلقائي)") {
            if (nm.isNotificationPolicyAccessGranted) Check(g, "وصول سياسة الإشعارات (الصامت التلقائي)", Status.OK, "")
            else Check(g, "وصول سياسة الإشعارات (الصامت التلقائي)", Status.WARN, "غير ممنوح — الوضع الصامت التلقائي لن يعمل")
        }
        list += guard(g, "الظهور فوق التطبيقات") {
            if (Settings.canDrawOverlays(ctx)) Check(g, "الظهور فوق التطبيقات", Status.OK, "")
            else Check(g, "الظهور فوق التطبيقات", Status.INFO, "غير ممنوح (اختياري)")
        }
        list += guard(g, "إذن الموقع") {
            if (LocationAdjuster.hasPermission(ctx)) Check(g, "إذن الموقع", Status.OK, "")
            else Check(g, "إذن الموقع", Status.WARN, "غير ممنوح — المواقيت تُحسب من الموقع الافتراضي (بغداد)")
        }
        list += guard(g, "خدمة الموقع في الهاتف") {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val on = lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            if (on) Check(g, "خدمة الموقع في الهاتف", Status.OK, "")
            else Check(g, "خدمة الموقع في الهاتف", Status.INFO, "مغلقة — التحديث التلقائي للموقع متوقف")
        }
        list += guard(g, "إعدادات الشركة المصنّعة") {
            if (needsManufacturerBatteryFix())
                Check(g, "إعدادات الشركة المصنّعة", Status.WARN,
                    "جهاز ${getManufacturerName()}: يجب تفعيل \"التشغيل التلقائي\" يدوياً — التطبيق لا يستطيع التحقق منه برمجياً")
            else Check(g, "إعدادات الشركة المصنّعة", Status.OK, "")
        }
        return list
    }

    // ── المنبهات والأذان ─────────────────────────────────────────────────────
    private fun alarms(ctx: Context): List<Check> {
        val g = "المنبهات والأذان"
        val list = mutableListOf<Check>()
        val names = listOf("الفجر", "الظهر", "العصر", "المغرب", "العشاء")

        list += guard(g, "وجود المنبهات المجدولة") {
            val missing = mutableListOf<String>()
            for (i in 0..4) if (!alarmExists(ctx, "com.moakete.ACTION_PRAYER_$i", i)) missing += names[i]
            if (missing.isEmpty()) Check(g, "وجود المنبهات المجدولة", Status.OK, "الصلوات الخمس مجدولة")
            else Check(g, "وجود المنبهات المجدولة", Status.FAIL, "غير مجدول: ${missing.joinToString("، ")}")
        }

        list += guard(g, "عمر آخر جدولة") {
            val at = HealthLog.scheduleAt(ctx)
            val age = System.currentTimeMillis() - at
            when {
                at == 0L -> Check(g, "عمر آخر جدولة", Status.FAIL, "لم تُجدول المنبهات قط")
                age > 36 * HOUR -> Check(g, "عمر آخر جدولة", Status.FAIL, "منذ ${age / HOUR} ساعة — سلسلة المنبهات انقطعت")
                age > 26 * HOUR -> Check(g, "عمر آخر جدولة", Status.WARN, "منذ ${age / HOUR} ساعة")
                else -> Check(g, "عمر آخر جدولة", Status.OK, "منذ ${age / MIN} دقيقة")
            }
        }

        list += guard(g, "الأذان فات ولم يُطلق") {
            val json = HealthLog.scheduleJson(ctx)
            if (json == null) return@guard Check(g, "الأذان فات ولم يُطلق", Status.INFO, "لا يوجد جدول مسجّل")
            val o = JSONObject(json)
            val now = System.currentTimeMillis()
            val missed = mutableListOf<String>()
            val keys = o.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                val t = o.getLong(name)
                val late = now - t
                // نعتبره فائتاً إذا مضى وقته بين 10 دقائق و 24 ساعة ولم يُطلق بعده
                if (late in (10 * MIN)..(24 * HOUR) && HealthLog.lastAlarmFired(ctx, name) < t - 2 * MIN)
                    missed += name
            }
            if (missed.isEmpty()) Check(g, "الأذان فات ولم يُطلق", Status.OK, "")
            else Check(g, "الأذان فات ولم يُطلق", Status.FAIL,
                "لم يُطلق: ${missed.joinToString("، ")} — غالباً الهاتف كان مطفأ أو النظام قتل التطبيق")
        }

        list += guard(g, "المنبهات المُطلقة (آخر 7 أيام)") {
            val fired = names.filter { HealthLog.lastAlarmFired(ctx, it) > System.currentTimeMillis() - 7 * 24 * HOUR }
            Check(g, "المنبهات المُطلقة (آخر 7 أيام)", Status.INFO,
                "آخر إطلاق لكل صلاة: " + names.joinToString("، ") { n ->
                    val t = HealthLog.lastAlarmFired(ctx, n)
                    "$n=" + if (t == 0L) "لا شيء" else java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.ENGLISH).format(java.util.Date(t))
                } + " (عدد الصلوات المُطلقة: ${fired.size})")
        }

        list += guard(g, "أخطاء تشغيل الأذان") {
            val errs = HealthLog.recentEvents(ctx, 400).filter { it.contains("| ERROR:") && it.contains("azan") }
            if (errs.isEmpty()) Check(g, "أخطاء تشغيل الأذان", Status.OK, "")
            else Check(g, "أخطاء تشغيل الأذان", Status.FAIL, "عدد الأخطاء الأخيرة: ${errs.size} — آخرها: ${errs.last().takeLast(160)}")
        }

        list += guard(g, "الوضع الصامت استُعيد") {
            val stuck = ctx.getSharedPreferences("moakete_prefs", Context.MODE_PRIVATE).getBoolean("we_changed_ringer_mode", false)
            if (stuck) Check(g, "الوضع الصامت استُعيد", Status.FAIL,
                "الهاتف ما زال على الصامت من الخدمة ولم يُستعد وضعه الأصلي")
            else Check(g, "الوضع الصامت استُعيد", Status.OK, "")
        }

        list += guard(g, "ملف الأذان المختار") {
            val p = ctx.getSharedPreferences("moakete_prefs", Context.MODE_PRIVATE)
            val custom = p.getString("custom_uri", null)
            val chosen = listOf("fajr", "dhuhr", "asr", "maghrib", "isha")
                .map { p.getString("${it}_moazin", null) }
            val usesCustom = chosen.any { it == "ملف مخصص من الهاتف 📁" }
            if (!usesCustom) return@guard Check(g, "ملف الأذان المختار", Status.OK, "يستخدم أحد المؤذنين المدمجين")
            if (custom == null)
                Check(g, "ملف الأذان المختار", Status.FAIL,
                    "اخترت ملفاً مخصصاً لكن لم يُحفظ — الأذان سيفشل بصمت (الخدمة تبقى بإشعار دائم)")
            else Check(g, "ملف الأذان المختار", Status.OK, "محفوظ: $custom")
        }
        return list
    }

    /** هل ما زال المنبه مسجّلاً في النظام؟ */
    private fun alarmExists(ctx: Context, action: String, code: Int): Boolean {
        val i = Intent(ctx, PrayerAlarmReceiver::class.java).apply { this.action = action }
        return PendingIntent.getBroadcast(
            ctx, code, i,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        ) != null
    }

    // ── الخلفية ─────────────────────────────────────────────────────────────
    private fun background(ctx: Context): List<Check> {
        val g = "الخلفية (المهام الدورية)"
        val list = mutableListOf<Check>()

        list += guard(g, "حارس إعادة الجدولة (كل ساعتين)") {
            val wm = WorkManager.getInstance(ctx)
            val infos = wm.getWorkInfosForUniqueWork("prayer_reschedule_safety_net").get()
            val state = infos.firstOrNull()?.state?.name ?: "غير مجدول"
            val beat = HealthLog.lastBeat(ctx, "reschedule_ok")
            val age = System.currentTimeMillis() - beat
            when {
                infos.isEmpty() -> Check(g, "حارس إعادة الجدولة (كل ساعتين)", Status.FAIL, "غير مجدول")
                beat == 0L -> Check(g, "حارس إعادة الجدولة (كل ساعتين)", Status.WARN, "الحالة=$state — لم ينجح بعد")
                age > 12 * HOUR -> Check(g, "حارس إعادة الجدولة (كل ساعتين)", Status.FAIL, "الحالة=$state — آخر نجاح منذ ${age / HOUR} ساعة")
                age > 4 * HOUR -> Check(g, "حارس إعادة الجدولة (كل ساعتين)", Status.WARN, "الحالة=$state — آخر نجاح منذ ${age / HOUR} ساعة")
                else -> Check(g, "حارس إعادة الجدولة (كل ساعتين)", Status.OK, "الحالة=$state — آخر نجاح منذ ${age / MIN} دقيقة")
            }
        }

        list += guard(g, "الفحص اليومي المجدول") {
            val infos = WorkManager.getInstance(ctx).getWorkInfosForUniqueWork(HealthWorker.UNIQUE_NAME).get()
            val state = infos.firstOrNull()?.state?.name ?: "غير مجدول"
            if (infos.isEmpty()) Check(g, "الفحص اليومي المجدول", Status.FAIL, "غير مجدول")
            else Check(g, "الفحص اليومي المجدول", Status.OK, "الحالة=$state")
        }
        return list
    }
}
