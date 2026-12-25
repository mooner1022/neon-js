package dev.mooner.neonjs

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.jit.opt.Failures
import dev.mooner.neonjs.jit.opt.IrBuilder
import dev.mooner.neonjs.jit.opt.IrPrinter
import dev.mooner.neonjs.jit.opt.T2Code
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Checks moved out of a loop that may not get to them (jit.opt.Licm, Inst.early): of the ways it takes in turn. One that
 * fails there is asked in its place from then on.
 */
class EarlyChecksTest {
    private fun code(ctx: NeonContext, f: String): CodeBlock = (ctx.eval(f).raw as JSClosure).code
    private fun ir(cb: CodeBlock): String = IrPrinter.print(IrBuilder(cb, ints = true, elems = true).build())

    /** The blocks of the loop of [ir], without what is before it and after. */
    private fun loop(ir: String): String {
        val blocks = Regex("(?m)^(?=B\\d+ )").split(ir).filter { it.startsWith("B") }
        val header = blocks.indexOfFirst { " loop" in it.lineSequence().first() }
        val last = Regex(", (B\\d+) loop").find(blocks[header])!!.groupValues[1]
        return blocks.subList(header, blocks.indexOfFirst { it.startsWith("$last ") } + 1).joinToString("")
    }

    private val scene = """
        class A { constructor(r) { this.r = r } hit(o) { return this.r * o.x + o.y } }
        class B { constructor(h) { this.h = h } hit(o) { return this.h - o.y * o.x } }
        var scene = [new A(1), new A(2), new B(3), new A(4)], o = { x: 2, y: 5 };
        function f(o) { var s = 0; for (var i = 0; i < 4; i++) s += scene[i].hit(o); return s }
        function run() { var s = 0; for (var i = 0; i < 100; i++) s += f(o); return s }
        run()"""

    /** Two classes' methods, neither called each time round: what both ask of the argument is asked once. */
    @Test
    fun ofBothWays() = Programs.context(ExecutionMode.ADAPTIVE, 40).use { ctx ->
        assertEquals(2200.0, ctx.eval(scene).asDouble())
        val cb = code(ctx, "f")
        assertTrue(cb.compiled is T2Code)
        val ir = ir(cb)
        val loop = loop(ir)
        // (each object's own number is what is left)
        assertEquals(2, Regex("CheckNumber").findAll(loop).count(), ir)
        assertEquals(4, Regex("CheckNumber").findAll(ir).count(), ir)
    }

    /** What the program is not known to get to: under a condition the same all through the loop, or of what is asked for two things. */
    @Test
    fun notWhatMayNeverRun() = Programs.context(ExecutionMode.ADAPTIVE, 40).use { ctx ->
        ctx.eval("""
            function f(a, cfg) { var s = 0; for (var i = 0; i < a.length; i++) { s += a[i]; if (cfg) s += cfg.rate } return s }
            function g(a, v) { var s = 0; for (var i = 0; i < a.length; i++) { if (a[i] === 1) { if (typeof v === 'number') s += v * 2 } else if (typeof v === 'string') s += v.length } return s }
            function h(a, p) { var s = 0; for (var i = 0; i < a.length; i++) { if (a[i] === 1) s += p.x; else s += p.y.z } return s }
            var a = [1, 2, 3, 1], c = { rate: 2 }, q = { x: 1, y: { z: 1 } };
            function run(k) { var s = 0; for (var i = 0; i < 200; i++) s += f(a, i & 1 ? c : null) + g(a, i & 1 ? 3 : 'ab') + h(a, q); return s }""")
        // f: 7, or 15 with the rate; g: 12 of the number, 4 of the string; h: 4
        assertEquals(100.0 * (7 + 15) + 100 * (12 + 4) + 200 * 4, ctx.eval("run()").asDouble())
        for (n in arrayOf("f", "g", "h")) {
            assertTrue(code(ctx, n).compiled is T2Code, n)
            assertEquals(0, code(ctx, n).t2Failed?.early ?: 0, n)
            assertEquals(0, code(ctx, n).t2Recompiles, n)
        }
        assertTrue("LoadSlot" in loop(ir(code(ctx, "f"))), ir(code(ctx, "f")))
        // (h's two objects are the same each time round)
        assertFalse("LoadSlot" in loop(ir(code(ctx, "h"))), ir(code(ctx, "h")))
    }

    /** One that fails where the program would not have asked: the code is made again without it, and not counted as a failure of the program's. */
    @Test
    fun askedInItsPlaceAfterwards() = Programs.context(ExecutionMode.ADAPTIVE, 40).use { ctx ->
        ctx.eval("""
            function f(a, p) { var s = 0; for (var i = 0; i < a.length; i++) { if (a[i] > 5) s += p.x * 2; else s += a[i] } return s }
            function run(a, p) { var s = 0; for (var i = 0; i < 200; i++) s += f(a, p); return s }""")
        assertEquals(200.0 * (1 + 2 + 6), ctx.eval("run([1, 2, 9], { x: 3 })").asDouble())
        val cb = code(ctx, "f")
        assertTrue(cb.compiled is T2Code)
        assertFalse("LoadSlot" in loop(ir(cb)), ir(cb))
        // the way that asks is not taken: the argument is anything
        assertEquals(200.0 * 6, ctx.eval("run([1, 2, 3], undefined)").asDouble())
        assertEquals(1, cb.t2Failed!!.early)
        assertEquals(0, cb.t2Recompiles)
        assertTrue(cb.compiled is T2Code)
        assertTrue("LoadSlot" in loop(ir(cb)), ir(cb))
        val made = cb.compiled
        assertEquals(200.0 * (9 + 6), ctx.eval("run([1, 2, 9], { x: 3 }) + run([1, 2, 3], null)").asDouble())
        assertTrue(made === cb.compiled, "settled")
        assertEquals("TypeError", ctx.eval("try { run([1, 9], undefined) } catch (e) { e.name }").asString())
    }

    /**
     * A function that calls what it is given, in the place of its calls: at one of them a callee seen at another is not called,
     * and what it asks of its arguments is not so (one is left out, or no number).
     */
    @Test
    fun ofCalleesOfAnotherCall() = Programs.context(ExecutionMode.ADAPTIVE, 40).use { ctx ->
        ctx.eval("""
            function add(a, b) { return a * b + 1 } function neg(a) { return -a } function inc(a) { return a + 1 }
            function each(l, x, y) { var t = 0; for (var i = 0; i < l.length; i++) t += l[i](x, y); return t }
            var both = [add, neg], one = [neg, inc];
            function p(x) { return each(both, x, 2) } function q(x) { return each(one, x) } function r(x, y) { return each(one, x, y) }
            function run() { var s = 0; for (var i = 0; i < 300; i++) s += p(3) + q(3) + r(3, i & 1 ? 'no' : null); return s }""")
        for (k in 1..6) assertEquals(300.0 * (7 - 3 + 1 + 1), ctx.eval("run()").asDouble())
        for (n in arrayOf("p", "q", "r", "run")) code(ctx, n).let {
            assertTrue(it.compiled is T2Code, n)
            assertTrue((it.t2Failed?.early ?: 0) <= 1, "$n ${it.t2Failed?.early}")
            assertEquals(0, it.t2Recompiles, n)
        }
        assertEquals(0, code(ctx, "q").t2Failed?.early ?: 0)
    }

    /** A function that keeps failing so is compiled a few times, then moves nothing of the kind. */
    @Test
    fun notForEver() = Programs.context(ExecutionMode.ADAPTIVE, 40).use { ctx ->
        val n = 12
        ctx.eval("function f(a, p) { var s = 0; for (var i = 0; i < a.length; i++) switch (a[i]) {" +
            (0 until n).joinToString("") { "case $it: s += p[$it].x$it; break;" }.replace(Regex("p\\[(\\d+)]"), "p.o$1") + "} return s }" +
            "function make(but) { var p = {}; for (var k = 0; k < $n; k++) { p['o' + k] = {}; p['o' + k]['x' + k] = k === but ? 'no' : k } return p }" +
            "function run(a, p) { var s = 0; for (var i = 0; i < 200; i++) s += f(a, p); return s }")
        val all = (0 until n).joinToString(",", "[", "]")
        assertEquals(200.0 * 66, ctx.eval("run($all, make())").asDouble())
        val cb = code(ctx, "f")
        for (k in 0 until n) assertEquals(200.0 * (66 - k), ctx.eval("run($all.filter(x => x !== $k), make($k))").asDouble(), "$k")
        assertTrue((cb.t2Failed?.early ?: 0) <= Failures.MOST_EARLY, "${cb.t2Failed?.early}")
        assertTrue(cb.compiled is T2Code)
        assertFalse(cb.t2Off)
    }

    /** As the interpreter has it, whatever comes: other shapes, getters, prototypes changed in the loop, variables not initialized. */
    @Test
    fun asInterpreted() {
        val source = """
            class A { constructor(r) { this.r = r } hit(o, i) { return this.r * o.x + o.y } }
            class B { constructor(h) { this.h = h } hit(o, i) { return this.h - o.y * lib.scale(o.x) } }
            class C { hit(o, i) { log.push(i); o.y++; if (i === 2) lib.scale = x => x + 1; return o.z ? o.z.w : 0 } }
            var log = [], lib = { scale(x) { return x * 2 } };
            function f(scene, o) { var s = 0; for (var i = 0; i < scene.length; i++) s += scene[i].hit(o, i); return s }
            function g(a, p, q) { var s = 0; for (let v of a) { if (v > 2) s += p.x + q; else if (v < 0) s += p.y.length; else s++ } return s }
            function t(n) { var s = 0; for (var i = 0; i < n; i++) { if (i > 3) s += late; else if (i > n) s += late.x; else s++ } return s; }
            function w(a, k) { var s = 0, e = { n: 0 }; const add = () => { e = { n: e.n + 1, m: 1 } }; for (var i = 0; i < a.length; i++) { if (a[i] === k) add(); else s += e.n } return s }
            var out = [], tests = [
              () => f([new A(1), new B(2), new A(3), new B(4)], { x: 1, y: 2 }),
              () => f([new A(1), new B(2), new C(), new B(4)], { x: 1, y: 2 }),
              () => f([new A(1), new B(2)], { y: 1, x: 'a' }), () => f([new A(1), new A(2)], null), () => f([], null),
              () => f([new B(1), new A(2)], { get x() { log.push('x'); return 3 }, y: 1 }),
              () => { lib = Object.create(lib); return f([new B(1), new A(2)], { x: 1, y: 1 }) },
              () => { B.prototype.hit = A.prototype.hit; return f([new B(1), new A(2)], { x: 1, y: 1 }) },
              () => { B.prototype.hit = function (o) { return o.y }; return f([new B(1), new A(2)], { x: 1, y: 1 }) },
              () => g([1, 3, 5, 0], { x: 1, y: 'ab' }, 2), () => g([1, -1, 0], { x: 1, y: 'ab' }, 2), () => g([1, 1, 0], 5, 2), () => g([1, 1, 0], undefined, 2),
              () => g([1, 3, 0], undefined, 2), () => g([3, -1], { y: [1, 2, 3] }, 'q'), () => g([3, 1], { x: 1 }, 5n),
              () => t(3), () => t(6), () => w([1, 2, 1, 3, 1], 1), () => w([1, 2, 3], 7)];
            for (var round = 0; round < 4; round++) for (var x of tests) for (var k = 0; k < 30; k++) { var r; try { r = x() } catch (e) { r = e.name } if (k % 10 === 9) out.push(String(r)) }
            let late = 5;
            for (var k = 0; k < 60; k++) out.push(t(6));
            out.join() + log.length"""
        val expected = Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() }
        for (threshold in intArrayOf(2, 5, 40)) for (background in booleanArrayOf(false, true)) {
            NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(threshold).backgroundCompilation(background).optimizingTier(true).console(null)
                .build().newContext().use { assertEquals(expected, it.eval(source).asString(), "$threshold $background") }
        }
    }
}
