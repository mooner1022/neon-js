// Builtins of arrays, objects and collections called with their values themselves (direct-more.txt: Node.js 24's results).
var out = [];
function show(v, d = 0) {
  if (typeof v === 'string') return JSON.stringify(v); if (typeof v === 'symbol') return 'sym'; if (typeof v === 'function') return 'fn'; if (typeof v !== 'object' || !v) return Object.is(v, -0) ? '-0' : String(v); if (d > 2) return '..';
  if (Array.isArray(v)) { var s = '[' + v.length + ':'; for (var i = 0; i < Math.min(v.length, 12); i++) s += (i in v ? show(v[i], d + 1) : '_') + ','; return s + ']' + (v.constructor === Array ? '' : '^') + (Object.getPrototypeOf(v) === Array.prototype ? '' : '~'); }
  return (Object.getPrototypeOf(v) === null ? 'null' : '') + '{' + Reflect.ownKeys(v).map(k => String(k) + ':' + show(Object.getOwnPropertyDescriptor(v, k).value, d + 1)) + '}';
}
class Sub extends Array {} class Tagged { get [Symbol.toStringTag]() { return 'Tag' + ++n; } } class Fixed {} Fixed.prototype[Symbol.toStringTag] = 'Fixed';
var n = 0, obj = { a: 1 }, sy = Symbol('s'), own = [1, 2, 3], sparse = [1]; sparse[70000] = 2; sparse.length = 300; own.constructor = Sub; own.extra = 1;
var speaks = { toString() { return 'T' + ++n; } }, keyed = { toString() { n++; return 'a'; } }, numbers = [5, -0, NaN, 3, 5, 0.5], big = Array.from({ length: 900 }, (_, i) => i % 700);
var arrays = [[], [1, 2, 3], numbers, ['a', 'b' + n, 'a', ''], [1, , 3, undefined], [undefined, null, true, obj, sy], [[1, 2], [3]], [speaks, 1], sparse, own, Sub.from([1, 2, 1]), Object.freeze([1, 2]), big, new Array(4), [1n, 2n, 'x'.repeat(20)], (function () { var a = [1, 2]; a.length = 5; return a; })(), Object.setPrototypeOf([4, 5], null), new Proxy([1, 2], {}), new Uint8Array([1, 2, 3]), 'abab', { length: 2, 0: 'a', 1: 'b' }, 7];
var values = [1, 2, 'a', '', undefined, null, NaN, 0, -0, true, obj, sy, 5, 0.5, 699, 'b0', 2n, 'x'.repeat(10) + 'x'.repeat(10), speaks], places = [0, 1, -1, 2, -2, 1.7, -1.2, NaN, Infinity, -Infinity, 100, -100, undefined, '1', null, 2 ** 40];
var A = Array.prototype, call = {
  includes: (a, x) => a.includes(x), includesFrom: (a, x, k) => a.includes(x, k), indexOf: (a, x) => a.indexOf(x), indexOfFrom: (a, x, k) => a.indexOf(x, k), lastIndexOf: (a, x) => a.lastIndexOf(x), slice: a => a.slice(), sliceFrom: (a, x, k) => a.slice(k), sliceTo: (a, x, k, m) => a.slice(k, m),
  join: a => a.join(), joinWith: a => a.join('--'), joinX: (a, x) => a.join(x), at: (a, x, k) => a.at(k), from: a => Array.from(a), includesCall: (a, x) => A.includes.call(a, x), sliceCall: a => A.slice.call(a), joinCall: a => A.join.call(a, '+'), subFrom: a => Sub.from(a), unusedJoin: a => { a.join(); return n; }, unusedSlice: a => { a.slice(1); return n; },
  literal: (a, x) => ['a', 1, 'x', undefined, 5].includes(x), literalAt: (a, x) => ['a', 1, 'b0', NaN, 5, 0].indexOf(x), literalOf: (a, x, k) => [x, a, k].includes(k) + ' ' + [k, a, x].indexOf(x) + ' ' + [a].includes(a) + [].includes(x) + [].indexOf(x), literalNumber: (a, x, k) => [0, 1, 2, NaN].includes(k) + ' ' + [0, 1, 2, NaN].indexOf(+k), literalHole: (a, x) => [1, , 'a'].includes(x) + ' ' + [1, , 'a'].indexOf(x),
  literalKept: (a, x) => { var l = ['a', 1]; var r = l.includes(x); l.push(x); return r + show(l); }, literalLate: (a, x, k) => { var l = [x, k]; return l.includes(a) ? l : l.indexOf(k); }, tag: a => Object.prototype.toString.call(a), tagOf: (a, x) => Object.prototype.toString.call(x),
};
function run(f, args) { try { return show(f(...args)); } catch (e) { return e.name; } }
// (code of its own for each receiver: what a call sees there is one kind, until the builtin changes)
function hash(s) { var h = 0; for (var i = 0; i < s.length; i++) h = h * 31 + s.charCodeAt(i) | 0; return h; }
var codes = 0, eval1 = eval;
function alone(f) { return eval1('(' + f + ') // ' + codes++); }
function all(which) {
  for (var name of which || Object.keys(call)) { var s = ''; for (var [i, a] of arrays.entries()) if (a !== sparse || !/join|Join|last/.test(name)) { var f = alone(call[name]), t; for (var r = 0; r < 5; r++) { t = ''; for (var k = 0; k < 16; k++) t += run(f, [a, values[(i + k * 5) % values.length], places[k], places[(k * 7 + i) % 16]]) + ' '; } s += t; } out.push(name + ' ' + s.length + ' ' + hash(s) + ' ' + s.slice(0, 400)); }
}
all();
var objects = [obj, { b: 1, 1: 2 }, Object.create(obj), [1, 2], new Sub(2), 'str', 5, null, undefined, new Proxy({ a: 1 }, {}), new Uint8Array(2), function f(a) {}, class { static a = 1; }, new Map([[1, 1]]), new Set('ab'), new Date(0), /x/g, new Error('e'), (function () { return arguments; })(1), new Tagged(), new Fixed(), Object.create(null), new String('ab'), true, sy, 1n, Object.defineProperty({}, 'a', { value: 1 }), { get a() { return ++n; } }, Object.freeze({ a: 1 }), Promise.resolve(), new WeakMap(), JSON, Math];
var keys = ['a', 'b', 1, '1', 0, 'length', sy, 'size', undefined, null, keyed, 'x', 1.5, -0, 'toString'];
var H = Object.prototype.hasOwnProperty, E = Object.prototype.propertyIsEnumerable, O = {
  hasOwnProperty: (o, k) => o.hasOwnProperty(k), viaCall: (o, k) => H.call(o, k), hasOwn: (o, k) => Object.hasOwn(o, k), enumerable: (o, k) => E.call(o, k), proto: o => { var p = Object.getPrototypeOf(o); return p === Object.prototype ? 'O' : p === Array.prototype ? 'A' : p === null ? 'N' : p === obj ? 'obj' : 'other'; },
  tag: o => Object.prototype.toString.call(o), create: o => { var c = Object.create(o); return (Object.getPrototypeOf(c) === o) + show(Reflect.ownKeys(c)); }, size: o => o.size, unused: (o, k) => { H.call(o, k); Object.create(o); return n; },
  remove: (o, k) => { var m = new Map([[k, 1], ['a', 2]]), s = new Set([k, 'b']); return m.delete('a') + ' ' + m.delete('zz') + m.size + s.delete(k) + s.delete(k) + s.size + s.has('b'); }, wrong: (o, k) => Map.prototype.delete.call(o, k), wrongSet: (o, k) => Set.prototype.delete.call(new Map(), k), concat: (o, k) => 'x'.concat(typeof k === 'symbol' ? 's' : k) + 'ab'.concat('', 'c').concat(typeof o === 'string' ? o : 'z'),
};
function rest() { for (var name in O) { var s = ''; for (var o of objects) { var f = alone(O[name]), t; for (var r = 0; r < 5; r++) { t = ''; for (var k of keys) t += run(f, [o, k]) + ' '; } s += t; } out.push(name + ' ' + s.length + ' ' + hash(s) + ' ' + s.slice(0, 400)); } }
rest();
// objects without a prototype
function dict(words) { var d = Object.create(null); for (var w of words) d[w] = (d[w] || 0) + 1; return d; }
for (var i = 0; i < 60; i++) { var d = dict(['a', 'toString', '__proto__', 'a', 'k' + i % 7]); d.x = i; if (i % 20 === 19) { delete d.a; d.b = 1; out.push(show(d), 'a' in d, d.hasOwnProperty, show(Object.assign({}, d)), show({ ...d }), JSON.stringify(d)); Object.setPrototypeOf(d, obj); out.push(d.a, show(d), String(Object.getPrototypeOf(d) === obj)); } }
var wide = Object.create(null); for (i = 0; i < 3000; i++) wide['w' + i] = i; out.push(Object.keys(wide).length, wide.w2999, wide.w0); var withProps = Object.create(null, { a: { value: 1, enumerable: true }, b: { value: 2 } }); out.push(show(withProps), Object.keys(withProps).join()); try { Object.create(5); } catch (e) { out.push(e.name); }
// what the builtins go by changes
var some = ['includes', 'slice', 'at', 'from', 'join', 'literal', 'indexOf', 'literalHole', 'tag'];
A[1] = 'proto'; all(some); delete A[1];
var species = Object.getOwnPropertyDescriptor(Array, Symbol.species); Object.defineProperty(Array, Symbol.species, { get() { return Sub; }, configurable: true }); all(['slice', 'sliceTo']); Object.defineProperty(Array, Symbol.species, species); A.constructor = Sub; all(['slice']); A.constructor = Array; all(['slice']);
var iter = A[Symbol.iterator]; A[Symbol.iterator] = function* () { yield 'it'; }; all(['from']); A[Symbol.iterator] = iter; Object.prototype[Symbol.toStringTag] = 'All'; all(['tag']); rest(); delete Object.prototype[Symbol.toStringTag];
var includes = A.includes; A.includes = function (x) { return 'mine' + this.length; }; all(['includes', 'literal', 'literalOf']); A.includes = includes; all(['literal']); var size = Object.getOwnPropertyDescriptor(Map.prototype, 'size'); Object.defineProperty(Map.prototype, 'size', { get() { return 'big'; }, configurable: true }); rest(); Object.defineProperty(Map.prototype, 'size', size); rest();
out.join('\n');
