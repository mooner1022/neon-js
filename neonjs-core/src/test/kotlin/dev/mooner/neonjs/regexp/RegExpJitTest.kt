package dev.mooner.neonjs.regexp

import dev.mooner.neonjs.ExecutionMode
import dev.mooner.neonjs.NeonEngine
import dev.mooner.neonjs.NeonTimeoutException
import dev.mooner.neonjs.SandboxPolicy
import dev.mooner.neonjs.jit.IsolatedCodeDefiner
import dev.mooner.neonjs.jit.JvmCodeDefiner
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.Random

/** Programs compiled to JVM code ([RegExpJit]) against the interpreter ([RegExpMatcher]). */
class RegExpJitTest {
    private val definer = JvmCodeDefiner()

    private fun RegExpMatcher.outcome(captures: Int, at: Int): String =
        try {
            if (!match(at)) "no" else (0 until captures).joinToString(" ") { "${start(it)}-${end(it)}" }
        } catch (_: RegExpStackOverflowError) {
            "overflow"
        }

    /** Matches [prog] at every position of every input both ways, each with one matcher for all positions and with a new one. */
    private fun compare(prog: RegExpProgram, code: RegExpCode, inputs: List<String>, what: String) {
        // where a search may start is worked out from the pattern: it finds what trying every position would
        val sticky = if (prog.flags and RegExpProgram.FLAG_STICKY != 0) null
        else RegExpProgram(prog.code, prog.captureCount, prog.registerCount, prog.groupNames, prog.flags or RegExpProgram.FLAG_STICKY, prog.stringGroups)
        for (s in inputs) {
            if (sticky != null) {
                val m = sticky.matcher(s)
                for (i in 0..s.length) {
                    var p = i
                    fun inPair() = prog.isUnicode && p > 0 && p < s.length && s[p].isLowSurrogate() && s[p - 1].isHighSurrogate()
                    var expected = m.outcome(prog.captureCount, p)
                    while (expected == "no" && p < s.length) {
                        do p++ while (inPair())
                        expected = m.outcome(prog.captureCount, p)
                    }
                    assertEquals(expected, prog.matcher(s).outcome(prog.captureCount, i)) { "$what searched in ($s) from $i" }
                }
            }
            val a = prog.matcher(s)
            val b = prog.matcher(s, null, code)
            for (i in 0..s.length) {
                val expected = a.outcome(prog.captureCount, i)
                assertEquals(expected, b.outcome(prog.captureCount, i)) { "$what on ${s.map { "%04x".format(it.code) }} ($s) at $i" }
            }
        }
    }

    private val inputs = listOf(
        "", "a", "ab", "aabbab", "foo.bar@example.com, x_1@y.org", "192.168.0.1 1.2.3 10.20.30.255", "key = \"va\\\"lue\"; k2=\"\"",
        "line1\nline2\r\nline3\u2028x", "KkſK sS ſ\u212A", "\uD83D\uDE00a\uD83D b\uDE00\uD83D\uDE00\uD83D\uDE01", "  \t\u00A0\uFEFFx ", "aaaaaaaaaaaaaaaaab",
        "2026-12-22T10:20:30Z", "<b>bold</b><i>it</i>", "ÀÉîöÿß", "abcabcabc abcabd", "((a)(b))", "-- 12e+5 .5 3.", "Ab aB AB ab", "ab12cd345",
    )

    @Test
    fun patterns() {
        val patterns = listOf(
            "[\\w.]+@\\w+\\.com", "\\b(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\b", "(\\w+)\\s*=\\s*\"([^\"]*)\"", "a.*?b|c+$", "^\\w+$", "(?:ab|c)*d?",
            "(?:\\w\\s?)+x", "(a*)*b", "(a|ab)(c|bcd)(d*)", "(?=(a+))a*b\\1", "(?!foo)\\w+", "(?<=\\$|k)\\w+", "(?<!a)b", "(\\w+) \\1", "\\s+$", "^\\s+|\\s+$", "[^]", "[]", "(?:)",
            "(z)((a+)?(b+)?(c))*", "(?:a{2,3}){1,2}?b", "(?:(a)|b)*", "\\B.\\B", ".", ".+", "\\S+", "\\D+\\d*", "(?<y>\\d{4})-(?<m>\\d\\d)", "<(\\w+)>.*?</\\1>", "[a-c]+(?=d)", "x*", "(x*)+$",
            "[\\uD83D]", "\\uD83D\\uDE00", "[\\uD83D\\uDE00]+", "k", "s+", "ſ", "[k-s]+", "[^k]+", "\\W+", "(?:.|\\n)*x", "\\d+(?:\\.\\d+)?(?:e[+-]?\\d+)?", "(?<=(\\d+)(\\d+))\\w", "(?=(\\w)+)\\w\\1",
            "a+a", "a*ab", "[ab]*b", "(?:[ab]+,?)*", "a+?b", "\\w+\\b", "(?=a+)a", "(?!a+$)a", "(?:a+|b)+$", "\\d{3,}", "(?:\\d{2}){2}", "a{0}b", "(?:a?){3}b", "foo|bar|\\d+x", "(?:^|,)k", "(?:\\b|x)a", "(?=a)\\w|1", "(?<=a)b|c", "(?:a?b?)c", "(?:a|)b|$", "(?:é|s)t?",
        )
        var n = 0
        for (p in patterns) for (flags in listOf("", "i", "m", "s", "u", "iu", "y", "gimsuy", "v")) {
            val prog = try { RegExpEngine.compile(p, flags) } catch (_: RegExpSyntaxError) { continue }
            val code = RegExpJit.compile(prog, definer) ?: fail("/$p/$flags not compiled")
            compare(prog, code, inputs, "/$p/$flags")
            n++
        }
        assertTrue(n > 400, "$n")
    }

    /** A random pattern, small alphabets so that its parts overlap. */
    private fun pattern(r: Random, depth: Int): String {
        val atoms = listOf("a", "b", "c", "[ab]", "[^a]", "\\w", "\\W", "\\d", "\\s", "\\S", ".", "1", " ", "\\b", "\\B", "^", "$", "[^\\d ]", "\\uD83D\\uDE00", "[b\\uDE00]", "K", "\\1")
        fun atom(): String = if (depth == 0 || r.nextInt(3) > 0) atoms[r.nextInt(atoms.size)] else {
            val p = pattern(r, depth - 1)
            when (r.nextInt(7)) { 0 -> "(?:$p)"; 1 -> "(?=$p)"; 2 -> "(?!$p)"; 3 -> "(?<=$p)"; 4 -> "(?<!$p)"; else -> "($p)" }
        }
        fun term(): String {
            val a = atom()
            if (a.startsWith("\\b") || a.startsWith("\\B") || a == "^" || a == "$" || a.startsWith("(?=") || a.startsWith("(?!") || a.startsWith("(?<")) return a
            return a + listOf("", "", "", "*", "+", "?", "*?", "+?", "{2}", "{1,2}", "{0,3}?", "{2,}")[r.nextInt(12)]
        }
        return (0..r.nextInt(3)).joinToString("|") { (0..r.nextInt(4)).joinToString("") { term() } }
    }

    /** Patterns starting with a loop a search tries once in a run of its characters, and those that look like one. */
    @Test
    fun patternsStartingWithLoops() {
        val r = Random(20261223)
        val starts = listOf("\\d+", "\\w+", "(\\d{1,3})", "\\b(\\w{1,3})", "[a-c]{2}", "\\b\\d+", "(a{2,3})", "([^ ]+)", "\\b(a+)", "\\w{2,}", "((\\d{1,3}))\\b", "(\\w+)", "\\B\\w+", "a{1}", "\\b[a-z.]+")
        val follow = listOf("", "$", "\\.", "-", " ", "@\\w+", "\\.(\\d+)", "(?= )", "(?!\\.)", "(-|\\.)+", "[.@]\\1", "\\b", "(?<=\\w\\w) ", "K", "(?:\\.\\w+)*\\n")
        val chars = listOf("a", "b", "c", "K", "1", "2", "3", " ", ".", "-", "@", "\n", "é", "\uD83D\uDE00", "ab", "123", "12", "a.1")
        var n = 0
        for (a in starts) for (b in follow) for (flags in listOf("", "i", "u", "y", "m")) {
            val prog = try { RegExpEngine.compile(a + b, flags) } catch (_: RegExpSyntaxError) { continue }
            val code = RegExpJit.compile(prog, definer) ?: fail("/$a$b/$flags not compiled")
            compare(prog, code, List(8) { (0 until r.nextInt(16)).joinToString("") { chars[r.nextInt(chars.size)] } }, "/$a$b/$flags")
            n++
        }
        assertTrue(n > 1000, "$n")
    }

    /** One run is looked at once for each of the positions a sticky program is matched at, not to its end each time. */
    @Test
    fun longRunsAreNotScannedAgain() {
        val s = "7".repeat(200_000)
        for ((p, flags) in listOf("\\d{4}x" to "y", "\\d{1,3}x" to "y", "\\d+x" to "", "\\b\\d{2}x" to "", "[0-9]{4}-" to "")) {
            val prog = RegExpEngine.compile(p, flags)
            val m = prog.matcher(s, null, RegExpJit.compile(prog, definer))
            val start = System.nanoTime()
            if (flags == "y") for (i in s.indices) assertFalse(m.match(i)) else assertFalse(m.match(0))
            assertTrue(System.nanoTime() - start < 5_000_000_000L, "/$p/$flags")
        }
    }

    @Test
    fun randomPatterns() {
        val r = Random(20261222)
        val chars = listOf("a", "b", "c", "A", "k", "K", "\u212A", "1", "2", " ", "\n", "\uD83D\uDE00", "\uD83D", "\uDE00", "_", "é")
        var n = 0
        repeat(2500) { i ->
            val p = pattern(r, 2)
            val flags = listOf("", "i", "u", "iu", "m", "s", "y")[i % 7]
            val prog = try { RegExpEngine.compile(p, flags) } catch (_: RegExpSyntaxError) { return@repeat }
            val code = RegExpJit.compile(prog, definer) ?: return@repeat
            compare(prog, code, List(6) { (0 until r.nextInt(11)).joinToString("") { chars[r.nextInt(chars.size)] } }, "/$p/$flags")
            n++
        }
        assertTrue(n > 1500, "$n")
    }

    @Test
    fun loopsWithoutChoicePoints() {
        fun exclusive(p: String, flags: String = ""): Boolean {
            val code = RegExpEngine.compile(p, flags).code
            var pc = 0
            while (code[pc] != Op.SPLIT_GOTO_FIRST) pc += Op.size(code, pc)
            val next = pc + 2
            return RegExpJit.exclusive(code, next + code[pc + 1], next)
        }
        assertTrue(exclusive("\\d+\\."))
        assertTrue(exclusive("([^\"]+)\""))
        assertTrue(exclusive("\\w+"))
        assertTrue(exclusive("\\w+$"))
        assertTrue(exclusive("a+b", "i"))
        assertTrue(exclusive("(?=a+)b"))
        assertTrue(exclusive("\\w+\\n"))
        assertFalse(exclusive("\\w+1"))
        assertFalse(exclusive("a+A", "i"))
        assertFalse(exclusive("a+b*"))
        assertFalse(exclusive("a+\\b"))
        assertFalse(exclusive("(?:a+)+$"))
    }

    @Test
    fun limitsHold() {
        val before = RegExpJit.threshold
        RegExpJit.threshold = 0
        try {
            // exponential backtracking ends at the time limit, a match too deep with a RangeError, as interpreted
            for (src in listOf("/^(a+)+$/.test('a'.repeat(40) + 'b')", "/(?:a|a)*$/.test('a'.repeat(60) + 'b')", "/(x+x+)+y/.test('x'.repeat(60))")) {
                NeonEngine.builder().sandbox(SandboxPolicy.builder().maxExecutionTime(300).build()).console(null).build().newContext().use {
                    val start = System.nanoTime()
                    assertThrows(NeonTimeoutException::class.java, { it.eval(src) }, src)
                    assertTrue(System.nanoTime() - start < 5_000_000_000L)
                }
            }
            assertTrue(RegExpJit.made.get() > 0)
        } finally {
            RegExpJit.threshold = before
        }
    }

    @Test
    fun hotProgramsAreCompiled() {
        val prog = RegExpEngine.compile("(\\d+)-hot-(\\w+)", "")
        fun run(mode: ExecutionMode) = NeonEngine.builder().executionMode(mode).console(null).build().newContext().use {
            it.eval("var n = 0; for (var i = 0; i < 3000; i++) if (/(\\d+)-hot-(\\w+)/.exec('x' + i + '-hot-y')[1] === String(i)) n++; n").asInt()
        }
        assertEquals(3000, run(ExecutionMode.INTERPRETER))
        assertFalse(prog.jitAsked.get(), "the interpreter's mode makes no code")
        assertEquals(3000, run(ExecutionMode.ADAPTIVE))
        val end = System.nanoTime() + 10_000_000_000L
        while (prog.compiled == null && System.nanoTime() < end) Thread.sleep(10)
        assertNotNull(prog.compiled)
        assertEquals(3000, run(ExecutionMode.ADAPTIVE))
        // the class files Android's converters take
        assertNotNull(RegExpJit.compile(prog, IsolatedCodeDefiner()))
    }
}
