// `new` of the built-in constructors the optimizing tier calls as static methods (Direct.NEW_ARRAY and on), and calls of them.
var out = [];
function show(v) {
  if (v instanceof Error) return v.name + ': ' + v.message;
  if (Array.isArray(v)) return '[' + v.length + ':' + Object.keys(v).join() + ':' + v.join() + (Object.getPrototypeOf(v) === Array.prototype ? '' : ' other') + ']';
  if (v instanceof Map) return 'map' + v.size;
  if (v instanceof Set) return 'set' + v.size;
  if (v instanceof Date) return 'date' + v.getTime();
  return typeof v + ' ' + String(v);
}
function attempt(name, f, args) {
  var r = [];
  for (var i = 0; i < args.length; i++) {
    try { r.push(show(f(args[i]))); } catch (e) { r.push(show(e)); }
  }
  out.push(name + ' ' + r.join(' | '));
}
function warm(f, make) {
  for (var i = 0; i < 6000; i++) f(make ? make(i) : i % 9);
}
function arr(n) { return new Array(n); }
function arrCall(n) { return Array(n); }
function arrFill(n) { var a = new Array(n); for (var i = 0; i < n; i++) a[i] = i * 2; return a; }
function arrBack(n) { var a = new Array(n); for (var i = n - 1; i >= 0; i--) a[i] = i; return a; }
function arrGrow(n) { var a = new Array(n); for (var i = 0; i < n + 5; i++) a[i] = i; return a; }
function arrSome(n) { var a = new Array(n); a[0] = 1; a.push(n); return a; }
function arrUnused(n) { new Array(n); return n; }
function arrNone() { return new Array(); }
function arrTwo(n) { return new Array(n, 1); }
var odd = [0, 3, 1.5, -1, -0, NaN, Infinity, 4294967295, 4294967296, '3', undefined, null, true, [1], {}, 2n];
[arr, arrCall, arrUnused, arrTwo].forEach(function (f) { warm(f); attempt(f.name, f, odd); });
[arrFill, arrBack, arrGrow, arrSome].forEach(function (f) { warm(f); attempt(f.name, f, [0, 1, 2, 7, 8, 9, 20]); });
warm(arrNone); attempt('arrNone', arrNone, [0]);
out.push('long ' + arrFill(3000).length + ' ' + arrFill(1025)[1024] + ' ' + arrBack(1500)[1499]);

// the array made is one like any other
function lengths(n) { var a = new Array(n); a.length = 2; a[4] = n; return a; }
warm(lengths); attempt('lengths', lengths, [0, 2, 9]);
function frozen(n) { var a = new Array(n); Object.freeze(a); try { a[0] = 1; a.push(1); } catch (e) { return e; } return a; }
warm(frozen); attempt('frozen', frozen, [0, 3]);
function holes(n) { var a = new Array(n), s = 0; for (var i = 0; i < a.length; i++) if (i in a) s++; a.forEach(function () { s += 100; }); return s + a.length; }
warm(holes); attempt('holes', holes, [0, 5]);

function mapOf(k) { var m = new Map(); m.set(k, 1); m.set('x', 2); return m; }
function setOf(k) { var m = new Set(); m.add(k); m.add('x'); return m; }
warm(mapOf); warm(setOf);
attempt('mapOf', mapOf, [1, 'x', null, NaN]); attempt('setOf', setOf, [1, 'x', null, NaN]);
function mapArg(v) { return new Map(v); }
function setArg(v) { return new Set(v); }
warm(mapArg, function () { return [[1, 2]]; }); warm(setArg, function () { return [1, 2]; });
attempt('mapArg', mapArg, [undefined, null, [], [[1, 1], [2, 2]], 5, [3]]);
attempt('setArg', setArg, [undefined, null, [], [1, 2, 2], 'aab', 5]);
function proto(C) { var o = new C(); return Object.getPrototypeOf(o) === C.prototype && o.constructor === C; }
[Array, Map, Set, Date].forEach(function (C) { warm(proto, function () { return C; }); out.push(C.name + ' ' + proto(C)); });
class MyMap extends Map { get kind() { return 'mine'; } }
class MyArray extends Array { get kind() { return 'mine'; } }
class MyDate extends Date { get kind() { return 'mine'; } }
function own(C, a) { var o = new C(a); return o.kind + ' ' + o.constructor.name; }
warm(function () { return own(Array, 3); });
out.push([own(MyArray, 3), own(MyMap), own(MyDate, 5), own(Array, 3), own(Map)].join());

function date(v) { return new Date(v); }
function dateTime(v) { return new Date(v).getTime(); }
warm(date); warm(dateTime);
var times = [0, 1.7e12, 1.5, -1.5, NaN, Infinity, 8.64e15, 8.64e15 + 1, '2020-01-02T03:04:05Z', 'no', null, true, new Date(77), 5n];
attempt('date', date, times); attempt('dateTime', dateTime, times);
function now() { var d = new Date(); return d.getTime() >= 1.6e12 && d.getTime() <= Date.now(); }
warm(now); out.push('now ' + now());

// without `new`
function bare(C, a) { return C(a); }
warm(function (i) { return bare(Array, i); });
[Map, Set].forEach(function (C) { try { bare(C); } catch (e) { out.push(show(e)); } });
out.push(typeof bare(Date) + ' ' + show(bare(Array, 2)) + ' ' + show(bare(Number, '7')));
function callsMap(C) { try { return C(); } catch (e) { return e; } }
warm(callsMap, function () { return Map; }); attempt('callsMap', callsMap, [Map, Set, Array]);
function wraps(C, v) { return new C(v); }
warm(function (i) { return wraps(Number, i); });
out.push(typeof wraps(Number, 3) + ' ' + wraps(Number, 3) + ' ' + typeof wraps(String, 3) + ' ' + show(wraps(Array, 3)));

// another constructor at a site that made arrays
function site(C, n) { return new C(n); }
warm(function (i) { return site(Array, i); });
attempt('site', function (C) { return site(C, 4); }, [Array, Date, function F() { this.x = 1; }, Object, Boolean, RegExp, Symbol, 3, null]);
var OwnArray = Array, saved = Array;
function global(n) { return new Array(n); }
warm(global);
Array = function (n) { this.made = n; };
out.push('replaced ' + global(3).made);
Array = saved;
out.push('back ' + show(global(3)));
if (typeof print === 'function') print(out.join('\n'));
else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
