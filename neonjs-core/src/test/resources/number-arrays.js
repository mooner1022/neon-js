// Arrays of numbers with and without boxes (JSArray.nums), and what is known of elements read before (KnownShapes, Licm).
var out = [];
function log(...a) { out.push(a.map(x => Object.is(x, -0) ? '-0' : String(x)).join(' ')); }

// arrays that become numbers' own, and boxed again
(function () {
function f(a, n) { for (var i = 0; i < n; i++) a[i % a.length] += 0.25; return a.length; }
function g(a) { var s = 0; for (var i = 0; i < a.length; i++) s += a[i]; return s; }
function h(a, v) { a[1] = v; return a[1]; }
function pp(n) { var a = [1, 2], s = 0; for (var i = 0; i < n; i++) { a.push(i * 0.5); s += a.pop(); } return s + a.length; }
function pu(n) { var a = []; for (var i = 0; i < n; i++) a.push(i * 1.5); return a; }
function fl(n) { var a = new Array(n); for (var i = 0; i < n; i++) a[i] = i / 2; return a; }
var N1 = [], N2 = [1, 2, 3], N3 = [1, 'x', 2];
for (var i = 0; i < 20; i++) N1.push(i);
for (var k = 0; k < 400; k++) { f(N1, 40); g(N1); f(N2, 3); h(N2, k); pp(20); pu(12); fl(9); }
log(g(N1), g(N2), N1.join(), N2.join());
log(h(N2, 'q'), N2.join(), g(N2)); log(f(N2, 5), N2.join());
f(N3, 3); log(N3.join()); f(N1, 3); N1[3] = undefined; log(g(N1), N1.join()); f(N1, 100); log(N1.join());
var p = pu(10); log(p.join(), p.slice(2, 5).join(), p.concat([1, 'a'], p).join(), p.indexOf(3), p.includes(NaN), p.at(-1), JSON.stringify(p), [...p].length, p.reverse().join());
p.length = 3; log(p.join(), p.length); delete p[1]; log(p.join(), 1 in p, p.shift(), p.join());
p = fl(8); p.splice(1, 2, 'a'); log(p.join()); p = fl(8); log(p.sort((a, b) => b - a).join(), p.map(x => x * 2).join(), p.filter(x => x > 1).join(), Object.keys(p).join());
p = fl(5); p[9] = 1; log(p.join(), p.length); p = fl(5); Object.freeze(p); f(p, 5); log(p.join()); for (var x of fl(4)) log(x);
log(pp(10), fl(3).fill(7).join(), Object.entries(fl(2)).join(';'), Math.max(...fl(6)));
})();

// elements read twice, moved out of loops, written in between
(function () {
function twice(a, i) { var s = 0; for (var k = 0; k < 40; k++) s += a[i].x + a[i].y * a[i].x; return s; }
function between(a, b, i, v) { var x = a[i]; b[i] = v; return [x, a[i]]; }
function alias(a, b, n) { var s = 0; for (var k = 0; k < n; k++) { s += a[1]; b[k] = k + 0.5; } return s; }
function aliasObj(a, b, n) { var s = 0; for (var k = 0; k < n; k++) { s += a[1][0]; b[k] = k + 0.5; } return s; }
function rowSwap(m, n) { var s = 0; for (var k = 0; k < n; k++) { s += m[0][0]; var t = m[0]; m[0] = m[1]; m[1] = t; } return s; }
function mul(A, B, C, n) { for (var i = 0; i < n; i++) for (var k = 0; k < n; k++) for (var j = 0; j < n; j++) C[i][j] += A[i][k] * B[k][j]; }
function near(a, n) { for (var k = 0; k < n - 1; k++) { var x = a[k]; a[k + 1] = x + a[k + 1]; a[k] = a[k] - 1; } return a.join(); }
function consts(a, v) { var s = a[0]; a[1] = v; s += a[0]; a[0] = v; return s + a[0]; }
function typed(t, u, n) { var s = 0; for (var k = 0; k < n; k++) { s += t[0]; u[k & 3] = k; s += t[0]; } return s; }
function view(t, d, n) { var s = 0; for (var k = 0; k < n; k++) { s += t[1]; d.setInt32(4, k, true); s += t[1]; } return s; }
function empty(a, n) { var s = 0, k = 0; while (k < n) { s += a[5]; k++; } return s; }
function bubble(a) { var n = a.length; for (var i = 0; i < n; i++) for (var j = 0; j < n - 1 - i; j++) if (a[j] > a[j + 1]) { var t = a[j]; a[j] = a[j + 1]; a[j + 1] = t; } return a.join(); }
function frac(a, i) { var x = a[i]; a[i + 1e-17] = 7; return x + a[i]; }
for (var r = 0; r < 300; r++) {
  var p = [{ x: 1, y: 2 }, { x: r, y: 3 }];
  var h = [];
  h.push(twice(p, r & 1));
  var a = [1, 2, 3, 4]; h.push(between(a, a, r & 3, r * 0.5).join('/'));
  a = [1, 2, 3, 4]; h.push(between(a, a, r & 3, 'x' + r).join('/'));
  a = [1, 2, 3, 4]; h.push(between(a, [1, 2, 3, 4], r & 3, r * 0.5).join('/'));
  a = [1, 2, 3, 4]; h.push(alias(a, a, 4)); a = [1, 2, 3, 4]; h.push(alias(a, [1, 2, 3, 4], 4));
  var row = [5, 6]; a = [1, row, 3, 4]; h.push(aliasObj(a, [0, 0, 0, 0], 4)); h.push(aliasObj(a, row, 2)); 
  h.push(rowSwap([[1, 2], [3, 4]], 7));
  var A = [], B = [], C = []; for (var i = 0; i < 5; i++) { A.push([]); B.push([]); C.push([]); for (var j = 0; j < 5; j++) { A[i].push(i + j * 0.5); B[i].push(i - j); C[i].push(0); } }
  mul(A, B, C, 5); if (r % 3 === 0) mul(C, B, C, 5); if (r % 7 === 0) mul(A, A, A, 5); h.push(C.join(';'), A.join(';'));
  h.push(near([1.5, 2, 3, 4, 5], 5), consts([1, 2], r), consts([1.5, 2], 'q'));
  var buf = new ArrayBuffer(32), t = new Int32Array(buf), u = new Int32Array(buf); h.push(typed(t, u, 9)); h.push(typed(t, new Int32Array(buf, 4, 5), 9)); h.push(view(t, new DataView(buf), 9));
  h.push(empty([1, 2], 0), empty([1, 2, 3, 4, 5, 6], 3), empty([1, 2], 2));
  h.push(bubble([5, 3, 9, 1, r % 11, 2.5, -0, 7]), bubble(['b', 'a', 'c' + r]));
  h.push(frac([1, 2, 3], r & 1));
  if (r % 25 === 0 || r > 295) out.push(h.join(' | '));
}
})();

// one array under two names: read as boxed, then unboxed and written through the other name
(function () {
function pair(a, b, i) { var u = a[0]; b[0] = i + 0.5; var v = a[0]; return [u, v]; }
var o = [];
for (var i = 0; i < 400; i++) o.push(pair(['s', 1], [1, 2], i).join('/'));
for (var i = 0; i < 4; i++) { var c = [1, 2]; o.push(pair(c, c, i).join('/')); }
log(o.slice(-5).join(' '));
})();

// the same where the element is read before the loop: it has to be an object there
(function () {
function count(x, y, j, v) { var u = 0, z = 0, n = 0; for (var t = 0; t < 4; t++) { if (j & 1) y[0] = v + 0.5; z = x[0]; if (z.v) { n = n + 1; z.v = n; } else if (!u) u = z; } return [u, n].join(); }
var o = [], o1 = { v: 1 };
for (var i = 0; i < 400; i++) o.push(count([o1, o1], [1, 2, i], i & 1, i));
for (var i = 0; i < 4; i++) { var c = [1, 2]; o.push(count(c, c, 1, i)); }
log(o.slice(-5).join(' '));
})();

// push, pop and fill in place: arrays that take no more, prototypes with elements, holes, results used or not
(function () {
function pushed(a, v) { a.push(v); return a.push(v * 0.5); }
function popped(a) { a.pop(); return a.pop(); }
function sum(a) { var s = 0; while (a.length) s += a.pop(); return s; }
function filled(n, v) { var a = new Array(n).fill(v); a[1] = 0.5; return a; }
for (var i = 0; i < 400; i++) { pushed([1, 2], i); popped([1, 2, i]); sum([1, i, 0.5]); filled(5, i); }
function safe(f) { try { return f(); } catch (e) { return e.name; } }
var a = [1, 2, 3], b = Object.freeze([1, 2]), c = Object.preventExtensions([1, 2]), d = Object.defineProperty([1, 2, 3], 'length', { writable: false });
log(pushed(a, 7), a, popped(a), a, safe(() => pushed(b, 1)), b, safe(() => popped(b)), safe(() => pushed(c, 1)), c, popped(c), c, safe(() => pushed(d, 1)), d.length, safe(() => popped(d)), d);
var h = [1, , 3]; h.length = 5; log(popped(h), h.length, popped(h), h.length, 1 in h, popped(h), h.length, popped([]), sum([NaN, 1]), sum(['a', 1]), sum([1, 'a']));
log(filled(3, -0), filled(3, 0), filled(4, 'x'), filled(2, NaN), filled(0, 1), safe(() => filled(-1, 1)), filled(3), filled('3', 1), Object.is(filled(3, -0)[0], -0));
Array.prototype[2] = 'p'; h = [1, 2]; log(pushed(h, 4), h, h[2]); delete h[2]; log(h[2], popped(h), h.length); delete Array.prototype[2];
Object.defineProperty(Array.prototype, 3, { set(v) { log('set ' + v); }, get() { return 'g'; }, configurable: true });
h = [1, 2]; log(pushed(h, 4), h.length, Object.hasOwn(h, 3), popped(h), h.length); log(filled(5, 1)); delete Array.prototype[3];
h = [1, 2]; log(pushed(h, 4), h, popped(h), h, filled(5, 1));
class Sub extends Array {} h = Sub.from([1, 2, 3]); log(pushed(h, 4), h, popped(h), h, h.fill(2) === h, h);
var o = { length: 2, 0: 5, 1: 6, push: Array.prototype.push, pop: Array.prototype.pop }; log(pushed(o, 9), popped(o), o.length);
// constants that are no numbers, stored where numbers lie unboxed
function blank(a, k) { a[k] = undefined; return a[k]; } function name(a, k) { a[k] = 'x'; return a[k]; } function none(a) { for (var i = 0; i < a.length; i++) if (i > 1) a[i] = null; return a; }
function made(n, v) { return new Array(n).fill(v); }
function blanks(f, k) { var a = k & 1 ? [1, 2, 3, 4] : made(4, k); f(a, 2); return a; }
for (var k = 0; k < 400; k++) { blanks(blank, k); blanks(name, k); none(k & 1 ? [1, 2, 3] : made(3, k)); }
h = filled(4, 7); log(blank(h, 2), h, name(h, 0), h, none(filled(3, 2)), none([1, 2, 3]));
// arrays that live long: with boxes at first, asked again and again to go without; others read them in between
function up(h, i) { while (i > 0) { var p = (i - 1) >> 1; if (h[p] <= h[i]) break; var t = h[p]; h[p] = h[i]; h[i] = t; i = p; } } function add(h, v) { h.push(v); up(h, h.length - 1); }
function take(h) { var r = h[0], l = h.pop(); if (h.length) { h[0] = l; var i = 0; for (;;) { var c = 2 * i + 1; if (c >= h.length) break; if (c + 1 < h.length && h[c + 1] < h[c]) c++; if (h[i] <= h[c]) break; var t = h[i]; h[i] = h[c]; h[c] = t; i = c; } } return r; }
var heap = [], other = [3, 'x', 1], total = 0; for (var k = 0; k < 900; k++) { add(heap, k * 7919 % 1009 * (k & 1 ? 1 : 0.5)); if (heap.length > 24) while (heap.length > 12) total += take(heap); if (k % 90 === 0) { total += heap.reduce((a, b) => a + b, 0); heap.forEach(v => { total -= v; }); } if (k % 300 === 7) { heap.push('s'); total += heap.pop().length; } }
log(total, heap.length, heap.map(v => v * 2).join()); while (heap.length) total += take(heap); log(total, heap.length, take(heap), heap);
function both(a, b, n) { for (var k = 0; k < n; k++) { a[k] = k * 0.5; for (var i = 0; i < n; i++) b[i] = a[i] * 0.5 + k; a[k] = b[k]; } return a[n - 1] + b[0]; } function same(a, n) { return both(a, a, n); }
for (k = 0; k < 300; k++) { both(k & 1 ? [1, 2, 3, 4] : [1, 'x', 3, 4], k & 2 ? [1, 2, 3, 4] : [1, 2, null, 4], 4); same(other.length > 3 ? other : [1, 2, 'y', 4], 4); }
var kept = [1, 'x', 3, 4]; for (k = 0; k < 120; k++) { total = both(kept, kept, 4); if (k % 25 === 3) kept[1] = 'x'; if (k % 40 === 5) total += kept.indexOf(3) + kept.length; } log(total, kept, both(kept, [1, 'q', 2], 3), kept);
})();
out.join('\n');
