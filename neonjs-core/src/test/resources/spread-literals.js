// Object literals that start with a spread, `{ ...o, k: v }`, of every kind of source (spread-literals.txt: Node.js 24's results).
var out = [], log = [];
function show(o) {
  if (typeof o !== 'object' || o === null) return typeof o === 'symbol' ? 'sym' : Object.is(o, -0) ? '-0' : String(o);
  return '{' + Reflect.ownKeys(o).map(k => { var d = Object.getOwnPropertyDescriptor(o, k); return String(k) + (d.get ? '()' : '=' + show(d.value)) + (d.writable && d.enumerable && d.configurable ? '' : '!'); }).join(' ') + '}' +
    (Object.getPrototypeOf(o) === Object.prototype ? '' : Object.getPrototypeOf(o) === null ? 'null' : '^');
}
class P { constructor(a) { this.a = a; this.b = 2; } get g() { return 1; } m() {} } class Q extends P { #p = 1; c = 3; static s = 1; }
var sy = Symbol('s'), n = 0;
function cells(x) { var o = { a: 0.5, b: x, c: 's' }; for (var i = 0; i < 3; i++) o.a += 1.25; return o; }
var frozen = Object.freeze({ a: 1, b: 2 }), sealed = Object.seal({ a: 1, b: 2 }), hidden = Object.defineProperty({ a: 1, b: 2 }, 'a', { enumerable: false }), readOnly = Object.defineProperty({ a: 1, b: 2 }, 'a', { writable: false });
var getter = { a: 1, get b() { log.push('b'); return n++ % 3; }, c: 2 }, proto = JSON.parse('{"__proto__": 5, "a": 1}'), many = Object.fromEntries(Array.from({ length: 40 }, (_, i) => ['k' + i, i])), gone = { a: 1, b: 2, c: 3 }; delete gone.b;
var arr = Object.assign([7, 8], { a: 1 }), same = Object.setPrototypeOf(Object.assign([7, 8], { a: 1 }), Object.prototype), typed = Object.assign(new Uint8Array(2), { a: 3 });
var prox = new Proxy({ a: 1, b: 2 }, { ownKeys(t) { log.push('keys'); return Reflect.ownKeys(t); }, get(t, k) { log.push('get ' + String(k)); return t[k]; }, getOwnPropertyDescriptor(t, k) { log.push('desc ' + String(k)); return Reflect.getOwnPropertyDescriptor(t, k); } });
var sources = [
  () => ({ a: 1, b: 2 }), () => ({ b: 2, a: 1 }), () => cells(n++), () => cells(0.5), () => new P(5), () => new Q(6), () => ({}), () => null, () => undefined, () => 5, () => 'xyz', () => true, () => sy, () => arr, () => same, () => typed, () => frozen, () => sealed,
  () => hidden, () => readOnly, () => getter, () => proto, () => many, () => gone, () => prox, () => ({ 1: 'one', a: 2, 0: 'zero' }), () => ({ [sy]: 1, a: 2 }), () => Object.create({ a: 1 }, { z: { value: 1, enumerable: true } }), () => Object.assign(Object.create(null), { a: 1, b: 9 }),
  () => new Map([[1, 2]]), () => /x/g, () => function f() {}, () => new String('ab'), () => new Date(0), () => Object.assign(new Set([1]), { a: 1, f: 2 }), () => ({ a: undefined, b: null, c: -0, d: NaN }), () => (function () { return arguments; })(1, 2), () => ({ constructor: 1, toString: 2, a: 3 }),
];
var shapes = {
  alone: o => ({ ...o }), over: o => ({ ...o, a: 'new' }), add: o => ({ ...o, z: 1, y: 2 }), both: (o, i) => ({ ...o, b: i, z: i, a: i + 0.5 }), twice: o => ({ ...o, a: 1, a: 2 }), before: o => ({ q: 0, ...o }),
  two: o => ({ ...o, ...{ a: 'second', w: 1 }, w: 2 }), self: o => ({ ...o, ...o }), nested: o => ({ ...{ ...o, x: 1 }, y: { ...o } }), computed: (o, i) => ({ ...o, ['k' + i % 2]: i, a: 3 }), method: o => ({ ...o, m() { return 1; }, a: 4 }), access: o => ({ ...o, get a() { return 5; } }),
  protoKey: o => ({ ...o, __proto__: null, a: 6 }), shorthand: a => ({ ...a, a }), index: (o, i) => ({ ...o, 0: i, a: i }), choice: (o, i) => ({ ...(i % 3 ? o : null), a: i % 2 ? 'odd' : 'even', b: i > 4 && i }),
  loop: (o, i) => ({ ...o, a: (() => { var s = 0; for (var k = 0; k < i; k++) s += k; return s; })(), t: i }), uses: (o, i) => { var r = { ...o, a: i }; r.a += 1; r.n = r.a; return r; }, apart: (o, i) => { var { a, ...rest } = { ...o, a: i, e: 1 }; return { ...rest, a }; }, changed: o => { var r = { ...o }; o && typeof o === 'object' && !Object.isFrozen(o) && !Object.isSealed(o) && o.constructor === Object && !Array.isArray(o) && (o.late = 1); return r; },
  defaults: (o, i) => ({ ...{ a: 'd', x: 1, y: 2 }, ...o }), options: (o, i) => ({ ...o, ...{ a: i, zz: 0 }, a: i + 1 }), three: (o, i) => ({ ...o, a: 0, ...{ b: i, n: 1 }, c: 1, ...o, d: 1 }), maybe: (o, i) => ({ ...{ a: 1, u: 2 }, ...(i % 2 ? o : null), ...(i % 3 && { t: i }), z: 0 }),
  mixed: (o, i) => ({ ...{ a: 1 }, ['c' + i % 2]: 1, ...o, b: 1, __proto__: { p: 1 }, c: 2, ...{ d: 3 } }), local: (o, i) => { var d = { a: 1, w: i }; d.a += i; var r = { ...d, ...o, v: d }; d.w = 'after'; return r; }, ownKey: (o, i) => ({ ...o, a: 0, ...{ a: i } }).a,
  thrown: (o, i) => { try { return { ...o, a: i === 5 ? null.x : i }; } catch (e) { return { ...o, e: e.name }; } }, sum: (o, i) => { var r = { ...o, i, j: i * 2 }; return r.i + r.j; },
};
for (var name in shapes) for (var [k, source] of sources.entries()) {
  log = []; var f = shapes[name], r;
  for (var i = 0; i < 9; i++) r = f(source(), i);
  out.push(name + k + ' ' + show(r) + ' ' + log.slice(-6).join());
}
// one site with sources of many shapes, then of one; a chain of updates; what is not needed
function any(o, i) { return { ...o, i }; }
for (i = 0; i < 400; i++) { r = any(sources[i % sources.length](), i); if (i > 360) out.push(show(r)); } for (i = 0; i < 100; i++) r = any({ a: i, i: 0 }, i); out.push(show(r));
function chain(n) { var s = { count: 0, last: null, sum: 0.5 }; for (var i = 0; i < n; i++) { var old = s; s = { ...s, count: s.count + 1, sum: s.sum + i }; if (i % 50 === 49) s = { ...s, last: { ...old, last: null } }; } return s; }
for (i = 0; i < 20; i++) r = chain(200 + i); out.push(show(r));
function unused(n) { var t = 0; for (var i = 0; i < n; i++) t += { ...frozen, a: i }.a + { ...frozen, a: i }.b; return t; } for (i = 0; i < 20; i++) r = unused(300); out.push(r);
// a setter and a read-only property on Object.prototype are not asked
Object.defineProperty(Object.prototype, 'late1', { set(v) { out.push('set'); }, configurable: true }); Object.defineProperty(Object.prototype, 'late2', { value: 1, configurable: true });
for (i = 0; i < 20; i++) r = { ...{ x: 1 }, late1: i, late2: i }; delete Object.prototype.late1; delete Object.prototype.late2; out.push(show(r));
out.join('\n');
