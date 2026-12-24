// Loops `for (var [i, x] of a.entries())`, with everything about them that a program may change (array-entries.txt: Node.js 24's results).
var out = [], L = (...x) => out.push(x.map(v => typeof v === 'object' ? JSON.stringify(v) : Object.is(v, -0) ? '-0' : String(v)).join(','));
function sum(a) { var s = 0; for (var [i, x] of a.entries()) s += i * x; return s; }
function str(a) { var s = ''; for (const [i, x] of a.entries()) s += i + ':' + x + ' '; return s; }
function one(a) { var s = 0; for (const [i] of a.entries()) s += i; return s; }
function third(a) { var s = ''; for (const [i, x, y = 'd'] of a.entries()) s += i + x + y; return s; }
function rest(a) { var s = ''; for (const [i, ...r] of a.entries()) s += i + JSON.stringify(r); return s; }
function change(a) { var s = ''; for (const [i, x] of a.entries()) { s += i + '=' + x + ' '; if (i === 1) a.push('p'); if (i === 2) a[3] = 'q'; if (i === 4) a.length = 5; } return s; }
function shared(it) { var s = ''; for (const [i, x] of it) { s += i + '/' + x + ' '; var n = it.next(); s += n.done ? 'end' : n.value + ' '; } return s; }
function leave(a) { for (const [i, x] of a.entries()) if (x > 2) return i; return -1; }
function nested(a) { var s = 0; for (const [i, x] of a.entries()) for (const [j, y] of a.entries()) s += i * y + j * x; return s; }
function keep(a) { var fs = []; for (const [i, x] of a.entries()) fs.push(() => i + '-' + x); return fs.map(f => f()).join(); }
function whole(a) { var es = []; for (const e of a.entries()) { es.push(e); var [i, x] = e; } es[0]?.push('m'); return JSON.stringify(es) + i + x; }
function thrown(a) { var s = 0; try { for (const [i, x] of a.entries()) { s += i; x.y.z; } } catch (e) { return s + e.name; } return s; }
function param(a) { var s = 0; for (const e of a.entries()) s += ((([i, x]) => i * x))(e); return s; }
var arrs = () => [[], [1], [1, 2, 3, 4], [0.5, -0, NaN], ['a', 'b', 'c'], [1, , 3], [{ y: { z: 1 } }, { y: { z: 1 } }], new Uint8Array([3, 4, 5]), Object.assign([1, 2], { x: 1 })];
var fs = [sum, str, one, third, rest, leave, nested, keep, whole, thrown, param, a => change(Array.from(a)), a => shared(a.entries())];
function round() { for (var f of fs) for (var a of arrs()) L(f(a)); }
for (var k = 0; k < 7; k++) round();
// an element that is an accessor's, an iterator with a next of its own, a changed prototype
var g = [1, 2, 3]; Object.defineProperty(g, 1, { get() { L('get'); return 'G'; } }); for (k = 0; k < 9; k++) L(str(g));
var nx = Object.getPrototypeOf([].entries()), old = nx.next; for (k = 0; k < 9; k++) { if (k === 5) nx.next = function () { var r = old.call(this); if (!r.done) r.value = [r.value[0] * 10, r.value[1]]; return r; }; if (k === 7) nx.next = old; L(str([1, 2]), one([1, 2])); }
var ai = Array.prototype[Symbol.iterator]; for (k = 0; k < 9; k++) { if (k === 5) Array.prototype[Symbol.iterator] = function* () { L('iter', this.length); for (var i = this.length; i-- > 0;) yield this[i]; }; if (k === 7) Array.prototype[Symbol.iterator] = ai; L(str([1, 2])); }
var big = Array.from({ length: 3000 }, (_, i) => i); for (k = 0; k < 9; k++) L(sum(big), one(big), sum(new Float64Array(big)));
out.join('\n')
