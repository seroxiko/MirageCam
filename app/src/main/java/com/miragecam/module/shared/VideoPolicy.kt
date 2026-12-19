package com.miragecam.module.shared

import kotlin.math.roundToLong

/** Small, platform-independent policy for explicit video access and frame scheduling. */
internal object VideoPolicy {
    fun targets(text: String): List<String> {
        val entries = text.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        require(entries.isNotEmpty()) { "Specify a target package name" }
        require(entries.all { it.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) }) { "Invalid package name" }
        return entries
    }
    fun intervalMs(videoFps: Float, fallbackFps: Int): Long {
        val fps = if (videoFps > 0f && videoFps.isFinite()) videoFps.toDouble() else fallbackFps.coerceAtLeast(1).toDouble()
        return (1000.0 / fps).roundToLong().coerceAtLeast(1)
    }
}
