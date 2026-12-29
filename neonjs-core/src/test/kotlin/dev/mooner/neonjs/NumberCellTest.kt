package dev.mooner.neonjs

import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.runtime.Attr
import dev.mooner.neonjs.runtime.JSObject
import dev.mooner.neonjs.runtime.PropertyMap
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Number properties the optimizing tier writes in place (PropertyMap.NumberCell): never seen as anything but numbers. */
class NumberCellTest {
    private fun context(mode: ExecutionMode): NeonContext {
        val ctx = NeonEngine.builder().executionMode(mode).jitThreshold(6).backgroundCompilation(false).console(null).build().newContext()
        ctx.agent.config.tier2 = true
        return ctx
    }

    @Test
    fun aSlotReadAsAValueHoldsTheNumberAgain() {
        val o = JSObject(null)
        val m = o.ensureProps()
        val i = m.add("x", 0.5, Attr.ALL)
        assertFalse(m.cells)
        m.putNumber(i, 1.5)
        val cell = m.slot(i)
        assertTrue(cell is PropertyMap.NumberCell)
        assertTrue(m.cells)
        m.putNumber(i, -0.0)
        assertSame(cell, m.slot(i))
        assertEquals(-0.0, m.at(i))
        assertEquals(-0.0, m.slot(i))
        // (what the slot held was no number: a value, not a cell)
        m.put(i, "s")
        m.putNumber(i, 2.5)
        assertEquals(2.5, m.slot(i))
    }

    /** What compiled code calls, for the slots of the object and those of its array. */
    @Test
    fun everySlotOfCompiledCode() {
        val o = JSObject(null)
        val m = o.ensureProps()
        for (k in 0 until 7) m.add("k$k", k + 0.5, Attr.ALL)
        val put = listOf<(Double) -> Unit>({ PropertyMap.putNumber0(o, it) }, { PropertyMap.putNumber1(o, it) }, { PropertyMap.putNumber2(o, it) },
            { PropertyMap.putNumber3(o, it) }, { PropertyMap.putNumberAt(o, it, 4) }, { PropertyMap.putNumberAt(o, it, 5) }, { PropertyMap.putNumberAt(o, it, 6) })
        for (round in 1..3) for (k in 0 until 7) {
            put[k](k * 10.25 + round)
            assertTrue(m.slot(k) is PropertyMap.NumberCell)
            for (j in 0 until 7) if (j != k && round == 1 && j > k) assertEquals(j + 0.5, m.at(j))
        }
        for (k in 0 until 7) {
            assertEquals(k * 10.25 + 3, PropertyMap.cellAt(o, k))
            assertEquals(k * 10.25 + 3, m.slot(k))
        }
    }

    @Test
    fun aCopiedMapHasValuesOfItsOwn() = context(ExecutionMode.INTERPRETER).use { ctx ->
        val o = ctx.eval("({ x: 0.5, y: 1 })").raw as JSObject
        val m = o.props!!
        m.putNumber(0, 1.5)
        val copy = JSObject(o.proto)
        assertTrue(copy.startAs(m))
        m.putNumber(0, 2.5)
        assertEquals(1.5, copy.at(0))
        assertEquals(2.5, m.at(0))
    }

    @Test
    fun theTierWritesInPlace() = context(ExecutionMode.ADAPTIVE).use { ctx ->
        val o = ctx.eval("function f(o, n) { for (var i = 0; i < n; i++) o.x = o.x + 0.5 } var o = { x: 0.5 }; for (var k = 0; k < 100; k++) f(o, 50); o").raw as JSObject
        assertTrue(o.props!!.slot(0) is PropertyMap.NumberCell)
        assertEquals(2500.5, ctx.eval("o.x").asDouble())
    }

    /** Entered in the middle of nested loops (on-stack replacement), where the checks moved out of them are made again. */
    @Test
    fun loopsEnteredInTheMiddle() {
        val src = """
            function P(x, v, m) { this.x = x; this.v = v; this.m = m }
            function run(n) {
              var b = [new P(0, 0.5, 2), new P(3, -0.25, 1), new P(-4, 0.125, 0.5)], i, j, p, q, d;
              for (var s = 0; s < n; s++) {
                for (i = 0; i < b.length; i++) {
                  p = b[i];
                  for (j = i + 1; j < b.length; j++) { q = b[j]; d = (p.x - q.x) * 0.001; p.v -= d * q.m; q.v += d * p.m }
                }
                for (i = 0; i < b.length; i++) { p = b[i]; p.x += p.v * 0.01 }
              }
              return JSON.stringify(b);
            }
            run(20000)
        """
        val expected = context(ExecutionMode.INTERPRETER).use { it.eval(src).asString() }
        val before = T2.compiledCount.get()
        assertEquals(expected, context(ExecutionMode.ADAPTIVE).use { it.eval(src).asString() })
        assertTrue(T2.compiledCount.get() > before)
        assertTrue(T2.failureReasons.keys.none { "VerifyError" in it }, T2.failureReasons.keys.toString())
    }

    /** Fields written in loops of many shapes and read in every way there is, objects aliased and copied. */
    @Test
    fun asTheInterpreter() {
        for (shard in listOf(3, 17)) {
            val src = "var SHARDS = 40, SHARD = $shard;$SCRIPT"
            val expected = context(ExecutionMode.INTERPRETER).use { it.eval(src).asString() }
            assertEquals(expected, context(ExecutionMode.ADAPTIVE).use { it.eval(src).asString() })
            // (code the JVM refused would only have been slower)
            assertTrue(T2.failureReasons.keys.none { "VerifyError" in it }, T2.failureReasons.keys.toString())
        }
    }

    private companion object {
        const val SCRIPT = """
var out = [];
function show(v) { return typeof v === 'number' ? (Object.is(v, -0) ? '-0' : String(v)) : typeof v === 'object' && v ? JSON.stringify(v) : typeof v + ':' + String(v) }
function log(n, v) { out.push(n + ' ' + show(v)) }
function P(x, y) { this.x = x; this.y = y }
var starts = [0.5, 1, -0, NaN, 1e300, 4e9, -7, 0], steps = [0.25, 1, -0.5, 0, 1e10];
// writers: warmed up so that the optimizing tier compiles them, each a different shape of code
var W = {
  add: function (o, n, d) { for (var i = 0; i < n; i++) o.x = o.x + d },
  comp: function (o, n, d) { for (var i = 0; i < n; i++) { o.x += d; o.y -= o.x * 0.5 } },
  old: function (o, n, d) { var s = 0; for (var i = 0; i < n; i++) { var a = o.x; o.x = a + d; var b = o.x; o.x = b * 0.5; s += a - b + o.x } o.y = s },
  swap: function (o, n, d) { for (var i = 0; i < n; i++) { var a = o.x, b = o.y; o.x = b + d; o.y = a } },
  keep: function (o, n, d) { var l = []; for (var i = 0; i < n; i++) { var a = o.x; o.x = a + d; if (i % 5 == 0) l.push(a, o.x) } o.l = l.length > 4 ? l.slice(0, 4) : l },
  post: function (o, n, d) { var s = 0; for (var i = 0; i < n; i++) { s += o.x++; o.y = s * d } },
  call: function (o, n, d) { for (var i = 0; i < n; i++) { o.x = o.x + d; if (i % 7 == 3) touch(o) } },
  cond: function (o, n, d) { for (var i = 0; i < n; i++) { if (i & 1) o.x = o.x * 0.75; else o.y = o.x + d } },
  neg: function (o, n, d) { for (var i = 0; i < n; i++) { o.x = -o.x; o.y = o.x * d } },
  max: function (o, n, d) { for (var i = 0; i < n; i++) { o.x = Math.max(o.x, i * d); o.y = Math.sqrt(o.x < 0 ? -o.x : o.x) } },
  two: function (o, n, d) { var q = o; for (var i = 0; i < n; i++) { o.x = o.x + d; q.x = q.x + o.x * 0.001; o.y = q.x } },
  grow: function (o, n, d) { for (var i = 0; i < n; i++) { o.x = o.x + d; if (i == n - 1) o.z = o.x; o.x = o.x + d } },
  str: function (o, n, d) { for (var i = 0; i < n; i++) { o.x = o.x + d; if (i == n - 1) o.x = 's' + o.x } },
  thr: function (o, n, d) { try { for (var i = 0; i < n; i++) { o.x = o.x + d; if (i == n - 1) o.none.f } } catch (e) { o.y = o.x } }
};
var touched = 0;
function touch(o) { touched = o.x; if (o.x > 1e5) o.x = 1.5 }
// readers: every way a slot is read
var R = {
  get: function (o) { return [o.x, o.y, o['x'], o['y']] },
  type: function (o) { return typeof o.x + typeof o.y },
  json: function (o) { return JSON.stringify(o) },
  vals: function (o) { return Object.values(o).map(show).join() },
  ents: function (o) { return Object.entries(o).map(function (e) { return e[0] + show(e[1]) }).join() },
  spread: function (o) { var c = { ...o }; c.x = 9.5; var r = [o.x, c.x, c.y]; W.add(c, 8, 0.5); r.push(o.x, c.x); W.add(o, 8, 0.25); r.push(o.x, c.x); return r },
  assign: function (o) { var c = Object.assign({}, o); W.add(o, 8, 0.25); return [c.x, o.x, c.y] },
  desc: function (o) { var d = Object.getOwnPropertyDescriptor(o, 'x'); return show(d.value) + d.writable },
  descs: function (o) { return Object.keys(Object.getOwnPropertyDescriptors(o)).join() + show(Object.getOwnPropertyDescriptors(o).x.value) },
  freeze: function (o) { Object.freeze(o); W.add(o, 9, 0.5); 'use strict'; return [o.x, Object.isFrozen(o)] },
  def: function (o) { Object.defineProperty(o, 'x', { value: o.x, writable: false }); W.add(o, 9, 0.5); return o.x },
  acc: function (o) { var v = o.x; Object.defineProperty(o, 'x', { get: function () { return v }, set: function (n) { v = n * 2 }, configurable: true }); W.add(o, 3, 0.5); return o.x },
  del: function (o) { var v = o.x; delete o.x; o.x = v; W.add(o, 9, 0.5); return [v, o.x] },
  proto: function (o) { var c = Object.create(o); var a = c.x; W.add(c, 9, 0.5); return [a, c.x, o.x, c.hasOwnProperty('x')] },
  destr: function (o) { var { x, y, ...r } = o; return [x, y, Object.keys(r).join()] },
  forin: function (o) { var s = ''; for (var k in o) s += k + show(o[k]); return s },
  refl: function (o) { Reflect.set(o, 'y', o.x); return [Reflect.get(o, 'x'), Reflect.get(o, 'y')] },
  eq: function (o) { var a = o.x; return [a === o.x, Object.is(a, o.x), o.x == o.x, [o.x].includes(o.x), [o.x].indexOf(o.x)] },
  map: function (o) { var m = new Map([[o.x, 1]]); return [m.get(o.x), new Set([o.x, o.x]).size] },
  strs: function (o) { return '' + o.x + String(o.y) + String(o.x) },
  arr: function (o) { var a = [o.x, o.y]; W.add(o, 9, 0.5); return [a[0], a[1], o.x] },
  clos: function (o) { var v = o.x, f = function () { return v }; W.add(o, 9, 0.5); return [f(), o.x] },
  bits: function (o) { return [o.x | 0, o.y >>> 0, ~o.x] },
  arg: function (o) { return (function (a) { W.add(o, 9, 0.5); return [arguments[0], a, o.x] })(o.x) },
  ta: function (o) { var t = new Float64Array(2); t[0] = o.x; t.set([o.y], 1); return [t[0], t[1]] },
  bool: function (o) { return [!o.x, o.x ? 1 : 2, o.x || 'f', o.y && 't', o.x ?? 'n'] }
};
for (var w in W) for (var k = 0; k < 40; k++) W[w](new P(k + 0.5, k * 1.25), 40, 0.5);
var n = 0;
for (var w in W) for (var r in R) {
  if (n++ % SHARDS != SHARD) continue;
  for (var a of starts) for (var d of steps) {
    var o = new P(a, a * 2); W[w](o, 12, d);
    var res; try { res = R[r](o) } catch (e) { res = e.name }
    log(w + '/' + r + '/' + a + '/' + d, Array.isArray(res) ? res.map(show).join(';') : res);
    log('  after', o.x);
  }
}
// the global object, classes, objects shared between functions, and reads in the same loop as the writes
globalThis.gx = 0.5;
function gl(n) { for (var i = 0; i < n; i++) globalThis.gx = globalThis.gx + 0.5; return gx }
for (var k = 0; k < 30; k++) gl(30); log('global', gl(5)); log('gx', gx); gx = 3.5; log('gl', gl(3));
class C { #p = 0.5; q = 1.5; inc(n) { for (var i = 0; i < n; i++) { this.#p += 0.5; this.q *= 1.01 } return this.#p + this.q } get p() { return this.#p } }
class D extends C { inc(n) { return super.inc(n) + this.q } }
var c = new C, dd = new D; for (var k = 0; k < 60; k++) { c.inc(20); dd.inc(20) } log('c', c.inc(3)); log('p', c.p); log('d', dd.inc(3)); log('q', dd.q);
function body(bs, n) { for (var s = 0; s < n; s++) for (var i = 0; i < bs.length; i++) { var a = bs[i]; for (var j = i + 1; j < bs.length; j++) { var b = bs[j], dx = a.x - b.x; a.y -= dx * 0.01; b.y += dx * 0.01; } a.x += a.y * 0.01 } }
var bs = [new P(1, 2), new P(3, 4), new P(5, 0.5)]; for (var k = 0; k < 60; k++) body(bs, 5); bs.forEach(function (b) { log('b', b) });
var same = new P(1, 2), al = [same, same]; for (var k = 0; k < 60; k++) body(al, 5); log('alias', same);
out.join('\n')
        """
    }
}
