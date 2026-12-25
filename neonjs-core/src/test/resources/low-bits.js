// Integer arithmetic of which the code only needs the low 32 bits, while the interpreter needs all of it: where a branch
// that was never taken is, after a suspension, in the frames of the calls compiled inlined.
var out = [];
class A { constructor() { this.v = 1; this.w = 2; } m() { return 1; } }
class B { constructor() { this.v = 's'; this.w = 's'; } m() { return 2; } }
function f(a, b, o) { let c = (a | 0) + (b | 0); let d = c | 0; let x = o.v * 1; let y = o.v; if (typeof y !== 'number') return c; return d + x; }
function g(a, b, o) { let c = (a | 0) - (b | 0); let d = c ^ 1; for (let i = 0; i < 3; i++) { let y = o.w; if (typeof y !== 'number') return c; d ^= y; } return d; }
function h(a, b, o) { let c = (a | 0) + (b | 0); let d = c | 0; if (o.m() !== 1) return c; return d; }
function u(a, b, o) { let c = a >>> b; let d = c | 0; if (o.m() !== 1) return c; return d; }
function kk(x, o) { let y = x | 0; if (o.m() !== 1) return x; return y; }
function mm(a, b, o) { return kk((a | 0) + (b | 0), o); }
function args(x, o) { let y = x | 0; if (o.m() !== 1) return arguments[0] + arguments.length; return y; }
function ma(a, b, o) { return args((a | 0) + (b | 0), o); }
function ha(s, o) { let h = 7; for (let i = 0; i < 6; i++) { let t = Math.imul(h, 31) + s; h = t | 0; if (o.m() !== 1) return t; } return h; }
function chain(a, b, c, o) { let t = (a | 0) + (b | 0), w = t - (c | 0) + 12345, z = w | 0; if (o.m() !== 1) return t + ',' + w; return z; }
function held(a, b, n) { let c = (a | 0) + (b | 0), d = c | 0; for (let i = 0; i < n; i++) d ^= i; if (n > 5) return c; return d; }
function* gen(a, b) { let c = (a | 0) + (b | 0); let d = c | 0; yield d; return c; }
function* steps(a, n) { let t = a | 0; for (let i = 0; i < n; i++) { let u = t + 7; t = u | 0; yield t; if (u !== t) yield 'wrapped ' + u; } return t; }
function* unsigned(a) { let c = a >>> 0; yield c | 0; yield c; }
function* tried(a, b) { let c = 0; try { c = (a | 0) + (b | 0); yield c | 0; throw c; } catch (e) { yield e; yield c; } }
function all(it) { let r = []; for (;;) { let x = it.next(); r.push(x.value); if (x.done) return r.join(); } }
for (let r = 0; r < 600; r++) {
  let o = new A();
  f(r, 1, o); g(r, 1, o); h(r, 1, o); u(r, 0, o); mm(r, 1, o); ma(r, 1, o); ha(r, o); chain(r, 2, 3, o); held(r, 1, r % 4);
  all(gen(r, 1)); all(steps(r, 4)); all(unsigned(r)); all(tried(r, 1));
}
const big = 2147483647;
for (const o of [new A(), new B(), new A(), new B()]) {
  out.push(f(big, 5, o), g(-big, 5, o), h(big, 5, o), h(-big, -5, o), u(-5, 0, o), u(-5, 1, o), mm(big, big, o), ma(big, 5, o), ha(big, o), ha(-big, o));
  out.push(chain(big, big, -big, o), chain(-big, -5, big, o), held(big, 5, 3), held(big, 5, 9));
  out.push(all(gen(big, 5)), all(gen(-big, -5)), all(steps(big - 10, 5)), all(unsigned(-7)), all(tried(big, 1)), all(tried(-big, -9)));
}
if (typeof print === 'function') print(out.join('\n'));
else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
