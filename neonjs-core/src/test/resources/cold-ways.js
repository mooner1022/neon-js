// ways no call went until the code was compiled: taken then, by calls, in loops, in generators and in what is compiled inlined
var out = []; function log() { out.push(Array.prototype.map.call(arguments, String).join(' ')); }
function attempt(f) { try { return f(); } catch (e) { return e instanceof Error ? e.name : 'thrown ' + e; } }
function tryIn(a) { var s = 0; for (var i = 0; i < a.length; i++) { try { var x = a[i]; if (x < 0) throw new Error('neg'); s += x; } catch (e) { s = -1; } } return s; }
function dflt(a, b) { return (a ?? b) + 1; }
function chain(o) { return (o?.n ?? 7) * 2; }
function param(a, b = 5) { return a + b; }
function pattern(o) { var { x = 3, y: { z = a => a } = {} } = o; return typeof z === 'function' ? x : x + z; }
function either(a, b) { return a || b; } function both(a, b) { return a && b; }
function early(a, n) { for (var i = 0; i < n; i++) { if (a[i & 3] === n) return 'at ' + i; } return 'none'; }
function check(x) { if (typeof x !== 'number') throw 'no number'; return x * 2; } function checks(a) { var s = 0; for (var i = 0; i < 4; i++) s += check(a[i]); return s; }
function after(o, i) { var r = o; if (i === 777) { r = { n: 'other', m: 1 }; o.n = 3; } for (var k = 0, s = 0; k < 8; k++) s = s + r.n; return s + ':' + o.n; }
function depth(n, bad) { if (n === 0) { if (bad) throw bad; return 1; } return depth(n - 1, bad) + 1; }
function fin(a, i) { var t = 0; try { t = 1; if (i < 0) return 'early'; t = 2; } finally { t += 10; if (i === -2) t = 'f'; a.n = t; } return t; }
function closes(i) { var x = 1; if (i > 5000) { var f = () => x++; f(); f(); } for (var k = 0; k < 3; k++) x += k; return x; }
function* gen(n, odd) { var s = 0; for (var i = 0; i < n; i++) { if (i === odd) { var got = yield 'odd'; s += got.length; } s += i; yield s; } return s; }
function drain(g) { var r = [], v; while (!(v = g.next('abc')).done) r.push(v.value); return r.join() + '=' + v.value; }
function nullish(o) { var s = 0; for (var i = 0; i < 6; i++) { var p = o[i & 1]; s += p === undefined ? 100 : p == null ? 10 : p.v; } return s; }
function text(s, n) { var c = 0; for (var i = 0; i < n; i++) { if (i >= s.length) { c += 1000; break; } if (s[i] === '#') c++; } return c; }

var a = [1, 2, 3, 4], two = [{ v: 1 }, { v: 2 }], s = 0;
for (var k = 0; k < 400; k++) {
  s += tryIn(a) + dflt(k, 1) + chain({ n: k }) + param(k, 1) + pattern({ x: 1, y: { z: 2 } }) + either(1, 2) + both(1, 2) + checks(a) + depth(3) + closes(k) + nullish(two) + text('ab#d', 4);
  s += early(a, 40).length + after({ n: 1 }, k).length + fin({}, k) + drain(gen(4, -1)).length;
}
log(s);
for (var round = 0; round < 3; round++) {
  log(tryIn([1, -2, 3]), tryIn([-1]), tryIn([4, 5, -1]), tryIn(a), tryIn([]));
  log(dflt(null, 2), dflt(undefined, 4), dflt(0, 3), dflt(null, 'x'), dflt(1, 1));
  log(chain(null), chain(undefined), chain({}), chain({ n: null }), chain({ n: 4 }), chain(5));
  log(param(1), param(1, undefined), param(1, null), param('p'), param(2, 2));
  log(pattern({}), pattern({ x: undefined, y: undefined }), pattern({ x: 9, y: {} }), pattern({ x: 1, y: { z: 'z' } }), attempt(() => pattern({ y: null })));
  log(either(0, 'r'), either('', null), either(2), both(0, 1), both('', 1), both({}, 'b'), both(NaN, 1));
  log(early([1, 2, 40, 3], 40), early([1, 2, 3, 40], 40), early(a, 4), early(a, 0));
  log(attempt(() => checks([1, 2, 'x', 3])), attempt(() => checks([1, 2])), checks(a));
  log(after({ n: 2 }, 777), after({ n: 2 }, 1), after({ m: 2, n: 1 }, 777));
  log(attempt(() => depth(3, 'deep')), attempt(() => depth(0, 'flat')), depth(3));
  var o = {}; log(fin(o, -1), o.n, fin(o, -2), o.n, fin(o, 3), o.n);
  log(closes(6000), closes(2), closes(6001));
  log(drain(gen(4, 2)), drain(gen(3, 0)), drain(gen(2, 9)));
  log(nullish([null, { v: 1 }]), nullish([{ v: 1 }]), nullish([undefined, null]), nullish(two));
  log(text('ab#d', 6), text('', 3), text('###', 3), text('####', 0));
}
// a way first taken in the middle of a loop that goes on, and by the only call there is
function once(n) { var s = 0, last = null; for (var i = 0; i < n; i++) { if (i === n - 5) last = { i: i }; if (last !== null && i % 2) s += last.i; s += i & 3; } if (last === null) return 'never'; return s + ':' + last.i; }
log(once(30000));
function many(n) { var c = [0, 0, 0, 0, 0, 0, 0, 0]; for (var i = 0; i < n; i++) { if (i > 3000) c[0]++; if (i > 6000) c[1]++; if (i > 9000) c[2]++; if (i > 12000) c[3]++; if (i > 15000) c[4]++; if (i > 18000) c[5]++; if (i > 21000) c[6]++; if (i > 24000) c[7]++; } return c; }
log(many(30000), many(10), many(10000));
function both(p, q) { return p && q; }
function either(p, q) { return p ?? q; }
// (a constant, or a variable that the loop has yet to say the value of)
function known(c) { var n = 0; for (var i = 0; i < 4; i++) { n += 1; if (both(1, c)) { if (both('', c)) n += 100; } else n += 10; } return n; }
function given(c) { var n = 0; for (var i = 0; i < 4; i++) { n += 1; if (either(null, c)) { if (either('', c)) n += 100; } else n += 10; } return n; }
for (var f of [known, given]) { for (var i = 0; i < 3000; i++) f('x'); log([0, 'y', undefined, null, 1, NaN].map(f)); }
out.join('\n');
