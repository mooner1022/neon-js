package dev.mooner.neonjs

import dev.mooner.neonjs.jit.Jit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Array builtins that move or look at the elements at once (JSArray.movable, onlyDense). */
class ArrayMovesTest {
    private fun run(mode: ExecutionMode, src: String): String {
        val ctx = NeonEngine.builder().executionMode(mode).jitThreshold(6).backgroundCompilation(false).console(null).build().newContext()
        ctx.agent.config.tier2 = true
        return ctx.use { it.eval(src).asString() }
    }

    /** `true` of an array-like that is no array takes the specification's steps: the same results as an array's. */
    @Test
    fun asTheSteps() {
        val src = """
            var out = [], P = Array.prototype, seed = 11;
            function rnd(n) { seed = (seed * 1103515245 + 12345) & 0x7fffffff; return (seed >> 8) % n; }
            function make(kind, like) {
                var o = like ? { length: 0 } : [], n = rnd(7);
                for (var i = 0; i < n; i++) if (kind !== 1 || rnd(3)) o[i] = kind === 2 ? 'v' + rnd(4) : rnd(3) ? rnd(5) : kind ? undefined : NaN;
                o.length = n + (kind === 1 ? rnd(2) : 0);
                return o;
            }
            function text(o) { if (o === null || typeof o !== 'object') return String(o); var s = o.length + ':'; for (var i = 0; i < o.length; i++) s += (i in o ? typeof o[i] + o[i] : '-') + ','; return s; }
            var ms = ['reverse', 'shift', 'unshift', 'splice', 'fill', 'indexOf', 'includes', 'pop', 'push', 'slice'];
            var bad = 0, done = 0;
            for (var t = 0; t < 6000; t++) {
                var kind = t % 3, at = seed, a = make(kind, false); seed = at; var b = make(kind, true);
                for (var step = 0; step < 4; step++) {
                    var m = ms[rnd(ms.length)], args = [], c = rnd(5);
                    for (var i = 0; i < c; i++) args.push(rnd(3) ? rnd(9) - 3 : rnd(2) ? 'v1' : undefined);
                    var x = P[m].apply(a, args), y = P[m].apply(b, args);
                    done++;
                    if (text(x === a ? 0 : x) !== text(y === b ? 0 : y) || text(a) !== text(b)) { bad++; if (out.length < 5) out.push(m + '(' + args + ') ' + text(a) + ' / ' + text(b)); }
                }
            }
            done + ' ' + bad + ' ' + out.join('; ')
        """
        for (mode in listOf(ExecutionMode.INTERPRETER, ExecutionMode.ADAPTIVE)) assertEquals("24000 0 ", run(mode, src))
    }

    /** The interpreter's results in the optimizing tier, wherever an exit is taken. */
    @Test
    fun asTheInterpreter() {
        val src = javaClass.getResource("/array-moves.js")!!.readText()
        val expected = run(ExecutionMode.INTERPRETER, src)
        assertTrue(expected.lines().size >= 300, "${expected.lines().size} lines")
        assertTrue("again true" in expected && expected.lines().count { it.startsWith("ok ") } == 2, expected.takeLast(300))
        val saved = Jit.DEOPT_STRESS
        try {
            for (stress in intArrayOf(0, 5)) {
                Jit.DEOPT_STRESS = stress
                assertEquals(expected, run(ExecutionMode.ADAPTIVE, src), "deoptStress=$stress")
            }
        } finally {
            Jit.DEOPT_STRESS = saved
        }
    }

    /** Arrays that grow or are copied at once count against the allocation budget. */
    @Test
    fun allocationLimit() {
        val policy = SandboxPolicy.builder().maxExecutionTime(20_000).maxAllocatedBytes(64L shl 20).build()
        for (body in listOf("a = a.concat(a)", "a.unshift.apply(a, b)", "keep.push(a.slice())", "a.splice(0, 0, ...b)", "keep.push(a.splice(0, 50000)); a = b.slice()")) {
            NeonEngine.builder().executionMode(ExecutionMode.INTERPRETER).sandbox(policy).console(null).build().newContext().use {
                val e = assertThrows(NeonResourceLimitException::class.java, { it.eval("var a = new Array(50000).fill(1), b = a.slice(), keep = []; for (;;) { $body }") }, body)
                assertTrue("llocat" in "$e" && "Out of memory" !in "$e", "$body: $e")
            }
        }
    }

    /** Elements at indices past the ints, which an array keeps among its properties, are elements to its methods too; Node.js 24's results. */
    @Test
    fun indicesPastTheInts() {
        val src = """
            var a = new Array(1, 2, 3); a[4294967290] = 'e'; a[4294967294] = 2; a.length = 4294967295;
            var r = [a.indexOf(2, 4294967290), a.indexOf(2, 1), a.lastIndexOf(2), a.includes(2, 4294967290), a.indexOf('e', 4294967280), a.at(-1), a.slice(-5).join('/')];
            var b = [1, 2, 3]; b.length = 4294967295; r.push(b.indexOf(3, -4294967294), b.indexOf(2, 4294967290), b.includes(undefined, 4294967290), b.indexOf(2, 2147483649));
            Array.prototype[4294967292] = 'P'; r.push(b.indexOf('P', 4294967290), b.includes('P', 4294967290), b.slice(-4).join('/')); delete Array.prototype[4294967292];
            var c = [5, 6]; Object.defineProperty(c, '4294967293', { get() { return 9; }, configurable: true, enumerable: true }); r.push(c.length, c.indexOf(9, 4294967290), Object.keys(c).join('/'), c[0], c.pop(), c.length); c.length = 2; r.push(c.join('/'), c.push(7), c.join('/'), c.reverse().join('/'), c.splice(0, 1).join('/'), c.length);
            var o = { 4294967290: 1, x: 2, 7: 3, 4294967295: 4 }; r.push(Object.keys(o).join('/')); var d = Object.freeze([1, 2]); try { 'use strict'; d[4294967290] = 1; } catch (e) { r.push(e.name); } r.push(d.length, d.indexOf(2));
            r.join()
        """
        for (mode in ExecutionMode.entries) assertEquals(
            "4294967294,1,4294967294,true,4294967290,2,e////2,2,-1,true,-1,4294967292,true,/P//,4294967294,4294967293,0/1/4294967293,5,9,4294967293,5/6,3," +
                "5/6/7,7/6/5,7,2,7/4294967290/x/4294967295,2,1", run(mode, src), "$mode")
    }
}
