package dev.mooner.neonjs.runtime

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class VmAgentTest {
    private fun agent(timeLimitMs: Long) = VmAgent(VmConfig().apply { maxExecutionMillis = timeLimitMs }).apply { startLimits() }

    @Test
    fun smallUnitsOfWorkStillReadTheClock() {
        // each call is too small to reach the instruction counters, but together they read the clock
        val a = agent(20)
        Thread.sleep(40)
        assertThrows<ExecutionTimeoutException> { repeat(VmAgent.CLOCK_EVERY.toInt() / 64) { a.work(64) } }
    }

    @Test
    fun aNativeLoopReadsTheClockAsItGoes() {
        val a = agent(20)
        Thread.sleep(40)
        assertThrows<ExecutionTimeoutException> { for (i in 0 until VmAgent.CLOCK_EVERY.toInt() * 2) a.workStep(i) }
    }

    @Test
    fun aRequestedInterruptStopsANativeLoop() {
        val a = agent(0)
        a.requestInterrupt()
        assertThrows<InterruptedExecutionException> { for (i in 0 until VmAgent.CLOCK_EVERY.toInt() * 2) a.workStep(i) }
    }

    @Test
    fun withinTheLimitsWorkRunsOn() {
        val a = agent(60_000)
        var steps = 0
        for (i in 0 until 1_000_000) {
            a.workStep(i)
            steps++
        }
        assertEquals(1_000_000, steps)
    }
}
