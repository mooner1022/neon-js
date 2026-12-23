// `instanceof`: what its right operand is told by, objects of every kind, and what changes later
var out = [];
function show(name, v) { out.push(name + ': ' + (typeof v === 'string' ? v : JSON.stringify(v))); }
function err(f) { try { return f(); } catch (e) { return e.name + ' ' + (e instanceof TypeError); } }
function times(n, f) { var r; for (var i = 0; i < n; i++) r = f(i); return r; }
var N = 40;

class A { } class B extends A { } class C extends B { constructor() { super(); this.c = 1; } } class Z { }
function F() { } function G() { } G.prototype = Object.create(F.prototype);
var arrow = () => 1, bound = F.bind(null), boundBound = bound.bind(1);

function isA(v) { return v instanceof A; }
function isB(v) { return v instanceof B; }
function isF(v) { return v instanceof F; }
function isObject(v) { return v instanceof Object; }
function isArray(v) { return v instanceof Array; }
function is(v, t) { return v instanceof t; }
var values = [new A, new B, new C, new Z, new F, new G, {}, [], null, undefined, 1, 'A', Symbol.iterator, 10n, true, A, F, arrow, Object.create(null),
  Object.create(new C), new Proxy(new C, {}), new Proxy({}, { getPrototypeOf() { return B.prototype; } }), Object.create(new Proxy(new B, {})), A.prototype, B.prototype, C.prototype];
for (var [k, f] of Object.entries({ isA, isB, isF, isObject, isArray })) show(k, times(N, i => values.map(v => +f(v)).join('')));
for (var t of [A, B, C, Z, F, G, Object, Array, Function, bound, boundBound]) show('is ' + t.name, times(N, i => values.map(v => +is(v, t)).join('')));

// objects made on the spot
show('made', times(N, i => [new A instanceof A, new C instanceof A, new C instanceof Z, new G instanceof F, new F instanceof G, new C().c + (new C instanceof B)].join()));
show('caught', times(N, i => { try { null.x; } catch (e) { return [e instanceof TypeError, e instanceof Error, e instanceof RangeError].join(); } }));
show('as a condition', times(N, i => { var s = 0; for (var v of values) { if (v instanceof B) s += 1; if (!(v instanceof A)) s += 100; } return s; }));
function count(v, n) { var s = 0; for (var i = 0; i < n; i++) if (v instanceof B) s++; return s; }
show('in a loop', times(N, i => [count(values[2], 5), count(values[3], 5), count(values[20], 5), count(3, 2)].join()));

// not told by its prototype, or no function
class Even { static [Symbol.hasInstance](n) { return n % 2 === 0; } }
class Odd extends Even { static [Symbol.hasInstance](n) { return !super[Symbol.hasInstance](n) && 'yes'; } }
var like = { [Symbol.hasInstance]: v => v === 3 }, none = { [Symbol.hasInstance]: undefined }, fake = Object.create(Function.prototype), bad = { [Symbol.hasInstance]: 1 };
show('its own', times(N, i => [2 instanceof Even, 3 instanceof Even, 3 instanceof Odd, 2 instanceof Odd, 3 instanceof like, 4 instanceof like].join()));
show('no function', times(N, i => [none, fake, bad, {}, 1, null, 'x'].map(t => err(() => values[0] instanceof t)).join()));
show('no prototype', times(N, i => [() => values[0] instanceof arrow, () => 1 instanceof arrow, () => values[0] instanceof Math.max, () => 1 instanceof Math.max].map(err).join()));
function getter() { } var reads = 0;
var proto = function () { }.bind(); Object.defineProperty(arrow, 'prototype', { get() { reads++; return reads % 3 ? A.prototype : 5; }, configurable: true });
show('a getter', times(N, i => [0, 1, 2].map(() => err(() => values[1] instanceof arrow)).join()) + ' ' + reads);
var traps = 0, trapped = new Proxy({}, { getPrototypeOf() { traps++; return traps % 2 ? A.prototype : null; } });
show('a trap', times(N, i => [isA(trapped), isA(trapped), isA(trapped)].join()) + ' ' + traps);

// changes later
show('before', [isF(new F), isF(new G), isA(new B), isB(new C)]);
var old = new F; F.prototype = {}; show('prototype replaced', times(N, i => [isF(old), isF(new F), isF(new G)]));
F.prototype = 5; show('prototype no object', times(N, i => [err(() => isF(old)), err(() => isF(1))]));
F.prototype = null; show('prototype null', [err(() => isF(old))]);
var c = new C; Object.setPrototypeOf(c, Z.prototype); show('an object moved', times(N, i => [isA(c), c instanceof Z]));
Object.setPrototypeOf(B.prototype, Z.prototype); show('a prototype moved', times(N, i => [isA(new B), isB(new B), new C instanceof Z]));
Object.setPrototypeOf(B.prototype, A.prototype); show('and back', times(N, i => [isA(new B), isB(new C)]));
Object.defineProperty(A, Symbol.hasInstance, { value: v => v === 7, configurable: true, writable: true });
show('a handler added', times(N, i => [isA(new A), isA(7), isB(7), isB(new C)]));
A[Symbol.hasInstance] = undefined; show('undefined', times(N, i => [isA(new A), isA(7)]));
A[Symbol.hasInstance] = 3; show('no function either', err(() => isA(7)));
delete A[Symbol.hasInstance]; show('gone', times(N, i => [isA(new A), isA(7), isA(new C)]));
Object.setPrototypeOf(Z, { [Symbol.hasInstance]: () => 'x', __proto__: Function.prototype }); show('an inherited handler', times(N, i => [is(1, Z), 1 instanceof Z]));
Object.setPrototypeOf(Z, null); show('without a handler', times(N, i => [is(new Z, Z), is(new A, Z), is(1, Z)]));
show('write', [err(() => { 'use strict'; Function.prototype[Symbol.hasInstance] = 1; }), isA(new A)]);
if (typeof print === 'function') print(out.join('\n')); else if (typeof console === 'object' && typeof require === 'function') console.log(out.join('\n'));
out.join('\n');
