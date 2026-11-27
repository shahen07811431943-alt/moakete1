package com.moakete

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** نتيجة فحص واحد. */
enum class Status(val label: String, val icon: String) {
    OK("يعمل", "✅"),
    WARN("تحذير", "⚠️"),
    FAIL("عطل", "❌"),
    INFO("معلومة", "ℹ️")
}

data class Check(
    val group: String,
    val title: String,
    val status: Status,
    val detail: String = ""
)

data class HealthReport(
    val createdAt: Long,
    val checks: List<Check>
) {
    val overall: Status
        get() = when {
            checks.any { it.status == Status.FAIL } -> Status.FAIL
            checks.any { it.status == Status.WARN } -> Status.WARN
            else -> Status.OK
        }

    fun count(s: Status) = checks.count { it.status == s }

    /** نص كامل قابل للنسخ: الملخص + كل الفحوص + الأحداث + الأعطال. */
    fun toPlainText(ctx: Context): String {
        val sb = StringBuilder()
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ENGLISH)
        sb.append("=== تقرير تشخيص مواقيتي ===\n")
        sb.append("وقت الفحص: ").append(fmt.format(Date(createdAt))).append('\n')
        sb.append("الحالة العامة: ").append(overall.icon).append(' ').append(overall.label).append('\n')
        sb.append("يعمل: ").append(count(Status.OK))
            .append(" | تحذير: ").append(count(Status.WARN))
            .append(" | عطل: ").append(count(Status.FAIL)).append('\n')
        sb.append('\n')

        var lastGroup = ""
        for (c in checks) {
            if (c.group != lastGroup) {
                sb.append("\n--- ").append(c.group).append(" ---\n")
                lastGroup = c.group
            }
            sb.append(c.status.icon).append(' ').append(c.title)
            if (c.detail.isNotBlank()) sb.append(" — ").append(c.detail.replace("\n", " | "))
            sb.append('\n')
        }

        val crashes = HealthLog.crashSummaries(ctx)
        sb.append("\n--- ملفات الأعطال (").append(crashes.size).append(") ---\n")
        crashes.take(10).forEach { sb.append(it).append('\n') }

        sb.append("\n--- آخر الأحداث ---\n")
        HealthLog.recentEvents(ctx, 80).forEach { sb.append(it).append('\n') }
        return sb.toString()
    }
}

/** حفظ آخر تقرير كاملاً + سجل مختصر لآخر 60 فحصاً. */
object HealthStore {

    private fun dir(ctx: Context) = HealthLog.dir(ctx)

    fun save(ctx: Context, report: HealthReport) {
        try {
            File(dir(ctx), "latest.json").writeText(toJson(report), Charsets.UTF_8)
            val line = "${report.createdAt}\t${report.overall.name}\t" +
                    "${report.count(Status.OK)}\t${report.count(Status.WARN)}\t${report.count(Status.FAIL)}"
            val hist = File(dir(ctx), "history.tsv")
            hist.appendText(line + "\n", Charsets.UTF_8)
            val lines = hist.readLines(Charsets.UTF_8).takeLast(60)
            hist.writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8)
            HealthLog.beat(ctx, "health_run")
        } catch (e: Throwable) {
            HealthLog.error(ctx, "health_save", e.toString())
        }
    }

    fun loadLatest(ctx: Context): HealthReport? = try {
        val f = File(dir(ctx), "latest.json")
        if (f.exists()) fromJson(f.readText(Charsets.UTF_8)) else null
    } catch (_: Throwable) { null }

    fun history(ctx: Context): List<String> = try {
        File(dir(ctx), "history.tsv").readLines(Charsets.UTF_8).takeLast(30).reversed()
    } catch (_: Throwable) { emptyList() }

    // JSON بسيط يدوياً (بدون مكتبات إضافية)
    private fun toJson(r: HealthReport): String {
        val arr = r.checks.joinToString(",") { c ->
            "{\"g\":${q(c.group)},\"t\":${q(c.title)},\"s\":\"${c.status.name}\",\"d\":${q(c.detail)}}"
        }
        return "{\"createdAt\":${r.createdAt},\"checks\":[$arr]}"
    }

    private fun fromJson(s: String): HealthReport {
        val org = org.json.JSONObject(s)
        val arr = org.getJSONArray("checks")
        val list = (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Check(o.getString("g"), o.getString("t"), Status.valueOf(o.getString("s")), o.getString("d"))
        }
        return HealthReport(org.getLong("createdAt"), list)
    }

    private fun q(v: String): String = org.json.JSONObject.quote(v)
}
