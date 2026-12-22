'use strict';
var out = [];
function rec(f) { var r; try { r = f() } catch (e) { r = (e && e.name) + ': ' + (e && e.message) } out.push(typeof r === 'object' ? JSON.stringify(r) : String(r)) }
function warm(f, n) { for (var i = 0; i < (n || 4000); i++) f(i) }
// chains over many kinds of callees; `k` picks the next
function a1(n, s) { return n ? step(n - 1, s + 1) : s } function a2(n, s, x) { return n ? step(n - 1, s + 2) : s } function a0() { return cur ? (cur--, step(cur, acc += 1)) : acc }
function a5(n, s, p, q, r) { return n ? step(n - 1, s + 3) : s } function loopy(n, s) { for (var i = 0; i < 2; i++) s++; return n ? step(n - 1, s) : s }
function usesArgs(n, s) { return arguments.length > 1 && n ? step(n - 1, s + arguments.length) : s } function rest(n, ...r) { return n ? step(n - 1, r[0] + 1) : r[0] }
var arrow = (n, s) => n ? step(n - 1, s + 1) : s, bound = a1.bind(null), prox = new Proxy(a1, {}), sl = (0, eval)('(function sl(n, s) { return n ? globalThis.STEP(n - 1, s + 1) : s })');
class M { constructor(k) { this.k = k } go(n, s) { return n ? step(n - 1, s + this.k) : s } static st(n, s) { return n ? step(n - 1, s + 1) : s } get g() { return this.other(3) } other(d) { return d ? this.other(d - 1) : this.k } }
var m = new M(4), cur = 0, acc = 0;
function step(n, s) { switch ((n * 7 + PH) % 13) { case 0: return a1(n, s); case 1: return a2(n, s, 0); case 2: return a5(n, s, 1, 2, 3); case 3: return loopy(n, s); case 4: return usesArgs(n, s); case 5: return rest(n, s); case 6: return arrow(n, s); case 7: return bound(n, s); case 8: return prox(n, s); case 9: return sl(n, s); case 10: return m.go(n, s); case 11: return M.st(n, s); default: return n ? step(n - 1, s) : s } }
var PH = 0; globalThis.STEP = step; warm(i => { PH = i % 13; step(30, 0) }, 3000);
for (PH = 0; PH < 13; PH++) rec(() => step(400, 0)); warm(() => { m.g }); rec(() => m.g);
// pure chains, long: the stack stays flat
function pa(n, s) { return n === 0 ? s : pb(n - 1, s + n) } function pb(n, s) { return n === 0 ? -s : pa(n - 1, s - 1) } warm(() => { pa(20, 0) }); rec(() => [pa(1000000, 0), pa(999999, 0)]);
function l5(n, a, b, c, d) { return n === 0 ? a + b + c + d : l5(n - 1, b, c, d, a) } warm(() => { l5(9, 1, 2, 3, 4) }); rec(() => l5(200001, 'a', 'b', 'c', 'd'));
function big(n, a) { return n === 0 ? a : small(n, a, 1, 2, 3, 4) } function small(n, a) { return big(n - 1, a + 1) } warm(() => { big(9, 0) }); rec(() => big(300000, 0));
// exceptions out of nested tail calls, caught by the caller, in turn
function th(n, k) { if (n === 0) { if (k & 1) throw new Error('e' + k); return k } return th2(n - 1, k) } function th2(n, k) { return th(n, k) }
function tr(n, k) { try { return th(n, k) } catch (e) { return e.message } } function tf(n, k) { var r = 0; try { r = th(n, k) } finally { cnt++ } return r } var cnt = 0;
warm(i => { tr(i % 30, i); try { tf(i % 20, i) } catch (e) { } }, 6000); rec(() => [tr(3, 1), tr(20, 1), tr(21, 2), tr(100, 3), tr(7, 4), cnt]); rec(() => tf(50, 5)); rec(() => tf(50, 6));
function again(d) { return d ? tr(10, d) + again(d - 1) : '' } warm(() => { again(5) }, 2000); rec(() => again(12));
// recursion that ends every level in hops of tail calls
function hop(k, f, d) { return k ? hop(k - 1, f, d) : f(d) } function deep(d) { var r = d ? hop(12, deep, d - 1) : 0; return r + 1 } warm(() => { deep(12) }, 2000); rec(() => deep(1000)); rec(() => deep(1000));
function inf(d) { var r = hop(9, inf, d + 1); return r + 1 } for (let i = 0; i < 3; i++) rec(() => { try { inf(0) } catch (e) { return e instanceof RangeError } }); rec(() => deep(900));
// not callable, class constructors, builtins, generators, async in tail position
function tc(f, x) { return f(x) } var fs = [x => x + 1, Math.sqrt, String, function* (x) { yield x }, M.st, Array.from, tc.bind(null, Math.abs), pa]; warm(i => { tc(fs[i % fs.length], 4) }, 8000);
rec(() => fs.map(f => { var r = tc(f, 9); return typeof r === 'object' ? Object.prototype.toString.call(r) : r })); rec(() => tc(M, 1)); rec(() => tc(5)); rec(() => tc(null)); rec(() => tc({}, 1));
function tm(o) { return o.nope(1) } rec(() => tm({})); rec(() => tm(null)); function tcb(f) { return f() } rec(() => [1, 2, 3].map(x => tcb(() => tcb(() => x * 2)))); rec(() => [3, 1, 2].sort((a, b) => tc(x => x, a - b)));
// this of tail calls, stack traces after them
function who() { return typeof this } var obj = { v: 1, f(d) { return d ? this.f(d - 1) : this.g() }, g() { return this === obj } }; warm(() => { obj.f(3); tc(who) }); rec(() => [obj.f(9), tc(who)]);
function lines(s) { return s.split('\n').filter(l => /at /.test(l)).map(l => l.trim().split(' ')[1]).slice(0, 6) }
function s0(d) { var e = new Error('x'); return lines(e.stack) } function s1(d) { return d ? s1(d - 1) : s0(0) } function s2(d) { var r = s1(d); return r } warm(() => { s2(4) }, 2000); rec(() => s2(6)); rec(() => { try { return th(6, 7) } catch (e) { return lines(e.stack) } });
function gen1(n) { return n ? gen1(n - 1) : cap(5, 6) } function cap(p, q) { var f = () => p + q; return f() } warm(() => { gen1(3) }); rec(() => gen1(20));
globalThis.done = out.join('\n');
