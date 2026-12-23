package com.example.system

import android.content.res.Resources

/**
 * Real value range of [android.provider.Settings.System.SCREEN_BRIGHTNESS] on this device.
 *
 * AOSP / LineageOS (including the OnePlus 6T "fajita") accept 0..255 there. The app used to
 * assume 1..2047, so a slider spanning 1..2047 hit the system maximum (255) after only ~12%
 * of its travel and everything above that was "full brightness".
 *
 * The limits come from the framework's own config so devices with a different scale keep working;
 * if the lookup fails we fall back to the standard 1..255.
 */
object BrightnessRange {
    private const val FALLBACK_MIN = 1
    private const val FALLBACK_MAX = 255

    /** Highest value the system accepts for screen_brightness (always >= 2). */
    val max: Int by lazy {
        readFrameworkInt("config_screenBrightnessSettingMaximum", FALLBACK_MAX)
            .coerceAtLeast(FALLBACK_MIN + 1)
    }

    /** Lowest usable value (never 0, so the screen cannot go fully black; always <= max - 1). */
    val min: Int by lazy {
        readFrameworkInt("config_screenBrightnessSettingMinimum", FALLBACK_MIN)
            .coerceIn(FALLBACK_MIN, max - 1)
    }

    private fun readFrameworkInt(name: String, fallback: Int): Int {
        return try {
            val res = Resources.getSystem()
            val id = res.getIdentifier(name, "integer", "android")
            if (id != 0) res.getInteger(id) else fallback
        } catch (_: Throwable) {
            fallback
        }
    }
}
