package dev.mooner.neonjs

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.jit.CodeDefiners
import dev.mooner.neonjs.jit.CompiledCode
import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.JvmCompiler
import dev.mooner.neonjs.jit.opt.IrBuilder
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.vm.Frame
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * The optimizing tier's code (jit/opt, T2) for functions of every shape it compiles: installed over the baseline, it
 * must give what the interpreter gives, errors and stack traces included.
 */
class T2Test {
    private fun interpreted(src: String, expr: String): String =
        NeonEngine.builder().executionMode(ExecutionMode.INTERPRETER).console(null).build().newContext().use { it.eval(src); it.eval(expr).asString() }

    /** Runs [expr] after [src] with [names] compiled by T2 (each must compile), counting their activations. */
    private fun withT2(src: String, names: List<String>, expr: String): Pair<String, Int> {
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.eval(src)
                var runs = 0
                for (n in names) {
                    val cb: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                    val base = cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                    val t2 = T2.compile(cb, CodeDefiners.default) ?: fail("$n not compiled by T2: ${T2.failureReasons.keys}")
                    assertNotSame(base, t2)
                    Jit.install(cb, object : CompiledCode {
                        override fun run(f: dev.mooner.neonjs.vm.VmFrame): Any? {
                            runs++
                            return t2.run(f)
                        }
                    })
                }
                return ctx.eval(expr).asString() to runs
            }
    }

    private fun same(src: String, names: List<String>, expr: String) {
        val expected = interpreted(src, expr)
        val (actual, runs) = withT2(src, names, expr)
        assertEquals(expected, actual, expr)
        assertTrue(runs > 0, "no T2 activation")
    }

    @Test
    fun numbersAndLoops() {
        same(
            """
            function sum(n) { var s = 0; for (var i = 0; i < n; i++) s += i % 7; return s }
            function ints(n) { var h = 0; for (var i = 0; i < n; i++) h = (h * 31 + i) | 0; return h ^ (h >>> 3) }
            function mixed(a, b) { return [a + b, a - b, a * b, a / b, a % b, a ** 2, a < b, a == b, a === b, -a, +b, ~a, !a] }
            function neg0() { var z = 0; return [1 / -z, Object.is(-z, -0), 0 * -1] }
            function bools(n) { var t = true; for (var i = 0; i < n; i++) t = !t; return t ? 'odd' : 'even' }
            function cond(c, a) { return 10 + (c ? a : 2) }
            function nested(n) { var c = 0; for (var i = 0; i < n; i++) for (var j = 0; j < i; j++) if ((i + j) % 3 === 0) c++; else c += 2; return c }
            """.trimIndent(),
            listOf("sum", "ints", "mixed", "neg0", "bools", "cond", "nested"),
            "[sum(1000), ints(500), mixed(7, 2), mixed('7', 2), (() => { try { return mixed(7n, 2n) } catch (e) { return e.name } })(), neg0(), bools(5), cond(1, 5), cond(0, 'x'), nested(40)].join('|')",
        )
    }

    /**
     * A `continue` out of a `try` with a `finally`: the `finally` block and the loop's header each start a loop the other
     * is in, entered at both. What was moved before one of the two did not run on the way in through the other
     * (Licm.natural): the JVM rejected the class, and the block had no code of the tier's.
     */
    @Test
    fun loopsWithTwoWaysIn() {
        same(
            """
            function a(k) { var y = 0, s = 0, c = 0, t = [1, 2, 3, 4]; for (var i = 0; i < k; i++) { y += t[2 & 3]; try { if (i % 4 === 1) continue; s ^= 5 } finally { c++ } } return [y, s, c] }
            function b(o, k) { var c = 0; for (var i = 0; i < k; i++) { o.n = i; y = o.m * 2; try { if (i % 3 === 1) continue; if (i > 7) throw i } catch (e) { c += e } finally { c++ } } return [c, o.n, y] }
            var y;
            """.trimIndent(),
            listOf("a", "b"),
            "[a(0), a(1), a(20), b({ m: 1, n: 0 }, 12), b({ n: 'x', z: 1, m: 3 }, 5)].join('|')",
        )
    }

    @Test
    fun objectsStringsAndCalls() {
        same(
            """
            function Pt(x, y) { this.x = x; this.y = y }
            function len2(p) { return p.x * p.x + p.y * p.y }
            function build(n) { var a = []; for (var i = 0; i < n; i++) a.push({ k: 'k' + i, v: i * 2 }); return a }
            function total(a) { var t = 0; for (var i = 0; i < a.length; i++) t += a[i].v; return t }
            function str(n) { var s = ''; for (var i = 0; i < n; i++) s += String.fromCharCode(65 + i % 26); return s }
            function elems(n) { var t = new Float64Array(n); for (var i = 0; i < n; i++) t[i] = i * 0.5; var s = 0; for (var i = 0; i < n; i++) s += t[i]; return s }
            function calls(f, n) { var s = 0; for (var i = 0; i < n; i++) s += f(i); return s }
            function closures(n) { var fs = []; for (let i = 0; i < n; i++) fs.push(() => i); return fs.map(f => f()).join(',') }
            function self() { return typeof this + (this === undefined) }
            function types(v) { return [typeof v, v == null, v === undefined, 'x' in { x: 1 }, v instanceof Object] }
            """.trimIndent(),
            listOf("Pt", "len2", "build", "total", "str", "elems", "calls", "closures", "self", "types"),
            "[len2(new Pt(3, 4)), total(build(100)), str(30), elems(64), calls(x => x * 2, 50), closures(5), self(), types(null), types({})].join('|')",
        )
    }

    @Test
    fun stressExitsLeaveForTheInterpreter() {
        // exits at the start and the loop headers (JvmCompiler.DEOPT_STRESS), taken one time in 2 or every time
        val src = """
            function loops(n) { var s = 0, t = '', k = 0.5; for (var i = 0; i < n; i++) { s = (s + i) | 0; k = k * 1.5 % 7; if (i % 2000 === 0) t += i } return [s, t, k.toFixed(3)] }
            function nested(n) { var c = 0; for (var i = 0; i < n; i++) for (var j = 0; j < 30; j++) c += (i ^ j) & 1; return c }
            function cond(c, a) { return 10 + (c ? a : 2) }
            """.trimIndent()
        val expr = "[loops(20000), nested(500), cond(1, 3), cond(0, 3)].join('|')"
        val expected = interpreted(src, expr)
        val before = JvmCompiler.DEOPT_STRESS
        try {
            for (n in intArrayOf(1, 2)) {
                JvmCompiler.DEOPT_STRESS = n
                val exits = dev.mooner.neonjs.jit.Deopt.count.get()
                val (actual, runs) = withT2(src, listOf("loops", "nested", "cond"), expr)
                assertEquals(expected, actual, "every ${n}th exit")
                assertTrue(runs > 0)
                assertTrue(dev.mooner.neonjs.jit.Deopt.count.get() - exits > 3, "exits taken")
            }
        } finally {
            JvmCompiler.DEOPT_STRESS = before
        }
    }

    @Test
    fun inlinedCalls() {
        // static targets: calls of declared functions are compiled inlined, their results unboxed
        val inlined = T2.inlinedCalls.get()
        same(
            """
            function sq(x) { return x * x }
            function sum(n) { var s = 0; for (var i = 0; i < n; i++) s += sq(i); return s }
            function pick(c, a, b) { if (c) return a; return b }
            function choose(n) { var t = 0; for (var i = 0; i < n; i++) t += pick(i & 1, i, -i); return t }
            function inner() { return new Error('x').stack }
            function outer() { return 'trace ' + inner() }
            function thrower(v) { throw new RangeError('no ' + v) }
            function guarded(n) { var c = 0; for (var i = 0; i < n; i++) { try { wrap(i) } catch (e) { c++ } } return c }
            function wrap(v) { return thrower(v) + 1 }
            function looped(n) { var s = 0; for (var j = 0; j < n; j++) s += j; return s }
            function useLoop(n) { return looped(n) * 2 + 1 }
            """.trimIndent(),
            listOf("sum", "choose", "outer", "wrap", "useLoop"),
            "[sum(100), choose(50), outer(), guarded(3000), useLoop(1000)].join('|')",
        )
        assertTrue(T2.inlinedCalls.get() > inlined, "no call compiled inlined")
    }

    @Test
    fun callsInlinedIntoOneAnother() {
        val src = """
            function c3(x) { return new Error('deep ' + x).stack }
            function c2(x) { return 'b' + c3(x + 1) }
            function c1(x) { return 'a' + c2(x + 1) }
            function traced(n) { var r = ''; for (var i = 0; i < n; i++) r = c1(i); return r }
            function t3(v) { if (v % 7 === 3) throw new TypeError('t' + v); return v }
            function t2(v) { return t3(v) * 2 }
            function t1(v) { return t2(v) + 1 }
            function many(n) { var c = 0, s = 0; for (var i = 0; i < n; i++) { try { s += t1(i) } catch (e) { c++ } } return c + ':' + s }
            function n3(x) { return x * 3 }
            function n2(x) { return n3(x) + n3(x + 1) }
            function n1(x) { return n2(x) - n2(x - 1) }
            function sum(n) { var s = 0; for (var i = 0; i < n; i++) s += n1(i); return s }
            """.trimIndent()
        val expr = "[traced(20), many(3000), sum(2000)].join('|')"
        val expected = interpreted(src, expr)
        val before = JvmCompiler.DEOPT_STRESS
        try {
            for (stress in intArrayOf(0, 3)) {
                JvmCompiler.DEOPT_STRESS = stress
                val inlined = T2.inlinedCalls.get()
                val nested = dev.mooner.neonjs.jit.Deopt.inlinedCount.get()
                NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
                    .build().newContext().use { ctx ->
                        ctx.eval(src)
                        for (n in listOf("traced", "t1", "sum")) {
                            val cb: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                            cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                            Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("$n not compiled"))
                        }
                        assertEquals(expected, ctx.eval(expr).asString(), "deopt stress $stress")
                        // exceptions out of calls inlined two deep gave their call depth back
                        assertEquals(0, ctx.agent.depth)
                    }
                assertTrue(T2.inlinedCalls.get() - inlined >= 6, "calls inlined into one another")
                if (stress > 0) assertTrue(dev.mooner.neonjs.jit.Deopt.inlinedCount.get() > nested, "no exit inside inlined calls")
            }
        } finally {
            JvmCompiler.DEOPT_STRESS = before
        }
    }

    @Test
    fun arrayElementsAndLengthsInPlace() {
        // an array's dense elements are read and written in place, anything else (holes, sparse arrays, other
        // objects, keys out of range) through the helpers; `.length` of arrays and strings in place, of other objects
        // through an exit
        val src = """
            function sum(a) { var s = 0; for (var i = 0; i < a.length; i++) s += a[i]; return s }
            function fill(a, v) { for (var i = 0; i < a.length; i++) a[i] = v + i; return a.join() }
            function at(a, i) { return a[i] }
            function put(a, i, v) { a[i] = v; return a[i] }
            function len(x) { return x.length }
            Array.prototype[3] = 'proto';
            """.trimIndent()
        val warm = "for (var w = 0; w < 30; w++) { sum([1, 2, 3]); fill([0, 0], w); at([5, 6], 1); put([1, 2], 0, w); len([1, 2]); len('ab') }"
        val expr = "[sum([1, 2, 3, 4.5]), sum([1, , 3]), sum('123'), sum({ length: 2, 0: 5, 1: 6 }), fill([0, 0, 0], 'x')," +
            " fill(Object.freeze([1, 2]), 9), at([1, 2], 5), at([1, , 2], 1), at([1, 2, 3, 4], 3), at([1, 2, 3], -1), at(new Int8Array([7, 8]), 1)," +
            " at('xyz', 1), put([1, 2], 5, 'far'), put(Object.freeze([1, 2]), 0, 'no'), put([], 0, 'first'), len([1, 2, 3]), len('héllo'), len({ length: 'obj' })," +
            " len(new Int8Array(4)), len(function (a, b) {})].join('|')"
        val expected = interpreted(src, "$warm; $expr")
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.agent.config.tier2 = true
                ctx.eval(src)
                ctx.eval(warm)
                for (n in listOf("sum", "fill", "at", "put", "len")) {
                    val cb: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                    if (n == "len") {
                        val ir = dev.mooner.neonjs.jit.opt.IrPrinter.print(IrBuilder(cb, ints = true, elems = true).build())
                        assertTrue(ir.contains("Length"), ir)
                    }
                    cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                    Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("$n not compiled"))
                }
                assertEquals(expected, ctx.eval(expr).asString())
            }
    }

    @Test
    fun constructorsAddTheirPropertiesAtOnce() {
        // a run of this.x = ... of a fresh object is one AddSlots: the last shape's map made at once. The objects are
        // those the interpreter makes: key order, attributes, what is added, deleted and enumerated afterwards
        val src = """
            function P2(a, b) { this.a = a; this.b = b }
            function P4(a, b, c, d) { this.a = a; this.b = b; this.c = c; this.d = d }
            function Mixed(a, b) { this.a = a; this.n = a + 1; this.b = b; this.list = []; this.c = 3; this.d = 4 }
            class K { constructor(a, b) { this.a = a; this.b = b } }
            class WithField { f = 7; constructor(a, b) { this.a = a; this.b = b } }
            class Base { constructor(a) { this.a = a; this.z = 0 } }
            class Derived extends Base { constructor(a, b) { super(a); this.b = b; this.c = a } }
            function make2(n) { var out = []; for (var i = 0; i < n; i++) out.push(new P2(i, 'b' + i)); return out }
            function make4(n) { var out = []; for (var i = 0; i < n; i++) out.push(new P4(i, null, i * 1.5, 'd')); return out }
            function makeMixed(n) { var out = []; for (var i = 0; i < n; i++) out.push(new Mixed(i, i)); return out }
            function makeK(n) { var out = []; for (var i = 0; i < n; i++) out.push(new K(i, i + 1)); return out }
            function makeField(n) { var out = []; for (var i = 0; i < n; i++) out.push(new WithField(i, i + 1)); return out }
            function makeDerived(n) { var out = []; for (var i = 0; i < n; i++) out.push(new Derived(i, i + 1)); return out }
            function show(o) {
                var keys = []; for (var k in o) keys.push(k)
                var d = Object.getOwnPropertyDescriptor(o, 'b')
                var s = JSON.stringify(o) + keys.join('') + Object.keys(o).length + [d.writable, d.enumerable, d.configurable].join('')
                o.late = 1; delete o.a; o.a = 'again'
                return s + '>' + Object.keys(o).join('') + (o instanceof Object) + Object.getPrototypeOf(o).constructor.name
            }
            function all(n) { return [make2(n), make4(n), makeMixed(n), makeK(n), makeField(n), makeDerived(n)].map(l => l.map(show).join(';')).join('|') }
        """.trimIndent()
        val names = listOf("make2", "make4", "makeMixed", "makeK", "makeField", "makeDerived")
        val warm = "all(40)"
        // a setter that appears for a key the run adds: the first addition's check leaves, and the setter runs
        val expr = "all(3) + '#' + (function () { var seen = 0; Object.defineProperty(P2.prototype, 'b', { set(v) { seen++ }, configurable: true }); " +
            "var o = make2(2)[1]; delete P2.prototype.b; return seen + Object.keys(o).join('') + Object.keys(make2(1)[0]).join('') })()"
        val expected = interpreted(src, "$warm; $expr")
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.agent.config.tier2 = true
                ctx.eval(src)
                ctx.eval(warm)
                val fused = HashMap<String, Int>()
                for (n in names) {
                    val cb: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                    val ir = dev.mooner.neonjs.jit.opt.IrPrinter.print(IrBuilder(cb, ints = true, elems = true).build())
                    fused[n] = Regex("AddSlots").findAll(ir).count()
                    cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                    Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("$n not compiled"))
                }
                // (Mixed: a, n and b together, over the sum computed between them)
                // (and a class's field with what its constructor adds, a derived class's with its base's: MadeObjects)
                assertEquals(names.associateWith { 1 }, fused.toMap(), fused.toString())
                assertEquals(expected, ctx.eval(expr).asString())
            }
    }

    @Test
    fun loopsAroundHandlersKeepTheirNumbers() {
        // the registers a handler reads are kept in homes: read there with the kinds of what is stored in them, so the
        // loop's counters stay numbers although the handler's values meet them at the loop's head
        val src = """
            function quiet(n) { var k = 0; for (var i = 0; i < n; i++) { try { k += i & 3 } catch (e) { k-- } } return k }
            function thrown(n) { var k = 0; for (var i = 0; i < n; i++) { try { if (i & 1) throw i; k += 2 } catch (e) { k -= e } } return k }
            function errors(n) { var s = ''; for (var i = 0; i < n; i++) { try { if (i % 3 == 0) null.x; s += i } catch (e) { s += e.name[0] } finally { s += '.' } } return s }
            function mixed(n) { var k = 0, t = 'a'; for (var i = 0; i < n; i++) { try { if (i == 2) t = 5; if (i & 1) throw t; k++ } catch (e) { t = t + e } } return k + ':' + t }
            function nested(n) { var k = 0; for (var i = 0; i < n; i++) { try { try { if (i & 1) throw 1; k += 1 } finally { k += 10 } } catch (e) { k += 100 } } return k }
        """.trimIndent()
        val names = listOf("quiet", "thrown", "errors", "mixed", "nested")
        val warm = names.joinToString(";") { "$it(20)" }
        val expr = names.joinToString(",") { "$it(50)" }.let { "[$it].join('|')" }
        val expected = interpreted(src, "$warm; $expr")
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.agent.config.tier2 = true
                ctx.eval(src)
                ctx.eval(warm)
                for (n in names) {
                    val cb: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                    if (n == "quiet" || n == "thrown") {
                        val ir = dev.mooner.neonjs.jit.opt.IrPrinter.print(IrBuilder(cb, ints = true, elems = true).build())
                        // k comes back from its home as a number (i is the same all through the try: the handler needs no home
                        // for it); the comparison of the loop is of numbers
                        if (n == "thrown") assertEquals(1, Regex("LoadHome :(int|num)").findAll(ir).count(), ir)
                        // (nothing it covers throws: no handler)
                        else assertFalse("LoadHome" in ir || "CatchValue" in ir, ir)
                        assertTrue(Regex("= LT v\\d+, v\\d+ :bool").containsMatchIn(ir), ir)
                        assertFalse(Regex("= phi [^\\n:]*\\n").containsMatchIn(ir.substringAfter("loop")), ir)
                    }
                    cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                    Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("$n not compiled"))
                }
                assertEquals(expected, ctx.eval(expr).asString())
            }
    }

    @Test
    fun propertiesAddedThroughTransitions() {
        // a constructor's this.x = ... adds through the transition the cache saw (AddSlot); a setter that appears on the
        // prototype for that key, or an object that is not extensible, exits before the store
        val src = """
            function Vec(x, y) { this.x = x; this.y = y }
            function make(n) { var a = []; for (var i = 0; i < n; i++) a.push(new Vec(i, i * 2)); return a }
            function addZ(o) { o.z = 1; return o.z }
            """.trimIndent()
        val warm = "for (var w = 0; w < 30; w++) { make(5); addZ({}) }"
        val expr = "[make(3).map(v => v.x + v.y).join(), addZ({}), addZ(Object.preventExtensions({})), addZ(Object.freeze({ z: 5 }))," +
            " (Object.defineProperty(Vec.prototype, 'y', { set(v) { this._y = v * 10 }, get() { return this._y }, configurable: true })," +
            " new Vec(1, 2).y), make(2).map(v => v.y).join()].join('|')"
        val expected = interpreted(src, "$warm; $expr")
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.agent.config.tier2 = true
                ctx.eval(src)
                ctx.eval(warm)
                for (n in listOf("Vec", "make", "addZ")) {
                    val cb: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                    if (n != "make") {
                        val ir = dev.mooner.neonjs.jit.opt.IrPrinter.print(IrBuilder(cb, ints = true, elems = true).build())
                        assertTrue(ir.contains("AddSlot"), ir)
                    }
                    cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                    Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("$n not compiled"))
                }
                assertEquals(expected, ctx.eval(expr).asString())
            }
    }

    @Test
    fun speculationOnProfilesAndShapes() {
        // the interpreter fills the value profiles (tier2) and the property caches; T2 code then reads numbers and
        // slots directly, and leaves when a value, a receiver's shape or a prototype's shape is another
        val src = """
            function Vec(x, y) { this.x = x; this.y = y }
            Vec.prototype.k = function () { return this.x + 1 }
            function len2(v) { return v.x * v.x + v.y * v.y }
            function sumLen(a) { var s = 0; for (var i = 0; i < a.length; i++) s += len2(a[i]); return s }
            function viaProto(o) { return o.k() }
            function setX(v, x) { v.x = x; return v.x * 2 }
            function half(n) { return n / 2 }
            var vs = []; for (var i = 0; i < 20; i++) vs.push(new Vec(i, i + 0.5));
            """.trimIndent()
        val warm = "for (var r = 0; r < 30; r++) { sumLen(vs); viaProto(vs[r % 20]); setX(new Vec(1, 2), r); half(r) }"
        val expr = "[sumLen(vs), sumLen([{ x: 1, y: 2 }, new Vec('3', 4)]), viaProto(vs[3]), (Vec.prototype.extra = 1, viaProto(vs[4]))," +
            " viaProto({ k: () => 'own' }), setX(new Vec(5, 6), 7), setX({ x: 1 }, 2), setX(new Vec(1, 2), 'str'), half(9), half('8'), half(undefined)].join('|')"
        val expected = interpreted(src, "$warm; $expr")
        val exits = dev.mooner.neonjs.jit.Deopt.count.get()
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.agent.config.tier2 = true
                ctx.eval(src)
                ctx.eval(warm)
                for (n in listOf("len2", "sumLen", "viaProto", "setX", "half")) {
                    val cb: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                    assertNotNull(cb.profile, "$n has no profile")
                    cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                    val t2 = T2.compile(cb, CodeDefiners.default) ?: fail("$n not compiled: ${T2.failureReasons.keys}")
                    Jit.install(cb, t2)
                }
                assertEquals(expected, ctx.eval(expr).asString())
            }
        assertTrue(dev.mooner.neonjs.jit.Deopt.count.get() - exits >= 5, "speculations that failed exited")
    }

    @Test
    fun guardsLeaveWhenAnotherFunctionIsCalled() {
        // the interpreter's feedback names sq at apply's call; then cube is called there: the guard exits, the
        // interpreter calls cube, and after enough exits the block goes back to its baseline for good
        val src = """
            function sq(x) { return x * x }
            function cube(x) { return x * x * x }
            function apply(f, x) { return f(x) }
            var o = { k: 3, m: function (x) { return this.k * x } }
            function method(p, x) { return p.m(x) }
            """.trimIndent()
        val warm = "for (var i = 0; i < 50; i++) { apply(sq, i); method(o, i) }"
        val expr = "var r = []; for (var i = 0; i < 200; i++) r.push(apply(i < 50 ? sq : cube, i), method(i < 60 ? o : { k: 5, m: function (x) { return -x } }, i)); r.join(',')"
        val expected = interpreted(src, "$warm; $expr")
        val reverted = T2.reverted.get()
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.eval(src)
                ctx.eval(warm)
                for (n in listOf("apply", "method")) {
                    val cb: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                    cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                    val inlined = T2.inlinedCalls.get()
                    Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("$n not compiled"))
                    assertTrue(T2.inlinedCalls.get() > inlined, "$n: no call compiled inlined")
                }
                assertEquals(expected, ctx.eval(expr).asString())
            }
        assertTrue(T2.reverted.get() > reverted, "no block went back to its baseline")
    }

    @Test
    fun exceptionHandlersAndIteration() {
        val src = """
            function boom(v) { if (v % 5 === 2) throw new RangeError('boom ' + v); return v * 2 }
            function caught(n) { var s = 0, c = 0, last = ''; for (var i = 0; i < n; i++) { try { s += boom(i) } catch (e) { c++; last = e.message } } return [s, c, last] }
            function fin(n) { var log = []; for (var i = 0; i < n; i++) { try { if (i === 1) continue; if (i === 3) break; log.push('t' + i) } finally { log.push('f' + i) } } return log.join() }
            function ret(x) { try { if (x) return 'early'; } finally { ret.count = (ret.count | 0) + 1 } return 'late' }
            function nested(n) { var out = []; for (var i = 0; i < n; i++) { try { try { if (i & 1) throw i; out.push('a' + i) } catch (e) { out.push('c' + e); if (e === 3) throw 'up' } } catch (e) { out.push('o' + e) } } return out.join() }
            function ofs(a) { var s = 0; for (const x of a) { if (x === 7) break; s += x } return s }
            function ofSet(n) { const st = new Set(); for (var i = 0; i < n; i++) st.add(i % 7); var t = 0; for (const v of st) t += v; return t }
            function ins(o) { var ks = []; for (const k in o) ks.push(k + o[k]); return ks.join() }
            function destr(p) { const [a, b, ...rest] = p; const { x, y = 9 } = { x: a }; return [a, b, rest.length, x, y].join() }
            function hot(n) { var s = 0.5; try { for (var i = 0; i < n; i++) s = s * 1.0001 + i % 3 } catch (e) { s = -1 } return s.toFixed(3) }
            """.trimIndent()
        val names = listOf("caught", "fin", "ret", "nested", "ofs", "ofSet", "ins", "destr", "hot")
        val expr = "[caught(40), fin(6), ret(1), ret(0), ret.count, nested(6), ofs([1, 2, 3, 7, 9]), ofs([4, 5]), ofSet(30)," +
            " ins({ a: 1, b: 2 }), destr([1, 2, 3, 4]), hot(5000)].join('|')"
        val before = JvmCompiler.DEOPT_STRESS
        try {
            for (stress in intArrayOf(0, 2)) {
                JvmCompiler.DEOPT_STRESS = stress
                same(src, names, expr)
            }
        } finally {
            JvmCompiler.DEOPT_STRESS = before
        }
    }

    @Test
    fun runningLoopsMoveToTheTiersCode() {
        // T1 code with the tier on checks its block's code at loop back edges: once T2 code is installed (here by the
        // loop itself, through a host function), the running loop goes on in it (Deopt.tierUp)
        val src = """
            function f(n) { var s = 0, t = 0.5, str = ''; for (var i = 0; i < n; i++) { s = (s + i % 7) | 0; t = t * 1.0001 + 1; if (i === 5000) install('f'); if (i % 9000 === 1) str += i } return [s, t.toFixed(2), str].join(' ') }
            function g(n) { var s = 0; for (var i = 0; i < n; i++) { for (var j = 0; j < 3; j++) s += j; if (i === 7000) install('g') } return s }
            """.trimIndent()
        val expr = "[f(40000), g(30000)].join('|')"
        val expected = interpreted(src.replace("install('f')", "0").replace("install('g')", "0"), expr)
        val tierUps = dev.mooner.neonjs.jit.Deopt.tierUps.get()
        NeonEngine.builder().executionMode(ExecutionMode.COMPILED).backgroundCompilation(false).console(null).build().newContext().use { ctx ->
            ctx.agent.config.tier2 = true
            ctx.setFunction("install") { args ->
                // the block of the function running the loop
                val n = args[0].asString()
                val cb: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("$n not compiled"))
                null
            }
            ctx.eval(src)
            // compiled mode: T1 code before the first call; the tier's own compilation (on this thread) is undone first,
            // so that the loops start in T1 code
            for (n in listOf("f", "g")) {
                val cb: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                cb.baseline ?: JvmCompiler.compileAll(listOf(cb), CodeDefiners.default, tierUp = true)[0]!!.also { cb.baseline = it; cb.compiled = it }
                cb.compiled = cb.baseline
            }
            assertEquals(expected, ctx.eval(expr).asString())
        }
        assertTrue(dev.mooner.neonjs.jit.Deopt.tierUps.get() - tierUps >= 2, "loops moved: ${dev.mooner.neonjs.jit.Deopt.tierUps.get() - tierUps}")
    }

    @Test
    fun failedSpeculationsAreNotMadeAgain() {
        // a call site the feedback saw call one function, then calling another (a global the code reads: not a parameter,
        // whose loops Unswitch copies): the guard exits until the code gives way to the baseline and is compiled again
        // with a call made as a call there for another function (CodeBlock.t2Failed)
        val src = """
            var block = dbl, t, k; // (globals declared later would change the global object's shape)
            function repeatf(n) { var s = 0; for (var i = 0; i < n; i++) s += block(i); return s }
            function dbl(x) { return x * 2 }
            function inc(x) { return x + 1 }
            """.trimIndent()
        val warm = "for (var w = 0; w < 30; w++) repeatf(20)"
        val expr = "t = 0; for (k = 0; k < 200; k++) { block = k % 2 ? dbl : inc; t += repeatf(10) } String(t)"
        val expected = interpreted(src, "$warm; $expr")
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.agent.config.tier2 = true
                ctx.eval(src)
                ctx.eval(warm)
                val cb: CodeBlock = (ctx.eval("repeatf").raw as JSClosure).code
                cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                val inlined = T2.inlinedCalls.get()
                Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("not compiled"))
                assertTrue(T2.inlinedCalls.get() > inlined, "the callback was not inlined")
                val exits = dev.mooner.neonjs.jit.Deopt.count.get()
                assertEquals(expected, ctx.eval(expr).asString())
                assertEquals(1, cb.t2Recompiles, "compiled again once")
                assertTrue(cb.compiled is dev.mooner.neonjs.jit.opt.T2Code, "the tier's code runs")
                assertTrue(cb.t2FailedAt(pcOfCall(cb)), "the call's speculation is noted")
                // the next version still inlines the call, and makes the call as a call for another function
                val ir = dev.mooner.neonjs.jit.opt.IrPrinter.print(IrBuilder(cb, ints = true, elems = true).build())
                assertTrue(ir.contains("IsClosure") && ir.contains("CALL") && ir.contains("InlineEnter"), ir)
                // the second version makes no exit there: the exits stop at the limit
                assertTrue(dev.mooner.neonjs.jit.Deopt.count.get() - exits <= dev.mooner.neonjs.jit.opt.T2Code.DEOPT_LIMIT + 2)
            }
    }

    private fun pcOfCall(cb: CodeBlock): Int {
        var pc = 0
        while (cb.code[pc] != dev.mooner.neonjs.compiler.Op.CALL) pc += dev.mooner.neonjs.compiler.Op.length(cb.code, pc)
        return pc
    }

    @Test
    fun objectLiteralsOnlyReadAreNotAllocated() {
        val src = """
            function lit(n) { var r = 0; for (var i = 0; i < n; i++) { var p = { x: i, y: i * 2 }; r += p.x + p.y } return r }
            function pt(i) { return { x: i, y: -i } }
            function viaCall(n) { var r = 0; for (var i = 0; i < n; i++) r += pt(i).x; return r }
            function escapes(n) { var a = []; for (var i = 0; i < n; i++) { var p = { x: i }; if (i % 100 === 0) a.push(p) } return a.length + ':' + a[3].x }
            function nested(n) { var s = ''; for (var i = 0; i < n; i++) { var o = { k: 'a' + i, v: { w: i } }; s = o.k + o.v.w } return s }
            function absent(n) { var t = 0; for (var i = 0; i < n; i++) { var o = { a: i }; t += o.toString === Object.prototype.toString ? 1 : 0 } return t }
            """.trimIndent()
        val names = listOf("lit", "viaCall", "escapes", "nested", "absent")
        val expr = "[lit(3000), viaCall(3000), escapes(1000), nested(500), absent(100)].join('|')"
        val g = IrBuilder(dev.mooner.neonjs.compiler.Compiler.compileScript(
            dev.mooner.neonjs.parser.Parser.parse(src, dev.mooner.neonjs.parser.ParseOptions(sourceName = "t.js")),
            dev.mooner.neonjs.compiler.Source("t.js", src)).constants.filterIsInstance<CodeBlock>().first { it.name == "lit" },
            ints = true, elems = true).build()
        val ir = dev.mooner.neonjs.jit.opt.IrPrinter.print(g)
        assertFalse(ir.lines().any { "NewInstance" in it || "AddSlots" in it || "NEW_OBJECT" in it || "LoadSlot" in it }, ir)
        val before = JvmCompiler.DEOPT_STRESS
        try {
            for (stress in intArrayOf(0, 2)) {
                JvmCompiler.DEOPT_STRESS = stress
                same(src, names, expr)
            }
        } finally {
            JvmCompiler.DEOPT_STRESS = before
        }
    }

    @Test
    fun errorsAndTdz() {
        same(
            """
            function thrower(v) { if (v > 2) throw new RangeError('big ' + v); return v }
            function tdz() { let a = b + 1; let b = 2; return a }
            function nullProp(o) { return o.x.y }
            function notFn(o) { return o.f() }
            function deep(n) { return n === 0 ? new Error('d').stack : deep(n - 1) }
            function strictAssign() { 'use strict'; var o = Object.freeze({ a: 1 }); o.a = 2 }
            function catcher(f) { try { return f() } catch (e) { return e.name + ': ' + e.message + ' @' + e.stack.split('\n').length } }
            """.trimIndent(),
            listOf("thrower", "tdz", "nullProp", "notFn", "deep", "strictAssign"),
            "[catcher(() => thrower(1)), catcher(() => thrower(5)), catcher(tdz), catcher(() => nullProp({})), catcher(() => notFn({}))," +
                " deep(3), catcher(strictAssign)].join('|')",
        )
    }

    @Test
    fun globalsAreReadThroughTheirCaches() {
        // the caches are filled before T2 compiles: a global object's property (its shape and the lexical epoch
        // checked), a lexical binding (the realm's token, then its value: TDZ); later a lexical declaration shadows a
        // property, a property is added and one deleted
        val src = """
            var gv = 1; let lex = 10; globalThis.shadowed = 'property';
            function pi(n) { let s = 0; for (let i = 0; i < n; i++) s += Math.PI; return s }
            function both() { return gv + lex }
            function late() { return shadowed }
            pi(3); both(); late();
            """.trimIndent()
        val expr = "var r = [pi(4), both()]; gv = 2; lex = 20; r.push(both()); globalThis.added = 1; r.push(both(), pi(2));" +
            " try { late() } catch (e) { r.push(e.name) } let shadowed = 'lexical'; r.push(late()); delete globalThis.Math;" +
            " try { pi(1) } catch (e) { r.push(e.name) } r.join()"
        for (stress in intArrayOf(0, 2)) {
            JvmCompiler.DEOPT_STRESS = stress
            try {
                same(src, listOf("pi", "both", "late"), expr)
            } finally {
                JvmCompiler.DEOPT_STRESS = 0
            }
        }
        assertTrue(irOf(src, "pi").let { "CheckEpoch" in it && "GlobalObject" in it && "LOAD_GLOBAL" !in it }, irOf(src, "pi"))
        assertTrue(irOf(src, "both").contains("LoadGlobalLex"), irOf(src, "both"))
    }

    @Test
    fun mathBuiltinsAreComputedInPlace() {
        // Math functions the feedback saw called are computed in place behind a guard on the function: the same
        // results (the same Java methods), ToNumber of other values (valueOf included), and a replaced function called
        val src = """
            function f(x) { return Math.sqrt(x) + Math.sin(x) * Math.cos(x) - Math.tan(x) + Math.atan(x) + Math.exp(x / 100) +
                Math.log(x + 1) + Math.floor(x / 3) + Math.ceil(x / 3) + Math.abs(-x) + Math.atan2(x, 2) + Math.pow(x, 0.5) +
                Math.round(x / 7) + Math.trunc(-x / 3) + Math.min(x, 3) + Math.max(x, 2) }
            function g(v) { return [Math.sqrt(v), Math.floor(v), Math.abs(v), Math.pow(v, 2), Math.pow(1, v), Math.atan2(v, -0),
                Math.round(v), Math.trunc(v), Math.min(v, 0), Math.max(v, -0), Math.min(1, v), Math.max(-1, v)] }
            function h(v) { return [Math.round(v), Math.trunc(v), Math.min(v, -0), Math.max(v, 0)] }
            var z = v => Object.is(v, -0) ? '-0' : String(v);
            """.trimIndent()
        val warm = "for (var w = 0; w < 30; w++) { f(w); g(w); h(w / 4) }"
        val expr = "[f(1.5), f(0), f(-1), f(1e300)].concat(g(-0), g(NaN), g('9'), g({ valueOf() { return 16 } }), g(Infinity), g(-Infinity))" +
            ".concat(...[-0.4, 0.49999999999999994, 2.5, -2.5, -0.5, -0, 0, 1e300, -7.5, NaN].map(h))" +
            ".concat((Math.sqrt = x => 'replaced ' + x, g(4))).map(z).join('|')"
        val expected = interpreted(src, "$warm; $expr")
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.agent.config.tier2 = true
                ctx.eval(src)
                ctx.eval(warm)
                for (n in listOf("f", "g", "h")) {
                    val cb: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                    val ir = dev.mooner.neonjs.jit.opt.IrPrinter.print(IrBuilder(cb, ints = true, elems = true).build())
                    assertTrue(ir.contains("CheckIntrinsic") && ir.contains("Math v"), ir)
                    cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                    Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("$n not compiled"))
                }
                assertEquals(expected, ctx.eval(expr).asString())
            }
    }

    @Test
    fun cheapBuiltinsAndTypeofTestsAreComputedInPlace() {
        // Math.imul (an int), Array.isArray and Object.is (booleans) behind the guard on the function, and
        // `typeof v === "name"` as one test: the builtins' results for every kind of value, conversions in order, a
        // revoked proxy's TypeError, and the replaced functions called
        val src = """
            var log = [], vo = n => ({ valueOf() { log.push(n); return n } });
            function imul(a, b) { return Math.imul(a, b) }
            function sumImul(n) { var s = 0; for (var i = 0; i < n; i++) s = (s + Math.imul(i, 0x10001)) | 0; return s }
            function isArr(v) { return Array.isArray(v) }
            function same(a, b) { return Object.is(a, b) }
            function sameNum(n) { var c = 0; for (var i = 0; i < n; i++) { if (Object.is(i * 0.5, i / 2)) c++; if (Object.is(i - i, -0)) c += 100; if (Object.is(i % 3 ? i : NaN, NaN)) c += 10000 } return c }
            function ty(v) { return [typeof v === 'number', typeof v !== 'string', 'boolean' === typeof v, typeof v == 'object', typeof v != 'undefined',
                typeof v === 'function', typeof v === 'symbol', typeof v === 'bigint', typeof v === 'nope', typeof v === typeof v].map(Number).join('') }
            function tn(n) { var c = 0; for (var i = 0; i < n; i++) { var d = i * 0.5, b = i > 3; if (typeof i === 'number') c++; if (typeof d !== 'number') c += 1000;
                if (typeof b === 'boolean') c += 10; if (typeof b === 'object') c += 1e6; if (typeof undeclaredVar === 'undefined') c += 100 } return c }
            var px = new Proxy([], {}), rv = Proxy.revocable([], {}); rv.revoke();
            var types = [1, 1.5, 'str', true, null, undefined, {}, [], function () {}, class {}, Symbol(), 10n, () => 1, NaN, new Proxy(function () {}, {}), new Proxy({}, {})];
            var run = f => { try { return f() } catch (e) { return e.name } };
            """.trimIndent()
        val warm = "for (var w = 0; w < 30; w++) { imul(w, 3); sumImul(5); isArr(w & 1 ? [] : w); same(w, w); sameNum(5); ty(types[w % types.length]); tn(5) }"
        val expr = "[imul(7, 6), imul(0x7fffffff, 2), imul(-5, 1.9), imul(2 ** 32 + 3, 5), imul(NaN, 5), imul('4', '5'), imul(vo(3), vo(4)), log.join(), imul(Infinity, 2), imul(true, 9)," +
            " sumImul(1000), run(() => imul(1n, 2)), Math.imul(5), 1 / imul(-1, 0)," +
            " isArr([]), isArr(px), isArr({ length: 0 }), isArr(new Uint8Array(1)), isArr('a'), isArr(1.5), isArr(null), isArr(undefined), run(() => isArr(rv.proxy))," +
            " same(NaN, NaN), same(0, -0), same(-0, -0), same(1, 1.0), same(1, 1.5), same('a', 'a'), same('a', 'b'), same(px, px), same({}, {}), same(null, undefined)," +
            " same(1n, 1n), same(true, 1), same(2 ** 31, 2 ** 31), same(5, '5'), sameNum(300), types.map(ty).join(), tn(100)," +
            " (Math.imul = (a, b) => 'mine' + a + b, Array.isArray = v => 'arr?' + typeof v, Object.is = () => 'is!', imul(2, 3)), isArr([]), same(1, 1), sumImul(3)].join('|')"
        val expected = interpreted(src, "$warm; $expr")
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.agent.config.tier2 = true
                ctx.eval(src)
                ctx.eval(warm)
                for ((n, op) in listOf("imul" to "Math v", "sumImul" to "Math v", "isArr" to "Predicate 19", "same" to "Predicate 20", "sameNum" to "Predicate 20",
                    "ty" to "TypeofIs 3 0", "tn" to "TypeofIs 2 0")) {
                    val cb: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                    val ir = dev.mooner.neonjs.jit.opt.IrPrinter.print(IrBuilder(cb, ints = true, elems = true).build())
                    assertTrue(ir.contains(op), "$n: $ir")
                    if (n == "imul" || n == "sumImul") assertTrue(Regex("Math v\\d+, \\S+ :int").containsMatchIn(ir), "$n: $ir")
                    cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                    Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("$n not compiled"))
                }
                assertEquals(expected, ctx.eval(expr).asString())
            }
    }

    @Test
    fun forOfStepsReadArrayElementsInPlace() {
        // a for-of's step reads an array's dense element in the code, and the element is a number where the steps
        // only gave numbers (an exit, before the body, for anything else): arrays that change in the loop, holes,
        // other iterables, and a value that is not a number after all
        val src = """
            function sum(a) { var s = 0; for (var x of a) s += x; return s }
            function sumInts(a) { var s = 0; for (var x of a) s = (s + x * 3) | 0; return s }
            function grow(a) { var s = 0, n = 0; for (var x of a) { s += x; if (n++ < 3) a.push(n) } return s + ':' + a.length }
            function shrink(a) { var o = []; for (var x of a) { o.push(x); if (x === 2) a.length = 2 } return o.join() }
            function first(a, k) { for (var x of a) if (x > k) return x; return -1 }
            function nested(a) { var s = 0; for (var x of a) for (var y of a) s += x * y; return s }
            function throws(a) { var s = 0; try { for (var x of a) { if (x === 3) throw new RangeError('three'); s += x } } catch (e) { return e.message + s } return s }
            var holes = [1, , 3], gen = function* () { yield 1; yield 2.5 }, far = [1, 2, 3];
            """.trimIndent()
        val warm = "for (var w = 0; w < 30; w++) { sum([w, 1.5, 2]); sumInts([w, 2, 3]); grow([1, 2]); shrink([1, 2, 3, 4]); first([w, 50, 9], 10); nested([1, w]); throws([1, 2, w % 5]) }"
        val expr = "[sum([1, 2, 3.5]), sum([]), sumInts([1, 2, 2 ** 31 - 1]), grow([10, 20]), shrink([1, 2, 3, 4]), first([1, 2, 30], 5), first([1], 5), nested([1, 2, 3]), throws([1, 2, 3, 4])," +
            " throws([1, 2]), sum(holes), sum(gen()), sum(new Set([1, 2, 2, 5])), sum('12'), sum([1, 'a', 2]), sum([1, 2, 3]), sumInts([1, 2.5, 3]), sumInts([1, {}, 3]), sumInts([4, 5])," +
            " (far[100000] = 5, first(far, 4)), (Array.prototype[1] = 7, sum(holes)), (delete Array.prototype[1], sum([1, undefined, 3]))].join('|')"
        val expected = interpreted(src, "$warm; $expr")
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.agent.config.tier2 = true
                ctx.eval(src)
                ctx.eval(warm)
                for (n in listOf("sum", "sumInts", "grow", "shrink", "first", "nested", "throws")) {
                    val cb: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                    val ir = dev.mooner.neonjs.jit.opt.IrPrinter.print(IrBuilder(cb, ints = true, elems = true).build())
                    assertTrue(Regex("Check(Number|Int32) v\\d+ \\[pc|ElemLoad \\d+\\.1 ").containsMatchIn(ir), "$n: $ir")
                    cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                    Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("$n not compiled"))
                }
                val exits = dev.mooner.neonjs.jit.Deopt.count.get()
                assertEquals(expected, ctx.eval(expr).asString())
                assertTrue(dev.mooner.neonjs.jit.Deopt.count.get() - exits >= 3, "the elements that were not numbers exited")
            }
    }

    @Test
    fun sumsThatOverflowGiveWay() {
        // an int sum overflows in each call: the exit leaves the loop to the interpreter, whose on-stack replacement
        // the tier's code declines (the sum is a double there) and the baseline takes; after a few such exits the block
        // is compiled again with a double sum. In dead, t is dead where the sum's exit is (its state leaves it out, as
        // undefined) until the next iteration writes it; an entry right after the exit (-Dneonjs.jit.osrStress, as in
        // the Test262 runs) has the baseline take any number for it
        // (b ^= s takes s as an int: the sum stays on ints)
        val src = "function sum(n) { var s = 0, b = 0; for (var i = 0; i < n; i++) { s += i * 1000; b ^= s } return s + ':' + b }\n" +
            "function dead(n) { var t = 0.5, s = 0, b = 0; for (var i = 0; i < n; i++) { t = i * 0.5; if (t < 0) s = 0; s += i * 1000; b ^= s } return s + ':' + b }"
        val run = "[sum(10), sum(200000), sum(300000), dead(10), dead(200000)].join()"
        val expected = interpreted(src, run)
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.agent.config.tier2 = true
                ctx.eval(src)
                ctx.eval("for (var w = 0; w < 30; w++) { sum(10); dead(10) }")
                val cb: CodeBlock = (ctx.eval("sum").raw as JSClosure).code
                var t2: dev.mooner.neonjs.jit.CompiledCode? = null
                for (n in listOf("sum", "dead")) {
                    val c: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                    // (the baseline answers the on-stack replacement the tier's code declines)
                    c.baseline ?: JvmCompiler.compileAll(listOf(c), CodeDefiners.default, tierUp = true)[0]!!.also { c.baseline = it; c.compiled = it }
                    val code = T2.compile(c, CodeDefiners.default) ?: fail("$n not compiled")
                    Jit.install(c, code)
                    if (n == "sum") t2 = code
                }
                for (k in 0 until dev.mooner.neonjs.jit.opt.T2Code.SPEC_LIMIT) assertEquals(expected, ctx.eval(run).asString())
                assertTrue(cb.t2Recompiles >= 1, "compiled again")
                assertNotSame(t2, cb.compiled, "the first version gave way")
                assertEquals(expected, ctx.eval(run).asString())
            }
    }

    @Test
    fun numbersOnlyPassedOnAreNotUnboxed() {
        // a value whose profile saw numbers gets a check only where something takes it unboxed: returned, passed to a
        // call or stored, it stays the Object it came as (no new box for it)
        val src = """
            function pass(o) { return o.x }
            function store(o, p) { p.y = o.x; return p.y }
            function arg(o) { return encodeURI(o.x) }
            function used(o) { return o.x * 2 }
            function both(o) { var v = o.x; return [v, v + 1] }
            """.trimIndent()
        val names = listOf("pass", "store", "arg", "used", "both")
        val warm = "for (var w = 0; w < 30; w++) { pass({ x: w }); store({ x: w }, { y: 0 }); arg({ x: w }); used({ x: w }); both({ x: w }) }"
        val expr = "[pass({ x: 1.5 }), pass({ x: 'str' }), store({ x: 2 }, { y: 0 }), arg({ x: 3 }), used({ x: 4 }), used({ x: 'u' })," +
            " both({ x: 5 }), both({ x: null })].join('|')"
        val expected = interpreted(src, "$warm; $expr")
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.agent.config.tier2 = true
                ctx.eval(src)
                ctx.eval(warm)
                for (n in names) {
                    val cb: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                    val ir = dev.mooner.neonjs.jit.opt.IrPrinter.print(IrBuilder(cb, ints = true, elems = true).build())
                    assertEquals(n in listOf("used", "both"), ir.contains("CheckInt32") || ir.contains("CheckNumber"), "$n: $ir")
                    cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                    Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("$n not compiled"))
                }
                assertEquals(expected, ctx.eval(expr).asString())
            }
    }

    @Test
    fun objectsWithoutPropertyMapsPassShapeChecks() {
        // a new array has no property map: its shape is its prototype's empty one, as the caches compare, so a method
        // read through it (push on Array.prototype) does not exit
        val src = "function fill(n) { var a = []; for (var i = 0; i < n; i++) a.push(i); return a.length }"
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.agent.config.tier2 = true
                ctx.eval(src)
                ctx.eval("for (var w = 0; w < 30; w++) fill(10)")
                val cb: CodeBlock = (ctx.eval("fill").raw as JSClosure).code
                val ir = dev.mooner.neonjs.jit.opt.IrPrinter.print(IrBuilder(cb, ints = true, elems = true).build())
                assertTrue(ir.contains("LoadSlot"), ir)
                cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("not compiled"))
                val exits = dev.mooner.neonjs.jit.Deopt.count.get()
                assertEquals("100,0", ctx.eval("[fill(100), fill(0)].join()").asString())
                assertEquals(exits, dev.mooner.neonjs.jit.Deopt.count.get(), "exits")
            }
    }

    @Test
    fun int32ArithmeticExitsWhereItLeavesTheRange() {
        // arithmetic of values the profiles saw as int32s stays on ints where an int is used (k ^= x here), exiting
        // before the instruction where the result is not an int32 or is -0; an ADD or `>>>` whose uses are all bitwise
        // wraps around instead
        val src = """
            var k = 0;
            function sum(n) { var s = 0; for (var i = 0; i < n; i++) { s += i; k ^= s } return s }
            function prod(a, b) { var p = a * b; k ^= p; return p }
            function rem(a, b) { return a % b }
            function neg(a) { var x = -a; k ^= x; return x }
            function dec(a) { var x = a - 1; k ^= x; return x }
            function inc(a) { var x = a; x++; k ^= x; return x }
            function hash(n) { var h = 0; for (var i = 0; i < n; i++) h = (h * 31 + i) | 0; return h }
            function bits(n) { var s = 0; for (var i = 0; i < n; i++) s = (s + ((i * i) ^ (i >>> 3))) | 0; return s }
            function shr(a) { return (a >>> 0) ^ 1 }
            function wrap(a, b) { return (a + b) | 0 }
            var z = v => Object.is(v, -0) ? '-0' : String(v);
            """.trimIndent()
        val warm = "for (var w = 0; w < 30; w++) { sum(10); prod(w, 3); rem(w, 7); neg(w + 1); dec(w); inc(w); hash(5); bits(5); shr(w); wrap(w, 2) }"
        val expr = "[sum(100), sum(100000), prod(6, 7), prod(0, -5), prod(-3, 0), prod(65536, 65536), prod(-2147483648, -1), rem(17, 5)," +
            " rem(5, 0), rem(-4, 2), rem(-2147483648, -1), rem(-7, 3), neg(5), neg(0), neg(-2147483648), dec(0), dec(-2147483648)," +
            " inc(41), inc(2147483647), hash(1000), bits(1000), shr(-1), shr(5), wrap(2147483647, 1), wrap(-2147483648, -1), k].map(z).join('|')"
        val expected = interpreted(src, "$warm; $expr")
        for (stress in intArrayOf(0, 2)) {
            JvmCompiler.DEOPT_STRESS = stress
            try {
                NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
                    .build().newContext().use { ctx ->
                        ctx.agent.config.tier2 = true
                        ctx.eval(src)
                        ctx.eval(warm)
                        for (n in listOf("sum", "prod", "rem", "neg", "dec", "inc", "hash", "bits", "shr", "wrap")) {
                            val cb: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                            if (stress == 0 && n in listOf("bits", "wrap")) {
                                val ir = dev.mooner.neonjs.jit.opt.IrPrinter.print(IrBuilder(cb, ints = true, elems = true).build())
                                assertTrue(ir.contains("wraps"), ir)
                            }
                            cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                            Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("$n not compiled"))
                        }
                        assertEquals(expected, ctx.eval(expr).asString())
                    }
            } finally {
                JvmCompiler.DEOPT_STRESS = 0
            }
        }
    }

    @Test
    fun invariantGuardsAndLoadsLeaveLoops() {
        // LICM: the callback's guard and the loads of Math.PI move before repeatf's loop; a load stays where the loop
        // stores into its slot, or calls a function, or does not read it on every iteration; their exits resume at the
        // loop header (a callback of another function, none at all on a loop run zero times)
        val src = """
            function radius(r) { return 0.5 * r * r * Math.PI }
            function repeatf(n, block) { var s = 0; for (var i = 0; i < n; i++) s += block(i); return s }
            function writes(o, n) { var s = 0; for (var i = 0; i < n; i++) { s += o.x; o.x = i } return s }
            var K = { v: 1 };
            function bump() { K = { v: K.v + 1 } }
            function calls(n) { var s = 0; for (var i = 0; i < n; i++) { s += K.v; if (i === 5) bump() } return s }
            function sometimes(o, n) { var s = 0; for (var i = 0; i < n; i++) if (o) s += o.p; return s }
            class P { constructor(x) { this.x = x } twice() { return this.x * 2 } }
            function viaMethod(p, n) { var s = 0; for (var i = 0; i < n; i++) s += p.twice(); return s }
            Number.prototype.self = function () { return this };
            function wrappers(n) { var a = []; for (var i = 0; i < n; i++) a.push((5).self()); return a[0] === a[1] }
            """.trimIndent()
        val warm = "for (var w = 0; w < 30; w++) { repeatf(20, radius); writes({ x: 1 }, 5); calls(3); sometimes(w === 3 ? null : { p: 2 }, 5); viaMethod(new P(w), 5); wrappers(2) }"
        // a strict method's `this` moves with the loads through it; a sloppy one's (a new wrapper each call) does not
        val expr = "[repeatf(100, radius), repeatf(0, 5), repeatf(3, x => x), writes({ x: 1 }, 10), calls(10), sometimes(null, 5)," +
            " sometimes({ p: 3 }, 4), viaMethod(new P(4), 10), viaMethod({ twice: () => 1 }, 3), wrappers(3), (Math.PI = 3, repeatf(4, radius))].join('|')"
        val expected = interpreted(src, "$warm; $expr")
        for (stress in intArrayOf(0, 2)) {
            JvmCompiler.DEOPT_STRESS = stress
            try {
                NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
                    .build().newContext().use { ctx ->
                        ctx.agent.config.tier2 = true
                        ctx.eval(src)
                        ctx.eval(warm)
                        val moved = HashMap<String, List<String>>()
                        for (n in listOf("repeatf", "writes", "calls", "sometimes", "viaMethod", "wrappers")) {
                            val cb: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                            val g = IrBuilder(cb, ints = true, elems = true).build()
                            dev.mooner.neonjs.jit.opt.IrVerifier.verify(g)
                            moved[n] = g.blocks.mapNotNull { it.loopEntry }.flatMap { e -> e.insts.map { dev.mooner.neonjs.jit.opt.JsIr.name(it.op) } }
                            cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                            Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("$n not compiled"))
                        }
                        if (stress == 0) {
                            // (repeatf's callback is a parameter: its loop is copied, Unswitch, the closure tested before)
                            assertTrue(moved["repeatf"]!!.containsAll(listOf("ClosureEnv", "CheckEpoch", "GlobalObject", "LoadSlot", "CheckNumber")), "$moved")
                            assertFalse(moved["writes"]!!.contains("LoadSlot"), "$moved")
                            assertFalse(moved["calls"]!!.contains("LoadGlobalLex"), "$moved")
                            assertFalse(moved["sometimes"]!!.contains("LoadSlot"), "$moved")
                            // (strict code's `this` is the receiver itself)
                            assertTrue(moved["viaMethod"]!!.containsAll(listOf("CheckClosure", "LoadSlot")) && "InlineThis" !in moved["viaMethod"]!!, "$moved")
                            assertFalse(moved["wrappers"]!!.contains("InlineThis"), "$moved")
                        }
                        assertEquals(expected, ctx.eval(expr).asString())
                    }
            } finally {
                JvmCompiler.DEOPT_STRESS = 0
            }
        }
    }

    @Test
    fun runningLoopsEnterCodeWithInvariantsMovedOut() {
        // on-stack replacement at a header whose invariants LICM moved out (the inner loops: no call there) makes them
        // again from the registers; a guard failing there (the global object changed) resumes the loop in the interpreter
        val src = """
            function f(n) { var s = 0; for (var k = 0; k < 2; k++) { if (k === 1) install('f'); for (var i = 0; i < n; i++) s += Math.PI * (i % 3) } return s.toFixed(3) }
            function g(n, tag) { var s = 0; for (var k = 0; k < 2; k++) { if (k === 1) { install('g'); globalThis['extra' + tag] = k } for (var i = 0; i < n; i++) s += Math.E } return s.toFixed(3) }
            """.trimIndent()
        // the interpreter fills the caches and profiles first
        val warm = "f(100); g(100, 1)"
        val expr = "[f(20000), g(20000, 2)].join('|')"
        val expected = interpreted("function install() {}\n$src", "$warm; $expr")
        val tierUps = dev.mooner.neonjs.jit.Deopt.tierUps.get()
        var armed = false
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.agent.config.tier2 = true
                ctx.setFunction("install") { args ->
                    if (armed) {
                        val cb: CodeBlock = (ctx.eval(args[0].asString()).raw as JSClosure).code
                        val g = IrBuilder(cb, ints = true, elems = true).build()
                        assertTrue(g.blocks.any { it.loopEntry != null }, dev.mooner.neonjs.jit.opt.IrPrinter.print(g))
                        Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("not compiled"))
                    }
                    null
                }
                ctx.eval(src)
                ctx.eval(warm)
                armed = true
                // the loops start in T1 code that looks for the tier's code at its back edges
                for (n in listOf("f", "g")) {
                    val cb: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                    cb.baseline ?: JvmCompiler.compileAll(listOf(cb), CodeDefiners.default, tierUp = true)[0]!!.also { cb.baseline = it; cb.compiled = it }
                    cb.compiled = cb.baseline
                }
                assertEquals(expected, ctx.eval(expr).asString())
            }
        assertTrue(dev.mooner.neonjs.jit.Deopt.tierUps.get() - tierUps >= 2, "loops moved: ${dev.mooner.neonjs.jit.Deopt.tierUps.get() - tierUps}")
    }

    @Test
    fun quietCallsAreNotRecorded() {
        // bodies that cannot throw, call, loop or catch are entered without the frame's record of inlined calls; their
        // exits still give the call a frame, so an error thrown there after an exit has the callee in its stack
        val src = """
            function sq(x) { return x * x }
            function px(o) { return o.p.q }
            function sumSq(n) { var s = 0; for (var i = 0; i < n; i++) s += sq(i); return s }
            function readAll(a) { var s = 0; for (var i = 0; i < a.length; i++) s += px(a[i]); return s }
            function trace(a) { try { return readAll(a) } catch (e) { return e.name + ' ' + e.stack.split('\n').length } }
            var objs = []; for (var i = 0; i < 10; i++) objs.push({ p: { q: i } });
            """.trimIndent()
        val warm = "for (var r = 0; r < 30; r++) { sumSq(10); readAll(objs) }"
        val expr = "[sumSq(100), readAll(objs), trace(objs.concat([{ p: null }])), readAll([{ p: { q: 'x' } }, { q: 1, p: { q: 2 } }])].join('|')"
        val expected = interpreted(src, "$warm; $expr")
        for (stress in intArrayOf(0, 2)) {
            JvmCompiler.DEOPT_STRESS = stress
            try {
                NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
                    .build().newContext().use { ctx ->
                        ctx.eval(src)
                        ctx.eval(warm)
                        for (n in listOf("sumSq", "readAll")) {
                            val cb: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                            val ir = dev.mooner.neonjs.jit.opt.IrPrinter.print(IrBuilder(cb, ints = true, elems = true).build())
                            assertTrue(ir.contains(" quiet"), ir)
                            cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                            Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("$n not compiled"))
                        }
                        assertEquals(expected, ctx.eval(expr).asString())
                    }
            } finally {
                JvmCompiler.DEOPT_STRESS = 0
            }
        }
    }

    @Test
    fun loopsOfQuietCallsCanBeInterrupted() {
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.eval("function step(x) { return x + 1 } function spin(stop) { var i = 0; while (i !== stop) i = step(i) % 1000; return i }")
                ctx.eval("for (var r = 0; r < 20; r++) spin(5)")
                val cb: CodeBlock = (ctx.eval("spin").raw as JSClosure).code
                val ir = dev.mooner.neonjs.jit.opt.IrPrinter.print(IrBuilder(cb, ints = true, elems = true).build())
                assertTrue(ir.contains(" quiet"), ir)
                cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("spin not compiled"))
                val t = Thread { Thread.sleep(300); ctx.interrupt() }
                t.start()
                assertThrows(NeonInterruptedException::class.java) { ctx.eval("spin(-1)") }
                t.join()
                assertEquals(5, ctx.eval("spin(5)").asInt())
            }
    }

    @Test
    fun calleesOfTheOtherStrictnessAreInlined() {
        // a class method (strict) inlined into a sloppy function and a sloppy function into a strict one: their writes
        // through the helpers (sites that saw several shapes) fail as the callee's strictness says
        val src = """
            class Box { constructor(v) { this.v = v } set(v) { this.v = v; return v } }
            function viaStrict(o, v) { return o.set(v) }
            function sloppyW(o, v) { o.w = v; return v }
            function viaSloppy(o, v) { 'use strict'; const r = sloppyW(o, v); return r }
            function tryIt(f, o) { try { f(o, 7); return 'ok ' + JSON.stringify(o) } catch (e) { return e.name } }
            var boxes = [new Box(1), Object.assign(new Box(2), { a: 1 }), Object.assign(new Box(3), { b: 1 })];
            var plain = [{ w: 0 }, { a: 1, w: 0 }, { b: 1, w: 0 }];
            for (var r = 0; r < 30; r++) for (var k = 0; k < 3; k++) { viaStrict(boxes[k], r); viaSloppy(plain[k], r) }
            """.trimIndent()
        for (n in listOf("viaStrict", "viaSloppy")) assertTrue(irOf(src, n).contains("InlineEnter"), n)
        same(src, listOf("viaStrict", "viaSloppy"),
            "[tryIt(viaStrict, Object.freeze(new Box(1))), tryIt(viaSloppy, Object.freeze({ w: 1 })), tryIt(viaStrict, boxes[1]), tryIt(viaSloppy, plain[2])].join('|')")
    }

    @Test
    fun constructionsAreInlined() {
        // `new` of a constructor compiled inlined: classes (with a field, whose initializer runs first), functions, a body
        // returning an object or a primitive, an error thrown in the body (its stack names the constructor), an exit in
        // the body after a property was added (the interpreter finishes the construction: its result is `this`), at a
        // construction inlined in an inlined call too
        val src = """
            class P { constructor(x, y) { this.x = x; this.y = y } }
            class F { a = 1; constructor(x) { this.b = x + this.a } }
            function Fn(x) { this.v = x * 2 }
            function Ret(x) { this.v = x; if (x > 100) return { big: x }; return 5 }
            function Chk(x) { if (x < 0) throw new RangeError('neg ' + x); this.x = x }
            function Two(o) { this.a = 1; this.b = o.k + 1; this.c = 3 }
            function makeP(n) { var s = 0; for (var i = 0; i < n; i++) { var p = new P(i, i + 1); s += p.x * p.y } return s }
            function makeF(n) { var s = 0; for (var i = 0; i < n; i++) s += new F(i).b; return s }
            function makeFn(x) { return new Fn(x).v }
            function makeRet(x) { return JSON.stringify(new Ret(x)) }
            function makeChk(x) { try { return new Chk(x).x } catch (e) { return e.message + ' ' + e.stack.split('\n').length } }
            function makeTwo(o) { return JSON.stringify(new Two(o)) }
            function wrapTwo(x) { var t = new Two({ k: x }); return t }
            function viaWrap(x) { return JSON.stringify(wrapTwo(x)) }
            for (var r = 0; r < 40; r++) { makeP(3); makeF(3); makeFn(r); makeRet(r); makeChk(r); makeTwo({ k: r }); viaWrap(r) }
            """.trimIndent()
        val names = listOf("makeP", "makeF", "makeFn", "makeRet", "makeChk", "makeTwo", "viaWrap")
        // (makeChk's one is the error's)
        for (n in names) irOf(src, n).let { ir -> assertTrue(ir.contains("InlineEnter") && Regex(" NEW ").findAll(ir).count() == (if (n == "makeChk") 1 else 0), "$n: $ir") }
        // (what is only read is not made: MadeObjects)
        irOf(src, "makeP").let { ir -> assertTrue(!ir.contains("NewThis") && !ir.contains("NewInstance"), "makeP: $ir") }
        val expr = "[makeP(100), makeF(10), makeFn(2.5), makeRet(3), makeRet(500), makeChk(4), makeChk(-1), makeTwo({ k: 2 }), " +
            "makeTwo({ k: 'z' }), viaWrap(5), viaWrap('w')].join('|')"
        val expected = interpreted(src, expr)
        for (stress in intArrayOf(0, 2)) {
            JvmCompiler.DEOPT_STRESS = stress
            try {
                val (actual, runs) = withT2(src, names, expr)
                assertEquals(expected, actual, "stress $stress")
                assertTrue(runs > 0)
            } finally {
                JvmCompiler.DEOPT_STRESS = 0
            }
        }
    }

    /** Whether [ir] makes a derived class's object itself, or needs none (JsIr.NEW_THIS with the class, NEW_INSTANCE, HELD_OBJECT). */
    private fun madeInPlace(ir: String) = Regex("NewThis v\\d+, v\\d+|NewInstance v\\d+|HeldObject v\\d+").containsMatchIn(ir)

    @Test
    fun derivedConstructionsAreInlined() {
        // `new` of a derived class: its constructor's body compiled inlined, and at its super() the parent's (a class
        // or a function; a class's default constructor has no body), the object made for new.target and the two
        // bodies' properties added at once; new.target, a super() behind a condition, called twice or after `this`
        // was read, a body returning an object or a primitive, an error thrown by the parent (its stack names both
        // constructors), a class with fields, a parent replaced, a setter on the prototype, an object made not
        // extensible, and every exit forced (the interpreter finishes the constructions, their checks included)
        val src = """
            var run = f => { try { return f() } catch (e) { return e.name + '@' + String(e.stack).split('\n').slice(1, 4).map(l => (l.match(/at (?:new )?([\w.<>]+)/) || [0, '?'])[1]).join('<') } };
            var show = o => Object.keys(o).map(k => k + '=' + o[k]).join();
            class A { constructor(x) { this.x = x } get2() { return this.x * 2 } }
            class B extends A { constructor(x) { super(x); this.y = 1 } }
            class C extends B { constructor(x) { super(x + 1); this.z = this.x + this.y } }
            class F extends A { f1 = 5; constructor(x) { super(x); this.w = this.f1 + x } }
            class PF { p = 7; q; constructor() { this.r = this.p } } class DF extends PF { constructor() { super(); this.s = this.r + 1 } }
            class NT extends A { constructor(x) { super(x); this.nt = new.target === NT ? 'self' : new.target.name } }
            class Cond extends A { constructor(x) { if (x > 0) super(x); else super(-x); this.sign = x > 0 } }
            class Twice extends A { constructor(x) { super(x); if (x === 77) super(x) } }
            class Early extends A { constructor(x) { if (x === 77) this.q = 1; super(x) } }
            class Ret extends A { constructor(x) { super(x); if (x === 77) return { other: 1 }; if (x === 78) return 5 } }
            class Thrower { constructor(x) { if (x === 77) throw new RangeError('boom'); this.x = x } } class DT extends Thrower { constructor(x) { super(x); this.y = 2 } }
            function OldP(x) { this.x = x } OldP.prototype.old = true; class DO extends OldP { constructor(x) { super(x); this.y = 3 } }
            class Grow extends A { constructor(x) { super(x); if (x % 2) this.odd = 1; this.last = x } }
            class Swap extends A { constructor(x) { super(x); this.y = 1 } } class Other { constructor(x) { this.other = x } }
            class DefP { } class DD extends DefP { constructor(x) { super(); this.v = x } }
            var frozen = 0; class Fz extends A { constructor(x) { super(x); if (frozen) Object.preventExtensions(this); this.y = 1 } }
            function mb(x) { return new B(x) } function mc(x) { return new C(x) } function mf(x) { return new F(x) } function mdf() { return new DF() }
            function mnt(x) { return new NT(x) } function mcond(x) { return new Cond(x) } function mtw(x) { return new Twice(x) } function mea(x) { return new Early(x) }
            function mret(x) { return new Ret(x) } function mdt(x) { return new DT(x) } function mdo(x) { return new DO(x) } function mgr(x) { return new Grow(x) }
            function msw(x) { return new Swap(x) } function mdd(x) { return new DD(x) } function mfz(x) { return new Fz(x) }
            function sum(n) { var s = 0; for (var i = 0; i < n; i++) s += new B(i).x + new C(i).z; return s }
            class SA { constructor(x) { this.x = x } } class SB extends SA { constructor(x) { super(x); this.y = 1 } } function msb(x) { return new SB(x) }
            for (var w = 1; w < 60; w++) { mb(w); mc(w); mf(w); mdf(); mnt(w); mcond(w - 30); mtw(w); mea(w); mret(w); mdt(w); mdo(w); mgr(w); msw(w); mdd(w); mfz(w); sum(3); msb(w) }
            """.trimIndent()
        val names = listOf("mb", "mc", "mf", "mdf", "mnt", "mcond", "mtw", "mea", "mret", "mdt", "mdo", "mgr", "msw", "mdd", "mfz", "sum", "msb", "B", "C", "NT")
        // the derived body and its parent's at the `new` (no construction left to call), the parent's in the constructor itself
        for (n in listOf("mb", "mdo", "msb")) irOf(src, n).let { ir -> assertTrue(madeInPlace(ir) && !ir.contains("SUPER_CALL") && !ir.contains(" NEW "), "$n: $ir") }
        // (a parent only this class extends: its property and the class's own are one addition)
        irOf(src, "msb").let { ir -> assertTrue(Regex("AddSlots v\\d+, v\\d+, 1.0").containsMatchIn(ir), "one addition of both properties: $ir") }
        irOf(src, "B").let { ir -> assertTrue(madeInPlace(ir) && !ir.contains("SUPER_CALL"), "B: $ir") }
        irOf(src, "mdd").let { ir -> assertTrue(madeInPlace(ir) && !ir.contains("SUPER_CALL"), "mdd: $ir") }
        val expr = "[sum(50), show(mb(4)), mb(4) instanceof B, mb(4).get2(), show(mc(4)), mc(4) instanceof C, show(mf(4)), show(mdf()), show(mnt(1)), show(Reflect.construct(NT, [1], B))," +
            " Reflect.construct(NT, [1], B) instanceof B, show(Reflect.construct(B, [2], Other)), show(mcond(3)), show(mcond(-3)), show(mtw(5)), run(() => mtw(77)), show(mea(5)), run(() => mea(77))," +
            " show(mret(77)), run(() => mret(78)), show(mret(1)), show(mdt(1)), run(() => mdt(77)), show(mdo(1)), mdo(1).old, show(mgr(3)), show(mgr(4)), show(mdd(9)), mdd(9) instanceof DefP," +
            " (Object.setPrototypeOf(Swap, Other), show(msw(8))), msw(8) instanceof Swap, (Object.setPrototypeOf(Swap, A), show(msw(8)))," +
            " (Object.defineProperty(A.prototype, 'x', { set(v) { this._x = v }, get() { return this._x }, configurable: true }), show(mb(6))), mb(6).x, show(mc(6)), (delete A.prototype.x, show(mb(6)))," +
            " (frozen = 1, run(() => show(mfz(1)))), (frozen = 0, show(mfz(2))), sum(20), show(msb(3)), msb(3) instanceof SB].join(' | ')"
        val expected = interpreted(src, expr)
        for (stress in intArrayOf(0, 2)) {
            JvmCompiler.DEOPT_STRESS = stress
            try {
                val inlined = T2.inlinedCalls.get()
                val (actual, runs) = withT2(src, names, expr)
                assertEquals(expected, actual, "stress $stress")
                assertTrue(runs > 0)
                assertTrue(T2.inlinedCalls.get() - inlined >= 20, "constructions inlined")
            } finally {
                JvmCompiler.DEOPT_STRESS = 0
            }
        }
    }

    @Test
    fun classesWithoutConstructorsAreConstructedAsTheirParents() {
        // `new` of a derived class with neither a constructor nor instance elements: its parent's construction built
        // in place for it as new.target (the parent the interpreter saw, behind guards on the class and its parent):
        // a parent with or without a body, a function, a body that throws or returns another object, a parent
        // replaced or removed, a setter on the class's prototype; a class with a field, or one whose parent is a
        // derived class, is constructed as before
        val src = """
            var run = f => { try { return f() } catch (e) { return e.name } }, show = o => Object.keys(o).map(k => k + '=' + o[k]).join();
            class A { constructor(x, y) { this.x = x; this.y = y === undefined ? 'none' : y } m() { return this.x } }
            class D extends A { m2() { return this.x + 1 } } class E extends D { } class NoBody { } class DN extends NoBody { tag() { return 't' } }
            class WF { w = 5 } class DW extends WF { } class DF extends A { f = 9 } function Old(x) { this.o = x } class DO extends Old { }
            class Sw extends A { } class Other { constructor() { this.other = 1 } } class Thr { constructor(x) { if (x === 77) throw new RangeError('boom'); this.t = x } } class DT extends Thr { }
            class RetO { constructor(x) { if (x === 77) return { repl: 1 }; this.k = x } } class DR extends RetO { }
            function md(x, y) { return new D(x, y) } function me(x) { return new E(x) } function mdn() { return new DN() } function mdw() { return new DW() } function mdf(x) { return new DF(x) }
            function mdo(x) { return new DO(x) } function msw(x) { return new Sw(x) } function mdt(x) { return new DT(x) } function mdr(x) { return new DR(x) }
            function sum(n) { var s = 0; for (var i = 0; i < n; i++) s += new D(i, 1).x; return s }
            for (var w = 1; w < 60; w++) { md(w, w); me(w); mdn(); mdw(); mdf(w); mdo(w); msw(w); mdt(w); mdr(w); sum(3) }
            """.trimIndent()
        val names = listOf("md", "me", "mdn", "mdw", "mdf", "mdo", "msw", "mdt", "mdr", "sum")
        for (n in listOf("md", "mdn", "mdw", "mdo", "sum")) irOf(src, n).let { ir -> assertTrue(madeInPlace(ir) && !ir.contains(" NEW "), "$n: $ir") }
        for (n in listOf("me", "mdf")) irOf(src, n).let { ir -> assertTrue(ir.contains(" NEW "), "$n: $ir") }
        val expr = "[sum(40), show(md(1, 2)), md(1) instanceof D, md(3).m2(), show(md(4)), show(me(5)), me(5) instanceof E, show(mdn()), mdn().tag(), mdn() instanceof NoBody, show(mdw()), show(mdf(1))," +
            " show(mdo(2)), mdo(2) instanceof Old, show(mdt(1)), run(() => mdt(77)), show(mdr(1)), show(mdr(77)), mdr(77) instanceof DR, show(Reflect.construct(D, [7], Other))," +
            " (Object.setPrototypeOf(Sw, Other), show(msw(8))), msw(8) instanceof Sw, (Object.setPrototypeOf(Sw, null), run(() => msw(1))), (Object.setPrototypeOf(Sw, A), show(msw(8)))," +
            " (Object.defineProperty(D.prototype, 'x', { set(v) { this._x = v }, configurable: true }), show(md(6))), sum(3), (delete D.prototype.x, show(md(6))), sum(3)].join(' | ')"
        val expected = interpreted(src, expr)
        for (stress in intArrayOf(0, 2)) {
            JvmCompiler.DEOPT_STRESS = stress
            try {
                val (actual, runs) = withT2(src, names, expr)
                assertEquals(expected, actual, "stress $stress")
                assertTrue(runs > 0)
            } finally {
                JvmCompiler.DEOPT_STRESS = 0
            }
        }
    }

    @Test
    fun superPropertiesAreReadThroughTheirCache() {
        // `super.name` is read from the slot its site's cache saw on the home object's prototype (a method of the
        // parent: the call after it compiled inlined), in a method compiled inlined too (its home is its closure's):
        // a getter gets `this`, a method replaced, a prototype replaced, a key that became an accessor or went away
        val src = """
            var log = [], run = f => { try { return f() } catch (e) { return e.name } };
            class A { constructor(x) { this.x = x } f() { return this.x } get g() { return 'A.g:' + this.x } static s() { return 'A.s:' + this.name } set v(q) { log.push('A.v=' + q + '@' + this.x) } }
            class B extends A { f() { return super.f() + 1 } get g() { return 'B>' + super.g } static s() { return 'B>' + super.s() } h() { return super.missing } k() { return typeof super.f }
              m() { super.v = 5; return super.x } c(n) { return super[n]() } }
            class C extends B { f() { return super.f() + 100 } }
            var o = { __proto__: { p() { return 'proto.p:' + this.tag } }, tag: 'o', p() { return 'o>' + super.p() } };
            var b = new B(1), c = new C(2);
            function callF(q) { return q.f() } function sumF(n) { var s = 0; for (var i = 0; i < n; i++) s += b.f() + c.f(); return s }
            function getG(q) { return q.g } function statS(K) { return K.s() } function callP() { return o.p() } function misc(q) { return [q.h(), q.k(), q.m(), q.c('f')].join() }
            for (var w = 0; w < 60; w++) { callF(b); callF(c); sumF(3); getG(b); statS(B); callP(); misc(b) }
            """.trimIndent()
        val names = listOf("callF", "sumF", "getG", "statS", "callP", "misc")
        // B.prototype.f itself: the parent's method from its slot, its body in place; and in sumF, both levels in the loop
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).console(null).build().newContext().use { ctx ->
            ctx.eval(src)
            val f = IrPrinter(ctx, "B.prototype.f")
            assertTrue(Regex("GET_SUPER_BASE v\\d+\\n\\s+v\\d+ = LoadSlot").containsMatchIn(f) && !f.contains("GET_SUPER_PROP") && !f.contains(" CALL "), f)
            val sum = IrPrinter(ctx, "sumF")
            assertTrue(sum.contains("ClosureHome") && !sum.contains(" CALL ") && !sum.contains("GET_SUPER_PROP"), sum)
        }
        val expr = "[callF(b), callF(c), sumF(10), getG(b), getG(c), statS(B), statS(C), callP(), misc(b), log.join()," +
            " (A.prototype.f = function () { return this.x * 1000 }, callF(b)), callF(c), sumF(2), (A.prototype.f = function () { return this.x }, callF(b))," +
            " (Object.setPrototypeOf(B.prototype, { f() { return 'other' }, get g() { return 'og' } }), callF(b)), getG(b), callF(c), (Object.setPrototypeOf(B.prototype, A.prototype), callF(b)), sumF(2)," +
            " (Object.defineProperty(A.prototype, 'f', { get() { return () => 'getter:' + this.x }, configurable: true }), callF(b)), callF(c)," +
            " (delete A.prototype.f, run(() => callF(b))), run(() => sumF(1)), (Object.setPrototypeOf(o, null), run(callP))].join(' | ')"
        val expected = interpreted(src, expr)
        for (stress in intArrayOf(0, 2)) {
            JvmCompiler.DEOPT_STRESS = stress
            try {
                val (actual, runs) = withT2(src, names, expr)
                assertEquals(expected, actual, "stress $stress")
                assertTrue(runs > 0)
            } finally {
                JvmCompiler.DEOPT_STRESS = 0
            }
        }
    }

    /** The IR of the function [expr] evaluates to in [ctx]. */
    private fun IrPrinter(ctx: NeonContext, expr: String): String =
        dev.mooner.neonjs.jit.opt.IrPrinter.print(IrBuilder((ctx.eval(expr).raw as JSClosure).code, ints = true, elems = true).build())

    @Test
    fun constructionSitesOfSeveralConstructors() {
        // a site the feedback saw construct one constructor, then another (a global, as above): compiled again, it
        // constructs the other as a construction made as one (CodeBlock.t2Failed)
        val src = """
            var C = A, t, k;
            function build(n) { var s = 0; for (var i = 0; i < n; i++) s += new C(i).v; return s }
            function A(x) { this.v = x * 2 }
            class B { constructor(x) { this.v = x + 1 } }
            """.trimIndent()
        val warm = "for (var w = 0; w < 30; w++) build(20)"
        val expr = "t = 0; for (k = 0; k < 200; k++) { C = k % 2 ? A : B; t += build(10) } String(t)"
        val expected = interpreted(src, "$warm; $expr")
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.agent.config.tier2 = true
                ctx.eval(src)
                ctx.eval(warm)
                val cb: CodeBlock = (ctx.eval("build").raw as JSClosure).code
                cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("not compiled"))
                assertEquals(expected, ctx.eval(expr).asString())
                assertEquals(1, cb.t2Recompiles, "compiled again once")
                val ir = dev.mooner.neonjs.jit.opt.IrPrinter.print(IrBuilder(cb, ints = true, elems = true).build())
                assertTrue(ir.contains("IsClosure") && ir.contains("NEW ") && ir.contains("NewThis"), ir)
            }
    }

    @Test
    fun checksAndLoadsMadeOnce() {
        // a shape check of an object checked before, nothing that may change shapes between, is not made again, and a
        // slot read or written before is that value (KnownShapes); an object of the same shape given a property between
        // may be the same object, a store may write the slot read, a call may do anything: the checks are made again; a
        // property added to any object may hide one read from a prototype (the object added to may be that prototype)
        val src = """
            var root = { x: 1, canDelete: false }, mid = Object.create(root), deep = Object.create(mid);
            function shadowed(m, r, v) { var a = r.x; m.x = v; var b = r.x; return a + ',' + b }
            function guarded(op, s) { var before = s.canDelete; op.canDelete = true; var after = s.canDelete; return before + ',' + after }
            function len2(p) { return p.x * p.x + p.y * p.y }
            function P(x, y) { this.x = x; this.y = y }
            function lenP(p) { return p.x * p.x + p.y * p.y }
            function make(n) { var s = 0; for (var i = 0; i < n; i++) s += lenP(new P(i, 1)); return s }
            function addBoth(a, b) { var t = a.x; b.y = 1; a.z = 2; return t }
            function storeLoad(a, b) { a.x = 1; b.x = 2; return a.x }
            function viaCall(a, f) { var s = a.x; f(a); return s + a.x }
            function bump(o) { try { o.x = 10 } catch (e) {} }
            function keep(o) { try {} catch (e) {} }
            for (var r = 0; r < 40; r++) { len2({ x: r, y: 2 }); make(3); addBoth({ x: 1 }, { x: 2 }); storeLoad({ x: 0 }, { x: 0 }); viaCall({ x: 1 }, r % 2 ? keep : bump) }
            for (var r = 0; r < 40; r++) { shadowed(Object.create(root), deep, 1); guarded(Object.create(root), deep) }
            """.trimIndent()
        val ir = irOf(src, "len2", profiled = true)
        // p.x and p.y read once each, the second without a check, each value checked as a number once
        assertEquals(2, Regex("LoadSlot").findAll(ir).count(), ir)
        assertEquals(2, Regex("CheckNumber").findAll(ir).count(), ir)
        assertTrue(ir.contains("known=5"), ir)
        // the constructor's second property added without a check, its properties then read as the values added
        val mk = irOf(src, "make", profiled = true)
        // (and so the object is not made at all: MadeObjects)
        assertTrue(!mk.contains("AddSlot") && !mk.contains("NewInstance"), mk)
        assertFalse(mk.substringAfter(" loop\n").contains("LoadSlot"), mk)
        same(src, listOf("len2", "make", "addBoth", "storeLoad", "viaCall", "shadowed", "guarded"),
            "var o = { x: 5 }; var r1 = addBoth(o, o); var q = { x: 0 }; [len2({ x: 3, y: 4 }), make(10), r1, JSON.stringify(o), " +
                "storeLoad(q, q), viaCall({ x: 1 }, bump), viaCall({ x: 1 }, keep), addBoth({ x: 1 }, { x: 2 }), " +
                "shadowed(mid, deep, 9), guarded(mid, deep)].join('|')")
    }

    @Test
    fun loopsCopiedOnTheirCallback() {
        // a call of a parameter in a loop: the loop is copied on the closure the feedback names (Unswitch), the callee
        // inlined in one version, called in the other, so another callback runs with no exit and no compilation again;
        // as `new` too
        val src = """
            function repeatf(n, block) { var s = 0; for (var i = 0; i < n; i++) s += block(i); return s }
            function build(n, C) { var s = 0; for (var i = 0; i < n; i++) s += new C(i).v; return s }
            function dbl(x) { return x * 2 }
            function inc(x) { return x + 1 }
            function A(x) { this.v = x * 2 }
            class B { constructor(x) { this.v = x + 1 } }
            for (var w = 0; w < 30; w++) { repeatf(20, dbl); build(20, A) }
            """.trimIndent()
        for (n in listOf("repeatf", "build")) {
            val ir = irOf(src, n, profiled = true)
            assertEquals(2, Regex(" loop\n").findAll(ir).count(), ir)
            assertTrue(ir.contains("IsClosure") && !ir.contains("CheckClosure"), ir)
        }
        // (build's result is read after the construction as the feedback's objects: another constructor's exit there)
        val expr = "var t = 0; for (var k = 0; k < 200; k++) t += repeatf(10, k % 2 ? dbl : inc); String(t)"
        val expr2 = "var u = 0; for (var k = 0; k < 200; k++) u += build(10, k % 2 ? A : B); String(u)"
        val expected = interpreted(src, "$expr; $expr2")
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.agent.config.tier2 = true
                ctx.eval(src)
                val cbs = listOf("repeatf", "build").map { (ctx.eval(it).raw as JSClosure).code }
                for (cb in cbs) {
                    cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                    Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("not compiled"))
                }
                val exits = dev.mooner.neonjs.jit.Deopt.count.get()
                ctx.eval(expr)
                assertEquals(exits, dev.mooner.neonjs.jit.Deopt.count.get(), "no exit")
                assertEquals(0, cbs[0].t2Recompiles, "not compiled again")
                assertEquals(expected, ctx.eval(expr2).asString())
            }
    }

    @Test
    fun runningLoopsEnterTheCopyForAnotherCallback() {
        // on-stack replacement at the header of a loop copied on its callback tests the closure first: a loop running
        // with another callback than the one inlined goes on in the copy (in the inlined version, it would run the
        // inlined body for the wrong function)
        val src = """
            function f(n, block) { var s = 0; for (var i = 0; i < n; i++) { if (i === 100) install('f'); s += block(i) } return s }
            function dbl(x) { return x * 2 }
            function inc(x) { return x + 1 }
            """.trimIndent()
        val warm = "for (var w = 0; w < 30; w++) f(20, dbl)"
        val expr = "[f(5000, inc), f(5000, dbl)].join('|')"
        val expected = interpreted("function install() {}\n$src", "$warm; $expr")
        val tierUps = dev.mooner.neonjs.jit.Deopt.tierUps.get()
        var armed = false
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.agent.config.tier2 = true
                ctx.setFunction("install") { args ->
                    if (armed) {
                        val cb: CodeBlock = (ctx.eval(args[0].asString()).raw as JSClosure).code
                        val ir = dev.mooner.neonjs.jit.opt.IrPrinter.print(IrBuilder(cb, ints = true, elems = true).build())
                        assertEquals(2, Regex(" loop\n").findAll(ir).count(), ir)
                        Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("not compiled"))
                    }
                    null
                }
                ctx.eval(src)
                ctx.eval(warm)
                armed = true
                // the loop starts in T1 code that looks for the tier's code at its back edges
                val cb: CodeBlock = (ctx.eval("f").raw as JSClosure).code
                cb.baseline ?: JvmCompiler.compileAll(listOf(cb), CodeDefiners.default, tierUp = true)[0]!!.also { cb.baseline = it; cb.compiled = it }
                cb.compiled = cb.baseline
                assertEquals(expected, ctx.eval(expr).asString())
            }
        assertTrue(dev.mooner.neonjs.jit.Deopt.tierUps.get() - tierUps >= 1, "loops moved: ${dev.mooner.neonjs.jit.Deopt.tierUps.get() - tierUps}")
    }

    @Test
    fun runningNestedLoopsEnterTheTiersCode() {
        // on-stack replacement inside nested loops: LICM moved values out of the outer loop too (here the closure test
        // of the inner loop, copied on its callback), so an entry at the inner header makes the outer loop's entry block
        // again before its own; at the outer header, a register dead there (the inner counter) is not loaded
        val src = """
            function f(n, block) { var s = 0; for (var k = 0; k < 4; k++) { if (k === 1) install('f'); for (var i = 0; i < n; i++) s += block(i) } return s }
            function dbl(x) { return x * 2 }
            """.trimIndent()
        val warm = "for (var w = 0; w < 30; w++) f(20, dbl)"
        val expr = "String(f(3000, dbl))"
        val expected = interpreted("function install() {}\n$src", "$warm; $expr")
        val tierUps = dev.mooner.neonjs.jit.Deopt.tierUps.get()
        var armed = false
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.agent.config.tier2 = true
                ctx.setFunction("install") { args ->
                    if (armed) {
                        val cb: CodeBlock = (ctx.eval(args[0].asString()).raw as JSClosure).code
                        Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("not compiled"))
                    }
                    null
                }
                ctx.eval(src)
                ctx.eval(warm)
                armed = true
                val cb: CodeBlock = (ctx.eval("f").raw as JSClosure).code
                cb.baseline ?: JvmCompiler.compileAll(listOf(cb), CodeDefiners.default, tierUp = true)[0]!!.also { cb.baseline = it; cb.compiled = it }
                cb.compiled = cb.baseline
                assertEquals(expected, ctx.eval(expr).asString())
            }
        assertTrue(dev.mooner.neonjs.jit.Deopt.tierUps.get() - tierUps >= 1, "loops moved: ${dev.mooner.neonjs.jit.Deopt.tierUps.get() - tierUps}")
    }

    @Test
    fun nestedLoopsWithRegistersDeadAtTheirHeaders() {
        // on-stack replacement entries of nested loops whose headers have registers dead there (the inner counters) and
        // entry blocks made again: the exits of what is made again resume with those registers undefined
        val src = """
            function run(m, n) { let s = 0; for (let k = 0; k < m; k++) for (let i = 0; i < n; i++) s += Math.sqrt(i) * k; return s }
            function run3(m, n) { let s = 0; for (let k = 0; k < m; k++) for (let j = 0; j < 10; j++) for (let i = 0; i < n; i++) s += (i ^ j) * k; return s }
            for (let w = 0; w < 30; w++) { run(3, 20); run3(2, 20) }
            """.trimIndent()
        val expr = "[run(5, 300), run3(4, 300)].join()"
        val expected = interpreted(src, expr)
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.agent.config.tier2 = true
                ctx.eval(src)
                for (n in listOf("run", "run3")) {
                    val cb: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                    cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                    val code = T2.compile(cb, CodeDefiners.default) ?: fail("$n not compiled: ${T2.failureReasons.keys}")
                    assertTrue((code as dev.mooner.neonjs.jit.opt.T2Code).osrPcs.size >= 2, "$n: entries ${code.osrPcs.toList()}")
                    Jit.install(cb, code)
                }
                assertEquals(expected, ctx.eval(expr).asString())
            }
    }

    @Test
    fun functionsDefiningClasses() {
        // a class defined in the function compiled (MAKE_CLASS: its prototype and constructor, two values): methods,
        // accessors, fields, private and static elements, computed keys, a derived class calling up
        val src = """
            function make(n) { class P { constructor(x) { this.x = x } get dbl() { return this.x * 2 } } var s = 0; for (var i = 0; i < n; i++) s += new P(i).dbl; return s }
            function extend(n) { class A { f() { return 1 } } class B extends A { f() { return super.f() + 1 } } var s = 0; for (var i = 0; i < n; i++) s += new B().f(); return s }
            function elements(k) { class C { #p = 3; static s = 4; q = k; [k + 'm']() { return this.#p + C.s } static #t() { return 5 } static t() { return C.#t() } } var c = new C(); return [c[k + 'm'](), c.q, C.t(), typeof C, Object.getPrototypeOf(c) === C.prototype].join() }
            function anon(n) { var D = class { v() { return n } }; return new D().v() + (class {}).name }
            class Base { constructor(v) { this.v = v } }
            class Derived extends Base { constructor(v) { if (v < 0) throw new RangeError('neg'); super(v * 2); this.w = this.v + 1 } }
            class Twice extends Base { constructor() { super(1); super(2) } }
            class Early extends Base { constructor() { this.x = 1; super(1) } }
            function derived(n) { var s = 0; for (var i = 0; i < n; i++) s += new Derived(i).w; return s }
            function errors() { return [Twice, Early, Derived].map(C => { try { new C(-1); return 'ok' } catch (e) { return e.name } }).join() }
            """.trimIndent()
        val ctor = "Derived"
        same(src, listOf("make", "extend", "elements", "anon"), "[make(10), extend(5), elements('a'), anon(7)].join('|')")
        // a derived class's constructor (INIT_THIS_REG: `this` once super() returned), compiled itself
        same(src, listOf(ctor, "Twice", "Early", "derived"), "[derived(20), errors()].join('|')")
    }

    @Test
    fun runningLoopsEnterWithAValueInTwoRegisters() {
        // a value in two registers at a loop header, one of them dead there (a class's constructor: its binding and the
        // temporary MAKE_CLASS stored it in): on-stack replacement loads it from the live one. The loop runs as the
        // adaptive mode runs it, the interpreter entering the baseline, which holds nothing for the dead register (a
        // hole), then the tier's code: loaded after the binding, the hole was the constructor
        val src = """
            function f(n) {
              class P { constructor(x) { this.x = x } add(o) { return new P(this.x + o.x) } }
              let p = new P(0);
              for (let i = 0; i < n; i++) p = p.add(new P(1));
              return p.x
            }
            """.trimIndent()
        val expr = "var t = 0; for (var r = 0; r < 3; r++) t += f(60000); String(t)"
        val expected = interpreted(src, expr)
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(2).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.agent.config.tier2 = true
                ctx.eval(src)
                assertEquals(expected, ctx.eval(expr).asString())
            }
    }

    @Test
    fun charCodesReadInPlace() {
        // `s.charCodeAt(i)` of the builtin (CHECK_INTRINSIC): a string's code unit at an int index in place (a rope's
        // too), NaN past its ends; another receiver or index through the builtin's steps, another function an exit
        val src = """
            function hash(s) { var h = 0; for (var i = 0; i < s.length; i++) h = (h * 31 + s.charCodeAt(i)) | 0; return h }
            function at(s, i) { return s.charCodeAt(i) }
            var rope = 'abc'; for (var k = 0; k < 40; k++) rope = rope + 'xyz0123456789' + k;
            var odd = { charCodeAt: String.prototype.charCodeAt, toString() { return 'Q' } };
            var mine = { charCodeAt(i) { return 'own' + i } };
            for (var w = 0; w < 30; w++) { hash('hello' + w); at('abc', 1) }
            """.trimIndent()
        assertTrue(irOf(src, "hash", profiled = true).contains("CharCode"))
        same(src, listOf("hash", "at"),
            "[hash('hello world'), hash(rope), at('abc', 5), at('abc', -1), at('abc', '1'), at('abc', 1.5), at(odd, 0), at(mine, 2), at(rope, 3)].join()")
    }

    @Test
    fun functionsOfManyValuesAndLoopsRunTheTiersCode() {
        // a function with hundreds of values (a JVM local each, numbered by use) and loops entered with numbers, ints
        // and booleans in registers, some dead at the headers
        val body = (0 until 20).joinToString("\n") { k -> "      s = s * 1.0001 + a[(i + $k) % 7] - (s > 1e6 ? $k : 1); t = !t;" }
        val src = """
            function many(a, n) {
              var s = 0, t = true, h = 0;
              for (var i = 0; i < n; i++) {
            $body
                for (var j = 0; j < 3; j++) h = (h * 31 + j + (t ? 1 : 2)) | 0;
              }
              return s + ',' + t + ',' + h
            }
            var arr = [1.5, 2, 3, 4.25, 5, 6, 7];
            """.trimIndent()
        same(src, listOf("many"), "many(arr, 50)")
        val expected = interpreted(src, "many(arr, 3000)")
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(2).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.agent.config.tier2 = true
                ctx.eval(src)
                assertEquals(expected, ctx.eval("many(arr, 3000)").asString())
            }
    }

    @Test
    fun codePastWhatTheJvmCompilesIsSplit() {
        // a method of more than 8,000 bytes would run in the JVM's bytecode interpreter (HotSpot's
        // DontCompileHugeMethods): the tier splits `run` into methods under that size (MethodSplitter); with
        // -Dneonjs.jit.split=false it declines the block, which keeps its baseline
        val body = (0 until 400).joinToString("\n") { k -> "  s = s * 1.0001 + a[(i + $k) % 7] - (s > 1e6 ? $k : 1);" }
        val src = "function huge(a, i) { var s = 0;\n$body\n  return s }"
        val splits = T2.splits.get()
        if (T2.SPLIT) {
            same(src, listOf("huge"), "[huge([1, 2, 3, 4, 5, 6, 7], 3), huge([1e7, 2, 3, 4, 5, 6, 7], 0), huge(['a', 2, 3, 4, 5, 6, 7], 1)].join('|')")
            if (T2.MAX_CODE <= 8000) assertTrue(T2.splits.get() > splits, "not split")
            return
        }
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.eval(src)
                val cb: CodeBlock = (ctx.eval("huge").raw as JSClosure).code
                cb.baseline = JvmCompiler.compile(cb)!!
                assertNull(T2.compile(cb, CodeDefiners.default))
                assertTrue(T2.failureReasons.keys.any { it.contains("past what the JVM compiles") }, "${T2.failureReasons.keys}")
            }
    }

    /** A `try` that no path reaches: its handler goes with it (the registers it reads are stored nowhere). */
    @Test
    fun handlersOfCodeThatIsNotReached() {
        same(
            """
            function g(x) { if (x > 3) throw x; return x }
            function f(k, a) { let v = a, t = 0; for (let i = 0; i < 3; i++) { if (k) t += i; else { continue;
              try { v = 1; g(t) } catch (e) { t = 7; v = e } for (let j = 0; j < 2; j++) t++ } v = t * 2 } return v + t }
            """.trimIndent(),
            listOf("f"), "[f(1, 2.5), f(0, 1), f(0, 'x'), f(2, null)].join('|')",
        )
    }

    /** The IR of function [name] after [src] ran in the interpreter (its caches and profiles filled). */
    private fun irOf(src: String, name: String, profiled: Boolean = false): String =
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).console(null).build().newContext().use { ctx ->
            // (with the tier on, the interpreter profiles values)
            if (profiled) ctx.agent.config.tier2 = true
            ctx.eval(src)
            dev.mooner.neonjs.jit.opt.IrPrinter.print(IrBuilder((ctx.eval(name).raw as JSClosure).code, ints = true, elems = true).build())
        }
}
