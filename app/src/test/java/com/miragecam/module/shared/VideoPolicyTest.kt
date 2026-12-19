package com.miragecam.module.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class VideoPolicyTest {
    @Test fun targetsTrimAndDeduplicate() {
        assertEquals(listOf("com.example.app", "example.camera"),
            VideoPolicy.targets(" com.example.app, example.camera,com.example.app ,,"))
    }
    @Test fun invalidTargetsAreRejected() {
        listOf("", " ", "package", "com..bad", "com.bad/path", "com.bad\nattack").forEach { value ->
            assertThrows(IllegalArgumentException::class.java) { VideoPolicy.targets(value) }
        }
    }
    @Test fun frameIntervalUsesSourceRateAndFallsBack() {
        assertEquals(42L, VideoPolicy.intervalMs(23.976f, 20))
        assertEquals(33L, VideoPolicy.intervalMs(30f, 20))
        assertEquals(17L, VideoPolicy.intervalMs(60f, 20))
        assertEquals(8L, VideoPolicy.intervalMs(120f, 20))
        assertEquals(50L, VideoPolicy.intervalMs(Float.NaN, 20))
        assertEquals(50L, VideoPolicy.intervalMs(Float.POSITIVE_INFINITY, 20))
        assertEquals(1000L, VideoPolicy.intervalMs(0f, 0))
        assertEquals(1L, VideoPolicy.intervalMs(5000f, 20))
    }
    @Test fun videoCapabilityIsRandomAndRejectsWrongTokens() {
        val first = VideoSharing.newToken()
        val second = VideoSharing.newToken()
        assertEquals(true, VideoSharing.validToken(first))
        assertEquals(true, VideoSharing.matches(first, first))
        assertEquals(false, VideoSharing.matches(first, second))
        assertEquals(false, VideoSharing.matches(first, ""))
        assertEquals(false, VideoSharing.matches(first, "../" + first))
    }
}
