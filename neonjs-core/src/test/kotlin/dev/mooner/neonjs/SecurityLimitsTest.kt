package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * Operations that used to run far past the time limit or the allocation budget in one call: superlinear algorithms
 * with no check inside, and loops whose checks were left to the other side. Each must end, normally or with the
 * limit's exception, within a few times the limit.
 */
class SecurityLimitsTest {
    private fun ctx(policy: SandboxPolicy, mode: ExecutionMode = ExecutionMode.INTERPRETER, web: Boolean = false) =
        NeonEngine.builder().sandbox(policy).executionMode(mode).webGlobals(web).build().newContext()

    private fun timeLimit(ms: Long = 500) = SandboxPolicy.builder().maxExecutionTime(ms).build()

    /** Runs [code] and returns how long it took, whatever its outcome. */
    private fun timed(c: NeonContext, code: String): Long {
        val start = System.nanoTime()
        try {
            c.eval(code)
        } catch (_: NeonException) {
        }
        return (System.nanoTime() - start) / 1_000_000
    }

    private fun assertEndsWithin(withinMs: Long, code: String, policy: SandboxPolicy = timeLimit(), mode: ExecutionMode = ExecutionMode.INTERPRETER, web: Boolean = false) {
        ctx(policy, mode, web).use { c ->
            val ms = timed(c, code)
            assertTrue(ms < withinMs, "took $ms ms: $code")
        }
    }

    @Test
    @Timeout(120, unit = TimeUnit.SECONDS)
    fun manyDeclarationsInOneScopeParseInLinearTime() {
        val cases = listOf(
            "let s = ''; for (let i = 0; i < 40000; i++) s += 'let t' + i + ' = 0;'; (0, eval)(s)",
            "let s = '(function () {'; for (let i = 0; i < 80000; i++) s += 'let t' + i + ' = 0;'; (0, eval)(s + '})')",
            "let s = 'let {'; for (let i = 0; i < 40000; i++) s += 'a' + i + ','; eval(s + '} = {}')",
            // labels: nested ones, and many jumps to them
            "let s = ''; for (let i = 0; i < 900; i++) s += 'l' + i + ':'; eval(s + '{' + 'break l0;'.repeat(100000) + '}')",
            "let s = 'for (;;) {'; for (let i = 0; i < 900; i++) s += 'l' + i + ':'; eval(s + '{' + 'break;'.repeat(100000) + '}}')",
        )
        // Parsing is not under the time limit, so the bound is on the parse itself (each took 6 to 90 s).
        for (code in cases) assertEndsWithin(5000, code, timeLimit(60_000))
    }

    @Test
    @Timeout(120, unit = TimeUnit.SECONDS)
    fun numbersInOtherRadixesConvertInLinearTime() {
        val cases = listOf(
            "Number('0x' + 'f'.repeat(1e6))",
            "'0b' + '1'.repeat(4e6) == 1",
            "+('0o' + '7'.repeat(1.5e6))",
            "parseInt('f'.repeat(1e6), 16)",
            "parseInt('z'.repeat(1e6), 36)",
            "eval('0x' + 'f'.repeat(1e6))",
        )
        for (code in cases) assertEndsWithin(3000, code)
        ctx(timeLimit()).use { c ->
            val r = c.eval("""[Number('0x1fffffffffffff'), Number('0x20000000000001'), Number('0x' + 'f'.repeat(256)),
                parseInt('1'.repeat(64), 2), parseInt('0'.repeat(1e5) + '11', 3), 0x123456789abcdef, 0o7777777777777777777,
                Number('0x' + '0'.repeat(1e6) + 'ff')].join()""").asString()
            assertEquals("9007199254740991,9007199254740992,Infinity,18446744073709552000,4,81985529216486900,144115188075855870,255", r)
        }
    }
}
