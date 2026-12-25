// for-of over iterators the program makes: results of every kind, closing, errors, changes while a loop runs
var out = []; function P(...a) { out.push(a.map(x => typeof x === 'object' && x ? JSON.stringify(x) : String(x)).join(' ')); }
class Range { constructor(n) { this.n = n; } [Symbol.iterator]() { var i = 0, n = this.n; return { next: () => i < n ? { value: i++, done: false } : { value: undefined, done: true } }; } }
class Own { constructor(n) { this.n = n; this.i = 0; } [Symbol.iterator]() { this.i = 0; return this; } next() { if (this.i < this.n) return { value: this.i++, done: false }; return { value: 'end', done: true }; } }
class Closing extends Own { return(v) { this.closed = (this.closed || 0) + 1; return { done: true, value: v }; } }
class List { constructor(a) { this.a = a; } [Symbol.iterator]() { var a = this.a, k = 0; return { next() { return { done: k >= a.length, value: a[k++] }; } }; } }
class Reused { constructor(n) { this.n = n; } [Symbol.iterator]() { var r = { value: 0, done: false }, i = 0, n = this.n; return { next() { r.value = i * 2; r.done = i++ >= n; return r; } }; } }
class Short { constructor(n) { this.n = n; } [Symbol.iterator]() { var i = 0, n = this.n; return { next() { return i < n ? { value: i++ } : { done: 1 }; } }; } }
class Order { constructor(n) { this.n = n; } [Symbol.iterator]() { var i = 0, n = this.n; return { next() { if (i >= n) return { done: true }; i++; if (i % 3 === 0) return { done: 0, extra: 1, value: 'x' + i }; return { done: '', value: i / 2 }; } }; } }
class Lazy { constructor(n) { this.n = n; } [Symbol.iterator]() { var i = 0, n = this.n; return { next() { var k = i++; return { get done() { return k >= n; }, get value() { return -k; } }; } }; } }
class Helper { constructor(n) { this.n = n; } [Symbol.iterator]() { return this.over(this.n); } over(n) { var i = 0, mk = (v, d) => ({ value: v, done: d }); return { next() { return i < n ? mk(i++, false) : mk(null, true); } }; } }
class Linked { constructor(n) { this.head = null; for (var i = 0; i < n; i++) this.head = { v: i, next: this.head }; } [Symbol.iterator]() { var p = this.head; return { next() { if (p === null) return { value: undefined, done: true }; var v = p.v; p = p.next; return { value: v, done: false }; } }; } }
function sum(it) { var s = 0; for (var x of it) s += x; return s; }
function join(it) { var s = ''; for (var x of it) s += x + ','; return s; }
function sum1(it) { var s = 0; for (var x of it) s += x; return s; } function sum2(it) { var s = 0; for (var x of it) s += x; return s; } function sum3(it) { var s = 0; for (var x of it) s += x; return s; } function sum4(it) { var s = 0; for (var x of it) s += x; return s; } function sum5(it) { var s = 0; for (var x of it) s += x; return s; }
function j1(it) { var s = ''; for (var x of it) s += x + ','; return s; } function j2(it) { var s = ''; for (var x of it) s += x + ','; return s; } function j3(it) { var s = ''; for (var x of it) s += x + ','; return s; } function j4(it) { var s = ''; for (var x of it) s += x + ','; return s; }
for (var r = 0; r < 60; r++) {
  var l = [sum1(new Range(r)), sum2(new Own(r)), sum3(new Reused(r)), sum4(new Linked(r)), sum5(new Helper(r)), j1(new Order(r % 9)), j2(new Lazy(r % 7)), j3(new Short(r % 6)), j4(new List(['a', r, null, r / 2]))];
  if (r % 10 === 9) P(r, ...l); if (r > 40) P(sum([new Range(9), new Own(5), [1, 2, 3], new Set([4, 5]), new Reused(4)][r % 5]), join([new Range(3), new List(['q', 'r']), 'str', new Map([[1, 2]])][r % 4]));
}
// left early, by each way out of the loop
function brk(it, k) { for (var x of it) if (x === k) break; return it.closed + ':' + it.i; } function ret(it, k) { for (var x of it) if (x === k) return x; return 'none'; }
function thr(it, k) { try { for (var x of it) { if (x === k) throw 'at' + x; } } catch (e) { return e + it.closed; } return 'no throw ' + it.closed; } function cont(it) { var s = 0; outer: for (var i = 0; i < 3; i++) for (var x of it) { if (x > i + 1) continue outer; s += x; } return s + ':' + it.closed; }
for (r = 0; r < 40; r++) { var c = [new Closing(9), new Closing(9), new Closing(9), new Closing(9)], q = [brk(c[0], r % 11), ret(c[1], r % 12), thr(c[2], r % 10), cont(c[3])]; if (r % 8 === 7 || r > 33) P(r, ...q, c[1].closed); }
// next throws, gives no object, or a getter throws; the iterator is not closed then
function bad(kind, at) { var i = 0; return { [Symbol.iterator]() { return this; }, next() { if (i === at) { if (kind === 0) throw new Error('next' + i); if (kind === 1) return 5; if (kind === 2) return { get done() { throw 'done?'; } }; if (kind === 3) return { done: false, get value() { throw 'value?'; } }; if (kind === 4) return undefined; } return { value: i++, done: i > 40 }; }, return() { P('closed'); return {}; } }; }
function walk(it) { var s = 0; try { for (var x of it) s += x; } catch (e) { return s + ' ' + (e.name ?? e); } return s; }
for (r = 0; r < 60; r++) { var w = walk(bad(r > 20 ? r % 6 : 9, r % 37)); if (r > 20) P(r, w); }
// what the function meets changes in the middle of a loop
function Changing(n, f) { this.n = n; this.f = f; this.i = 0; } Changing.prototype[Symbol.iterator] = function () { return this; }; Changing.prototype.next = function () { var i = this.i++; if (i === this.n) return { value: 0, done: true }; return { value: this.f(i), done: false }; };
function total(it) { var s = 0; for (var x of it) s += x; return s; }
for (r = 0; r < 50; r++) { var t = total(new Changing(30, i => i)); if (r > 30) t = [t, total(new Changing(20, i => i === 7 ? 0.5 : i)), total(new Changing(20, i => i === r % 20 ? 'str' : i)), total(new Changing(12, i => i === 11 ? { valueOf() { return 3; } } : i))]; if (r % 9 === 0) P(r, t); }
function shapes(it) { var s = 0; for (var x of it) s += x; return s; } for (r = 0; r < 60; r++) { var ch = new Changing(10, i => i); if (r > 40) { ch.extra = r; } if (r > 50) ch = Object.create(ch); var u = shapes(ch); if (r % 11 === 0) P(r, u); }
var np = { n: 6, [Symbol.iterator]() { this.k = 0; return this; }, next() { if (this.k === 3) this.next = () => ({ value: 100, done: true }); return { value: this.k++, done: this.k > this.n }; } }; for (r = 0; r < 20; r++) { delete np.next2; var z = sum(np); if (r % 6 === 0) P(z); if (Object.hasOwn(np, 'next') && r === 12) P('own next'); }
// never done, but left; nested; in a generator; closures over the value; arguments and this
class Forever { [Symbol.iterator]() { var i = 0; return { next: () => ({ value: i++, done: false }) }; } } function upto(n) { var s = 0; for (var x of new Forever()) { if (x > n) break; s += x; } return s; } for (r = 0; r < 40; r++) { var o = upto(r); if (r % 13 === 0) P(o); }
function nested(n) { var s = ''; for (var a of new Range(n)) for (var b of new Range(a)) { if (b === 2) continue; s += a * 10 + b + ' '; } return s; } for (r = 0; r < 30; r++) { var ns = nested(r % 6); if (r > 23) P(ns); }
function* g(n) { for (var x of new Own(n)) { var got = yield x; if (got === 'stop') return 'stopped'; } return 'over'; } for (r = 0; r < 20; r++) { var it = g(5), k = [it.next().value, it.next().value, it.next(r % 3 ? 1 : 'stop'), it.next()]; if (r > 16) P(k); }
function clos(n) { var f = []; for (let x of new Range(n)) f.push(() => x * x); return f.map(h => h()).join(); } for (r = 0; r < 25; r++) { var cs = clos(r % 8); if (r > 20) P(cs); }
class Tree { constructor(k) { this.k = k; this.kids = []; } *[Symbol.iterator]() { yield this.k; for (var c of this.kids) yield* c; } } var tr = new Tree(0); for (r = 1; r < 30; r++) { var at = tr; for (var d = r; d > 3; d >>= 1) at = at.kids[d % (at.kids.length || 1)] ?? at; at.kids.push(new Tree(r)); } for (r = 0; r < 20; r++) { var ts = [...tr].join(); } P(ts);
out.join("\n");
