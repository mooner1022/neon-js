package dev.mooner.neonjs

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.jit.CodeDefiners
import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.JvmCompiler
import dev.mooner.neonjs.jit.opt.IrBuilder
import dev.mooner.neonjs.jit.opt.IrPrinter
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Calls of functions with default values, patterns and rest parameters, compiled inlined by both compilers. */
class ParameterInliningTest {
    private val src = """
        function def(a, b = 10, c = b + 1) { return a + b * c }
        function pat({ x, y: z = 5 }, k) { return x + z + k }
        function arrow({ x, y }) { return x - y }
        function rest(a, ...r) { return a + ':' + r.length + ':' + r.join('-') }
        function first(...r) { return r[0] }
        function keep(...r) { r.push('own'); return r }
        class C { constructor(a = 1, ...r) { this.a = a; this.n = r.length } }
        class D extends C { constructor(a, b = 7) { super(a, b, b); this.b = b } }
        function useDef(i) { return [def(i), def(i, 2), def(i, undefined, 3), def(i, null), def(), def(1, 2, 3, 4)].join() }
        function usePat(o, i) { return pat(o, i) + arrow(o) }
        function useRest(i) { return [rest(i), rest(i, 1), rest(i, 1, 'b', null), rest(), first(i), first()].join() }
        function useKeep(i) { var a = keep(i, 1), b = keep(i, 1); return a !== b && Array.isArray(a) && a.concat(b).join() }
        function useNew(i) { var c = new C(i, 1, 2), d = new D(i), e = new C(), f = new D(undefined, i); return [c.a, c.n, d.a, d.n, d.b, e.a, e.n, f.a, f.b].join() }
        function sum(n) { var s = 0; for (var i = 0; i < n; i++) s += def(i, i + 0.5) + first(i, 2) + pat({ x: i, y: 1 }, 1); return s }
        function attempt(f) { try { return String(f()) } catch (e) { return e.name + ':' + e.message + ':' + (e.stack || '').split('\n').slice(0, 3).map(l => l.trim()).join('/') } }
    """.trimIndent()
    private val users = listOf("useDef", "usePat", "useRest", "useKeep", "useNew", "sum")
    private val warm = "for (var r = 0; r < 60; r++) { useDef(r); usePat({ x: r, y: 2 }, r); useRest(r); useKeep(r); useNew(r) } sum(60);"
    private val expr = """
        [useDef(3), useDef('s'), usePat({ x: 1, y: 2 }, 3), usePat({ x: 1 }, 3), attempt(() => usePat(null, 1)), attempt(() => usePat(undefined, 1)),
         attempt(() => usePat({ get x() { throw new Error('getter') } }, 1)), useRest(4), useKeep(5), useNew(6), sum(50),
         (() => { try { return useDef({ valueOf() { throw new TypeError('valueOf') } }) } catch (e) { return e.message } })()].join('|')
    """.trimIndent()

    private fun run(mode: Int): String = NeonEngine.builder().executionMode(if (mode == 0) ExecutionMode.INTERPRETER else ExecutionMode.ADAPTIVE)
        .jitThreshold(1 shl 30).backgroundCompilation(false).console(null).build().newContext().use { ctx ->
            if (mode > 0) ctx.agent.config.tier2 = true
            ctx.eval(src)
            ctx.eval(warm)
            if (mode > 0) for (n in users) {
                val cb: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                val base = JvmCompiler.compile(cb)!!
                cb.baseline = base
                cb.compiled = base
                if (mode == 2) Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("$n not compiled: ${T2.failureReasons.keys}"))
            }
            ctx.eval(expr).asString()
        }

    @Test
    fun sameAsTheInterpreter() {
        val expected = run(0)
        assertEquals(expected, run(1), "baseline")
        assertEquals(expected, run(2), "optimizing tier")
        // every exit taken now and then: arguments and rest arrays as the interpreter goes on with them
        val before = JvmCompiler.DEOPT_STRESS
        try {
            for (n in intArrayOf(1, 2, 3)) {
                JvmCompiler.DEOPT_STRESS = n
                assertEquals(expected, run(1), "baseline, every ${n}th exit")
                assertEquals(expected, run(2), "optimizing tier, every ${n}th exit")
            }
        } finally {
            JvmCompiler.DEOPT_STRESS = before
        }
    }

    @Test
    fun theyAreInlined() {
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).console(null).build().newContext().use { ctx ->
            ctx.agent.config.tier2 = true
            ctx.eval(src)
            ctx.eval(warm)
            val ir = IrPrinter.print(IrBuilder((ctx.eval("sum").raw as JSClosure).code, ints = true, elems = true).build())
            assertFalse(Regex("\\bCALL\\b").containsMatchIn(ir), ir)
        }
    }
}
