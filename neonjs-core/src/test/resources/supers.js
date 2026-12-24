// Constructors of classes whose parents are derived classes themselves: super() within super().
var out = [], id = 0, log = '';
function show(v) { return typeof v === 'object' && v !== null ? v.constructor.name + JSON.stringify(v) + (v instanceof A) : String(v); }
function attempt(f) { log = ''; var r; try { r = show(f()); } catch (e) { r = e.name + (e.message.length < 3 ? e.message : ''); } return r + (log ? '{' + log + '}' : ''); }
class A { constructor(x) { this.a = x; } }
class B extends A { constructor(x, y) { super(x); this.b = y; } }
class C extends B { constructor(x) { super(x, x + 1); this.c = 3; } }
class D extends C { constructor(...l) { super(l[0]); this.d = l.length; } }
class E extends D { constructor(x) { super(x, 1, 2); this.e = this.a + this.b; } }
class Plain extends C { }
class Fields extends C { f = this.c + 1; #p = 7; constructor(x) { super(x); this.g = this.#p; } }
class OverFields extends Fields { h = this.g; constructor(x) { super(x); this.i = this.h + this.f; } }
class Method extends C { constructor(x) { super(x); this.m = super.sum(1); } }
B.prototype.sum = function (k) { return this.a + this.b + k; };
class Default extends A { }
class OverDefault extends Default { constructor(x) { super(x); this.o = 1; } }
class OverOver extends OverDefault { constructor(x) { super(x); this.p = 2; } }
var make = { B: (x) => new B(x, 2), C: x => new C(x), D: x => new D(x, 1), E: x => new E(x), Plain: x => new Plain(x), Fields: x => new Fields(x), OverFields: x => new OverFields(x), Method: x => new Method(x), OverDefault: x => new OverDefault(x), OverOver: x => new OverOver(x) };
for (var k in make) for (var i = 0; i < 230; i++) make[k](i);
for (var k in make) out.push(k + ' ' + attempt(() => make[k](5)) + ' ' + attempt(() => make[k]('s')) + ' ' + attempt(() => make[k]({ valueOf() { log += 'v'; return 4; } })) + ' ' + attempt(() => make[k](Symbol('q'))));
// several of them at one place, and in a loop
function mixed(n) { var l = []; for (var i = 0; i < n; i++) l.push(i % 3 === 0 ? new C(i) : i % 3 === 1 ? new B(i, 2) : new E(i)); return l.map(o => o.a + o.b + (o.e | 0)).join(); }
for (var i = 0; i < 60; i++) mixed(9); out.push(mixed(12));
// new.target all the way, and what it decides
class T0 { constructor() { this.t = new.target.name; } }
class T1 extends T0 { constructor() { super(); this.u = new.target.name; } }
class T2 extends T1 { constructor() { super(); this.v = new.target.name + (new.target === T2); } }
class T3 extends T2 { constructor() { super(); this.w = new.target.name; } }
var targets = [() => new T1, () => new T2, () => new T3, () => Reflect.construct(T2, [], T3), () => Reflect.construct(T3, [], Date), () => Reflect.construct(T1, [], T1)];
for (var i = 0; i < 230; i++) for (var f of targets) f();
out.push(targets.map(f => attempt(() => { var o = f(); return JSON.stringify([o.t, o.u, o.v, o.w]) + (o instanceof T2) + (o instanceof Date); })).join(' '));
// exits inside: at the arithmetic, the calls, a getter, in each of the bodies
class X0 { constructor(v) { this.n = v * 2; } }
class X1 extends X0 { constructor(v, f) { super(v); this.o = f ? f(this, new.target) : v - 1; } }
class X2 extends X1 { constructor(v, f, g) { super(v, f); this.q = g ? g(this, new.target) : this.n + 1; } }
class X3 extends X2 { constructor(v, f, g) { super(v, f, g); this.r = this.q * 2; } }
function exits(v, f, g) { var o = new X3(v, f, g); return [o.n, o.o, o.q, o.r, o instanceof X3, Object.keys(o).join('')].join(); }
for (var i = 0; i < 230; i++) exits(i);
out.push(attempt(() => exits('4')), attempt(() => exits(1.5, o => Object.keys(o).length, (o, t) => t.name)), attempt(() => exits(3n)), attempt(() => exits(1, () => { throw new Error('f'); })), attempt(() => exits(1, null, (o) => { Object.freeze(o); return 1; })), attempt(() => exits(1, (o, t) => (t === X3) + t.name + (o instanceof X3))));
out.push(attempt(() => { try { new X3(1, null, () => null.x); } catch (e) { return e.stack.split('\n').slice(1, 5).map(l => /:(\d+):\d+\)?$/.exec(l) !== null).join(); } }));
// what a constructor returns, `this` too early, twice, or never
class R1 extends A { constructor(k) { super(k); if (k === 1) return { returned: 1 }; if (k === 2) return undefined; if (k === 3) return 3; } }
class R2 extends R1 { constructor(k) { super(k); this.z = k; if (k === 4) return function named() { }; } }
class R3 extends R2 { constructor(k) { if (k === 5) return { early: 1 }; if (k === 6) this.x; if (k === 7) return; super(k); if (k === 8) super(k); this.y = 1; } }
class R4 extends R3 { constructor(k) { super(k); this.last = k; } }
for (var i = 0; i < 230; i++) new R4(0), new R3(0);
for (var k = 0; k < 9; k++) out.push(k + ' ' + attempt(() => { var o = new R4(k); return typeof o === 'function' ? o.name + o.last + o.y : o; }) + ' ' + attempt(() => new R3(k)) + ' ' + attempt(() => new R2(k)));
// the same where each of these ways was taken before: made anew, by functions that saw them all
var ways = '(() => { ' + [R1, R2, R3, R4].map(c => String(c).replace('if (k === 5)', 'if (k === 9) return 5; if (k === 5)').replace('this.z = k;', 'this.z = k; if (k === 10) return 6; if (k === 11) return null;')).join(' ') + ' return [k => new R4(k), k => new R3(k), k => new R2(k), k => { var o = new R4(k); return o.last; }]; })()';
for (var f of eval(ways)) { for (var i = 0; i < 600; i++) try { f(i % 13); } catch (e) { } var line = 'ways'; for (var k = 0; k < 13; k++) line += ' ' + attempt(() => { var o = f(k); return typeof o === 'function' ? o.name + o.last + o.y : o; }); out.push(line); }
// a parent that changes, one that is no constructor, and an accessor on the way
class P1 extends A { constructor(x) { super(x); this.p1 = 1; } } class P2 extends A { constructor(x) { super(x + 1); this.p2 = 2; } }
class Q1 extends P1 { constructor(x) { super(x); this.q1 = 1; } } class Q2 extends Q1 { constructor(x) { super(x); this.q2 = 2; } }
var q = x => new Q2(x); for (var i = 0; i < 230; i++) q(i);
Object.setPrototypeOf(Q1, P2); out.push(attempt(() => q(1))); Object.setPrototypeOf(Q1, null); out.push(attempt(() => q(1)));
Object.setPrototypeOf(Q1, Math.max); out.push(attempt(() => q(1))); Object.setPrototypeOf(Q1, P1); out.push(attempt(() => q(1)));
Object.defineProperty(Q1.prototype, 'p1', { set(v) { log += 'set' + v; }, configurable: true }); out.push(attempt(() => q(2))); delete Q1.prototype.p1; out.push(attempt(() => q(3)));
Q2.prototype = null; out.push(attempt(() => q(4)));
// functions as the first parent, and built-in classes
function F(x) { this.f = x; if (x === 'o') return { other: x }; } class F1 extends F { constructor(x) { super(x); this.f1 = 1; } } class F2 extends F1 { constructor(x) { super(x); this.f2 = 2; } }
class L1 extends Array { constructor(n) { super(); this.push(n); } } class L2 extends L1 { constructor(n) { super(n); this.push(n + 1); } } class L3 extends L2 { constructor(n) { super(n); this.k = this.length; } }
class M1 extends Error { constructor(m) { super(m); this.m1 = 1; } } class M2 extends M1 { constructor(m) { super(m + '!'); this.name = 'M2'; } }
for (var i = 0; i < 230; i++) new F2(i), new L3(i), new M2('x');
out.push(attempt(() => new F2(1)), attempt(() => new F2('o')), attempt(() => { var l = new L3(4); return l.join() + l.k + l.constructor.name + Array.isArray(l) + l.slice(1).constructor.name; }), attempt(() => { var e = new M2('y'); return e + e.m1 + (e instanceof M1) + e.stack.split('\n')[0]; }));
// recursion, a constructor that makes another of its own kind, and closures over `this`
class N1 extends A { constructor(n) { super(n); this.kid = n > 0 ? new N2(n - 1) : null; } } class N2 extends N1 { constructor(n) { super(n); this.depth = this.kid ? this.kid.depth + 1 : 0; } }
class K1 extends A { constructor(x) { super(x); this.get = () => this.a; } } class K2 extends K1 { constructor(x) { super(x); this.a = x + 1; } } class K3 extends K2 { constructor(x) { var s = () => super(x); s(); this.w = 1; } }
for (var i = 0; i < 230; i++) new N2(3), new K2(i), new K3(i);
out.push(attempt(() => new N2(6).depth), attempt(() => new K2(4).get()), attempt(() => new K3(7).get() + new K3(8).w));
out.join('\n');
