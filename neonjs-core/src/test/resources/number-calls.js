// numbers passed and returned unboxed: every kind of argument at sites and functions warmed up with numbers, and back
var out = [];
function sh(v) { return typeof v === 'number' ? (Object.is(v, -0) ? '-0' : String(v)) : typeof v === 'object' && v ? JSON.stringify(v) : typeof v + ':' + String(v) }
function rec(f) { var r; try { r = sh(f()) } catch (e) { r = (e && e.name) + ': ' + (e && e.message) } out.push(r) }
var odd = [NaN, -0, 0, 1, 2.5, -7, 1e300, 4294967296, Infinity, 'str', '3', '', null, undefined, true, false, {}, [], [5], { valueOf() { return 42 } }, { valueOf() { throw new TypeError('vo') } }, Symbol('s'), 10n, function () { }];
function warm(f, n) { for (var i = 0; i < (n || 4000); i++) f(i) }
// one to four parameters, recursive (not inlined), numbers in and out
function f1(n) { return n <= 0 ? n : f1(n - 1) + 1 } function f2(n, x) { return n <= 0 ? x + 1 : f2(n - 1, x + 0.5) } function f3(n, x, y) { return n <= 0 ? x * y : f3(n - 1, y - 1, x) }
function f4(n, a, b, c) { return n <= 0 ? a + b * c : f4(n - 1, b, c, a) } function acc(n, x) { return n <= 0 ? x : acc(n - 1, x * 0.5) } function ack(m, n) { return m === 0 ? n + 1 : n === 0 ? ack(m - 1, 1) : ack(m - 1, ack(m, n - 1)) }
function mix(o, n, k) { return n <= 0 ? o.v * k : mix(o, n - 1, k + 1) } function keepd(n, x) { return n <= 0 ? [x] : keepd(n - 1, x) } function store(o, n, x) { if (n <= 0) { o.v = x; return x - 1 } return store(o, n - 1, x) }
function mayb(n) { return n <= 0 ? BAD : mayb(n - 1) + 1 } var BAD = 3; function none(n) { if (n > 0) none(n - 1) } function cond(n, x) { if (n > 3) return cond(n - 1, x); if (x > 5) return x; return 'small' }
function loop(n, x) { var s = 0; for (var i = 0; i < n; i++) s += x * i; return s } function loopr(n, x) { var s = x; for (var i = 0; i < 3; i++) s += n > 0 ? loopr(n - 1, i) : i; return s } function few(a, b, c) { return a > 0 ? few(a - 1, b) : typeof c } function def(n, x = 7) { return n > 0 ? def(n - 1, x) : x * 2 }
function cap(n, x) { if (n > 0) return cap(n - 1, x); var g = () => x * 2; x = x + 1; return g() } function args(n, x) { return arguments.length > 1 && n > 0 ? args(n - 1, x + 1) : x + 1 } function reas(n, x) { n = n - 1; if (n > 0) return reas(n, x); x = x + 'q'; return x }
function tr(n, x) { try { if (n > 0) return tr(n - 1, x) + 1; if (x > 100) throw new RangeError('big ' + x); return x * 2 } catch (e) { return e instanceof RangeError && n > 2 ? 1 : (() => { throw e })() } } function fin(n, x) { try { return n > 0 ? fin(n - 1, x) - 1 : x * 1 } finally { cnt++ } } var cnt = 0;
function nan(n) { return n > 0 ? nan(n - 1) : 0 / 0 } function i32(n, x) { return n > 0 ? i32(n - 1, x) | 0 : x << 1 } function shr(n, x) { return n > 0 ? shr(n - 1, x) >>> 0 : x >>> 1 } function bool(n) { return n > 0 ? !bool(n - 1) : false }
class C { constructor(k) { this.k = k } m(n, x) { return n > 0 ? this.m(n - 1, x + this.k) : x * 1 } static s(n, x) { return n > 0 ? C.s(n - 1, x) : x / 2 } get g() { return this.k * 2 } } var c = new C(0.5);
var fs = [x => f1(x), x => f1(typeof x === 'number' && x > 50 ? 9 : x), x => f2(3, x), x => f3(3, x, 2), x => f3(2, 2, x), x => f4(3, 1, x, 2), x => acc(4, x), x => ack(1, typeof x === 'number' && (x > 9 || x < 0 || x % 1 || x !== x) ? 2 : typeof x === 'number' ? x : 3), x => mix({ v: 2 }, 3, x), x => mix({ v: x }, 3, 1),
  x => keepd(3, x), x => { var o = {}; return [sh(store(o, 2, x)), sh(o.v)] }, x => cond(5, x), x => loop(4, x), x => loop(x > 9 ? 9 : x, 2), x => loopr(2, x), x => few(3, x, x), x => few(3), x => def(2, x), x => cap(2, x), x => args(2, x), x => reas(3, x), x => tr(4, x), x => fin(3, x), x => i32(2, x), x => shr(2, x), x => c.m(3, x), x => C.s(2, x), x => c.m(x > 5 ? 5 : x, 1), x => none(3), x => nan(3), x => bool(3), x => { BAD = x; return mayb(3) }];
for (var k = 0; k < fs.length; k++) { let f = fs[k]; warm(i => f(i % 7 + 0.5)); warm(i => f(i % 5), 1000); BAD = 3; for (var o of odd) rec(() => f(o)); BAD = 3; warm(i => f(i % 6), 300); for (var o of odd) rec(() => f(o)); BAD = 3; rec(() => f(3)) }
// results used as everything
warm(i => { var r = f2(2, i); return r + '' + [f2(1, i)] + (f2(1, i) ? 1 : 2) + { v: f2(1, 2) }.v }); rec(() => { var r = f2(2, 1.5); return [r, [f2(1, 'x')], f2(1, 5) ? 1 : 2, { v: f2(1, 2) }, f1(f2(2, 3)), f2(f1(2), f1(1)), -f1(3), typeof f2(1, 1), typeof f2(1, 'z'), nan(2) === nan(2), Object.is(nan(1), NaN), String(f2(2, undefined))] });
// a function replaced by another at the same site, of other parameters and results
function call(f, a, b) { return f(a, b) * 2 } function g1(a, b) { return a > 0 ? g1(a - 1, b) : b + 1 } function g2(a) { return a > 0 ? g2(a - 1) : 's' } function g3(a, b, c) { return a > 0 ? g3(a - 1, b, 4) : b + c } var bi = Math.max, bo = g1.bind(null, 2);
warm(i => call(g1, 3, i)); for (var g of [g1, g2, g3, bi, bo, new Proxy(g1, {}), parseInt, C.s, (a, b) => b, (a, b) => { throw a }]) { for (var o of [1, 'q', undefined, NaN]) rec(() => call(g, 2, o)); let h = g; warm(() => { try { call(h, 2, 1) } catch (e) { } }, 500); rec(() => call(g, 1, 2)) }
// the stack running out in such calls, then numbers and NaN again
function inf(n, x) { return inf(n + 1, x * 1.5) + 1 } for (var i = 0; i < 3; i++) rec(() => { try { return inf(0, 1) } catch (e) { return e instanceof RangeError } }); rec(() => [sh(nan(2)), sh(f2(2, NaN)), sh(f2(2, 'e')), sh(f2(2, NaN)), cnt]);
function infO(n, x) { return n < 0 ? 0 * x : infO(n + 1, 'o' + n) * 2 } warm(i => infO(-1, 2)); for (var i = 0; i < 3; i++) rec(() => { try { return infO(0, 1) } catch (e) { return e instanceof RangeError } }); rec(() => [sh(nan(2)), sh(infO(-1, NaN)), sh(acc(3, NaN))]);

(function () {
function id(n, x) { return n > 0 ? id(n - 1, x) : x }
function chk(n, x) { if (n > 0) return chk(n - 1, x); if (x * 1 > 100) return 0; return x }
function ty(n, x) { if (n > 0) return ty(n - 1, x); var y = x - 1; return typeof x + y }
function eq(n, x) { if (n > 0) return eq(n - 1, x); return x * 2 + (x === null ? 1000 : 0) }
function add(n, x) { if (n > 0) return add(n - 1, x); return x * 2 + (x + '').length }
function nul(n, x) { if (n > 0) return nul(n - 1, x) ; return x > 1e6 ? null : x * 2 }
function two(n, a, b) { if (n > 0) return two(n - 1, b, a); return a - b > 1e9 ? a : b }
function pass(n, a, b, c) { return n > 0 ? pass(n - 1, a, b) : a * b }
var fs = [id, chk, ty, eq, add, nul, (n, x) => two(n, x, 1), (n, x) => two(n, 1, x), (n, x) => two(n, x, x), (n, x) => pass(n, x, 2)];
var odd = [null, undefined, NaN, -0, 0, 'a', '1', 1e7, true, {}, null, 5];
for (let f of fs) { for (var i = 0; i < 4000; i++) f(3, i % 9 + 0.5); for (var r = 0; r < 3; r++) for (var o of odd) for (var n = 0; n < 4; n++) { var v = f(n, o); out.push(sh(v)); } for (var i = 0; i < 2000; i++) f(3, i % 9); for (var o of odd) out.push(sh(f(3, o))) }
})();
var done = out.join("\n");
