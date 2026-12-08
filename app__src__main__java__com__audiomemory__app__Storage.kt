package com.audiomemory.app

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** ملف صوتي واحد من الذاكرة الدائرية. الاسم: seg_<وقت البداية بالميلي ثانية>_<معدل العينات>.wav */
class Segment(val file: File, val startMs: Long, val rate: Int) {
    val durationMs: Long
        get() {
            val bytes = (file.length() - Wav.HEADER).coerceAtLeast(0L) and 1L.inv()
            return bytes * 1000L / (rate * 2L)
        }
}

/** لقطة من الملفات الحالية، تُعامل كشريط زمني واحد متصل (مدة الصوت المسجَّل فقط). */
class Timeline(val segs: List<Segment>) {
    val lengths: List<Long> = segs.map { it.durationMs }
    val starts: List<Long>
    val total: Long

    init {
        var acc = 0L
        val s = ArrayList<Long>(lengths.size)
        for (l in lengths) { s.add(acc); acc += l }
        starts = s
        total = acc
    }

    fun locate(pos: Long): Pair<Int, Long>? {
        for (i in segs.indices) {
            if (pos >= starts[i] && pos < starts[i] + lengths[i]) return Pair(i, pos - starts[i])
        }
        return null
    }

    /** من موضع على الشريط إلى الوقت الفعلي (ساعة الحائط). */
    fun wallFromVirtual(v: Long): Long {
        if (segs.isEmpty()) return 0L
        val p = v.coerceIn(0L, total)
        val loc = locate(p) ?: return segs.last().startMs + lengths.last()
        return segs[loc.first].startMs + loc.second
    }

    /** من الوقت الفعلي إلى موضع على الشريط؛ null إذا كان الصوت قد حُذف. */
    fun virtualFromWall(w: Long): Long? {
        if (segs.isEmpty()) return null
        if (w < segs.first().startMs - 500) return null
        for (i in segs.indices) {
            val s = segs[i].startMs
            if (w < s) return starts[i]                     // داخل فجوة إيقاف مؤقت
            if (w < s + lengths[i]) return starts[i] + (w - s)
        }
        return total
    }
}

class Storage(private val ctx: Context) {
    val root: File = ctx.getExternalFilesDir(null) ?: ctx.filesDir
    val bufferDir = File(root, "buffer").also { it.mkdirs() }
    val clipsDir = File(root, "clips").also { it.mkdirs() }
    private val segRegex = Regex("""seg_(\d+)_(\d+)\.wav""")

    fun newSegmentFile(startMs: Long, rate: Int) = File(bufferDir, "seg_${startMs}_$rate.wav")

    fun segments(): List<Segment> =
        (bufferDir.listFiles() ?: emptyArray()).mapNotNull { f ->
            val m = segRegex.matchEntire(f.name) ?: return@mapNotNull null
            Segment(f, m.groupValues[1].toLong(), m.groupValues[2].toInt())
        }.sortedBy { it.startMs }

    /** يحذف الأقدم أولاً طالما بقي في المخزن ما لا يقل عن مدة الاحتفاظ. لا يلمس المقاطع المحفوظة أبداً. */
    @Synchronized
    fun enforceRetention(retentionMs: Long, keepFile: File?) {
        val segs = segments()
        var total = segs.sumOf { it.durationMs }
        for (s in segs) {
            if (s.file == keepFile) break
            val d = s.durationMs
            if (total - d >= retentionMs) {
                if (s.file.delete()) total -= d else break
            } else break
        }
    }

    /** عند بدء خدمة التسجيل: إصلاح رؤوس الملفات التي لم تُغلق جيداً وحذف الملفات الفارغة. */
    @Synchronized
    fun repairHeaders(except: File?) {
        for (s in segments()) {
            if (s.file == except) continue
            if (s.file.length() <= Wav.HEADER) { s.file.delete(); continue }
            Wav.fixHeader(s.file, s.rate)
        }
    }

    fun sizeOf(dir: File): Long = (dir.listFiles() ?: emptyArray()).sumOf { it.length() }

    // ---------------- المقاطع المحفوظة ----------------

    fun clips(): List<File> =
        (clipsDir.listFiles { f -> f.extension == "wav" } ?: emptyArray()).sortedByDescending { it.lastModified() }

    fun clipDurationMs(f: File): Long {
        val rate = Wav.rateOf(f)
        return (f.length() - Wav.HEADER).coerceAtLeast(0L) * 1000L / (rate * 2L)
    }

    private fun sanitize(name: String): String =
        name.replace(Regex("""[\\/:*?"<>|]"""), " ").trim().ifEmpty { "مقطع" }

    private fun uniqueFile(safe: String): File {
        var t = File(clipsDir, "$safe.wav")
        var i = 2
        while (t.exists()) { t = File(clipsDir, "$safe ($i).wav"); i++ }
        return t
    }

    fun rename(f: File, name: String): Boolean {
        val safe = sanitize(name)
        if (safe == f.nameWithoutExtension) return true
        return f.renameTo(uniqueFile(safe))
    }

    /** ينسخ المجال [fromMs, toMs] من الشريط الزمني إلى ملف WAV مستقل ودائم داخل مجلد clips. */
    fun saveClip(name: String, tl: Timeline, fromMs: Long, toMs: Long): File {
        val target = uniqueFile(sanitize(name))
        val tmp = File(clipsDir, ".tmp_${System.nanoTime()}")
        var outRate = 0
        var bytes = 0L
        try {
            RandomAccessFile(tmp, "rw").use { w ->
                w.setLength(0)
                w.write(ByteArray(Wav.HEADER))
                for (i in tl.segs.indices) {
                    val segStart = tl.starts[i]
                    val segEnd = segStart + tl.lengths[i]
                    val a = maxOf(fromMs, segStart)
                    val b = minOf(toMs, segEnd)
                    if (b <= a) continue
                    val seg = tl.segs[i]
                    if (outRate == 0) outRate = seg.rate
                    val offFrames = (a - segStart) * seg.rate / 1000
                    val nFrames = (b - a) * seg.rate / 1000
                    RandomAccessFile(seg.file, "r").use { r ->
                        r.seek(Wav.HEADER + offFrames * 2)
                        var remaining = nFrames * 2
                        val buf = ByteArray(64 * 1024)
                        while (remaining > 0) {
                            val want = minOf(buf.size.toLong(), remaining).toInt() and 1.inv()
                            if (want <= 0) break
                            val n = r.read(buf, 0, want)
                            if (n <= 0) break
                            remaining -= n
                            val n2 = n and 1.inv()
                            if (seg.rate == outRate) {
                                w.write(buf, 0, n2)
                                bytes += n2
                            } else {
                                val rs = toBytes(resample(toShorts(buf, n2), seg.rate, outRate))
                                w.write(rs)
                                bytes += rs.size
                            }
                        }
                    }
                }
                if (outRate == 0 || bytes <= 0L) throw IOException("لا يوجد صوت في المجال المحدد")
                w.seek(0)
                w.write(Wav.header(bytes, outRate))
            }
            if (!tmp.renameTo(target)) throw IOException("تعذّر حفظ الملف")
            return target
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun toShorts(b: ByteArray, n: Int): ShortArray {
        val s = ShortArray(n / 2)
        ByteBuffer.wrap(b, 0, n).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(s)
        return s
    }

    private fun toBytes(s: ShortArray): ByteArray {
        val b = ByteBuffer.allocate(s.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        b.asShortBuffer().put(s)
        return b.array()
    }

    /** تحويل بسيط لمعدل العينات (استيفاء خطي) — يُستخدم فقط إذا تغيّرت الجودة داخل المجال المحفوظ. */
    private fun resample(src: ShortArray, from: Int, to: Int): ShortArray {
        if (src.isEmpty()) return src
        val n = (src.size.toLong() * to / from).toInt()
        val out = ShortArray(n)
        val ratio = from.toDouble() / to
        for (i in 0 until n) {
            val pos = i * ratio
            val i0 = pos.toInt().coerceAtMost(src.size - 1)
            val i1 = (i0 + 1).coerceAtMost(src.size - 1)
            val f = pos - i0
            out[i] = (src[i0] * (1 - f) + src[i1] * f).toInt().toShort()
        }
        return out
    }

    /** نسخة اختيارية إلى Music/AudioMemory ليسهل الوصول إليها من مدير الملفات. تحتاج موافقة المستخدم الصريحة (زر). */
    fun exportToMusic(f: File): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, f.name)
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/x-wav")
            put(MediaStore.Audio.Media.RELATIVE_PATH, "Music/AudioMemory")
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        val ok = resolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) }; true } ?: false
        values.clear()
        values.put(MediaStore.Audio.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return ok
    }
}
