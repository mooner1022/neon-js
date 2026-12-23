package dev.mooner.neonjs

import dev.mooner.neonjs.builtins.WeakTable
import dev.mooner.neonjs.runtime.Undefined
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Builtins of Map, Set, WeakMap, DataView, Date and arrays called as static methods (builtins.Direct). */
class DirectObjectsTest {
    @Test
    fun asTheInterpreter() = Programs.assertAsTheInterpreter("direct-objects.js", 50)

    private fun direct(src: String, warm: String, vararg calls: String) {
        val ir = Programs.ir(src, "f", warm)
        for (c in calls) assertTrue("Direct $c(" in ir, "$c: $ir")
        assertFalse("CALL " in ir || "GET_PROP" in ir, ir)
    }

    @Test
    fun calledAsStaticMethods() {
        direct("function f(v, i) { v.setInt32(i, i * 2, true); return v.getInt32(i, true) + v.getUint8(i) }", "f(new DataView(new ArrayBuffer(8)), 1)", "setInt32", "getInt32", "getUint8")
        direct("function f(d) { return d.getHours() + d.getUTCDate() + d.getTime() }", "f(new Date(5))", "getHours", "getUTCDate", "getTime")
        direct("var key = {}, weak = new WeakMap; function f(w, k) { w.set(k, 1); return w.has(k) && w.get(k) }", "f(weak, key)", "weakSet", "weakHas", "weakGet")
        direct("var m = new Map; function f(m, i) { var k = i * 2; m.set(k, 1); return m.has(k) && m.get(k) }", "f(m, 3)", "mapSet", "mapHas", "mapGet")
        direct("function f(a, i) { a.push(i); a.push(i); return a.shift() + a.pop() }", "f([], 3)", "arrayPush", "arrayShift", "arrayPop")
    }

    /** An array's own methods change no object's shape: the methods of the pushes in a loop are read once, its length each time. */
    @Test
    fun aLoopThatPushesReadsTheMethodOnce() {
        val ir = Programs.ir("function f(a, n) { var s = 0; for (var i = 0; i < n; i++) { a.push(i); s += a.length } return s }", "f", "f([], 9)")
        val loop = ir.substring(ir.indexOf(" loop\n"))
        assertTrue("Direct arrayPush(" in loop && "Length" in loop, ir)
        assertFalse("LoadSlot" in loop || "CheckIntrinsic" in loop || "CheckClass" in loop, ir)
    }

    @Test
    fun weakTable() {
        val t = WeakTable()
        val keys = Array(300) { Any() }
        for ((i, k) in keys.withIndex()) t.set(k, i)
        for ((i, k) in keys.withIndex()) assertEquals(i, t.get(k))
        for (i in keys.indices step 2) assertTrue(t.remove(keys[i]))
        for ((i, k) in keys.withIndex()) {
            assertEquals(i % 2 == 1, t.has(k))
            assertEquals(if (i % 2 == 1) i else Undefined, t.get(k))
        }
        assertFalse(t.remove(keys[0]))
        t.set(keys[1], null)
        assertTrue(t.has(keys[1]))
        assertNull(t.get(keys[1]))
        var n = 0
        t.forEach { _, _ -> n++ }
        assertEquals(150, n)
    }

    /** What only the table holds goes: the key, and the value with it once the table is used again. */
    @Test
    fun weakTableLetsGo() {
        val t = WeakTable()
        val value = arrayOfNulls<java.lang.ref.WeakReference<Any>>(1)
        fun add() {
            val v = Any()
            value[0] = java.lang.ref.WeakReference(v)
            t.set(Any(), v)
        }
        add()
        val kept = Any()
        for (k in 0 until 200) {
            System.gc()
            Thread.sleep(10)
            t.set(kept, k)
            if (value[0]!!.get() == null) break
        }
        assertNull(value[0]!!.get())
        var n = 0
        t.forEach { _, _ -> n++ }
        assertEquals(1, n)
    }
}
