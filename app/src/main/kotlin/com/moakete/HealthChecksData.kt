package com.moakete

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
import com.google.android.gms.tasks.Tasks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** فحوص البيانات والموقع والحساب والأعطال. */
object HealthChecksData {

    private inline fun guard(group: String, title: String, block: () -> Check): Check =
        try { block() } catch (e: Throwable) {
            Check(group, title, Status.FAIL, "الفحص نفسه فشل: ${e.javaClass.simpleName}: ${e.message}")
        }

    fun run(ctx: Context): List<Check> {
        val out = mutableListOf<Check>()
        out += data(ctx)
        out += location(ctx)
        out += components(ctx)
        out += crashesAndExits(ctx)
        return out
    }

    // ── بيانات أوقات الصلاة والأذكار والأصوات ───────────────────────────────
    private fun data(ctx: Context): List<Check> {
        val g = "البيانات والملفات"
        val list = mutableListOf<Check>()

        list += guard(g, "جدول أوقات الصلاة (PrayerData)") {
            val months = listOf(
                PrayerData.month1, PrayerData.month2, PrayerData.month3, PrayerData.month4,
                PrayerData.month5, PrayerData.month6, PrayerData.month7, PrayerData.month8,
                PrayerData.month9, PrayerData.month10, PrayerData.month11, PrayerData.month12
            )
            val expectedDays = intArrayOf(31, 29, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)
            val problems = mutableListOf<String>()
            months.forEachIndexed { mi, rows ->
                if (rows.size != expectedDays[mi]) problems += "شهر ${mi + 1}: ${rows.size} يوم بدل ${expectedDays[mi]}"
                rows.forEachIndexed { di, t ->
                    if (t.size != 6) { problems += "شهر ${mi + 1} يوم ${di + 1}: ${t.size} أوقات"; return@forEachIndexed }
                    val m = t.map { LocationAdjuster.timeToMinutes(it) }
                    if (!(m[0] < m[1] && m[1] < m[2])) problems += "شهر ${mi + 1} يوم ${di + 1}: ترتيب الفجر/الشروق/الظهر خاطئ"
                    if (m[2] < 11 * 60 || m[2] > 13 * 60) problems += "شهر ${mi + 1} يوم ${di + 1}: الظهر خارج النطاق"
                }
            }
            if (problems.isEmpty()) Check(g, "جدول أوقات الصلاة (PrayerData)", Status.OK, "366 يوماً سليمة")
            else Check(g, "جدول أوقات الصلاة (PrayerData)", Status.FAIL, problems.take(5).joinToString(" | "))
        }

        list += guard(g, "ملفات الأذكار (JSON)") {
            val contents = JSONArray(ctx.assets.open("data/contents.json").bufferedReader(Charsets.UTF_8).readText())
            val supps = JSONArray(ctx.assets.open("data/supplications.json").bufferedReader(Charsets.UTF_8).readText())
            val contentIds = (0 until contents.length()).map { contents.getJSONObject(it).getInt("id") }.toSet()
            val badRef = (0 until supps.length()).count {
                !contentIds.contains(supps.getJSONObject(it).getInt("contentId"))
            }
            val emptyParts = (0 until supps.length()).count { supps.getJSONObject(it).getJSONArray("parts").length() == 0 }
            val msg = "أذكار=${contents.length()}، أدعية=${supps.length()}"
            when {
                contents.length() == 0 || supps.length() == 0 -> Check(g, "ملفات الأذكار (JSON)", Status.FAIL, "ملف فارغ — $msg")
                badRef > 0 || emptyParts > 0 -> Check(g, "ملفات الأذكار (JSON)", Status.WARN,
                    "$msg — أدعية بلا تصنيف صالح=$badRef، بلا أجزاء=$emptyParts")
                else -> Check(g, "ملفات الأذكار (JSON)", Status.OK, msg)
            }
        }

        list += guard(g, "ملفات الأذان المدمجة") {
            val ids = listOf(R.raw.sound1, R.raw.sound2, R.raw.sound3, R.raw.sound4, R.raw.sound5)
            val bad = ids.indices.filter { i ->
                try {
                    ctx.resources.openRawResource(ids[i]).use { it.read(ByteArray(64)) <= 0 }
                } catch (_: Throwable) { true }
            }.map { it + 1 }
            if (bad.isEmpty()) Check(g, "ملفات الأذان المدمجة", Status.OK, "5 ملفات متاحة")
            else Check(g, "ملفات الأذان المدمجة", Status.FAIL, "ملفات تالفة أو مفقودة: ${bad.joinToString()}")
        }

        list += guard(g, "الملف المخصص للأذان") {
            val p = ctx.getSharedPreferences("moakete_prefs", Context.MODE_PRIVATE)
            val raw = p.getString("custom_uri", null) ?: return@guard Check(g, "الملف المخصص للأذان", Status.INFO, "لم يُختر")
            val uri = Uri.parse(raw)
            val persisted = ctx.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
            val readable = try {
                ctx.contentResolver.openInputStream(uri)?.use { it.read(ByteArray(64)) > 0 } ?: false
            } catch (_: Throwable) { false }
            when {
                !readable -> Check(g, "الملف المخصص للأذان", Status.FAIL, "لا يمكن قراءته — أُعيد اختياره أو حُذف")
                !persisted -> Check(g, "الملف المخصص للأذان", Status.WARN, "قابل للقراءة الآن لكن بلا صلاحية دائمة")
                else -> Check(g, "الملف المخصص للأذان", Status.OK, "")
            }
        }
        return list
    }

    /** دقائق اليوم بنظام 24 ساعة. العصر (3) والمغرب (4) والعشاء (5) مخزنة بنظام 12 ساعة. */
    private fun minutesOf24(index: Int, time: String): Int {
        val m = LocationAdjuster.timeToMinutes(time)
        return if (index >= 3 && m < 12 * 60) m + 12 * 60 else m
    }

    // ── الموقع ──────────────────────────────────────────────────────────────
    private fun location(ctx: Context): List<Check> {
        val g = "الموقع والمواقيت"
        val list = mutableListOf<Check>()

        list += guard(g, "إحداثيات الموقع") {
            val loc = LocationAdjuster.readCached(ctx)
            val valid = loc.lat.isFinite() && loc.lng.isFinite() &&
                    loc.lat in -90.0..90.0 && loc.lng in -180.0..180.0
            if (!valid) return@guard Check(g, "إحداثيات الموقع", Status.FAIL, "قيم غير صالحة: ${loc.lat}, ${loc.lng}")
            val usesDefault = Math.abs(loc.lat - LocationAdjuster.REF_LAT) < 0.001 &&
                    Math.abs(loc.lng - LocationAdjuster.REF_LNG) < 0.001
            val last = ctx.getSharedPreferences("moakete_prefs", Context.MODE_PRIVATE)
                .getLong("location_last_update", 0L)
            val lastTxt = if (last == 0L) "لم يُحدَّث تلقائياً" else
                "آخر تحديث تلقائي: " + SimpleDateFormat("MM-dd HH:mm", Locale.ENGLISH).format(Date(last))
            when {
                usesDefault && LocationAdjuster.hasPermission(ctx) ->
                    Check(g, "إحداثيات الموقع", Status.WARN, "ما زال الموقع الافتراضي (بغداد) رغم منح الإذن — $lastTxt")
                usesDefault -> Check(g, "إحداثيات الموقع", Status.INFO, "الموقع الافتراضي (بغداد)")
                else -> Check(g, "إحداثيات الموقع", Status.OK,
                    "${"%.4f".format(loc.lat)}, ${"%.4f".format(loc.lng)} — $lastTxt")
            }
        }

        list += guard(g, "حساب مواقيت اليوم") {
            val cal = Calendar.getInstance()
            val loc = LocationAdjuster.readCached(ctx)
            val t = LocationAdjuster.getAdjustedTimes(loc.lat, loc.lng,
                cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH), loc.alt)
            // الأوقات العصر/المغرب/العشاء مخزنة بنظام 12 ساعة، نحوّلها لـ24 قبل المقارنة
            val m = t.mapIndexed { i, s -> minutesOf24(i, s) }
            val ok = m.size == 6 && m[0] < m[2] && m[2] < m[3] && m[3] < m[4] && m[4] < m[5]
            if (ok) Check(g, "حساب مواقيت اليوم", Status.OK, "الفجر ${t[0]} | الظهر ${t[2]} | العشاء ${t[5]}")
            else Check(g, "حساب مواقيت اليوم", Status.FAIL, "ترتيب الأوقات غير منطقي: ${t.joinToString()}")
        }
        return list
    }

    // ── المكونات والحساب ─────────────────────────────────────────────────────
    private fun components(ctx: Context): List<Check> {
        val g = "المكونات والحساب"
        val list = mutableListOf<Check>()

        list += guard(g, "مكونات التطبيق مفعّلة") {
            val pm = ctx.packageManager
            val classes = listOf(
                MainActivity::class.java, AzanLockScreenActivity::class.java,
                PrayerService::class.java, PrayerAlarmReceiver::class.java,
                TimezoneChangeReceiver::class.java, PrayerRescheduleWorker::class.java
            )
            val disabled = classes.filter { c ->
                val st = pm.getComponentEnabledSetting(ComponentName(ctx, c))
                st == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
                        st == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
            }.map { it.simpleName }
            if (disabled.isEmpty()) Check(g, "مكونات التطبيق مفعّلة", Status.OK, "${classes.size} مكوّن")
            else Check(g, "مكونات التطبيق مفعّلة", Status.FAIL, "معطّلة: ${disabled.joinToString()}")
        }

        list += guard(g, "Firebase") {
            val inited = FirebaseApp.getApps(ctx).isNotEmpty()
            if (inited) Check(g, "Firebase", Status.OK, "مُهيّأ")
            else Check(g, "Firebase", Status.FAIL, "غير مُهيّأ — تأكد من google-services.json")
        }

        list += guard(g, "تسجيل دخول Google") {
            val u = FirebaseAuth.getInstance().currentUser
            if (u != null) Check(g, "تسجيل دخول Google", Status.OK, "مسجّل: ${u.email ?: u.uid}")
            else Check(g, "تسجيل دخول Google", Status.WARN, "غير مسجّل حالياً")
        }
        return list
    }

    /** اختبار الوصول للقاعدة المشتركة — suspend لأنه يستدعي شبكة. */
    suspend fun firestoreProbe(ctx: Context): Check {
        val g = "المكونات والحساب"
        return try {
            if (FirebaseAuth.getInstance().currentUser == null)
                return Check(g, "الوصول للقاعدة المشتركة", Status.INFO, "لا يمكن الاختبار بدون تسجيل دخول")
            val snap = withContext(Dispatchers.IO) {
                Tasks.await(
                    FirebaseFirestore.getInstance().collection("meta").document("counter")
                        .get(Source.SERVER),
                    15, TimeUnit.SECONDS
                )
            }
            val total = snap.getLong("totalUsers")
            Check(g, "الوصول للقاعدة المشتركة", Status.OK, "متصل — إجمالي المستخدمين=${total ?: "?"}")
        } catch (e: Throwable) {
            val m = e.message ?: e.toString()
            when {
                m.contains("PERMISSION_DENIED", true) ->
                    Check(g, "الوصول للقاعدة المشتركة", Status.FAIL, "قواعد Firestore ترفض القراءة (PERMISSION_DENIED)")
                m.contains("UNAVAILABLE", true) || e is java.util.concurrent.TimeoutException ->
                    Check(g, "الوصول للقاعدة المشتركة", Status.WARN, "لا يوجد وصول للخادم الآن")
                else -> Check(g, "الوصول للقاعدة المشتركة", Status.FAIL, "خطأ: ${m.take(200)}")
            }
        }
    }

    // ── الأعطال والإيقافات (ما الذي يقتل التطبيق) ───────────────────────────
    private fun crashesAndExits(ctx: Context): List<Check> {
        val g = "الأعطال وأسباب الإيقاف"
        val list = mutableListOf<Check>()

        list += guard(g, "ملفات الانهيار") {
            val files = HealthLog.crashSummaries(ctx)
            if (files.isEmpty()) Check(g, "ملفات الانهيار", Status.OK, "لا توجد انهيارات مسجّلة")
            else Check(g, "ملفات الانهيار", Status.FAIL, "عدد الانهيارات: ${files.size} — الأحدث: ${files.first().take(180)}")
        }

        list += guard(g, "أسباب إيقاف النظام للتطبيق") {
            if (Build.VERSION.SDK_INT < 30)
                return@guard Check(g, "أسباب إيقاف النظام للتطبيق", Status.INFO, "غير متاح قبل Android 11")
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val exits = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 15)
            if (exits.isEmpty()) return@guard Check(g, "أسباب إيقاف النظام للتطبيق", Status.OK, "لا توجد حالات إيقاف مسجّلة")
            val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.ENGLISH)
            val lines = exits.take(10).map { e ->
                "${fmt.format(Date(e.timestamp))} ${reasonName(e.reason)}" +
                        (e.description?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "")
            }
            val bad = exits.count { it.reason in listOf(
                android.app.ApplicationExitInfo.REASON_CRASH,
                android.app.ApplicationExitInfo.REASON_ANR,
                android.app.ApplicationExitInfo.REASON_CRASH_NATIVE) }
            val sys = exits.count { it.reason in listOf(
                android.app.ApplicationExitInfo.REASON_LOW_MEMORY,
                android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
                android.app.ApplicationExitInfo.REASON_FREEZER,
                android.app.ApplicationExitInfo.REASON_OTHER,
                android.app.ApplicationExitInfo.REASON_SIGNALED) }
            val status = when {
                bad > 0 -> Status.FAIL
                sys > 0 -> Status.WARN
                else -> Status.INFO
            }
            Check(g, "أسباب إيقاف النظام للتطبيق", status,
                "انهيارات/ANR=$bad، إيقاف من النظام=$sys. آخرها: " + lines.joinToString(" ; "))
        }
        return list
    }

    private fun reasonName(r: Int): String = when (r) {
        android.app.ApplicationExitInfo.REASON_CRASH -> "انهيار"
        android.app.ApplicationExitInfo.REASON_ANR -> "ANR (توقف الواجهة)"
        android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "انهيار أصلي"
        android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "نفاد الذاكرة"
        android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "استهلاك موارد مفرط"
        android.app.ApplicationExitInfo.REASON_FREEZER -> "تجميد من النظام"
        android.app.ApplicationExitInfo.REASON_OTHER -> "سبب آخر (غالباً قتل من النظام/الشركة)"
        android.app.ApplicationExitInfo.REASON_SIGNALED -> "إشارة نظام"
        android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "إغلاق من المستخدم"
        android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "إيقاف من المستخدم"
        android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "تغيّر إذن"
        else -> "رمز $r"
    }
}
