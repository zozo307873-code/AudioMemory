package com.audiomemory.app

import android.content.Context

enum class Quality(val label: String, val sampleRate: Int) {
    LOW("منخفضة — 8 كيلوهرتز (≈ 58 ميغابايت/ساعة)", 8000),
    MEDIUM("متوسطة — 16 كيلوهرتز (≈ 115 ميغابايت/ساعة)", 16000),
    HIGH("مرتفعة — 44.1 كيلوهرتز (≈ 318 ميغابايت/ساعة)", 44100)
}

class Settings(context: Context) {
    private val p = context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var retentionMinutes: Int
        get() = p.getInt("retention", 60)
        set(v) = p.edit().putInt("retention", v.coerceIn(1, 1440)).apply()

    var quality: Quality
        get() = try { Quality.valueOf(p.getString("quality", "MEDIUM") ?: "MEDIUM") } catch (e: Exception) { Quality.MEDIUM }
        set(v) = p.edit().putString("quality", v.name).apply()
}
