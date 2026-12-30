package dev.mooner.neonjs

import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.jit.opt.TextComparison
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Generators and async functions compiled (docs/IR_NEUTRALITY.md, step 7): their code, the optimizing tier's baseline,
 * suspends where the interpreter would (yield, await, the generator's start) and resumes where a suspended activation
 * does, with what the resumption hands over (a value, a throw, a return); each case runs interpreted and compiled.
 */
class SuspendableJitTest {
    private val script = """
        function* counter(n) { let s = 0; for (let i = 0; i < n; i++) { const x = yield i; s += x | 0; } return s; }
        function* guarded() { try { yield 1; yield 2; } finally { log.push("finally"); } }
        function* delegate() { const r = yield* counter(2); yield r; }
        async function add(x) { const y = await x; const z = await Promise.resolve(y + 1); return z; }
        async function rejected() { const k = 5; try { await Promise.reject(new Error("no")); } catch (e) { return k + e.message; } }
        async function* agen() { yield 1; yield* [2, 3]; yield await 4; }
        // (a loop header at pc 0: a fresh frame starts at the start, not at the loop)
        async function loopFirst(x) { do { x++ } while (x < 10); return x }
        var log = [];
        function run() {
            const it = counter(4); let r = it.next(); const seen = [];
            while (!r.done) { seen.push(r.value); r = it.next(r.value * 10); }
            log.push(seen.join(",") + "=" + r.value);
            for (const v of guarded()) { log.push("v" + v); break; }
            const g = guarded(); g.next();
            try { g.throw(new Error("boom")); } catch (e) { log.push("caught " + e.message); }
            const d = delegate(); const ds = []; let dr = d.next();
            while (!dr.done) { ds.push(dr.value); dr = d.next(7); }
            log.push("delegate " + ds.join(","));
            return Promise.all([add(1), rejected(), (async () => { const o = []; for await (const v of agen()) o.push(v); return o.join(","); })(), loopFirst(3)])
                .then(v => log.join("|") + "|" + v.join("|"));
        }
        run();
    """.trimIndent()

    private val expected = "0,1,2,3=60|v1|finally|finally|caught boom|delegate 0,1,14|2|5no|1,2,3,4|10"

    private fun runIn(mode: ExecutionMode): String {
        val engine = NeonEngine.builder().executionMode(mode).build()
        return engine.newContext().use { ctx -> ctx.eval(script).await(5_000).asString() }
    }

    @Test
    fun forOfStepsGeneratorsAsTheirNextWould() {
        // for-of steps a generator whose next is the intrinsic one without its result objects (Iteration.stepValue):
        // a result yield* passes through is still read as it is (its getters run), a next of the instance's own is
        // called, an exception in the body ends the loop, and the return value is not read
        val src = """
            const log = [];
            function* plain() { yield 1; yield 2; return 'dropped'; }
            function* through() { let k = 0; yield* { [Symbol.iterator]() { return { next() { k++;
                return k > 2 ? { done: true, value: 'end' } : { get value() { log.push('value'); return k * 10 }, done: false } } } } } }
            function* throws() { yield 1; throw new Error('inside'); }
            const own = plain(); own.next = function () { log.push('own next'); return { done: true } };
            const out = [];
            for (const v of plain()) out.push(v);
            for (const v of through()) out.push(v);
            for (const v of own) out.push('never');
            try { for (const v of throws()) out.push(v); } catch (e) { out.push(e.message); }
            out.join(',') + '|' + log.join(',');
        """.trimIndent()
        val expected = "1,2,10,20,1,inside|value,value,own next"
        for (mode in ExecutionMode.values()) {
            val engine = NeonEngine.builder().executionMode(mode).build()
            assertEquals(expected, engine.newContext().use { it.eval(src).asString() }, "$mode")
        }
    }

    /**
     * Functions whose code is the same but for a constant string do not share a class where the code holds the string's
     * characters: a comparison would be with the other function's (GraphIdentity).
     */
    @Test
    fun constantStringsAreTheFunctionsOwn() {
        val texts = listOf("a", "b", "", "ab", "ba", "aab", "abb", "abcde", "abxde", "xbcde", "abcdx", "abcdef")
        val relations = listOf("<", ">", "<=", ">=")
        val src = buildString {
            append("const out = [], fs = [];\n")
            for (t in texts) {
                append("fs.push(function* (x) { yield x === '$t'; });\n")
                append("fs.push(function* (x) { switch (x) { case '$t': yield 1; break; case '$t!': yield 2; break; default: yield 0; } });\n")
                for (r in relations) append("fs.push(function* (x) { yield x $r '$t'; });\n")
            }
            append("const xs = [${texts.joinToString { "'$it', '$it!'" }}];\n")
            append("for (const f of fs) { let s = ''; for (let i = 0; i < 40; i++) { s = ''; for (const x of xs) s += Number(f(x).next().value); } out.push(s); }\n")
            append("out.join();")
        }
        fun run(mode: ExecutionMode, tier: Boolean) = NeonEngine.builder().executionMode(mode).optimizingTier(tier).build()
            .newContext().use { it.eval(src).asString() }
        val by = TextComparison.BY_CHARACTER
        val expected = run(ExecutionMode.INTERPRETER, false)
        try {
            // (as on HotSpot, and as on ART)
            for (n in listOf(1, 4)) {
                TextComparison.BY_CHARACTER = n
                for (tier in listOf(false, true)) assertEquals(expected, run(ExecutionMode.COMPILED, tier), "by $n, tier $tier")
            }
        } finally {
            TextComparison.BY_CHARACTER = by
        }
    }

    /** A loop at pc 0 the interpreter runs long goes on in the code compiled, where it is and not from the function's start. */
    @Test
    fun loopsAtTheStartGoOnWhereTheyAre() {
        val src = """
            var s = 0, log = [];
            async function count(n) { while (n--) s++; return s }
            async function waits(n) { while (n--) { s++; if (n % 5000 === 0) await n } return s }
            async function mixed(n, o) { while (--n) { o.x += n & 1; if (n === 7000) o = { x: o.x } } return o.x }
            (async () => {
                for (var r = 0; r < 3; r++) for (var f of [count, waits]) { s = 0; log.push(await f(20000)) }
                log.push(await mixed(20001, { x: 0 }), await mixed(20001, { x: 0.5 }));
            })()"""
        for (t2 in listOf(false, true)) for (threshold in intArrayOf(2, 200)) Programs.context(ExecutionMode.ADAPTIVE, threshold, t2).use { c ->
            c.eval(src)
            c.runJobs()
            assertEquals("20000 20000 20000 20000 20000 20000 10000 10000.5", c.eval("log.join(' ')").asString(), "t2=$t2, threshold $threshold")
        }
    }

    @Test
    fun functionsThatDifferInTheirConstantsHaveTheirOwnCode() {
        // the class of a baseline is shared by the identity of its graph (GraphIdentity), which named a constant by its
        // number only: the code has numbers written into it, and each of these got the first one's results
        val src = """
            function* g1(x) { yield x * 1.25; } function* g2(x) { yield x * 2.5; }
            function* g3() { yield 1.5 ^ "x"; } function* g4() { yield "7" ^ 1.5; } function* g5() { yield 7.5 ^ "x"; }
            async function s1(x) { await null; return x * 1.25; } async function s2(x) { await null; return x - 2.5; } async function s3(x) { await null; return x - 0.5; }
            (async () => { let last;
              for (let i = 0; i < 300; i++) last = [g1, g2, g3, g4, g5].map(g => g(3).next().value).concat(await s1(3), await s2(3), await s3(3));
              return last.join(); })()
        """
        for (mode in listOf(ExecutionMode.INTERPRETER, ExecutionMode.ADAPTIVE, ExecutionMode.COMPILED)) {
            val engine = NeonEngine.builder().executionMode(mode).build()
            assertEquals("3.75,7.5,1,6,7,3.75,0.5,2.5", engine.newContext().use { it.eval(src).await(5_000).asString() }, "$mode")
        }
    }

    @Test
    fun interpretedAndCompiledAgree() {
        assertEquals(expected, runIn(ExecutionMode.INTERPRETER))
        val before = T2.baselines.get()
        assertEquals(expected, runIn(ExecutionMode.COMPILED))
        // (the generators and async functions above, at least, compiled by the optimizing tier's pipeline)
        if (T2.SUSPENDABLE) assertTrue(T2.baselines.get() - before >= 6, "baselines: ${T2.baselines.get() - before} ${T2.baselineReasons.keys}")
        assertEquals(expected, runIn(ExecutionMode.ADAPTIVE))
    }
}
