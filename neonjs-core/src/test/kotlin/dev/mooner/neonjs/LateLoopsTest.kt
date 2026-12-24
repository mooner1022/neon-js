package dev.mooner.neonjs

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.jit.opt.IrBuilder
import dev.mooner.neonjs.jit.opt.T2Code
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

/** Loops no activation had been in when the optimizing tier made the code, which it leaves out until one is (GraphBuilder.unseen). */
class LateLoopsTest {
    /** Reached by long activations and by many calls, thrown out of, in generators and code compiled inlined; Node.js 24's results. */
    @Test
    fun asTheInterpreter() {
        val source = javaClass.getResource("/late-loops.js")!!.readText()
        val expected = javaClass.getResource("/late-loops.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() })
        Programs.assertAsTheInterpreter("late-loops.js", 13, 6, 110)
    }

    private fun leaves(ir: String) = Regex("Leave").findAll(ir).count()

    @Test
    fun leftOut() {
        val two = "function f(l, late) { var s = 0; for (var i = 0; i < l.length; i++) s += l[i]; if (late) for (var j = 0; j < l.length; j++) s *= l[j]; return s; }"
        val ir = Programs.ir(two, "f", "f([1, 2, 3], w === 0)", found = true)
        assertEquals(0, leaves(ir), ir)
        val without = Programs.ir(two, "f", "f([1, 2, 3], false)")
        assertFalse("MUL" in without, without)
    }

    /** Those only a loop left out leads to are not in the code either, which says so of each. */
    @Test
    fun andWhatFollows() = Programs.context(ExecutionMode.ADAPTIVE, 1 shl 30).use { ctx ->
        ctx.eval("function f(l, m) { for (var i = 0; i < l.length; i++) l[i]++; if (m) { for (var i = 0; i < m.length; i++) { for (var j = 0; j < 3; j++) m[i]++; } for (var i = 0; i < m.length; i++) m[i]--; } } for (var w = 0; w < 9; w++) f([1, 2])")
        assertEquals(3, IrBuilder(code(ctx), ints = true, elems = true).build().unseen.size)
    }

    private fun code(ctx: NeonContext): CodeBlock = (ctx.eval("f").raw as JSClosure).code

    /** An activation that is in one loop after another gets code for each, whose loops know what they work on. */
    @Test
    fun oneAfterAnother() = Programs.context(ExecutionMode.ADAPTIVE, 110).use { ctx ->
        ctx.eval("function f(n) { var l = [1, 2, 3, 4], m = new Float64Array(4), s = 0; for (var i = 0; i < n; i++) s = (s + l[i & 3]) % 1009; for (var i = 0; i < n; i++) m[i & 3] = i + 0.5; for (var i = 0; i < n; i++) s = (s + m[i & 3]) % 1009; return s; } f(50000)")
        val cb = code(ctx)
        val c = cb.compiled as T2Code
        assertEquals(3, c.osrPcs.size)
        assertEquals(0, c.unseen.size)
        assertEquals(2, cb.t2Loops)
        assertEquals(0, cb.t2Recompiles)
        assertFalse(cb.t2Off)
    }

    /**
     * One in a loop with another: code made in the first turn, which ends where the second loop starts, has no loop around
     * them, and takes no activation in its next turn (T2Code.declined). It is made again for that.
     */
    @Test
    fun inOneAnother() = Programs.context(ExecutionMode.ADAPTIVE, 110).use { ctx ->
        ctx.eval("function f(n, r) { var s = 0, m = new Float64Array(8); for (var k = 0; k < r; k++) { for (var i = 0; i < n; i++) m[i & 7] += i & 3; for (var j = 0; j < 8; j++) s += m[j]; } return s; } f(50000, 6)")
        val cb = code(ctx)
        assertEquals(3, (cb.compiled as T2Code).osrPcs.size)
        assertEquals(0, cb.t2Recompiles)
        assertFalse(cb.t2Off)
    }

    /** One of a few turns, reached now and then: the code gives way for one with it after some exits, which are no reason to give it up. */
    @Test
    fun shortOnes() = Programs.context(ExecutionMode.ADAPTIVE, 110).use { ctx ->
        ctx.eval("function f(l, n, late) { var s = 0; for (var i = 0; i < n; i++) s = (s + i) % 1009; if (late) for (var j = 0; j < l.length; j++) s += l[j]; return s; } f([1, 2], 50000, false)")
        assertEquals(1, (code(ctx).compiled as T2Code).unseen.size)
        assertEquals(150.0, ctx.eval("var r = 0; for (var k = 0; k < 50; k++) r += f([1, 2], 1, true); r").asDouble())
        val cb = code(ctx)
        assertEquals(0, (cb.compiled as T2Code).unseen.size)
        assertEquals(1, cb.t2Loops)
        assertEquals(0, cb.t2Recompiles)
    }

    /** Past [T2Code.MOST_LOOPS] of them, every loop is made. */
    @Test
    fun notForever() = Programs.context(ExecutionMode.ADAPTIVE, 110).use { ctx ->
        val loops = (0 until 14).joinToString(" ") { "for (var i = 0; i < n; i++) s = (s + l[i & 3]) % 1009;" }
        ctx.eval("function f(n) { var s = 0, l = [1, 2, 3, 4]; $loops return s; } f(50000)")
        val cb = code(ctx)
        assertEquals(T2Code.MOST_LOOPS, cb.t2Loops)
        assertEquals(0, (cb.compiled as T2Code).unseen.size)
        assertEquals(14, (cb.compiled as T2Code).osrPcs.size)
        assertEquals(0, cb.t2Recompiles)
    }

    /** A loop that suspends is made: where it resumes needs code. */
    @Test
    fun loopsThatSuspend() {
        val src = "function* f(n) { var s = 0; for (var i = 0; i < 3; i++) s += i; if (n) for (var j = 0; j < n; j++) %s return s; }"
        assertEquals(0, leaves(Programs.ir(src.format("yield j;"), "f", "f(0).next()")))
        assertEquals(1, leaves(Programs.ir(src.format("s += this.x;"), "f", "f(0).next()")))
    }
}
