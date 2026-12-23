// Variables of environments, `this` and the function itself, read again and again where something may have changed them.
var out = [];
function show(v) { return typeof v === 'string' ? JSON.stringify(v) : Array.isArray(v) ? '[' + v.map(show).join() + ']' : Object.is(v, -0) ? '-0' : String(v); }
function run(name, f, n) {
  var last;
  for (var i = 0; i < (n || 60); i++) { try { last = show(f(i)); } catch (e) { last = 'throws ' + e.name; } }
  out.push(name + ' ' + last);
}
(function () {
  const K = 3, O = { x: 1, y: 2 }, A = [1, 2, 3]; let n = 0, m = 0.5, late; var v = 1; class C { static k = 4; static self() { return C.k; } }
  function nop() {} function setN(x) { n = x; } function bump() { n++; v += 2; m *= 1.25; }
  function constants(k) { var s = 0; for (var i = 0; i < k; i++) { nop(); s += K + O.x + O.y + A[i % 3] + C.k; O.x = O.x === 1 ? 2 : 1; } return s; }
  run('constants', i => constants(9));
  function changed(k) { var s = 0; n = 0; for (var i = 0; i < k; i++) { s += n; bump(); s += n; } return s; }
  run('changed by a call', i => changed(9));
  function stored(k) { n = k; var a = n; n = a + 1; var b = n; n += b; nop(); return [a, b, n]; }
  run('stored and read', i => stored(i));
  function inLoop(k) { for (n = 0; n < k; n++) v = n; return [n, v]; }
  run('a loop over a variable', i => inLoop(20));
  function doubles(k) { m = 0.5; for (var i = 0; i < k; i++) m = m * 1.5 + i; return m; }
  run('doubles', i => doubles(20));
  function kinds(i) { n = i > 50 ? 's' : i; return n + n; }
  run('kinds', kinds); n = 0;
  function branch(b) { var r = n; if (b) n = 5; else nop(); r += n; if (b) n = 0; return r; }
  run('stored on one way', i => { n = 1; return [branch(i % 2), branch(true), branch(false)]; });
  function setThrough(f) { n = 1; var a = n; f(7); return [a, n]; }
  run('set through a closure', i => setThrough(setN));
  run('set through a getter', i => { n = 1; var o = { get g() { n = 9; return 1; } }; var a = n; o.g; return [a, n]; });
  run('set through valueOf', i => { n = 1; var o = { valueOf() { n = 8; return 1; } }; var a = n, b = o + 1; return [a, b, n]; });
  function readLate() { return late; } run('undefined then set', i => { var a = readLate(); late = i; var b = readLate(); late = undefined; return [a, b]; });
})();
// before initialization
run('too early', i => { function f() { return x; } var r = f(); const x = 1; return r; });
run('too early in a loop', i => { function f(k) { var s = 0; for (var j = 0; j < k; j++) s += x; return s; } if (i > 50) f(0); var a; if (i === 59) a = f(3); const x = 2; return [f(3), a]; });
run('no turn, no error', i => { function f(k) { var s = 0; for (var j = 0; j < k; j++) s += x; return s; } var a = f(0); const x = 2; return [a, f(2)]; });
run('initialized in the loop by a call', i => { var s = 0, go; function f() { for (var j = 0; j < 5; j++) { if (j === 0) go(); s += y; } } go = function () {}; try { f(); } catch (e) { s = e.name; } let y = 4; return [s, y]; });
run('typeof too early', i => { function f() { return typeof z; } f(); let z = 1; });
run('assigned too early', i => { function f() { w = 3; } f(); let w = 1; });
run('constant assigned', i => { const q = 1; function f() { q = 3; } f(); });
run('switch', i => { switch (i % 3) { case 0: let t = 1; return (() => t)(); case 1: return (() => t)(); default: t = 1; return t; } }, 59);
run('unused too early', i => { function f() { u; return 1; } var r = f(); const u = 1; return r; });
// environments of each turn
function turns(k) { var fs = []; for (let i = 0; i < k; i++) { const sq = i * i; fs.push(() => sq + i); i += 0; } var s = 0; for (const f of fs) s += f() + f(); return s; }
run('each turn', i => turns(9));
function turnsRead(k) { var s = 0; for (let i = 0; i < k; i++) { const c = i * 2; var f = () => c; s += c + f() + c; { const c2 = c + 1; var g = () => c2; s += c2 + g(); } } return s; }
run('each turn read', i => turnsRead(9));
function turnsOf(a) { var s = 0, f; for (const x of a) { s += x; if (f) s += f() * 100; f = () => x; s += f() + x; } return s; }
run('of', i => turnsOf([1, 2, 3, 4]));
function turnsIn(o) { var s = '', f; for (const k in o) { if (f) s += f(); f = () => k; s += k; } return s; }
run('in', i => turnsIn({ a: 1, b: 2, c: 3 }));
function whileScope(k) { var s = 0, f = () => 0; while (k-- > 0) { s += f(); const z = k; f = () => z; s += z; } return s; }
run('while', i => whileScope(9));
function nested(k) { var s = 0; for (let i = 0; i < k; i++) { const a = i; for (let j = 0; j < 3; j++) { const b = a * j; s += (() => a + b)(); s += a + b; } s += a; } return s; }
run('nested', i => nested(7));
function continued(k) { var s = 0; for (let i = 0; i < k; i++) { const a = i; var f = () => a; if (i % 2) continue; s += a + f(); if (i > 6) break; } return s; }
run('continue and break', i => continued(12));
// one function's code over several environments
function maker(c) { const k = c; let count = 0; return { get: () => k + count, inc() { count++; return k; }, twice(o) { return k * 2 + o.get() + k; } }; }
var m1 = maker(1), m2 = maker(100);
function both(a, b) { return [a.get(), b.get(), a.inc(), b.inc(), a.get(), b.get(), a.twice(b), b.twice(a)]; }
run('two environments', i => { var a = maker(1), b = maker(100); return both(a, b); });
function alternate(k) { var s = 0, ms = [maker(1), maker(10), maker(100)]; for (var i = 0; i < k; i++) { var q = ms[i % 3]; s += q.get(); q.inc(); s += q.get(); } return s; }
run('alternating environments', i => alternate(12));
function same(a, b) { var s = a.get(); b.inc(); return [s, a.get()]; }
run('one environment twice', i => { var a = maker(5); return same(a, a); });
run('counters', i => { var c = (() => { let n = 0; return { up: () => ++n, down: () => --n, n: () => n }; })(); var r = [c.up(), c.up(), c.n(), c.down(), c.n()]; for (var j = 0; j < 9; j++) { c.up(); if (j % 3 === 0) c.down(); } return r.concat(c.n()); });
// exceptions
function caught(k) { var s = 0; for (let i = 0; i < k; i++) { const c = i; try { const d = c + 1; var f = () => d; if (i % 3 === 0) throw d; s += d + f(); } catch (e) { s += e * 10 + c; var g = () => c + e; s += g(); } finally { s += c; } } return s; }
run('try', i => caught(9));
run('left by an exception', i => { let t = 0; function f(x) { t = x; if (x > 2) throw new Error; t = -x; } for (var j = 0; j < 5; j++) try { f(j); } catch (e) { t += 100; } return t; });
// generators and async functions
function* gen(k) { const c = k; let n = 0; var f = () => c + n; for (let i = 0; i < 3; i++) { const d = i; var g = () => d; n++; yield c + n + f() + d + g(); n += c; } }
run('generator', i => [...gen(i)]);
run('generator changed outside', i => { let x = 1; function* g() { for (var j = 0; j < 3; j++) { yield x; yield x; } } var r = []; for (var v of g()) { r.push(v); x++; } return r; });
// eval and with
run('eval', i => { let a = 1; const b = 2; var r = []; for (var j = 0; j < 3; j++) { r.push(a + b); eval('a += 10'); r.push(a + b); } return r; }, 30);
run('eval declares', i => { var x = 1; function f(s) { eval(s); return (() => x)(); } return [f('var x = 5'), f(''), x]; }, 30);
run('with', i => { const c = 1; var r = []; with ({ c: 5 }) { r.push(c); (() => r.push(c))(); } r.push(c, (() => c)()); return r; }, 30);
// `this`, new.target and the function itself
class T { constructor(x) { this.x = x; this.y = 1; } sum(k) { var s = 0; for (var i = 0; i < k; i++) s += this.x + this.y; return s; }
  each(a) { var s = 0; a.forEach(v => { s += v * this.x; this.y++; }); return [s, this.y]; } deep() { return (() => (() => this.x + this.y)())(); }
  grow(k) { for (var i = 0; i < k; i++) { this['p' + i] = i; this.x += this.y; } return this.x; } calls(k) { var s = 0; for (var i = 0; i < k; i++) { this.touch(); s += this.x; } return s; } touch() { this.x++; } }
run('this in a loop', i => new T(i).sum(9)); run('this in callbacks', i => new T(i).each([1, 2, 3])); run('this in arrows', i => new T(i).deep());
run('this grows', i => new T(i).grow(5)); run('this changed by calls', i => new T(i).calls(5));
class D extends T { constructor(x) { const early = () => this; var r; try { early(); } catch (e) { r = e.name; } super(x); this.r = r; const self = () => this.x; this.z = self() + this.x + early().x; } }
run('derived this', i => { var d = new D(i); return [d.x, d.z, d.r]; });
class E extends T { constructor(x) { if (x > 50) return { x: 'other' }; const f = () => super(x); f(); for (var i = 0; i < 3; i++) this.x += this.y; } }
run('super in an arrow', i => new E(i).x);
class F extends T { constructor() { this.x = 1; } } run('no super', i => new F);
class G extends T { constructor(x) { super(x); super(x); } } run('super twice', i => new G(1));
function sloppy() { var a = typeof this, b = this === this; return [a, b]; } run('sloppy this', i => [sloppy.call(5), sloppy.call('s'), sloppy()]);
function strict() { 'use strict'; return typeof this; } run('strict this', i => [strict.call(5), strict.call('s'), strict()]);
var named = function me(k) { var s = 0; for (var i = 0; i < k; i++) { me.count = (me.count || 0) + 1; s += me.length; } return [s, me === named]; }; run('the function itself', i => named(4));
function Target(k) { var s = 0; for (var i = 0; i < k; i++) s += new.target ? 1 : 0; this.s = s; } run('new.target', i => new Target(4).s);
if (typeof print === 'function') print(out.join('\n')); else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
