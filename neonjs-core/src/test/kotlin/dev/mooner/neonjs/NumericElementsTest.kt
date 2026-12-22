package dev.mooner.neonjs

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.jit.CodeDefiners
import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.JvmCompiler
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Elements read and written as numbers (a GET_ELEM with the number check after it, the key of `a[k] += x`) give what the
 * interpreter gives, in the baseline and in the optimizing tier after its profile saw only numbers.
 */
class NumericElementsTest {
    private fun interpreted(src: String): String =
        NeonEngine.builder().executionMode(ExecutionMode.INTERPRETER).console(null).build().newContext().use { it.eval(src).asString() }

    /** [warm] and [expr] after [src], functions [names] compiled between them by the tier or by the baseline only. */
    private fun compiled(src: String, names: List<String>, warm: String, expr: String, tier: Boolean): String =
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .build().newContext().use { ctx ->
                ctx.agent.config.tier2 = true // (the interpreter profiles values)
                ctx.eval(src)
                ctx.eval(warm)
                for (n in names) {
                    val cb: CodeBlock = (ctx.eval(n).raw as JSClosure).code
                    val base = cb.baseline ?: JvmCompiler.compile(cb)!!.also { cb.baseline = it }
                    cb.compiled = base
                    if (tier) Jit.install(cb, T2.compile(cb, CodeDefiners.default) ?: fail("$n not compiled: ${T2.failureReasons.keys}"))
                }
                ctx.eval(expr).asString()
            }

    private fun same(src: String, names: List<String>, warm: String, expr: String) {
        val expected = interpreted("$src;\n$warm;\n$expr")
        assertEquals(expected, compiled(src, names, warm, expr, tier = false), "baseline")
        assertEquals(expected, compiled(src, names, warm, expr, tier = true), "optimizing tier")
    }

    private val src = """
        function get(a, i) { return a[i] * 2 }
        function bits(a, i) { return a[i] | 0 }
        function unused(a, i) { a[i]; return 'read' }
        function sum(a) { var s = 0; for (var i = 0; i < a.length; i++) s += a[i]; return s }
        function add(a, i, x) { a[i] += x; return a[i] }
        function inc(a, i) { return a[i]++ + ' ' + a[i] }
        function swap(a, i, j) { var t = a[i]; a[i] = a[j]; a[j] = t; return a[i] - a[j] }
        function mul(a, b, c, n) { for (var i = 0; i < n; i++) for (var j = 0; j < n; j++) for (var k = 0; k < n; k++) c[i * n + j] += a[i * n + k] * b[k * n + j]; return c }
        function attempt(f) { try { return String(f()) } catch (e) { return e.name + ': ' + e.message } }
        var names = ['get', 'bits', 'unused', 'sum', 'add', 'inc', 'swap', 'mul'];
        var dbl = [1.5, 2.5, 3.5, 4.5], f64 = new Float64Array(dbl), i32 = new Int32Array([1, -2, 3, 4]), u8 = new Uint8Array([1, 2, 255, 4]);
    """.trimIndent()
    private val names = listOf("get", "bits", "unused", "sum", "add", "inc", "swap", "mul")
    private val warm = """
        for (var r = 0; r < 40; r++) for (var a of [dbl.slice(), f64.slice(), i32.slice(), u8.slice()]) {
            get(a, r & 3); bits(a, r & 3); unused(a, r & 3); sum(a); add(a, r & 3, 1); inc(a, r & 3); swap(a, 0, 3); mul(a, a, a.slice(), 2)
        }
    """.trimIndent()

    @Test
    fun numbersOfEveryArray() = same(src, names, warm, """
        [dbl, f64, i32, u8, new Uint32Array([4294967295, 1, 2, 3]), new Float32Array([0.1, 1, NaN, -0]), new Uint8ClampedArray([1, 2, 3, 250]), new Int16Array([1, 2, 3, -4])].map(a =>
            [0, 1, 2, 3].map(i => [get(a, i), bits(a, i), 1 / get(a, i), add(a, i, 0.75), inc(a, i)]).join() + sum(a) + swap(a, 1, 2) + mul(a, a, a.slice(), 2)).join('|')
    """)

    @Test
    fun anythingElseIsReadAsUsual() = same(src, names, warm, """
        var log = [];
        var holes = [1, , 3]; var proto = [1, , 3]; Object.setPrototypeOf(proto, Object.create(Array.prototype, { 1: { get() { log.push('getter'); return 7 }, set(v) { log.push('set ' + v) } } }));
        var proxy = new Proxy([5, 6], { get(t, k) { log.push('get ' + String(k)); return t[k] }, set(t, k, v) { log.push('set ' + String(k)); t[k] = v; return true } });
        var big = new BigInt64Array([5n, 6n]); var sparse = [1, 2]; sparse[100000] = 3;
        var detached = new Float64Array(4); structuredClone_(detached);
        function structuredClone_(t) { try { t.buffer.transfer() } catch (e) {} }
        var odd = new Float64Array(1); new BigInt64Array(odd.buffer)[0] = 0x7ff86e656f6e6a73n;
        var objs = [holes, proto, proxy, big, sparse, detached, odd, 'str', { 0: 4, 1: '5' }, 12, null, undefined, [1n, 2n], ['3', '4'], [undefined, null], [{ valueOf() { log.push('valueOf'); return 9 } }]];
        objs.map(o => [0, 1, -1, 1.5, -0, NaN, 100000, 1e10, '0', '1', 'length', Symbol.iterator].map(k =>
            [get, bits, unused].map(f => attempt(() => f(o, k))).join()).join(';')).join('|') + log.join()
    """)

    @Test
    fun compoundAssignmentsKeepTheirKeysAndErrors() = same(src, names, warm, """
        var log = [];
        var key = { toString() { log.push('key'); return '1' } };
        var proxy = new Proxy([5, 6], { get(t, k) { log.push('get ' + String(k)); return t[k] }, set(t, k, v) { log.push('set ' + String(k) + v); t[k] = v; return true } });
        var frozen = Object.freeze([1, 2]);
        [[1, 2], [1, , 3], proxy, frozen, new BigInt64Array(2), { 1: 'a', '-1': 2, '1.5': 3 }, 'str', null, undefined].map(o => [0, 1, 5, -1, 1.5, -0, '1', key].map(k =>
            [() => add(o, k, 2), () => add(o, k, 'x'), () => add(o, k, 1n), () => inc(o, k)].map(attempt).join()).join(';') + (o && JSON.stringify(Object.entries(o).map(String)))).join('|') + log.join()
    """)

    /** `counts[word]`: numbers read with string keys, the profile's numbers are no array's elements. */
    @Test
    fun numbersOfDictionaries() = same(
        "function count(o, ws) { for (var i = 0; i < ws.length; i++) o[ws[i]] += 1; return o }\nfunction total(o, ks) { var s = 0; for (var i = 0; i < ks.length; i++) s += o[ks[i]]; return s }",
        listOf("count", "total"),
        "for (var r = 0; r < 40; r++) total(count({ a: 0, b: 0 }, ['a', 'b', 'a']), ['a', 'b'])",
        "[JSON.stringify(count({ a: 0, b: 0 }, ['a', 'b', 'c', 'a'])), total({ a: 1, b: 2 }, ['a', 'b']), total({ a: 1, b: '2' }, ['a', 'b', 'c'])].join('|')",
    )
}
