package dev.mooner.neonjs

import dev.mooner.neonjs.runtime.DeclEnv
import dev.mooner.neonjs.runtime.PropertyMap
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Numbers of captured variables, which compiled code writes into cells (runtime.DeclEnv). */
class CapturedNumbersTest {
    @Test
    fun program() = Programs.assertAsTheInterpreter("captured-numbers.js", 100, 6, 40, 1000)

    /** One cell for all the writes; a read of the value leaves a box, and a turn's copy has a cell of its own. */
    @Test
    fun cells() = Programs.context(ExecutionMode.ADAPTIVE, 10).use { ctx ->
        ctx.eval("function make() { let n = 0.5; return { add: x => { n += x; }, get: () => n }; } var c = make(); for (var i = 0; i < 100; i++) c.add(i); ")
        val add = ctx.eval("c.add").raw as JSClosure
        val env = add.env as DeclEnv
        val cell = env.vars.single()
        assertTrue(cell is PropertyMap.NumberCell, "$cell")
        ctx.eval("c.add(1); c.add(2)")
        assertSame(cell, env.vars.single())
        val copy = env.copy()
        assertNotSame(cell, copy.vars.single())
        assertEquals(4953.5, ctx.eval("c.get()").asDouble())
        assertEquals(4953.5, env.vars.single())
        assertEquals(4953.5, copy.at(0))
        ctx.eval("c.add('s')")
        assertEquals("4953.5s", ctx.eval("c.get()").asString())
    }
}
