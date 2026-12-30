package dev.mooner.neonjs

import dev.mooner.neonjs.runtime.Attr
import dev.mooner.neonjs.runtime.NativeFunction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.TimeUnit

/**
 * An exception the engine did not expect of its own code, and one of the host's, in what the tiers compile in place:
 * calls inlined, handlers, loops over iterators, generators run for one another, the jobs of promises.
 */
class EngineFaultTest {
    /** `at(k)` calls [hit] at the place [armed], and gives `k` elsewhere: what is around it is compiled by then. */
    private class Places(mode: ExecutionMode, t2: Boolean, hit: () -> Nothing) : AutoCloseable {
        var armed = -1
        val context: NeonContext = NeonEngine.builder().executionMode(mode).jitThreshold(6).backgroundCompilation(false).console(null)
            .extension { realm ->
                realm.globalObject.defineOwn("at", NativeFunction(realm, "at", 1, { _, _, args, _ ->
                    if ((args[0] as Double).toInt() == armed) hit()
                    args[0]
                }), Attr.WC)
            }.build().newContext()

        init {
            context.agent.config.tier2 = t2
            context.eval(PROGRAM)
        }

        override fun close() = context.close()
    }

    private fun everywhere(hit: () -> Nothing, check: (Places, Int, String) -> Unit) {
        for ((mode, t2) in listOf(ExecutionMode.INTERPRETER to false, ExecutionMode.COMPILED to false, ExecutionMode.ADAPTIVE to false, ExecutionMode.ADAPTIVE to true)) {
            Places(mode, t2, hit).use { p ->
                repeat(60) { p.context.eval("go()") }
                for (k in 0 until PLACES) check(p, k, "$mode, tier2 $t2, place $k")
            }
        }
    }

    @Test
    @Timeout(120, unit = TimeUnit.SECONDS)
    fun noScriptRunsAfterAFault() {
        everywhere({ throw IndexOutOfBoundsException("Index 3 out of bounds for length 2") }) { p, k, where ->
            val c = p.context
            c.eval("log.length = 0")
            p.armed = k
            val e = assertThrows<NeonEngineFaultException>(where) { c.eval("go()") }
            p.armed = -1
            assertTrue(e.cause is IndexOutOfBoundsException, where)
            assertEquals("", c.eval("log.join()").asString(), where)
            // the context goes on, and nothing that was pending is run by it
            c.eval("0")
            assertEquals("", c.eval("log.join()").asString(), where)
            assertEquals("true", c.eval("log.length = 0; String(go() > 0)").asString(), where)
        }
    }

    /** What the host's code throws is caught where the script calls it, and rejects where that is a job of a promise. */
    @Test
    @Timeout(120, unit = TimeUnit.SECONDS)
    fun theHostsExceptionIsCaught() {
        everywhere({ throw dev.mooner.neonjs.vm.HostException(java.io.IOException("no file")) }) { p, k, where ->
            val c = p.context
            c.eval("log.length = 0")
            p.armed = k
            c.eval("go()")
            p.armed = -1
            val log = c.eval("log.join()").asString()
            assertEquals(1, log.split("caught HostError: no file").size - 1, "$where: $log")
            assertEquals("", c.eval("log.length = 0; go(); log.join()").asString(), where)
        }
    }

    private companion object {
        /** How many places [PROGRAM] has. */
        const val PLACES = 25

        /** Whatever a script could do after an exception at one of its places it writes to `log`; without one, nothing. */
        const val PROGRAM = """
            var log = [];
            function guard(f) {
                try { return f() } catch (e) { log.push('caught ' + e); return 1 } finally { if (log.length) log.push('finally') }
            }
            function closing(n, k) {
                var i = 0;
                return { [Symbol.iterator]() { return this }, next() { return { done: i >= n, value: k < 0 ? i++ : at(k) * 0 + i++ } },
                    return() { if (i < n) log.push('closed'); return {} } };
            }
            function inner(k) { return at(k) + 1 }
            function nested(k) { try { return inner(k) } finally { if (log.on) log.push('nested') } }
            function* leaf(k) { try { yield 1; yield at(k); yield 3 } finally { if (log.on) log.push('leaf') } }
            function* tree(d, k) { if (d == 0) yield* leaf(k); else { yield d; yield* tree(d - 1, k) } }
            class Base { constructor(k) { this.v = at(k) } get g() { return at(12) } }
            class Derived extends Base { x = at(11); constructor() { super(10) } }
            var proxy = new Proxy({}, { get: (t, p) => p == 'q' ? at(13) : undefined });
            async function waits(k) { await null; try { at(k); await 1; at(k + 1) } catch (e) { log.push('caught ' + e) } }
            function go() {
                var s = 1;
                s += guard(() => at(0));
                s += guard(() => inner(1));
                s += guard(() => nested(2));
                s += guard(() => { var t = 0; for (var i = 0; i < 5; i++) t += i == 3 ? at(3) : i; return t });
                s += guard(() => { var t = 0; for (var x of closing(4, -1)) t += x == 2 ? at(4) : x; return t });
                s += guard(() => { var t = 0; for (var x of closing(4, 5)) t += x; return t });
                s += guard(() => { var [a, b = at(6)] = closing(1, -1); return a + b });
                s += guard(() => [1, 2, 3].map(x => x == 2 ? at(7) : x).length);
                s += guard(() => [3, 1, 2].sort((a, b) => a == 1 ? at(8) - b : a - b).length);
                s += guard(() => { var t = 0; for (var x of tree(3, 9)) t += x; return t });
                s += guard(() => { var d = new Derived(); return d.v + d.x + d.g + proxy.q });
                s += guard(() => Array.from(closing(3, -1), x => x == 1 ? at(14) : x).length);
                s += guard(() => 'abc'.replace(/b/g, () => at(15)).length);
                s += guard(() => JSON.stringify({ a: { toJSON() { return at(16) } } }).length);
                Promise.resolve(1).then(() => at(17)).catch(e => log.push('caught ' + e));
                Promise.resolve({ then(f) { f(at(18)) } }).catch(e => log.push('caught ' + e));
                waits(19);
                (async () => { for await (var x of (async function* () { yield at(21) })()) s += x })().catch(e => log.push('caught ' + e));
                Promise.resolve(1).then(() => ({ get then() { return at(22) } })).catch(e => log.push('caught ' + e));
                (async () => { await null; return { get then() { return at(23) } } })().catch(e => log.push('caught ' + e));
                (async () => { await null; try { await { get then() { return at(24) } } } catch (e) { log.push('caught ' + e) } })();
                return s;
            }
        """
    }
}
