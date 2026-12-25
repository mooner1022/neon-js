// for-in loops that read (write, delete, redefine) what the key names: of the object itself and of others.
var out = [], P = (...a) => { out.push(a.map(String).join(' ')); };
function V(v) { return Object.is(v, -0) ? '-0' : typeof v + String(v); }
function sum(o) { var s = ''; for (var k in o) s += V(o[k]); return s; }
function other(o, p) { var s = ''; for (var k in o) s += V(p[k]) + V(o[k]); return s; }
function mut(o) { var s = ''; for (var k in o) { o[k] = o[k] + 1; s += V(o[k]); } return s; }
function grow(o) { var s = ''; for (var k in o) { s += V(o[k]); o['x' + k] = s.length; if (s.length > 30) break; s += V(o[k]); } return s; }
function shrink(o) { var s = ''; for (var k in o) { delete o.b; s += V(o[k]) + k.length; } return s; }
function redefine(o) { var s = ''; for (var k in o) { if (k === 'a') Object.defineProperty(o, 'b', { get() { return 'got'; }, enumerable: true, configurable: true }); s += V(o[k]); } return s; }
function prev(o) { var s = '', p; for (var k in o) { if (p) s += V(o[p]); s += V(o[k]); p = k; } return s + V(o[p]); }
function nested(o, q) { var s = ''; for (var k in o) for (var j in q) s += V(o[k]) + V(q[j]) + V(o[j]) + V(q[k]) + (k === j); return s; }
function esc(o) { var fs = []; for (let k in o) fs.push(() => o[k]); return fs.map(f => V(f())).join(); }
function lens(o) { var s = 0; for (var k in o) { s += k.length; if (k > 'b') s += k.charCodeAt(0); } return s + k; }
function get(o, k) { return o[k]; } function inl(o) { var s = ''; for (var k in o) s += V(get(o, k)); return s; }
function own(o) { var s = ''; for (var k in o) if (o.hasOwnProperty(k)) s += k + V(o[k]); return s; }
function num(o) { var s = 0; for (var k in o) s += o[k]; return s; } function cp(o) { var r = {}; for (var k in o) r[k] = o[k]; return JSON.stringify(r); }
function tr(o) { var s = ''; for (var k in o) { try { s += V(o[k]); if (k === 'b') throw k; } catch (e) { s += e.length + e; } finally { s += k; } } return s; }
class C { constructor(i) { this.p = i; this.q = -0; } get acc() { return 1; } } var acc = { a: 1, get b() { return 'g' + this.a; }, c: 3 }, five = i => ({ a: i, b: i / 2, c: 's', d: null, e: undefined, f: -i, g: 1.5 });
var arr = [1, , 'x']; arr.name = 'nm'; var par = Object.create({ inh: 1, a: 'hidden' }, { a: { value: 2, enumerable: true }, h: { value: 3 } }), frozen = Object.freeze({ a: 1, b: 2 }), prox = new Proxy({ a: 1, b: 2 }, { get(t, k) { return typeof k === 'string' ? 'p' + k : undefined; } });
var os = [i => five(i), i => ({ a: i }), i => new C(i), i => acc, i => arr, i => par, i => 'str', i => null, i => frozen, i => prox, i => ({}), i => ({ 1: i, b: 2, 0: i }), i => new String('ab'), i => { var o = five(i); delete o.c; return o; }, i => { var o = {}; for (var j = 0; j < 40; j++) o['k' + j] = j * i; return o; }, i => function () {}, i => Object.assign(Object.create(null), { z: i, y: 1 })];
var fs = [sum, o => other(o, five(3)), o => other(five(2), o), mut, grow, shrink, redefine, prev, o => nested(o, five(1)), esc, lens, inl, own, num, cp, tr];
for (var m = 0; m < os.length; m++) for (var f = 0; f < fs.length; f++) for (var i = 0; i < 24; i++) { var r; try { r = String(fs[f](os[i % 3 === 2 && i > 12 ? (m + 1) % os.length : m](i))); } catch (e) { r = e.name; } if (i > 10 && i % 4 === 0 || i > 22) P(m, f, i, r.length > 90 ? r.length + r.slice(0, 40) + r.slice(-40) : r); }
out.join('\n')
