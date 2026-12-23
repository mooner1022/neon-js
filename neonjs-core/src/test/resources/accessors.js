// Getters and setters compiled in place of the access, and functions whose `prototype` nothing has read yet.
var out = [];
function show(v) { return typeof v === 'string' ? JSON.stringify(v) : Array.isArray(v) ? '[' + v.map(show).join() + ']' : typeof v === 'function' ? 'function' : Object.is(v, -0) ? '-0' : String(v); }
function run(name, f, n) {
  var last;
  for (var i = 0; i < (n || 60); i++) { try { last = show(f(i)); } catch (e) { last = 'throws ' + e.name + (/^[a-z ]*$/.test(e.message) ? ' ' + e.message : ''); } }
  out.push(name + ' ' + last);
}
class P { constructor(x) { this.x = x; this.log = 0; } get dbl() { return this.x * 2; } set dbl(v) { this.x = v / 2; } get self() { return this; } get calls() { return this.log++; }
  get bad() { throw new RangeError('bad'); } set bad(v) { this.x = v; throw new TypeError('bad set'); } get chain() { return this.dbl + this.dbl; } set ret(v) { this.x = v; return 77; } get only() { return 1; } set wo(v) { this.x = v; }
  static get kind() { return this.name; } get big() { var s = 0; for (var i = 0; i < 5; i++) s += this.x * i; return s; } get fn() { return v => v + this.x; } }
class Q extends P { get dbl() { return super.dbl + 1; } set dbl(v) { super.dbl = v * 2; } get own() { return this.chain; } }
run('getter', i => new P(i).dbl); run('getter in a loop', i => { var p = new P(i), s = 0; for (var j = 0; j < 9; j++) s += p.dbl; return s; });
run('setter', i => { var p = new P(1); var r = p.dbl = i; return [r, p.x]; }); run('setter gives the value', i => { var p = new P(1); return [p.ret = 'v', p.x]; });
run('both', i => { var p = new P(i); p.dbl += 4; p.dbl++; ++p.dbl; return [p.dbl--, p.x, p.dbl ||= 5, p.dbl &&= 8, p.x]; });
run('counted', i => { var p = new P(1), s = 0; for (var j = 0; j < 5; j++) s = s * 10 + p.calls; return [s, p.log]; });
run('throws', i => { var p = new P(i); try { return p.bad; } catch (e) { return [e.name, e.message]; } }); run('setter throws', i => { var p = new P(0); try { p.bad = i; } catch (e) { return [e.name, p.x]; } });
run('uncaught', i => new P(i).bad); run('chain', i => new P(i).chain); run('inherited', i => { var q = new Q(i); q.dbl = i; return [q.dbl, q.own, q.x]; });
run('getter only', i => { 'use strict'; var p = new P(1); try { p.only = 2; } catch (e) { return e.name; } }); run('getter only sloppy', Function('i', 'var p = { get a() { return 1; } }; p.a = 2; return p.a;')); run('setter only', i => { var p = new P(1); p.wo = i; return [p.wo, p.x]; });
run('static', i => P.kind + Q.kind); run('loop in it', i => new P(i).big); run('a function from it', i => new P(i).fn(1)); run('self', i => new P(i).self.self.x);
run('literal', i => { var o = { v: i, get a() { return this.v; }, set a(x) { this.v = x + 1; } }; o.a = o.a + 1; o.a = o.a + 1; return [o.a, o.v]; });
run('sloppy this', Function('i', 'var o = { get t() { return this === o; }, set s(v) { this.z = v; } }; o.s = i; return [o.t, o.z];')); run('numbers', i => { var o = { n: 0.5, get h() { return this.n / 2; } }, s = 0; for (var j = 0; j < 20; j++) { s += o.h; o.n += 0.25; } return s; });
var proto = { get g() { return 'one'; }, set g(v) { this.l = 'one' + v; } }; var kid = Object.create(proto); function readG(o) { return o.g; } function setG(o, v) { o.g = v; return o.l; }
run('kid', i => [readG(kid), setG(kid, i)]);
Object.defineProperty(proto, 'g', { get() { return 'two'; }, set(v) { this.l = 'two' + v; }, configurable: true }); run('redefined', i => [readG(kid), setG(kid, i)]);
Object.defineProperty(proto, 'g', { value: 'data', writable: true, configurable: true }); run('data now', i => [readG(kid), setG(Object.create(proto), i)]);
run('changed as it runs', i => { var a = { get v() { if (++n === 3) Object.defineProperty(a, 'v', { get() { return 'new'; } }); return n; } }, n = 0, r = []; Object.defineProperty(a, 'v', { configurable: true }); for (var j = 0; j < 6; j++) r.push(a.v); return r; });
run('two shapes', i => { var a = { get v() { return 1; } }, b = { q: 0, get v() { return 2; } }, r = 0; for (var j = 0; j < 10; j++) r = r * 3 + (j % 2 ? a : b).v; return r; });
run('accessor of a builtin', i => [new Map([[1, 2]]).size, new Uint8Array(5).length, /a/gi.flags]); run('on a primitive', Function('i', 'if (!i) Object.defineProperty(Number.prototype, "tw", { get() { return typeof this; }, configurable: true }); return (5).tw;'));
run('super access', i => { class A { get v() { return this.k; } } class B extends A { constructor() { super(); this.k = i; } get v() { return super.v + 1; } } return new B().v; });
run('recursive', i => { var o = { n: 0, get r() { return this.n++ < 5 ? this.r + 1 : 0; } }; return o.r; }); run('deep', i => { var o = { get a() { return this.b; }, get b() { return this.c; }, get c() { return this.d; }, get d() { return 4; } }; return o.a; });
run('arguments', i => { var o = { set a(v) { this.n = arguments.length; }, get a() { return arguments.length; } }; o.a = 1; return [o.n, o.a]; }); run('default', i => { var o = { set a([x, y = 3]) { this.s = x + y; } }; o.a = [1]; return o.s; });
run('stack', i => { var o = { get boom() { return null.x; } }; function outer() { return o.boom; } try { outer(); } catch (e) { var s = String(e.stack); return [s.indexOf('boom') >= 0, s.indexOf('outer') > s.indexOf('boom')]; } });
run('tail', i => { 'use strict'; var o = { get t() { return f(1); } }; function f(x) { return x + 1; } return o.t; }); run('generator uses it', i => { var o = { k: 1, get v() { return this.k++; } }; function* g() { yield o.v; yield o.v + o.v; } return [...g()]; });
// functions and their `prototype`
function mk() { return function F(a, b) { this.a = a; }; } function mkStrict() { 'use strict'; return function S(a) { this.a = a; }; } function mkGen() { return function* G() { yield 1; }; } function mkAsyncGen() { return async function* AG() {}; }
for (const [name, m] of [['sloppy', mk], ['strict', mkStrict], ['generator', mkGen], ['async generator', mkAsyncGen], ['arrow', () => () => 1], ['async', () => async function A() {}], ['method', () => ({ m() {} }).m], ['class', () => class C { static s = 1; }]]) {
  run(name + ' keys', i => Reflect.ownKeys(m())); run(name + ' prototype', i => { var f = m(), p = f.prototype; return [typeof p, p === f.prototype, p && Reflect.ownKeys(p), p && p.constructor === f, p && Object.getPrototypeOf(p) === Object.prototype]; });
  run(name + ' descriptor', i => { var d = Object.getOwnPropertyDescriptor(m(), 'prototype'); return d ? [typeof d.value, d.writable, d.enumerable, d.configurable] : 'none'; });
  run(name + ' own', i => { var f = m(); return ['prototype' in f, f.hasOwnProperty('prototype'), Object.keys(f), JSON.stringify(Object.getOwnPropertyDescriptors(f).length)]; });
}
run('new', i => { var F = mk(), f = new F(1); return [f.a, f instanceof F, Object.getPrototypeOf(f) === F.prototype, f.constructor === F]; }); run('new strict', i => { var F = mkStrict(), f = new F(1); return [f instanceof F, Object.getPrototypeOf(f) === F.prototype]; });
run('two functions', i => { var F = mk(), G = mk(); return [F.prototype !== G.prototype, new F instanceof G, new F instanceof F]; }); run('prototype set', i => { var F = mk(); F.prototype = { z: i }; return [new F().z, F.prototype.z]; }); run('strict prototype set', i => { var F = mkStrict(); F.prototype = { z: i }; return [new F(1).z, F.prototype.z]; });
run('prototype a number', i => { var F = mk(), G = mkStrict(); F.prototype = i + 0.5; G.prototype = i; G.prototype += 1.5; F.prototype *= 2; return [F.prototype, G.prototype, Object.getPrototypeOf(new F) === Object.prototype]; });
run('others not changed', i => [typeof mk().prototype, typeof mkStrict().prototype]); run('added to', i => { var F = mk(); F.x = 1; F.y = 2; F.prototype.k = 3; F.z = 4; return [Object.keys(F), new F().k, F.x + F.y + F.z]; });
run('statics first', i => { var F = mkStrict(); F.x = 1; F.y = 2; return [Reflect.ownKeys(F), F.prototype.constructor === F, F.x, F.y]; }); run('deleted names', i => { var F = mk(); delete F.name; delete F.length; F.q = 1; F.r = 2; F.s = 3; return [Reflect.ownKeys(F), F.prototype.constructor === F, F.q, F.s]; });
run('delete prototype', i => { 'use strict'; var F = mk(); try { delete F.prototype; } catch (e) { return [e.name, typeof F.prototype]; } }); run('frozen', i => { var F = Object.freeze(mk()); F.prototype.a = 1; return [new F() instanceof F, F.prototype.a, Object.getOwnPropertyDescriptor(F, 'prototype').writable]; });
run('defined', i => { var F = mk(); Object.defineProperty(F, 'prototype', { value: 5, writable: false }); return [F.prototype, Object.getOwnPropertyDescriptor(F, 'prototype').writable]; }); run('defined not writable', i => { var F = mkStrict(); Object.defineProperty(F, 'prototype', { writable: false }); return [typeof F.prototype, F.prototype.constructor === F]; });
run('copied', i => { var F = mk(); F.a = 1; var o = { ...F }, p = Object.assign({}, F); return [Reflect.ownKeys(o), Reflect.ownKeys(p), 'prototype' in o]; }); run('prototype changed', i => { var F = mk(); Object.setPrototypeOf(F, { up: i }); return [F.up, F.prototype.constructor === F, Reflect.ownKeys(F)]; });
run('bound', i => { var F = mk(), B = F.bind(null, 7), b = new B; return [b.a, b instanceof B, b instanceof F, 'prototype' in B]; }); run('extends', i => { var F = mk(); class K extends F { constructor() { super(3); } } var k = new K; return [k.a, k instanceof F, Object.getPrototypeOf(K.prototype) === F.prototype]; });
run('Reflect.construct', i => { var F = mk(), G = mkStrict(), o = Reflect.construct(F, [1], G); return [o instanceof G, o instanceof F, o.a]; }); run('generator objects', i => { var G = mkGen(), g = G(); return [g instanceof G, Object.getPrototypeOf(g) === G.prototype, g.next().value]; });
run('names', i => { var o = { f: function () {}, a: () => 1, ['c' + 1]: function () {}, get g() { return 1; } }; return [o.f.name, o.a.name, o.c1.name, Object.getOwnPropertyDescriptor(o, 'g').get.name, mk().name, mk().length, (function () {}).name]; });
run('read in a loop', i => { var F = mk(), s = 0; for (var j = 0; j < 9; j++) { if (F.prototype.constructor === F) s++; if (j === 4) F.prototype = { constructor: F }; } return s; }); run('arguments of a function', i => { var F = mk(); return [F.arguments == null, F.caller == null, 'arguments' in F, F.hasOwnProperty('caller')]; });
if (typeof print === 'function') print(out.join('\n')); else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
