package dev.mooner.neonjs

import dev.mooner.neonjs.runtime.Attr
import dev.mooner.neonjs.runtime.JSObject
import dev.mooner.neonjs.runtime.JSSymbol
import dev.mooner.neonjs.runtime.PropertyMap
import dev.mooner.neonjs.runtime.Shape
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.Random

/**
 * Objects as their own property maps, against a model: many objects of few prototypes and keys, so that their layouts and
 * shapes are shared, each changed at random. After every step the object changed is what the model says, and now and then
 * all of them are (a change of one never shows in another), and those of one cacheable shape are laid out alike.
 */
class PropertyMapTest {
    private class Model(val o: JSObject) {
        val values = LinkedHashMap<Any, Pair<Any?, Int>>()
    }

    private var compared = 0

    /** Another Java class: its objects never share a shape with plain ones. */
    private class Other(proto: JSObject?) : JSObject(proto)

    @Test
    fun randomChanges() {
        for (seed in 1L..60L) run(seed, 4000, if (seed % 3 == 0L) 40 else 7)
        assertTrue(compared > 5000, "few objects shared a shape: $compared")
    }

    private fun run(seed: Long, steps: Int, keyCount: Int) {
        val r = Random(seed)
        val protos = listOf(JSObject(null), JSObject(null), null)
        val keys: List<Any> = (0 until keyCount).map { k ->
            when (k % 5) { 0 -> k; 1 -> JSSymbol("s$k"); else -> "k$k" }
        } + if (keyCount > 20) listOf("AaAa", "BBBB", "AaBB", "BBAa") else emptyList()
        val sets = List(5) { keys.shuffled(r).take(1 + r.nextInt(minOf(keys.size, PropertyMap.MAX_LAYOUT))) }
        val attrs = intArrayOf(Attr.ALL, Attr.ALL, Attr.ALL, Attr.WC, Attr.NONE, Attr.ENUMERABLE)
        val all = ArrayList<Model>()
        fun fresh(): Model {
            val p = protos[r.nextInt(protos.size)]
            return Model(if (r.nextInt(6) == 0) Other(p) else JSObject(p)).also { all.add(it) }
        }
        repeat(6) { fresh() }
        for (step in 0 until steps) {
            val m = if (r.nextInt(4) == 0 && all.size < 80) fresh() else all[r.nextInt(all.size)]
            val o = m.o
            val key = keys[r.nextInt(keys.size)]
            when (if (m.o.props == null && r.nextBoolean()) 9 else r.nextInt(14)) {
                0, 1, 2, 3, 4 -> {
                    val at = o.props?.find(key) ?: -1
                    assertEquals(m.values.containsKey(key), at >= 0)
                    val v: Any = step.toDouble()
                    if (at >= 0) {
                        o.slots[at] = v
                        m.values[key] = v to m.values[key]!!.second
                    } else {
                        val a = attrs[r.nextInt(if (r.nextInt(3) == 0) attrs.size else 1)]
                        // by the transition a cache would have noted, where the shape is a shared one
                        val s = o.shape ?: Shape.emptyShapeOf(o)
                        val next = if (s != null && s.shared && r.nextBoolean()) s.append(key, a) else null
                        if (next != null && next.shared) o.ensureProps().addTransition(next, v) else o.ensureProps().add(key, v, a)
                        m.values[key] = v to a
                    }
                }
                5, 6 -> if (o.props != null) {
                    val at = o.find(key)
                    if (at >= 0) o.removeAt(at)
                    m.values.remove(key)
                }
                7 -> if (o.props != null) {
                    val at = o.find(key)
                    if (at >= 0) {
                        val a = attrs[r.nextInt(attrs.size)]
                        o.setFlags(at, a)
                        m.values[key] = m.values[key]!!.first to a
                    }
                }
                8 -> o.changeProto(protos[r.nextInt(protos.size)])
                9, 10 -> if (o.props == null) {
                    val set = sets[r.nextInt(sets.size)]
                    val l = PropertyMap.layoutOf(Shape.emptyShapeOf(o), set.toTypedArray())
                    if (l != null) {
                        o.start(l, Array(set.size) { -it.toDouble() })
                        set.forEachIndexed { i, k -> m.values[k] = -i.toDouble() to Attr.ALL }
                    }
                }
                11 -> if (o.props == null) {
                    val from = all[r.nextInt(all.size)]
                    if (from.o.props != null && from.o.proto === o.proto && from.o.javaClass === o.javaClass && o.startAs(from.o)) {
                        m.values.putAll(from.values)
                        assertNotSame(from.o.slots, o.slots)
                    }
                }
                12 -> if (o.props != null) {
                    // a number written in place by the optimizing tier's code, then read or not
                    val at = o.find(key)
                    if (at >= 0) {
                        PropertyMap.putNumber(o.slots, at, step + 0.5, o)
                        m.values[key] = (step + 0.5) to m.values[key]!!.second
                    }
                }
                else -> repeat(3) { if (all.size > 6) all.removeAt(r.nextInt(all.size)) }
            }
            check(m, "seed $seed step $step")
            if (step % 97 == 0) {
                for (x in all) check(x, "seed $seed step $step, another object")
                alike(all)
            }
        }
        for (x in all) check(x, "seed $seed")
        alike(all)
    }

    private fun check(m: Model, at: String) {
        val o = m.o
        if (o.props == null) return assertTrue(m.values.isEmpty(), at)
        assertSame(o, o.props)
        assertEquals(m.values.size, o.count, at)
        assertTrue(o.slots.size >= o.used, at)
        val live = ArrayList<Any>()
        o.forEachLive { live.add(o.keys[it]!!) }
        assertEquals(m.values.keys.toList(), live, at)
        for ((k, v) in m.values) {
            val i = o.find(k)
            assertTrue(i >= 0, at)
            assertEquals(v.first, o.at(i), at)
            assertEquals(v.second, o.flags[i], at)
        }
        if (m.values.keys.any { it is Int }) assertTrue(o.hasIndexKeys, at)
        val s = o.shape!!
        if (s.shared) {
            assertEquals(s.size, o.used, at)
            assertEquals(o.used, o.count, at)
        }
        if (o.layout.shared) for (i in o.used until o.layout.keys.size) fail<Unit>("a shared layout with room")
    }

    /** What the inline caches rely on: one cacheable shape, one layout, one prototype and class. */
    private fun alike(all: List<Model>) {
        val seen = java.util.IdentityHashMap<Shape, JSObject>()
        for (m in all) {
            val o = m.o
            val s = o.shape ?: continue
            if (!s.cacheable) continue
            val p = seen.put(s, o) ?: continue
            compared++
            assertTrue(s.shared)
            assertSame(p.proto, o.proto)
            assertSame(p.javaClass, o.javaClass)
            assertEquals(p.used, o.used)
            for (i in 0 until o.used) {
                assertEquals(p.keys[i], o.keys[i])
                assertEquals(p.flags[i], o.flags[i])
            }
        }
    }

    /** An object without properties has no map; one whose last property is deleted has an empty one. */
    @Test
    fun objectsWithoutProperties() {
        val o = JSObject(JSObject(null))
        assertNull(o.props)
        assertNull(o.slots as Any?)
        assertTrue(o.ownPropertyKeys().isEmpty())
        assertTrue(o.delete("x"))
        assertFalse(o.hasOwnProperty("x"))
        assertNull(o.props)
        o.createDataProperty("x", 1.0)
        assertSame(o, o.props)
        assertTrue(o.delete("x"))
        assertEquals(0, o.count)
        assertTrue(o.ownPropertyKeys().isEmpty())
        o.createDataProperty("y", 2.0)
        assertEquals(listOf<Any>("y"), o.ownPropertyKeys())
    }
}
