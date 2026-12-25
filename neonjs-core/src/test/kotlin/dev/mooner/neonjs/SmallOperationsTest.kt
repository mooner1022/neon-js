package dev.mooner.neonjs

import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.opt.IrBuilder
import dev.mooner.neonjs.jit.opt.IrPrinter
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.jit.opt.T2Code
import dev.mooner.neonjs.jit.opt.TextComparison
import dev.mooner.neonjs.runtime.ArrayRoom
import dev.mooner.neonjs.runtime.JSArray
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * What programs do most and the optimizing tier does in place: strings compared, keys looked up in a Map or a Set, elements
 * added to an array (docs/OPTIMIZING_TIER.md, "Small operations").
 */
class SmallOperationsTest {
    private fun ir(ctx: NeonContext, f: String): String = IrPrinter.print(IrBuilder((ctx.eval(f).raw as JSClosure).code, ints = true, elems = true).build())

    private fun loop(ir: String): String {
        val blocks = Regex("(?m)^(?=B\\d+ )").split(ir).filter { it.startsWith("B") }
        val header = blocks.indexOfFirst { " loop" in it.lineSequence().first() }
        val last = Regex(", (B\\d+) loop").find(blocks[header])!!.groupValues[1]
        return blocks.subList(header, blocks.indexOfFirst { it.startsWith("$last ") } + 1).joinToString("")
    }

    /** The result of [src] (a string) in the interpreter, and that it is the same in compiled code, whatever leaves it when. */
    private fun same(src: String): String {
        fun run(mode: ExecutionMode, threshold: Int) = Programs.context(mode, threshold).use { it.eval(src).asString() }
        val expected = run(ExecutionMode.INTERPRETER, 1)
        val (stress, by) = Jit.DEOPT_STRESS to TextComparison.BY_CHARACTER
        try {
            for (s in intArrayOf(0, 3)) for (n in intArrayOf(1, 4)) {
                Jit.DEOPT_STRESS = s
                TextComparison.BY_CHARACTER = n
                assertEquals(expected, run(ExecutionMode.ADAPTIVE, 6), "deoptStress=$s byCharacter=$n")
            }
        } finally {
            Jit.DEOPT_STRESS = stress
            TextComparison.BY_CHARACTER = by
        }
        assertTrue(T2.failureReasons.keys.none { "VerifyError" in it || "Exception" in it }, T2.failureReasons.keys.toString())
        return expected
    }

    @Test
    fun strings() {
        val out = same("""
            var parts = ['', 'a', 'b', '+', 'ab', 'ba', 'abc', 'abd', 'xbc', 'abcd', 'abce', 'abcde', 'abcdf', 'xbcde', 'abxde', 'constructor', 'constructos', '\u00e9', '\uac00', '\ud83d\ude00'];
            // (each once as another string of the same characters, once as a rope, once as it is)
            var values = [undefined, null, 0, 1, true, {}, Symbol.iterator, 1n, new String('a')];
            for (var p of parts) { values.push(p, p.split('').join('')); if (p.length > 1) { var r = p[0]; for (var i = 1; i < p.length; i++) r += p[i]; values.push(r) } }
            function f(v) {
                return (v === '') + ',' + (v === 'a') + (v !== '+') + (v === 'ab') + (v === 'abc') + (v !== 'abcd') + (v === 'abcde') + (v === 'constructor') + (v === '\u00e9') + (v === '\uac00') + (v === '\ud83d\ude00') + ('b' === v)
            }
            function g(v) { switch (v) { case 'a': return 1; case 'b': return 2; case 'ab': return 3; case 'abcd': return 4; case 'abcde': return 5; case 'constructor': return 6; case '\uac00': return 7; case '': return 8 } return 0 }
            function h(a, b) { return (a === b) + (a !== b ? 2 : 0) }
            var out = [];
            for (var k = 0; k < 8; k++) { out = []; for (var v of values) out.push(f(v), g(v)); for (var v of values) { var n = 0; for (var w of values) n = n * 3 + h(v, w) | 0; out.push(n) } }
            out.join(';')""")
        assertTrue("true" in out)
    }

    @Test
    fun keys() {
        val out = same("""
            var o = {}, y = Symbol('s'), fn = function () {};
            var keys = [0, -0, 1, 7, -3, 1.5, NaN, 2147483647, 2147483648, -2147483648, 1e300, Infinity, '0', '1', '', 'a', 'ab', 'a' + 'b', 'Aa', 'BB', 'AaAa', 'BBBB', 'AaBB', o, fn, [], y, null, undefined, true, false, 5n, 2n ** 70n, new String('a')];
            function put(m, s, k, v) { m.set(k, v); s.add(k); return m.size + s.size }
            function get(m, s, k) { var v = m.get(k); return (v === undefined ? 'none' : v) + ':' + m.has(k) + s.has(k) }
            function ints(m, s, n) { var r = 0; for (var i = -2; i < n; i++) { m.set(i, i * 2); s.add(i); if (s.has(i + 1)) r++; r += m.get(i) + (m.get(i + 5) || 0) + (m.get(i + 9) ?? 1); if (m.has(i / 2)) r += 0.5 } return r }
            function chain(m, x) { return m.set(x, 1).set(x + 1, 2).size }
            var out = [];
            for (var k = 0; k < 12; k++) {
                out = [];
                var m = new Map(), s = new Set();
                for (var i = 0; i < keys.length; i++) if (i % 3 != 1) out.push(put(m, s, keys[i], i));
                for (var i = 0; i < keys.length; i++) out.push(get(m, s, keys[i]));
                out.push(ints(new Map(), new Set(), 40), chain(new Map(), k & 1 ? 1 : 'x'), Object.is([...m.keys()][0], 0), Object.is([...s][0], 0));
                m.delete(0); s.delete('a'); out.push(get(m, s, 0), get(m, s, 'a'), [...m.values()].join());
            }
            // the methods of one on the other, on neither, and replaced
            for (var bad of [[new Set(), new Set()], [new Map(), new Map()], [{}, new Set()], [new WeakMap(), new Set()]]) try { out.push(get(bad[0], bad[1], 1)) } catch (e) { out.push(e.name) }
            var had = Map.prototype.get; Map.prototype.get = function (k) { return 'mine' }; out.push(get(new Map(), new Set(), 1)); Map.prototype.get = had; out.push(get(new Map([[1, 2]]), new Set(), 1));
            class M extends Map { has(k) { return !super.has(k) } } out.push(get(new M(), new Set(), 1));
            out.join(';')""")
        assertTrue("TypeError" in out)
    }

    /** Keys that all hash alike: the table goes by another hash from then on, for every kind of key. */
    @Test
    fun keysOfOneHash() {
        same("""
            function all(n) { var a = ['']; for (var i = 0; i < n; i++) a = a.flatMap(s => [s + 'Aa', s + 'BB']); return a }
            var names = all(7);
            function fill(m, s) { var n = 0; for (var i = 0; i < names.length; i++) { m.set(names[i], i); s.add(names[i]); m.set(i, -i); s.add(i + 0.5); if (s.has(names[i >> 1])) n++; n += m.get(names[i]) + m.get(i) } return n }
            function look(m, s) { var n = 0; for (var i = 0; i < 200; i++) { if (m.has(i)) n++; if (s.has(i + 0.5)) n += 2; if (m.has(-0)) n++; if (s.has('Aa' + i)) n += 100 } return n }
            var out = []; for (var k = 0; k < 6; k++) { var m = new Map([[0, 1]]), s = new Set([NaN, o = {}]); out.push(fill(m, s), look(m, s), s.has(NaN), s.has(o), s.has({}), m.size, s.size) }
            var o; out.join()""")
    }

    @Test
    fun elementsAfterTheLast() {
        val out = same("""
            function fill(a, n, v, from) { for (var i = from; i < n; i++) a[i] = v; return a }
            function nums(a, n) { for (var i = a.length; i < n; i++) a[i] = i + 0.5; return a }
            function grow(a, v) { a[a.length] = v; return a.length }
            function mixed(n) { var a = []; for (var i = 0; i < n; i++) a[i] = i % 7 == 3 ? 's' + i : i % 11 == 10 ? -0 : i; return a }
            function heap(a, x) { var i = a.length; a[i] = x; while (i > 0) { var p = (i - 1) >> 1; if (a[p] <= a[i]) break; var t = a[p]; a[p] = a[i]; a[i] = t; i = p } return a }
            function strict(a, i, v) { 'use strict'; a[i] = v; return a.length }
            function show(a) { return Object.keys(a).length + '/' + a.length + ':' + Array.prototype.map.call(a, x => Object.is(x, -0) ? '-0' : typeof x === 'object' && x ? 'o' : String(x)).join() }
            var out = [], hits = 0;
            for (var k = 0; k < 10; k++) {
                out = [];
                out.push(show(fill([], 9, 1, 0)), show(fill([], 20, 'x', 0)), show(fill(new Array(12), 12, 2.5, 0)), show(fill(new Array(3), 9, null, 0)), show(fill([1, 2, 3], 6, {}, 1)), show(nums([1], 12)), show(nums(['a'], 12)), show(nums([,1], 12)), show(mixed(30)));
                var h = []; for (var i = 0; i < 20; i++) heap(h, (i * 7) % 13); out.push(show(h));
                var g = []; for (var i = 0; i < 20; i++) grow(g, i % 5 ? i : k > 5 && i == 10 ? 'q' : 0.5); out.push(show(g));
                var s = []; for (var i = 0; i < 6; i++) strict(s, i, i); out.push(show(s));
            }
            // where it is not what it was: past the next, before the first, no index, and arrays that take none
            var odd = [[[1, 2], 5, 1], [[1, 2], -1, 1], [[1, 2], 0.5, 1], [[1, 2], 'x', 1], [[1, 2], '2', 1], [[1, 2], 4294967295, 1], [[1, , 3], 1, 9], [Object.freeze([1]), 1, 2], [Object.preventExtensions([1]), 1, 2], [Object.defineProperty([1], 'length', { writable: false }), 1, 2],
                [{ length: 1 }, 1, 2], [new Uint8Array(2), 2, 7], [new Uint8Array(3), 1, 300], ['ab', 2, 'c'], [null, 0, 1], [new Proxy([], { set(t, k, v) { hits++; t[k] = v; return true } }), 0, 4], [Object.setPrototypeOf([1], { set 1(v) { hits += v } }), 1, 5], [Object.setPrototypeOf([1], [7, 8, 9]), 1, 5]];
            for (var t of odd) { for (var i = 0; i < 20; i++) strict([], 0, i); try { out.push(strict(t[0], t[1], t[2]), show(t[0])) } catch (e) { out.push(e.name) } }
            Object.defineProperty(Array.prototype, 4, { set(v) { hits += 100 }, configurable: true }); out.push(show(fill([], 8, 1, 0)), show(mixed(9)), show(nums([], 7))); delete Array.prototype[4]; out.push(show(fill([], 8, 1, 0)));
            out.push(hits); out.join(';')""")
        assertTrue(out.endsWith(";" + out.substringAfterLast(';')) && out.substringAfterLast(';').toInt() >= 300, out)
    }

    /** Array.prototype itself given elements in the loop: others then have them too, where theirs are missing. */
    @Test
    fun elementsOfThePrototype() {
        val out = same("""
            function a(p, a, n) { var c = 0; for (var i = 0; i < n; i++) { p[i] = i; if (a[i] === undefined) c++ } return c }
            function b(p, a, n) { var c = 0; for (var i = 0; i < n; i++) { p.push(i); if (a[i] === undefined) c++ } return c }
            function c(p, a, n) { var c = 0; for (var i = 0; i < n; i++) { p[p.length] = i; if (a[2] === undefined) c++; if (2 in a) c += 10 } return c }
            function d(p, a, n) { var r = []; for (var i = 0; i < n; i++) { p[i] = i + 0.5; r[i] = i; r.push(i); a[i + 1] = 7 } return r.length + ':' + a.length + ':' + r.join() }
            function e(p, a, n) { var c = 0, h = [1, , 3]; for (var i = 0; i < n; i++) { p[i] = i + 5; if (h[1] === undefined) c++; else c += h[1] * 10 } return c }
            var out = [];
            for (var f of [a, b, c, d, e]) {
                for (var k = 0; k < 60; k++) f([], [], 6);
                for (var t = 0; t < 2; t++) { out.push(f(Array.prototype, [, ,], 6)); Array.prototype.length = 0; out.push(f([], [], 6)) }
            }
            out.join(';')""")
        assertTrue(out.startsWith("0;6;0;6;0;6;0;6;"), out)
    }

    /** What is a number or undefined, once the program asked: a number after that, or the interpreter's. */
    @Test
    fun numbersOrNothing() {
        same("""
            var m = new Map([[0, 5], [1, 0], [2, NaN], [3, -0], [4, 2.5]]), a = [1, , 3], o = { x: 1 };
            function f(m, k) { return (m.get(k) || 0) + 1 }
            function g(m, k) { return (m.get(k) ?? 7) * 2 }
            function h(m, k) { var v = m.get(k); return v === undefined ? 1 : v + 1 }
            function i(m, k) { var v = m.get(k); if (v) return v - 1; return 1 / v }
            function j(m, n) { var s = 0; for (var k = 0; k < n; k++) { var v = m.get(k); if (v !== undefined) s += v } return s }
            function l(m, n) { var b = -1; for (var k = 0; k < n; k++) { var v = m.get(k); if (v != null && v > b) b = v } return b }
            var out = [];
            function all(m) { for (var k = 0; k < 7; k++) out.push(f(m, k), g(m, k), h(m, k), i(m, k)); out.push(j(m, 7), l(m, 7)) }
            for (var r = 0; r < 20; r++) { out = []; all(m) }
            var ms = [new Map([[0, 'a'], [1, null], [2, '3']]), new Map([[0, { valueOf() { return 4 } }], [1, true]]), new Map([[0, 1n]]), new Map([[2, 2147483647], [3, 1e10]])];
            for (var x of ms) for (var r = 0; r < 3; r++) try { all(x) } catch (e) { out.push(e.name) }
            out.push(1); all(m); out.map(v => Object.is(v, -0) ? '-0' : typeof v + v).join()""")
    }

    /** The method and that it is the builtin are asked before the loop; what it is of, too. */
    @Test
    fun askedOnce() = Programs.context(ExecutionMode.ADAPTIVE, 1 shl 30).use { ctx ->
        ctx.eval("""
            var s = new Set([1, 5]), m = new Map([[1, 2], ['a', 1]]), ks = ['a', 'b'], all = [1, 2, 3, 4];
            function has(n) { var c = 0; for (var i = 0; i < n; i++) if (s.has(i)) c++; return c }
            function get(n) { var c = 0; for (var i = 0; i < n; i++) { var v = m.get(i); if (v !== undefined) c += v } return c }
            function some(n) { var r = []; for (var i = 0; i < n; i++) if (all[i & 3] & 1) r.push(i); return r.length }
            function next(n) { var r = []; for (var i = 0; i < n; i++) r[i] = i + 0.5; return r.length }
            for (var k = 0; k < 40; k++) { has(20); get(20); some(20); next(20) }""")
        for (f in listOf("has", "get")) {
            val loop = loop(ir(ctx, f))
            assertTrue(Regex("Direct $f").containsMatchIn(loop), loop)
            assertFalse(Regex("LoadSlot|CheckIntrinsic|CheckClass").containsMatchIn(loop), loop)
        }
        assertFalse(Regex("LoadSlot|CheckIntrinsic|CheckClass|Appendable").containsMatchIn(loop(ir(ctx, "some"))), ir(ctx, "some"))
        val next = loop(ir(ctx, "next"))
        assertTrue("ElemNext" in next && "Appendable" !in next && "PUT_ELEM" !in next, next)
    }

    /** A store that is no longer to the next element leaves once, and is made as any other from then on. */
    @Test
    fun leavesOnce() = Programs.context(ExecutionMode.ADAPTIVE, 20).use { ctx ->
        ctx.eval("function f(a, i) { a[i] = i; return a.length } for (var k = 0; k < 200; k++) { var a = []; for (var i = 0; i < 4; i++) f(a, i) }")
        val code = (ctx.eval("f").raw as JSClosure).code
        assertTrue(code.compiled is T2Code)
        assertEquals(41.0, ctx.eval("var r = 0; for (var k = 0; k < 200; k++) r = f([1], 40); r").asDouble())
        assertTrue(code.compiled is T2Code)
        assertTrue(code.t2Recompiles <= 1, "${code.t2Recompiles}")
    }

    /** The room arrays of one place start with: what those before them came to need. */
    @Test
    fun room() {
        fun JSArray.has() = nums?.size ?: elems.size
        fun made(r: ArrayRoom, n: Int, number: Boolean = true) = JSArray(null).also { a -> for (i in 0 until n) if (number) a.pushNumber(i + 0.5, r) else a.pushInit("x", r) }
        for (number in listOf(true, false)) {
            val r = ArrayRoom()
            for (k in 0 until 8) assertEquals(32, made(r, 25, number).has())
            // (without a move: the room for 25 at once)
            for (k in 0 until 64) assertEquals(32, made(r, 1, number).has(), "$k")
            // watched again, and small
            for (k in 0 until 200) assertEquals(8, made(r, 1, number).has(), "$k")
            // one large of eight is no reason
            for (k in 0 until 400) made(r, if (k % 8 == 0) 100 else 2, number).let { assertTrue(it.has() <= if (k % 8 == 0) 146 else 8, "$k ${it.has()}") }
        }
        val large = ArrayRoom()
        for (k in 0 until 8) made(large, 3000)
        assertTrue(made(large, 1).has() in 1024..2000)
        assertNull(JSArray(null).nums)
    }
}
