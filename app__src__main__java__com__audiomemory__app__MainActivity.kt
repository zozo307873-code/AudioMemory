package com.audiomemory.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    App()
                }
            }
        }
    }
}

// ---------------------------------------------------------------- أدوات مساعدة

fun fmtClock(ms: Long): String = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(ms))
fun fmtDate(ms: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(ms))
fun fmtDur(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0L)
    return String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
}
fun fmtMb(bytes: Long): String = String.format(Locale.US, "%.1f", bytes / 1048576.0)

fun hasPerm(ctx: Context, p: String) =
    ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED

fun toast(ctx: Context, msg: String) = Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()

// ---------------------------------------------------------------- التطبيق

@Composable
fun App() {
    val ctx = LocalContext.current
    val storage = remember { Storage(ctx) }
    val settings = remember { Settings(ctx) }
    var tab by remember { mutableIntStateOf(0) }

    Scaffold(
        bottomBar = {
            NavigationBar {
                val items = listOf("🎙" to "التسجيل", "💾" to "المقاطع المحفوظة", "⚙" to "الإعدادات")
                items.forEachIndexed { i, item ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i },
                        icon = { Text(item.first, fontSize = 20.sp) },
                        label = { Text(item.second) }
                    )
                }
            }
        }
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (tab) {
                0 -> RecordScreen(storage)
                1 -> ClipsScreen(storage)
                else -> SettingsScreen(settings, storage)
            }
        }
    }
}

// ---------------------------------------------------------------- شاشة التسجيل والاستماع

@Composable
fun RecordScreen(storage: Storage) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val player = remember { Player() }
    DisposableEffect(Unit) { onDispose { player.stop() } }

    var tl by remember { mutableStateOf(Timeline(emptyList())) }
    var posWall by remember { mutableLongStateOf(0L) }
    var startWall by remember { mutableStateOf<Long?>(null) }
    var endWall by remember { mutableStateOf<Long?>(null) }
    var clipName by remember { mutableStateOf("") }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var playing by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
        if (hasPerm(ctx, Manifest.permission.RECORD_AUDIO)) {
            if (Build.VERSION.SDK_INT >= 33 && !hasPerm(ctx, Manifest.permission.POST_NOTIFICATIONS)) {
                toast(ctx, "تنبيه: إذن الإشعارات مرفوض، لن يظهر إشعار التسجيل في الشريط. فعّله من إعدادات النظام.")
            }
            RecorderService.start(ctx)
        } else {
            toast(ctx, "لا يمكن التسجيل بدون إذن الميكروفون")
        }
    }

    fun startRec() {
        val missing = buildList {
            if (!hasPerm(ctx, Manifest.permission.RECORD_AUDIO)) add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33 && !hasPerm(ctx, Manifest.permission.POST_NOTIFICATIONS)) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (missing.isEmpty()) RecorderService.start(ctx) else permLauncher.launch(missing.toTypedArray())
    }

    fun playFrom(wall: Long, toVirtual: Long? = null) {
        val t = tl
        if (t.total <= 0L) return
        var from = t.virtualFromWall(wall) ?: 0L
        if (toVirtual == null && from >= t.total - 500) from = maxOf(0L, t.total - 30_000L)
        player.play(t, from, toVirtual ?: t.total)
        playing = true
    }

    LaunchedEffect(Unit) {
        var n = 0
        while (true) {
            now = System.currentTimeMillis()
            val ptl = player.timeline
            if (player.playing && ptl != null) {
                playing = true
                if (!dragging) posWall = ptl.wallFromVirtual(player.positionMs)
            } else if (playing) {
                playing = false
            }
            if (n % 8 == 0) {
                val fresh = withContext(Dispatchers.IO) { Timeline(storage.segments()) }
                tl = fresh
                if (posWall == 0L && fresh.total > 0L) {
                    posWall = fresh.wallFromVirtual(maxOf(0L, fresh.total - 30_000L))
                }
            }
            n++
            delay(250)
        }
    }

    val status = RecorderState.status
    val curV = tl.virtualFromWall(posWall) ?: 0L

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // ---- الحالة
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(14.dp).background(
                            when (status) {
                                RecStatus.RECORDING -> Color.Red
                                RecStatus.PAUSED -> Color(0xFFF9A825)
                                RecStatus.IDLE -> Color.Gray
                            }, CircleShape
                        )
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        when (status) {
                            RecStatus.RECORDING -> "الميكروفون يسجّل الآن"
                            RecStatus.PAUSED -> "التسجيل متوقف مؤقتاً"
                            RecStatus.IDLE -> "التسجيل متوقف"
                        },
                        fontSize = 18.sp, fontWeight = FontWeight.Bold
                    )
                }
                Text("الوقت الحالي: ${fmtClock(now)}")
                Text("مدة التسجيل في هذه الجلسة: ${fmtDur(RecorderState.sessionMs)}")
                Text("المتوفر في الذاكرة الدائرية: ${fmtDur(tl.total)}")
                RecorderState.error?.let { Text(it, color = Color.Red) }
            }
        }

        // ---- أزرار التحكم
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { startRec() }, enabled = status == RecStatus.IDLE, modifier = Modifier.weight(1f)) {
                Text("بدء التسجيل")
            }
            OutlinedButton(
                onClick = {
                    RecorderService.send(
                        ctx, if (status == RecStatus.PAUSED) RecorderService.ACTION_RESUME else RecorderService.ACTION_PAUSE
                    )
                },
                enabled = status != RecStatus.IDLE, modifier = Modifier.weight(1f)
            ) { Text(if (status == RecStatus.PAUSED) "استئناف" else "إيقاف مؤقت") }
            OutlinedButton(
                onClick = { RecorderService.send(ctx, RecorderService.ACTION_STOP) },
                enabled = status != RecStatus.IDLE, modifier = Modifier.weight(1f)
            ) { Text("إيقاف") }
        }

        // ---- الخط الزمني
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("الخط الزمني (الأقدم يسار ← الأحدث يمين)", fontWeight = FontWeight.Bold)
                if (tl.total <= 0L) {
                    Text("لا يوجد صوت مسجَّل بعد. اضغط «بدء التسجيل».")
                } else {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Column {
                            Canvas(Modifier.fillMaxWidth().padding(horizontal = 10.dp).height(14.dp)) {
                                drawRect(Color(0xFFDDDDDD), size = size)
                                val total = tl.total.toFloat()
                                val s = startWall?.let { tl.virtualFromWall(it) }
                                val e = endWall?.let { tl.virtualFromWall(it) }
                                if (s != null && e != null && e > s) {
                                    drawRect(
                                        Color(0xFF2E7D32),
                                        topLeft = Offset(size.width * s / total, 0f),
                                        size = Size(size.width * (e - s) / total, size.height)
                                    )
                                } else {
                                    s?.let { drawRect(Color(0xFF2E7D32), Offset(size.width * it / total, 0f), Size(4f, size.height)) }
                                    e?.let { drawRect(Color(0xFFC62828), Offset(size.width * it / total, 0f), Size(4f, size.height)) }
                                }
                            }
                            Slider(
                                value = curV.toFloat().coerceIn(0f, maxOf(1f, tl.total.toFloat())),
                                onValueChange = { f -> dragging = true; posWall = tl.wallFromVirtual(f.toLong()) },
                                onValueChangeFinished = {
                                    dragging = false
                                    if (playing) playFrom(posWall)
                                },
                                valueRange = 0f..maxOf(1f, tl.total.toFloat())
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(fmtClock(tl.wallFromVirtual(0L)), fontSize = 12.sp)
                                Text(fmtClock(tl.wallFromVirtual(tl.total)), fontSize = 12.sp)
                            }
                        }
                    }
                    Text("الموضع الحالي: ${fmtClock(posWall)}   (قبل ${fmtDur(now - posWall)})")
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            val v = ((tl.virtualFromWall(posWall) ?: 0L) - 10_000L).coerceAtLeast(0L)
                            posWall = tl.wallFromVirtual(v)
                            if (playing) playFrom(posWall)
                        }, modifier = Modifier.weight(1f)) { Text("⏪ 10 ث") }
                        Button(onClick = {
                            if (playing) { player.stop(); playing = false } else playFrom(posWall)
                        }, modifier = Modifier.weight(1.4f)) { Text(if (playing) "⏸ إيقاف" else "▶ تشغيل") }
                        OutlinedButton(onClick = {
                            val v = ((tl.virtualFromWall(posWall) ?: 0L) + 10_000L).coerceAtMost(tl.total)
                            posWall = tl.wallFromVirtual(v)
                            if (playing) playFrom(posWall)
                        }, modifier = Modifier.weight(1f)) { Text("10 ث ⏩") }
                    }
                }
            }
        }

        // ---- تحديد المقطع وحفظه
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("حفظ مقطع مهم", fontWeight = FontWeight.Bold)
                Text("حرّك المؤشر إلى بداية المقطع ثم اضغط «البداية هنا»، ثم إلى نهايته واضغط «النهاية هنا».", fontSize = 13.sp)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { startWall = posWall }, enabled = tl.total > 0L, modifier = Modifier.weight(1f)) {
                        Text("البداية هنا")
                    }
                    OutlinedButton(onClick = { endWall = posWall }, enabled = tl.total > 0L, modifier = Modifier.weight(1f)) {
                        Text("النهاية هنا")
                    }
                }
                val sV = startWall?.let { tl.virtualFromWall(it) }
                val eV = endWall?.let { tl.virtualFromWall(it) }
                Text("البداية: ${startWall?.let { fmtClock(it) } ?: "—"}     النهاية: ${endWall?.let { fmtClock(it) } ?: "—"}")
                val valid = sV != null && eV != null && eV > sV
                if (valid) Text("طول المقطع المحدد: ${fmtDur(eV!! - sV!!)}")
                else if (startWall != null && endWall != null) Text("النهاية يجب أن تكون بعد البداية (أو أن الصوت حُذف).", color = Color.Red)

                OutlinedButton(
                    onClick = { if (valid) { posWall = startWall!!; playFrom(startWall!!, eV) } },
                    enabled = valid, modifier = Modifier.fillMaxWidth()
                ) { Text("▶ استمع إلى المقطع المحدد") }

                OutlinedTextField(
                    value = clipName, onValueChange = { clipName = it },
                    label = { Text("اسم المقطع (اختياري)") }, singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = {
                        val sw = startWall
                        val ew = endWall
                        if (sw == null || ew == null) return@Button
                        val name = clipName.ifBlank { "مقطع " + SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.US).format(Date()) }
                        scope.launch {
                            val msg = withContext(Dispatchers.IO) {
                                try {
                                    val t = Timeline(storage.segments())
                                    val a = t.virtualFromWall(sw)
                                    val b = t.virtualFromWall(ew)
                                    if (a == null || b == null || b <= a) {
                                        "تعذّر الحفظ: جزء من المقطع حُذف أو التحديد غير صحيح"
                                    } else {
                                        val f = storage.saveClip(name, t, a, b)
                                        "تم الحفظ: ${f.nameWithoutExtension}"
                                    }
                                } catch (e: Exception) {
                                    "تعذّر الحفظ: ${e.message}"
                                }
                            }
                            toast(ctx, msg)
                            if (msg.startsWith("تم")) { clipName = ""; startWall = null; endWall = null }
                        }
                    },
                    enabled = valid, modifier = Modifier.fillMaxWidth()
                ) { Text("💾 حفظ المقطع (دائم)") }
            }
        }

        Text(
            "يُسجَّل الصوت ويُحفظ على هذا الهاتف فقط، ولا يخرج منه أبداً. الملفات الأقدم من مدة الاحتفاظ تُحذف تلقائياً، أما المقاطع المحفوظة فلا تُحذف إلا بيدك.",
            fontSize = 12.sp, color = Color.Gray
        )
    }
}

// ---------------------------------------------------------------- المقاطع المحفوظة

@Composable
fun ClipsScreen(storage: Storage) {
    val ctx = LocalContext.current
    val player = remember { Player() }
    DisposableEffect(Unit) { onDispose { player.stop() } }

    var clips by remember { mutableStateOf(storage.clips()) }
    var playingPath by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }
    var renaming by remember { mutableStateOf<File?>(null) }
    var newName by remember { mutableStateOf("") }
    var deleting by remember { mutableStateOf<File?>(null) }

    LaunchedEffect(Unit) {
        while (true) {
            if (playingPath != null) {
                val t = player.timeline
                if (!player.playing || t == null || t.total <= 0L) {
                    playingPath = null
                    progress = 0f
                } else {
                    progress = (player.positionMs.toFloat() / t.total).coerceIn(0f, 1f)
                }
            }
            delay(300)
        }
    }

    Column(Modifier.fillMaxSize()) {
        Text("المقاطع المحفوظة", fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(16.dp))
        if (clips.isEmpty()) {
            Text("لا توجد مقاطع محفوظة بعد.", modifier = Modifier.padding(horizontal = 16.dp))
        }
        LazyColumn(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(clips, key = { it.absolutePath }) { f ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(f.nameWithoutExtension, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        Text(
                            "${fmtDur(storage.clipDurationMs(f))} • ${fmtMb(f.length())} ميغابايت • ${fmtDate(f.lastModified())}",
                            fontSize = 12.sp, color = Color.Gray
                        )
                        if (playingPath == f.absolutePath) {
                            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton(onClick = {
                                if (playingPath == f.absolutePath) {
                                    player.stop(); playingPath = null; progress = 0f
                                } else {
                                    val t = Timeline(listOf(Segment(f, 0L, Wav.rateOf(f))))
                                    player.play(t, 0L, t.total)
                                    playingPath = f.absolutePath
                                }
                            }) { Text(if (playingPath == f.absolutePath) "⏸ إيقاف" else "▶ تشغيل") }
                            TextButton(onClick = { renaming = f; newName = f.nameWithoutExtension }) { Text("تسمية") }
                            TextButton(onClick = {
                                val ok = try { storage.exportToMusic(f) } catch (e: Exception) { false }
                                toast(ctx, if (ok) "نُسخ إلى Music/AudioMemory" else "تعذّر التصدير")
                            }) { Text("تصدير") }
                            TextButton(onClick = { deleting = f }) { Text("حذف", color = Color.Red) }
                        }
                    }
                }
            }
        }
    }

    renaming?.let { f ->
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text("إعادة تسمية المقطع") },
            text = { OutlinedTextField(value = newName, onValueChange = { newName = it }, singleLine = true) },
            confirmButton = {
                TextButton(onClick = {
                    if (!storage.rename(f, newName)) toast(ctx, "تعذّرت إعادة التسمية")
                    renaming = null
                    player.stop(); playingPath = null
                    clips = storage.clips()
                }) { Text("حفظ") }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text("إلغاء") } }
        )
    }

    deleting?.let { f ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("حذف المقطع؟") },
            text = { Text("سيُحذف «${f.nameWithoutExtension}» نهائياً ولا يمكن استرجاعه.") },
            confirmButton = {
                TextButton(onClick = {
                    player.stop(); playingPath = null
                    f.delete()
                    deleting = null
                    clips = storage.clips()
                }) { Text("حذف", color = Color.Red) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("إلغاء") } }
        )
    }
}

// ---------------------------------------------------------------- الإعدادات

@Composable
fun SettingsScreen(settings: Settings, storage: Storage) {
    var minutes by remember { mutableStateOf(settings.retentionMinutes.toString()) }
    var quality by remember { mutableStateOf(settings.quality) }
    val bufBytes = remember { storage.sizeOf(storage.bufferDir) }
    val clipBytes = remember { storage.sizeOf(storage.clipsDir) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("الإعدادات", fontSize = 22.sp, fontWeight = FontWeight.Bold)

        Text("مدة الاحتفاظ بالتسجيل الدائري (بالدقائق)", fontWeight = FontWeight.Bold)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf(15, 30, 60, 120).forEach { m ->
                OutlinedButton(onClick = { minutes = m.toString(); settings.retentionMinutes = m }) { Text("$m") }
            }
        }
        OutlinedTextField(
            value = minutes,
            onValueChange = { minutes = it.filter { c -> c.isDigit() }.take(4) },
            label = { Text("مدة أخرى (1 – 1440 دقيقة)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true, modifier = Modifier.fillMaxWidth()
        )
        Button(onClick = {
            settings.retentionMinutes = minutes.toIntOrNull() ?: 60
            minutes = settings.retentionMinutes.toString()
        }) { Text("حفظ المدة") }
        val est = quality.sampleRate * 2L * 60L * (minutes.toIntOrNull() ?: 0) / 1048576L
        Text("المساحة التقريبية اللازمة للمخزن الدائري: $est ميغابايت", fontSize = 13.sp, color = Color.Gray)
        Text("تقليل المدة يحذف الزائد عند اكتمال الدقيقة التالية من التسجيل.", fontSize = 12.sp, color = Color.Gray)

        Text("جودة التسجيل", fontWeight = FontWeight.Bold)
        Quality.values().forEach { q ->
            Row(Modifier.fillMaxWidth().clickable { quality = q; settings.quality = q }, verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = quality == q, onClick = { quality = q; settings.quality = q })
                Text(q.label, fontSize = 14.sp)
            }
        }
        Text("تغيير الجودة يسري عند بدء تسجيل جديد (أوقف التسجيل ثم ابدأ من جديد).", fontSize = 12.sp, color = Color.Gray)

        Text("التخزين والخصوصية", fontWeight = FontWeight.Bold)
        Text("المخزن الدائري: ${fmtMb(bufBytes)} ميغابايت", fontSize = 13.sp)
        Text("المقاطع المحفوظة: ${fmtMb(clipBytes)} ميغابايت", fontSize = 13.sp)
        Text("المسار على الهاتف:\n${storage.root.absolutePath}", fontSize = 12.sp, color = Color.Gray)
        Text(
            "التطبيق لا يملك إذن الإنترنت ولا يرسل شيئاً، ولا يُدرج النسخ الاحتياطي السحابي. " +
                "الصوت يبقى في مجلد التطبيق الخاص، وتُحذف الملفات عند إلغاء تثبيت التطبيق.",
            fontSize = 12.sp, color = Color.Gray
        )
    }
}
