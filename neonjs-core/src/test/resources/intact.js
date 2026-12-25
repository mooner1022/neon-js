// What says how arrays behave, changed in every way there is and put back: each step of code compiled before does what it is now.
var out = { text: '', push(s) { this.text += s + '\n'; } }, log = '';
var A = Array.prototype, O = Object.prototype, I = Object.getPrototypeOf([][Symbol.iterator]()), P = Object.getPrototypeOf(I);
function shown(v) { var r = ''; for (var i = 0; i < v.length && i < 9; i++) r += (i ? ',' : '') + (i in v ? show(v[i]) : '-'); return r; }
function show(v) { return Array.isArray(v) ? '[' + shown(v) + ']' + (v.constructor === Array ? '' : 'c') : typeof v === 'string' ? JSON.stringify(v) : String(v); }
var steps = {
  forOf(l) { var r = 0; for (var x of l) r = r * 10 + x; return r; },
  leave(l) { for (var x of l) if (x === 2) return x; return 0; },
  spread(l) { return [0, ...l, 9]; },
  pattern(l) { var [a, b] = l; return a * 10 + b; },
  rest(l) { var [a, ...r] = l; return r; },
  nested(l) { var [[a], b] = [l, 5]; return a + b; },
  literal(a) { var [x, y] = [a[1], a[0]]; return x * 10 + y; },
  call(l) { return Math.max(...l); },
  argument(l) { return (function (...r) { return r; })(...l); },
  slice(l) { return l.slice(); },
  sliceTo(l) { return l.slice(0, 2); },
  concat(l) { return l.concat([7], 8); },
  concatOne(l) { return l.concat([7]); },
  concatValue(l) { return l.concat(7); },
  map(l) { return l.map(x => x + 1); },
  filter(l) { return l.filter(x => x & 1); },
  splice(l) { var c = l.slice(); return [c.splice(1, 1), c]; },
  flat(l) { return [l, l].flat(); },
  push(l) { var r = []; for (var i = 0; i < 3; i++) r.push(l[i]); return r; },
  store(l) { var r = []; for (var i = 0; i < 3; i++) r[i] = l[i]; return r; },
  popped(l) { var r = [1, 2]; r.pop(); r.pop(); return r.pop(); },
  past(l) { return l[5]; },
  hole(l) { return [1, , 3][1]; },
  has(l) { return 4 in l; },
  from(l) { return Array.from(l); },
  entries(l) { var r = ''; for (var [k, v] of l.entries()) r += k + ':' + v; return r; },
  fromEntries(l) { return JSON.stringify(Object.fromEntries([['a', l[0]], ['b', l[1]]])); },
  mapOf(l) { return new Map([[l[0], l[1]]]).get(1); },
  setOf(l) { return new Set(l).size; },
  iterator(l) { var it = l[Symbol.iterator](); it.next(); return it.next().value; },
  yields(l) { var r = []; for (var x of (function* () { yield* l; })()) r.push(x); return r; },
  apply(l) { return Math.min.apply(null, l); }
};
var list = [1, 2, 3];
function run(name) { log = ''; var r; try { r = show(steps[name](list)); } catch (e) { r = e.name; } return r + (log.length ? '{' + log.slice(0, 60) + '}' : ''); }
var plain = {}, id = 0;
/** Functions of their own, which saw nothing but plain arrays. */
function fresh() { for (var n in steps) { steps[n] = (0, eval)('({' + steps[n] + '\n// ' + id++ + '\n})')[n]; for (var i = 0; i < 115; i++) run(n); } }
fresh();
for (var n in steps) plain[n] = run(n);
out.push('plain ' + JSON.stringify(plain));
function other() { var l = this, k = 0; (log += 'iter' + ' '); return { next() { return k < l.length ? { value: l[k++] * 2, done: false } : { value: undefined, done: true }; } }; }
var values = A[Symbol.iterator], next = I.next, species = Object.getOwnPropertyDescriptor(Array, Symbol.species);
class Sub extends Array {}
var give = (o, k, v, more) => Object.defineProperty(o, k, Object.assign({ value: v, configurable: true, writable: true, enumerable: false }, more));
function setNext(o, v) { o.next = v; }
function setIterator(o, v) { o[Symbol.iterator] = v; }
function setConstructor(o, v) { o.constructor = v; }
// (indices of Object.prototype last: once it had one, no array is taken to be plain any more)
var changes = {
  nextHot: [() => { for (var i = 0; i < 130; i++) setNext(I, next); all(); setNext(I, function () { log += 'hot '; return next.call(this); }); }, () => setNext(I, next)],
  iteratorHot: [() => { for (var i = 0; i < 130; i++) setIterator(A, values); all(); setIterator(A, other); }, () => setIterator(A, values)],
  constructorHot: [() => { for (var i = 0; i < 130; i++) setConstructor(A, Array); all(); setConstructor(A, Sub); }, () => setConstructor(A, Array)],
  iterator: [() => { A[Symbol.iterator] = other; }, () => { A[Symbol.iterator] = values; }],
  iteratorDefined: [() => give(A, Symbol.iterator, other), () => give(A, Symbol.iterator, values)],
  iteratorGetter: [() => Object.defineProperty(A, Symbol.iterator, { get() { (log += 'get' + ' '); return values; }, configurable: true }), () => give(A, Symbol.iterator, values)],
  iteratorDeleted: [() => { delete A[Symbol.iterator]; }, () => give(A, Symbol.iterator, values)],
  iteratorByKey: [() => { var k = Symbol.iterator, o = A; for (var i = 0; i < 3; i++) o[k] = other; }, () => { A[Symbol.iterator] = values; }],
  iteratorReflect: [() => Reflect.set(A, Symbol.iterator, other), () => Reflect.set(A, Symbol.iterator, values)],
  iteratorAssign: [() => Object.assign(A, { [Symbol.iterator]: other }), () => Object.assign(A, { [Symbol.iterator]: values })],
  next: [() => { I.next = function () { (log += 'next' + ' '); return next.call(this); }; }, () => { I.next = next; }],
  nextGetter: [() => Object.defineProperty(I, 'next', { get() { (log += 'get' + ' '); return next; }, configurable: true }), () => give(I, 'next', next)],
  nextDeleted: [() => { delete I.next; }, () => give(I, 'next', next)],
  returnOnArrayIterator: [() => { I.return = function () { (log += 'return' + ' '); return {}; }; }, () => { delete I.return; }],
  returnOnIterator: [() => { P.return = function () { (log += 'return' + ' '); return {}; }; }, () => { delete P.return; }],
  returnOnObject: [() => { O.return = function () { (log += 'return' + ' '); return {}; }; }, () => { delete O.return; }],
  returnDefined: [() => give(O, 'return', () => { (log += 'return' + ' '); return {}; }), () => { delete O.return; }],
  constructor: [() => { A.constructor = Sub; }, () => { A.constructor = Array; }],
  constructorNone: [() => { A.constructor = undefined; }, () => { A.constructor = Array; }],
  constructorDeleted: [() => { delete A.constructor; }, () => give(A, 'constructor', Array)],
  constructorGetter: [() => Object.defineProperty(A, 'constructor', { get() { (log += 'ctor' + ' '); return Array; }, configurable: true }), () => give(A, 'constructor', Array)],
  species: [() => Object.defineProperty(Array, Symbol.species, { get() { (log += 'species' + ' '); return Sub; }, configurable: true }), () => Object.defineProperty(Array, Symbol.species, species)],
  speciesValue: [() => Object.defineProperty(Array, Symbol.species, { value: Sub, configurable: true, writable: true }), () => Object.defineProperty(Array, Symbol.species, species)],
  speciesDeleted: [() => { delete Array[Symbol.species]; }, () => Object.defineProperty(Array, Symbol.species, species)],
  spreadable: [() => { A[Symbol.isConcatSpreadable] = false; }, () => { delete A[Symbol.isConcatSpreadable]; }],
  spreadableObject: [() => { O[Symbol.isConcatSpreadable] = false; }, () => { delete O[Symbol.isConcatSpreadable]; }],
  prototypeNone: [() => Object.setPrototypeOf(I, null), () => Object.setPrototypeOf(I, P)],
  prototypeOfIterator: [() => Object.setPrototypeOf(I, { return() { (log += 'proto' + ' '); return {}; }, __proto__: P }), () => Object.setPrototypeOf(I, P)],
  prototypeOfIterators: [() => Object.setPrototypeOf(P, { return() { (log += 'proto' + ' '); return {}; } }), () => Object.setPrototypeOf(P, O)],
  prototype: [() => Object.setPrototypeOf(A, { 5: 'q', return: 1, __proto__: O }), () => Object.setPrototypeOf(A, O)],
  harmless: [() => { A.more = 1; O.other = 2; I.x = 3; P.y = 4; Array.z = 5; }, () => { delete A.more; delete O.other; delete I.x; delete P.y; delete Array.z; }],
  many: [() => { for (var i = 0; i < 150; i++) give(O, 'k' + i, i); A[Symbol.iterator] = other; }, () => { for (var i = 0; i < 150; i++) delete O['k' + i]; A[Symbol.iterator] = values; }],
  elements: [() => { A[5] = 'e'; A[1] = 'f'; }, () => { A.length = 0; }],
  elementsFar: [() => { A[5000000] = 'far'; A[5] = 'e'; A[1] = 'f'; }, () => { delete A[5000000]; delete A[5]; delete A[1]; A.length = 0; }],
  index: [() => { O[1] = 'o'; O[5] = 'p'; }, () => { delete O[1]; delete O[5]; }],
  indexGetter: [() => Object.defineProperty(O, 5, { get() { (log += 'at' + ' '); return 'g'; }, configurable: true }), () => { delete O[5]; }],
  indexSetter: [() => Object.defineProperty(O, 1, { get() { return 's'; }, set(v) { (log += 'set' + v + ' '); }, configurable: true }), () => { delete O[1]; }],
  readOnly: [() => Object.defineProperty(O, 2, { value: 'r', writable: false, configurable: true }), () => { delete O[2]; }]
};
function all() { var r = ''; for (var n in steps) { var v = run(n); if (v !== plain[n]) r += n + '=' + v + ' '; } return r; }
for (var c in changes) for (var again = 0; again < 2; again++) {
  var error = '';
  if (!again) fresh();
  try { changes[c][0](); } catch (e) { error = e.name; }
  var during = all(), twice = all();
  try { changes[c][1](); } catch (e) { error += e.name; }
  var after = all();
  if (!again || during !== twice || after) out.push(c + ' ' + error + ' ' + during + (twice === during ? '' : ' | ' + twice) + ' | ' + after);
}
// in the middle of a loop, by a function the loop calls
function middle(l, f) { var r = ''; for (var i = 0; i < 6; i++) { if (i === 3) f(); var [a, b] = [l[0], l[1]]; r += a + b; for (var x of l) r += x; r += l.slice(1).length + show([...l]); } return r; }
for (var i = 0; i < 130; i++) middle(list, () => 0);
for (var c of ['iterator', 'next', 'returnOnObject', 'constructor', 'species', 'harmless']) { log = ''; var r = middle(list, changes[c][0]); changes[c][1](); out.push('middle ' + c + ' ' + r + ' ' + log.length + ' ' + middle(list, () => 0)); }
// one that stays, and others beside it
A[Symbol.iterator] = other; O.more = 1;
out.push('stays ' + all()); A[Symbol.iterator] = values; delete O.more; out.push('gone ' + all());
Object.freeze(A); out.push('frozen ' + all());
Object.preventExtensions(I); out.push('fixed ' + all());
out.text;
