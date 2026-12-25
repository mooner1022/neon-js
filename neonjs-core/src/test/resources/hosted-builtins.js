// Builtins that call a function for each element, built in place by the optimizing tier (HostedBuiltinsTest): the array changed
// under them, throws, holes, species, nesting, recursion, other callbacks and receivers at one site
var out = []; function log() { out.push(Array.prototype.join.call(arguments, ' ')); }
function run(f, n) { var r; for (var i = 0; i < n; i++) r = f(i); return r; }
var A = []; for (var i = 0; i < 50; i++) A.push(i);
function sum(a) { var s = 0; a.forEach(function (x, i) { s += x * i; }); return s; }
function mp(a, k) { return a.map(function (x) { return x * k; }); }
function fl(a) { return a.filter(x => x & 1); }
function rd(a) { return a.reduce((s, x) => s + x, 0); }
function rd1(a) { return a.reduce((s, x) => s + x); }
function any(a, v) { return a.some(x => x === v); }
function all(a, v) { return a.every(x => x < v); }
function fnd(a, v) { return a.find(x => x === v); }
function fi(a, v) { return a.findIndex(x => x === v); }
function rr(a) { return a.reduceRight((s, x) => s + x, 0); }
function rr1(a) { return a.reduceRight((s, x, i) => s + '' + x + i); }
function fndl(a, v) { return a.findLast(x => x < v); }
function fil(a, v) { return a.findLastIndex(x => x === v); }
function strict(a) { 'use strict'; return a.map(function (x) { return this === undefined ? x : -1; }); }
function thisArg(a, o) { return a.map(function (x) { return this.k + x; }, o); }
function nest(a) { return a.map(x => a.filter(y => y < x).reduce((p, q) => p + q, 0)); }
var all8 = [sum, x => mp(x, 3).join(), x => fl(x).join(), rd, rd1, x => any(x, 30), x => all(x, 1000), x => fnd(x, 7), x => fi(x, 9), rr, rr1, x => fndl(x, 7), x => fil(x, 9), x => fil(x, -1), x => strict(x).join(), x => thisArg(x, { k: 5 }).join(), x => nest(x).join()];
for (var f of all8) log(f.toString().slice(0, 30), run(() => f(A), 400));
// other arrays at the same sites: holes, doubles, strings, objects, sparse, empty, long
var holes = [1, , 3, , 5]; var dbl = [1.5, 2.5, -0, NaN]; var str = ['a', 'b']; var sparse = [1, 2]; sparse[5000000] = 9; sparse.length = 6; sparse[5] = 4;
for (var f of all8) for (var a of [holes, dbl, str, sparse, [], [7], [1, 'x', null, undefined, 2]]) {
  var r; for (var i = 0; i < 30; i++) try { r = f(a); } catch (e) { r = e.name + ': ' + e.message; }
  log(r);
}
// the callback changes the array
function shrink(a) { return a.map(function (x, i, arr) { if (i === 3) arr.length = 5; return x; }); }
function grow(a) { return a.map(function (x, i, arr) { arr.push(x); return x + 1; }); }
function hole(a) { return a.map(function (x, i, arr) { delete arr[i + 1]; return x; }); }
function mut(a) { var s = 0; a.forEach(function (x, i, arr) { arr[i + 1] = 'z' + i; s += typeof x; }); return s; }
function froz(a) { return a.filter(function (x, i, arr) { if (i === 2) Object.freeze(arr); return true; }); }
function pr(a) { return a.map(function (x, i, arr) { if (i === 2) { Array.prototype[4] = 'P'; delete arr[4]; } return x; }); }
for (var f of [shrink, grow, hole, mut, froz, pr]) { for (var i = 0; i < 300; i++) { r = f(A.slice(0, 10)); delete Array.prototype[4]; } log(f.name, r.length, Object(r) === r && 1 in r, r); }
// throws out of the callback, with the trace
function thr(a, at) { return a.map(function cb(x) { if (x === at) throw new Error('at ' + x); return x; }); }
function outer(a, at) { try { return thr(a, at).length; } catch (e) { return e.message + '|' + e.stack.split('\n').slice(1, 5).map(s => s.trim()).join('|'); } }
for (var i = 0; i < 500; i++) r = outer(A, 100); log(r); for (var i = 0; i < 50; i++) r = outer(A, 20); log(r);
function trace(a) { var t; a.forEach(function cb2(x, i) { if (i === 49) t = new Error('t').stack.split('\n').slice(1, 5).map(s => s.trim()).join('|'); }); return t; }
for (var i = 0; i < 500; i++) r = trace(A); log(r);
// other callbacks at one site, other receivers, subclass, species
function poly(a, f) { return a.map(f); }
var fs = [x => x + 1, function (x) { return x * 2; }, String, Math.sqrt, class K {}, async x => x, function* (x) { yield x; }, x => ({ x }), function () { return arguments.length; }, parseInt];
for (var f of fs) { for (var i = 0; i < 60; i++) try { r = poly(A.slice(0, 5), f); } catch (e) { r = e.message; } log(r); }
class Sub extends Array { } var sb = Sub.from([1, 2, 3]);
for (var i = 0; i < 60; i++) r = poly(sb, x => x + 1); log(r instanceof Sub, r);
for (var i = 0; i < 60; i++) r = Array.prototype.map.call({ length: 3, 0: 1, 2: 5 }, x => x + 1); log(r.length, 1 in r, r);
var u8 = new Uint8Array([1, 2, 300]); for (var i = 0; i < 60; i++) r = poly(u8, x => x * 200); log(r.constructor.name, r);
var sp = [1, 2, 3]; sp.constructor = { [Symbol.species]: function (n) { this.n = n; } }; for (var i = 0; i < 60; i++) r = poly(sp, x => x); log(JSON.stringify(r));
// closures over changing variables, deep nesting, recursion
function tree(d) { return d === 0 ? { v: 1, c: [] } : { v: d, c: [tree(d - 1), tree(d - 1)] }; }
function walk(n) { var s = n.v; n.c.forEach(function (c) { s += walk(c); }); return s; }
function walkR(n) { return n.c.reduce((s, c) => s + walkR(c), n.v); }
var t = tree(8); for (var i = 0; i < 60; i++) r = [walk(t), walkR(t)]; log(r);
function deep(n) { return [n].map(function f(x) { return x === 0 ? 0 : [x - 1].map(f)[0] + 1; })[0]; } for (var i = 0; i < 60; i++) r = deep(30); log(r);
function so() { var d = 0; function f() { d++; [1].forEach(f); } try { f(); } catch (e) { return e.name + (d > 50); } } log(so()); log(so());
function over() { var s = 2147483000; A.forEach(function (x) { s += x; }); return s; } log(run(over, 300));
function acc() { return A.reduce((s, x) => s + x, 2147483000); } log(run(acc, 300));
var pipe = (...f) => x => f.reduceRight((v, g) => g(v), x), p3 = pipe(x => x + 1, x => x * 2, x => x - 3), p1 = pipe(x => [x]), p0 = pipe(); log(run(p3, 300), run(p1, 300), run(p0, 300), run(i => p3(i % 7 ? i : i + 0.5), 300), run(i => p3(i < 299 ? i : 'a'), 300));
function fin(a) { var k = 0; try { a.forEach(function (x) { if (x === 40) throw x; k += x; }); } catch (e) { k += e * 1000; } finally { k++; } return k; } log(run(() => fin(A), 300));
var part = (typeof part === "undefined" ? "" : part + "\n") + out.join("\n");
out = [];
function cut(a, f, m) { return a[m](f); }
for (var m of ['map', 'filter', 'forEach', 'some', 'every', 'find', 'findIndex', 'reduce', 'sort', 'toSorted', 'findLast', 'findLastIndex', 'reduceRight']) {
  for (var ch of [function (a, i) { a.length = 3; }, function (a, i) { delete a[4]; }, function (a, i) { a.push(1); }, function (a) { a.length = 0; }, function (a) { a[7] = 'x'; }, function (a) { a.reverse(); }]) {
    var F = new Function('a', 'ch', 'var c = 0, seen = ""; var r = a.' + m + '(function (x, y, z) { c++; seen += x + ","; if (c === 2) ch(a); return ' + (m === 'some' || m.startsWith('find') ? 'false' : m === 'every' ? 'true' : m === 'map' ? 'x' : m === 'filter' ? 'c % 3' : m === 'reduce' ? 'x + "" + y' : 'x - y') + '; }); return (Array.isArray(r) ? r.length + ":" + (4 in r) + ":" + r : r) + "|" + c + "|" + seen + "|" + a;');
    for (var i = 0; i < 80; i++) r = F([9, 8, 7, 6, 5, 4, 3, 2, 1, 0], ch); log(m, r);
  }
}
var part = (typeof part === "undefined" ? "" : part + "\n") + out.join("\n");
part
