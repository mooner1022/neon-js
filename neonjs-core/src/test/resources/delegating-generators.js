// yield* of generators: values sent, thrown and returned, completion, sharing, re-entry, other iterators, stacks
var out = []; function P(...a) { out.push(a.map(x => typeof x === 'object' && x ? JSON.stringify(x) : String(x)).join(' ')); }
function* leaf(n) { var got = []; try { for (var i = 0; i < n; i++) got.push(yield i); return 'ret' + got; } finally { P('leaf finally', got); } }
function* mid(n) { var r = yield* leaf(n); P('mid got', r); var s = yield 'between ' + r; return r + '/' + s; }
function* top(n) { try { var r = yield* mid(n); P('top got', r); yield* []; yield* [7, 8]; return r; } catch (e) { P('top caught', e.message ?? e); yield 'after'; } finally { P('top finally'); } }
function drain(g, f) { for (var i = 0; i < 20; i++) { try { var r = f(g, i); P(i, r); if (r.done) break; } catch (e) { P(i, 'throws', e.message ?? e); break; } } }
drain(top(3), (g, i) => g.next('v' + i)); drain(top(0), (g, i) => g.next('w' + i));
drain(top(5), (g, i) => i === 2 ? g.throw('T') : g.next(i)); drain(top(5), (g, i) => i === 2 ? g.return('R') : g.next(i)); drain(top(5), (g, i) => i === 0 ? g.throw(new Error('early')) : g.next(i)); drain(top(5), (g, i) => i === 0 ? g.return('early') : g.next(i));
P([...top(4)]); P(Array.from(mid(2))); for (var x of top(3)) { P('of', x); if (x === 1) break; } var [p, q] = top(9); P(p, q);
// a generator advanced from elsewhere too
var shared = leaf(6); function* via(g, name) { var r = yield* g; P(name, 'done with', r); return name; }
var A = via(shared, 'A'), B = via(via(shared, 'C'), 'B'); for (var i = 0; i < 12; i++) { var w = [A, B, shared, B, A][i % 5]; P(i, w.next(i)); }
// asked for its next value while it runs, from within
var self; function* re() { yield 1; try { self.next(); } catch (e) { P('inner: ' + e.constructor.name); } yield 2; } self = via(via(re(), 'x'), 'y'); drain(self, g => g.next());
var inn; function* re2() { yield 1; try { P('outer resumed', o2.next()); } catch (e) { P('re2: ' + e.constructor.name); } yield 2; } inn = re2(); var o2 = via(via(inn, 'x2'), 'y2'); o2.next(); P(inn.next()); drain(o2, g => g.next());
function* catches(g) { while (true) try { return yield* g; } catch (e) { P('caught', e.constructor.name, typeof e === 'string' ? e : ''); yield 'c'; } }
var inn3, o3; inn3 = (function* () { yield 1; P('o3', o3.next()); yield 3; })(); o3 = catches(inn3); o3.next(); P(inn3.next()); drain(o3, (g, i) => i > 4 ? g.return() : g.next());
// thrown inside, at several depths, caught on the way
function* bad(d, k) { if (d === 0) { yield 'b' + k; throw 'E' + k; } if (d % 3 === 0) { try { yield* bad(d - 1, k); } catch (e) { yield 'at ' + d + ' ' + e; if (k < 2) yield* bad(d - 1, k + 1); else throw e + '!'; } } else yield* bad(d - 1, k); }
drain(bad(7, 0), (g, i) => g.next(i)); drain(bad(2, 0), (g, i) => g.next(i));
// iterators that are none of the engine's generators: every yield* reads the result
function spy(n) { var i = 0; return { [Symbol.iterator]() { return this; }, next(v) { P('next', v); var k = i++; return { get done() { P('done?', k); return k >= n; }, get value() { P('value?', k); return 's' + k; } }; }, return(v) { P('return', v); return { done: true, value: v }; } }; }
function* foreign(n) { var r = yield* spy(n); P('foreign got', r); return r; }
drain(via(via(foreign(2), 'f1'), 'f2'), (g, i) => g.next(i)); P([...via(foreign(2), 'f3')]); for (var x of via(via(foreign(3), 'f4'), 'f5')) { P('of', x); if (x === 's1') break; }
var flip = 0; function* odd() { yield* { [Symbol.iterator]() { return { next: () => ({ get done() { return flip++ % 3 === 2; }, value: 'flip' }) }; } }; return 'oddret'; } drain(via(via(odd(), 'g1'), 'g2'), (g, i) => g.next(i));
// next replaced, for the generators that follow, or on one
var GP = Object.getPrototypeOf(function* () {}.prototype), nx = GP.next; var one = leaf(3); one.next = function (v) { P('own next', v); return nx.call(this, v); }; drain(via(one, 'own'), (g, i) => g.next(i));
var run = via(via(leaf(4), 'p1'), 'p2'); run.next(); GP.next = function (v) { P('patched', v); return nx.call(this, v); }; drain(run, (g, i) => nx.call(g, i)); drain(via(leaf(1), 'p3'), (g, i) => g.next(i)); GP.next = nx;
// the generator's own prototype, results of a proxy, null results
try { [...via({ [Symbol.iterator]: () => ({ next: () => 5 }) }, 'n')]; } catch (e) { P(e.constructor.name); }
// a walk of a tree
class T { constructor(k, l, r) { this.k = k; this.l = l; this.r = r; } } function mk(a, b) { if (a > b) return null; var m = (a + b) >> 1; return new T(m, mk(a, m - 1), mk(m + 1, b)); }
function* walk(t) { if (t) { yield* walk(t.l); yield t.k; yield* walk(t.r); } } function* walkR(t, d) { if (!t) return 0; var a = yield* walkR(t.l, d + 1); yield t.k * d; var b = yield* walkR(t.r, d + 1); return a + b + 1; }
var tree = mk(0, 200); for (var rep = 0; rep < 30; rep++) { var s = 0, c = 0; for (var v of walk(tree)) { s = (s * 31 + v) | 0; c++; if (rep % 5 === 4 && c > 77) break; } var h = 0, it = walkR(tree, 0), y; while (!(y = it.next()).done) h = (h * 33 + y.value) | 0; if (rep % 9 === 0) P(s, c, h, y.value); }
function* deep(n) { if (n) yield* deep(n - 1); else for (var i = 0; i < 5; i++) yield i; } P([...deep(400)]); var many = 0; for (var i = 0; i < 40; i++) for (var x of deep(i)) many += x; P(many);
// stacks
function* sa() { yield 1; throw new Error('deep'); } function* sb() { yield* sa(); } function* sc() { yield* sb(); } var g = sc(); g.next(); try { g.next(); } catch (e) { P(e.stack.split('\n').filter(l => /at s[abc] /.test(l)).map(l => l.trim().split(' ')[1]).join()); } P(new Error('x').stack.split('\n').some(l => /at s[abc] /.test(l)));
out.join('\n')
