// Scopes and closures: environments of loops' turns, captured parameters, arrows' this, handlers, generators, bodies with scopes made in place
var out = [];
function counter(start) { var n = start; return { inc: function () { return ++n; }, get: () => n, add: d => { n += d; return n; } }; }
function adder(a) { return function (b) { return a + b; }; }
function perIter(n) { var fs = []; for (let i = 0; i < n; i++) { let j = i * 2; fs.push(() => i + j); if (i % 3 == 0) i++; } var s = 0; for (const f of fs) s = s * 3 + f(); return s; }
function sum(a) { let s = 0; a.forEach(x => { s += x; }); return s; }
function nested(k) { let s = 0; for (let i = 0; i < 5; i++) { const g = x => { let y = x + i; const h = () => { s += y; y++; return y; }; return h() + h(); }; s += g(k); } return s; }
class C { constructor(v) { this.v = v; const get = () => this.v; this.g = get; } each(a) { let t = 0; a.map(x => { t += x * this.v; return t; }); return t; } }
function thrown(k) { let r = 0; for (let i = 0; i < 4; i++) { let c = () => i * k; try { if (i % 2) throw c; r += c(); } catch (e) { let q = e() + 1; r += (() => q + i)(); } finally { r += i; } } return r; }
function tdz(k) { try { const f = () => z; if (k) f(); let z = 5; return f(); } catch (e) { return e.name + ':' + e.message; } }
function* gen(n) { for (let i = 0; i < n; i++) { let f = () => i * 10; yield f; i += f() > 1000 ? 1 : 0; } }
function useGen(n) { let s = 0; for (const f of gen(n)) s += f(); return s; }
function sw(x) { let r = 0; switch (x % 3) { case 0: let a = x; r = (() => a)(); break; case 1: { let b = x * 2; r = (() => b)(); break; } default: r = -1; } return r; }
function label(n) { let s = 0; outer: for (let i = 0; i < n; i++) { for (let j = 0; j < n; j++) { const f = () => i * 10 + j; if (j == 2) continue outer; if (i == 3) break outer; s += f(); } } return s; }
function make(i) { return adder(i)(1) + adder(i + 1)(2); }
function capt(a, b, c) { const f = () => a + c; a += b; return f() + b; }
function rec(n) { const f = k => k <= 0 ? 0 : n + rec(k - 1); return f(n); }
function run(n) { var s = 0; var arr = [1, 2, 3, 4.5]; var cn = counter(0);
  for (var i = 0; i < n; i++) {
    s += make(i) + sum(arr) + nested(i % 7) + new C(i % 5).each(arr) + thrown(i % 11) + sw(i) + label(4) + capt(i, 2, 3) + cn.inc() + cn.add(2) + cn.get();
    if (i % 50 == 0) s += perIter(7) + useGen(4) + rec(3) + new C(3).g();
    if (i % 97 == 0) out.push(tdz(i % 2) + '');
  }
  return s; }
for (var r = 0; r < 4; r++) out.push(run(400));
function late(f) { let v = 1; const g = d => { v += d; return v; }; for (let i = 0; i < 20; i++) f(g, i); return v; }
for (var r = 0; r < 300; r++) late((g, i) => g(i)); out.push(late((g, i) => g(i % 3 ? i : 'x' + i)));
if (typeof print === 'function') print(out.join('\n')); else if (typeof console === 'object') console.log(out.join('\n'));
out.join('\n');
