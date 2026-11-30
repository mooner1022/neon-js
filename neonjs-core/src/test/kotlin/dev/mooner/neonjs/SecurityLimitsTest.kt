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
}
