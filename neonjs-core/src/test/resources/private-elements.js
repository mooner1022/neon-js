// Private fields, methods and accessors: where they stand, who sees them, and every way they fail.
var out = [];
function show(v) { return typeof v === 'string' ? JSON.stringify(v) : Array.isArray(v) ? '[' + v.map(show).join() + ']' : Object.is(v, -0) ? '-0' : String(v); }
function run(name, f, n) {
  var last;
  for (var i = 0; i < (n || 60); i++) { try { last = show(f(i)); } catch (e) { last = 'throws ' + e.name; } }
  out.push(name + ' ' + last);
}
class A {
  #x = 1; y = 2; #z; w = 'w'; #big = 0.5; static #count = 0; static made = 0;
  constructor(x) { this.#x = x; this.late = x; A.#count++; A.made++; }
  get x() { return this.#x; } set x(v) { this.#x = v; }
  sum(n) { var s = 0; for (var i = 0; i < n; i++) s += this.#x; return s; }
  bump(n) { for (var i = 0; i < n; i++) this.#big = this.#big * 1.5 + this.#x; return this.#big; }
  inc() { return [this.#x++, ++this.#x, this.#x += 2, this.#z ??= 7, this.#z ||= 8, this.#z &&= 9]; }
  #m(a) { return this.#x + a; } callM(a) { return this.#m(a) + this.#m(1); }
  get #g() { return this.#x * 2; } set #g(v) { this.#x = v / 2; } useG(v) { this.#g = v; this.#g += 2; return [this.#g, this.#x]; }
  get #ro() { return 5; } set #wo(v) { this.#x = v; }
  writeRo() { this.#ro = 1; } readWo() { return this.#wo; } writeM() { this.#m = 1; }
  static has(o) { return #x in o; } static hasM(o) { return #m in o; } static read(o) { return o.#x; } static write(o, v) { o.#x = v; return o.#x; }
  static count() { return A.#count; } static #sm(v) { return v + A.#count * 0; } static callSm(v) { return A.#sm(v); }
  opt(o) { return o?.#x; } optCall(o) { return o?.#m(1); } swap(o) { [this.#x, o.#x] = [o.#x, this.#x]; return [this.#x, o.#x]; }
  fn() { return this.#x(3); }
}
class B extends A { #x = 'b'; extra = 3; #own() { return this.#x; } constructor(v) { super(v); this.#x += v; } bx() { return this.#own() + this.x; } }
class C extends B { constructor(v) { super(v); this.c = v; } }
run('read', i => new A(i).x);
run('write', i => { var a = new A(i); a.x = i * 2; return a.x; });
run('sum', i => new A(i).sum(9));
run('sum of doubles', i => new A(i + 0.5).sum(9));
run('bump', i => new A(i).bump(9));
run('inc', i => new A(i).inc());
run('method', i => new A(i).callM(3));
run('accessor', i => new A(i).useG(i));
run('read-only', i => new A(i).writeRo());
run('write-only', i => new A(i).readWo());
run('method write', i => new A(i).writeM());
run('in', i => [A.has(new A(1)), A.has(new B(1)), A.has({}), A.hasM(new C(1)), A.hasM([])]);
run('in primitive', i => A.has(1));
run('wrong object', i => A.read({}));
run('wrong object late', i => i < 50 ? A.read(new A(i)) : A.read({ x: 1 }));
run('wrong write', i => A.write({}, 1));
run('primitive', i => A.read(5));
run('undefined', i => A.read());
run('static', i => A.callSm(i));
run('optional', i => [new A(1).opt(null), new A(1).opt(new A(4)), new A(1).optCall(undefined), new A(1).optCall(new A(6))]);
run('swap', i => new A(1).swap(new A(i)));
run('call a field', i => new A(v => v * i).fn());
run('call a number', i => new A(i).fn());
run('derived', i => [new B(i).bx(), new B(i).x, new C(i).bx(), new C(i).sum(3)]);
run('kinds of receivers', i => { var os = [new A(i), new B(i), new C(i), new A('s')], r = []; for (var o of os) r.push(A.read(o)); return r; });
// nothing lists them
run('keys', i => { var a = new B(i); return [Object.keys(a).join(), Object.getOwnPropertyNames(a).join(), Object.getOwnPropertySymbols(a).length, Reflect.ownKeys(a).length, JSON.stringify(a), Object.entries(a).length, Object.values(a).join()]; });
run('for in', i => { var r = []; for (var k in new C(i)) r.push(k); return r; });
run('spread', i => { var a = new A(i), s = { ...a }; return [Object.keys(s).join(), A.has(s), s.late]; });
class Plain { #p = 1; a = 1; b = 2; static has(o) { return #p in o; } static of(p) { var o = { __proto__: p }; return o; } }
run('assign', i => { var p = new Plain, t = Object.assign(Object.create(Plain.prototype), p), u = Object.assign({}, p), { ...r } = p; return [Plain.has(p), Plain.has(t), Plain.has(u), Plain.has(r), JSON.stringify([t, u, r])]; });
run('assign to plain', i => { class O { constructor() { return Object.create(Object.prototype); } } class Stamp extends O { #s = i; static has(o) { return #s in o; } } var o = new Stamp; o.k = 1; var c = { ...o }, d = Object.assign({}, o); return [Stamp.has(o), Stamp.has(c), Stamp.has(d), JSON.stringify([c, d])]; });
run('descriptors', i => Object.keys(Object.getOwnPropertyDescriptors(new A(i))));
run('clone', i => typeof structuredClone === 'function' ? Object.keys(structuredClone({ a: 1 })) : ['a']);
// other changes of the object
run('delete', i => { var a = new A(i); delete a.y; delete a.w; a.n = 1; a.o = 2; a.q = 3; delete a.late; a.x = a.x + 1; return [a.x, a.callM(1), Object.keys(a).join()]; });
run('delete all', i => { var p = new Plain; delete p.a; delete p.b; p.c = 3; return [Plain.has(p), Object.keys(p).join()]; });
run('freeze', i => { var a = Object.freeze(new A(i)); a.x = 5; return [a.x, Object.isFrozen(a), a.callM(1), a.bump(3)]; });
run('seal', i => { var a = Object.seal(new A(i)); a.x++; return [a.x, Object.isSealed(a)]; });
run('proto', i => { var a = new A(i); Object.setPrototypeOf(a, null); return [A.read(a), A.has(a), A.write(a, 9)]; });
run('redefine', i => { var a = new A(i); Object.defineProperty(a, 'y', { get() { return 8; }, enumerable: false }); a.x += 1; return [a.y, a.x, Object.keys(a).join()]; });
run('many', i => { var a = new A(i); for (var k = 0; k < 200; k++) a['p' + k] = k; for (k = 0; k < 190; k++) delete a['p' + k]; a.x += 1; return [a.x, Object.keys(a).length]; });
run('index keys', i => { var a = new A(i); a[5] = 1; a[2] = 1; return [Object.keys(a).join(), a.x]; });
// other objects that get them
class Arr extends Array { #n = 1; #f() { return this.#n + this.length; } n() { return this.#f() + ++this.#n; } }
run('array', i => { var a = new Arr(1, 2, 3); a.push(4); return [a.n(), a.n(), Object.keys(a).join(), a.map(v => v * 2).n(), JSON.stringify(a)]; });
class Fun extends Function { #n = 2; n() { return this.#n; } }
run('function', i => [new Fun('return 1').n(), Object.getOwnPropertyNames(new Fun).join()], 5);
class Ret { constructor(o) { return o; } }
class Stamp extends Ret { #s = 1; t = 2; static read(o) { return o.#s; } static bump(o) { return ++o.#s; } }
run('stamped', i => { var o = { a: 1 }; new Stamp(o); return [Stamp.read(o), Stamp.bump(o), Object.keys(o).join(), JSON.stringify(o)]; });
run('stamped twice', i => { var o = {}; new Stamp(o); new Stamp(o); });
run('stamped frozen', i => { var o = Object.freeze({ a: 1 }); new Stamp(o); });
run('stamped proxy', i => { var t = {}, p = new Proxy(t, {}); class S extends Ret { #s = i; static read(o) { return o.#s; } static has(o) { return #s in o; } } new S(p); return [S.read(p), S.has(t), Reflect.ownKeys(p).length]; });
run('stamped trap', i => { var n = 0, p = new Proxy({}, { isExtensible(t) { if (n++ === 0) new S(p); return true; } }); class S extends Ret { #s = n; static read(o) { return o.#s; } } new S(p); return S.read(p) >= 0; });
run('stamped typed array', i => { var u = new Uint8Array(3); new Stamp(u); return [Stamp.bump(u), Object.keys(u).join()]; });
run('stamped global', i => { class S extends Ret { #s = i; static read(o) { return o.#s; } } new S(globalThis); return S.read(globalThis); }, 5);
// each evaluation of a class has names of its own
function make(v) { return class M { #v = v; #k() { return this.#v; } static read(o) { return o.#v; } static call(o) { return o.#k(); } }; }
var M1 = make(1), M2 = make(2);
run('evaluations', i => [M1.read(new M1), M2.read(new M2), M1.call(new M1), M2.call(new M2)]);
run('evaluations mixed', i => M1.read(new M2));
run('evaluations mixed call', i => i < 40 ? M1.call(new M1) : M1.call(new M2));
run('one shape, two classes', i => { var o = {}; var X = class extends Ret { #v = 1; static r(o) { return o.#v; } }, Y = class extends Ret { #v = 2; static r(o) { return o.#v; } }; new X(o); new Y(o); return [X.r(o), Y.r(o)]; });
// initializers that run code, see the object half made, and throw
class Order { #a = Order.log(this, 'a'); b = Order.log(this, 'b'); #c = 3; d = 4; #e = this.#c + this.d; static logged = []; static log(o, s) { Order.logged.push(s + (#a in o) + (#c in o) + Object.keys(o)); return s; } e() { return [this.#a, this.#c, this.#e]; } }
run('order', i => { Order.logged = []; var o = new Order; return [Order.logged.join(' '), o.e(), Object.keys(o).join()]; });
class Early { #m() { return 1; } a = this.#m(); b = this.#late; #late = 1; }
run('too early', i => new Early);
class Base { constructor() { this.init(); } init() {} } class Der extends Base { #v = 1; init() { this.#v = 2; } }
run('before super returns', i => new Der);
class Same { a = 1; ['a'] = 2; #a = 3; r() { return [this.a, this.#a]; } }
run('same key', i => new Same().r());
class Many { #a = 1; #b = 2; #c = 3; #d = 4; #e = 5; #f = 6; g = 7; h = 8; #i() { return 9; } #j() { return 10; } get #k() { return 11; } sum() { this.l = 12; return this.#a + this.#b + this.#c + this.#d + this.#e + this.#f + this.g + this.h + this.#i() + this.#j() + this.#k + this.l; } }
run('many elements', i => new Many().sum());
class StaticSelf { #p() { return 6; } static s = new StaticSelf().q(); q() { return this.#p(); } #r = 3; static t = new StaticSelf().#r; }
run('static in the making', i => [StaticSelf.s, StaticSelf.t]);
class Clos { #n = 0; f() { return () => { this.#n += 1; return this.#n; }; } g() { return [1, 2, 3].map(v => v * this.#n); } }
run('closures', i => { var c = new Clos, f = c.f(); f(); f(); return [f(), c.g()]; });
class Num { #n = 0; add(v) { this.#n += v; return this; } get n() { return this.#n; } }
run('number then others', i => { var a = new Num; for (var j = 0; j < 20; j++) a.add(j / 2); if (i > 50) a.add('s'); return a.n; });
run('two objects', i => { var a = new Num, b = new Num; for (var j = 0; j < 20; j++) { a.add(j / 2); b.add(a.n); } return [a.n, b.n]; });
run('eval', i => { class E { #q = i; r() { return eval('this.#q + 1'); } } return new E().r(); }, 10);
run('counted', i => A.count() === A.made);
out.join('\n');
if (typeof print === 'function') print(out.join('\n')); else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
