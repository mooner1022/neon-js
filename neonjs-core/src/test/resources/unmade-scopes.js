// Scopes and closures only the code compiled sees: never made, but for an exit, where the interpreter goes on with them as they were left
var out = [], kept = [];
const A = [1, 2, 3, 4];
function run(name, f) { for (var i = 0; i < 90; i++) { var r; try { r = f(i); } catch (e) { r = e instanceof Error ? e.name : typeof e; } if (i % 29 === 0 || i === 89 || i === 71) out.push(name + ' ' + i + ' ' + String(r)); } }
function adder(a) { return b => a + b; }
function counter(n) { return { up: () => ++n, get: () => n }; }
function cell(v) { return [() => v, x => { v = x; }]; }
function call(f, x) { return f(x); }
function pick(c, f, g) { return c ? f : g; }

run('adder', i => { let s = 0; for (let k = 0; k < 5; k++) s += adder(k)(i); return s; });
run('sum', i => { let s = 0; A.forEach(x => { s += x * i; }); return s; });
run('sum turns to strings', i => { let s = 0; A.forEach(x => { s += i === 71 && x === 3 ? 'a' : x; }); return s; });
run('per turn', i => { let s = 0; for (let k = 0; k < 6; k++) { const f = () => k * i; if (k & 1) k += 0; s += f(); } return s; });
run('turn changed by its closure', i => { let s = 0; for (let k = 0, next = () => ++k; k < 6; k++) { s += next() * 10 + k; } return s; });
// what an exit makes is one: the closures left share the variables, and those hold the closures
run('shared after an exit', i => { let c = 0; const inc = d => { c += d; return c; }, get = () => c; for (let k = 0; k < 4; k++) inc(k); inc(i === 71 ? '!' : 1); inc(2); if (i > 70) kept = [inc, get]; return get(); });
out.push(kept[0](5) + ' ' + kept[1]() + ' ' + kept[0](1) + ' ' + kept[1]());
run('hold each other', i => { let odd = n => n === 0 ? 0 : even(n - 1), even = n => n === 0 ? 1 : odd(n - 1); let r = even(6) * 10 + odd(5); if (i === 71) { r += 0.5; odd = () => 'x'; } return r + even(3); });
run('assigned', i => { let f = () => 1, s = 0; for (let k = 0; k < 5; k++) { s += f(); f = () => k * 2; } return s + f(); });
run('one of two', i => { const f = x => x + 1, g = x => x * 2; let s = 0; for (let k = 0; k < 6; k++) s += pick(k % 3 === 0, f, g)(k); return s; });
run('gets out seldom', i => { let n = 0; const f = () => ++n; f(); f(); if (i === 71) kept.push(f); f(); return n; });
out.push(kept[kept.length - 1]());
run('compared', i => { const f = () => i, g = () => i; return (f === g) + ' ' + (f === f) + f() + g(); });
run('cells', i => { const [get, set] = cell(i), c = counter(i); set(get() + 1); c.up(); set(get() + c.up()); return get() + ' ' + c.get(); });
run('nested', i => { let t = 0; const f = x => { let y = x + i; const g = z => { y += z; t += y; return () => y + z; }; return g(1)() + g(2)(); }; return f(1) + f(2) + ' ' + t; });
run('too early', i => { const f = () => z; if (i % 2) f(); let z = i; return f(); });
run('too early in a loop', i => { let s = 0; for (let k = 0; k < 3; k++) { const f = () => w; if (i === 71 && k === 2) s += f(); let w = k; s += f(); } return s; });
run('thrown', i => { let s = 0; for (let k = 0; k < 4; k++) { const f = () => { if (k === 2) throw k + i; return k; }; try { s += f(); } catch (e) { s += e * 10; } } return s; });
run('left', i => { let s = 0; a: for (let k = 0; k < 4; k++) for (let j = 0; j < 4; j++) { const f = () => k * 4 + j; if (f() === 6) continue a; if (f() > 9) break a; s += f(); } return s; });
class P { constructor(v) { this.v = v; } sum(a) { let t = 0; const add = x => { t += x * this.v; }; a.forEach(add); for (const x of a) add(x); return t; } late(i) { const me = () => this.v; let r = me(); if (i === 71) r += '-'; return r + me(); } }
run('this', i => new P(i).sum(A)); run('this at an exit', i => new P(i).late(i));
run('sloppy', i => { function f() { return typeof this; } return f() + f.call(1); });
run('reduced', i => A.map(x => x * i).filter((x, k) => k !== 1).reduce((a, x) => a + x, 0) + A.reduce((a, x) => call(y => y + a, x), i));
run('by turns', i => { let a = 1, b = 2; const swap = () => { const t = a; a = b; b = t; }; for (let k = 0; k <= (i & 3); k++) swap(); return a * 10 + b; });
run('of copies', i => { let s = ''; for (let k = 0; k < 3; k++) { const f = () => k; if (i === 71) { kept.push(f); k += 0; } s += f(); } return s; });
out.push(kept.slice(-3).map(f => f()).join());
// a loop that goes on in code made while it runs
function long(n) { let s = 0, m = 0; const add = x => { s += x; m = Math.max(m, x); }; for (let k = 0; k < n; k++) add(k % 7); return s + ' ' + m; }
out.push(long(60000), long(10), long(90000));
for (var j = 0; j < 200; j++) long(5); out.push(long(50000));
if (typeof print === 'function') print(out.join('\n')); else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
