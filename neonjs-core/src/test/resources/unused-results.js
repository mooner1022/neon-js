// Results nothing uses, of operations that met one sort of value until now: what they do of another is done all the same
// (a getter, a conversion, an error), and what was decided because a check passed holds only where it is still made.
var cnt = 0;
function own(p) { p.x; return 1; }
function idx(a, i) { a[i]; return 1; }
function len(a) { a.length; return 1; }
function add(a, b) { a + b; return 1; }
function cmp(a, b) { a < b; return 1; }
function neg(a) { -a; return 1; }
function num(a) { +a; return 1; }
function tpl(a) { `${a}`; return 1; }
function proto(p) { p.m; return 1; }
function glob() { G; return 1; }
function priv(o) { return C.t(o); }
class C { #p = 1; static t(o) { o.#p; return 1; } m() { } }
class B { constructor() { this.x = 1; } m() { } }
function inst(a, b) { a instanceof b; return 1; }
function math(a) { Math.floor(a); return 1; }
function chr(s, i) { s.charCodeAt(i); return 1; }
function dest(p) { var { x } = p; return 1; }
function arr(p) { var [a] = p; return 1; }
var G = 1, ta = new Float64Array(4);
var getter = { get x() { cnt++; return 1; }, get length() { cnt++; return 1; }, get 1() { cnt++; return 1; }, get m() { cnt++; return 1; }, valueOf() { cnt++; return 1; }, toString() { cnt++; return ''; }, charCodeAt() { cnt++; } };
for (var i = 0; i < 4000; i++) { own({ x: i }); idx([1, 2, 3], 1); idx(ta, 1); len([1]); add(i, 1); cmp(i, 1); neg(i); num(i); tpl(i); proto(new B()); glob(); priv(new C()); inst(new B(), B); math(i); chr('abc', 1); dest({ x: 1 }); arr([1]); }
var H = { [Symbol.hasInstance]() { cnt++; return true; } };
var out = [];
function t(name, f) { cnt = 0; var r; try { r = f(); } catch (e) { r = e.name; } out.push(name + ' ' + r + ' ' + cnt); }
for (var bad of [null, undefined, getter, 1n, Symbol('s')]) { var n = typeof bad; t('own ' + n, () => own(bad)); t('idx ' + n, () => idx(bad, 1)); t('len ' + n, () => len(bad)); t('add ' + n, () => add(bad, 1)); t('cmp ' + n, () => cmp(bad, 1)); t('neg ' + n, () => neg(bad));
  t('num ' + n, () => num(bad)); t('tpl ' + n, () => tpl(bad)); t('proto ' + n, () => proto(bad)); t('priv ' + n, () => priv(bad)); t('inst ' + n, () => inst({}, bad)); t('math ' + n, () => math(bad)); t('chr ' + n, () => chr(bad, 0)); t('dest ' + n, () => dest(bad)); t('arr ' + n, () => arr(bad)); }
t('idx key', () => idx([1], { toString() { cnt++; return '1'; } })); t('hasInstance', () => inst({}, H)); t('chr idx', () => chr('abc', getter)); 
// decided by a check: of null, undefined and values of other shapes later
class P { constructor(x, y) { this.x = x; this.y = y; } }
function nullish(v) { var called = 'no'; v ?? (called = 'yes'); return called; }
function lenNullish(o) { var called = 'no'; o.length ?? (called = 'yes'); return called; }
function call(v, f) { v ?? f(); return 'value'; }
function isNull(v) { if (v === null || v === undefined) return 'nullish'; return 'value'; }
function outer(v) { return isNull(v) + isNull(1); }
function not(v) { if (v == null) cnt++; if (!(v != null)) cnt++; return cnt; }
function made(list) { var s = 0; for (var i = 0; i < list.length; i++) { var p = list[i]; var q = new P(p.x, p.y); s += q.y; } return s; }
function literal(list) { var s = 0; for (var i = 0; i < list.length; i++) { var p = list[i]; var q = { a: p.x, b: p.y }; s += q.b; } return s; }
function pattern(list) { var s = 0; for (var i = 0; i < list.length; i++) { var p = list[i]; var [a, b] = [p.x, p.y]; s += b; } return s; }
function unusedSum(list) { var s = 0; for (var i = 0; i < list.length; i++) { s += list[i].x; list[i].y; } return 1; }
var list = []; for (var i = 0; i < 20; i++) list.push({ x: i, y: 1 });
for (var i = 0; i < 4000; i++) { nullish(i); lenNullish([i]); call(i, function () { cnt++; }); outer(i); cnt = 0; not(i); if (i % 8 === 0) { made(list); literal(list); pattern(list); unusedSum(list); } }
var o1 = { x: 1, y: 2 }, o2 = { y: 10, x: 20, z: 30 }, o3 = { z: 100, w: 200, y: 300, x: 400 }, o4 = { get x() { cnt++; return 3; }, get y() { cnt++; return 4; } };
for (var v of [null, undefined, 0, '', o1]) { var s = String(v); t('nullish ' + s, () => nullish(v)); t('call ' + s, () => call(v, function () { cnt += 7; })); t('outer ' + s, () => outer(v)); t('not ' + s, () => not(v)); }
for (var v of [{ length: null }, {}, [], { length: 0 }, 'ab', null]) t('lenNullish', () => lenNullish(v));
for (var h of [made, literal, pattern, unusedSum]) for (var l of [[o1, o2, o3], [o3, o2], [o2, o1, o4, o3], [o4, null], [o1, 5]]) t(h.name, () => h(l));
if (typeof print === 'function') print(out.join('\n')); else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
