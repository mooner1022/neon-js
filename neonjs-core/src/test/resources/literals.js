// Object literals made in place or not at all, properties that are absent, defaults and branches decided by what is known
var out = [];
function show(name, v) { out.push(name + ': ' + (typeof v === 'string' ? v : JSON.stringify(v))); }
function err(f) { try { return f(); } catch (e) { return e.name + ' ' + (e instanceof ReferenceError ? '' : typeof e.message); } }
function times(n, f) { var r; for (var i = 0; i < n; i++) r = f(i); return r; }
var N = 40;

// defaults
function d1(a, b = 2, c = a + b) { return [a, b, c].join(); }
function d2(a, { b = 3, c: { d = 4 } = {}, ...rest } = {}, [e = 5, f] = []) { return [a, b, d, e, f, JSON.stringify(rest)].join(); }
function d3(a = b, b = 1) { return a + b; }
function d4(a, b = a, f = () => a + b) { a = 10; return [a, b, f()].join(); }
function d5(x = null, y = undefined, z = NaN) { return [x === null, y === undefined, z !== z, x ?? 'n', y ?? 'u', z || 'f'].join(); }
show('defaults', times(N, i => [d1(i), d1(i, undefined), d1(i, null), d1(i, 1, 2), d1(i, 0, undefined)]));
show('patterns', times(N, i => [d2(i), d2(i, undefined, undefined), d2(i, { b: 1, z: 2 }, [1, 2]), d2(i, { c: { d: 0 } }, 'xy'), d2(i, {}, [undefined, null])]));
show('pattern errors', times(N, i => [err(() => d2(1, null)), err(() => d2(1, { c: null })), err(() => d2(1, {}, 5)), err(() => d3()), d3(1), d3(undefined === 1 ? 1 : 7, 8)]));
show('defaults seen by closures', times(N, i => d4(i) + '|' + d4(i, 3) + '|' + d4(i, 3, () => 'x')));
show('nothing given', times(N, i => d5() + '|' + d5(1, 2, 3) + '|' + d5(undefined, null, 0)));

// tests decided in a call compiled in place
function pick(o) { return o?.a?.b ?? 'none'; }
function first(x, y, z) { return x || y && z; }
function kind(x) { if (x === undefined) return 'u'; if (x == null) return 'n'; if (!x) return 'f'; return typeof x; }
show('optional', times(N, i => [pick(null), pick(undefined), pick({}), pick({ a: null }), pick({ a: { b: i } }), pick({ a: { b: null } }), pick(i), pick('s')].join()));
show('and or', times(N, i => [first(0, 1, 2), first('', '', 2), first(i, 1, 2), first(null, undefined, 1), first(NaN, {}, 'z'), first(false, 0n, 1), first(0n, 1n, 3)].join()));
show('kinds', times(N, i => [kind(), kind(null), kind(0), kind(-0), kind(NaN), kind(''), kind('a'), kind(0n), kind(1n), kind({}), kind([]), kind(kind), kind(Symbol.iterator), kind(false), kind(true)].join()));
function loopsNever(n, go = false) { var s = 0; while (go) { s++; if (s > n) go = false; } for (; !go && s < n;) s += 2; do { s++; } while (false); return s; }
show('loops', times(N, i => [loopsNever(5), loopsNever(5, true), loopsNever(0, null)].join()));
function dead(debug) { if (debug) { for (var i = 0; i < 5; i++) out.push(i); return 1; } try { return debug ? 2 : 3; } finally { if (debug) out.push('no'); } }
show('dead code', times(N, i => dead(false) + dead(0) + dead()));
function tdz(k) { try { if (k) { return x + 1; } let x = k ? 1 : 2; const f = () => x; x = 5; return f() + x; let y; } catch (e) { return e.name; } }
show('tdz', times(N, i => [tdz(0), tdz(1), err(() => { a; let a = 1; }), err(() => { let q = q + 1; }), err(() => { const c = 1; c = 2; })].join()));
function switched(k) { switch (k) { case 0: let z = 1; return z; case 1: return err(() => { z = 3; return z; }); default: return typeof k; } }
show('tdz in a switch', times(N, i => [switched(0), switched(1), switched('')].join()));

// absent properties
var proto = { p: 1 }, opts = { a: 1 };
function read(o) { return [o.a, o.none, o.b === undefined, o.toString === Object.prototype.toString].join(); }
show('absent', times(N, i => read(opts) + '|' + read({ a: i })));
Object.prototype.none = 'now'; show('added to Object.prototype', times(3, i => read(opts) + '|' + read({ a: i }))); delete Object.prototype.none;
show('deleted again', times(N, i => read(opts) + '|' + read({ a: i })));
function late(o, n) { var s = ''; for (var i = 0; i < n; i++) { s += o.late; if (i == 3) o.late = 'x'; if (i == 6) Object.setPrototypeOf(o, { late: 'p' }); if (i == 8) delete o.late; } return s; }
show('added in the loop', times(N, i => late({}, 11) + '|' + late({ q: 1 }, 11) + '|' + late(Object.create(proto), 5)));
function lateProto(o, n) { var s = '', pr = Object.getPrototypeOf(o); for (var i = 0; i < n; i++) { s += o.w; if (i == 2) pr.w = i; if (i == 5) delete pr.w; } return s; }
show('added to the prototype in the loop', times(N, i => lateProto(Object.create({}), 8)));
show('absent of others', times(N, i => [[].zip, 'a'.zip, (5).zip, (() => 1).zip, new Map().zip, Object.create(null).zip, new Proxy({}, { get(t, k) { return 'P' + k; } }).zip, Symbol().zip].join()));
function getter(o) { return o.g + o.h; } show('a getter later', (() => { class G { } var r = []; for (var i = 0; i < 30; i++) { if (i == 20) Object.defineProperty(G.prototype, 'h', { get() { return 'got'; }, configurable: true }); var g = new G; g.g = i; r.push(getter(g)); } return r.slice(18, 22); })());

// literals
function point(x, y) { return { x: x, y: y }; }
function dist(a, b) { var dx = a.x - b.x, dy = a.y - b.y; return dx * dx + dy * dy; }
show('points', times(N, i => { var s = 0; for (var k = 0; k < 30; k++) s += dist(point(k, i), point(i, k)); return s; }));
function wr(n) { var s = 0; for (var i = 0; i < n; i++) { var o = { a: i, b: 0 }; o.b += o.a; o.a = o.b * 2; o.c = o.a; if (i % 7 == 3) o.d = 1; s += o.a + o.b + o.c + ('d' in o ? 100 : 0); } return s; }
show('written', times(N, i => wr(20)));
var kept = [];
function some(n) { kept.length = 0; for (var i = 0; i < n; i++) { var o = { i, sq: i * i }; if (o.sq % 5 == 1) kept.push(o); } return kept.map(o => o.i + ':' + Object.keys(o)).join(' '); }
show('kept sometimes', times(N, i => some(12)));
function same(a) { var o = { v: a }, p = o, h = [o, p, { o }]; p.v++; return [h[0] === h[1], h[2].o === o, o.v, h[2].o.v].join(); }
show('one object', times(N, i => same(i)));
function cyc(i) { var a = { i }, b = { a }; a.b = b; return a.b.a === a && a.b.a.b.a.i; } show('cycles', times(N, i => cyc(i)));
function nested(i) { var o = { p: { q: { r: i } }, s: [{ t: i }] }; o.p.q.r++; o.s[0].t--; return o.p.q.r + o.s[0].t; } show('nested', times(N, i => nested(i)));
function loopCarried(n) { var p = { x: 0, y: 1 }; for (var i = 0; i < n; i++) p = { x: p.y, y: p.x + p.y }; return p; } show('carried', times(N, i => loopCarried(30)));
function throws(i) { var o = { i, t: 0 }; try { o.t = 1; if (i % 3 == 0) throw o; o.t = 2; return o.t; } catch (e) { return e === o && e.t; } finally { o.t = 9; } } show('thrown', times(N, i => [throws(i), throws(i + 1), throws(i + 2)].sort().join()));
function* gen(n) { for (var i = 0; i < n; i++) { var o = { i, seen: 0 }; o.seen++; var got = yield o; o.seen += got; yield o.seen; } } show('in a generator', times(N, i => { var g = gen(3), r = []; for (var s = g.next(); !s.done; s = g.next(5)) r.push(typeof s.value === 'object' ? s.value.i + '/' + s.value.seen : s.value); return r.join(); }));
function empty(i) { var o = {}; o.a = i; o['b' + i % 2] = 1; o[i % 3] = 2; return JSON.stringify(o); } show('empty', times(N, i => [empty(i), empty(i + 1), JSON.stringify({}), Object.keys({}).length, Object.getPrototypeOf({}) === Object.prototype]));
function numbers(i) { var o = { n: i, m: 0.5 }; for (var k = 0; k < 9; k++) { o.n += k; o.m *= 2; } return o.n + o.m; } show('numbers', times(N, i => numbers(i)));
function big(i) { var o = { a: i, b: 2, c: 3, d: 4, e: 5, f: 6, g: 7, h: 8 }; o.h = o.a; o.c++; return o; } show('more than fit', times(N, i => big(i)));
show('changed Object.prototype', (() => { var r = []; for (var i = 0; i < 30; i++) { if (i == 15) Object.prototype.x9 = 'inherited'; var o = { a: i }; r.push(o.x9 === undefined ? 0 : o.x9); } delete Object.prototype.x9; return r.slice(13, 17); })());
show('a setter on Object.prototype', (() => { var log = []; Object.defineProperty(Object.prototype, 'sx', { set(v) { log.push(v); }, configurable: true }); var r = times(N, i => { var o = { sx: i }, q = {}; q.sx = i; return [Object.hasOwn(o, 'sx'), Object.hasOwn(q, 'sx')]; }); delete Object.prototype.sx; return r.concat(log.length); })());
function frozen(i) { var o = Object.freeze({ i }); o.i = 5; try { (function () { 'use strict'; o.i = 6; })(); } catch (e) { return e.name + o.i; } } show('frozen', times(N, i => frozen(i)));
function deep(o, n) { return n == 0 ? o.v : deep({ v: o.v + n, o }, n - 1); } show('recursion', times(N, i => deep({ v: i }, 12)));
function options(x, { scale = 1, shift = 0, round } = {}) { var v = x * scale + shift; return round ? Math.round(v) : v; }
show('options', times(N, i => [options(i), options(i, { scale: 2 }), options(i, { shift: 0.5, round: true }), options(i, { scale: undefined }), options(1, { scale: null })].join()));
if (typeof print === 'function') print(out.join('\n')); else if (typeof console === 'object' && typeof require === 'function') console.log(out.join('\n'));
out.join('\n');
