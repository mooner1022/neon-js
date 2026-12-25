package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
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

    @Test
    @Timeout(120, unit = TimeUnit.SECONDS)
    fun bigIntOperationsAreChargedBeforeTheyRun() {
        val slow = listOf(
            "BigInt('9'.repeat(3e6))",
            "7n ** 100000000n",
            "let a = (1n << 100000000n) - 1n; a * a",
            "((1n << 20000000n) - 1n).toString()",
            "let a = (1n << 200000000n) - 1n; a / ((1n << 100000000n) + 1n)",
        )
        for (code in slow) assertEndsWithin(3000, code)
        val budget = SandboxPolicy.builder().maxAllocatedBytes(20L shl 20).build()
        for (code in listOf("1n << 1000000000n", "BigInt.asUintN(2 ** 30, -1n)", "2n ** (2n ** 29n)")) ctx(budget).use { c ->
            assertThrows<NeonResourceLimitException>(code) { c.eval(code) }
        }
        ctx(timeLimit(10_000)).use { c ->
            val r = c.eval("""[BigInt('0x' + 'ff'.repeat(20)), BigInt('-' + '12345678901234567890'.repeat(2000)) % 97n,
                String(BigInt('98765432109876543210'.repeat(2000))) === '98765432109876543210'.repeat(2000),
                BigInt('0b' + '1'.repeat(70)) === 2n ** 70n - 1n, BigInt('0o' + '7'.repeat(30)) === 8n ** 30n - 1n,
                BigInt.asIntN(8, 255n), BigInt.asIntN(8, 127n), BigInt.asIntN(8, -128n), BigInt.asUintN(8, -1n),
                BigInt.asUintN(2 ** 20, 5n), BigInt.asIntN(64, -(2n ** 63n)), 0x1fn, (3n ** 300n).toString(36).length].join()""").asString()
            assertEquals("1461501637330902918203684832716283019655932542975,-58,true,true,true,-1,127,-128,255,5,-9223372036854775808,31,92", r)
        }
    }

    @Test
    @Timeout(120, unit = TimeUnit.SECONDS)
    fun hugeBigIntsInMessagesAndComparisonsStopAtTheTimeLimit() {
        // each hung or ran tens of seconds: the BigInt printed in a message (thrown uncaught: after the evaluation),
        // compared with a fraction through BigDecimal, or printed in one call of BigInteger.toString
        for (code in listOf(
            "throw 1n << 100000000n",
            "try { [].map(1n << 100000000n) } catch (e) {}",
            "(1n << 100000000n) < 0.5",
            "for (;;) (10n ** 1000000n).toString()",
            // refused at once, as its estimate is past the deadline
            "var b = 10n ** 3000000n; b.toString()",
            // mid-size numbers, each conversion short but charged as a whole
            "var b = 10n ** 30000n - 1n; for (;;) b.toString()",
            "var b = 10n ** 30000n - 1n; for (;;) b.toLocaleString()",
            "var b = 10n ** 30000n - 1n, s; for (;;) s = `\${b}`",
            "var b = 10n ** 30000n - 1n; for (;;) [b, b, b, b].join()",
            "var b = 7n ** 40000n; for (;;) b.toString(16)",
        )) assertEndsWithin(2000, code)
        // and against the instruction budget: on its own, it ends a loop of them after a few dozen
        ctx(SandboxPolicy.builder().maxStatements(1_000_000).maxExecutionTime(20_000).build()).use { c ->
            assertThrows<NeonResourceLimitException> { c.eval("var b = 10n ** 10000n - 1n, k = 0; for (;;) { b.toString(); k++ }") }
            val k = c.eval("k").asInt()
            assertTrue(k < 1000, "$k conversions")
        }
        ctx(timeLimit(10_000)).use { c ->
            assertEquals("true,false,true,false,true", c.eval("[(1n << 2000n) > 0.5, -(1n << 2000n) > -1e308, 3n > 2.5, 3n < 2.5, 2.5 < 3n].join()").asString())
            assertEquals("<100000001-bit BigInt> is not a function", c.eval("try { [].map(1n << 100000000n) } catch (e) { e.message }").asString())
            // the same digits as BigInteger's, whether it prints them in one call, in pieces, or (radixes that are
            // powers of two) read off the bits
            for (b in listOf("7n ** 20000n - 3n", "7n ** 200000n - 3n")) {
                c.eval("var b = $b")
                assertEquals("true,true,true,true,true,true", c.eval("""[BigInt(b.toString()) === b, BigInt((-b).toString()) === -b, BigInt('0x' + b.toString(16)) === b,
                    BigInt('0o' + b.toString(8)) === b, BigInt('0b' + b.toString(2)) === b, (-b).toString(32) === '-' + b.toString(32)].join()""").asString(), b)
                for (radix in listOf(7, 32, 36)) {
                    assertEquals("true", c.eval("var r = ${radix}n, s = b.toString($radix), n = BigInt(s.length); String(s.slice(-5) === (b % r ** 5n).toString($radix).padStart(5, '0') && s.slice(0, 5) === (b / r ** (n - 5n)).toString($radix))").asString(), "$b, $radix")
                }
            }
            for (digits in listOf(5000, 200000)) {
                assertEquals("true", c.eval("var x = 10n ** ${digits}n; String(String(x) === '1' + '0'.repeat($digits) && String(-x - 1n) === '-1' + '0'.repeat(${digits - 1}) + '1')").asString(), "$digits")
            }
            assertEquals("ff,-1${"0".repeat(1024)}", c.eval("[255n.toString(16), (-(1n << 1024n)).toString(2)].join()").asString())
        }
    }

    @Test
    @Timeout(120, unit = TimeUnit.SECONDS)
    fun iterationConsumersCheckTheLimitsOfNativeIterators() {
        val source = "'a'.repeat(2 ** 23).matchAll(/a/g)"
        val consumers = listOf(
            "[...S]",
            "(function (...a) {})(...S)",
            "new Set(S)",
            "Iterator.from(S).toArray()",
            "let [a, ...rest] = S",
            "Promise.all(S)",
            "Promise.race(S)",
            "[...{ [Symbol.iterator]() { return { next: S.next.bind(S) } } }]",
        )
        val budget = SandboxPolicy.builder().maxAllocatedBytes(64L shl 20).build()
        for (consumer in consumers) {
            val code = "var S = $source; $consumer"
            assertEndsWithin(3000, code)
            ctx(budget).use { c -> assertThrows<NeonResourceLimitException>(consumer) { c.eval(code) } }
        }
    }

    @Test
    @Timeout(120, unit = TimeUnit.SECONDS)
    fun regExpsCompileInLinearTime() {
        val cases = listOf(
            "let s = ''; for (let i = 0; i < 50000; i++) s += '(?<n' + i + '>a)?'; new RegExp(s)",
            "new RegExp('a|'.repeat(300000) + 'b')",
            "new RegExp('(?<=' + 'a'.repeat(300000) + ')b')",
        )
        for (code in cases) assertEndsWithin(3000, code)
        ctx(timeLimit()).use { c ->
            val r = c.eval("""[/(?<=ab|cd)x/.exec('cdx').index, /(?<=a(b)c)x/.exec('abcx')[1], /(?<a>x)|(?<a>y)/.exec('y').groups.a,
                /(a)|(b)|(c)/.exec('c').join(), /x(?:a|b|c)*y/.exec('xabcbay')[0], /(?<=(\d+)(\d+))${'$'}/.exec('1053').slice(1).join(),
                'abc'.replace(/b|c|a/g, '-'), /((?<a>x)|y)|(?<a>z)/.exec('z').groups.a].join('|')""").asString()
            assertEquals("2|b|y|c,,,c|xabcbay|1,053|---|z", r)
            for (p in listOf("(?<a>x)(?<a>y)", "(?:(?<a>x)|(?<a>y))(?<a>z)")) {
                assertEquals("SyntaxError", c.eval("try { new RegExp('$p') } catch (e) { e.name }").asString())
            }
        }
    }

    @Test
    @Timeout(120, unit = TimeUnit.SECONDS)
    fun compilingOnTheCallingThreadIsBoundedByTheLimits() {
        // functions made to be slow to compile, compiled before their first call in compiled mode
        val make = "function mk(n, k) { var b = 'var a = ' + k + ';'; for (var i = 0; i < n; i++) b += 'if (x > ' + i + ') { a += ' + i + ' } else { a -= 1 }'; return Function('x', b + 'return a') }"
        for ((count, branches) in listOf(5 to 8000, 40 to 600)) {
            assertEndsWithin(3000, "$make; var r = 0; for (var j = 0; j < $count; j++) r += mk($branches, j)(5)", mode = ExecutionMode.COMPILED)
        }
        // a block too large to compile still runs
        ctx(timeLimit(30_000), ExecutionMode.COMPILED).use { c -> assertEquals(-7985, c.eval("$make; mk(8000, 0)(5)").asInt()) }
    }

    @Test
    @Timeout(60, unit = TimeUnit.SECONDS)
    fun jsArraysForJavaArrayParametersAreCappedAndCharged() {
        val access = HostAccess.builder(HostAccess.Level.ALL).allowLookup { it == "java.util.Arrays" }.build()
        val policy = SandboxPolicy.builder().exposeJavaGlobal(true).maxExecutionTime(500).maxAllocatedBytes(64L shl 20).build()
        NeonEngine.builder().hostAccess(access).sandbox(policy).build().newContext().use { c ->
            val arrays = "Java.type('java.util.Arrays')"
            // a sparse array's length costs nothing: past the cap, a RangeError; within it, charged before it is made
            assertEquals("RangeError", c.eval("let a = []; a.length = 2 ** 27; try { $arrays.deepHashCode(a) } catch (e) { e.name }").asString())
            assertThrows<NeonResourceLimitException> { c.eval("let b = []; b.length = 2 ** 26; $arrays.deepHashCode(b)") }
            assertEquals(3, c.eval("$arrays.asList([1, 2, 3]).size()").asInt())
        }
    }

    @Test
    @Timeout(120, unit = TimeUnit.SECONDS)
    fun builtInsMakingLongStringsCheckTheLengthLimit() {
        val policy = SandboxPolicy.builder().maxStringLength(1_000_000).maxExecutionTime(10_000).build()
        val cases = listOf(
            "'\uFDFA'.repeat(1e5).normalize('NFKD')",
            "escape('\u20AC'.repeat(5e5))",
            "RegExp.escape('\\n'.repeat(3e5).replaceAll('\\n', '\\u2028'))",
            "new Uint8Array(9e5).toBase64()",
            "new Uint8Array(9e5).toHex()",
            "const e = new Error(); e.name = 'y'.repeat(6e5); e.message = 'z'.repeat(6e5); e.toString()",
        )
        for (code in cases) ctx(policy).use { c ->
            assertEquals("RangeError", c.eval("try { $code; 'made' } catch (e) { e.name }").asString(), code)
        }
        // normalize: charged before it is made, and checked as it goes
        ctx(SandboxPolicy.builder().maxAllocatedBytes(64L shl 20).build()).use { c ->
            assertThrows<NeonResourceLimitException> { c.eval("'\uFDFA'.repeat(2 ** 22).normalize('NFKD')") }
        }
        assertEndsWithin(3000, "'\u1E9B\u0323'.repeat(3e7).normalize('NFKD')")
        // made in pieces, the same as made at once
        ctx(timeLimit(20_000)).use { c ->
            val r = c.eval("""let u = '\uAC00\uAC01e\u0301 \uFDFA\uFF8A\uFF9E\u212B\u1100\u1161\u11A8=\u0338ab\u0327\u0301\u1E9B\u0323\u0B47\u0B3E';
                let s = u.repeat(30000); ['NFC', 'NFD', 'NFKC', 'NFKD'].map(f => s.normalize(f) === u.normalize(f).repeat(30000)).join()""").asString()
            assertEquals("true,true,true,true", r)
        }
    }

    @Test
    @Timeout(120, unit = TimeUnit.SECONDS)
    fun stringCodingAndReplacingStopAtTheTimeLimit() {
        val capped = SandboxPolicy.builder().maxExecutionTime(500).maxStringLength(1 shl 20).build()
        for (code in listOf(
            "var s = '%'.repeat(3e5); for (;;) encodeURIComponent(s)",
            "var s = '%41'.repeat(3e5); for (;;) decodeURIComponent(s)",
            "var s = '\"'; for (;;) { try { s = JSON.stringify(s) } catch (e) {} }",
            "'x'.repeat(10000).replaceAll('x', 'y'.repeat(100000))",
            "var re = /a*?/g, s = 'a'.repeat(5e5); for (;;) s.replace(re, 'b')",
            "var a = 'a'.repeat(1e6), b = 'a'.repeat(1e6 - 1) + 'b'; for (;;) a.localeCompare(b)",
            "var s = 'é'.repeat(1e6); for (;;) new TextEncoder().encode(s)",
            "var s = '😀'.repeat(5e5), d = new Uint8Array(2e6); for (;;) new TextEncoder().encodeInto(s, d)",
            "var b = new TextEncoder().encode('é'.repeat(5e5)); for (;;) new TextDecoder().decode(b)",
            "var s = 'é'.repeat(3e5); for (;;) escape(s)",
        )) assertEndsWithin(2000, code, capped, web = true)
        ctx(timeLimit(10_000), web = true).use { c ->
            val r = c.eval("""[encodeURIComponent('a b%é'), decodeURIComponent('%41%20%C3%A9'), 'xax'.replaceAll('x', '[$&]'), 'xax'.replaceAll('x', 'yy'),
                'aaa'.replace(/a*?/g, '-'), JSON.stringify('q"\\'), 'a'.localeCompare('b'), new TextDecoder().decode(new TextEncoder().encode('é€😀')).length,
                Object.values(new TextEncoder().encodeInto('😀'.repeat(3), new Uint8Array(10)))].join('|')""").asString()
            assertEquals("a%20b%25%C3%A9|A é|[x]a[x]|yyayy|-a-a-a-|\"q\\\"\\\\\"|-1|4|4,8", r)
        }
    }

    /** The same of what compiled code does in place, without the function, once it has seen short operands. */
    @Test
    @Timeout(120, unit = TimeUnit.SECONDS)
    fun builtInsDoneInPlaceStopAtTheTimeLimit() {
        val n = "'a'.repeat(1e6)"
        val keys = "Object.fromEntries(Array.from({ length: 5e4 }, (_, i) => ['k' + i, i]))"
        for ((expression, short, long) in listOf(
            Triple("a.localeCompare(b)", "'abc', 'abd'", "$n, $n + 'b'"),
            Triple("a.localeCompare(b)", "'abc', 'abd'", "$n, $n + '\u00e9'"),
            Triple("a.split(b)", "'a,b', ','", "'a,'.repeat(5e5), ','"),
            Triple("a.split(b)", "'a,b', 'x'", "$n, 'x'"),
            Triple("b.startsWith(a)", "'a', 'abc'", "$n, $n + 'b'"),
            Triple("b.endsWith(a)", "'a', 'cba'", "$n, 'b' + $n"),
            Triple("a.includes(b)", "'abc', 'x'", "$n, 'aax'"),
            Triple("a.replace('x', b)", "'abc', 'x'", "$n, 'y'"),
            Triple("a.replace(/a/g, b)", "'abc', 'x'", "$n, 'y'"),
            Triple("a.replace(/a/g, () => b)", "'abc', 'x'", "$n, 'y'"),
            Triple("encodeURIComponent(a)", "'a%', 0", "'%'.repeat(1e6), 0"),
            Triple("decodeURIComponent(a)", "'%41', 0", "'%41'.repeat(1e6), 0"),
            Triple("Object.values(a)", "{ x: 1 }, 0", "$keys, 0"),
            Triple("Object.entries(a)", "{ x: 1 }, 0", "$keys, 0"),
        )) ctx(timeLimit(), ExecutionMode.ADAPTIVE).use { c ->
            c.agent.config.tier2 = true
            c.eval("var out; function op(a, b) { return $expression } function loop(a, b, n) { for (var i = 0; i < n; i++) out = op(a, b) }")
            repeat(30) { c.eval("loop($short, 200)") }
            c.eval("var args = [$long]")
            val ms = timed(c, "loop(args[0], args[1], Infinity)")
            assertTrue(ms in 400 until 2000, "took $ms ms: $expression")
        }
    }

    @Test
    @Timeout(60, unit = TimeUnit.SECONDS)
    fun aStoppedScriptLeavesNothingPending() {
        val policy = SandboxPolicy.builder().maxExecutionTime(500).build()
        ctx(policy, web = true).use { c ->
            c.eval("var hits = 0")
            assertThrows<NeonTimeoutException> {
                c.eval("setTimeout(function again() { hits++; const t = Date.now(); while (Date.now() - t < 400); setTimeout(again, 0) }, 0); Promise.resolve().then(function loop() { hits++; return Promise.resolve().then(loop) }); while (true) {}")
            }
            for (i in 0 until 3) {
                Thread.sleep(20)
                assertEquals(0, c.eval("hits").asInt())
            }
            // timers work again afterwards
            assertEquals(1, c.eval("setTimeout(() => {}, 1e9); 1").asInt())
        }
        // kept where the host asks
        val keep = SandboxPolicy.builder().maxExecutionTime(500).cancelPendingOnTermination(false).build()
        ctx(keep, web = true).use { c ->
            c.eval("var hits = 0")
            assertThrows<NeonTimeoutException> { c.eval("setTimeout(() => hits++, 0); while (true) {}") }
            Thread.sleep(50)
            c.runJobs()
            assertEquals(1, c.eval("hits").asInt())
        }
    }

    @Test
    fun waitAsyncWaitersCountAsTimers() {
        val policy = SandboxPolicy.builder().maxTimers(100).build()
        ctx(policy, web = true).use { c ->
            val made = "(() => { let n = 0; try { for (;;) { MAKE; n++ } } catch (e) { if (e.name !== 'RangeError') throw e } return n })()"
            assertEquals(100, c.eval(made.replace("MAKE", "Atomics.waitAsync(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 1e9)")).asInt())
            // together with the timers
            assertEquals(0, c.eval(made.replace("MAKE", "setTimeout(() => {}, 1e9)")).asInt())
        }
    }

    @Test
    @Timeout(120, unit = TimeUnit.SECONDS)
    fun clonesRealmsAndRegistriesStopAtTheTimeLimit() {
        for (code in listOf(
            "var a = new Array(1e6).fill('xxxxxxxxxx'); for (;;) structuredClone(a)",
            "var m = new Map(); for (var i = 0; i < 3e5; i++) m.set(i, 'v'); for (;;) structuredClone(m)",
            "for (;;) new ShadowRealm()",
            "var fr = new FinalizationRegistry(function () {}); var toks = []; for (var i = 0; i < 30000; i++) { var t = {}; toks.push(t); fr.register({}, 1, t); } for (;;) for (var i = 0; i < 30000; i++) fr.unregister(toks[i])",
        )) assertEndsWithin(1500, code, web = true)
        // a blocking wait wakes at the deadline, not at its next 50 ms poll; the best of a few runs, so one slow
        // run (a GC pause, a busy machine) doesn't fail it. The limit falls between two polls: at a multiple of 50 ms
        // the poll itself comes at the deadline
        val waits = List(5) { ctx(timeLimit(225)).use { c -> timed(c, "Atomics.wait(new Int32Array(new SharedArrayBuffer(16)), 0, 0)") } }
        assertTrue(waits.min() < 245, "took $waits ms")
        ctx(timeLimit(10_000), web = true).use { c ->
            assertEquals("3,x,true", c.eval("var o = { a: [1, 2, 3], m: new Map([[1, 'x']]) }; o.self = o; var c = structuredClone(o); [c.a.length, c.m.get(1), c.self === c].join()").asString())
        }
    }

    @Test
    @Timeout(120, unit = TimeUnit.SECONDS)
    fun longLinearBuiltInsCheckTheLimitsAsTheyGo() {
        for (code in listOf(
            "new Float64Array(2e7).sort()",
            "new BigInt64Array(1e7).sort()",
            "new Uint8Array(1e8).toHex()",
            "new Uint8Array(1e8).toBase64()",
        )) assertEndsWithin(2000, code)
        assertEndsWithin(3000, "atob('QUFB'.repeat(5e7))", web = true)
        ctx(timeLimit(30_000)).use { c ->
            assertEquals("-1,-0,0,2,3,Infinity,NaN -1,2,3", c.eval("""let t = new Float64Array([3, NaN, -0, 0, -1, Infinity, 2]).sort();
                [...t].map(x => Object.is(x, -0) ? '-0' : x).join() + ' ' + new BigInt64Array([3n, -1n, 2n]).sort().join()""").asString())
            // sorted in runs, then merged
            assertEquals(true, c.eval("""let a = new Float64Array(1e6); for (let i = 0; i < a.length; i++) a[i] = (i * 7919) % 1000003 - 500000;
                a[5] = NaN; a[7] = -0; a.sort(); let ok = Number.isNaN(a[a.length - 1]); for (let i = 1; i < a.length - 1; i++) if (a[i - 1] > a[i]) ok = false; ok""").asBoolean())
        }
    }

    @Test
    @Timeout(120, unit = TimeUnit.SECONDS)
    fun typedArrayAndHoleyArrayCopiesStopAtTheTimeLimit() {
        for (code in listOf(
            "var f = new Float64Array(4e6), u = new Uint8Array(4e6); for (;;) f.set(u)",
            "for (;;) new Uint8Array({length: 16e6})",
            "var f = new Float32Array(4e6); for (;;) new Float64Array(f)",
            "var a = Array(4e6).fill(1); var t = new Uint8Array(4e6); for (;;) t.set(a)",
            "var a = []; a.length = 2 ** 31 - 1; [...a]",
            "var a = []; a.length = 2 ** 31 - 1; new AggregateError(a)",
            "Int8Array.from({length: 6e7})",
        )) assertEndsWithin(2000, code)
        ctx(timeLimit(10_000)).use { c ->
            assertEquals("1,2,3,4,0,0", c.eval("var f = new Float64Array(6); f.set(new Uint8Array([1, 2, 3, 4])); [...f].join()").asString())
            assertEquals("5000000,1,,3", c.eval("var a = [1, , 3]; var b = Array(5e6).fill(0); [[...b].length, ...a].join()").asString())
            // every pair of Number types, over more than one chunk: a bulk copy converts as element-by-element assignment does
            assertEquals("", c.eval("""
                var types = [Int8Array, Uint8Array, Uint8ClampedArray, Int16Array, Uint16Array, Int32Array, Uint32Array, Float16Array, Float32Array, Float64Array];
                var vals = [0, -0, 1.5, -1.5, 2.5, 127, 128, 255.5, 256, -129, 65535.7, 65536, -32769, 2147483648, 4294967295, -4294967297, 1e20, -1e20, 0.1, NaN, Infinity, -Infinity];
                var bad = [];
                for (var S of types) for (var T of types) {
                    var s = new S(vals.length * 400);
                    for (var i = 0; i < s.length; i++) s[i] = vals[i % vals.length];
                    var a = new T(s.length); a.set(s);
                    var b = new T(s);
                    var e = new T(s.length); for (var i = 0; i < s.length; i++) e[i] = s[i];
                    for (var i = 0; i < e.length; i++) if (!Object.is(a[i], e[i]) || !Object.is(b[i], e[i])) { bad.push(S.name + '>' + T.name + '@' + i); break; }
                }
                bad.join()
            """.trimIndent()).asString())
            assertEquals("18446744073709551615,-1", c.eval("var x = new BigUint64Array(5000); x.set(new BigInt64Array(5000).fill(-1n)); var y = new BigInt64Array(x); x[4999] + ',' + y[4999]").asString())
        }
    }

    private fun budget() = SandboxPolicy.builder().maxExecutionTime(500).maxAllocatedBytes(64L shl 20).build()

    @Test
    @Timeout(180, unit = TimeUnit.SECONDS)
    fun nativeCallsAndOperationsOnLargeOperandsCountAgainstTheLimits() {
        // each ran 7 to 160 times the limit, or without end: a loop is checked every 4,096 back-edges, and what a
        // native function did on a large operand in between counted for nothing
        for (code in listOf(
            "var s = 'a'.repeat(2e7), c = 0; for (var i = 0; i < 4000; i++) c += s.indexOf('b')",
            "var u = new Uint8Array(3e7); for (var i = 0; i < 4000; i++) u.fill(i)",
            "var a = 1n << 80000000n; for (var i = 0; i < 4000; i++) a = ~a",
            "var a = 1n << 80000000n, b = a + 0n, c = 0; for (var i = 0; i < 4000; i++) c += a == b",
            "var s = '1'.repeat(2e7), c = 0; for (var i = 0; i < 4000; i++) c += Number(s)",
            "var s = '[' + '1,'.repeat(5e6) + '1]', c = 0; for (var i = 0; i < 4000; i++) c += JSON.parse(s).length",
            "var s = 'a'.repeat(2e7), c = 0; for (var i = 0; i < 4000; i++) c += /b/.test(s)",
            // natives calling natives, with no loop of the script's
            "var s = 'a'.repeat(2e7); new Array(1000).fill('b').forEach(String.prototype.indexOf, s)",
            "var a = []; for (var i = 0; i < 200; i++) { a = [a, a]; a.toString = Array.prototype.join.bind(a, '') } String(a)",
            "var a = []; for (var i = 0; i < 200; i++) a = [a, a]; a.flat(Infinity)",
        )) assertEndsWithin(3000, code, budget())
    }

    @Test
    @Timeout(180, unit = TimeUnit.SECONDS)
    fun fastPathsOfIterationKeysAndArgumentsAreCheckedAndCharged() {
        // each exhausted the heap under a 64 MB budget
        for (code in listOf(
            "var a = []; a.length = 2 ** 32 - 1; new Set(a.keys())",
            "var a = []; a.length = 2 ** 32 - 1; [...a.keys()]",
            "var a = []; a.length = 2 ** 32 - 1; Promise.all(a.keys())",
            "Object.keys('a'.repeat(2e7))",
            "({...'a'.repeat(2e7)})",
            "Reflect.ownKeys(new Uint8Array(5e7))",
            "'a'.repeat(3e7).match(/a/g)",
            "var f = function () { return arguments.length }; var args = new Array(1e5).fill(0); for (var i = 0; i < 1000; i++) f = f.bind(null, ...args); f()",
            "(function () { return arguments.length })(...new Array(3e7))",
        )) assertEndsWithin(3000, code, budget())
    }

    @Test
    @Timeout(120, unit = TimeUnit.SECONDS)
    fun loopsThroughAHandlerEndAtTheLimitInCompiledCode() {
        // the handler came before the loop's header in the optimizing tier's layout: no back edge, no check, no end
        val cases = listOf(
            "function* g() { for (;;) { try { throw 1 } catch (e) {} } } g().next()",
            "function* g() { var u; for (;;) { try { u.x } catch (e) {} } } g().next()",
            "async function f() { for (;;) { try { throw 1 } catch (e) { continue } finally {} } } f()",
            "function f(n) { var i = 0; while (true) { try { i++; if (i < n) throw 1; return i } catch (e) {} } } for (var k = 0; k < 300; k++) f(500); f(1 / 0)",
        )
        for (code in cases) {
            assertEndsWithin(3000, code, mode = ExecutionMode.COMPILED)
            NeonEngine.builder().sandbox(timeLimit()).executionMode(ExecutionMode.COMPILED).optimizingTier(true).build().newContext().use { c ->
                val ms = timed(c, code)
                assertTrue(ms < 3000, "optimizing tier, took $ms ms: $code")
            }
        }
    }

    @Test
    @Timeout(60, unit = TimeUnit.SECONDS)
    fun proxyPrototypeCyclesAreCountedAsCalls() {
        // [[Set]] through the cycle recursed in native code until the thread's stack overflowed, unchecked: a loop of
        // them ran 23-40 s past a 500 ms limit
        for (code in listOf(
            "var t = {}; var p = new Proxy(t, {}); Object.setPrototypeOf(t, p); for (;;) { try { p.x = 1 } catch (e) {} }",
            "var t = {}; var p = new Proxy(t, {}); Object.setPrototypeOf(t, p); for (;;) { try { p.x } catch (e) {} }",
            "var t = {}; var p = new Proxy(t, {}); Object.setPrototypeOf(t, p); for (;;) { try { 'x' in p } catch (e) {} }",
            // calling and constructing through a chain of function proxies forward the same way
            "var f = function () { return 1 }; for (var i = 0; i < 1e5; i++) f = new Proxy(f, {}); for (;;) { try { f() } catch (e) {} }",
            "var f = function () { this.a = 1 }; for (var i = 0; i < 1e5; i++) f = new Proxy(f, {}); for (;;) { try { new f() } catch (e) {} }",
        )) assertEndsWithin(1500, code)
        ctx(timeLimit(10_000)).use { c ->
            assertEquals("RangeError", c.eval("var t = {}; var p = new Proxy(t, {}); Object.setPrototypeOf(t, p); try { p.x = 1 } catch (e) { e.name }").asString())
            assertEquals("7,true", c.eval("var q = { y: 7 }; for (var i = 0; i < 500; i++) q = new Proxy(q, {}); [q.y, 'y' in q].join()").asString())
            assertEquals("1,1", c.eval("var f = function () { this.a = 1; return 1 }; for (var i = 0; i < 500; i++) f = new Proxy(f, {}); [f(), new f().a].join()").asString())
            assertEquals("RangeError", c.eval("var g = function () {}; for (var i = 0; i < 1e5; i++) g = new Proxy(g, {}); try { g() } catch (e) { e.name }").asString())
        }
    }

    @Test
    @Timeout(120, unit = TimeUnit.SECONDS)
    fun keysOfOneHashDoNotMakePropertiesOrMapsQuadratic() {
        // 2^16 strings of one String.hashCode ("Aa" and "BB" combined): 40 s as a JSON object's keys, before
        val keys = "var ks = ['']; for (var b = 0; b < 16; b++) { var n = []; for (var k of ks) { n.push(k + 'Aa'); n.push(k + 'BB') } ks = n }"
        ctx(timeLimit(60_000)).use { c ->
            c.eval(keys)
            val start = System.nanoTime()
            assertEquals("65536,65535,false,true,65536", c.eval("""
                var o = JSON.parse('{' + ks.map(k => '"' + k + '":1').join(',') + '}');
                var ok = 0; for (var k of ks) if (o[k] === 1) ok++;
                delete o[ks[5]];
                var p = {}; for (var k of ks) p[k] = 1;
                var m = new Map(); for (var k of ks) m.set(k, 1); var s = new Set(ks);
                var mk = 0; for (var k of ks) if (m.get(k) === 1 && s.has(k)) mk++;
                [ok, Object.keys(o).length, ks[5] in o, ks[6] in o, mk].join()""").asString())
            val ms = (System.nanoTime() - start) / 1_000_000
            assertTrue(ms < 5000, "took $ms ms")
        }
    }

    @Test
    @Timeout(180, unit = TimeUnit.SECONDS)
    fun caseMappingsThatGrowAreLinear() {
        // the JDK copies its whole result at each character that maps to more than one: 20 to 30 s each
        for (code in listOf("'ß'.repeat(250000).toUpperCase()", "'İ'.repeat(250000).toLowerCase()", "'ﬃ'.repeat(250000).toUpperCase()")) {
            assertEndsWithin(4000, code, timeLimit(60_000))
        }
        ctx(timeLimit(30_000)).use { c ->
            assertEquals("STRASSE,ας ασα,6004,6003,true", c.eval("""['straße'.toUpperCase(), 'ΑΣ ΑΣΑ'.toLowerCase(),
                ('a'.repeat(3000) + 'ß😀' + 'b'.repeat(3000)).toUpperCase().length, ('A'.repeat(1023) + '😀' + 'B'.repeat(4978)).toLowerCase().length,
                ('x'.repeat(1023) + '𐐨' + 'y'.repeat(2000)).toUpperCase() === 'X'.repeat(1023) + '𐐀' + 'Y'.repeat(2000)].join()""").asString())
        }
    }

    @Test
    @Timeout(120, unit = TimeUnit.SECONDS)
    fun stackTextsAndRegularExpressionProgramsStayWithinTheLimits() {
        val policy = SandboxPolicy.builder().maxExecutionTime(2000).maxAllocatedBytes(64L shl 20).maxStringLength(1_000_000).build()
        ctx(policy).use { c ->
            // 50 frames of a function's name, which is any string: 45,000,000 characters under a limit of 1,000,000
            assertTrue(c.eval("""function f(n) { if (n) return f(n - 1); throw new Error('x') }
                Object.defineProperty(f, 'name', { value: 'n'.repeat(900000) }); try { f(60) } catch (e) { e.stack.length }""").asInt() < 100_000)
        }
        // made text for the host after the evaluation: an OutOfMemoryError came out of eval
        ctx(policy).use { c ->
            assertThrows<NeonException> {
                c.eval("function f(n) { if (n) return f(n - 1); throw new Error('x') } Object.defineProperty(f, 'name', { value: 'n'.repeat(900000) }); f(60)")
            }
        }
        // a program's code and its sets of strings are charged as they grow (16 MB of source made 1 GB)
        for (code in listOf(
            "new RegExp('\\\\p{RGI_Emoji}'.repeat(8000), 'v')",
            "new RegExp('[^\\\\W\\\\d_]'.repeat(50000), 'iu')",
            "for (var i = 0; i < 60; i++) new RegExp('\\\\p{RGI_Emoji}'.repeat(310) + i, 'v')",
        )) {
            ctx(policy).use { c -> assertThrows<NeonResourceLimitException>(code) { c.eval(code) } }
        }
    }

    @Test
    @Timeout(120, unit = TimeUnit.SECONDS)
    fun deeplyNestedHandlersAndScopesDoNotMakeCompilingOrParsingSlow() {
        val nested = "let n = N; let s = 'let a = 0;'; for (let i = 0; i < n; i++) s += 'try{a+=x;'; for (let i = 0; i < n; i++) s += 'CLOSE'; new Function('x', s + 'return a')(1)"
        for (close in listOf("}catch(e){a-=1}", "}finally{a+=2}")) for (n in listOf(40, 240)) {
            assertEndsWithin(3000, nested.replace("N", n.toString()).replace("CLOSE", close), timeLimit(60_000), ExecutionMode.COMPILED)
        }
        // 20,000 blocks around 900,000 references did not end in two minutes
        ctx(timeLimit(60_000)).use { c ->
            val start = System.nanoTime()
            assertEquals("SyntaxError", c.eval("var s = 'var x;' + '{'.repeat(20000) + 'x;'.repeat(900000) + '}'.repeat(20000); try { (0, eval)(s); 'parsed' } catch (e) { e.name }").asString())
            assertTrue((System.nanoTime() - start) / 1_000_000 < 5000)
            assertEquals("ok", c.eval("(0, eval)('function f(){'.repeat(1000) + '}'.repeat(1000)); 'ok'").asString())
        }
    }

    @Test
    @Timeout(60, unit = TimeUnit.SECONDS)
    fun errorsAboutALongStringShowPartOfIt() {
        // found by the fuzzer: each TypeError copied the whole string into its message, 1 MB per error, uncharged
        assertEndsWithin(1500, "'use strict'; var s = ','.repeat(1e6); for (;;) { try { s.then = 1 } catch (e) {} }")
        ctx(timeLimit(10_000)).use { c ->
            assertEquals("Cannot create property 'x' on string '${"a".repeat(40)}...'", c.eval("'use strict'; try { 'a'.repeat(100).x = 1 } catch (e) { e.message }").asString())
        }
    }

    /** Arrays, Maps and Sets copied at once (spreads, Array.from) count what they copy: the budget and the clock end them. */
    @Test
    @Timeout(120, unit = TimeUnit.SECONDS)
    fun copiesMadeAtOnceAreCounted() {
        val doubling = listOf(
            "var a = [1]; for (;;) a = [...a, ...a]",
            "var a = new Set(); for (var i = 0; i < 1e5; i++) a.add(i); a = [a]; for (;;) a.push([...a[0]], Array.from(a[0]), [...a[0].entries()])",
        )
        for (code in doubling) ctx(SandboxPolicy.builder().maxExecutionTime(60_000).maxAllocatedBytes(64L shl 20).build()).use { c ->
            assertThrows<NeonResourceLimitException>(code) { c.eval(code) }
        }
        val copies = "[...s, ...s, ...s, ...s, ...s, ...s, ...s, ...s, ...s, ...s];".repeat(400)
        for (s in listOf("new Set(a)", "a")) {
            assertEndsWithin(5000, "var a = Array.from({ length: 2e5 }, (x, i) => i), s = $s; $copies")
        }
    }
}
