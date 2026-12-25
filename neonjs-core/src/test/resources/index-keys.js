// ordinary objects with array indices as keys: read and written by an int, as everything else sees them
var out = []; function log() { out.push(Array.prototype.map.call(arguments, show).join(' ')); }
function show(v) { return typeof v === 'string' ? v : Object.is(v, -0) ? '-0' : typeof v === 'object' && v !== null ? JSON.stringify(v) : String(v); }
(function () {
  var seen = [];
  function put(o, n, v) { for (var i = 0; i < n; i++) o[i & 7] = v === undefined ? i : v; return o; } function strict(o, k, v) { 'use strict'; o[k] = v; return o[k]; } function loose(o, k, v) { o[k] = v; return o[k]; }
  function sum(o, n) { var s = 0; for (var i = 0; i < n; i++) s += o[i & 7]; return s; } function count(o, k, n) { for (var i = 0; i < n; i++) o[k]++; return o[k]; } function half(o, k, n) { for (var i = 0; i < n; i++) o[k] += 0.5; return o[k]; }
  function many(n) { var o = {}; for (var i = 0; i < n; i++) o[i * 3] = i; var s = 0; for (i = 0; i < n * 3; i++) s += o[i] === undefined ? 1000 : o[i]; return s; }
  for (var k = 0; k < 120; k++) { put({}, 20); sum(put({}, 20), 20); strict({ 1: 1 }, 1, k); loose({ 1: 1 }, 1, k + 0.5); count({ 3: 1 }, 3, 5); half({ 3: 1 }, 3, 5); many(6); }
  log(put({}, 20), put({ 3: 'c', x: 1 }, 5), put({}, 9, 'v'), put({ 2: 1 }, 9, -0)[2], sum({ 0: 1, 1: 2 }, 2), sum({ 0: 1 }, 2), sum({ 0: 'a', 1: 2 }, 2), many(5), many(9), many(40), many(700));
  log(count({ 3: 1 }, 3, 5), count({}, 3, 5), count({ 3: 'x' }, 3, 1), half({ 3: 1 }, 3, 5), count({ 3: 2147483647 }, 3, 2), half({ 3: 9n < 10 }, 3, 1));
  // read-only, accessors, inherited ones, not extensible
  function attempt(f, o, k, v) { try { return show(f(o, k, v)); } catch (e) { return e.name; } }
  var frozen = Object.freeze({ 1: 1 }), sealed = Object.seal({ 1: 1 }), fixed = Object.defineProperty({}, 1, { value: 4, enumerable: true }), got = { get 1() { seen.push('get'); return 8; }, set 1(v) { seen.push('set ' + v); } }, only = { get 1() { return 6; } };
  for (var o of [frozen, sealed, fixed, got, only, Object.create(frozen), Object.create(sealed), Object.create(got), Object.preventExtensions({ 2: 1 })]) log(attempt(strict, o, 1, 5), attempt(loose, o, 1, 6), attempt(strict, o, 2, 5), attempt(loose, o, 2, 7), Object.keys(o).join(), JSON.stringify(o)); log(seen.join());
  // exotic ones: arguments, strings, proxies, functions, typed arrays
  (function (a, b) { log(strict(arguments, 1, 9), b, loose(arguments, 0, 8), a, count(arguments, 0, 3), a, half(arguments, 5, 1)); })(1, 2);
  log(attempt(strict, new String('ab'), 1, 'z'), attempt(loose, new String('ab'), 1, 'z'), attempt(loose, new String('ab'), 2, 'z'), attempt(strict, 'ab', 1, 'z'), attempt(loose, 'ab', 1, 'z'));
  var traps = []; var p = new Proxy({ 1: 1 }, { get(t, k) { traps.push('get ' + k); return t[k]; }, set(t, k, v) { traps.push('set ' + k); t[k] = v; return true; } }); log(strict(p, 1, 3), count(p, 1, 2), traps.join());
  function fn() {} log(strict(fn, 1, 3), count(fn, 1, 2), Object.keys(fn).join(), strict(new Int8Array(2), 1, 300), loose(new Int8Array(2), 5, 1), strict([1, 2], 1, 'q'));
  // the objects seen otherwise after: copies, order, JSON, deletion, numbers changed in place
  var d = put({ b: 1 }, 8); var c = { ...d }; count(d, 2, 4); log(d, c, Object.entries(d).length, delete d[2], d[2], d, strict(d, 2, 'back'), d); d[-1] = 1; d['01'] = 2; d[4294967295] = 3; log(d, d[-1], d['-1'], d[1.5], strict(d, -0, 'zero'), d[0], strict(d, 4294967295, 4), strict(d, 2147483648, 5), Object.keys(d).join());
  var big = {}; for (k = 0; k < 90; k++) big[k * 7919 % 1009] = k; var s = 0; for (k = 0; k < 1009; k++) if (big[k] !== undefined) { s += k * big[k]; if (k % 5 == 0) delete big[k]; } log(s, Object.keys(big).length, sum(big, 8), put(big, 8)[7], count(big, 7, 2));
  Object.prototype[6] = 'proto'; log(sum({ 0: 1 }, 7), put({}, 7)[6]); delete Object.prototype[6]; log(sum({ 0: 1 }, 7));
})();
out.join('\n');
