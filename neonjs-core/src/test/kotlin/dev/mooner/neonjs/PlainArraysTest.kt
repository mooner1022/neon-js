package dev.mooner.neonjs

import dev.mooner.neonjs.runtime.JSArray
import dev.mooner.neonjs.runtime.JSObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** What says that arrays do as they were made to (runtime.PlainArrays), changed in every way: no step may go on as before. */
class PlainArraysTest {
    @Test
    fun asTheInterpreter() = Programs.assertAsTheInterpreter("intact.js", 40, 6, 110)

    /** Node.js 24's results. */
    @Test
    fun asNode() {
        val source = javaClass.getResource("/intact.js")!!.readText()
        val expected = javaClass.getResource("/intact.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() }.trimEnd('\n'))
    }

    private fun NeonContext.intact(): Boolean? {
        val s = realm.arrayPrototype.special
        return if (s and JSObject.INTACT != 0) true else if (s and JSObject.BROKEN != 0) false else null
    }

    /** It is found out once, taken back by a change, and found out again. */
    @Test
    fun foundOutOnce() {
        Programs.context(ExecutionMode.INTERPRETER, 1).use { ctx ->
            ctx.eval("var l = [1, 2]; [...l]")
            assertEquals(true, ctx.intact())
            ctx.eval("l.x = 1; ({}).y = 2; class A extends Array {} new A().z = 3")
            assertEquals(true, ctx.intact())
            for (change in arrayOf("Array.prototype.x = 1", "Object.prototype.x = 1", "Array.x = 1", "Object.getPrototypeOf([].values()).x = 1",
                "Object.defineProperty(Array, Symbol.species, { get() { return Array } })")) {
                ctx.eval("[...l]")
                ctx.eval(change)
                assertNull(ctx.intact(), change)
            }
            ctx.eval("[...l]")
            assertEquals(false, ctx.intact())
        }
    }

    /** Each context of an engine has its own. */
    @Test
    fun byContext() {
        for (t2 in arrayOf(false, true)) {
            val engine = NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(20).backgroundCompilation(false).optimizingTier(t2).console(null).build()
            engine.newContext().use { a ->
                engine.newContext().use { b ->
                    // (one script: its code is the engine's)
                    val f = engine.compile("function f(l) { var r = 0; for (var x of l) r += x; var [p, q] = l; return r + p + l.slice().length + (l.slice() instanceof Array) } for (var i = 0; i < 300; i++) f([1, 2])")
                    for (c in arrayOf(a, b)) c.eval(f)
                    a.eval("Array.prototype[Symbol.iterator] = function* () { yield 7 }; Array.prototype.constructor = { [Symbol.species]: function () {} }")
                    assertEquals("16 7", a.eval("f([1, 2]) + ' ' + [...[1, 2]]").toString())
                    assertEquals("7 1,2", b.eval("f([1, 2]) + ' ' + [...[1, 2]]").toString())
                }
            }
        }
    }

    /** A number right past the end is written in place where there is room, but not in an array that takes none (JSArray.trySetNumber). */
    @Test
    fun numbersAppended() {
        fun appends(change: String): Boolean = Programs.context(ExecutionMode.ADAPTIVE, 1 shl 30).use { ctx ->
            val l = ctx.eval("var l = []; for (var i = 0; i < 9; i++) l.push(i + 0.5); l").raw as JSArray
            assertTrue(l.unbox()!!.size > 10, change)
            ctx.eval(change)
            val length = l.length
            val done = l.trySetNumber(9, 7.0)
            assertEquals(if (done) 10 else 9, l.denseLen, change)
            assertEquals(if (done) maxOf(length, 10) else length, l.length, change)
            done
        }
        for (plain in arrayOf("0", "l.length = 14", "l.x = 1")) assertTrue(appends(plain), plain)
        for (not in arrayOf("Object.preventExtensions(l)", "Object.defineProperty(l, 'length', { writable: false })", "Object.defineProperty(Array.prototype, 9, { set(v) { }, configurable: true })",
            "Object.prototype[9] = 1", "Object.setPrototypeOf(l, [1])")) assertFalse(appends(not), not)
    }
}
