package dev.mooner.neonjs

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.jit.opt.IrBuilder
import dev.mooner.neonjs.jit.opt.IrPrinter
import dev.mooner.neonjs.jit.opt.T2Code
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Objects made on each way to a place that goes on with one of them (jit.opt.MergedObjects): one made there, or none. */
class MergedObjectsTest {
    private fun ir(ctx: NeonContext, f: String): String {
        val cb: CodeBlock = (ctx.eval(f).raw as JSClosure).code
        assertTrue(cb.compiled is T2Code, f)
        return IrPrinter.print(IrBuilder(cb, ints = true, elems = true).build())
    }
    private fun made(ir: String) = Regex("= NewInstance").findAll(ir).count()

    private val vec = "class V { constructor(x, y) { this.x = x; this.y = y } dot(o) { return this.x * o.x + this.y * o.y } plus(o) { return new V(this.x + o.x, this.y + o.y) } }"

    @Test
    fun noneIsMade() = Programs.context(ExecutionMode.ADAPTIVE, 40).use { ctx ->
        assertEquals("2,7,3,3,4,2,0,0,0,0", ctx.eval("""
            $vec
            class A { normal(p) { return new V(p.x, 1) } } class B { constructor() { this.k = 1 } normal(p) { return new V(0, p.y) } }
            var things = [new A, new B], p = new V(3, 2), light = new V(1, 1);
            function f(c) { return (c ? new V(1, 2) : new V(c, 1)).dot(p) }
            function g(c) { var o = c ? { a: 1, b: 2 } : { a: 3, b: 4 }; return c ? o.a + o.b : o.a }
            function h(i) { var n = things[i].normal(p); return n.dot(light) }
            function s(k) { var o; switch (k) { case 0: o = new V(1, 2); break; case 1: o = new V(3, 4); break; default: o = k > 5 ? new V(5, 6) : new V(7, 8) } o.x += 1; o = o.plus(o); return o.x - o.y }
            function run() { return [f(0), f(1), g(0), g(1), h(0), h(1), s(0), s(1), s(4), s(9)].join() }
            for (var i = 0; i < 300; i++) run();
            run()""").asString())
        for (n in arrayOf("f", "g", "h", "s")) ir(ctx, n).let { assertEquals(0, made(it), "$n\n$it") }
    }

    /** What takes the object has the one made after the ways met; those of two shapes, or that something else has too, are made as they were. */
    @Test
    fun oneIsMade() = Programs.context(ExecutionMode.ADAPTIVE, 40).use { ctx ->
        ctx.eval("""
            $vec
            var kept = [];
            function f(c) { return c ? new V(1, 2) : new V(3, c) }
            function two(c) { return c ? { a: 1 } : { b: 1 } }
            function both(c) { var a = new V(1, 2), o; if (c) { kept[0] = a; o = a } else o = new V(3, 4); return o }
            for (var i = 0; i < 300; i++) { f(i & 1); two(i & 1); both(i & 1) }""")
        assertEquals(1, made(ir(ctx, "f")), ir(ctx, "f"))
        assertEquals(2, made(ir(ctx, "two")), ir(ctx, "two"))
        assertEquals(2, made(ir(ctx, "both")), ir(ctx, "both"))
        assertEquals("3,0;1,2;true", ctx.eval("var x = f(0), y = f(1); x.x + ',' + x.y + ';' + y.x + ',' + y.y + ';' + (both(1) === kept[0])").asString())
    }

    /** One object, whichever variable holds it and wherever it was made: written through one, read through another, made before a loop or in it, taken over by the interpreter. */
    @Test
    fun asInterpreted() {
        val source = """
            $vec
            class W extends V { constructor(x) { super(x, 1); this.z = 2 } }
            var out = [], last;
            var tests = [
              function (n) { var a = new V(0, 0), s = 0; for (var i = 0; i < 6; i++) { var t = i % 3 === n ? a : new V(9, 9); t.x++; s += t.x } return s + ',' + a.x },
              function (n) { var a, s = 0; for (var i = 0; i < 6; i++) { if (i % 2 === 0) a = new V(i, n); var t = i % 3 ? a : new V(9, 9); t.x++; s += t.x * (i + 1) } return s },
              function (n) { var a, b; if (n) { a = b = new V(1, 2) } else { a = b = new V(3, 4) } a.x = 7; return b.x + ',' + (a === b) + ',' + b.y },
              function (n) { var a = new V(1, n), b = new V(2, n), t = n ? a : b; t.y = 5; return a.y + ',' + b.y + ',' + (t === a) },
              function (n) { var o = n ? { x: 1, y: { z: 1 } } : { x: 2, y: { z: n } }; o.y.z++; return JSON.stringify(o) },
              function (n) { var o = n ? new V(1, 2) : new V('a', null); o.x += o.y; return o.x + ',' + (o instanceof V) + ',' + ('y' in o) + ',' + Object.keys(o) },
              function (n) { var o = n ? new W(1) : new V(1, 1); return o.dot(o) + ',' + o.z + ',' + o.constructor.name },
              function (n) { var o = n ? new W(1) : new W(5); return o.dot(o) + ',' + o.z + ',' + o.constructor.name },
              function (n) { var o; try { o = n ? new V(1, 2) : new V(3, 4); if (n) throw o; o.x = 5 } catch (e) { return (e === o) + ',' + e.x } return o.x },
              function (n) { var o; try { o = n ? new V(1, 2) : new V(3, 4); o.x = 6; null.x } catch (e) { return o.x + ',' + o.y } },
              function (n) { var o = n ? new V(1, 2) : new V(3, 4); if (hot > 50) { last = o; hot = 0 } o.x++; return o.x + (last ? last.x : 0) + (last === o) },
              function (n) { var o = n ? new V(1, 2) : new V(3, 4), f = () => o.x++; f(); f(); return o.x },
              function (n) { var o = n > 1 ? new V(n, 1) : n ? new V(1, n) : new V(5, 5), q = n ? o : new V(0, o.x); return q.x * 10 + q.y + (q === o) },
              function (n) { var o = n ? { v: 1, get w() { return this.v } } : { v: 2, get w() { return this.v } }; o.v = 8; return o.w },
              function (n) { var o = n ? { x: 1, x: 2 } : { x: 3, x: 4 }; delete o.x; o.q = 1; return JSON.stringify(o) },
              function (n) { var o = n ? { x: 1, y: 2 } : { x: 3, y: 4 }, { x, ...r } = o; return x + JSON.stringify(r) + JSON.stringify({ ...o, z: 1 }) },
              function (n) { var p = new V(1, 1); for (var i = 0; i < 5; i++) p = i & n ? p.plus(new V(1, 0)) : p.plus(new V(0, 1)); return p.x + ',' + p.y },
              function (n) { for (var i = 0, o = null; i < 4; i++) { var t = i & 1 ? new V(i, 1) : new V(1, i); if (i === 2) o = t; else if (o) o.y += t.x } return o.x + ',' + o.y },
              function* (n) { var o = n ? new V(1, 2) : new V(3, 4); yield o.x; o.x++; yield o.x + o.y }];
            var hot = 0;
            for (var t of tests) for (var i = 0; i < 160; i++) { hot++; var r; try { r = t(i % 3) } catch (e) { r = e.name } if (typeof r === 'object') r = [...r].join('/'); if (i % 40 > 35) out.push(r) }
            V.prototype.dot = function () { return -1 }; Object.defineProperty(Object.prototype, 'y', { set(v) { out.push('set') }, get() { return 'got' }, configurable: true });
            for (var t of tests) for (var i = 0; i < 60; i++) { hot++; var r; try { r = t(i % 3) } catch (e) { r = e.name } if (typeof r === 'object') r = [...r].join('/'); if (i > 55) out.push(r) }
            out.join('|')"""
        val expected = Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() }
        for (threshold in intArrayOf(2, 5, 40)) for (background in booleanArrayOf(false, true)) {
            NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(threshold).backgroundCompilation(background).optimizingTier(true).console(null)
                .build().newContext().use { assertEquals(expected, it.eval(source).asString(), "$threshold $background") }
        }
    }
}
