// What the code of a loop takes for granted of the registers it is entered with (a constant, a string, no null, two
// variables of one value), and an activation that ran in the interpreter until then and holds something else.
var out = [];
function five() { return 5; } function seven() { return 7; } function str() { return 'ab'; } function none() { return null; } function obj() { return { x: 1 }; } function text(a) { return 'v' + a; } function yes() { return true; } function no() { return false; }
function constant(f, n) { var k = f(), s = 0; for (var i = 0; i < n; i++) s += k; return s; }
function truth(f, n) { var k = f(), s = 0; for (var i = 0; i < n; i++) if (k) s++; else s += 1000; return s; }
function nullish(f, n) { var k = f(1), s = 0; for (var i = 0; i < n; i++) s += (k ?? 1000) === 1000 ? 1000 : 1; return s; }
function len(f, n) { var k = f(1), s = 0; for (var i = 0; i < n; i++) s += k == null ? 1 : k.length; return s; }
function chars(f, n) { var k = f(1), s = 0; for (var i = 0; i < n; i++) s += k.charCodeAt(0) | 0; return s; }
function type(f, n) { var k = f(1), s = 0; for (var i = 0; i < n; i++) s += typeof k === 'string' ? 1 : 1000; return s; }
function absent(o, n) { var k = o.z, s = 0; for (var i = 0; i < n; i++) s += k === undefined ? 1 : k; return s; }
function eq(f, n) { var k = f(1), s = 0; for (var i = 0; i < n; i++) s += k === 'v1' ? 1 : 1000; return s; }
function prop(f, n) { var k = f(1), s = 0; for (var i = 0; i < n; i++) s += k.x; return s; }
function inst(f, n) { var k = f(1), s = 0; for (var i = 0; i < n; i++) s += k instanceof Object ? 1 : 1000; return s; }
function t(name, f) { var r; try { r = f(); } catch (e) { r = e.name + ': ' + e.message; } out.push(name + ' ' + r); }
var N = 3000;
var cases = [['constant', constant, five, [seven, str, none, yes]], ['truth', truth, five, [none, no, seven, str]], ['truth2', function (f, n) { return truth(f, n); }, obj, [none, no]], ['nullish', nullish, five, [none, str]], ['len', len, text, [none, str, obj, five]],
    ['chars', chars, text, [str, five, none, obj]], ['type', type, text, [five, none, str]], ['eq', eq, text, [five, str, text]], ['prop', prop, obj, [five, none, function () { return { y: 1, x: 2 }; }, function () { return { get x() { return 3; } }; }]], ['inst', inst, obj, [five, none, obj]]];
for (var c of cases) { for (var i = 0; i < 300; i++) c[1](c[2], 3); for (var k = 0; k < c[3].length; k++) t(c[0] + k, function () { return c[1](c[3][k], N); }); t(c[0] + ' again', function () { return c[1](c[2], N); }); }
for (var i = 0; i < 300; i++) absent({ x: 1 }, 3);
for (var o of [{ z: 4 }, { x: 1, z: 5 }, { x: 1 }, { get z() { return 6; } }, { z: null }, { z: 'a' }]) t('absent', function () { return String(absent(o, 50)).slice(0, 30); });

function same(a) { return a; } function other(a) { return a + 1; } function kind(x) { return typeof x; } function kindNot(x) { return 'foo'; }
function twice(f, x, n) { var a = x * 1, b = f(a), s = 0; for (var i = 0; i < n; i++) s += a * 10 + b; return s; }
function named(f, x, n) { var ty = f(x), s = 0; for (var i = 0; i < n; i++) s += ty === 'number' ? 1 : 1000; return s; }
function unread(f, o, n) { var k = f(1), s = 0; for (var i = 0; i < n; i++) { if (k) s += o.x; else s += 1000; } return s; }
function unreadAfter(f, o, n) { var k = f(1), s = 0; for (var i = 0; i < n; i++) { if (k) s += o.x; } return s + ' ' + typeof k; }
function stored(o, v, n) { o.x = v; var k = o.x, s = 0; for (var i = 0; i < n; i++) s += k + v; return s; }
function nested(f, n) { var k = f(1), s = 0; for (var i = 0; i < n; i++) { var q = f(1); for (var j = 0; j < 60; j++) s += (k ? 1 : 1000) + (q ? 1 : 1000); } return s; }
function late(f, n) { for (var i = 0, s = 0; i < n; i++) { if (i === 40) f = none; var k = f(1); for (var j = 0; j < 60; j++) s += k == null ? 1000 : 1; } return s; }
function ropes(f, n) { var k = f('abcdefgh'), s = 0; for (var i = 0; i < n; i++) s += k.charCodeAt(i % k.length); return s; }
function letted(f, n) { let k = f(1); var s = 0; for (var i = 0; i < n; i++) { s += k ? 1 : 1000; } k = 0; for (var i = 0; i < n; i++) { s += k ? 1 : 1000; } return s; }
function big(f, n) { var k = f(1), s = 0; for (var i = 0; i < n; i++) s += k === 5n ? 1 : k === -0 ? 7 : 1000; return s; }
for (var i = 0; i < 300; i++) { twice(same, i, 3); named(kind, i, 3); unread(obj, { x: i }, 3); unreadAfter(obj, { x: i }, 3); stored({ x: 1 }, i, 3); nested(obj, 3); late(obj, 3); ropes(text, 3); letted(obj, 3); big(function () { return 5n; }, 3); }
t('twice', () => [twice(other, 3, N), twice(same, 3, N), twice(() => 'z', 3, 5), twice(() => NaN, 3, N)]);
t('named', () => [named(kindNot, 3, N), named(kind, 'a', N), named(kind, 3, N), named(() => 'number', 'a', N)]);
t('unread', () => [unread(none, { x: 1 }, N), unread(no, { y: 1, x: 2 }, N), unread(obj, { y: 1, x: 2 }, N), unread(five, { z: 1, y: 1, x: 2 }, N)]);
t('unreadAfter', () => [unreadAfter(none, { x: 1 }, N), unreadAfter(five, { y: 1, x: 2 }, N), unreadAfter(obj, { w: 1, x: 2 }, N), unreadAfter(str, { w: 1, y: 1, x: 2 }, N)]);
t('stored', () => [stored({ set x(v) {}, get x() { return 7; } }, 3, N), stored(Object.freeze({ x: 9 }), 3, N), stored({ x: 1 }, 3, N), stored(1, 3, N)]);
t('nested', () => [nested(none, 50), nested(five, 50), nested(obj, 50), nested((function () { var c = 0; return () => c++ < 20 ? { x: 1 } : null; })(), 50)]);
t('late', () => [late(obj, 100), late(five, 100), late(none, 100)]);
t('ropes', () => { var r = 'x'; for (var i = 0; i < 40; i++) r += String.fromCharCode(97 + i % 26); return [ropes(() => r + 'end', N), ropes(text, N), ropes(() => 'q', N)]; });
t('letted', () => [letted(none, N), letted(obj, N), letted(() => NaN, N), letted(() => '', N)]);
t('big', () => [big(() => 5n, N), big(() => 5, N), big(() => 6n, N), big(() => -0, N), big(() => 0, N)]);
if (typeof print === 'function') print(out.join('\n')); else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
