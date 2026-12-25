package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Calls through Function.prototype.call and apply, with arguments spread, and in tail position, made in place (IrBuilder.called). */
class CallsThroughTest {
    @Test
    fun asTheInterpreter() = Programs.assertAsTheInterpreter("calls-through.js", 65)

    private fun inPlace(ir: String) = assertFalse("CALL" in ir || "ARRAY_SPREAD" in ir, ir)

    @Test
    fun call() = inPlace(Programs.ir("function add(a, b) { return a + b } function f(n) { var s = 0; for (var i = 0; i < n; i++) s += add.call(null, i, 1); return s }", "f", "f(9)"))

    @Test
    fun apply() = inPlace(Programs.ir("function add(a, b) { return a + b } function f(a) { return add.apply(null, a) }", "f", "f([1, 2])"))

    /** The array the arguments are spread into is only what an exit would hold. */
    @Test
    fun spread() {
        val ir = Programs.ir("function add(a, b) { return a + b } function f(a) { return add(1, ...a) }", "f", "f([2])")
        inPlace(ir)
        assertTrue(ir.lines().filter { "ArrayLiteral" in it }.all { "virtual" in it }, ir)
    }

    private val add = "function add(a, b) { return b === undefined ? a : a + b }"

    /** A list of another number of elements each time: as many are read as the function takes, undefined past the last. */
    @Test
    fun listsOfAnyLength() {
        for (call in arrayOf("add.apply(null, l)", "add(...l)", "add(1, ...l)")) {
            val ir = Programs.ir("$add function f(l) { return $call }", "f", "f([1, 2]); f([3]); f([])")
            inPlace(ir)
            assertTrue("ArrayOf" in ir && "ArrayItem" in ir, ir)
            assertFalse("CallList" in ir, ir)
        }
    }

    /** One that may read them all is called with the list, and so are several of which one may. */
    @Test
    fun listsOfFunctionsThatReadThemAll() {
        val src = "function all() { return arguments.length } $add"
        for (warm in arrayOf("f(all, [1, 2]); f(all, [3])", "f(w % 2 ? all : add, [1, 2]); f(w % 2 ? all : add, [3])")) {
            for (call in arrayOf("g.apply(null, l)", "g(...l)", "g(1, 2, ...l)")) {
                val ir = Programs.ir("$src function f(g, l) { return $call }", "f", warm)
                inPlace(ir)
                assertTrue("CallList" in ir, ir)
            }
            // (more values than are passed beside the list)
            assertTrue("CALL_SPREAD" in Programs.ir("$src function f(g, l) { return g(1, 2, 3, ...l) }", "f", warm))
        }
    }

    /** What is no array was seen there: read as `apply` reads it. */
    @Test
    fun listsThatAreNoArrays() {
        val ir = Programs.ir("$add function f(l) { return add.apply(null, l) }", "f", "f([1, 2]); f({ length: 1, 0: 2 })")
        assertTrue("CALL" in ir && "ArrayOf" !in ir, ir)
    }

    /** The arguments of a wrapper built in place are no array. */
    @Test
    fun wrappers() {
        for (w in arrayOf("function (...a) { return add.apply(this, a) }", "(...a) => add(...a)", "(x, ...a) => add(x, ...a)")) {
            val ir = Programs.ir("$add var g = $w; function f(k) { return g(k) + g(k, 2) + g(k, 2, 3) }", "f", "f(1)")
            inPlace(ir)
            assertTrue(ir.lines().filter { "ArrayLiteral" in it || "NEW_ARRAY" in it }.all { "virtual" in it }, ir)
        }
    }

    /** Lists of every length and kind given to functions of every kind, by `apply` and spread; Node.js 24's results. */
    @Test
    fun listsAsNode() {
        val source = javaClass.getResource("/lists.js")!!.readText()
        val expected = javaClass.getResource("/lists.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() })
        Programs.assertAsTheInterpreter("lists.js", 540, 6, 110)
    }

    /** A builtin through `call` is the builtin in place. */
    @Test
    fun builtin() = assertTrue("Math" in Programs.ir("function f(a, b) { return Math.max.call(null, a, b) }", "f", "f(1, 2)"))

    /** Strict code's `return g()` in a body built in place is a call built in place, and so is the function's own. */
    @Test
    fun tailCall() {
        inPlace(Programs.ir("'use strict'; var o = { a: 1, h(k) { return this.a + k }, m(k) { return this.h(k) } }; function f(k) { var r = o.m(k); return r }", "f", "f(1)"))
        inPlace(Programs.ir("'use strict'; function g(k) { return k + 1 } function f(k) { return g(k) }", "f", "f(1)"))
    }

    /** One of a function that makes tail calls itself takes the frame's place: these would nest without end. */
    @Test
    fun tailCallStays() {
        val ir = Programs.ir("'use strict'; function g(k) { return k > 0 ? f(k - 1) : 0 } function f(k) { return k > 0 ? g(k - 1) : 1 }", "f", "f(3)")
        assertTrue("TAIL_CALL" in ir, ir)
    }

    /** Tail calls without end, in every tier, and what a trace of the stack shows in one of them. */
    @Test
    fun framesReplaced() {
        val js = """(function () { 'use strict'; var out = [];
            function even(n) { return n === 0 ? true : odd(n - 1) } function odd(n) { return n === 0 ? false : even(n - 1) }
            function down(n, k) { return n === 0 ? k : down(n - 1, k + 1) }
            function either(n, f, g) { return n === 0 ? 'end' : f(n - 1, g, f) } function other(n, f, g) { return n === 0 ? 'other' : f(n - 1, g, f) }
            class A { x(n) { return n === 0 ? 'x' : this.y(n - 1) } y(n) { return n === 0 ? 'y' : n % 2 ? this.x(n - 1) : this.z(n) } z(n) { return this.x(n - 1) } }
            for (var i = 0; i < 5; i++) out.push(even(2e5), down(2e5, 0), either(2e5, either, other), new A().x(2e5));
            var t; function leaf() { t = new Error('t').stack.replace(/\([^)]*\)/g, ''); return 1 }
            class T { a(k) { return leaf(k) } b(k) { return this.a(k) } c(k) { return this.b(k) + 1 } d(k) { return [1].map(x => this.c(x)) }
                e(k) { return this.d(k) } f(k) { return leaf.call(this, k) } g() { return Reflect.apply(this.c, this, []) } }
            var o = new T(), seen = {};
            for (const m of ['a', 'b', 'c', 'd', 'e', 'f', 'g']) for (let i = 0; i < 300; i++) { const r = o[m](i); seen[m + t] = 1 }
            return out.join() + Object.keys(seen).join('\n') })()"""
        fun run(mode: ExecutionMode, threshold: Int, t2: Boolean = true) = Programs.context(mode, threshold, t2).use { it.eval(js).asString() }
        val want = run(ExecutionMode.INTERPRETER, 1)
        assertEquals(7, Regex("Error: t").findAll(want).count(), want)
        assertEquals(want, run(ExecutionMode.COMPILED, 1), "compiled")
        for (threshold in intArrayOf(1, 20, 200)) {
            assertEquals(want, run(ExecutionMode.ADAPTIVE, threshold), "T2 at $threshold")
            assertEquals(want, run(ExecutionMode.ADAPTIVE, threshold, false), "T1 at $threshold")
        }
    }

    /** A call with arguments spread that a body in place makes: its error names the callee, its trace the lines there. */
    @Test
    fun positions() {
        val js = """(function () { function thrower(a) { if (a === 'throw') throw new Error('t'); return a } var target = thrower;
            class Base { constructor(a) { if (a === 'throw') throw new Error('b'); this.a = a } }
            class Mid extends Base { constructor(...r) {
                super(...r); this.m = 1 } }
            class One extends Base { constructor(a) {
                super(a); this.m = 1 } }
            function spreadCall(list) { var pad = 1;
                return target(...list) }
            function spreadNew(list) { var pad = 1, more = 2;
                return new Mid(...list) }
            function outer(l) { var k = 0;
                k = spreadCall(l); k += spreadNew(l).a;
                k += new One(l[0]).a; return k }
            function made(l) {
                return spreadNew(l).a + new One(l[0]).a }
            function lines(f, l) { try { f(l); return 'none' } catch (e) { return e.message + e.stack.split('\n').slice(1, 6).join().replace(/\([^)]*?(:\d+):\d+\)/g, '$1') } }
            var lists = [[1], [1, 2], [], [1, 2, 3]], out = [];
            for (var i = 0; i < 400; i++) { outer(lists[VARY]); made(lists[VARY]) }
            for (var i = 0; i < 3; i++) { out.push(lines(outer, ['throw']), lines(made, ['throw'])); target = {}; out.push(lines(outer, [1])); target = thrower }
            return out.join(';') })()"""
        for (vary in arrayOf("i & 3", "0")) {
            fun run(mode: ExecutionMode, t2: Boolean = true) = Programs.context(mode, 100, t2).use { it.eval(js.replace("VARY", vary)).asString() }
            val want = run(ExecutionMode.INTERPRETER)
            assertTrue("target is not a function" in want && "spreadCall :8" in want, want)
            assertEquals(want, run(ExecutionMode.ADAPTIVE), "T2")
            assertEquals(want, run(ExecutionMode.ADAPTIVE, false), "T1")
        }
    }
}
