// Numbers of captured variables: written by compiled code into cells of their own, and read by whoever has the variable
var out = [];
function counter(n) { return { inc: () => ++n, add: d => { n += d; }, get: () => n, set: v => { n = v; }, str: () => 'n' + n }; }
function rng(seed) { var s = seed | 0 || 1; return function () { s ^= s << 13; s ^= s >>> 17; s ^= s << 5; return (s >>> 0) / 4294967296; }; }
function stats() { let c = 0, sum = 0, min = Infinity, max = -Infinity; return { put(x) { c++; sum += x; if (x < min) min = x; if (x > max) max = x; }, get: () => [c, sum, min, max].join() }; }
function mapped(a, b) { const f = () => { a += 1; b *= 2; }; f(); f(); return arguments[0] + ':' + arguments[1] + ':' + a + ':' + b; }
function evals(k) { var v = 0; const add = () => { v += 0.5; }; for (var i = 0; i < 5; i++) add(); return eval('v + k'); }
function copies(n) { var fs = []; for (let i = 0, t = 0; i < n; i++) { const up = () => { t += i; }; up(); up(); fs.push(() => t++ + i); } return fs.map(f => f() + f()).join(); }
function* gen(n) { let s = 0; const add = x => { s += x; }; for (let i = 0; i < n; i++) { add(i); add(0.5); yield s; } }
function cmp(a) { let n = 0; a.slice().sort((x, y) => { n++; return x - y; }); return n > 0; }
var c = counter(0), r = rng(12345), st = stats(), t = 0;
for (var i = 0; i < 3000; i++) {
  c.inc(); c.add(i & 3); if (i % 100 === 0) t += c.get(); if (i % 500 === 7) c.add(0.5); if (i === 2000) c.set(2 ** 31 - 5); if (i === 2500) c.set(-0);
  t += r(); st.put(r() * 100 | 0); if (i === 2900) c.set('7'); if (i === 2950) c.set(5);
  if (i % 250 === 0) out.push(c.get() + ' ' + c.str() + ' ' + st.get() + ' ' + t);
  if (i % 60 === 0) { t += evals(i); out.push(mapped(i, 1.5), copies(4)); let g = 0; for (const v of gen(3)) g += v; out.push(g + '' + cmp([3, 1, 2])); }
}
out.push(Object.is((() => { let z = 1; const neg = () => { z = -0; }; neg(); neg(); return z; })(), -0));
if (typeof print === 'function') print(out.join('\n')); else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
