// Objects made by `new`, in place in the optimizing tier's code or not made at all: each part runs often enough to be
// compiled, then what the code relied on changes. Prints the same lines in every engine and mode.
var out = [];
function show(name, v) { out.push(name + ': ' + (typeof v === 'string' ? v : JSON.stringify(v))); }
function times(n, f) { var r; for (var i = 0; i < n; i++) r = f(i); return r; }
var N = 400;
var keep = [];

// --- functions and classes, read, written, given away
function P(x, y) { this.x = x; this.y = y; }
P.prototype.sum = function () { return this.x + this.y; };
class Q { constructor(x, y) { this.x = x; this.y = y; } add(o) { return new Q(this.x + o.x, this.y + o.y); } dot(o) { return this.x * o.x + this.y * o.y; } }
show('read', times(N, i => new P(i, 1).x + new P(2, i).y));
show('method', times(N, i => new P(i, 0.5).sum()));
show('chain', times(N, i => new Q(i, 1).add(new Q(1, 2)).add(new Q(0.5, 0.5)).dot(new Q(2, 3))));
show('written', times(N, i => { var p = new P(i, 1); p.x += 2; p.y = p.x * 2; p.x++; return p.x + p.y; }));
show('returned', times(N, i => { var p = new P(i, 1); p.x = 'a' + i; return p; }));
show('kept', times(N, i => { var p = new P(i, 1); if (i % 50 === 0) keep.push(p); p.y = i; return keep.length; }));
show('kept values', keep.map(p => p.x + p.y));
show('more', times(N, i => { var p = new P(i, 1); p.z = 3; p.w = 4; p.v = 5; p.u = 6; return p.v + p.x + p.u; }));
show('more keys', times(N, i => { var p = new P(i, 1); p.z = 3; p.w = 4; p.v = 5; p.u = 6; return Object.keys(p).join() + p.v; }));
show('loop', times(60, i => { var s = 0; for (var k = 0; k < 40; k++) { var p = new Q(k, i); s += p.dot(p); } return s; }));
show('loop outside', times(60, i => { var p = new Q(0, i); for (var k = 0; k < 40; k++) { p.x += k; if (p.x > 300) p.y = -1; } return [p.x, p.y]; }));
show('reassigned', times(60, i => { var p = new Q(0, i); for (var k = 0; k < 40; k++) p = p.add(new Q(k, 1)); return [p.x, p.y]; }));
show('either', times(N, i => { var p = i % 2 ? new P(i, 1) : new Q(i, 2); return p.x + p.y; }));
show('same', times(N, i => { var p = new P(i, 1), q = p; q.x = 7; var r = i % 3 ? p : new P(1, 1); r.y = 9; return p.x + p.y; }));
show('nested', times(N, i => { var l = { a: new P(i, 1), b: new P(2, i) }; return l.a.x + l.b.y; }));
show('in object', times(N, i => { var o = new P(new P(i, 2), new P(3, 4)); return o.x.x + o.x.y + o.y.y; }));
show('in object, written', times(N, i => { var a = new P(i, 2), o = new P(a, 4); a.x = 5; return o.x.x + o.x.y + o.y; }));
show('itself', times(N, i => { var a = new P(i, 2); a.y = a; return a.y.y.x; }));
show('unused', times(N, i => { new P(i, 2); return i; }));

// --- exits with such objects held: the interpreter gets them, once each
function exits(v, i) { var p = new P(i, 1), q = new Q(p.x, 2); p.y = 3; var t = v.k + 1; p.x += t; return [p.x, p.y, q.x, t, p instanceof P, q instanceof Q]; }
show('exit', times(N, i => exits({ k: i }, i)));
show('exit string', exits({ k: 's' }, 5));
show('exit shape', exits({ j: 1, k: 2 }, 5));
show('exit null', (() => { try { return exits(null, 1); } catch (e) { return e instanceof TypeError; } })());
function identity(v, i) { var p = new P(i, 1), q = p, l = [p, q]; var t = v.k; q.x = 10 + t; return [p === q, l[0] === l[1], l[0] === p, p.x, l[1].x]; }
show('identity', times(N, i => identity({ k: i }, i)));
show('identity exit', identity({ z: 0, k: 3 }, 5));
class Half { constructor(a, b, v) { this.a = a; this.b = b + 1; this.c = v.k; this.d = this.a + this.b; } }
show('exit inside', times(N, i => { var h = new Half(i, 1, { k: 1 }); return h.d + h.c; }));
show('exit inside string', (h => [h.a, h.b, h.c, h.d, Object.keys(h).join()])(new Half('x', 'y', { k: 's' })));
show('exit inside shape', (h => [h.a, h.b, h.c, h.d, Object.keys(h).join()])(new Half(1, 2, { q: 1, k: 's' })));
function thrown(i) { var p = new P(i, 1); try { p.x = 5; if (i % 7 === 3) throw new Error('t' + i); p.y = 6; } catch (e) { p.x += 100; } return p.x + p.y; }
show('caught', times(N, i => thrown(i)) + thrown(3));

// --- constructors that call, throw, return, give `this` away
var last;
class Away { constructor(v) { this.a = v; last = this; this.b = v + 1; seen(this); this.c = v + 2; } }
function seen(o) { if (o.a % 100 === 99) o.extra = 1; }
encodeURI('');
show('away', times(N, i => { var o = new Away(i); return Object.keys(o).join() + (last === o) + o.c; }));
class Calls { constructor(v) { this.a = parse(v); this.b = parse(v + 1); this.s = this.a + this.b; } }
function parse(v) { return +encodeURI(String(v)); }
show('calls', times(N, i => new Calls(i).s));
class Throws { constructor(v) { this.a = v; if (v < 0) throw new RangeError('neg'); this.b = 1; } }
show('throws', times(N, i => { try { return new Throws(i % 9 === 8 ? -1 : i).b; } catch (e) { return e.message; } }));
function Returns(v) { this.a = v; if (v % 3 === 0) return { a: 'other' }; if (v % 3 === 1) return 5; }
show('returns', [0, 1, 2].map(k => times(N, i => new Returns(k).a)));
class Frozen { constructor(v) { this.a = v; Object.freeze(this); try { this.b = 1; } catch (e) { this.constructor.n = (this.constructor.n || 0) + 1; } } }
show('frozen', times(N, i => Object.keys(new Frozen(i)).join()) + Frozen.n);
class Moved { constructor(v) { this.a = v; Object.setPrototypeOf(this, { up: 5 }); this.b = this.up; } }
show('moved', times(N, i => new Moved(i).b));

// --- fields
class F { x = 0; y = 0; name = 'f'; half = 0.5; z = -0; n = null; u; t = true; constructor(x, y) { this.x = x; this.y = y; } get s() { return this.x + this.y; } }
show('fields', times(N, i => { var f = new F(i, 1); return [f.s, f.name, f.half, Object.is(f.z, -0), f.n, f.u === undefined, f.t]; }));
show('fields keys', times(N, i => Object.keys(new F(i, 1)).join()));
class G { #a = 1; #b; static made = 0; constructor(b) { this.#b = b; } #m(k) { return this.#a + this.#b + k; } go(k) { this.#a++; return this.#m(k); } static has(o) { return #a in o; } }
show('private', times(N, i => { var g = new G(i); g.go(1); return g.go(2); }));
show('private in', times(N, i => [G.has(new G(1)), G.has({}), G.has(new F(1, 2))]));
class Run { a = parse(3); b = this.a + 1; c = 7; }
show('fields run', times(N, i => { var r = new Run(); return r.a + r.b + r.c; }));
class Fresh { list = []; o = {}; n = 1; }
show('fields objects', times(N, i => { var a = new Fresh(), b = new Fresh(); a.list.push(i); return [a.list.length, b.list.length, a.o === b.o]; }));
class Plain { }
show('plain', times(N, i => { var o = new Plain(); o.k = i; return o.k + Object.keys(o).length; }));

// --- derived classes
class A { constructor(a) { this.a = a; } who() { return 'A' + this.a; } }
class B extends A { b = 2; constructor(a) { super(a); this.c = this.a + this.b; } who() { return 'B' + super.who(); } }
class C extends B { d = 'd'; #e = 9; get e() { return this.#e; } }
class D extends A { }
show('derived', times(N, i => { var b = new B(i); return b.a + b.b + b.c; }));
show('derived keys', times(N, i => { var c = new C(i); return Object.keys(c).join() + c.e + c.who(); }));
show('derived default', times(N, i => { var d = new D(i); return d.who() + (d instanceof D) + (d instanceof A); }));
show('parents', times(N, i => [A, B, C, D].map(K => new K(i).who()).join()));

// one parent's constructor for several classes: its sites see each one's shapes
class Base { k = 'k'; constructor(a, b) { this.a = a; if (b) this.b = b; this.c = this.k + a; } get ac() { return this.a + this.c; } set ac(v) { this.a = v; this.d = v; } }
class S1 extends Base { x = 1; constructor(a) { super(a, a % 2); this.y = this.a; } }
class S2 extends Base { #p = 2; constructor(a) { super(a, 1); this.y = this.#p; } }
class S3 extends S1 { x = 3; z = 4; constructor(a) { super(a); this.w = this.x + this.z; } }
class S4 extends S3 { }
class S5 extends Base { y = 5; }
class S6 extends S2 { get a() { return 'a'; } set a(v) { this._a = v; } }
var subs = [Base, S1, S2, S3, S4, S5, S6];
show('subclasses', times(N, i => subs.map(K => { var o = new K(i, 3); return Object.keys(o).join('') + o.ac; }).join()));
show('subclasses set', times(N, i => subs.map(K => { var o = new K(i, 0); o.ac = 'v'; return Object.keys(o).join('') + o.ac; }).join()));
show('one of them', subs.map(K => times(N, i => { var o = new K(i, 0); o.ac = i; return o.a + o.c + o.d; })));

// --- what the code relied on changes
function made(K, i) { var o = new K(i, 1); return o; }
function T(x) { this.x = x; }
T.prototype.k = 'old';
function useT(i) { var t = new T(i); return t.k + t.x; }
show('prototype', times(N, useT));
T.prototype.k = 'new';
show('prototype value', times(3, useT));
T.prototype = { k: 'other' };
show('prototype replaced', times(3, useT) + (new T(1) instanceof T));
times(N, useT);
T.prototype = { get k() { return 'got' + this.x; } };
show('prototype getter', times(N, useT));
T.prototype = 5;
show('prototype none', times(3, useT) + (Object.getPrototypeOf(new T(1)) === Object.prototype));
T.prototype = { set x(v) { this._x = v; }, get x() { return 'set' + this._x; }, k: 's' };
show('prototype setter', times(N, useT));
function U(x) { this.x = x; }
function useU(i) { var t = new U(i); t.q = 1; return Object.keys(t).join() + t.x; }
show('writable', times(N, useU));
Object.defineProperty(U.prototype, 'x', { value: 'fixed', writable: false, configurable: true });
show('read only', times(3, useU));
delete U.prototype.x;
show('deleted', times(3, useU));
Object.defineProperty(Object.prototype, 'q', { set(v) { this.r = v; }, configurable: true, get() { return 0; } });
show('Object.prototype', times(3, useU));
delete Object.prototype.q;
show('Object.prototype back', times(3, useU));

// --- a class evaluated again and again: a prototype each
function mix(k) { return class { v = k; #p = k; constructor() { this.w = this.v + k; } m() { return this.#p + this.w; } static is(o) { return #p in o; } }; }
var classes = times(1, () => [mix(1), mix(2), mix(3)]);
show('classes', times(N, i => { var K = classes[i % 3], o = new K(); return o.m() + (o instanceof K) + K.is(o) + classes[(i + 1) % 3].is(o); }));
show('classes many', times(60, i => { var K = mix(i), o = new K(); return o.m() + ',' + new K().w; }));
function closures(i) { function In(a) { this.a = a; } In.prototype.b = i; var o = new In(1); return o.a + o.b; }
show('constructors many', times(N, closures));
var Mixin = Base => class extends Base { m = 1; constructor(a) { super(a); this.z = this.a + this.m; } };
var M1 = Mixin(A), M2 = Mixin(D), M3 = Mixin(M1);
show('mixins', times(N, i => [M1, M2, M3].map(M => { var o = new M(i); return o.z + Object.keys(o).join('') + o.who(); }).join()));

// --- new.target, Reflect.construct, bound
function Nt() { this.t = new.target === Nt; }
show('new.target', times(N, i => [new Nt().t, Reflect.construct(Nt, [], P).t, Reflect.construct(Nt, [], P) instanceof P]));
var BoundP = P.bind(null, 4);
show('bound', times(N, i => { var o = new BoundP(i); return o.x + o.y + (o instanceof P); }));
show('construct', times(N, i => { var o = Reflect.construct(B, [i], C); return Object.keys(o).join() + (o instanceof C); }));

// --- generators and async functions hold them while suspended
function* gen(n) { var p = new P(0, 1); for (var i = 0; i < n; i++) { p.x += i; yield p.x; p.y = new P(i, i).x; } return [p.x, p.y]; }
show('generator', times(60, i => { var g = gen(10), r, s = 0; while (!(r = g.next()).done) s += r.value; return [s, r.value]; }));
if (typeof print === 'function') print(out.join('\n')); else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
