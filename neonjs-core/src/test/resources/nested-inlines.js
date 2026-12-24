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
out.join('\n');
