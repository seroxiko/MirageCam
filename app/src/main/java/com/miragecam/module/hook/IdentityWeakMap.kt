package com.miragecam.module.hook

import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference

/**
 * Weak-keyed map that compares keys strictly by object identity (`===` / `System.identityHashCode`).
 * Unlike [java.util.WeakHashMap], this is immune to `.equals()` collisions and mutable `hashCode()`
 * implementations (for example, `CaptureRequest` whose `hashCode()` / `equals()` depend on `mSurfaceSet`).
 */
internal class IdentityWeakMap<K : Any, V> {

    private class LookupKey(val key: Any) {
        private val hash = System.identityHashCode(key)
        override fun hashCode(): Int = hash
        override fun equals(other: Any?): Boolean = when (other) {
            is WeakIdentityKey<*> -> other.get() === key
            is LookupKey -> other.key === key
            else -> false
        }
    }

    private class WeakIdentityKey<K : Any>(
        key: K,
        queue: ReferenceQueue<K>
    ) : WeakReference<K>(key, queue) {
        private val hash = System.identityHashCode(key)
        override fun hashCode(): Int = hash
        override fun equals(other: Any?): Boolean = when {
            this === other -> true
            other is WeakIdentityKey<*> -> {
                val a = get()
                a != null && a === other.get()
            }
            other is LookupKey -> {
                val a = get()
                a != null && a === other.key
            }
            else -> false
        }
    }

    private val queue = ReferenceQueue<K>()
    private val map = HashMap<Any, V>()

    private fun expunge() {
        while (true) {
            val stale = queue.poll() ?: break
            map.remove(stale)
        }
    }

    operator fun get(key: K): V? {
        expunge()
        return map[LookupKey(key)]
    }

    operator fun set(key: K, value: V): V? {
        expunge()
        return map.put(WeakIdentityKey(key, queue), value)
    }

    fun remove(key: K): V? {
        expunge()
        return map.remove(LookupKey(key))
    }

    fun clear() {
        map.clear()
        while (queue.poll() != null) {
            // drain
        }
    }

    val size: Int
        get() {
            expunge()
            return map.size
        }
}
