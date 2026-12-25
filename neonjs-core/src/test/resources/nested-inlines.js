// Calls compiled inlined into one another: what a stack trace shows of them, exceptions that leave some of them, the depth they count
var out = [];
function names(e) { return String(e.stack).split('\n').slice(1).map(l => (/at (\S+) .*:(\d+):\d+\)?$/.exec(l) || [0, '?', '?']).slice(1).join(':')).slice(0, 9).join(' '); }
var seen = [], when = -1;
function look(n) { if (n === when) seen.push(names(new Error('x'))); return n; }
function a5(n) { return look(n) + 1; }
function a4(n) { return a5(n) + 1; }
function a3(n) { return a4(n) +
  1; }
function a2(n) { var r = n + 1;
  r = a3(n);
  return r + look(n) * 0; }
function a1(n) { var r = n + 1;
  r = a2(n);
  look(n); return r; }
function top1(n) { return a1(n) + look(n); }
function round(f, times) { for (var i = 0; i < times; i++) f(i); }
round(top1, 300);
when = 300; top1(300); when = -1;
out.push(seen.join('\n')); seen = [];

// thrown at the bottom, caught at some level: the levels above go on, and what they show is theirs
var depth = 0;
function t4(n) { if (n % 7 === 3) throw new RangeError('t' + n); return n; }
function t3(n) { var r = n;
  return t4(n) + 1; }
function t2(n) { try { var r = n;
    return t3(n) + 1; } catch (e) { if (n % 14 === 3) throw e; return n === when ? names(e) + '|' + names(new Error('y')) : -1; } }
function t1(n) { var r = n;
  return t2(n); }
// (a value that gives no function: thrown by the call itself, after a call inlined before it returned)
var none;
function u3(n) { return n + 1; }
function u2(n) { var r = n;
  r = u3(n) + look(n);
  return n > 295 ? none.x : r; }
function u1(n) { var r = n;
  r = u2(n);
  return r; }
function top4(n) { try { return u1(n); } catch (e) { return names(e); } }
for (var i = 0; i < 300; i++) { var r = top4(i); if (i > 293) out.push(i + ' ' + r); }
function top2(n) { try { return t1(n); } catch (e) { return n === when ? names(e) + '|' + names(new Error('z')) : e.message; } }
for (var i = 0; i < 300; i++) { var r = top2(i); if (i > 285) out.push(i + ' ' + r); }
when = 304 - 304 % 14 + 3; out.push(top2(when)); when += 7; out.push(top2(when)); when = -1;

// methods and callbacks of builtins in between
var o = { m(n) { return this.k(n) + 1; }, k(n) { return [n].map(x => this.l(x))[0]; }, l(n) { return look(n) + a5(n); } };
function top3(n) { return o.m(n) + [1, 2].reduce((s, x) => s + a4(n), 0); }
round(top3, 300);
when = 300; top3(300); when = -1;
out.push(seen.join('\n')); seen = [];

// the depth a limit counts is given back however calls end
function down(n) { return n === 0 ? 0 : d1(n); }
function d1(n) { return d2(n); }
function d2(n) { return d3(n) + 0; }
function d3(n) { return down(n - 1) + 1; }
function thrown(n) { try { return t3(n) + down(20); } catch (e) { return 0; } }
for (i = 0; i < 20000; i++) thrown(i);
out.push(down(500));
function forever(n) { return e1(n + 1) + 1; }
function e1(n) { return e2(n) + 0; }
function e2(n) { return forever(n) + 0; }
for (i = 0; i < 20; i++) { try { forever(0); out.push('no limit'); } catch (e) { if (i > 17) out.push(e.name + ' ' + down(500)); } }
// small bodies seven calls deep: constructions, a derived class's, a callback; caught at each level, thrown from the deepest
class V { constructor(x, y) { this.x = x; this.y = look(y); } plus(o) { return new V(this.x + o.x, this.y + o.y); } twice() { return this.plus(this); } four() { return this.twice().twice(); } }
class W extends V { constructor(x) { super(x, 1); this.w = x; } eight() { return this.four().twice(); } }
class X extends W { sixteen() { return this.eight().twice(); } }
function deepest(n) { return new X(n).sixteen().x; }
function g1(n) { return deepest(n) + 1; }
function g2(n) { return g1(n) + 1; }
var sum = 0; for (i = 0; i < 400; i++) sum += g2(i & 7);
out.push(sum); when = 16; g2(5); when = 1; g2(5); when = -1;
out.push(seen.join('\n')); seen = [];
var bad = -1;
function c7(n) { if (n === bad) throw new Error('c7'); return n; }
function c6(n) { return c7(n) + 1; }
function c5(n) { try { return c6(n) + 1; } catch (e) { if (n & 1) throw e; return names(e) + '|' + names(new Error('5')); } }
function c4(n) { return c5(n); }
function c3(n) { try { return c4(n); } catch (e) { if (n & 2) throw e; return names(e) + '|' + names(new Error('3')); } finally { bad = -1; } }
function c2(n) { return c3(n); }
function c1(n) { try { return c2(n); } catch (e) { return names(e) + '|' + names(new Error('1')); } }
function c0(n) { return c1(n); }
for (i = 0; i < 400; i++) c0(i);
for (i = 400; i < 420; i++) { bad = i % 5 === 4 ? i : -1; out.push(i + ' ' + c0(i)); }
for (i = 420; i < 620; i++) { bad = i; c0(i); }
for (i = 620; i < 624; i++) { bad = i; out.push(i + ' ' + c0(i)); }
// (a value of another kind in the deepest: the code is left there, in seven frames)
function k6(o) { return o.v + 1; }
function k5(o) { return k6(o) + 1; }
function k4(o) { var r = k5(o); return r + 1; }
function k3(o) { var r = k4(o); return r + 1; }
function k2(o) { var r = k3(o); return r + look(1) * 0; }
function k1(o) { var r = k2(o); return [r, o.v].join(); }
var num = { v: 1 }; for (i = 0; i < 400; i++) k1(num);
out.push(k1({ v: 's' }), k1({ v: { valueOf() { return names(new Error('v')).length > 20 ? 7 : 8; }, toString() { return 'O'; } } }), k1({ v: null }), k1(num));
out.join('\n');
