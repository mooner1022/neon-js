// Generators whose registers change kind, resumed in code made while they had another.
var out = [];
function* count(n) { for (var i = 0; i < n; i++) yield i; }
function* sums(a, step) { let t = 0, u = true; for (;;) { t += a; u = !u; const x = yield u ? t : -t; if (x === 'stop') return t; if (x !== undefined) a = x; t = t * step; } }
function* bits(a) { let h = a | 0; while (h !== 0) { yield h & 1; h = h >>> 1; } return h; }
function* closing(b) { const n = [1, 2, 3].reduce((x, y) => y++, 0); let v = b | 0; yield n; const m = [v, 2].map((x) => x + b); yield m[0]; return v; }
function* caught(b) { try { yield b; throw b; } catch (e) { yield [1, 2].reduce((x, y) => x + y + e, 0); } finally { yield 'f'; } }
function* looped(n, o) { let s = 0; for (let k = 0; k < n; k++) { for (let j = 0; j < 40; j++) s += [j, k].reduce((x, y) => x + y, 0) & 7; yield s; } return o; }
function take(it, n, send) { const r = []; for (let k = 0; k < n; k++) { const x = it.next(send && send(k)); r.push(String(x.value)); if (x.done) break; } return r.join(); }
const old = [sums('s', 1), sums(0.5, 2), count('4'), sums(1, 1), bits(-1), closing('7')];
const first = old.map((g) => take(g, 1));
for (let r = 0; r < 500; r++) {
  let s = 0; for (const x of count(r % 9)) s += x;
  take(sums(r, 1), 4); take(bits(r), 5); take(closing(r), 9); take(caught(r), 9); if (r % 10 === 0) take(looped(3, r), 9);
  if (r % 100 === 50) out.push(s, take(sums(r, 1), 4), take(bits(r), 9), take(closing(r), 9), take(caught(r), 9), take(looped(3, r), 9));
}
// begun before the code was made, going on in it
old.forEach((g, k) => out.push(first[k] + ' ' + take(g, 9)));
// what a resumption brings changes the kinds
out.push(take(sums(1, 1), 12, (k) => k === 4 ? 'x' : k === 8 ? 'stop' : undefined));
out.push(take(sums(1, 1), 9, (k) => k === 4 ? 2.5 : k === 6 ? -0 : undefined));
out.push(take(sums(2147483647, 2), 9), take(sums(-0, 1), 3), take(sums(undefined, 1), 3), take(bits(-2147483648), 40));
out.push(take(closing(2147483647), 9), take(closing('9'), 9), take(caught('c'), 9), take(caught(-0), 9), take(looped(2, {}), 9));
for (let r = 0; r < 40; r++) { const g = sums(r % 2 ? 's' : r, 1); const a = take(g, 2); if (r > 35) out.push(a + ' ' + take(g, 3)); else take(g, 3); }
{ const g = count(3); let n = 0; for (const x of g) { if (++n === 2) break; } out.push(n + ' ' + take(g, 2)); }
{ let r = ''; for (const x of count(6)) { for (const y of count(x)) r += y; } out.push(r); }
if (typeof print === 'function') print(out.join('\n'));
else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
