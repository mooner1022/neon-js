// Arrays, Maps and Sets copied at once (Array.from, spreads): what their iterators give a step at a time; and for-in.
var out = [], P = (...a) => { out.push(a.map(String).join(' ')); };
function steps(x) { var r = [], it = x[Symbol.iterator](), e; while (!(e = it.next()).done) r.push(e.value); return r; }
function same(x) { var e = J(steps(x())); if (J([...x()]) !== e || J(Array.from(x())) !== e) throw new Error(e + ' is not ' + J([...x()]) + ' or ' + J(Array.from(x()))); return e; }
function J(x) { return JSON.stringify(x) + ':' + x.length; }
function arr(a) { return [Array.from(a), [...a], [0, ...a, ...a], Math.max(...a)].map(String).join('|'); }
function col(s) { return [Array.from(s), [...s], [9, ...s, ...s]].map(J).join('|'); }
function part(s) { var it = s[Symbol.iterator](); it.next(); var r = J([...it]); return r + J([...it]) + JSON.stringify(it.next()); }
function keysOf(o) { var r = ''; for (var k in o) r += k + ','; return r; }
function del(o) { var r = ''; for (var k in o) { r += k; delete o.b; } return r; }
function add(o) { var r = ''; for (var k in o) { r += k; o['z' + k] = 1; if (r.length > 40) break; } return r; }
function brk(o) { for (var k in o) { if (k === 'b') return k; } return 'none'; }
for (var i = 0; i < 70; i++) {
  var a = [i, 1.5, 'x'], h = [i, , 3], m = new Map([[i, 'a'], ['k', i], [NaN, -0]]), s = new Set([i, 'b', 1.5, -0, NaN]);
  m.delete('k'); s.delete('b'); s.add('c'); m.set('k', 2);
  var r = [same(() => a), same(() => h), same(() => m), same(() => s), same(() => m.keys()), same(() => m.values()), same(() => s.entries()), arr([i, 2, 3]), arr([]), J(Array.from(h)), 1 in [...h], J([...h]), col(s), col(m), col(m.keys()), J([...m.values()]), J([...m.entries()]), J([...s.entries()]), part(s), part(m), J(Array.from(s, x => x + '!')), J(Array.from(a, (x, j) => x + j)),
    keysOf({ a: 1, b: i, c: 2 }), keysOf(a), keysOf('str'), keysOf(null), del({ a: 1, b: 2, c: 3 }), add({ a: 1, b: 2 }), brk({ a: 1, b: 2, c: 3 }), keysOf(Object.create({ p: 1, a: 0 }, { a: { value: 1, enumerable: false }, q: { value: 2, enumerable: true } })), J([...new Set()]), J([...'héy'])].join(';');
  if (i % 23 === 0 || i > 67) P(i, r);
}
class A2 extends Array {} P(A2.from([1, 2]) instanceof A2, J(A2.from(new Set([1, 2]))), J(Array.from.call(Object, [1, 2])));
var big = new Set(); for (i = 0; i < 20000; i++) big.add(i); var b = [...big], c = Array.from(big.values()); P(b.length, c[19999], b[777], [...b, ...c].length, Array.from(b).length);
var ns = Set.prototype[Symbol.iterator], n = 0; Set.prototype[Symbol.iterator] = function* () { n++; yield 1; }; P(J([...new Set([5, 6])]), J(Array.from(new Set([5, 6]))), n); Set.prototype[Symbol.iterator] = ns;
var sp = Object.getPrototypeOf(new Set().values()), nx = sp.next; sp.next = function () { n++; return nx.call(this); }; P(J([...new Set([5, 6])]), J(Array.from(new Set([5, 6]))), n); sp.next = nx;
Array.prototype[1] = 'P'; P(J([...[1, , 3]]), J(Array.from([1, , 3]))); delete Array.prototype[1]; Object.prototype.zz = 1; P(keysOf({ a: 1 }), keysOf([5])); delete Object.prototype.zz; P(keysOf({ a: 1 }));
out.join('\n')
