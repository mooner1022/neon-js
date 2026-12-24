// arguments given as lists, the builtins that read them where they are, URI escapes, and a.at(k)
var out = []; function log() { out.push(Array.prototype.map.call(arguments, show).join(' ')); }
function show(v) { return typeof v === 'string' ? JSON.stringify(v) : Object.is(v, -0) ? '-0' : Array.isArray(v) ? '[' + v.map(show) + ']' : typeof v === 'object' && v !== null ? Object.prototype.toString.call(v) : String(v); }
function attempt(f) { try { return f(); } catch (e) { return e instanceof Error ? e.name : 'thrown ' + e; } }
(function () {
  function text(l) { return String.fromCharCode.apply(null, l); } function spread(l) { return String.fromCharCode(...l); }
  function max(l) { return Math.max.apply(null, l); } function min(l) { return Math.min.apply(Math, l); } function most(l) { return Math.max(...l); } function least(l) { return Math.min(...l); }
  function count() { return arguments.length + ':' + Array.prototype.map.call(arguments, show); } function all(l) { return count.apply(null, l); } function reflect(l) { return Reflect.apply(count, null, l); }
  function long(n) { var a = []; for (var i = 0; i < n; i++) a.push(i * 0.5); return a; }
  var types = [Int8Array, Uint8Array, Uint8ClampedArray, Int16Array, Uint16Array, Int32Array, Uint32Array, Float32Array, Float64Array], bytes = [72, 105, 33, 255, 0, -1, 200, 65.7];
  var lists = types.map(T => new T(bytes)).concat([bytes, [], [65], [66, 67], [65, '66', null, undefined, true, { valueOf() { return 67; } }], [1e10 + 65, -65471, NaN, Infinity, 65.9], [-0, 0], [0, -0], [NaN, 1], [1, NaN],
    [3, , 5], long(40), new Float64Array([-0, 0]), new Float64Array([0, -0]), new Float32Array([NaN, 2]), new Uint8Array(8).fill(66).subarray(2, 6), new Uint16Array([1, 2, 0x20AC, 0xD83D, 0xDE00]).subarray(2),
    { length: 2, 0: 65, 1: 66 }, { length: 0 }, { length: 3, 1: 70 }]);
  for (var k = 0; k < 60; k++) for (var l of lists) { text(l); max(l); min(l); all(l); if (l[Symbol.iterator]) { spread(l); most(l); least(l); } }
  for (l of lists) log(text(l), max(l), min(l), all(l), reflect(l), l[Symbol.iterator] ? [spread(l), most(l), least(l)] : 'none');
  log(attempt(() => text(new BigInt64Array(2))), attempt(() => max(new BigUint64Array(1))), attempt(() => max([1, 2n])), attempt(() => text([1, Symbol()])), attempt(() => text(5)), text(null), max(undefined), attempt(() => max({ length: 1e9 })));
  // few enough to be spread in place
  function eight(a, b, c, d, e, f, g, h) { return [Math.max(a, b, c, d, e, f, g, h), Math.min(h, g, f, e, d, c, b, a), Math.min(a, b, c, d, e)]; } function twice(l) { return [Math.min(...l), Math.max(...l), Math.max(0.5, ...l), Math.min(...l, ...l)]; }
  var asked = []; function asks(k) { return { valueOf() { asked.push(k); return k; } }; }
  for (k = 0; k < 300; k++) { eight(k, 2, 3, 4, 5, 6, 7, -k); twice([3, k, 1, 2]); twice([k, 1, 1.5]); }
  log(eight(1, 2, 3, 4, 5, 6, 7, 8), eight(1, 2, 3, NaN, 5, 6, 7, 8), eight(-0, 0, 0, 0, 0, -0, 0, 0), eight(asks(1), asks(2), asks(3), asks(4), asks(5), asks(6), asks(7), asks(8)), asked); asked = [];
  log(twice([3, 1, 2, 4]), twice([]), twice([1]), twice([-0, 0]), twice([3, NaN, 1]), twice(['3', 1, null]), twice([asks(3), asks(1), 2]), asked, twice([1, , 2]), twice(bytes), twice('4217')); asked = [];
  log(attempt(() => twice([1, 2, 3n, asks(9)])), attempt(() => twice([asks(1), Symbol(), asks(9)])), asked);
  // elements and lengths that run code, in their order
  var order = []; var got = { get length() { order.push('length'); return 2; }, get 0() { order.push(0); return 1; }, get 1() { order.push(1); return 5; } };
  log(max(got), order); order = []; log(text(got), order);
  var hole = [1, , 3]; Array.prototype[1] = 9; log(all(hole), max(hole), text(hole).length); delete Array.prototype[1]; log(all(hole), max(hole));
  var gone = new Uint8Array([1, 2]); structuredCloneOr(gone); log(all(gone), max(gone), text(gone));
  function structuredCloneOr(a) { a.buffer.transfer(); }
  class Sub extends Array {} log(text(Sub.of(72, 73)), max(Sub.of(1, 2)), all(Sub.of(1, 'a')));
  var frozen = Object.freeze([7, 8]); log(all(frozen), max(frozen)); var rope = 'ab'; rope += out.length > 0 ? 'cd'.repeat(20) : ''; log(all([rope, rope + 'x']));
  var big = new Uint8Array(20000).fill(97); log(text(big).length, spread(big) === 'a'.repeat(20000), max(big), min(long(9000)), max(long(9000)));
  // push, and functions of the program
  var p = [1]; Array.prototype.push.apply(p, new Int8Array([2, 3])); Array.prototype.push.apply(p, [4, , 'x']); p.push(...long(3)); log(p, p.length);

  function enc(s) { return encodeURIComponent(s); } function encu(s) { return encodeURI(s); } function dec(s) { return decodeURIComponent(s); } function decu(s) { return decodeURI(s); }
  var texts = ['', 'abc', 'a b&c', 'x=1;y=2?z/#@:+$,', "-_.!~*'()", '\u00e9t\u00e9', '\u20ac 5', '\ud83d\ude00!', '\u0000\u007f\u0080\u07ff\u0800\uffff', '%', '%41', '100%', '\ud83d', '\ude00', 'a\ud83db', '\ud83d\ud83d', 'a'.repeat(50) + ' ', '\u20ac'.repeat(40), ' '.repeat(5000)];
  var escaped = ['', 'abc', '%41%20b', '%C3%A9', '%E2%82%AC', '%F0%9F%98%80', '%23%24%26%2b%2C%2F%3a%3B%3D%3f%40', '%', '%4', '%4g', '%g4', 'ab%', '%C3', '%C3%41', '%80', '%C0%80', '%E0%80%80', '%ED%A0%80', '%F4%90%80%80', '%F8%88%80%80%80', '%c3%a9%C3%A9', '%E2%82', '%F0%9F%98', '%00', '%7F', '\u20ac%20', '%25', 'x'.repeat(30) + '%20' + 'y'.repeat(9), '%\uff10\uff11'];
  for (k = 0; k < 40; k++) { for (var t of texts) { attempt(() => enc(t)); attempt(() => encu(t)); } for (t of escaped) { attempt(() => dec(t)); attempt(() => decu(t)); } }
  for (t of texts) { var e = attempt(() => enc(t)), u = attempt(() => encu(t)); log(e.length > 200 ? e.length : e, u.length > 200 ? u.length : u, attempt(() => dec(e) === t), attempt(() => decu(u) === t)); }
  for (t of escaped) log(t, attempt(() => dec(t)), attempt(() => decu(t)));
  log(enc(), enc(null), enc(12.5), attempt(() => enc(Symbol())), attempt(() => enc({ toString() { throw 1; } })), dec(), dec(7));

  function last(a) { return a.at(-1); } function first(a) { return a.at(0); } function third(a) { return a.at(2); } function back(a) { return a.at(-3); } function odd(a) { return [a.at(-0), a.at(1.5), a.at(-1.5), a.at(NaN), a.at(1e9), a.at(-1e9), a.at()]; }
  function sumLast(a, n) { var s = 0; for (var i = 0; i < n; i++) { s += a.at(-1); a[a.length - 1] = i; } return s; } function drain(a) { var s = 0; while (a.at(-1) !== undefined) s += a.pop(); return s; }
  var some = [[1, 2, 3], [1.5, 2, 2.5, 4], ['a', 'b', 'c'], [{}, 1, 'z', null]];
  for (k = 0; k < 300; k++) for (var a of k < 100 ? [some[0]] : some) { last(a); first(a); third(a); back(a); odd(a); sumLast([k, 1], 6); }
  for (a of some.concat([[], [1], [1, 2], [, 2, ,], new Array(3), new Uint8Array([4, 5, 6]), 'text', { at(k) { return 'own ' + k; } }, long(9)])) log(last(a), first(a), third(a), back(a), odd(a));
  log(sumLast([1, 2], 40), drain(long(12)), drain([]), attempt(() => last(null)), attempt(() => last({})));
  Array.prototype[2] = 'proto'; log(last([1, 2, ,]), third([1])); delete Array.prototype[2]; var at = Array.prototype.at; Array.prototype.at = function (k) { return 'mine'; }; log(last([1]), third(some[0])); Array.prototype.at = at; log(last([1, 2]), third(some[0]));

  // numbers compared alone, of arrays that change what they hold
  function sift(h) { var i = 0; for (;;) { var c = 2 * i + 1; if (c >= h.length) break; if (c + 1 < h.length && h[c + 1] < h[c]) c++; if (h[i] <= h[c]) break; var t = h[i]; h[i] = h[c]; h[c] = t; i = c; } return h; }
  function equal(a, b, v) { var n = 0; for (var i = 0; i < a.length; i++) { if (a[i] === b[i]) n++; if (a[i] === 3) n += 10; if (a[i] < v) n += 100; if (b[i] != -0) n += 1000; } return n; }
  for (k = 0; k < 200; k++) { sift([9, 1, 2, 3, 4, 5]); equal([1, 2, 3], [1, 3, 3], 2); }
  log(sift([9, 1, 2, 3, 4, 5]), sift([9.5, 1, 2]), sift(['b', 'a']), sift([3, NaN, 1]), sift([1, -0, 0]), equal([1, 2, 3], [1, 3, 3], 2), equal([0, -0, NaN], [-0, 0, NaN], 0), equal([1, 'x', null], [1, 'x', null], 1), equal([2147483648, 3.5], [2147483648, 3.5], 1e10));
})();
out.join('\n');
