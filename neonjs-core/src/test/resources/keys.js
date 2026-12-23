// An object's keys, values and entries, for-in, Object.freeze and JSON.stringify.
var out = [], P = (...a) => { out.push(a.map(String).join(' ')); };
class A { constructor(x) { this.x = x; this.y = 'q' + x; } get g() { return 1; } toJSON2() {} }
class B extends A { constructor(x) { super(x); this['a"b\n'] = x / 4; } toJSON(k) { return { k, x: this.x }; } }
var sym = Symbol('s');
function mk(i) { switch (i % 14) { case 0: return { a: i, b: 'x' + i, c: [i, { d: i }] }; case 1: return new A(i); case 2: return new B(i); case 3: return { b: 1, 5: i, a: 2, 1: 3 };
 case 4: { var o = { a: 1, b: 2, c: 3 }; delete o.b; o.z = undefined; return o; } case 5: return [i, , 'x']; case 6: return Object.create({ inh: 1, a: 5 }, { hid: { value: 1 }, v: { value: i, enumerable: true } });
 case 7: return { get a() { return i; }, b: i, [sym]: 1 }; case 8: return new Proxy({ p: i, q: 'é\ud800' }, { ownKeys(t) { return ['q', 'p']; } }); case 9: return Object.freeze({ a: i, b: { c: i } });
 case 10: return { u: undefined, f() {}, n: null, t: true, F: false, i: Infinity, z: -0, e: 1e21, s: 1.5e-9, 'k k': 0.1 + i }; case 11: return 'str' + i; case 12: { var d = {}; for (var j = 0; j < 30; j++) d['k' + j] = j; delete d.k3; return d; } default: return {}; } }
function forin(o) { var r = ''; for (var k in o) r += k + ';'; return r; }
function kk(o) { return Object.keys(o).join(); } function vv(o) { return String(Object.values(o).length); } function ee(o) { return Object.entries(o).map(e => e.length + String(e[0])).join(); }
function fz(o) { var r = Object.freeze(o); return Object.isFrozen(r) && r === o; }
function st(o) { return JSON.stringify(o); } function stg(o) { return JSON.stringify(o, null, 2); } function str(o) { return JSON.stringify(o, (k, v) => typeof v === 'number' ? v + 1 : v); } function stl(o) { return JSON.stringify(o, ['a', 'b', 'x']); }
function lit(i) { var o = { a: i, b: i + 1 }; o.a = 5; var k = Object.values(o); o.a = 6; var q = Object.freeze(o); q.a = 9; try { 'use strict'; o.c = 1; } catch (e) {} return k[0] + k[1] + o.a + ('c' in o ? 1000 : 0) + Object.keys({ z: 1, y: i }).length; }
function hot(i) { var o = Object.freeze({ a: i, b: 2 }); o.a = 100; return o.a + o.b; }
var h = 0; function add(s) { s = String(s); for (var i = 0; i < s.length; i++) h = (h * 31 + s.charCodeAt(i)) | 0; }
for (var r = 0; r < 60; r++) { for (var i = 0; i < 14; i++) { var o = mk(i + r * 14); add(forin(o)); add(kk(o)); add(vv(o)); add(ee(o)); add(st(o)); add(stg(o)); add(str(o)); add(stl(o)); add(lit(i)); add(hot(i)); if (r % 7 == 3) add(fz(o)); if (r < 1) { P(forin(o), kk(o), st(o), stl(o), ee(o)); P(stg(o)); P(str(o)); } } add('' + r); }
P(h);
for (var i = 0; i < 3000; i++) { add(lit(i)); add(hot(i)); add(kk(mk(0))); add(vv(mk(1))); add(ee(mk(9))); add(forin(mk(1))); } P(h);
for (var i = 0; i < 300; i++) { var m = mk(i); add(kk(m)); add(vv(m)); add(ee(m)); add(forin(m)); add(fz(m)); add(lit(m && m.a)); } P(h);
// changed while enumerated or written
var o = { a: 1, b: { toJSON() { delete o.c; o.d = 5; return 'B'; } }, c: 3, d: 4 }; P(st(o)); P(st(o));
for (var j = 0; j < 3; j++) { var q = { a: 1, b: 2, c: 3 }; var r2 = ''; for (var k in q) { r2 += k; if (k == 'a') { delete q.b; q.z = 1; } } P(r2); }
Object.prototype.late = 1; P(forin({ a: 1 }), forin(new A(1))); delete Object.prototype.late; P(forin({ a: 1 })); A.prototype.en = 1; P(forin(new B(1))); delete A.prototype.en; P(forin(new B(1)));
Object.prototype.toJSON = function () { return 'P'; }; P(st({ a: 1 }), st([1])); delete Object.prototype.toJSON; P(st({ a: 1 }), st([1]));
var f1 = Object.freeze({ a: 1, b: 2 }), f2 = Object.freeze({ a: 1, b: 2 }); (function () { 'use strict'; try { f1.a = 2; } catch (e) { P(e instanceof TypeError); } try { delete f2.b; } catch (e) { P(e instanceof TypeError); } try { f2.n = 1; } catch (e) { P(e instanceof TypeError); } })(); P(st(f1), st(f2), JSON.stringify(Object.getOwnPropertyDescriptor(f1, 'a')));
class Pv { #p = 1; q = 2; inc() { return ++this.#p; } } var pv = Object.freeze(new Pv()); P(pv.inc(), pv.inc(), Object.isFrozen(pv), kk(pv));
var acc = Object.freeze({ get a() { return 7; }, set a(v) { P('set', v); }, [sym]: 3 }); acc.a = 5; acc[sym] = 9; P(acc.a, acc[sym]);
P(Object.isFrozen(Object.preventExtensions({ a: 1 })), Object.isSealed(Object.seal({ a: 1 })));
out.join('\n')
