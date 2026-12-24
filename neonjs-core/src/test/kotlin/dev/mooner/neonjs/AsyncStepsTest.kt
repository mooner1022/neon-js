package dev.mooner.neonjs

import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Promises and async functions: what they do without the objects a program does not see (dev.mooner.neonjs.vm.Promises). */
class AsyncStepsTest {
    private fun run(mode: ExecutionMode, threshold: Int, t2: Boolean): String = Programs.context(mode, threshold, t2).use { c ->
        c.eval(javaClass.getResource("/async-steps.js")!!.readText())
        c.eval("var ended = false; all().then(() => { ended = true })")
        c.runJobs()
        assertTrue(c.eval("ended").asBoolean())
        c.eval("log.join('\\n')").asString()
    }

    /** The steps and their order, with builtins changed by the program too: Node.js 24's. */
    @Test
    fun stepsAsNode() {
        val expected = javaClass.getResource("/async-steps.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, run(ExecutionMode.INTERPRETER, 1, false))
        assertEquals(expected, run(ExecutionMode.COMPILED, 1, false))
        val saved = Jit.DEOPT_STRESS
        try {
            for (stress in intArrayOf(0, 5)) {
                Jit.DEOPT_STRESS = stress
                for (t2 in listOf(false, true)) assertEquals(expected, run(ExecutionMode.ADAPTIVE, 4, t2), "deoptStress=$stress, t2=$t2")
            }
        } finally {
            Jit.DEOPT_STRESS = saved
        }
    }

    /** A function called once whose loop awaits or yields is compiled: each resumption counts as a call. */
    @Test
    fun loopsOfAwaitsAreCompiled() {
        Programs.context(ExecutionMode.ADAPTIVE, 20, false).use { c ->
            c.eval("async function f() { for (var i = 0; i < 100; i++) await i } f(); function* g() { for (var i = 0; i < 100; i++) yield i } for (var x of g());")
            c.runJobs()
            for (f in listOf("f", "g")) assertNotNull((c.eval(f).raw as JSClosure).code.compiled, f)
        }
    }

    /** The frame of an async function that returned serves the next call (Agent.asyncPool), and holds nothing of the last. */
    @Test
    fun framesAreUsedAgain() {
        // (the tests run with -Dneonjs.framePool=true)
        Programs.context(ExecutionMode.ADAPTIVE, 4).use { c ->
            c.eval("""
                async function f(a, b) { var o = { a }, s = [a, b, this === globalThis, arguments.length, new.target]; await 0; return s.concat(o.a, b) }
                async function g(n) { return n ? await g(n - 1) + n : 0 }
                var h = async function (x) { var y; if (x) y = x; await x; eval('var z = 5'); return [y, z] };
                async function bad(x) { await 0; if (x & 1) throw x; return x }
                var log = [];
                async function run() {
                    for (var i = 0; i < 30; i++) log.push(JSON.stringify([await f(i, 'b'), await f({ i }), await f.call([]), await g(5), await h(i & 1), await bad(i).catch(e => 'e' + e)]));
                    var many = await Promise.all(Array.from({ length: 40 }, (_, i) => f(i, i)));
                    log.push(many.every((r, i) => r[0] === i && r[5] === i && r[6] === i));
                }
                run()""")
            c.runJobs()
            val lines = c.eval("log.join('\\n')").asString().lines()
            assertEquals(31, lines.size)
            for (i in 0 until 30) {
                val y = if (i and 1 == 1) "1" else "null"
                val last = if (i and 1 == 1) "\"e$i\"" else "$i"
                assertEquals("""[[$i,"b",true,2,null,$i,"b"],[{"i":$i},null,true,1,null,{"i":$i},null],[null,null,false,0,null,null,null],15,[$y,5],$last]""", lines[i])
            }
            assertEquals("true", lines[30])
            val pool = c.agent.asyncPool.take(c.agent.asyncPoolSize)
            assertTrue(pool.isNotEmpty())
            for (f in pool) assertTrue(f!!.slots.all { it == null } && f.args.isEmpty() && f.suspendValue == null && f.env == null, "${f.slots.toList()}")
        }
    }
}
