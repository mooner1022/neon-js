package dev.mooner.neonjs

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.compiler.CodeUnit
import dev.mooner.neonjs.parser.FunctionKind
import dev.mooner.neonjs.runtime.PropSite
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier

/** Functions whose bytecode and tables are packed until they are first run ([CodeUnit.pack]). */
class PackedCodeTest {
    private val bytecode = CodeUnit::class.java.getDeclaredField("bytecode").also { it.isAccessible = true }

    private fun packed(cb: CodeBlock) = bytecode.get(cb) is ByteArray

    private fun NeonScript.function(name: String) = code.constants.filterIsInstance<CodeBlock>().first { it.name == name }

    @Test
    fun onlyWhatRunsIsUnpacked() {
        val e = NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).build()
        val s = e.compile("function used(o) { return o.a + inner(o); function inner(p) { return p.b } } function unused(o) { return o.a.b.c } used({ a: 1, b: 2 })")
        assertTrue(packed(s.function("used")) && packed(s.function("unused")))
        assertFalse(packed(s.code))
        e.newContext().use { assertEquals("3", it.eval(s).toString()) }
        assertFalse(packed(s.function("used")))
        assertTrue(packed(s.function("unused")))
        assertEquals(0, s.function("unused").constants.count { it is PropSite })
        val code = s.function("unused").code
        assertSame(code, s.function("unused").code)
        assertEquals(3, s.function("unused").constants.count { it is PropSite })
    }

    @Test
    fun errorsAreWhereTheyWere() {
        val src = "function f(o) {\n  let x = 1;\n\n  return o.first(\n    2).second(x);\n}\nfunction g(o) {\n  for (let i = 0; i < 3; i++) {\n    if (i === 2) throw new Error('here');\n  }\n}\n" +
            "class C { #p = 1; static read(o) { return o.#p } }\n"
        for (mode in ExecutionMode.entries) NeonEngine.builder().executionMode(mode).build().newContext().use { c ->
            c.eval(src, "t.js")
            fun thrown(js: String) = c.eval("try { $js; 'none' } catch (e) { e.message + ' @ ' + /t\\.js:\\d+:\\d+/.exec(e.stack) }").toString()
            assertEquals("o.first(...).second is not a function @ t.js:4:10", thrown("f({ first() { return {} } })"), "$mode")
            assertEquals("here @ t.js:9:24", thrown("g()"), "$mode")
            assertTrue(thrown("C.read({})").contains("@ t.js:12:"), "$mode")
            // (and from tables read before)
            assertEquals("here @ t.js:9:24", thrown("g()"), "$mode")
        }
    }

    /** A script's functions run for the first time in several contexts, each on a thread of its own, at once. */
    @Test
    fun contextsRunThemAtOnce() {
        val n = 120
        val src = buildString {
            for (i in 0 until n) append("function f$i(o, k) { o.x += $i; o['y' + k] = o.x; const g = (a) => a.x + Math.min(k, $i); return g(o) + o.y0 }\n")
            append("(function () { const o = { x: 0 }; let s = 0; ")
            for (i in 0 until n) append("s += f$i(o, ${i % 3}); ")
            append("return s })()")
        }
        for (mode in listOf(ExecutionMode.INTERPRETER, ExecutionMode.ADAPTIVE)) repeat(12) {
            val e = NeonEngine.builder().executionMode(mode).build()
            val s = e.compile(src)
            val expected = e.newContext().use { it.eval(src).toString() }
            val barrier = CyclicBarrier(4)
            val results = ConcurrentLinkedQueue<Any>()
            val threads = List(4) {
                Thread {
                    try {
                        e.newContext().use { c ->
                            barrier.await()
                            results.add(c.eval(s).toString())
                        }
                    } catch (t: Throwable) {
                        results.add(t)
                    }
                }
            }
            threads.forEach { it.start() }
            threads.forEach { it.join() }
            assertEquals(List(4) { expected }, results.toList(), "$mode")
        }
    }

    /** Unpacking that ended half way, out of stack say, goes on where it was. */
    @Test
    fun unpackingAgainKeepsWhatWasMade() {
        val cb = CodeBlock("f", FunctionKind.NORMAL)
        cb.constants = arrayOf("a", null, "g", 1.0)
        val sites = intArrayOf(CodeBlock.PROP_SITE, 1 shl 2 or CodeBlock.PRIVATE_SITE, 2 shl 2 or CodeBlock.GLOBAL_SITE)
        cb.unpacked(sites.copyOf(1))
        val first = cb.constants[0]
        assertEquals("a", (first as PropSite).key)
        cb.unpacked(sites)
        val all = cb.constants.copyOf()
        assertSame(first, all[0])
        cb.unpacked(sites)
        for (i in all.indices) assertSame(all[i], cb.constants[i])
    }

    /** Functions called for the first time where the stack ends, and then again where it does not. */
    @Test
    fun functionsFirstCalledAtTheEndOfTheStack() {
        val n = 300
        val src = buildString {
            append("const o = { x: 1, y: { z: 2 } }, fs = [];\n")
            for (i in 0 until n) append("fs.push(function (p) { const q = p.y; return Math.max(p.x, $i) + q.z + (() => p.x)() });\n")
            append("""
                let next = 0, wrong = 0;
                const check = (i) => { if (fs[i](o) !== Math.max(1, i) + 3) wrong++ };
                function deep() {
                    try { deep() } catch (e) {
                        if (next < fs.length) { const i = next++; try { check(i) } catch (e2) { if (!(e2 instanceof RangeError)) wrong++ } }
                        throw e;
                    }
                }
                try { deep() } catch (e) { if (!(e instanceof RangeError)) throw e }
                for (let k = 0; k < 3; k++) for (let i = 0; i < fs.length; i++) check(i);
                next + ' ' + wrong""")
        }
        for (mode in ExecutionMode.entries) NeonEngine.builder().executionMode(mode).build().newContext().use { c ->
            assertEquals("$n 0", c.eval(src).toString(), "$mode")
        }
    }
}
