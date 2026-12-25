// Reads where there is no element: past the end of an array, a typed array or a string, before its start, at a hole; compiled
// code gives undefined there in place, and goes on with elements as if there were no such reads
var out = [];
function show(v) { return typeof v === 'string' ? "'" + v + "'" : Object.is(v, -0) ? '-0' : typeof v === 'bigint' ? v + 'n' : v instanceof Error ? v.name : v && typeof v === 'object' ? '{' + Object.keys(v).join('.') + '}' : String(v); }
// f of each of the cases, again and again: the first and the last round's results
function run(name, f, cases, rounds) {
  var line, r, i, k, n = rounds || 30;
  for (i = 0; i < n; i++) {
    line = [];
    for (k = 0; k < cases.length; k++) { try { r = f.apply(null, cases[k]); } catch (e) { r = e; } line.push(Array.isArray(r) ? '[' + r.map(show).join() + ']' : show(r)); }
    if (i === 0 || i === n - 1) out.push(name + ' ' + line.join(' '));
  }
}
// one function for each kind of array: what it saw is its own
var kinds = {
  numbers: () => [3, 4.5, -1, 0, 7], ints: () => [1, 2, 3, 4, 5], boxed: () => ['a', '', null, undefined, { x: 1 }, 0, 7], mixed: () => [1, 'x', 2.5, false, {}],
  holes: () => [1, , 3, , 5], room: () => new Array(5), grown: () => { var a = []; for (var i = 0; i < 6; i++) a.push(i * 1.5); return a; }, empty: () => [], far: () => { var a = [1]; a[5] = 2; return a; },
  sparse: () => { var a = [1, 2]; a[5000000] = 3; return a; }, frozen: () => Object.freeze([1, 2, 3]), named: () => { var a = [1, 2, 3]; a['-1'] = 'n'; a['1.5'] = 'h'; return a; },
  u8: () => new Uint8Array([1, 0, 255]), f64: () => new Float64Array([1.5, -0, NaN]), i32: () => new Int32Array([1, -2, 3]).subarray(1), i64: () => new BigInt64Array([1n, 0n, -5n]), f32: () => new Float32Array(new ArrayBuffer(24), 8, 3),
  text: () => 'ab c', none: () => '', rope: () => { var s = 'q'; for (var i = 0; i < 3; i++) s += i; return s; }, args: () => (function () { return arguments; })(1, 2, 3), like: () => ({ 0: 'a', 1: 0, length: 2 }),
};
var keys = [0, 1, 2, 3, 5, 6, 40, -1, -2, 1.5, -0, NaN, 4294967295, 2147483648, Infinity];
for (var name in kinds) {
  var make = kinds[name], text = k => new Function('a', 'i', 'j', k + '/*' + name + '*/');
  // only indices within and past the end, then any key
  for (var set of [keys.slice(0, 7), keys, [0, 1, '1', 'length', '01', 9, null, undefined, true].concat(typeof make() === 'object' ? [{ toString() { return '2'; } }] : [])]) {
    var cases = set.map(k => [make(), k, 0]), id = name + ' ' + set.length;
    run(id + ' value', text('return a[i];'), cases);
    run(id + ' or', text('return a[i] || 0;'), cases);
    run(id + ' nullish', text('return a[i] ?? -1;'), cases);
    run(id + ' undefined', text('return a[i] === undefined ? "none" : a[i];'), cases);
    run(id + ' kept', text('var x = a[i]; if (x !== undefined) { j = x; } return [x, j];'), cases);
    run(id + ' null', text('var x = a[i]; if (x == null) return typeof x; return x;'), cases);
    run(id + ' not', text('return !a[i] ? 1 : a[i] && 2;'), cases);
    run(id + ' sum', text('return a[i] + 1;'), cases);
    run(id + ' bits', text('return a[i] | 0;'), cases);
    run(id + ' compared', text('return [a[i] > 1, a[i] < "b", a[i] >= "a", a[i] === "b", a[i] !== a[i + 1], a[i] == a[i], a[i] === a[i]].map(Number).join("") | 0;'), cases);
    run(id + ' optional', text('return a[i]?.x;'), cases);
    run(id + ' typeof', text('return typeof a[i] === "undefined" ? 1 : typeof a[i];'), cases);
    run(id + ' set', text('var o = {}; o[i] = a[i]; return o[i];'), cases);
  }
}

// loops that end where there is no element
run('until undefined', function (a) { var n = 0, x; for (var i = 0; (x = a[i]) !== undefined; i++) n += x; return [n, i]; }, [[[1, 2, 3.5]], [[]], [[1, 2]], [[4, undefined, 5]]]);
run('until falsy', function (a) { var i = 0, n = 0; while (a[i]) n += a[i++]; return [n, i]; }, [[[1, 2, 3.5]], [[]], [[1, 0, 2]]]);
run('until falsy of objects', function (a) { var i = 0, n = 0, x; while (x = a[i++]) n += x.v; return [n, i]; }, [[[{ v: 1 }, { v: 2 }]], [[]], [[{ v: 1 }, null, { v: 2 }]]]);
run('digits', function (s) { var i = 0, n = 0; while (s[i] >= '0' && s[i] <= '9') n = n * 10 + (s.charCodeAt(i++) - 48); return [n, i, s[i]]; }, [['12'], ['34x'], [''], ['x'], ['007 ']]);
run('letters', function (s) { var i = -1, w = '', c; do { c = s[++i]; if (c === '-') continue; if (c !== undefined) w = c + w; } while (c !== undefined); return [w, i]; }, [['ab-c'], [''], ['-'], ['\u0000x']]);
run('before', function (s) { var n = 0; for (var i = 0; i <= s.length; i++) if (s[i - 1] === '\\' || s[i - 1] !== s[i]) n += i; return n; }, [['a\\bb'], [''], ['\\\\'], ['aa']]);
run('two ends', function (s, i, j) { return [s.charAt(i) === s.charAt(j), s.charAt(i) !== s.charAt(j), s.charAt(i) == s.charAt(j), s[i] === s[j], s[i] != s[j], s[i] === s.charAt(j), s[i] < s[j], s[i] >= s[j]].map(Number).join(''); },
  [['abba', 0, 3], ['abba', 1, 3], ['abba', 4, 7], ['abba', 3, 9], ['abba', 9, 0], ['abba', -1, 9]]);
run('neighbours', function (a) { var n = 0; for (var i = 0; i < a.length; i++) n += (a[i - 1] || 0) - (a[i + 1] || 0) * 2; return n; }, [[[1, 2, 3]], [[1.5]], [[]], [[1, , 3]]]);
run('counts', function (n) { var c = [], i; for (i = 0; i < n; i++) c[i * 7 % 5] = (c[i * 7 % 5] || 0) + 1; return c; }, [[3], [20], [0]]);
run('memo', function (n) { var m = []; function fib(k) { return m[k] !== undefined ? m[k] : m[k] = k < 2 ? k : fib(k - 1) + fib(k - 2); } return [fib(n), m.length]; }, [[1], [30], [2]]);
run('memo in room', function (n) { var m = new Array(n + 1); function fib(k) { if (m[k]) return m[k]; return m[k] = k < 2 ? k : fib(k - 1) + fib(k - 2); } return [fib(n), m.length]; }, [[1], [30], [2]]);
run('hash words', function (n) { var w = [], i; for (i = 0; i < n; i++) w[i >> 2] = (w[i >> 2] || 0) | (i * 37 & 255) << (i % 4) * 8; return w; }, [[0], [5], [40]]);
run('added to', function (n) { var a = [], i; for (i = 0; i < n; i++) { a[i & 3] += 1; a[i & 7] = a[i & 7] ?? i; } return a; }, [[2], [30]]);
run('grid', function (g) { var n = 0; for (var y = 0; y < g.length; y++) for (var x = 0; x < g[y].length; x++) for (var d = -1; d < 2; d++) if (g[y + d]?.[x + d]) n += g[y + d][x + d]; return n; }, [[[[1, 0], [0, 1]]], [[[1, 2, 3], [4], [5, 6]]], [[]]]);
run('tokens', function (n) { var p = { toks: [], i: 0, peek() { return this.toks[this.i]; }, next() { return this.toks[this.i++]; } }, s = 0, t; for (var i = 0; i < n; i++) p.toks.push({ k: i % 3, v: i }); while (p.peek() && p.peek().k < 3) s += p.next().v; return [s, p.next(), p.i]; }, [[0], [1], [25]]);
run('in a handler', function (a) { var i = 0, n = 0; for (;;) try { var x = a[i++]; if (x === undefined) break; if (x > 3) throw x; n += x; } catch (e) { n -= e; } return [n, i]; }, [[[1, 2, 5]], [[]], [[9, 1]]]);
run('generator', function (a) { function* g() { var i = 0, x; while ((x = a[i++]) !== undefined) yield x * 2; } return [...g()]; }, [[[1, 2, 5]], [[]]]);
run('through functions', function (a, i) { var at = (b, k) => b[k], or = (b, k, d) => { var x = at(b, k); return x === undefined ? d : x; }; return [or(a, i, 'd'), or(a, i + 1, 9), at(a, i + 2)]; }, [[[1, 2, 3], 0], [[1, 2, 3], 2], [[1.5], 5]]);
run('switch', function (a, i) { switch (a[i]) { case undefined: return 'u'; case 1: return 'one'; case 'x': return 'ex'; default: return 'd'; } }, [[[1, 'x', 5], 0], [[1, 'x', 5], 1], [[1, 'x', 5], 2], [[1, 'x', 5], 3]]);
run('entered in the loop', function (n) { var a = [1, 2.5, 3], s = 0; for (var i = 0; i < n; i++) { s += a[i % 5] || 0.5; if (a[i % 4] === undefined) s++; } return s; }, [[5000], [7]], 3);

// each comparison by itself: with a character, a constant or another, where one is missing or both are
for (var c of ["s[i] < 'b'", "s[i] <= 'b'", "s[i] > 'b'", "s[i] >= 'b'", "'b' > s[i]", "s[i] === 'b'", "s[i] !== 'b'", "s[i] == 'b'", "s[i] != 'b'", "s[i] < '\\u0000'", "s[i] >= '\\u0000'", "s[i] === s[i + 1]", "s[i] !== s[i + 1]", "s[i] == s[i - 1]",
  "s[i] < s[i + 1]", "s[i] >= s[i - 1]", "s[i] === s.charAt(i)", "s[i] == s.charAt(i + 1)", "s[i] + 'x'", "s[i] + s[i + 1]", "s[i] == null", "s[i] === t", "s[i] < 'bc'", "s[i] === ''", "[s[i], s[i]]", "s[i] === s[i]", "typeof s[i]", "s[i] in { a: 1, undefined: 2 }"])
  run(c, new Function('s', 'i', 't', 'return ' + c + ';'), [['ab', 0], ['ab', 1], ['ab', 2], ['ab', 5, 'b'], ['\u0000b', 0, '\u0000'], ['ba', -1], ['', 0, '']]);
for (c of ['[a[i], a[i]]', 'a[i] === a[i]', 'a[i] === a[i + 1]', '(a[i] = a[i]) === undefined', '[a[i], a[i + 1], a[i]]'])
  run(c + ' of arrays', new Function('a', 'i', 'return ' + c + ';'), [[[1, , 3], 0], [[1, , 3], 1], [[, 'x'], 0], [[1, , 3], 2], [[1.5], 4], [[], 0]]);
// tests of what was read in a row, of which what they tested is used after: in the ways and where they meet, by a call compiled inlined
var joined = {
  test: 'var e = a[i] === undefined, n = 0; if (e) n = i; else n = -i; return [e, n];',
  negated: 'var e = !(a[i] === undefined); if (e) i = 7; return [e, i];',
  value: 'var x = a[i], y = x === undefined ? a[i + 1] : x; if (y === undefined) y = "d"; return [x, y];',
  row: 'var x = a[i], y = x || a[i + 1] || a[i + 2]; if (y == null) i = -1; return [x, y, x === undefined, i];',
  inlined: 'var x = a[i], n; if (x === undefined) n = one(a, i + 1); else n = one(a, i); return [x, n];',
  either: 'var x = a[i], y = a[j]; if (x === undefined && y === undefined) return "both"; if (x === undefined || y === undefined) return [x, y, 1]; return x === y ? x : [y, x];',
  loop: 'var n = 0, x, last; for (var k = i; k < i + 4; k++) { x = a[k]; if (x === undefined) { n++; continue; } last = x; if (a[k + 1] === undefined) n += one(a, k) === undefined ? 1 : 10; } return [n, x, last];',
  chosen: 'var x = i & 1 ? a[i] : a[j], r = x === undefined; for (var k = 0; k < 3; k++) if (r) j++; return [r, x, j];',
  thrown: 'var x = a[i]; try { if (x === undefined) throw i; x = one(a, j); } catch (e) { return [x, e]; } return [x, i];',
};
function one(b, k) { var v = b[k]; return v === undefined ? 0 : typeof v === 'object' ? v.k : v; }
for (var name in joined) for (var made of ['[1, 2.5, 3]', '["p", "", "r"]', '[{ k: 1 }, { k: 2 }]', '[4, , 0, 6]', '"xyz"', 'new Uint8Array([0, 1, 2])'])
  run(name + ' ' + made, new Function('one', 'return function (i, j) { var a = ' + made + '; ' + joined[name] + ' }')(one), [[0, 1], [1, 5], [2, 0], [3, 3], [5, 2], [4, 9]]);
// what is only needed where the code is left: ways never taken before
function rarely(name, f, usual, rare) {
  // (a function for each: the first time such a way is taken ends that the code leaves there)
  out.push(name + ' ' + rare.map((r, k) => { var g = new Function('return ' + f + '/*' + name + k + '*/')(); for (var i = 0; i < 100; i++) for (var u of usual) g(...u, false); return show(g(...r, true).join()); }).join(' '));
}
rarely('a character kept', function (s, i, rare) { var c = s[i], n = c === 'a' ? 1 : 0; if (rare) return [typeof c, c, n]; return n; }, [['ab', 0], ['ab', 2]], [['ab', 0], ['ab', 1], ['ab', 3]]);
rarely('a character of charAt kept', function (s, i, rare) { var c = s.charAt(i), n = c === 'a' ? 1 : 0; if (rare) return [typeof c, c, n]; return n; }, [['ab', 0], ['ab', 2]], [['ab', 0], ['ab', 1], ['ab', 3]]);
rarely('an element kept', function (a, i, rare) { var x = a[i], n = x === undefined ? 1 : 0; if (rare) return [typeof x, x, n]; return n; }, [[[1.5, , 2], 0], [[1.5, , 2], 1], [[1.5, , 2], 4]], [[[1.5, , 2], 0], [[1.5, , 2], 1], [[1.5, , 2], 4]]);
rarely('kept through a loop', function (s, i, rare) { var c = s[i], n = 0; for (var k = 0; k < 9; k++) { if (c >= 'b') n++; if (rare && k === 5) return [typeof c, c, n]; } return n; }, [['ab', 0], ['ab', 1], ['ab', 2]], [['ab', 0], ['ab', 1], ['ab', 3]]);

// what else may be read there: prototypes with elements, for as long as they have them
var texts = { past: "return a[i] === undefined ? 'none' : a[i];", value: 'return a[i];', digit: "return a[i] >= '0' && a[i] <= '9';", below: "return a[i] < 'b' ? 1 : 0;" };
function changes(name, f, args, put, take) {
  var r = '', i, add = () => { r += ' ' + show(f(args[0], args[1])); };
  f = new Function('a', 'i', texts[f] + '/*' + name + '*/');
  for (i = 0; i < 60; i++) f(args[0], args[1]);
  add();
  try { put(); for (i = 0; i < 9; i++) add(); } finally { take(); }
  for (i = 0; i < 60; i++) f(args[0], args[1]);
  add();
  out.push(name + r);
}
changes('Array.prototype', 'past', [[1, 2], 2], () => { Array.prototype[2] = 'p'; }, () => { delete Array.prototype[2]; Array.prototype.length = 0; });
changes('Object.prototype', 'past', [[1, 2], 3], () => { Object.prototype[3] = 'o'; }, () => { delete Object.prototype[3]; });
changes('before the start', 'past', [[1, 2], -1], () => { Object.prototype['-1'] = 'm'; }, () => { delete Object.prototype['-1']; });
changes('a getter', 'past', [[1, 2], 4], () => { Object.defineProperty(Object.prototype, 4, { get() { return this.length + 'g'; }, configurable: true }); }, () => { delete Object.prototype[4]; });
changes('String.prototype', 'past', ['ab', 2], () => { String.prototype[2] = 's'; }, () => { delete String.prototype[2]; });
changes('Object.prototype of a string', 'past', ['ab', 5], () => { Object.prototype[5] = 't'; }, () => { delete Object.prototype[5]; });
changes('before a string', 'past', ['ab', -1], () => { String.prototype['-1'] = 'b'; }, () => { delete String.prototype['-1']; });
changes('before a string, above', 'past', ['ab', -1], () => { Object.prototype['-1'] = 'c'; }, () => { delete Object.prototype['-1']; });
changes('its value', 'value', ['ab', 3], () => { Object.prototype[3] = 'v'; }, () => { delete Object.prototype[3]; });
changes('its value before', 'value', ['ab', -2], () => { String.prototype['-2'] = 'w'; }, () => { delete String.prototype['-2']; });
changes('below', 'below', ['ab', 4], () => { Object.prototype[4] = 'a'; }, () => { delete Object.prototype[4]; });
changes('compared', 'digit', ['ab', 6], () => { Object.prototype[6] = '6'; }, () => { delete Object.prototype[6]; });
var own = [1, 2]; changes('another prototype', 'past', [own, 7], () => { Object.setPrototypeOf(own, { 7: 'q' }); }, () => { Object.setPrototypeOf(own, Array.prototype); });
var proxied = [1, 2]; changes('a proxy above', 'past', [proxied, 8], () => { Object.setPrototypeOf(proxied, new Proxy([], { get: (t, k) => 'x' + String(k) })); }, () => { Object.setPrototypeOf(proxied, Array.prototype); });
class List extends Array {} var list = List.from([1, 2]); changes('a subclass', 'past', [list, 2], () => { List.prototype[2] = 'l'; }, () => { delete List.prototype[2]; });
var hole = [1, , 3]; changes('a hole', 'past', [hole, 1], () => { Array.prototype[1] = 'p1'; }, () => { delete Array.prototype[1]; });
changes('a hole filled', 'past', [hole, 1], () => { hole[1] = 'f'; }, () => { delete hole[1]; });
var shrunk = [1, 2, 3]; changes('shrunk', 'past', [shrunk, 1], () => { shrunk.length = 1; }, () => { shrunk.push(2); });
var unboxed = ['a', 2]; changes('other elements', 'past', [unboxed, 1], () => { unboxed.length = 0; unboxed.push(1.5, 2.5); }, () => { unboxed[1] = {}; });
var far = [1, 2]; changes('made sparse', 'past', [far, 5000000], () => { far[5000000] = 'z'; }, () => { far.length = 2; });
var view = new Uint8Array(4); changes('a view taken away', 'past', [view, 5], () => { view.buffer.transfer(); }, () => {});
// what throws right after such a read, in the same handler
var parse = JSON.parse, texts2 = ['1', '{', '[2]', ''];
run('thrown after', function (a, i) { var r = 'x'; try { r = a[i]; r += parse(texts2[i & 3]); } catch (e) { r = 'caught ' + r + e.name; } return r; }, [0, 1, 2, 3, 4, 5, 6].map(i => [[1, 's', 2.5], i]), 300);
run('thrown after a character', function (s, i) { var r = 'x'; try { r = s[i]; r += parse(texts2[i & 3]); } catch (e) { r = 'caught ' + r + e.name; } finally { r += i; } return r; }, [0, 1, 2, 3, 4, 5, 6].map(i => ['abc', i]), 300);
// a hole at one read of an element, and the same read again where none was ever seen
var again = {
  either: 'var x = a[i]; if (k) { var y = a[i]; return typeof y + y; } return x;', unless: 'var x = a[i]; if (x === undefined && k) { var y = a[i]; return typeof y + y + (y === x); } return x;',
  within: 'var s = ""; for (var j = 0; j < a.length; j++) { var x = a[j]; if (k && j === i) { var y = a[j]; s += typeof y + (y === x) + (y ?? "none"); } else s += x; } return s;', or: 'var x = a[i] || 0; if (k) { var y = a[i]; x = [y, y === undefined]; } return x;',
};
for (var name in again) for (var make of [() => [1, 's', , 3], () => [1.5, 2, , 3]]) {
  var f = new Function('a', 'i', 'k', again[name] + '/*' + make + '*/'), line = '';
  for (var i = 0; i < 300; i++) f(make(), i % 4, i % 4 !== 2 && i % 8 < 4);
  for (var i of [0, 1, 2, 3, 2, 2, 0]) for (var k of [true, false]) line += ' ' + show(f(make(), i, k));
  out.push('again ' + name + line);
}
// a loop during which a prototype gets an element
run('changed in the loop', function (n) { var a = [1, 2, 3], s = ''; try { for (var i = 0; i < n; i++) { s += a[3] === undefined ? '-' : a[3]; s += 'ab'[2] === undefined ? '-' : 'ab'[2]; if (i === n - 3) { Array.prototype[3] = 'P'; String.prototype[2] = 'S'; } } } finally { delete Array.prototype[3]; delete String.prototype[2]; } return s.slice(-9); }, [[5], [90]]);
out.join('\n');
