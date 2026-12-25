package dev.mooner.neonjs

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.jit.CodeDefiner
import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.JvmCodeDefiner
import dev.mooner.neonjs.jit.JvmCompiler
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.ClassNode
import kotlin.random.Random

/**
 * Functions whose code is larger than a JVM method that HotSpot compiles, or than any JVM method: both tiers split them
 * (JvmCompiler.split, T2.ROOMY), and they give what the interpreter gives.
 */
class LargeFunctionTest {
    /** Statements that need nothing but the function's variables, [j] telling one use from another. */
    private val groups = listOf<(Int) -> String>(
        { j -> "x = (x + i * ${j + 3}) % 1000003; if (x > ${j * 7}) s += x; else s -= 1;" },
        { j -> "o.a = o.b + x; o.b = (o.a + $j) % 77;" },
        { j -> "t[i & 7] = x + t[(i + $j) & 7] % 13; y = t[${j and 7}];" },
        { _ -> "s = (s + y * 0.5 + o.b) % 99991;" },
        { j -> "try { if ((i + $j) % 5 === 0) throw new RangeError('e' + x % 7); s += 2; } catch (e) { m = e.message; s += m.length; }" },
        { j -> "try { if (i % 4 === ${j and 3}) continue; s ^= 5; } finally { c++; }" },
        { j -> "for (var k$j = 0; k$j < 3; k$j++) { if (k$j === i % 3) continue; s += k$j * 0.25; }" },
        { j -> "switch ((i + $j) % 4) { case 0: s += 1; case 1: y++; break; case 2: m = 'two' + $j; break; default: x ^= 1; }" },
        { j -> "f = (function (v) { return function (w) { return v + w + $j; }; })(i); s += f(1) % 9;" },
        { j -> "for (var p$j in o) if (p$j !== 'b') c += p$j.length;" },
        { j -> "for (var q$j of [i, $j]) s += q$j % 3;" },
        { j -> "u[i & 3] = s; y += u[$j & 3] | 0;" },
        { j -> "if (c > ${4000 + j}) return 'early ' + [x, y, s, c, m].join();" },
        { j -> "m = m.length > 40 ? '' : m + String.fromCharCode(97 + $j % 26); s += m.charCodeAt(0) || 0;" },
        { j -> "{ let z = i * $j; const g = () => z++; g(); g(); s += z % 11; }" },
    )

    private fun function(name: String, size: Int, r: Random): String {
        val b = StringBuilder("function $name(k) { var o = { a: 1, b: 2, c: 3 }, x = 1, y = 2, s = 0, c = 0, m = 'm', f, t = [1, 2, 3, 4, 5, 6, 7, 8], u = new Float64Array(4);\n")
        b.append("for (var i = 0; i < k; i++) {\n")
        for (j in 0 until size) b.append(groups[r.nextInt(groups.size)](j)).append('\n')
        return b.append("}\nreturn [x, y, s, c, m, o.a, o.b, t.join(), u.join()].join('|'); }\n").toString()
    }

    /** Checks each class it defines: no method past what HotSpot compiles. */
    private class Checking : JvmCodeDefiner() {
        val large = ArrayList<String>()
        override fun define(name: String, bytes: ByteArray, parent: ClassLoader): Class<*> {
            for (m in ClassNode().also { ClassReader(bytes).accept(it, 0) }.methods) {
                val n = T2.codeLength(bytes, m.name)
                if (n > CodeDefiner.HOTSPOT_MAX) large.add("$name.${m.name}: $n")
            }
            return super.define(name, bytes, parent)
        }
    }

    private fun context(definer: CodeDefiner?) = NeonEngine.builder().executionMode(if (definer == null) ExecutionMode.INTERPRETER else ExecutionMode.ADAPTIVE)
        .jitThreshold(1 shl 30).backgroundCompilation(false).console(null).also { b -> definer?.let { b.codeDefiner(it) } }.build().newContext()

    private fun check(sizes: IntArray, seed: Int) {
        val r = Random(seed)
        val src = sizes.indices.joinToString("\n") { function("f$it", sizes[it], r) }
        val expr = sizes.indices.joinToString(",", "[", "].join(';')") { "f$it(0), f$it(1), f$it(50), f$it(50)" }
        val expected = context(null).use { it.eval(src); it.eval(expr).asString() }
        for (tier in 1..2) {
            val definer = Checking()
            context(definer).use { ctx ->
                ctx.eval(src)
                // (some calls interpreted: what the optimizing tier's code speculates on)
                for (i in sizes.indices) ctx.eval("f$i(3)")
                for (i in sizes.indices) {
                    val cb: CodeBlock = (ctx.eval("f$i").raw as JSClosure).code
                    val base = JvmCompiler.compile(cb, definer) ?: fail("f$i of ${sizes[i]} not compiled")
                    cb.baseline = base
                    cb.compiled = base
                    if (tier == 2) Jit.install(cb, T2.compile(cb, definer) ?: fail("f$i of ${sizes[i]} not compiled by T2: ${T2.failureReasons.keys}"))
                }
                assertEquals(expected, ctx.eval(expr).asString(), "tier $tier, seed $seed")
            }
            assertEquals(emptyList<String>(), definer.large, "tier $tier")
        }
    }

    @Test
    fun severalRegions() {
        for (seed in 1..6) check(intArrayOf(15, 30, 60, 120), seed)
    }

    @Test
    fun moreThanAJvmMethodHolds() = check(intArrayOf(700), 7)

    /** A function whose time goes into short loops of long bodies is compiled after some tens of calls. */
    @Test
    fun workCounts() {
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1000).backgroundCompilation(false).console(null).build().newContext().use { ctx ->
            ctx.eval(function("f", 60, Random(1)) + "function small(k) { var s = 0; for (var i = 0; i < k; i++) s += i; return s }")
            fun compiled(name: String) = (ctx.eval(name).raw as JSClosure).code.compiled != null
            ctx.eval("for (var n = 0; n < 5; n++) { f(20); small(20) }")
            assertFalse(compiled("f"))
            ctx.eval("for (var n = 0; n < 60; n++) { f(100); small(100) }")
            assertTrue(compiled("f"))
            // (neither calls nor work enough)
            assertFalse(compiled("small"))
        }
    }
}
