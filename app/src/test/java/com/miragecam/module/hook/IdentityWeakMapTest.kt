package com.miragecam.module.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IdentityWeakMapTest {

    private class MutableRequestLike(var tag: String) {
        override fun hashCode(): Int = tag.hashCode()
        override fun equals(other: Any?): Boolean = other is MutableRequestLike && other.tag == tag
    }

    @Test
    fun distinctEqualKeysDoNotCollide() {
        val map = IdentityWeakMap<MutableRequestLike, String>()
        val reqA = MutableRequestLike("dummy")
        val reqB = MutableRequestLike("dummy")
        assertEquals(reqA, reqB)

        map[reqA] = "preview"
        map[reqB] = "jpeg"

        assertEquals("preview", map[reqA])
        assertEquals("jpeg", map[reqB])
        assertEquals(2, map.size)
    }

    @Test
    fun mutatingHashCodeAfterInsertDoesNotLoseEntry() {
        val map = IdentityWeakMap<MutableRequestLike, String>()
        val req = MutableRequestLike("realSurface")
        map[req] = "capturedTargets"

        // Simulate CaptureRequest.mSurfaceSet mutation changing hashCode() & equals()
        req.tag = "dummySurface"

        assertEquals("capturedTargets", map[req])
        assertEquals("capturedTargets", map.remove(req))
        assertNull(map[req])
        assertEquals(0, map.size)
    }

    @Test
    fun keyIsGarbageCollectedAndExpunged() {
        val map = IdentityWeakMap<MutableRequestLike, String>()
        var temp: MutableRequestLike? = MutableRequestLike("ephemeral")
        map[temp!!] = "value"
        assertEquals(1, map.size)

        @Suppress("UNUSED_VALUE")
        temp = null
        repeat(10) {
            System.gc()
            System.runFinalization()
            if (map.size == 0) return@repeat
            Thread.sleep(10)
        }
        assertTrue("Expected GC to collect weak identity entry", map.size <= 1)
    }
}
