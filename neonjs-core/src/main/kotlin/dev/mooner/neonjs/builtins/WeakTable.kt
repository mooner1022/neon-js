package dev.mooner.neonjs.builtins

import dev.mooner.neonjs.runtime.Undefined
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference

/**
 * The entries of a WeakMap or WeakSet: keys by identity, held weakly, each with its value (held as long as the table is
 * and its key lives). Entries of keys that are gone leave when one is added, and now and then as the table is read:
 * java.util.WeakHashMap asks for them at every access, under a lock on Android.
 */
class WeakTable {
    private class Entry(key: Any, queue: ReferenceQueue<Any>, @JvmField val hash: Int, @JvmField var value: Any?, @JvmField var next: Entry?) : WeakReference<Any>(key, queue)

    private var buckets = arrayOfNulls<Entry>(8)
    private var count = 0
    private var reads = 0
    private val queue = ReferenceQueue<Any>()

    private fun hash(k: Any): Int = (System.identityHashCode(k) * -0x61c88647).let { it xor (it ushr 15) }

    private fun find(k: Any): Entry? {
        val h = hash(k)
        var e = buckets[h and (buckets.size - 1)]
        while (e != null) {
            if (e.hash == h && e.get() === k) return e
            e = e.next
        }
        return null
    }

    private fun read() {
        if (++reads and 0xFFF == 0) purge()
    }

    /** The value of [k], or undefined. */
    fun get(k: Any): Any? {
        read()
        val e = find(k)
        return if (e == null) Undefined else e.value
    }

    fun has(k: Any): Boolean {
        read()
        return find(k) != null
    }

    fun set(k: Any, v: Any?) {
        purge()
        val e = find(k)
        if (e != null) {
            e.value = v
            return
        }
        if (count >= buckets.size) grow()
        val h = hash(k)
        val b = h and (buckets.size - 1)
        buckets[b] = Entry(k, queue, h, v, buckets[b])
        count++
    }

    fun remove(k: Any): Boolean {
        val e = find(k) ?: return false
        unlink(e)
        e.clear()
        return true
    }

    /** [f] for each key still there and its value, in no order. */
    fun forEach(f: (Any, Any?) -> Unit) {
        for (first in buckets) {
            var e = first
            while (e != null) {
                e.get()?.let { k -> f(k, e!!.value) }
                e = e.next
            }
        }
    }

    private fun grow() {
        val old = buckets
        val to = arrayOfNulls<Entry>(old.size * 2)
        for (first in old) {
            var e = first
            while (e != null) {
                val next = e.next
                val b = e.hash and (to.size - 1)
                e.next = to[b]
                to[b] = e
                e = next
            }
        }
        buckets = to
    }

    private fun unlink(e: Entry) {
        val b = e.hash and (buckets.size - 1)
        var x = buckets[b]
        var before: Entry? = null
        while (x != null) {
            if (x === e) {
                if (before == null) buckets[b] = e.next else before.next = e.next
                e.next = null
                e.value = null
                count--
                return
            }
            before = x
            x = x.next
        }
    }

    private fun purge() {
        while (true) unlink(queue.poll() as Entry? ?: return)
    }
}
