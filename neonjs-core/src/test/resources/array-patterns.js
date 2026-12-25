// Array destructuring, array literals and the iterators between them, which the optimizing tier leaves out where nothing
// can see them (jit.opt.ArrayPatterns): the same results and the same order of effects whatever is iterated.
var out = [], log = [];
function show(v) { return Array.isArray(v) ? '[' + v.map(show).join(' ') + ']' : typeof v === 'object' && v ? 'obj' : typeof v === 'string' ? "'" + v + "'" : Object.is(v, -0) ? '-0' : String(v); }
function run(name, f, times) { var r, n = times || 40, h = 0; for (var i = 0; i < n; i++) { try { r = show(f(i)); } catch (e) { r = e.name + (e.name === 'TypeError' ? '' : ': ' + e.message); } for (var k = 0; k < r.length; k++) h = (h * 31 + r.charCodeAt(k)) | 0; } out.push(name + ' ' + r + ' ' + h + (log.length ? ' ' + log.splice(0).slice(-6).join(',') : '')); }
var arrs = { full: [1, 2, 3], short: [1], empty: [], holes: [1, , 3], strs: ['a', 'b'], big: [1, 2, 3, 4, 5, 6, 7, 8, 9], undef: [undefined, null] };
// swaps
run('swap', function (i) { var a = i, b = i + 0.5, c = 'x'; for (var k = 0; k < 5; k++) { [a, b] = [b, a]; [a, b, c] = [c, a, b]; } return [a, b, c]; });
run('fib', function (i) { var a = 0, b = 1; for (var k = 0; k < i; k++) [a, b] = [b, a + b]; return a; });
run('gcd', function (i) { var a = 1071 + i, b = 462; while (b) [a, b] = [b, a % b]; return a; });
run('elems', function (i) { var a = [3, 1, 2, i]; [a[0], a[3]] = [a[3], a[0]]; [a[1], a[2]] = [a[2], a[1]]; return a; });
run('elemsOver', function (i) { var a = [3, 1]; [a[0], a[4]] = [i, a[0]]; return [a.length, a[0], a[4], 2 in a]; });
run('props', function (i) { var o = { x: i, y: 's' }; [o.x, o.y] = [o.y, o.x]; [o.x, o.z] = [o.z, o.x]; return [o.x, o.y, o.z]; });
run('self', function (i) { var a = [1, 2, i]; [a[1], a[0], a[2]] = a; return a; });
run('chain', function (i) { var a, b, c, d, r = [a, b] = [c, d] = [i, 'q']; return [a, b, c, d, r.length]; });
function shuffle(a, s) { for (var i = a.length - 1; i > 0; i--) { s = (s * 1103515245 + 12345) & 0x7fffffff; var j = s % (i + 1); [a[i], a[j]] = [a[j], a[i]]; } return a; }
run('shuffle', function (i) { return shuffle([1, 2, 3, 4, 5, 6, 7, 8, 9], i + 7); });
// patterns over arrays of each kind, one site each and one site for all
Object.keys(arrs).forEach(function (k) {
  var x = arrs[k];
  run('three ' + k, function () { var [a, b, c] = x; return [a, b, c]; });
  run('rest ' + k, function () { var [a, ...r] = x; return [a, r, r.length]; });
  run('elide ' + k, function () { var [, b, , d] = x; return [b, d]; });
  run('defaults ' + k, function (i) { var [a = i, b = 'd', c = a] = x; return [a, b, c]; });
  run('spread ' + k, function () { var [a, b] = [...x, 9]; return [a, b]; });
});
var kinds = Object.keys(arrs).map(function (k) { return arrs[k]; });
run('mixed', function (i) { var [a, b = 'n', ...r] = kinds[i % kinds.length]; return [a, b, r]; }, 90);
run('changing', function (i) { var x = i < 30 ? [i, 1] : i % 3 ? 'str' : new Set([5, 6]), [a, b] = x; return [a, b]; }, 90);
run('notIterable', function (i) { var x = i < 60 ? [1, 2] : i & 1 ? { a: 1 } : null, [a] = x; return a; }, 63);
run('empty', function (i) { var [] = i < 50 ? [1] : 5; return i; }, 52);
run('elideHole', function (i) { var a = [i]; a[2] = 3; var [, , c] = a, [, d] = a; return [c, d]; });
run('nested', function (i) { var [[a, b], [c, [d]], e] = [[i, 1], [2, [3]], 4]; return [a, b, c, d, e]; });
run('nestedOf', function (i) { var m = [[1, 2], [3, 4], [i, i + 1]], s = 0; for (var [x, y] of m) s = s * 3 + x * y; return s; });
run('entries', function (i) { var m = new Map([['a', 1], ['b', 2], [i, 3]]), s = ''; for (var [k, v] of m) s += k + v; for (var [k, v] of Object.entries({ p: i, q: 2 })) s += k + v; return s; });
run('params', function (i) { return (function ([a, b], [c = 'c'] = [], ...[d, e]) { return [a, b, c, d, e]; })([i, 2], undefined, 7, 8); });
run('callbacks', function (i) { return [[1, 2], [3, i]].map(([a, b]) => a * b).concat([[5, 6]].reduce((s, [a, b]) => s + a - b, i)); });
// what a function returns and its caller takes apart
function divmod(a, b) { return [Math.floor(a / b), a % b]; }
function pair(i) { return i % 5 ? [i, -i] : [i]; }
run('divmod', function (i) { var s = 0; for (var k = 1; k < 9; k++) { var [q, r] = divmod(i * 7 + k, k); s += q * 10 + r; } return s; });
run('pair', function (i) { var [a, b = 'none'] = pair(i); return [a, b]; }, 91);
run('kept', function (i) { var p = [i, 'k'], [a, b] = p; p[0] = 5; return [p, a, b]; });
run('escapes', function (i) { var keep = [], a, b; for (var k = 0; k < 3; k++) { var p = [k, i]; keep.push(p); [a, b] = p; } return [keep, a, b]; });
run('literals', function (i) { var a = [i, [i + 1, 'x'], [], [[i]]]; a[1].push(3); a.length = 5; return [a.length, a]; });
run('literalCond', function (i) { return [i % 2 ? 'odd' : 'even', i > 20 ? i : -i, i % 3 === 0 && 'fizz']; }, 43);
run('literalCall', function (i) { function f(x) { if (x === 38) throw new Error('at ' + x); return x * 2; } return [f(i), f(i + 1), [f(i + 2)]]; });
run('literalBig', function (i) { return [i, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, i]; });
run('overflow', function (i) { var x = 2147483600 + i, y; for (var k = 0; k < 30; k++) [x, y] = [x + 7, [x, k]]; return [x, y]; });
run('typeChange', function (i) { var a = i < 30 ? i : 's' + i, b = 1; [a, b] = [b, a + b]; [a, b] = [b + 1, a]; return [a, b]; });
// targets and defaults that run code, in their order
function T(n) { log.push(n); return this; } var obj = { set p(v) { log.push('set p ' + v); }, set q(v) { log.push('set q ' + v); if (v === 'boom') throw new Error('q'); } };
function L(n, v) { log.push(n); return v; }
run('order', function (i) { [L('t1', obj).p, L('t2', obj).q = L('d2', 7)] = [L('v1', i), L('v2', undefined)]; return 0; });
run('setterThrows', function (i) { [obj.p, obj.q, obj.p] = [1, i > 35 ? 'boom' : i, 3]; return 0; });
run('calls', function (i) { var a, b; [a = L('da', 1), b = L('db', 2)] = i % 2 ? [] : [i]; return [a, b]; });
run('changedInside', function (i) { var x = [1, 2, 3], a, b, c; [a, b = (x.push(4), 0), c] = [x[0], undefined, x.length]; [a, x[5], b, c] = x; return [a, b, c, x.length]; });
run('shrinks', function (i) { var x = [1, 2, 3], a, b, o = { set v(z) { x.length = 1; } }; [a, o.v, b] = x; return [a, b]; });
run('grows', function (i) { var x = [1], a, b, c, o = { set v(z) { x.push('late'); } }; [o.v, a, b] = x; [b, o.v, c] = x; return [a, b, c]; });
function* gen(i) { try { yield i; yield i + 1; yield 'end'; } finally { log.push('closed'); } }
run('generator', function (i) { var [a, b] = gen(i); return [a, b]; });
run('generatorArr', function (i) { var g = (function* () { var [a, b] = [yield 1, yield 2]; [a, b] = [b, a]; return [a, b]; })(); g.next(); g.next(i); return g.next('z').value; });
run('tryInside', function (i) { var a = 1, b = 2, r; try { [a, b] = [b, a]; if (i % 4 === 3) [a, b] = null; r = 'ok'; } catch (e) { r = [e.name, a, b]; } finally { [a, b] = [r, a]; } return [a, b]; });
run('handlerReads', function (i) { var a = 'a', b = 'b'; try { for (var k = 0; k < 4; k++) { [a, b] = [b, a + k]; if (k === 2 && i % 2) throw k; } } catch (e) { return [e, a, b]; } return [a, b]; });
run('sum', function (i) { var s = 0, t = [1, 2, 3, i]; for (var k = 0; k < 10; k++) { var [a, b, c, d] = t; s += a + b * c - d; } return s; });
run('envs', function (i) { var a = i, b = 2, f = function () { return a + '/' + b; }; [a, b] = [b, a]; return f(); });
class V { constructor(x, y) { [this.x, this.y] = [x, y]; } swap() { [this.x, this.y] = [this.y, this.x]; return this; } }
run('fields', function (i) { var v = new V(i, 'y').swap(); return [v.x, v.y]; });
run('iterClose', function (i) { var it = { [Symbol.iterator]() { return { next() { return { value: i, done: false }; }, return() { log.push('ret'); return {}; } }; } }; var [a] = it; return a; });
run('subclass', function (i) { class A extends Array { [Symbol.iterator]() { log.push('it'); return super[Symbol.iterator](); } } var x = new A(); x.push(i, 2); var [a, b] = i % 2 ? x : [1, i]; return [a, b]; });
run('ownIterator', function (i) { var x = [1, 2, 3]; if (i > 25) x[Symbol.iterator] = function* () { yield 'own'; }; var [a, b] = x; return [a, b]; });
// the prototypes changed: what was left out is seen
function three(x) { var [a, , c] = x; return [a, c]; } function swapped(a, b) { [a, b] = [b, a]; return [a, b]; } function lit(i) { var [a, b] = [i, i + 1]; return a + b; }
function all() { return [three([1, 2, 3]), swapped('l', 'r'), lit(4), divided(9)]; } function divided(i) { var [q, r] = divmod(i, 4); return [q, r]; }
for (var i = 0; i < 60; i++) all(); run('before', all);
var AIP = Object.getPrototypeOf([][Symbol.iterator]()), next = AIP.next, IP = Object.getPrototypeOf(AIP), values = Array.prototype[Symbol.iterator];
AIP.return = function () { log.push('return ' + this.next().value); return {}; }; run('withReturn', all, 3); run('withReturnThrow', function () { [obj.q, obj.p] = ['boom', 2, 3]; }, 3); delete AIP.return; run('after', all);
IP.return = function () { log.push('ip'); return 5; }; run('withBadReturn', all, 3); delete IP.return; run('after', all);
AIP.next = function () { log.push('n'); return next.call(this); }; run('withNext', all, 2); AIP.next = next; run('after', all);
Array.prototype[Symbol.iterator] = function () { log.push('iter'); return values.call(this); }; run('withIterator', all, 2); Array.prototype[Symbol.iterator] = values; run('after', all);
Array.prototype[1] = 'proto'; run('withIndex', function () { return [all(), three([1, , 3]), three([1])]; }, 5); delete Array.prototype[1]; run('after', all);
// `return` installed by a target while the pattern runs
run('installed', function (i) { var a, o = { set v(z) { if (i > 30) AIP.return = function () { log.push('late ' + this.next().value); return {}; }; } }; [a, o.v] = [i, 1, 'third', 4]; delete AIP.return; return a; });
run('installedThrow', function (i) { var o = { set v(z) { AIP.return = function () { log.push('late ' + this.next().value); return {}; }; if (i > 30) throw new Error('x'); } }; try { [o.v] = [1, 'second']; } finally { delete AIP.return; } });
run('restInstalled', function (i) { var a, o = { set v(z) { if (i > 30) AIP.return = function () { log.push('never'); return {}; }; } }; [a, ...o.v] = [i, 1, 2]; [a, ...o.v] = [a]; delete AIP.return; return a; });
// (the iterator's method replaced in the loop that iterates)
function replacing(n, p, f) { var a = 1, b = 2; for (var i = 0; i < n; i++) { [a, b] = [b, a]; if (i === n - 3) p.next = f; } return [a, b]; }
for (var i = 0; i < 60; i++) replacing(9, AIP, next); run('replacing', function (i) { var r = replacing(9, AIP, i % 2 ? function () { log.push('mine'); return next.call(this); } : next); AIP.next = next; return r; }, 8);
run('nextReplaced', function (i) { var a, b, o = { set v(z) { AIP.next = function () { return { done: true }; }; } }; [o.v, a, b] = [0, i, 2]; AIP.next = next; return [a, b]; });
if (typeof print === 'function') print(out.join('\n')); else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
