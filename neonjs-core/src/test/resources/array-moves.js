// Array builtins that move or look at the elements at once (JSArray.movable, onlyDense): on arrays of every kind, the
// same results as the specification's steps, which a copy written here takes one by one.
var out = [];
function str(v) { return typeof v === 'string' ? JSON.stringify(v) : Object.is(v, -0) ? '-0' : typeof v === 'object' && v !== null ? (Array.isArray(v) ? desc(v) : 'obj') : typeof v === 'symbol' ? 'sym' : typeof v === 'bigint' ? v + 'n' : String(v); }
function desc(a) { if (!Array.isArray(a)) return str(a); var r = [], n = Math.min(a.length, 40); for (var i = 0; i < n; i++) r.push(Object.prototype.hasOwnProperty.call(a, i) ? str(a[i]) : i in a ? '^' + str(a[i]) : '_'); return '[' + r.join(' ') + ']' + a.length + (Object.isExtensible(a) ? '' : '!') + (Object.keys(a).length > n ? '+' : ''); }
function ints(n) { var a = []; for (var i = 0; i < n; i++) a.push(i * 3 % 17); return a; }
var o1 = {}, sy = Symbol('s'), rope = 'left-' + out.length; rope += '-right'.repeat(20);
var makers = {
  empty: function () { return []; }, one: function () { return [1]; }, ints: function () { return ints(9); }, mixed: function () { return [1, 'a', null, undefined, NaN, -0, o1, sy, 5n, true, 'a', 0, rope]; },
  holes: function () { return [1, , 3, , , 6]; }, tail: function () { var a = [1, 2]; a.length = 5; return a; }, allHoles: function () { return new Array(4); }, tailHole: function () { return [1, 2, , ]; },
  big: function () { return ints(70); }, frozen: function () { return Object.freeze([1, 2, 3]); }, sealed: function () { return Object.seal([1, 2, 3]); }, fixed: function () { return Object.preventExtensions([1, 2, 3]); }, fixedHoles: function () { return Object.preventExtensions([1, , 3]); },
  roLength: function () { return Object.defineProperty([1, 2, 3], 'length', { writable: false }); }, getter: function () { return Object.defineProperty([1, 2, 3], 1, { get: function () { return 'g'; }, set: function (v) { out.push('set ' + str(v)); }, configurable: true, enumerable: true }); },
  props: function () { var a = [1, 2, 3]; a.x = 1; a[-1] = 2; return a; }, sparse: function () { var a = [1, 2]; a[5000] = 'far'; return a; }, proto: function () { var a = [1, , 3]; Object.setPrototypeOf(a, { 1: 'p', __proto__: Array.prototype }); return a; }, sub: function () { class A extends Array {} return A.from([1, 2, 3]); },
  species: function () { var a = [1, 2, 3, 4]; a.constructor = { [Symbol.species]: function (n) { return { made: n }; } }; return a; }, nested: function () { return [1, [2, 3], [[4]], [], [, 5]]; }, spread: function () { var a = [1, 2]; a[Symbol.isConcatSpreadable] = false; return a; }, like: function () { return { length: 3, 0: 'x', 2: 'z' }; }, spreadLike: function () { return { length: 3, 0: 'x', 2: 'z', [Symbol.isConcatSpreadable]: true }; }
};
var args = {
  fill: [['f'], ['f', 1], ['f', 1, 3], ['f', -2], ['f', 2, 100], ['f', 5, 1], []], includes: [[1], ['a'], [NaN], [undefined], [], [0], [o1], [sy], [5n], [true], ['g'], [3, 2], [3, -1], [undefined, 2], [undefined, 100], ['left-0' + '-right'.repeat(20)]], indexOf: [[1], ['a'], [NaN], [undefined], [], [-0], [o1], [sy], [5n], [true], ['g'], [3, 1], [3, -1], [3, Infinity], [1, -Infinity], ['p'], ['left-0' + '-right'.repeat(20)]],
  reverse: [[]], shift: [[]], pop: [[]], unshift: [[], ['u'], [1, 2, 3], ints(80)], push: [['q'], [1, 2]], slice: [[], [1], [1, 3], [-2], [0, -1], [3, 1], [0, 100]], splice: [[], [1], [1, 1], [0, 2, 'i'], [1, 0, 'i', 'j'], [1, 2, 'i', 'j', 'k'], [-1, 1], [100, 1, 'e'], [0, 100], [2, NaN, 'n'], [1, 1].concat(ints(90))], concat: [[], [9], [[7, , 8]], [[], [1], 2, [[3]]], [makers.spread()], [makers.like()], [makers.spreadLike()], [makers.sparse()], [makers.proto()], [makers.getter()], ['str', null]], flat: [[], [0], [1], [2], [Infinity]], join: [[], ['-']]
};
function check(m, name, a) {
  var x = makers[name](), r, f = Array.prototype[m];
  try { r = f.apply(x, a); r = r === x ? 'same' : str(r); } catch (e) { r = e.name; }
  return r + ' > ' + desc(x);
}
function round() { var h = 0, first = []; Object.keys(args).forEach(function (m) { Object.keys(makers).forEach(function (n) { if (m === 'concat' && n === 'sparse') return; args[m].forEach(function (a) { var s = check(m, n, a); for (var i = 0; i < s.length; i++) h = (h * 31 + s.charCodeAt(i)) | 0; first.push(m + ' ' + n + '(' + a.length + ') ' + s); }); }); }); return [h, first]; }
var all = round(); out.push('all ' + all[0]); all[1].forEach(function (s, i) { if (i % 7 === 0) out.push(s); }); out.push('again ' + (round()[0] === all[0]));
// an index on a prototype is seen by all of them
Array.prototype[1] = 'P'; var with1 = round()[0]; delete Array.prototype[1]; Object.prototype[2] = 'O'; var with2 = round()[0]; delete Object.prototype[2]; out.push('protos ' + with1 + ' ' + with2 + ' ' + (round()[0] === all[0]));
Object.defineProperty(Array.prototype, 3, { set: function (v) { out.push('setter ' + str(v)); }, get: function () { return 'G'; }, configurable: true }); out.push([check('unshift', 'one', [7, 8, 9]), check('fill', 'allHoles', ['f']), check('splice', 'one', [0, 0, 1, 2, 3]), check('reverse', 'allHoles', []), check('includes', 'allHoles', ['G'])].join(' / ')); delete Array.prototype[3];
// the array changed by the conversion of an argument, or by the constructor of the result
function changing(m, a, how) { var x = ints(6), arg = { valueOf: function () { how(x); return 1; } }; var r; try { r = x[m].apply(x, a.map(function (v) { return v === '@' ? arg : v; })); } catch (e) { r = e.name; } return m + ' ' + (r === x ? 'same' : str(r)) + ' > ' + desc(x); }
[function (x) { x.length = 2; }, function (x) { x.push(1, 2, 3); }, function (x) { Object.freeze(x); }, function (x) { x[2000] = 1; x.length = 7; }, function (x) { delete x[3]; }, function (x) { x.length = 0; }].forEach(function (how) {
  out.push([['fill', ['f', '@']], ['fill', ['f', 0, '@']], ['includes', [undefined, '@']], ['indexOf', [3, '@']], ['slice', ['@']], ['slice', [0, '@']], ['splice', ['@', 2, 'n']], ['splice', [0, '@', 'n']]].map(function (t) { return changing(t[0], t[1], how); }).join(' | '));
});
function ctor(how) { var x = ints(6); x.constructor = { [Symbol.species]: function (n) { how(x); return new Array(n); } }; return ['slice', 'splice', 'concat'].map(function (m) { var r; try { r = x[m](1, 2, 'q'); } catch (e) { r = e.name; } return str(r) + desc(x); }).join(' | '); }
out.push(ctor(function (x) { x.length = 3; })); out.push(ctor(function (x) { x.unshift('new'); })); out.push(ctor(function (x) { delete x[0]; }));
// a model of the elements against the builtins, for a long run of changes
var seed = 7; function rnd(n) { seed = (seed * 1103515245 + 12345) & 0x7fffffff; return (seed >> 8) % n; }
function model(steps) {
  var a = [], m = [];   // m: what a should hold, changed element by element
  for (var s = 0; s < steps; s++) {
    var k = rnd(10), v = rnd(5) ? rnd(100) : 'v' + rnd(9), at = rnd(m.length + 1), del = rnd(4), r, q;
    if (k < 3) { a.push(v); m[m.length] = v; }
    else if (k === 3) { r = a.shift(); q = m[0]; for (var i = 1; i < m.length; i++) m[i - 1] = m[i]; if (m.length) m.length--; if (r !== q) return 'shift ' + s; }
    else if (k === 4) { a.unshift(v, s); for (var i = m.length - 1; i >= 0; i--) m[i + 2] = m[i]; m[0] = v; m[1] = s; }
    else if (k === 5) { r = a.splice(at, del, v); q = []; var t = []; for (var i = 0; i < m.length; i++) if (i < at) t[i] = m[i]; else if (i < at + del) q[q.length] = m[i]; t[t.length] = v; for (var i = at + del; i < m.length; i++) t[t.length] = m[i]; m = t; if (r.join() !== q.join()) return 'splice ' + s; }
    else if (k === 6) { a.reverse(); for (var i = 0, j = m.length - 1; i < j; i++, j--) { q = m[i]; m[i] = m[j]; m[j] = q; } }
    else if (k === 7) { q = -1; for (var i = 0; i < m.length; i++) if (m[i] === v) { q = i; break; } if (a.indexOf(v) !== q || a.includes(v) !== (q >= 0)) return 'indexOf ' + s; }
    else if (k === 8) { r = a.concat(a.slice(at), v); if (r.length !== 2 * m.length - at + 1 || r[m.length] !== (at < m.length ? m[at] : v)) return 'concat ' + s; }
    else { a.fill(v, at, at + del); for (var i = at; i < Math.min(at + del, m.length); i++) m[i] = v; }
    if (a.length !== m.length) return 'length ' + s; if (s % 16 === 0) for (var i = 0; i < m.length; i++) if (a[i] !== m[i]) return 'element ' + s + ' ' + i;
    if (m.length > 200) { a.length = 20; m.length = 20; }
  }
  return 'ok ' + a.length;
}
out.push(model(300)); out.push(model(20000)); var many = new Array(100000).fill(0).fill(1, 5, 9000); out.push(many.length + ' ' + many.indexOf(1) + ' ' + many.lastIndexOf(1) + ' ' + many.includes(2) + ' ' + many.reverse().indexOf(1));
if (typeof print === 'function') print(out.join('\n')); else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
