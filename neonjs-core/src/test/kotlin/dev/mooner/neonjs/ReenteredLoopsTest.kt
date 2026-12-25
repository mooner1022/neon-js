package dev.mooner.neonjs

import dev.mooner.neonjs.jit.VmDeopt
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.jit.opt.T2Code
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Loops that leave the optimizing tier's code and enter it again at once (T2.REENTER), as they do on ART. */
class ReenteredLoopsTest {
    /** [test] with loops leaving as they do on ART, or, with [stress], at one turn in so many. */
    private fun <T> reentering(stress: Int = 0, test: () -> T): T {
        val saved = T2.REENTER
        val savedStress = T2.REENTER_STRESS
        T2.REENTER = true
        T2.REENTER_STRESS = stress
        try {
            return test()
        } finally {
            T2.REENTER = saved
            T2.REENTER_STRESS = savedStress
        }
    }

    /** The result of [src] in the interpreter, which its code with loops entered again gives too; how often they were. */
    private fun again(src: String, stress: Int = 0, threshold: Int = 100): Long = reentering(stress) {
        fun run(mode: ExecutionMode) = Programs.context(mode, threshold).use { ctx ->
            ctx.eval(src)
            ctx.runJobs()
            ctx.eval("String(result)").asString()
        }
        val expected = run(ExecutionMode.INTERPRETER)
        val before = VmDeopt.reentries.get()
        assertEquals(expected, run(ExecutionMode.ADAPTIVE), src)
        VmDeopt.reentries.get() - before
    }

    private fun few(n: Long, what: String) = assertTrue(n in 1..60, "$what: entered again $n times")

    /** One call that runs on: a function's loops, a loop around those of a call inlined, a script's, async functions' and generators'. */
    @Test
    fun oneCall() {
        val inner = "function inner(n) { let s = 0; for (let j = 0; j < n; j++) s = s + j | 0; return s }"
        few(again("function f(n) { let s = 0.5, t = 'x', o = { a: 1 }; for (let i = 0; i < n; i++) { s += i % 3; o.a ^= i; if (i % 100000 === 0) t += i } return [s, t, o.a] } var result = f(400000)"), "a loop")
        few(again("$inner function g(n) { let s = 0; for (let i = 0; i < n; i++) s = s * 3 + inner(1000) | 0; return s } for (let q = 0; q < 300; q++) g(3); var result = g(1000)"), "a loop around an inlined one")
        few(again("var result = 0; for (let i = 0; i < 400000; i++) result = result + i | 0"), "a script's")
        few(again("var result; async function h(n) { let s = 0; await 1; for (let i = 0; i < n; i++) { s = s + i | 0; if (i % 200000 === 0) await i } result = s } h(500000)"), "an async function's")
        few(again("function* k(n) { let s = 0; for (let i = 0; i < n; i++) { s = s + i | 0; if (i % 200000 === 0) yield s } return s } var result = []; for (const x of k(500000)) result.push(x)"), "a generator's")
    }

    /** The activation does not nest in itself, however often its loop leaves (it would overflow the thread's stack). */
    @Test
    fun doesNotNest() {
        val n = again("function f(n) { let s = 0; for (let i = 0; i < n; i++) s = s + i | 0; return s } f(10); f(10); f(10); var result = f(300000) + f(300000)", stress = 1, threshold = 2)
        assertTrue(n > 500000, "$n")
    }

    /** What is thrown after a loop was entered again goes to the handlers around it, with the stack it has. */
    @Test
    fun handlers() {
        val src = """
            function thrower(i) { if (i === 30000) throw new Error('at ' + i); return i }
            function f(n) { let s = 0, at = ''; try { for (let i = 0; i < n; i++) s = s + thrower(i) | 0 } catch (e) { at = e.message + e.stack.split('\\n').length } finally { s++ }
              for (let i = 0; i < 9000; i++) { try { if (i % 4000 === 3999) throw i; s++ } catch (e) { s += e } } return s + at }
            var result = f(40000);
        """
        assertTrue(again(src) > 0)
        assertTrue(again(src, stress = 2) > 10000)
    }

    /** The looks of a code's loops that say to leave it: ever fewer, some dozens in an hour of them. */
    @Test
    fun everMoreSeldom() = reentering {
        Programs.context(ExecutionMode.ADAPTIVE, 2).use { ctx ->
            ctx.eval("function f(n) { let s = 0; for (let i = 0; i < n; i++) s += i; return s } for (let i = 0; i < 20; i++) f(9)")
            val code = (ctx.eval("f").raw as JSClosure).code.compiled as T2Code
            var said = 0
            var last = 0
            for (i in 1..5_000_000) if (code.reenter()) {
                said++
                assertTrue(i <= 3 || i <= last * 3 / 2 + 1, "$last, then $i")
                last = i
            }
            assertTrue(said in 30..45, "$said")
        }
    }
}
