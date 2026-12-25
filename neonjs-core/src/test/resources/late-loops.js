// Loops the code was made without, for no activation had been in them: one after another, in one another, reached after many
// calls, thrown out of, suspended between; with long ones, which are entered while they run, and short ones.
var out = [];
function attempt(f) { try { return JSON.stringify(f(), (k, v) => typeof v === 'bigint' ? v + 'n' : Object.is(v, -0) ? '-0' : v !== v ? 'NaN' : typeof v === 'string' && v.length > 60 ? v.length + v.slice(-9) : v); } catch (e) { return e instanceof Error ? e.name : 'thrown ' + JSON.stringify(e); } }
function say(name, ...f) { out.push(name + ': ' + f.map(attempt).join(' ')); }
var L = 30000;
function phases(n) {
  var a = [], o = [], s = 0, m = new Float64Array(64), t = '', c = 0, w = 'the quick brown fox';
  for (let i = 0; i < n; i++) a[i & 63] = i * 2;
  for (let i = 0; i < n; i++) s = (s + a[i & 63]) % 100003;
  for (let i = 0; i < 64; i++) o.push({ x: i, y: i * 2 });
  for (let i = 0; i < n; i++) { const p = o[i & 63]; p.x = p.x + p.y & 0xffff; }
  for (let i = 0; i < n; i++) m[i & 63] = m[(i + 1) & 63] * 0.5 + i;
  for (let i = 0; i < n; i++) if (w[i % 19] === 'o') c++;
  for (const p of o) { let k = 0; while (k++ < n >> 6) s = (s + p.y) % 100003; }
  var j = 0; do { if (j % 1000 === 0) t += j / 1000 % 10; } while (++j < n);
  for (var k in o[3]) for (let i = 0; i < n >> 1; i++) s = (s + o[3][k]) % 100003;
  return [s, c, o[5].x, m[7], t.length, t.slice(-5)];
}
say('phases', () => phases(L), () => phases(L), () => phases(100), () => phases(0), () => phases(L));
// the outer loop goes round once before the second inner one is known; what it adds up changes its kind
function turns(n, r, more) { var s = 0, f = new Float64Array(8); for (var k = 0; k < r; k++) { for (var i = 0; i < n; i++) f[i & 7] += i & 3; for (var j = 0; j < 8; j++) s += f[j]; if (more) s += more; } return s; }
say('turns', () => turns(L, 6), () => turns(L, 6, 0.5), () => turns(L, 4, 'x'), () => turns(L, 4, 3n), () => turns(9, 400));
// after many calls: by an argument, by a count; the values of before are kept
function late(x, l, how) { var s = x, t = 'a'; for (var i = 0; i < 3; i++) s += i; if (how) for (var j = 0; j < l.length; j++) { s += l[j]; if (how === j) return [s, t, j, i]; if (l[j] < 0) throw [s, j]; t = t + j; } return [s, t, j, i]; }
for (var i = 0; i < 300; i++) late(i, [1], 0);
say('late', () => late(1, [1, 2, 3], 9), () => late(1, [1, 'b', 3], 9), () => late(0.5, [1, 2, 3], 1), () => late(1, [1, -2, 3], 9), () => late(1, null, 9), () => late(1, null, 0), () => late(1, [,1], 9));
for (var i = 0; i < 300; i++) late(i, [1, i], 5);
say('late', () => late(1, [1, 2, 3], 9), () => late(1, [1, 'b', 3], 9), () => late(1, [1, -2, 3], 9));
// in a function made in place, which then is in a loop of its caller's
function inner(l, d) { var s = 0; if (d) for (const v of l) { if (v === d) throw v; s += v; } return s; }
function outer(l, n, d) { var s = 0; try { for (var i = 0; i < n; i++) s += inner(l, i % 90 === 80 ? d : 0) + i; } catch (e) { return ['caught', e, s, i]; } finally { s++; } return [s, i]; }
for (var i = 0; i < 300; i++) outer([1, 2], 3, 0);
say('inner', () => outer([1, 2, 3], 100, 9), () => outer([1, 2, 3], 1000, 9), () => outer([1, 2, 3], 1000, 2), () => outer([1, 2.5, 3], 1000, 7), () => outer(5, 100, 1), () => outer('abc', 200, 1));
// what is thrown in such a loop, and what goes on after
function thrown(n, at, h) { var s = 0, l = []; for (var i = 0; i < n; i++) s += i & 1; try { for (let j = 0; j < 9; j++) { l.push(() => j + s); if (j === at) throw s; } } catch (e) { for (var k = 0; k < 3; k++) s += k; if (h) return [e, s, l.map(f => f())]; } finally { for (var k = 5; k < 8; k++) s += k; l.push(() => s); } return [s, k, l.map(f => f())]; }
say('thrown', () => thrown(L, 4, true), () => thrown(L, 4, false), () => thrown(L, 99, true), () => thrown(9, 0, true));
for (var i = 0; i < 300; i++) thrown(1, 99, true);
say('thrown', () => thrown(3, 4, true), () => thrown(L, 4, false));
function labels(n, m) { var s = 0, r = []; a: for (var i = 0; i < n; i++) { s++; if (i === m) b: for (;;) { for (var j = 0; ; j++) { if (j === 3) continue a; if (j === 2 && r.length > 2) break b; r.push(j); } } if (i > m) for (var k = 9; k-- > 6;) { if (k === 7) break a; r.push(k); } } return [s, r, i, j, k]; }
say('labels', () => labels(L, 20000), () => labels(10, 3), () => labels(3, 5));
// what suspends: loops between, around and after
function* gen(n, d) { var s = 0; for (var i = 0; i < n; i++) s += i & 3; var g = yield s; for (var i = 0; i < n; i++) s += g; for (var j = 0; j < 3; j++) { var h = yield s + j; if (h) for (var k = 0; k < n; k++) s -= h; } if (d) try { for (const v of d) s += v; } finally { yield 'f' + s; } return s; }
function drain(g, ...v) { var r = [], x; while (!(x = g.next(v.shift())).done) r.push(x.value); return [r, x.value]; }
say('gen', () => drain(gen(L), 0, 2, 0.5, 0, 1), () => drain(gen(L, [1, 2]), 0, 'a', 0, 2), () => drain(gen(7, 3), 0, 1), () => drain(gen(L), 0, 1n));
for (var i = 0; i < 200; i++) drain(gen(2), 0, 1);
say('gen', () => drain(gen(7, [1, 2]), 0, 1, 2), () => drain(gen(L, [0.5]), 0, 1, 2, 3));
// more loops than it is compiled again for
var many = new Function('n', 'l', 'var r = [], s = 0; ' + Array.from({ length: 14 }, (_, k) => `for (var i${k} = 0; i${k} < n; i${k}++) { s = (s + l[i${k} & 3] * ${k + 1}) % 9973; ${k % 3 ? '' : 'if (s < 0) break;'} } r.push(s, i${k});`).join(' ') + ' return r;');
say('many', () => many(L, [1, 2, 3, 4]), () => many(L, [1, 2, 3, 4]), () => many(5, [1, 0.5, 3, 4]), () => many(L, [-1, 2, 3, 4]), () => many(3, 'abcd'), () => many(3, null));
// reached by one activation in the baseline, by another in the code
function again(n, f) { var s = 0; for (var i = 0; i < n; i++) s = (s + i) % 1009; if (f) s += f(n); for (var j = 0, l = [1, 2, 3]; j < n; j++) s = (s + l[j % 3]) % 1009; return s; }
say('again', () => again(L, n => again(n, m => again(m))), () => again(L, n => again(n, () => 0.5)), () => again(L, () => 'x'));
// `arguments`, `this`, a kept variable written by the loop left out, and one of the interpreter's own names
function kept(n) { var a = 1, get = () => a; for (var i = 0; i < n; i++) a = a * 3 % 1013; var b = get(); for (var i = 0; i < n; i++) { a = a + arguments[1] & 1023; this.z = a; } return [b, get(), arguments.length, this.z]; }
say('kept', () => kept.call({}, L, 5), () => kept.call({}, L, 0.5), () => kept.call({}, 3, 1, 2), () => kept.call(Object.freeze({}), 3, 1));
out.join('\n');
