'use strict';
// direct calls: every function is called often enough to be compiled, then in the odd ways
var out = [], done;
function rec(f) { var r; try { r = f() } catch (e) { r = (e && e.name) + ': ' + (e && e.message) } out.push(typeof r === 'object' ? JSON.stringify(r) : String(r)) }
function warm(f, n) { for (var i = 0; i < (n || 6000); i++) f(i) }
function fib(n) { return n < 2 ? n : fib(n - 1) + fib(n - 2) }
warm(function () { fib(6) }); rec(function () { return fib(18) });
// kinds that were not seen
rec(function () { return fib('9') }); rec(function () { return fib({ valueOf() { return 7 } }) }); rec(function () { return fib(undefined) }); rec(function () { return fib(5n) });
// arguments missing and more than the parameters
function sum3(d, a, b, c) { return d ? sum3(d - 1, a, b, c) : a + '|' + b + '|' + c }
function few(d, a) { return d ? few(d - 1, a) : sum3(1, a) } function many(d) { return d ? many(d - 1, 1, 2, 3) : sum3(1, 'x', 'y', 'z') }
warm(function (i) { sum3(3, i, i, i); few(2, i); many(2) }); rec(function () { return few(3, 'q') }); rec(function () { return many(3) });
// this: sloppy, strict, primitive, arrow
var glob = this;
function sloppy(d) { return d ? sloppy.call(this, d - 1) : typeof this + (this === glob) }
function strict(d) { 'use strict'; var r = d ? 0 : typeof this + (this === undefined); return d ? inner(this, d) : r } function inner(t, d) { 'use strict'; var r = strict2.call(t, d - 1); return r }
function strict2(d) { 'use strict'; var r = typeof this + String(this); return r }
var o = { v: 5, m(d) { return d ? this.m(d - 1) + this.v : 0 }, a(d) { var g = (k) => k ? g(k - 1) + this.v : this.v; return g(d) } };
Number.prototype.me = function (d) { return d ? this.me(d - 1) : typeof this + this };
Number.prototype.mes = function (d) { 'use strict'; var r = d ? this.mes(d - 1) : typeof this + this; return r };
warm(function (i) { o.m(3); o.a(3); (5).me(2); (5).mes(2); sloppy(2); strict(1) });
rec(function () { return [o.m(9), o.a(9), (7.5).me(4), (7.5).mes(4), sloppy(3), strict(2), strict.call('s', 2)] });
function plainThis(d) { return d ? plainThis(d - 1) : this === glob } warm(function () { plainThis(3) }); rec(function () { return plainThis(4) });
// exceptions: thrown deep, caught at each level, in finally, and again
function thrower(d, k) { if (d === 0) { if (k === 1) throw new TypeError('deep ' + d); if (k === 2) return null.x; if (k === 3) return undefinedName2; return 1 } return thrower(d - 1, k) + 1 }
function catcher(d, k) { try { return d ? catcher(d - 1, k) + 1 : thrower(2, k) } catch (e) { if (d === 2) throw new RangeError('re ' + e.message); return e.message } finally { fin++ } }
var fin = 0; warm(function () { thrower(3, 0); catcher(3, 0) }, 4000); warm(function (i) { try { thrower(3, i % 4) } catch (e) { } catcher(3, i % 4) }, 3000);
for (var k = 0; k < 4; k++) { rec(function () { return thrower(5, k) }); rec(function () { return catcher(1, k) }); rec(function () { return catcher(4, k) }) } rec(function () { return fin });
// stack traces: names and lines of every level
function trace(d) { return d ? traceB(d - 1) : new Error('t').stack } function traceB(d) { var s = trace(d); return s }
function nullAt(d) { return d ? nullAt(d - 1) + 0 : d.a.b }
warm(function () { trace(1); try { nullAt(2) } catch (e) { } }, 1500);
function lines(s) { return s.split('\n').filter(function (l) { return !/^\w*Error/.test(l) }).map(function (l) { return l.replace(/\(?[^ ()]*(?=:\d+:\d+)/, '') }).slice(0, 6) }
rec(function () { return lines(trace(4)) }); rec(function () { try { nullAt(3) } catch (e) { return lines(e.stack) } });
// depth: the limit is found, the frames after it are right, and the depth is given back
function deep(d) { return 1 + deep(d + 1) } function down(d) { return d ? down(d - 1) + 1 : 0 }
for (var k = 0; k < 3; k++) rec(function () { try { deep(0) } catch (e) { return e instanceof RangeError } }); warm(function () { down(20) }); rec(function () { return down(600) });
rec(function () { try { deep(0) } catch (e) { return down(600) } });
// environments: closures over the parameters and the locals of each activation
function mk(d, acc) { let v = d * 2; acc.push(function () { return v++ }); return d ? mk(d - 1, acc) : acc }
function loops(d) { var r = 0; for (let i = 0; i < 3; i++) { let f = () => i; r += f() + (d ? loops(d - 1) : 0) } return r }
warm(function () { mk(4, []); loops(2) }, 3000); rec(function () { return mk(6, []).map(function (f) { f(); return f() }) }); rec(function () { return loops(4) });
// a callee that changes, builtins, bound functions, proxies, classes, generators, async
function apply1(f, x) { return f(x) } function app2(f, x) { var r = apply1(f, x); return r }
function A(x) { this.x = x } class K { constructor(x) { this.x = x } get() { return this.x } static s(x) { return x + 1 } }
var fs = [fib, Math.sqrt, K.s, function (x) { return x + 'a' }, fib.bind(null, 6), new Proxy(K.s, {}), function* (x) { yield x }, x => x * 2, String, parseInt];
warm(function (i) { app2(fs[i % fs.length], 4) }); rec(function () { return fs.map(function (f) { var r = app2(f, 4); return typeof r === 'object' ? Object.prototype.toString.call(r) : r }) });
rec(function () { return app2(K, 1) }); rec(function () { return app2(5, 1) }); rec(function () { return app2({}, 1) }); rec(function () { return app2(undefined, 1) });
function* gen(d) { if (d) { yield down(d); yield* gen(d - 1) } } rec(function () { return Array.from(gen(5)) });
// a redefined function, and arguments objects that must stay apart
function red(d) { return d ? red(d - 1) + 1 : 0 } warm(function () { red(5) }); rec(function () { var old = red; red = function (d) { return 'new' + d }; return old(3) });
function args(d) { return d ? args(d - 1, d) : Array.prototype.slice.call(arguments).join() + arguments.length } warm(function () { args(3, 1) }); rec(function () { return args(4, 'a', 'b') });
function rest(d, ...r) { return d ? rest(d - 1, ...r, d) : r } warm(function () { rest(3) }); rec(function () { return rest(4, 'z') });
function dflt(d, a = d * 2, { b = 3 } = {}) { return d ? dflt(d - 1, a) + b : a } warm(function () { dflt(3) }); rec(function () { return dflt(4) });
function five(a, b, c, d, e) { return a ? five(a - 1, b, c, d, e + 1) : b + c + d + e } warm(function () { five(3, 1, 2, 3, 4) }); rec(function () { return five(5, 1, 2, 3, 4) });
function nt(d) { return d ? nt(d - 1) : new.target === undefined } warm(function () { nt(2) }); rec(function () { return nt(3) });
// sort calls back from native code into compiled code that calls directly
function cmp(a, b) { return sub(a, b) } function sub(a, b) { return a - b } warm(function () { [3, 1, 2].sort(cmp) }, 3000); rec(function () { return [5, 3, 9, 1].sort(cmp) });
// mutual recursion with doubles, -0, NaN
function ev(n, x) { return n ? od(n - 1, x * 0.5) : x } function od(n, x) { return n ? ev(n - 1, -x) : 1 / x } warm(function () { ev(5, 1.5) }); rec(function () { return [ev(4, 0), od(4, 0), ev(3, NaN), ev(6, 1e300), Object.is(ev(2, 0), -0)] });
Promise.resolve(3).then(function (v) { rec(function () { return down(v) + fib(v) }); (async function (d) { return d + await Promise.resolve(down(d)) })(7).then(function (r) { out.push(r); done = out.join('\n') }) });
class N { constructor(v, n) { this.v = v; this.n = n } sum(a) { return this.n === null ? a + this.v : this.n.sum(a + this.v) } find(p) { return p(this.v) ? this : this.n === null ? null : this.n.find(p) } last() { return this.n ? this.n.last() : this } get deepv() { return this.n ? this.n.deepv : this.v } }
let L = null; for (let i = 0; i < 50; i++) L = new N(i, L);
for (let i = 0; i < 3000; i++) { L.sum(0); L.find(v => v === i % 60); L.last(); L.deepv }
rec(() => [L.sum(1), L.find(v => v === 7).v, L.find(v => v === 99), L.last().v, L.deepv]);
function tl(n, a) { return n === 0 ? a : tl(n - 1, a + n) } function te(n) { return n === 0 ? 'even' : to(n - 1) } function to(n) { return n === 0 ? 'odd' : te(n - 1) }
warm(() => { tl(20, 0); te(9) }); rec(() => [tl(5e5, 0), te(300001)]);
function cap(a, b) { const f = () => a + (b === undefined ? 'u' : b); a = a + 1; return f() } function capd(d, x) { const g = () => x + d; return d ? capd(d - 1, g()) : g() }
warm(i => { cap(i); cap(i, 2); capd(4, 1) }); rec(() => [cap(1), cap(1, 2), cap(), capd(6, 'c'), capd(6, 0.5)]);
function tthrow(n) { return n === 0 ? thrower(1, 1) : tthrow(n - 1) } warm(() => { try { tthrow(3) } catch (e) { } }); rec(() => { try { tthrow(3) } catch (e) { return lines(e.stack).length > 0 } }); rec(() => tthrow(9));
