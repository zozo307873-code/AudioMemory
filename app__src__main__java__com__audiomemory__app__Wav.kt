package com.audiomemory.app

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** WAV (PCM 16-bit, mono). رأس الملف 44 بايت ثابتة. */
object Wav {
    const val HEADER = 44

    fun header(dataLen: Long, rate: Int): ByteArray {
        val b = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray(Charsets.US_ASCII))
        b.putInt((36 + dataLen).toInt())
        b.put("WAVE".toByteArray(Charsets.US_ASCII))
        b.put("fmt ".toByteArray(Charsets.US_ASCII))
        b.putInt(16)
        b.putShort(1)            // PCM
        b.putShort(1)            // mono
        b.putInt(rate)
        b.putInt(rate * 2)       // byte rate
        b.putShort(2)            // block align
        b.putShort(16)           // bits per sample
        b.put("data".toByteArray(Charsets.US_ASCII))
        b.putInt(dataLen.toInt())
        return b.array()
    }

    /** يصلح رأس الملف حسب حجمه الفعلي (مثلاً بعد إغلاق غير سليم). */
    fun fixHeader(file: File, rate: Int) {
        try {
            RandomAccessFile(file, "rw").use { raf ->
                val data = (raf.length() - HEADER).coerceAtLeast(0L) and 1L.inv()
                raf.seek(0)
                raf.write(header(data, rate))
            }
        } catch (e: Exception) {
        }
    }

    fun rateOf(file: File): Int = try {
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(24)
            val b = ByteArray(4)
            raf.readFully(b)
            ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).int
        }
    } catch (e: Exception) {
        16000
    }
}
