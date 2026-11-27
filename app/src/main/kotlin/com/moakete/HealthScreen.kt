package com.moakete

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val HBg      = AppColors.BgCream
private val HCard    = AppColors.CardBg
private val HText    = AppColors.TextDark
private val HSub     = AppColors.TextSub
private val HGold    = AppColors.Gold

private fun statusColor(s: Status): Color = when (s) {
    Status.OK -> AppColors.GreenOk
    Status.WARN -> HGold
    Status.FAIL -> AppColors.RedMissing
    Status.INFO -> HSub
}

/** شاشة تشخيص التطبيق: حالة كل شيء + زر نسخ التقرير كاملاً. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HealthScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var report by remember { mutableStateOf(HealthStore.loadLatest(ctx)) }
    var running by remember { mutableStateOf(false) }
    val history = remember { HealthStore.history(ctx) }

    // فحص تلقائي عند فتح الشاشة إذا كان آخر تقرير أقدم من 6 ساعات
    LaunchedEffect(Unit) {
        val old = report == null || System.currentTimeMillis() - report!!.createdAt > 6 * 3600_000L
        if (old) {
            running = true
            report = HealthRunner.runFull(ctx)
            running = false
        }
    }

    Column(Modifier.fillMaxSize().background(HBg)) {
        // ── الشريط العلوي ──
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "رجوع", tint = HText)
            }
            Text("تشخيص التطبيق", color = HText, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }

        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)
        ) {
            val r = report
            // ── بطاقة الحالة العامة ──
            Box(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(HCard).padding(16.dp)
            ) {
                Column {
                    if (r == null) {
                        Text("لم يُجرَ أي فحص بعد", color = HText, fontSize = 16.sp)
                    } else {
                        val ov = r.overall
                        Text(
                            "${ov.icon} الحالة العامة: ${ov.label}",
                            color = statusColor(ov), fontSize = 18.sp, fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "آخر فحص: " + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ENGLISH).format(Date(r.createdAt)),
                            color = HSub, fontSize = 13.sp
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "✅ ${r.count(Status.OK)}   ⚠️ ${r.count(Status.WARN)}   ❌ ${r.count(Status.FAIL)}",
                            color = HText, fontSize = 15.sp
                        )
                    }
                    if (running) {
                        Spacer(Modifier.height(8.dp))
                        Text("جارٍ الفحص...", color = HGold, fontSize = 14.sp)
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            // ── أزرار: فحص الآن / نسخ / مشاركة ──
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        if (!running) scope.launch {
                            running = true
                            try { report = HealthRunner.runFull(ctx) } finally { running = false }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = HGold),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Filled.Refresh, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("فحص الآن")
                }
                Button(
                    onClick = {
                        val rep = report ?: return@Button
                        scope.launch {
                            val text = withContext(Dispatchers.IO) { rep.toPlainText(ctx) }
                            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("تقرير مواقيتي", text))
                            Toast.makeText(ctx, "تم نسخ التقرير", Toast.LENGTH_SHORT).show()
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = HGold),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Filled.ContentCopy, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("نسخ التقرير")
                }
                Button(
                    onClick = {
                        val rep = report ?: return@Button
                        scope.launch {
                            val text = withContext(Dispatchers.IO) { rep.toPlainText(ctx) }
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, text)
                            }
                            ctx.startActivity(Intent.createChooser(send, "مشاركة التقرير").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = HGold),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Filled.Share, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("مشاركة")
                }
            }

            Spacer(Modifier.height(16.dp))

            // ── الفحوص مجمّعة حسب المجموعة ──
            val allChecks = r?.checks.orEmpty()
            allChecks.map { it.group }.distinct().forEach { group ->
                Text(group, color = HGold, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 10.dp, bottom = 6.dp))
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(HCard).padding(12.dp)
                ) {
                    SelectionContainer {
                        Column {
                            allChecks.filter { it.group == group }.forEach { c ->
                                Row(Modifier.padding(vertical = 5.dp)) {
                                    Text(c.status.icon, fontSize = 15.sp)
                                    Spacer(Modifier.width(8.dp))
                                    Column {
                                        Text(c.title, color = HText, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                        if (c.detail.isNotBlank())
                                            Text(c.detail, color = statusColor(c.status), fontSize = 13.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // ── سجل الأحداث ──
            Text("سجل الأحداث الأخير", color = HGold, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 16.dp, bottom = 6.dp))
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(HCard).padding(12.dp)
            ) {
                val events = remember(running, report) { HealthLog.recentEvents(ctx, 60) }
                SelectionContainer {
                    Text(
                        if (events.isEmpty()) "لا توجد أحداث مسجّلة" else events.joinToString("\n"),
                        color = HText, fontSize = 11.sp
                    )
                }
            }

            // ── سجل الفحوص السابقة ──
            if (history.isNotEmpty()) {
                Text("الفحوص السابقة", color = HGold, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 16.dp, bottom = 6.dp))
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(HCard).padding(12.dp)
                ) {
                    history.forEach { line ->
                        val p = line.split("\t")
                        val t = p.getOrNull(0)?.toLongOrNull() ?: 0L
                        val ov = runCatching { Status.valueOf(p.getOrNull(1) ?: "OK") }.getOrDefault(Status.INFO)
                        Text(
                            "${SimpleDateFormat("MM-dd HH:mm", Locale.ENGLISH).format(Date(t))}  ${ov.icon} " +
                                    "✅${p.getOrNull(2)} ⚠️${p.getOrNull(3)} ❌${p.getOrNull(4)}",
                            color = HText, fontSize = 13.sp,
                            modifier = Modifier.padding(vertical = 3.dp)
                        )
                    }
                }
            }

            Spacer(Modifier.height(32.dp))
        }
    }
}
