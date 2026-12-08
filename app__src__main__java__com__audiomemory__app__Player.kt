package com.audiomemory.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.io.IOException
import java.io.RandomAccessFile

/**
 * مشغّل مخصص: يقرأ ملفات WAV مباشرة ويبثّها عبر AudioTrack،
 * فيمكنه الانتقال لأي نقطة على الشريط الزمني المتصل بدقة وبدون فجوات بين الملفات.
 */
class Player {
    @Volatile var positionMs = 0L
    @Volatile var playing = false
    @Volatile var timeline: Timeline? = null
    @Volatile private var gen = 0

    fun play(tl: Timeline, fromMs: Long, toMs: Long) {
        val g = ++gen
        timeline = tl
        positionMs = fromMs
        playing = true
        Thread({ run(tl, fromMs, toMs, g) }, "AM-Player").start()
    }

    fun stop() {
        gen++
        playing = false
    }

    private fun makeTrack(rate: Int): AudioTrack {
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(min, rate / 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private fun run(tl: Timeline, from: Long, to: Long, g: Int) {
        var track: AudioTrack? = null
        var trackRate = 0
        var pos = from
        val buf = ByteArray(8192)
        try {
            while (g == gen && pos < to) {
                val loc = tl.locate(pos) ?: break
                val idx = loc.first
                val seg = tl.segs[idx]
                val segEnd = tl.starts[idx] + tl.lengths[idx]
                val endPos = minOf(segEnd, to)

                if (track == null || trackRate != seg.rate) {
                    track?.let {
                        try { it.stop() } catch (e: Exception) { }
                        it.release()
                    }
                    track = makeTrack(seg.rate)
                    trackRate = seg.rate
                    track.play()
                }
                val t: AudioTrack = track!!

                try {
                    RandomAccessFile(seg.file, "r").use { raf ->
                        val startFrame = loc.second * seg.rate / 1000
                        raf.seek(Wav.HEADER + startFrame * 2)
                        val frames = (endPos - pos) * seg.rate / 1000
                        var done = 0L
                        while (g == gen && done < frames) {
                            val want = minOf(buf.size.toLong(), (frames - done) * 2).toInt() and 1.inv()
                            if (want <= 0) break
                            val n = raf.read(buf, 0, want)
                            if (n <= 0) break
                            t.write(buf, 0, n and 1.inv())
                            done += n / 2
                            positionMs = pos + done * 1000 / seg.rate
                        }
                    }
                } catch (e: IOException) {
                    // الملف حُذف أثناء التشغيل (انتهت مدة الاحتفاظ) — ننتقل للتالي
                }
                pos = endPos
            }
            if (g == gen) {
                positionMs = to
                try { track?.stop() } catch (e: Exception) { }
                Thread.sleep(400) // اترك الذيل الأخير يُشغَّل قبل تحرير المشغّل
            }
        } finally {
            if (g != gen) {
                try { track?.pause(); track?.flush() } catch (e: Exception) { }
            }
            try { track?.release() } catch (e: Exception) { }
            if (g == gen) playing = false
        }
    }
}
