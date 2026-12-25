// Concatenations of several parts (the bytecode's CONCAT, runtime.Concat) and numbers' methods: the order of conversions,
// every number of parts with a number at each place, the lengths at which a result is one string or a rope, and
// Number.prototype changed while the code runs. Prints a line for each step.
var out = [], log = [];
function show(name, v) { out.push(name + ' | ' + v); }
function warm(f, n) { var r; for (var i = 0; i < (n || 30); i++) { log = []; r = f(i); } return r; }
function ob(n, v) { return { valueOf: function () { log.push('v' + n); return v; }, toString: function () { log.push('s' + n); return 't' + n; } }; }
function ev(n, v) { log.push('e' + n); return v; }
function hash(s) { s = String(s); var h = s.length; for (var i = 0; i < s.length; i++) h = (h * 31 + s.charCodeAt(i)) | 0; return h; }

// what is evaluated and converted, in order
show('order1', warm(function () { return 'x' + ev(1, ob(1, 1)) + ev(2, ob(2, 'q')) + ':' + ev(3, null) + log; }));
show('order2', warm(function () { return ev(1, ob(1, 1)) + 'a' + ev(2, ob(2, 2)) + log; }));
show('order3', warm(function () { return ev(1, ob(1, 1)) + typeof ev(2, ob(2, 2)) + log; }));
show('order4', warm(function () { return ev(1, ob(1, 1)) + ev(2, ob(2, 2)) + 'z' + ev(3, ob(3, 3)) + log; }));
show('order5', warm(function () { return `${ev(1, ob(1, 1))}-${ev(2, ob(2, 2))}${ev(3, 1.5)}` + log; }));
show('order6', warm(function () { return ev(1, ob(1, 1)) + `${ev(2, ob(2, 2))}` + log; }));
show('order7', warm(function () { return ev(1, ob(1, 1)) + ('a' + ev(2, ob(2, 2))) + ev(3, ob(3, 3)) + log; }));
function thrower(k) { return { toString: function () { log.push('t' + k); throw new Error('no ' + k); }, valueOf: undefined }; }
show('throws1', warm(function () { try { return 'a' + ev(1, thrower(1)) + ev(2, 2); } catch (e) { return e.message + log; } }));
show('throws2', warm(function (i) { var s = 'kept'; try { s = 'a' + i + ev(1, 1) + (i > 20 ? Symbol('q') : 'w') + ev(2, 2); } catch (e) { return e.name + ':' + e.message + s + log; } return s; }));
show('throws3', warm(function (i) { try { return `a${i}${i > 20 ? Symbol('q') : 'w'}${ev(2, 2)}`; } catch (e) { return e.name + ':' + e.message + log; } }));

// kinds of values
var values = [0, -0, 1, -1, 1023, 1024, 2147483647, -2147483648, 2147483648, 1.5, -0.1, 1e21, 1e-7, NaN, Infinity, -Infinity, true, null, undefined, 10n, 'str', '', [1, [2, 3]], {}, function () {}.name, new Date(NaN), Object(1n), Object('w')];
function each(v) { return ['' + v, v + '', `${v}`, 'a' + v, v + 'a', `a${v}b`, 'a' + v + 'b' + v, v + 'a' + v + 'b' + v, (typeof v === 'bigint' || typeof v === 'object' && v !== null && typeof v.valueOf() === 'bigint' ? 1n + 2n : 1 + 2) + v + 'c' + 1 + 2].join('~'); }
for (var i = 0; i < 40; i++) each(values[i % values.length]);
values.forEach(function (v, i) { try { show('value' + i, each(v)); } catch (e) { show('value' + i, e.name + e.message); } });

// n parts, a number at each place, in the lengths around the limits
function p2(a, b) { return '' + a + b; } function p3(a, b, c) { return '' + a + b + c; } function p4(a, b, c, d) { return '' + a + b + c + d; }
function p5(a, b, c, d, e) { return '' + a + b + c + d + e; } function p8(a, b, c, d, e, f, g, h) { return '' + a + b + c + d + e + f + g + h; }
function p11(a, b, c, d, e, f, g, h, i, j, k) { return '' + a + b + c + d + e + f + g + h + i + j + k; }
function n2(i) { return i + ':' + i * 0.5; } function n4(i, s) { return s + i + s + (i | 0); } function q4(i, s) { return i + s + s + s; } function r4(i, s) { return s + s + i + s; } function t4(i, s) { return s + s + s + i; }
function n3(i, s) { return i + s + s; } function q3(i, s) { return s + i + s; } function r3(i, s) { return s + s + i; }
var lens = [0, 1, 10, 20, 21, 22, 31, 32, 33, 63, 64, 65, 85, 128, 200, 255, 256, 257, 300], acc = '';
for (var i = 0; i < 40; i++) [p2, p3, p4, p5, p8, p11, n2, n3, n4, q3, q4, r3, r4, t4].forEach(function (f) { f(i, 'ab', 3, 'd', i, 'e', 7, 'g', 'h', 9, 'k'); });
lens.forEach(function (n) {
  var s = 'abcdefghij'.repeat(31).slice(0, n), rope = s + s, r = [];
  [p2, p3, p4, p5, p8, p11].forEach(function (f) { for (var at = 0; at < 11; at++) { var a = []; for (var k = 0; k < 11; k++) a.push(k === at ? at * 1000.5 : k === at + 1 ? k : k & 1 ? s : rope); r.push(hash(f.apply(null, a))); } });
  [n3, n4, q3, q4, r3, r4, t4].forEach(function (f) { r.push(hash(f(n * 1000003, s)), hash(f(n + 0.25, s)), hash(f(-n, rope))); });
  show('lens' + n, r.join());
});

// strings that grow
function grow1(n) { var s = ''; for (var i = 0; i < n; i++) s = s + i + ','; return s; }
function grow2(n) { var s = ''; for (var i = 0; i < n; i++) s += 'k' + i + '=' + i * 0.5 + ';'; return s; }
function grow3(n) { var s = 'end'; for (var i = 0; i < n; i++) s = i + '<' + s + '>' + i; return s; }
function grow4(n) { var s = ''; for (var i = 0; i < n; i++) { s = `${s}${i}-${'x'.repeat(i % 70)}`; if (s.length > 5000) s = s.slice(4000); } return s; }
[grow1, grow2, grow3, grow4].forEach(function (f) { warm(function () { return f(9); }); show(f.name, [f(5), hash(f(100)), hash(f(3000)), f(3000).length]); });

// numbers in every radix
function radix(v, r) { return v.toString(r); } function ten(v) { return v.toString(); } function hex(v) { return v.toString(16); } function b36(v) { return (v % 10007).toString(36); } function bin(v) { return v.toString(2) + ':' + (v + 0.5).toString(3); }
for (var i = 0; i < 40; i++) { ten(i); hex(i); b36(i); bin(i); radix(i, 7); }
[0, -0, 7, -7, 35, 36, 255, -256, 2147483647, -2147483648, 4294967296, 9007199254740991, -9007199254740992, 1e21, 0.5, -1.25, 1 / 3, NaN, Infinity, -Infinity, 5e-324].forEach(function (v) {
  var r = []; for (var k = 2; k <= 36; k++) r.push(radix(v, k)); show('radix ' + v, [ten(v), hex(v), b36(v), hash(r), r[0].length, r[34]]);
});
show('badradix', [1, 37, NaN, -1, 1e9, null, '16', undefined, { valueOf: function () { return 8; } }].map(function (r) { try { return radix(255, r); } catch (e) { return e.name; } }));
show('receivers', [Object(5), true, 'abc', [1, 2], 12n].map(function (v) { return ten(v) + ',' + hex(v); }));

// Number.prototype changed under the code
function sites(v) { var s = ''; for (var i = 0; i < 6; i++) s += v.toString(16) + v.toFixed(1) + v.tag + ';'; return s; }
for (var i = 0; i < 40; i++) sites(i);
show('tag1', sites(17)); Number.prototype.tag = 'T'; show('tag2', sites(17));
Object.defineProperty(Number.prototype, 'tag', { get: function () { 'use strict'; return typeof this + this; }, configurable: true }); show('tag3', warm(function () { return sites(17); }));
delete Number.prototype.tag; Object.prototype.tag = 'O'; show('tag4', warm(function () { return sites(17); })); delete Object.prototype.tag; show('tag5', sites(17));
var toString = Number.prototype.toString;
function swaps(v, k) { var s = ''; for (var i = 0; i < 8; i++) { s += v.toString(36) + 'x' + v + ','; if (i === k) Number.prototype.toString = function (r) { return '<' + typeof this + r + '>'; }; } Number.prototype.toString = toString; return s; }
for (var i = 0; i < 40; i++) swaps(i, 9); show('swaps', swaps(77, 3) + swaps(77, 9) + swaps(-0.5, 0));
if (typeof print === 'function') print(out.join('\n')); else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
