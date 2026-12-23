// sort and toSorted with comparators, built in place by the optimizing tier (HostedBuiltinsTest)
var out = []; function log() { out.push(Array.prototype.map.call(arguments, String).join(' ')); }
var seed = 12345; function rnd(n) { seed = (seed * 1103515245 + 12345) & 0x7fffffff; return seed % n; }
function arr(n, f) { var a = []; for (var i = 0; i < n; i++) a.push(f(i)); return a; }
function rep(n, f) { var r; for (var i = 0; i < n; i++) r = f(i); return r; }
function hash(a) { var h = 7; for (var i = 0; i < a.length; i++) h = (h * 31 + (typeof a[i] === 'object' && a[i] ? a[i].k * 7 + a[i].i : typeof a[i] === 'string' ? a[i].charCodeAt(0) + a[i].length * 77 : a[i])) | 0; return a.length + ':' + h; }
function s1(a) { return a.sort(function (x, y) { return x - y; }); }
function s2(a) { return a.sort((x, y) => y.k - x.k); }
function s3(a) { return a.toSorted((x, y) => x < y ? -1 : x > y ? 1 : 0); }
function s4(a) { return a.sort((x, y) => x > y); }                     // booleans
var cnt; function s5(a) { cnt = 0; return a.sort(function (x, y) { cnt++; return ((x * 7919) ^ (y * 104729)) % 3 - 1; }); } // contradicts itself
function s6(a) { return a.sort((x, y) => ({ valueOf() { return x - y; } })); }
function s7(a) { return a.sort((x, y) => x - y > 0 ? NaN : undefined); }
function s8(a, at) { return a.sort(function cmp(x, y) { if (x === at) throw new RangeError('at ' + x); return x - y; }); }
function s9(a) { return a.sort((x, y) => BigInt(x) - BigInt(y)); }
function s10(a) { 'use strict'; return a.toSorted((x, y) => y - x); }
var sizes = [0, 1, 2, 3, 7, 8, 9, 15, 16, 17, 31, 33, 64, 100, 129, 500];
for (var n of sizes) {
  log(n, rep(40, () => hash(s1(arr(n, () => rnd(1000))))), rep(40, () => hash(s2(arr(n, i => ({ k: rnd(20), i }))))), rep(40, () => hash(s3(arr(n, () => String.fromCharCode(65 + rnd(26)) + 'x'.repeat(rnd(4)))))));
  log(n, rep(30, () => hash(s4(arr(n, () => rnd(50))))), rep(30, () => hash(s5(arr(n, () => rnd(5000)))) + ',' + cnt), rep(30, () => hash(s6(arr(n, () => rnd(50))))), rep(30, () => hash(s7(arr(n, () => rnd(50))))));
  var base = arr(n, () => rnd(1e6) / 8 - 5e4); var r = rep(30, () => s10(base)); log(n, hash(r), r !== base, hash(base));
}
for (var i = 0; i < 100; i++) { var a = arr(60, j => (j * 37) % 60); try { r = hash(s8(a, i < 90 ? -1 : 31)); } catch (e) { r = e.message + ' ' + hash(a) + e.stack.split('\n').slice(1, 4).map(x => x.trim().replace(/\(.*:(\d+):(\d+)\)/, '$1:$2')).join('|'); } if (i === 50 || i > 97) log(r); }
for (var i = 0; i < 60; i++) try { r = hash(s9(arr(20, () => rnd(9)))); } catch (e) { r = e.name; } log(r);
// ints that become doubles, strings, objects, undefined and holes at warmed sites
for (var a of [[3, 1.5, 2], [2147483647, -2147483648, 5, 0], [-0, 0, -1], ['b', 'a', 'c'], [3, undefined, 1], [3, , 1, , 2], [NaN, 1, NaN, 0], [true, false, 3], [1, 'x', { k: 1 }, null], [Infinity, -Infinity, 0]]) {
  for (var f of [s1, s3, s4, s10]) { for (var i = 0; i < 40; i++) r = f(a.slice()); log(f.name, r.length, 0 in r, r.map(x => Object.is(x, -0) ? '-0' : x === undefined ? 'u' : typeof x === 'object' ? 'o' : x).join()); }
}
// the comparator changes the array
function m1(a) { return a.sort(function (x, y) { a.length = 3; return x - y; }); }
function m2(a) { return a.sort(function (x, y) { a.push(9); return x - y; }); }
function m3(a) { return a.sort(function (x, y) { delete a[1]; a[0] = 'q'; return x - y; }); }
function m4(a) { return a.toSorted(function (x, y) { a[2] = 'q'; return x - y; }); }
function m5(a) { return a.sort(function (x, y) { Object.freeze(a); return x - y; }); }
for (var f of [m1, m2, m3, m4, m5]) { for (var i = 0; i < 60; i++) { a = [5, 3, 8, 1, 9, 2, 7, 4, 6, 0, 11]; try { r = f(a); r = r.length + ':' + r.slice(0, 12).join(); } catch (e) { r = e.name + a.join(); } } log(f.name, r); }
function big() { return hash(arr(20000, () => rnd(1e9)).sort((x, y) => x - y)); } log(rep(6, big));
// overflow in the comparator late in a sort: the rest goes on elsewhere
function ov() { var a = arr(3000, i => i === 2999 ? -2147483648 : rnd(2000)); a[1500] = 2147483647; return hash(a.sort((x, y) => x - y)); } log(rep(20, ov));
class A2 extends Array { } var sub = A2.from([3, 1, 2]); for (var i = 0; i < 40; i++) r = s1(sub); log(r === sub, r instanceof A2, r.join()); log(rep(40, () => Array.prototype.sort.call({ length: 3, 0: 3, 2: 1 }, (x, y) => x - y))[0]);
out.join('\n')
