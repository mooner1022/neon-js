package dev.mooner.neonjs

import dev.mooner.neonjs.runtime.Agent
import dev.mooner.neonjs.runtime.JSObject
import dev.mooner.neonjs.runtime.JSSymbol
import dev.mooner.neonjs.runtime.NativeDef
import dev.mooner.neonjs.runtime.NativeFunction
import dev.mooner.neonjs.runtime.NativeImpl
import dev.mooner.neonjs.runtime.Null
import dev.mooner.neonjs.runtime.Undefined
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.ref.WeakReference

/** Builtin objects, whose functions are made when they are read and whose layouts realms share (runtime.NativeDef, Layout.common). */
class BuiltinObjectsTest {
    private val modes = listOf(ExecutionMode.INTERPRETER, ExecutionMode.ADAPTIVE)

    private fun check(expected: String, js: String, web: Boolean = false) {
        for (mode in modes) {
            val e = NeonEngine.builder().executionMode(mode).webGlobals(web).build()
            // (the second realm's objects have the first's layouts)
            repeat(2) { e.newContext().use { assertEquals(expected, it.eval("String((() => { $js })())").toString(), "$mode $js") } }
        }
    }

    @Test
    fun aFunctionIsMadeOnce() {
        check("true,true,true", """
            const size = () => Object.getOwnPropertyDescriptor(Map.prototype, 'size').get;
            return [Map.prototype.get === Map.prototype.get, Math.max === Math['max'], size() === size()]""")
        check("get size,set __proto__,[Symbol.toPrimitive],2", """
            return [Object.getOwnPropertyDescriptor(Set.prototype, 'size').get.name, Object.getOwnPropertyDescriptor(Object.prototype, '__proto__').set.name,
                Symbol.prototype[Symbol.toPrimitive].name, DataView.prototype.setFloat32.length]""")
    }

    @Test
    fun aliasesAreOneFunction() = check("true,true,true,true,true", """
        return [Set.prototype.keys === Set.prototype.values, Set.prototype[Symbol.iterator] === Set.prototype.values,
            Map.prototype[Symbol.iterator] === Map.prototype.entries, Date.prototype.toGMTString === Date.prototype.toUTCString, Number.parseInt === parseInt]""")

    @Test
    fun changesBeforeTheFirstRead() {
        check("delete,get,set,getOrInsert,getOrInsertComputed,zzz|false|getOrInsertComputed,set,get", """
            delete WeakMap.prototype.has; const had = 'has' in WeakMap.prototype; WeakMap.prototype.zzz = 1;
            const names = Object.getOwnPropertyNames(WeakMap.prototype).filter(x => x !== 'constructor');
            return names + '|' + had + '|' + [WeakMap.prototype.getOrInsertComputed.name, WeakMap.prototype.set.name, WeakMap.prototype.get.name]""")
        // (all but one, so that the layout is made compact)
        check("setInt8,setInt8,DataView", """
            const p = DataView.prototype; for (const k of Object.getOwnPropertyNames(p)) if (k !== 'setInt8') delete p[k];
            return [Object.getOwnPropertyNames(p), p.setInt8.name, p[Symbol.toStringTag]]""")
        check("getDay,true,getDay", """
            Object.defineProperty(Date.prototype, 'getDay', { enumerable: true });
            const d = Object.getOwnPropertyDescriptor(Date.prototype, 'getDay'); return [d.value.name, d.enumerable, Object.keys(Date.prototype)]""")
        check("get size,function,2", """
            Object.defineProperty(Set.prototype, 'size', { set(v) {} });
            const d = Object.getOwnPropertyDescriptor(Set.prototype, 'size'); return [d.get.name, typeof d.set, new Set([1, 2]).size]""")
        check("5,cos,7", "Math.sin = 5; Object.defineProperty(Map.prototype, 'size', { value: 7 }); return [Math.sin, Math.cos.name, new Map().size]")
        check("true,sub,function,false", """
            Object.freeze(Atomics); Atomics.add = 1;
            return [Object.isFrozen(Atomics), Atomics.sub.name, typeof Atomics.add, Object.getOwnPropertyDescriptor(Atomics, 'xor').writable]""")
        check("1,ownKeys", "Object.setPrototypeOf(Reflect, { q: 1 }); return [Reflect.q, Reflect.ownKeys.name]")
    }

    @Test
    fun allValuesAtOnce() {
        check("cbrt function|function|function", """
            Object.defineProperty(Math, 'cbrt', { enumerable: true });
            return Object.entries(Math).map(([k, v]) => k + ' ' + typeof v) + '|' + Object.values(Math).map(v => typeof v) + '|' + typeof { ...Math }.cbrt""")
        check("parse,canParse|function,function|true", """
            return Object.entries(URL).map(([k, v]) => v.name) + '|' + Object.values(URL).map(v => typeof v) + '|' +
                Object.values(globalThis).every(v => typeof v !== 'number')""", web = true)
    }

    @Test
    fun theyCloneAsPlainObjects() = check("object,0", "const c = structuredClone(Math); return [typeof c, Object.keys(c).length]", web = true)

    @Test
    fun realmsShareLayoutsAndNothingElse() {
        val e = NeonEngine.builder().build()
        e.newContext().use { a ->
            e.newContext().use { b ->
                val pa = a.realm.intrinsic("%Map.prototype%")
                val pb = b.realm.intrinsic("%Map.prototype%")
                assertSame(pa.shape!!.layout, pb.shape!!.layout)
                assertNotSame(pa.shape, pb.shape)
                a.eval("delete Map.prototype.get; Map.prototype.has = 1; Map.prototype.more = 2")
                assertEquals("function,function,undefined,2", b.eval("[typeof Map.prototype.get, typeof Map.prototype.has, typeof Map.prototype.more, new Map([[1, 2]]).get(1)].join()").toString())
                assertEquals("undefined,1,2", a.eval("[typeof Map.prototype.get, Map.prototype.has, Map.prototype.more].join()").toString())
                val fa = pa.get("clear", pa)
                val fb = pb.get("clear", pb)
                assertNotSame(fa, fb)
                assertSame(a.realm, (fa as NativeFunction).realm)
                assertSame(b.realm, (fb as NativeFunction).realm)
            }
        }
    }

    @Test
    fun aRealmReadsAnothersFunctions() = check("true,true,get size", """
        const other = new ShadowRealm(); const f = other.evaluate('(k) => typeof Map.prototype[k]');
        return [f('get') === 'function', typeof Map.prototype.get === 'function', Object.getOwnPropertyDescriptor(Map.prototype, 'size').get.name]""")

    @Test
    fun aRealmNobodyHasIsNotKept() {
        val e = NeonEngine.builder().webGlobals(true).build()
        fun made(): WeakReference<Agent> {
            val c = e.newContext()
            c.eval("Math.max(1, 2); new Map([[1, 2]]).get(1); new Headers().has('a')")
            return WeakReference(c.realm.agent)
        }
        val kept = made()
        // (another of the same, so that what the first shared is in use)
        val c = e.newContext()
        for (i in 0 until 50) {
            if (kept.get() == null) break
            System.gc()
            Thread.sleep(20)
        }
        assertNull(kept.get())
        assertEquals("2", c.eval("String(Math.max(1, 2))").toString())
        c.close()
    }

    /** Every value a builtin object holds, reached from the global object and the intrinsics, is one JavaScript has. */
    @Test
    fun allTheyHoldAreValues() {
        val e = NeonEngine.builder().webGlobals(true).build()
        repeat(2) {
            e.newContext().use { c ->
                val r = c.realm
                val seen = java.util.IdentityHashMap<JSObject, String>()
                val left = ArrayDeque<JSObject>()
                fun value(v: Any?, path: String) {
                    if (v is JSObject) {
                        if (seen.put(v, path) == null) left.add(v)
                    } else assertTrue(v is String || v is Double || v is Boolean || v is JSSymbol || v === Undefined || v === Null, "$path is a ${v?.javaClass}")
                }
                value(r.globalObject, "global")
                for ((k, v) in r.intrinsics) value(v, k)
                r.enter {
                    while (left.isNotEmpty()) {
                        val o = left.removeFirst()
                        val path = seen[o]!!
                        value(o.getPrototypeOf() ?: Null, "$path.__proto__")
                        for (k in o.ownPropertyKeys()) {
                            val d = o.getOwnProperty(k)!!
                            if (d.isAccessor) {
                                for (f in listOf(d.getter, d.setter)) assertTrue(f === Undefined || f is NativeFunction, "$path.$k")
                                value(d.getter, "$path.get $k")
                                value(d.setter, "$path.set $k")
                            } else value(d.value, "$path.$k")
                        }
                    }
                }
                assertTrue(seen.size > 1000, "${seen.size}")
            }
        }
    }

    private class Holding(val x: Any?) : NativeImpl {
        override fun invoke(f: NativeFunction, thisArg: Any?, args: Array<Any?>, newTarget: JSObject?): Any? = x
    }

    private class HoldingNothing : NativeImpl {
        override fun invoke(f: NativeFunction, thisArg: Any?, args: Array<Any?>, newTarget: JSObject?): Any? = Undefined
    }

    /** On ART a lambda without captures is a new object each time it is evaluated: D8's class for it, without a field. */
    @Test
    fun definitionsAreTheSameWhereTheirCodeIsAndHoldsNothing() {
        fun def(impl: NativeImpl, name: String = "f", length: Int = 1) = NativeDef.method(name, length, impl)
        val a = def(HoldingNothing())
        repeat(2) {
            assertTrue(a.same(def(HoldingNothing())))
            assertFalse(a.same(def(HoldingNothing(), name = "g")))
            assertFalse(a.same(def(HoldingNothing(), length = 2)))
            assertFalse(a.same(def(Holding(null))))
            assertFalse(a.same(NativeDef.accessor("f", HoldingNothing(), null)))
        }
        val one = Holding(1)
        assertTrue(def(one).same(def(one)))
        assertFalse(def(one).same(def(Holding(1))))
        val get = NativeDef.accessor("f", HoldingNothing(), HoldingNothing())
        assertTrue(get.same(NativeDef.accessor("f", HoldingNothing(), HoldingNothing())))
        assertFalse(get.same(NativeDef.accessor("f", HoldingNothing(), null)))
        assertFalse(NativeDef.accessor("f", HoldingNothing(), one).same(NativeDef.accessor("f", HoldingNothing(), Holding(1))))
        assertTrue(NativeDef.accessor("f", HoldingNothing(), one).same(NativeDef.accessor("f", HoldingNothing(), one)))
    }

    @Test
    fun theFeedbackKnowsThem() {
        // the tiers compile calls of functions that were made in the middle of a loop, and see them replaced
        check("4950,50", """
            const m = new Map(); let s = 0; const f = (i) => Math.max(i, m.size) + (m.has(i) ? 1 : 0);
            for (let r = 0; r < 300; r++) { s = 0; for (let i = 0; i < 100; i++) s += f(i) }
            Map.prototype.has = () => true; Math.max = () => -0.5; let q = 0; for (let i = 0; i < 100; i++) q += f(i); return [s, q]""")
    }

    @Test
    fun definitionsAreFound() = NeonEngine.builder().build().newContext().use { c ->
        val p = c.realm.intrinsic("%Date.prototype%")
        assertTrue(p.shape!!.layout!!.natives!!.count { it != null } > 40)
        assertNotNull(p.get("getTime", p))
    }
}
