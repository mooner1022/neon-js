package dev.mooner.neonjs

import dev.mooner.neonjs.runtime.Agent
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** The agent of the calling thread, found without its thread-local (Agent.threadState). */
class ThreadStateTest {
    private fun context() = NeonEngine.builder().executionMode(ExecutionMode.INTERPRETER).console(null).build().newContext()

    /** More threads at once than there are slots: each finds its own, whoever has the slot, and none after leaving. */
    @Test
    fun threadsSharingSlots() {
        val n = 150
        val wrong = ConcurrentLinkedQueue<String>()
        val inside = CyclicBarrier(n)
        val threads = List(n) { k ->
            Thread {
                try {
                    context().use { ctx ->
                        ctx.setFunction("probe") { args ->
                            if (Agent.current.get() !== ctx.agent) wrong.add("$k: another thread's agent")
                            if (NeonContext.current() !== ctx) wrong.add("$k: another thread's context")
                            if (args[0].asInt() == 0) inside.await(60, TimeUnit.SECONDS)
                            args[0]
                        }
                        repeat(3) { ctx.eval("for (var i = 0; i < 50; i++) probe(i)") }
                    }
                    if (Agent.current.get() != null) wrong.add("$k: an agent after leaving")
                    if (NeonContext.current() != null) wrong.add("$k: a context after leaving")
                } catch (e: Throwable) {
                    wrong.add("$k: $e")
                    inside.reset()
                }
            }.also { it.start() }
        }
        threads.forEach { it.join() }
        assertTrue(wrong.isEmpty(), wrong.take(5).toString())
    }

    /** A context entered from another's host function is the current one until it returns; so on a thread whose id changes. */
    @Test
    fun nestedContexts() {
        val seen = ConcurrentLinkedQueue<Boolean>()
        val odd = object : Thread() {
            private var calls = 0L
            @Deprecated("") override fun getId(): Long = calls++
            override fun run() {
                context().use { a ->
                    context().use { b ->
                        b.setFunction("probe") { args -> seen.add(Agent.current.get() === b.agent && NeonContext.current() === b); args[0] }
                        a.setFunction("inner") { args ->
                            seen.add(Agent.current.get() === a.agent)
                            b.eval("probe(1) + probe(2)")
                            seen.add(Agent.current.get() === a.agent && NeonContext.current() === a)
                            args[0]
                        }
                        a.eval("inner(1); inner(2)")
                    }
                }
                seen.add(Agent.current.get() == null)
            }
        }
        odd.start()
        odd.join()
        assertEquals(List(9) { true }, seen.toList())
    }
}
