package dev.mooner.neonjs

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
}
