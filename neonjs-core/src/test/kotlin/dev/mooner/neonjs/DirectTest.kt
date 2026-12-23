package dev.mooner.neonjs

import dev.mooner.neonjs.builtins.Direct
import dev.mooner.neonjs.builtins.StringBuiltins
import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.opt.IrBuilder
import dev.mooner.neonjs.jit.opt.IrPrinter
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.vm.JSClosure
import java.lang.reflect.Modifier
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Builtins the optimizing tier calls as static methods (builtins.Direct, JsIr.DIRECT). */
class DirectTest {
    private fun context(mode: ExecutionMode, threshold: Int, t2: Boolean = true): NeonContext {
        val ctx = NeonEngine.builder().executionMode(mode).jitThreshold(threshold).backgroundCompilation(false).console(null).build().newContext()
        ctx.agent.config.tier2 = t2
        return ctx
    }

    /** The interpreter's results in both tiers, wherever an exit is taken. */
    @Test
    fun asTheInterpreter() {
        val src = javaClass.getResource("/direct.js")!!.readText()
        fun run(mode: ExecutionMode, threshold: Int, t2: Boolean = true) = context(mode, threshold, t2).use { it.eval(src).asString() }
        val expected = run(ExecutionMode.INTERPRETER, 1)
        assertTrue(expected.lines().size >= 100, "${expected.lines().size} lines")
        assertEquals(expected, run(ExecutionMode.COMPILED, 1, t2 = false))
        val saved = Jit.DEOPT_STRESS
        try {
            for (stress in intArrayOf(0, 5)) {
                Jit.DEOPT_STRESS = stress
                assertEquals(expected, run(ExecutionMode.ADAPTIVE, 6), "deoptStress=$stress")
            }
        } finally {
            Jit.DEOPT_STRESS = saved
        }
        assertTrue(T2.failureReasons.keys.none { "VerifyError" in it }, T2.failureReasons.keys.toString())
    }

    /** Every entry names a public static method of its descriptor: the code generated links to it by name. */
    @Test
    fun entriesAreMethods() {
        val methods = Direct::class.java.methods.filter { Modifier.isStatic(it.modifiers) }.map { m ->
            m.name + m.parameterTypes.joinToString("", "(", ")") { if (it == String::class.java) "Ljava/lang/String;" else if (it == Double::class.java) "D" else it.name } +
                when (m.returnType) { String::class.java -> "Ljava/lang/String;"; Double::class.java -> "D"; Int::class.java -> "I"; Boolean::class.java -> "Z"; else -> m.returnType.name }
        }.toSet()
        for (e in Direct.entries) assertTrue(e.method + e.descriptor in methods, "$e ${e.descriptor}")
        assertEquals(Direct.entries.indices.toList(), Direct.entries.map { it.index })
    }

    /** The calls are the builtins' methods, none of them read by name nor called. */
    @Test
    fun inPlace() = context(ExecutionMode.ADAPTIVE, 1 shl 30).use { ctx ->
        ctx.eval("function f(s, n) { var r = 0; for (var i = 0; i < n; i++) { r += s.indexOf('c') + s.slice(1, 3).length; if (isNaN(r) || s.startsWith('x')) r = 0; r += Math.max(i, 2, 3) + parseInt('12') } return r } for (var k = 0; k < 40; k++) f('abcd', 20)")
        val ir = IrPrinter.print(IrBuilder((ctx.eval("f").raw as JSClosure).code, ints = true, elems = true).build())
        for (m in listOf("indexOf", "slice", "isNaN", "startsWith", "parseInt")) assertTrue(Regex("Direct.*$m").containsMatchIn(ir), "$m\n$ir")
        assertFalse(Regex("""\b(CALL|CALL_METHOD)\b""").containsMatchIn(ir), ir)
    }

    /** A builtin replaced after the code was made is the one called. */
    @Test
    fun replacedLater() = context(ExecutionMode.ADAPTIVE, 4).use { ctx ->
        ctx.eval("function f(s) { var r; for (var i = 0; i < 50; i++) r = s.slice(1) + isNaN(i) + Math.sign(-i); return r } for (var k = 0; k < 60; k++) f('abc')")
        assertEquals("bcfalse-1", ctx.eval("f('abc')").asString())
        ctx.eval("String.prototype.slice = function (n) { return 'mine' + n }")
        assertEquals("mine1false-1", ctx.eval("f('abc')").asString())
        ctx.eval("isNaN = function () { return 'x' }; Math.sign = function () { return 'y' }")
        assertEquals("mine1xy", ctx.eval("f('abc')").asString())
    }

    /** Strings of ASCII letters and digits compare in place as java.text.Collator has them. */
    @Test
    fun localeCompareIsTheCollators() {
        val collator = java.text.Collator.getInstance(java.util.Locale.ROOT)
        val rnd = java.util.Random(7)
        val chars = "abcxyzABCXYZ019" + "-_ ."
        repeat(60_000) {
            val limit = if (it % 4 == 0) chars.length else chars.length - 4
            fun word() = String(CharArray(rnd.nextInt(5)) { chars[rnd.nextInt(limit)] })
            val a = word()
            val b = if (rnd.nextInt(4) == 0) a.uppercase() else word()
            assertEquals(Integer.signum(collator.compare(a, b)).toDouble(), StringBuiltins.localeCompare(a, b), "'$a' '$b'")
        }
    }
}
