package dev.mooner.neonjs

import dev.mooner.neonjs.ext.WebNetwork
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/**
 * What a host function throws is a throw completion like the script's own, wherever the specifications say what becomes
 * of one: each program does the same with a `boom` of the host's as with one that throws an Error.
 */
class HostExceptionTest {
    private fun context(mode: ExecutionMode, t2: Boolean, host: Boolean, uncaught: MutableList<String>): NeonContext {
        val transport = object : WebNetwork.FetchTransport {
            override fun send(request: WebNetwork.Request, callback: WebNetwork.FetchCallback): WebNetwork.Cancellable = throw AssertionError("fetched")
        }
        val c = NeonEngine.builder().executionMode(mode).jitThreshold(4).backgroundCompilation(false).console(null).webGlobals(true)
            .extension { realm -> WebNetwork.install(realm, transport, null) }.build().newContext()
        c.agent.config.tier2 = t2
        c.setUncaughtErrorHandler { e, rejection -> uncaught.add((if (rejection) "rejection " else "exception ") + e.message!!.substringAfterLast(": ")) }
        c.setModuleLoader(MapModuleLoader(mapOf("bad.js" to "export var x = boom()", "late.js" to "await null; boom()", "good.js" to "export var x = 1")))
        if (host) c.setFunction("boom") { throw IllegalStateException("boom") } else c.eval("function boom() { throw new Error('boom') }")
        c.eval(PRELUDE)
        return c
    }

    /** What [code], the body of a function, does the first time and once compiled. */
    private fun outcome(mode: ExecutionMode, t2: Boolean, host: Boolean, code: String, runs: Int): String {
        val uncaught = ArrayList<String>()
        context(mode, t2, host, uncaught).use { c ->
            c.eval("function go() { $code }")
            var first: String? = null
            var last = ""
            repeat(runs) {
                uncaught.clear()
                last = try {
                    c.eval("log = []; go()")
                    c.runEventLoop(5_000)
                    ""
                } catch (e: NeonException) {
                    "to the host: ${e.message!!.substringAfterLast(": ")}; "
                } + c.eval("log.join('; ')").asString() + uncaught.joinToString("") { "; uncaught $it" }
                if (first == null) first = last
            }
            return if (first == last) last else "$first, and compiled: $last"
        }
    }

    @Test
    @Timeout(300, unit = TimeUnit.SECONDS)
    fun aHostExceptionIsAThrowCompletion() {
        val wrong = ArrayList<String>()
        for ((mode, t2) in listOf(ExecutionMode.INTERPRETER to false, ExecutionMode.COMPILED to false, ExecutionMode.ADAPTIVE to true)) {
            for (code in PROGRAMS.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("//") }) {
                val runs = if ("setInterval" in code) 1 else if (t2) 40 else 3
                val script = outcome(mode, t2, false, code, runs)
                assertTrue(script.isNotEmpty() && "is not defined" !in script, "$code: $script")
                val host = outcome(mode, t2, true, code, runs)
                if (host != script) wrong.add("$mode: $code\n    the script's: $script\n    the host's:   $host")
            }
        }
        assertEquals("", wrong.joinToString("\n"))
    }

    /** The rejection is the host's exception to the host, too. */
    @Test
    fun theRejectionKeepsTheException() {
        NeonEngine.builder().console(null).build().newContext().use { c ->
            val thrown = java.io.IOException("no file")
            c.setFunction("read") { throw thrown }
            for (code in listOf("new Promise(() => read())", "Promise.try(read)", "Promise.all({ [Symbol.iterator]: read })", "(async () => read())()", "import({ toString: read })")) {
                val p = c.eval(code)
                c.runJobs()
                assertSame(thrown, assertThrows<NeonException>(code) { p.await() }.cause, code)
            }
            // with no promise in between it reaches the host as before
            assertSame(thrown, assertThrows<NeonException> { c.eval("[1].map(read)") }.cause)
        }
    }

    class Members {
        var future: CompletableFuture<Int>? = null
        val ints = IntArray(1)
        fun run(r: Runnable) = r.run()
        fun take(f: CompletableFuture<Int>) { future = f }
    }

    /** An exception that goes through the host's own code, and JS under it, is still the one that was thrown. */
    @Test
    fun throughTheHostsCode() {
        NeonEngine.builder().console(null).hostAccess(HostAccess.ALL).build().newContext().use { c ->
            val h = Members()
            c["h"] = h
            c.setFunction("read") { throw IllegalStateException("no file") }
            c.setFunction("call") { it[0].to<Runnable>().run() }
            for (code in listOf("h.run(read)", "h.run(() => read())", "h.run(() => h.run(read))", "h.ints[0] = { valueOf: read }", "h.ints.fill({ valueOf: read })", "call(() => read())")) {
                assertEquals("java.lang.IllegalStateException: no file", c.eval("(() => { try { $code } catch (e) { return String(e) } })()").asString(), code)
                assertTrue(assertThrows<NeonException>(code) { c.eval(code) }.cause is IllegalStateException, code)
            }
            // a future made of a promise ends when its value does not convert
            c.eval("h.take(Promise.resolve({ valueOf: read }))")
            c.runJobs()
            val e = assertThrows<ExecutionException> { h.future!!.get(5, TimeUnit.SECONDS) }
            assertTrue(e.cause!!.cause is IllegalStateException, "$e")
        }
    }

    private companion object {
        const val PRELUDE = """
            var log = [];
            function show(e) {
                if (e instanceof SuppressedError) return 'suppressed(' + show(e.error) + ', ' + show(e.suppressed) + ')';
                if (e instanceof AggregateError) return 'aggregate(' + e.errors.map(show) + ')';
                if (e instanceof TypeError) return 'TypeError';
                if (e instanceof Error) return e.message;
                return typeof e == 'function' ? 'function' : JSON.stringify(e);
            }
            function say(p) { if (!(p instanceof Promise)) log.push('no promise'); p.then(v => log.push('fulfilled ' + show(v)), e => log.push('rejected ' + show(e))) }
            function tried(f) { try { log.push('returned ' + show(f())) } catch (e) { log.push('threw ' + show(e)) } }
            // an object with the getter [name] that throws
            function getting(name, o) { return Object.defineProperty(o || {}, name, { get: boom, configurable: true }) }
            // iterators of 1, 2, 3, with [o]'s methods for their own
            function list(o) { var i = 0; return { [Symbol.iterator]() { return this }, next() { return { done: i >= 3, value: ++i } }, return() { log.push('closed'); return {} }, ...o } }
            function later(o) { var i = 0; return { [Symbol.asyncIterator]() { return this }, next() { return Promise.resolve({ done: i >= 3, value: ++i }) }, return() { log.push('closed'); return {} }, ...o } }
            class Sub extends Promise {}
        """

        /** One a line. */
        const val PROGRAMS = """
            // the Promise constructor
            say(new Promise(boom))
            say(new Promise(() => boom()))
            say(new Promise((resolve, reject) => { boom() }))
            say(new Promise(f => { f(1); boom() })); boom
            log.push('closed'); new Promise(f => { f(1); boom() }).then(v => log.push(v))
            say(new Sub(boom))
            say(new Promise(f => f(getting('then'))))
            say(new Promise(f => f({ then: boom })))
            tried(() => new Promise(f => { try { boom() } finally { log.push('finally') } }) instanceof Promise)
            new Promise(boom)
            say(Promise.resolve(getting('then')))
            say(Promise.resolve({ then: boom }))
            tried(() => Promise.resolve(getting('constructor', Promise.resolve(1))))
            say(Promise.try(boom))
            say(Promise.try(x => boom(x), 1))
            say(Sub.try(boom))
            say(Promise.try(() => getting('then')))
            say(Promise.withResolvers().promise.constructor.try(boom))
            // its reactions
            say(Promise.resolve(1).then(boom))
            say(Promise.reject(1).then(null, boom))
            say(Promise.reject(1).catch(boom))
            say(Promise.resolve(1).finally(boom))
            say(Promise.reject(1).finally(boom))
            say(Promise.resolve(1).finally(() => ({ then: boom })))
            say(Sub.resolve(1).then(boom))
            say(Sub.resolve(1).finally(boom))
            say(Promise.resolve(1).then(() => getting('then')))
            tried(() => getting('constructor', Promise.resolve(1)).then(x => x))
            tried(() => getting('then', Promise.resolve(1)).catch(x => x))
            // its combinators
            for (var k of ['all', 'allSettled', 'any', 'race']) say(Promise[k]({ [Symbol.iterator]: boom }))
            for (var k of ['all', 'allSettled', 'any', 'race']) say(Promise[k](getting(Symbol.iterator)))
            for (var k of ['all', 'allSettled', 'any', 'race']) say(Promise[k](list({ next: boom })))
            for (var k of ['all', 'allSettled', 'any', 'race']) say(Promise[k](list({ next: () => getting('done') })))
            for (var k of ['all', 'allSettled', 'any', 'race']) say(Promise[k](list({ next: () => getting('value', { done: false }) })))
            for (var k of ['all', 'allSettled', 'any', 'race']) say(Promise[k](getting('next', list())))
            for (var k of ['all', 'allSettled', 'any', 'race']) say(Promise[k]([getting('then'), 2]))
            for (var k of ['all', 'allSettled', 'any', 'race']) say(Promise[k]([{ then: boom }]))
            for (var k of ['all', 'allSettled', 'any', 'race']) say(Promise[k](list({ next: () => ({ done: false, value: getting('constructor', Promise.resolve(1)) }) })))
            for (var k of ['all', 'allSettled', 'any', 'race']) { class P extends Promise { static resolve(x) { boom() } } say(P[k](list())) }
            for (var k of ['all', 'allSettled', 'any', 'race']) { class P extends Promise { static resolve(x) { return { then: boom } } } say(P[k](list())) }
            for (var k of ['all', 'allSettled', 'any', 'race']) { class P extends Promise { static resolve(x) { return { then() { throw 'first' } } } } boom; say(P[k](list({ return() { log.push('closed'); boom() } }))) }
            for (var k of ['all', 'allSettled', 'any', 'race']) { class P extends Promise {} getting('resolve', P); say(P[k](list())) }
            for (var k of ['allKeyed', 'allSettledKeyed']) if (Promise[k]) say(Promise[k](getting('a', {}))); else log.push('closed')
            for (var k of ['allKeyed', 'allSettledKeyed']) if (Promise[k]) say(Promise[k](Object.defineProperty({}, 'a', { get: boom, enumerable: true }))); else log.push('closed')
            for (var k of ['allKeyed', 'allSettledKeyed']) if (Promise[k]) say(Promise[k](new Proxy({}, { ownKeys: boom }))); else log.push('closed')
            // async functions
            say((async () => boom())())
            say((async () => { await null; boom() })())
            say((async (x = boom()) => x)())
            say((async ({ x }) => x)(getting('x')))
            say((async () => getting('then'))())
            say((async () => { try { await getting('then') } catch (e) { return 'caught ' + show(e) } })())
            say((async () => { try { await { then: boom } } catch (e) { return 'caught ' + show(e) } })())
            say((async () => { try { await getting('constructor', Promise.resolve(1)) } catch (e) { return 'caught ' + show(e) } })())
            say((async () => { try { return await boom() } finally { log.push('finally') } })())
            // async generators
            say((async function* () { boom() })().next())
            say((async function* () { yield getting('then') })().next())
            say((async function* () { yield { then: boom } })().next())
            say((async function* () { return getting('then') })().next())
            say((async function* () { yield 1 })().return(getting('then')))
            say((async function* () { yield 1 })().return({ then: boom }))
            say((async function* () { yield 1 })().return(getting('constructor', Promise.resolve(1))))
            var g = (async function* () { yield 1 })(); say(g.next()); say(g.return(getting('constructor', Promise.resolve(1)))); say(g.next())
            var g = (async function* () { try { yield 1 } finally { boom() } })(); say(g.next()); say(g.return(2)); say(g.next())
            var g = (async function* () { yield 1 })(); say(g.next()); say(g.next()); say(g.return(getting('constructor', Promise.resolve(1)))); say(g.next())
            say((async function* () { yield* { [Symbol.asyncIterator]: boom } })().next())
            say((async function* () { yield* later({ next: boom }) })().next())
            say((async function* () { yield* list({ next: boom }) })().next())
            say((async function* () { yield* list({ next: () => getting('done') }) })().next())
            say((async function* () { yield* list({ next: () => getting('value', { done: false }) }) })().next())
            say((async function* () { yield* list({ next: () => ({ done: false, value: getting('constructor', Promise.resolve(1)) }) }) })().next())
            say((async function* () { yield* list({ next: () => ({ done: false, value: getting('then') }) }) })().next())
            var g = (async function* () { yield* list({ throw: boom }) })(); say(g.next()); say(g.throw(1))
            var g = (async function* () { yield* list({ return: boom }) })(); say(g.next()); say(g.throw(1))
            var g = (async function* () { yield* list({ return: boom }) })(); say(g.next()); say(g.return(1))
            var g = (async function* () { yield* getting('return', list({ return: 0 })) })(); say(g.next()); say(g.return(1))
            var g = (async function* () { yield* getting('throw', list()) })(); say(g.next()); say(g.throw(1))
            // for await
            say((async () => { for await (var x of { [Symbol.asyncIterator]: boom }); })())
            say((async () => { for await (var x of later({ next: boom })); })())
            say((async () => { for await (var x of later({ next: () => ({ then: boom }) })); })())
            say((async () => { for await (var x of later()) boom() })())
            say((async () => { for await (var x of later({ return: boom })) throw 'first' })())
            say((async () => { for await (var x of getting('return', later({ return: 0 }))) throw 'first' })())
            say((async () => { for await (var x of later({ return: () => ({ then: boom }) })) throw 'first' })())
            say((async () => { for await (var x of later({ return: boom })) break })())
            say((async () => { for await (var x of later({ return: boom })) return 1 })())
            say((async () => { for await (var x of list({ next: boom })); })())
            say((async () => { for await (var x of list()) boom() })())
            say((async () => { for await (var x of list({ return: boom })) throw 'first' })())
            say((async () => { for await (var x of list({ return: boom })) break })())
            say((async () => { for await (var x of [getting('then')]); })())
            say((async () => { for await (var x of list({ next: () => ({ done: false, value: getting('constructor', Promise.resolve(1)) }) })); })())
            say((async () => { for await (var x of list({ next: () => ({ done: false, value: Promise.reject('first') }), return: boom })); })())
            // iterators closed
            tried(() => { for (var x of list()) boom() })
            tried(() => { for (var x of list({ return: boom })) throw 'first' })
            tried(() => { for (var x of getting('return', list({ return: 0 }))) throw 'first' })
            tried(() => { for (var x of list({ return: boom })) break })
            tried(() => { for (var x of list({ return: boom })) return 1 })
            tried(() => { for (var x of list({ next: boom })); })
            tried(() => { var [a] = list({ return: boom }) })
            tried(() => { var [a = boom()] = list({ next: () => ({ done: false }) }) })
            tried(() => { var o = Object.defineProperty({}, 'a', { set() { throw 'first' } }); [o.a] = list({ return: boom }) })
            tried(() => { var o = Object.defineProperty({}, 'a', { set: boom }); [o.a] = list() })
            tried(() => { for (var x of list({ return: boom })) for (var y of list({ return: boom })) throw 'first' })
            tried(() => { for (var x of list()) for (var y of list()) boom() })
            tried(() => Array.from(list(), boom))
            tried(() => Array.from(list({ return: boom }), () => { throw 'first' }))
            tried(() => new Map(list()))
            tried(() => new Map(list({ next: () => ({ done: false, value: getting('0', []) }) })))
            tried(() => new Map(list({ next: () => ({ done: false, value: 1 }), return: boom })))
            tried(() => Object.fromEntries(list({ next: () => ({ done: false, value: getting('1', []) }) })))
            tried(() => Object.fromEntries(list({ return: boom })))
            tried(() => Object.groupBy(list(), boom))
            tried(() => Object.groupBy(list({ return: boom }), () => { throw 'first' }))
            tried(() => { class S extends Set { add() { boom() } } new S(list()) })
            tried(() => { class S extends Set { add() { throw 'first' } } new S(list({ return: boom })) })
            tried(() => Math.sumPrecise(list({ next: () => ({ done: false, value: 'x' }), return: boom })))
            tried(() => new Set([1]).isSupersetOf({ size: 1, has() {}, keys: () => list({ return: boom }) }))
            tried(() => { function* g() { try { yield 1 } finally { boom() } } for (var x of g()) throw 'first' })
            tried(() => { function* g() { try { yield 1 } finally { boom() } } for (var x of g()) break })
            tried(() => { function* g() { yield* list({ return: boom }) } var i = g(); i.next(); i.return(1) })
            tried(() => { function* g() { yield* list({ return: boom }) } var i = g(); i.next(); i.throw(1) })
            // iterator helpers
            for (var k of ['map', 'filter', 'flatMap', 'forEach', 'some', 'every', 'find']) tried(() => Iterator.from(list())[k](boom).next())
            for (var k of ['map', 'filter', 'flatMap', 'forEach', 'some', 'every', 'find']) tried(() => Iterator.from(list({ return: boom }))[k](() => { throw 'first' }).next())
            tried(() => Iterator.from(list()).reduce(boom))
            tried(() => Iterator.from(list({ return: boom })).reduce(() => { throw 'first' }))
            tried(() => Iterator.from(list()).take({ valueOf: boom }))
            tried(() => Iterator.from(list({ return: boom })).take({ valueOf() { throw 'first' } }))
            tried(() => Iterator.from(list({ return: boom })).drop(-1))
            tried(() => Iterator.from(list({ return: boom })).take(1).return())
            tried(() => { var i = Iterator.from(list({ return: boom })).flatMap(() => list({ return: boom })); i.next(); i.return() })
            tried(() => Iterator.from(list()).flatMap(() => list({ next: boom })).next())
            tried(() => Iterator.concat(list({ next: boom })).next())
            tried(() => { if (!Iterator.zip) boom(); Iterator.zip([list(), list({ next: boom }), list()]).next() })
            tried(() => { if (!Iterator.zip) boom(); Iterator.zip([list({ return: boom }), list({ next() { throw 'first' } }), list({ return: boom })]).next() })
            tried(() => { if (!Iterator.zip) boom(); var i = Iterator.zip([list({ return: boom }), list()]); i.next(); i.return() })
            tried(() => list({ __proto__: Iterator.prototype, return: boom })[Symbol.dispose] === undefined ? boom() : Iterator.prototype[Symbol.dispose].call(list({ return: boom })))
            var aip = Object.getPrototypeOf(Object.getPrototypeOf(Object.getPrototypeOf((async function* () {})()))); say(aip[Symbol.asyncDispose].call({ return: boom }))
            var aip = Object.getPrototypeOf(Object.getPrototypeOf(Object.getPrototypeOf((async function* () {})()))); say(aip[Symbol.asyncDispose].call(getting('return')))
            var aip = Object.getPrototypeOf(Object.getPrototypeOf(Object.getPrototypeOf((async function* () {})()))); say(aip[Symbol.asyncDispose].call({ return: () => getting('constructor', Promise.resolve(1)) }))
            // Array.fromAsync
            say(Array.fromAsync({ [Symbol.asyncIterator]: boom }))
            say(Array.fromAsync(later({ next: boom })))
            say(Array.fromAsync(list({ next: boom })))
            say(Array.fromAsync(later(), boom))
            say(Array.fromAsync(later({ return: boom }), () => { throw 'first' }))
            say(Array.fromAsync(later({ return: () => ({ then: boom }) }), () => { throw 'first' }))
            say(Array.fromAsync(later(), () => getting('then')))
            say(Array.fromAsync([getting('then')]))
            say(Array.fromAsync(getting('length')))
            say(Array.fromAsync({ length: 1, 0: { then: boom } }))
            say(Array.fromAsync.call(class { constructor() { boom() } }, [1]))
            // disposal
            tried(() => { using x = { [Symbol.dispose]: boom } })
            tried(() => { using x = { [Symbol.dispose]: boom }; throw 'first' })
            tried(() => { using x = { [Symbol.dispose]() { throw 'second' } }; boom() })
            tried(() => { using x = getting(Symbol.dispose) })
            tried(() => { using x = { [Symbol.dispose]: boom }, y = { [Symbol.dispose]: boom } })
            say((async () => { await using x = { [Symbol.asyncDispose]: boom }; throw 'first' })())
            say((async () => { await using x = { [Symbol.asyncDispose]: () => ({ then: boom }) } })())
            say((async () => { await using x = { [Symbol.asyncDispose]: () => getting('constructor', Promise.resolve(1)) } })())
            say((async () => { await using x = { [Symbol.dispose]: boom } })())
            say((async () => { await using x = getting(Symbol.asyncDispose) })())
            tried(() => { var s = new DisposableStack(); s.defer(boom); s.adopt(1, boom); s.use({ [Symbol.dispose]: boom }); s.dispose() })
            var s = new AsyncDisposableStack(); s.defer(boom); s.adopt(1, boom); s.use({ [Symbol.asyncDispose]: boom }); say(s.disposeAsync())
            var s = new AsyncDisposableStack(); s.defer(() => getting('constructor', Promise.resolve(1))); say(s.disposeAsync())
            tried(() => { for (using x of list({ next: () => ({ done: false, value: { [Symbol.dispose]: boom } }), return: boom })) throw 'first' })
            // import()
            say(import({ toString: boom }))
            say(import('good.js', getting('with')))
            say(import('good.js', { with: Object.defineProperty({}, 'type', { get: boom, enumerable: true }) }))
            say(import('good.js', { with: new Proxy({}, { ownKeys: boom }) }))
            say(import('bad.js'))
            say(import('late.js'))
            // functions of the engine's that call back
            tried(() => [1, 2].map(boom))
            tried(() => [2, 1].sort(boom))
            tried(() => 'abc'.replace(/b/, boom))
            tried(() => 'abc'.replace({ [Symbol.replace]: boom }, ''))
            tried(() => JSON.stringify({ toJSON: boom }))
            tried(() => JSON.parse('[1]', boom))
            tried(() => +{ [Symbol.toPrimitive]: boom })
            tried(() => Reflect.construct(class { constructor() { boom() } }, []))
            tried(() => new Proxy({}, { get: boom }).x)
            tried(() => structuredClone(Object.defineProperty({}, 'a', { get: boom, enumerable: true })))
            tried(() => { class A { static x = boom() } })
            tried(() => new ShadowRealm().evaluate('f => f()')(boom))
            tried(() => new ShadowRealm().evaluate('f => { try { f() } catch (e) { return e instanceof TypeError } }')(boom) ? boom() : 0)
            say(new ShadowRealm().importValue('good.js', { toString: boom }))
            // the web's
            queueMicrotask(boom); queueMicrotask(() => log.push('next'))
            setTimeout(boom, 1); setTimeout(() => log.push('next'), 5)
            var n = 0, t = setInterval(() => { if (++n == 3) clearInterval(t); log.push(n); boom() }, 1)
            var e = new EventTarget(); e.addEventListener('x', boom); e.addEventListener('x', () => log.push('next')); tried(() => e.dispatchEvent(new Event('x')))
            var e = new EventTarget(); e.addEventListener('x', { handleEvent: boom }); e.addEventListener('x', getting('handleEvent')); tried(() => e.dispatchEvent(new Event('x')))
            var c = new AbortController(); c.signal.onabort = boom; c.signal.addEventListener('abort', () => log.push('next')); tried(() => c.abort(1)); log.push(c.signal.aborted)
            tried(() => new EventTarget().addEventListener('x', () => 1, getting('once')))
            say(fetch({ toString: boom }))
            say(fetch('http://a.test/', getting('method')))
            say(fetch('http://a.test/', { headers: { [Symbol.iterator]: boom } }))
            say(fetch('http://a.test/', getting('signal')))
            say(new Response(new Blob(['{}'])).json().then(boom))
            say(Response.prototype.text.call({ boom })); say(new Blob(['a']).text().then(boom))
        """
    }
}
