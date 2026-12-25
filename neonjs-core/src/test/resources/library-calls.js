// Builtins called directly by compiled code, with receivers and builtins of every kind: copies of arrays, exec and match, split, Reflect.get
var out = [];
function show(v) {
  if (Array.isArray(v)) { var s = []; for (var i = 0; i < v.length && i < 9; i++) s.push(i in v ? show(v[i]) : '_'); return v.constructor.name + v.length + '[' + s + ']' + (v.groups ? JSON.stringify(v.groups) : '') + ('index' in v ? '@' + v.index : ''); }
  if (ArrayBuffer.isView(v)) return v.constructor.name + '[' + Array.prototype.join.call(v) + ']' + v.byteOffset + '/' + v.buffer.byteLength;
  return v instanceof Error ? v.name : Object.is(v, -0) ? '-0' : typeof v === 'string' ? '"' + v + '"' : typeof v === 'object' && v ? JSON.stringify(v) : String(v);
}
// (no loop of it iterates: the changes are to iterators too)
function run(name, f, cases, change) {
  var r, i, k, call = (c, what) => { try { r = f(c[0], c[1], c[2]); } catch (e) { r = e; } if (what !== null) out.push(name + what + ' ' + show(r)); };
  for (k = 0; k < cases.length; k++) for (i = 0; i < 30; i++) call(cases[k], i === 29 ? '' : null);
  for (k = 0; k < cases.length; k++) call(cases[k], ', all warm');
  for (i = 0; change && i < change.length; i++) {
    change[i][1]();
    for (k = 0; k < cases.length; k++) call(cases[k], ', ' + change[i][0]);
    change[i][2]();
    call(cases[0], ', back');
  }
}
class Sub extends Array { }
var holes = [1, , 3], floats = [1.5, -0, NaN], own = [1, 2], notSpread = [1, 2], sparse = [], pattern = Object.freeze(/a/g), odd = /a/g, args = (function () { return arguments; })(1, 2);
own.constructor = { [Symbol.species]: function (n) { this.n = n; } }; notSpread[Symbol.isConcatSpreadable] = false; sparse[3000] = 1; sparse.length = 4;
var grown = []; for (var i = 0; i < 40; i++) grown.push(i * 0.5);
var define = (o, k, d) => { var had = Object.getOwnPropertyDescriptor(o, k); return [() => Object.defineProperty(o, k, { configurable: true, ...d }), () => had ? Object.defineProperty(o, k, had) : delete o[k]]; };
var iterators = Object.getPrototypeOf([][Symbol.iterator]());
var arrays = [
  ['an element in the prototype', ...define(Array.prototype, 1, { value: 'P', writable: true })],
  ['another constructor', ...define(Array.prototype, 'constructor', { value: function (n) { this.made = n; }, writable: true })],
  ['another species', ...define(Array, Symbol.species, { value: Sub })],
  ['arrays not spread', ...define(Array.prototype, Symbol.isConcatSpreadable, { value: false })],
  ['objects not spread', ...define(Object.prototype, Symbol.isConcatSpreadable, { get() { return !Array.isArray(this); } })],
  ['another iterator', ...define(Array.prototype, Symbol.iterator, { value: function* () { yield this.length; }, writable: true })],
  ['another next', ...define(iterators, 'next', { value: (n => function () { var r = n.call(this); return r.done ? r : { value: [r.value] }; })(iterators.next), writable: true })],
];
var lists = [[1, 2, 3], ['a', {}, null], [], holes, floats, grown, Sub.from([1, 2]), own, notSpread, sparse, Object.freeze([1])];
run('concat', (a, b) => a.concat(b), lists.map((a, i) => [a, lists[(i * 3 + 1) % lists.length]]).concat([[[1], 5], [[1], 'ab'], [[1.5], undefined], [holes, args], [[1], { length: 1, 0: 1, [Symbol.isConcatSpreadable]: true }], [args, 1]]), arrays);
run('concat of nothing', a => a.concat(), [[[1, 2]], [holes]], arrays.slice(1, 4));
run('slice', a => a.slice(), lists.map(a => [a]).concat([['abc'], [args]]), arrays);
run('slice of some', (a, i, j) => a.slice(i, j), [[[1, 2, 3], 1, 2], [[1, 2, 3], -2, undefined], [floats, 0, 2], [holes, 1, 9], [[1, 2], 2, 1], [grown, 38, 60]], arrays.slice(0, 3));
run('Array.from', a => Array.from(a), lists.map(a => [a]).concat([['ab'], [args], [new Set([1])]]), arrays);
var regexps = [
  ['another exec', ...define(RegExp.prototype, 'exec', { value: () => null, writable: true })],
  ['another match', ...define(RegExp.prototype, Symbol.match, { value: s => 'm' + s, writable: true })],
  ['other flags', ...define(RegExp.prototype, 'flags', { get: () => 'g' })],
  ['not global', ...define(RegExp.prototype, 'global', { get: () => false })],
];
odd.lastIndex = { valueOf() { out.push('valueOf'); return 0; } };
var res = [[/(\d+)-(\d+)/, '10-20'], [/(\d+)-(\d+)/g, '1-2 3-4'], [/(?<x>a)|b/, 'b'], [/x*/g, 'axa'], [/a/y, 'ba'], [pattern, 'bab'], [odd, 'aa'], [/a/, 'none'], [new (class R extends RegExp { })('a', 'g'), 'aa'], [/(a)/d, 'ba'], [/a/g, { toString: () => 'xa' }]];
run('exec', (r, s) => r.exec(s), res, regexps);
run('lastIndex', (r, s) => { r.lastIndex = 1; var m = r.exec(s); return [m, r.lastIndex]; }, [[/a/g, 'aaa'], [/a/y, 'aba'], [/a/, 'aa'], [/a/g, 'a']]);
run('match', (r, s) => s.match(r), res.concat([['a', 'ba'], [undefined, 'a'], [{ [Symbol.match]: s => s + '!' }, 'q']]), regexps.filter(c => c[0] !== 'other flags')); // (a match that never ends, there)
run('split', (a, b) => a.split(b), [['a,b,c', ','], ['', ','], ['abc', ''], ['a--b-c', '--'], [',,', ','], ['abc', undefined], ['abc', 'x'], ['a1b2', /\d/], ['a,b', { [Symbol.split]: s => [s] }], [{ toString: () => 'p,q', split: String.prototype.split }, ',']]);
run('split, some', (a, b, n) => a.split(b, n), [['a,b,c', ',', 2], ['a,b,c', ',', 0], ['a,b', ',', -1], ['a,b', ',', '1']]);
run('Reflect.get', (o, k) => Reflect.get(o, k), [[{ a: 1 }, 'a'], [{ get a() { return this === undefined; } }, 'a'], [Object.create({ a: 2 }), 'a'], [[4, 5], 1], [[4, 5], 'length'], [holes, 1], [new Proxy({}, { get: (t, k) => 'proxy ' + String(k) }), 'z'], [{}, 'none'], [Object.create(null), 'x'], [[1], Symbol.iterator], [new String('ab'), 1], [5, 'a'], [{ '[object Object]': 6 }, {}], [run, 'name'], [new Uint8Array([7]), 0]],
  [['one inherited', ...define(Object.prototype, 'none', { get() { return typeof this; } })]]);
run('Reflect.get, unused', o => { Reflect.get(o, 'a'); return 'done'; }, [[{ a: 1 }], [{ get a() { throw new TypeError(); } }]]);
run('typed slice', (a, i, j) => a.slice(i, j), [[new Uint8Array([1, 2, 3, 250]), 1, 3], [new Float64Array([1.5, -0, NaN]), 0, 9], [new Int16Array(new Uint8Array([1, 2, 3, 4, 5, 6]).buffer, 2, 2), -1, undefined], [new BigInt64Array([1n, -2n]), 1, 2], [new (class Q extends Uint8Array { })(4), 1, 2], [new Uint8Array(2), 2, 0], [new Float32Array([1.5]), 0, 1]]);
run('typed slice, shorter by then', f => { var b = new ArrayBuffer(8, { maxByteLength: 16 }), a = f(b); a.fill(7); return a.slice({ valueOf() { b.resize(4); return 1; } }, 7); }, [[b => new Uint8Array(b)], [b => new Uint8Array(b, 0, 8)], [b => new Uint8Array(b, 0, 4)]]);
run('description', s => s.description, [[Symbol('q')], [Symbol()], [Symbol('')], [Symbol.iterator], [{ description: 1 }], ['text'], [Object(Symbol('w'))]], [['another getter', ...define(Symbol.prototype, 'description', { get() { return 'D' + String(this); } })]]);
var a1 = [1, 2], c1 = a1.concat([3]); a1[0] = 9; c1.push(4); out.push(show(a1) + show(c1)); function two() { return [a1.slice(), a1.slice()]; } for (var i = 0; i < 40; i++) var [t1, t2] = two(); t1[0] = 'x'; out.push(show(t2));
out.join('\n')
