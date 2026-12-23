// Loops over Maps and Sets, and the patterns that take their entries apart.
var out = [], P = (...a) => { out.push(a.map(String).join(' ')); };
function sum(m) { var s = 0; for (var [k, v] of m) s += v; return s; }
function sumc(m) { let s = 0; for (const [k, v] of m) { if (k == 7) continue; s = s + k * v; } return s; }
function str(m) { let s = ''; for (const [k, v] of m) s += k + ':' + v + ';'; return s; }
function three(m) { let s = ''; for (const [k, v, w] of m) s += k + ':' + v + ':' + w + ';'; return s; }
function one(m) { let s = 0; for (const [, v] of m) s += v; for (const [k] of m) s += k; for (const [] of m) s++; return s; }
function rest(m) { let s = ''; for (const [k, ...r] of m) s += k + r.length + r[0]; return s; }
function dflt(m) { let s = ''; for (const [k, v = 'none'] of m) s += k + v; return s; }
function keep(m) { const a = []; for (const e of m) { const [k, v] = e; a.push(e, k + v); } return a.length + ' ' + a[0] + a[0].length; }
function clos(m) { const a = []; for (const [k, v] of m) a.push(() => k + v); return a.reduce((s, f) => s + f(), 0); }
function set(m) { let s = 0; for (const v of m) s += v; for (const v of m.keys()) s += v; for (const [a, b] of m.entries()) s += a * b; return s; }
function kv(m) { let s = 0; for (const k of m.keys()) s += k; for (const v of m.values()) s += v; return s; }
function mod(m) { let n = 0; for (const [k, v] of m) { n++; if (k < 5) m.set(k + 100, v); if (k == 2) m.delete(3); if (n > 50) break; } return n + ' ' + m.size; }
function outer(m) { let r = ''; a: for (const [k, v] of m) { for (const [x, y] of m) { if (x > k) continue a; r += x * y; } } return r.length; }
function thr(m) { let n = 0; try { for (const [k, v] of m) { n += v; if (k == 5) throw k; } } catch (e) { n += 'e' + e; } return n; }
const m = new Map(); for (let i = 0; i < 10; i++) m.set(i, i * 3);
const sm = new Map([['a', 1], ['b', undefined], ['c', { toString() { return 'C'; } }]]), st = new Set([1, 2, 3.5]);
const arr = [[1, 2], [3, 4], [5], [6, 7, 8], 'xy', new Map([[1, 2], [3, 4]])];
for (let r = 0; r < 40; r++) { sum(m); sumc(m); str(m); three(m); one(m); rest(m); dflt(m); keep(m); clos(m); set(st); kv(m); mod(new Map(m)); outer(m); thr(m); }
P(sum(m), sumc(m), str(m), three(m), one(m), rest(m), dflt(m), keep(m), clos(m), set(st), kv(m), mod(new Map(m)), outer(m), thr(m));
P(str(sm), dflt(sm), three(sm), str(arr), dflt(arr), three(arr), rest(arr)); for (let r = 0; r < 60; r++) { str(sm); dflt(arr); sum(sm); sum(arr); three(arr); } P(sum(sm), sum(arr), String(sumc(arr)));
// its iterator also stepped by the program, to its end, and entries added after
function both(m) { const it = m.entries(); let r = ''; for (const [k, v] of it) { r += k + ','; const n = it.next(); r += n.value + ';'; if (k == 8) { m.set(50, 1); r += it.next().value; } if (k > 60) break; if (k == 50) m.set(51, 2); } r += it.next().done; m.set(99, 9); r += it.next().done; for (const e of it) r += e; return r; }
for (let r = 0; r < 50; r++) both(new Map(m)); P(both(new Map(m)));
// changed iterations
function* g() { yield [1, 2]; yield [3, 4]; }
P(str(g()), str(new Map([[1, 2]]).entries()));
const proto = Object.getPrototypeOf(new Map().entries()), next = proto.next; let calls = 0;
proto.next = function () { calls++; return next.call(this); }; P(sum(m), str(sm), calls); proto.next = next; P(sum(m), calls);
const ai = Object.getPrototypeOf([][Symbol.iterator]()), an = ai.next; ai.next = function () { calls++; return an.call(this); }; P(sum(m), str(sm), calls); ai.next = an; P(sum(m), str(sm), calls);
ai.return = function () { calls++; return {}; }; P(sum(m), dflt(sm), calls); delete ai.return; P(sum(m), dflt(sm), calls);
proto.return = function () { P('closed'); return {}; }; P(thr(m), mod(new Map(m))); delete proto.return; P(thr(m));
Map.prototype[Symbol.iterator] = function* () { yield ['q', 1]; }; P(str(m)); Map.prototype[Symbol.iterator] = Map.prototype.entries; P(str(m));
P([...m].length, Array.from(m).join('|'), Array.from(st, x => x * 2), [...st], Math.max(...st), new Map(m).size, new Set(st).size, Object.fromEntries(m)[3]);
let w = 0; m.forEach((v, k) => { w += v * k; }); P(w);
out.join('\n')
