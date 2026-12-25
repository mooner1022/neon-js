package dev.mooner.neonjs

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.compiler.Op
import dev.mooner.neonjs.jit.opt.Failures
import dev.mooner.neonjs.jit.opt.IrBuilder
import dev.mooner.neonjs.jit.opt.IrPrinter
import dev.mooner.neonjs.jit.opt.T2Code
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * What the optimizing tier speculated on and the program changed for good after (jit.opt.Grounds): a method added to a
 * prototype, a static property to a class, a global variable declared. The code is made again on what the caches hold then.
 */
class MovedGroundsTest {
    private fun code(ctx: NeonContext, f: String): CodeBlock = (ctx.eval(f).raw as JSClosure).code
    private fun ir(cb: CodeBlock): String = IrPrinter.print(IrBuilder(cb, ints = true, elems = true).build())

    private val vec = """
        class Vec { constructor(x, y) { this.x = x; this.y = y } sub(o) { return new Vec(this.x - o.x, this.y - o.y) } dot(o) { return this.x * o.x + this.y * o.y } }
        var a = new Vec(5, 7), b = new Vec(1, 2);
        function f(o) { return a.sub(o).dot(o) }
        function run() { var s = 0; for (var i = 0; i < 300; i++) s += f(b); return s }
        run()"""

    /** After each change the code comes to be what it was before: no object made, no call. */
    @Test
    fun madeAgainOnWhatThereIsNow() {
        for (change in arrayOf("Vec.prototype.more = function () { return 1 }", "Object.prototype.more = 1", "Vec.more = 1",
            "Object.prototype.more = 1; delete Object.prototype.more", "Vec.prototype.dot = Vec.prototype.dot; Object.freeze(Object.prototype)")) Programs.context(ExecutionMode.ADAPTIVE, 40).use { ctx ->
            assertEquals(4200.0, ctx.eval(vec).asDouble())
            val cb = code(ctx, "f")
            val before = cb.compiled
            assertTrue(before is T2Code, change)
            val ir = ir(cb)
            assertFalse("PUT_PROP" in ir || "NewThis" in ir || Regex("\\bCALL\\b") in ir, ir)
            ctx.eval(change)
            assertEquals(4200.0, ctx.eval("run()").asDouble(), change)
            assertEquals(4200.0, ctx.eval("run()").asDouble(), change)
            assertTrue(cb.compiled is T2Code, change)
            val again = ir(cb)
            assertFalse("PUT_PROP" in again || "NewThis" in again || Regex("\\bCALL\\b") in again, "$change\n$again")
            assertEquals(0, cb.t2Recompiles, change)
            assertFalse(cb.t2Off, change)
        }
    }

    /**
     * One exit says nothing yet: a function compiled between it and the instruction interpreted, which gives the cache what is
     * new, has the speculation all the same (else it would never have it). Two do, until there is something else.
     */
    @Test
    fun compiledInBetween() = Programs.context(ExecutionMode.ADAPTIVE, 1 shl 30).use { ctx ->
        ctx.eval(vec)
        val make = code(ctx, "Vec")
        val sub = code(ctx, "Vec.prototype.sub")
        val put = generateSequence(0) { it + Op.length(make.code, it) }.first { make.code[it] == Op.PUT_PROP }
        val grounds = IrBuilder(sub, ints = true, elems = true).build().grounds[make]!![put]!!
        assertFalse("PUT_PROP" in ir(sub), ir(sub))
        make.failures().add(put, grounds)
        assertFalse("PUT_PROP" in ir(sub), ir(sub))
        make.failures().add(put, grounds)
        assertTrue("PUT_PROP" in ir(sub), ir(sub))
        ctx.eval("Vec.prototype.more = 1; run()")
        assertFalse("PUT_PROP" in ir(sub), ir(sub))
        // (what does not depend on a cache stays failed)
        make.failures().add(put, null)
        ctx.eval("Vec.prototype.again = 1; run()")
        assertTrue("PUT_PROP" in ir(sub), ir(sub))
    }

    /** What changes the result of what was compiled: seen at once, before and after the code is made again. */
    @Test
    fun changesAreSeen() {
        val source = """
            class P { constructor(x) { this.x = x } get() { return this.x } }
            class Q extends P { constructor(x) { super(x); this.y = 1 } }
            var out = [], g = 1;
            function f(i) { var q = new Q(i); return q.get() + (q.z === undefined ? 0 : q.z) + q.y + g }
            function h(s) { return s.length + (s.twice ? s.twice() : 0) + s.charCodeAt(0) }
            function run() { var s = 0; for (var i = 0; i < 200; i++) s += f(i) + h('ab'); out.push(s) }
            run(); run();
            var changes = [
              () => { Q.prototype.other = 1 }, () => { P.prototype.other = 1 }, () => { Object.prototype.z = 3 }, () => { P.prototype.z = 4 },
              () => { Q.prototype.get = function () { return 1000 } }, () => { delete Q.prototype.get }, () => { Q.stat = 1 },
              () => { String.prototype.twice = function () { return this.length * 2 } }, () => { String.prototype.charCodeAt = function () { return 5 } },
              () => { (0, eval)('var later = 1') }, () => { (0, eval)('g = 7; var later2 = g') },
              () => { Object.defineProperty(P.prototype, 'x', { set(v) { this.hidden = v }, get() { return this.hidden * 2 }, configurable: true }) },
              () => { delete P.prototype.x }, () => { Object.defineProperty(Object.prototype, 'y', { value: 1, writable: false, configurable: true }) },
              () => { delete Object.prototype.y }, () => { Object.setPrototypeOf(Q.prototype, { get() { return 9 } }) }, () => { Object.setPrototypeOf(Q.prototype, P.prototype) },
              () => { Q.prototype = 3 }, () => { delete Object.prototype.z; delete P.prototype.z }];
            for (var c of changes) { try { c() } catch (e) { out.push(e.name) } for (var k = 0; k < 3; k++) try { run() } catch (e) { out.push(e.name) } }
            out.join()"""
        val expected = Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() }
        for (threshold in intArrayOf(5, 40, 150)) for (background in booleanArrayOf(false, true)) {
            NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(threshold).backgroundCompilation(background).optimizingTier(true).console(null)
                .build().newContext().use { assertEquals(expected, it.eval(source).asString(), "$threshold $background") }
        }
    }

    /** A program that never stops changing a prototype is followed some times, then runs code that does not mind; the tier is not given up. */
    @Test
    fun notFollowedForEver() = Programs.context(ExecutionMode.ADAPTIVE, 40).use { ctx ->
        ctx.eval(vec)
        val cb = code(ctx, "f")
        for (k in 1..60) assertEquals(4200.0, ctx.eval("Vec.prototype.p$k = $k; Object.prototype.q$k = $k; run()").asDouble())
        assertTrue(cb.t2Failed!!.moved in 1..Failures.MOST_MOVED, "${cb.t2Failed!!.moved}")
        val made = cb.compiled
        for (k in 61..90) assertEquals(4200.0, ctx.eval("Vec.prototype.p$k = $k; run()").asDouble())
        assertSame(made, cb.compiled, "settled")
    }

    /** The object itself gets a property more: its new shape is the one, unless the old one comes too. */
    @Test
    fun theReceiverMovesOn() {
        val source = "var util = { add(x, y) { return x + y } }, other = { k: 1, add(x, y) { return x - y } }; class St { static twice(x) { return x * 2 } } " +
            "function f(u, x) { return u.add(x, 1) + St.twice(x) + Math.abs(x) } function run(u) { var s = 0; for (var i = 0; i < 300; i++) s += f(u, 1); return s } run(util)"
        for (change in arrayOf("util.more = 1", "St.more = 1", "Math.more = 1", "util.more = 1; St.more = 1; Math.more = 1")) Programs.context(ExecutionMode.ADAPTIVE, 40).use { ctx ->
            assertEquals(1500.0, ctx.eval(source).asDouble())
            val cb = code(ctx, "f")
            assertFalse("LoadSlots" in ir(cb), ir(cb))
            ctx.eval(change)
            assertEquals(1500.0, ctx.eval("run(util); run(util)").asDouble(), change)
            // (of several at once, those behind the first are read as of two shapes: no exit said that there is one again)
            assertFalse("LoadSlots" in ir(cb) && ';' !in change || "GET_PROP" in ir(cb), "$change\n${ir(cb)}")
            assertEquals(0, cb.t2Recompiles, change)
            // both, in turn: each looked for
            assertEquals(900.0, ctx.eval("run(other); var s = 0; for (var k = 0; k < 20; k++) s = run(k % 2 ? other : util) ; s").asDouble(), change)
            assertTrue("LoadSlots" in ir(cb), "$change\n${ir(cb)}")
            assertTrue(cb.compiled is T2Code, change)
        }
    }

    /** Globals declared one after another, as scripts do that a context runs in turn. */
    @Test
    fun globalsDeclared() = Programs.context(ExecutionMode.ADAPTIVE, 40).use { ctx ->
        ctx.eval("var n = 2, m = 3; function two() { return n } function f(x) { return n * x + m + two() + Math.abs(-x) } function run() { var s = 0; for (var i = 0; i < 300; i++) s += f(1); return s } run()")
        val cb = code(ctx, "f")
        for (k in 1..4) assertEquals(2400.0, ctx.eval("var v$k = $k; run(); run()").asDouble())
        assertTrue(cb.compiled is T2Code)
        assertFalse("LOAD_GLOBAL" in ir(cb), ir(cb))
        for (k in 5..60) assertEquals(2400.0, ctx.eval("var v$k = $k; run()").asDouble())
        assertFalse(cb.t2Off)
        assertTrue(cb.compiled is T2Code)
    }

    /** Two contexts of an engine that run one script in turn: each has shapes of its own, and the code is not made for the one and the other for ever. */
    @Test
    fun contextsInTurn() {
        val engine = NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(40).backgroundCompilation(false).optimizingTier(true).console(null).build()
        engine.newContext().use { a ->
            engine.newContext().use { b ->
                val script = engine.compile(vec)
                a.eval(script)
                b.eval(script)
                val cb = code(a, "f")
                assertSame(cb, code(b, "f"))
                for (k in 1..20) for (c in arrayOf(a, b)) assertEquals(4200.0, c.eval("run()").asDouble())
                val made = cb.compiled
                assertTrue((cb.t2Failed?.moved ?: 0) < Failures.MOST_MOVED, "${cb.t2Failed?.moved}")
                for (k in 1..20) for (c in arrayOf(a, b)) assertEquals(4200.0, c.eval("run()").asDouble())
                assertSame(made, cb.compiled, "settled")
            }
        }
    }

    /** The first loop over an array changes no shape that compiled code relies on. */
    @Test
    fun theFirstLoopOverAnArray() = Programs.context(ExecutionMode.ADAPTIVE, 40).use { ctx ->
        ctx.eval(vec)
        val made = code(ctx, "f").compiled
        val shape = ctx.realm.objectPrototype.shape
        ctx.eval("for (let x of [1, 2]) ; [3].map(x => x); [...[1]].concat([2]).slice()")
        assertSame(shape, ctx.realm.objectPrototype.shape)
        assertEquals(4200.0, ctx.eval("run()").asDouble())
        assertSame(made, code(ctx, "f").compiled)
    }
}
