package dev.mooner.neonjs

import dev.mooner.neonjs.builtins.Direct
import dev.mooner.neonjs.builtins.OrderedTable
import dev.mooner.neonjs.builtins.GlobalBuiltins
import dev.mooner.neonjs.builtins.StringBuiltins
import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.opt.IrBuilder
import dev.mooner.neonjs.jit.opt.IrPrinter
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.runtime.NumberConv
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
        val methods = Direct::class.java.methods.filter { Modifier.isStatic(it.modifiers) }.map { it.name + org.objectweb.asm.Type.getMethodDescriptor(it) }.toSet()
        for (e in Direct.entries) if (!Direct.keyed(e.id)) assertTrue(e.method + e.descriptor in methods, "$e ${e.descriptor}")
        // (Map's and Set's of a key: a method of their table for each kind of key)
        val table = OrderedTable::class.java.methods.map { it.name + org.objectweb.asm.Type.getMethodDescriptor(it) }.toSet()
        for (k in listOf("I", "D", "Ljava/lang/String;", "Ljava/lang/Object;")) for (m in listOf("get($k)Ljava/lang/Object;", "has($k)Z", "set(${k}Ljava/lang/Object;)V")) assertTrue(m in table, m)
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
    fun localeCompareIsTheCollators() = context(ExecutionMode.INTERPRETER, 1).use { it.agent.enter { compareWords() } }

    private fun compareWords() {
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

    /** Short decimals are the numbers Java's own parser makes, whatever is around them. */
    @Test
    fun decimals() {
        val rnd = java.util.Random(3)
        fun same(a: Double, b: Double, s: String) = assertEquals(java.lang.Double.doubleToLongBits(a), java.lang.Double.doubleToLongBits(b), "'$s' $a $b")
        repeat(300_000) {
            val digits = 1 + rnd.nextInt(17)
            val sb = StringBuilder(when (rnd.nextInt(6)) { 0 -> "-"; 1 -> "+"; else -> "" })
            val point = if (rnd.nextInt(5) == 0) -1 else rnd.nextInt(digits + 1)
            for (i in 0 until digits) { if (i == point) sb.append('.'); sb.append('0' + if (rnd.nextInt(3) == 0) 0 else rnd.nextInt(10)) }
            if (point == digits) sb.append('.')
            val s = sb.toString()
            val v = java.lang.Double.parseDouble(s)
            same(v, NumberConv.stringToNumber(s), s)
            same(v, GlobalBuiltins.parseFloat(s), s)
            same(v, GlobalBuiltins.parseFloat(s + listOf("px", ".5", "-1", "e", "ex", " ", "+")[rnd.nextInt(7)].let { x -> if (x == ".5" && point < 0) "x" else x }), "$s...")
        }
        for (s in listOf("", ".", "-", "+", "-.", "+.", "1.2.3", "1-2", "--1", "1x", "1e", ". 1", "1 2")) assertTrue(NumberConv.stringToNumber(s).let { it.isNaN() || s.isEmpty() && it == 0.0 }, s)
        assertEquals(listOf(1.2, 1.0, 1.0, 12.5e3, Double.NaN, Double.NaN, 0.5, 3.0), listOf("1.2.3", "1-2", "1e", "12.5e3x", ".", "-", ".5.", "3.").map { GlobalBuiltins.parseFloat(it) })
        same(-0.0, NumberConv.stringToNumber("-0"), "-0")
        same(-0.0, GlobalBuiltins.parseFloat("-0.0"), "-0.0")
    }
}
