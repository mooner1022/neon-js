package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Capabilities whose resolving functions are made only where a program sees them ([dev.mooner.neonjs.vm.PromiseCapability]). */
class PromiseCapabilityTest {
    private fun log(src: String): String = ExecutionMode.entries.map { mode ->
        NeonEngine.builder().executionMode(mode).console(null).build().newContext().use { c ->
            c.eval("var log = [];\n$src")
            c.runJobs()
            c.eval("log.join(' ')").asString()
        }
    }.distinct().joinToString(" <> ")

    @Test
    fun functionsSeenAreOnePairPerCapability() {
        assertEquals("true true true 1 1  false", log("""
            var seen = [];
            var thenable = { then(a, b) { seen.push(a, b) } };
            Promise.resolve = x => x;
            Promise.race([thenable, thenable]);
            log.push(seen[0] === seen[2], seen[1] === seen[3], seen[0] !== seen[1], seen[0].length, seen[1].length, seen[0].name, 'prototype' in seen[0])"""))
    }

    @Test
    fun orderAndSettledOnce() {
        // the order Node gives: then, await, thenables, async generators, a subclass, capabilities settled twice
        assertEquals("sync t1 a1 first r:2 same t2 g1 1 t3 a2 h1 sub:5 t4 g2 end", log("""
            class P extends Promise {}
            Promise.resolve().then(() => log.push('t1')).then(() => log.push('t2')).then(() => log.push('t3')).then(() => log.push('t4')).then(() => 0).then(() => log.push('end'));
            (async () => { await null; log.push('a1'); await { then(r) { r() } }; log.push('a2') })();
            async function* g() { yield 'g1'; yield 'g2' }
            (async () => { for await (var x of g()) log.push(x) })();
            new Promise(r => r(Promise.resolve('h1'))).then(v => log.push(v));
            P.resolve(5).then(v => v).then(v => v).then(v => log.push('sub:' + v));
            log.push('sync');
            var w = Promise.withResolvers(); w.resolve('first'); w.reject('no'); w.resolve('later'); w.promise.then(v => log.push(v));
            var a = Promise.withResolvers(), b = Promise.withResolvers();
            a.resolve({ then(res, rej) { res(1); rej(2); throw 3 } }); a.reject(9); a.promise.then(v => log.push(v), e => log.push('r:' + e));
            b.reject(2); b.resolve(1); b.promise.then(v => log.push(v), e => log.push('r:' + e));
            var c = Promise.withResolvers(); c.resolve(c.promise); c.promise.catch(e => log.push(e instanceof TypeError ? 'same' : 'other'));"""))
    }

    @Test
    fun unhandledRejections() {
        val seen = ArrayList<String>()
        NeonEngine.builder().console(null).build().newContext().use { c ->
            c.agent.rejectionTracker = { p, handled -> seen.add("${(p as dev.mooner.neonjs.vm.JSPromise).result}:$handled") }
            c.eval("Promise.reject('a'); Promise.resolve().then(() => { throw 'b' }); var q = Promise.reject('c'); q.catch(() => 0); (async () => { throw 'd' })()")
            c.runJobs()
        }
        assertEquals("a:false c:false c:true d:false b:false", seen.joinToString(" "))
    }
}
