// for-of loops around handlers and in each other
var out = [], M = [[1, 2.5, 3], [4, 5, 6.5], [7, 8, 9]], P = [['a', 1], ['b', 2], ['c', 3]];
function rows(m) { var s = 0; for (var r of m) for (var x of r) s += x; return s; }
function three(m) { var s = 0; for (var r of m) for (var x of r) for (var y of m[0]) s += x * y; return s; }
function tryIn(a, f) { var s = 0; for (var x of a) { try { s += f(x); } catch (e) { s += e.length; } } return s; }
function tryNext(a, f) { var s = ''; for (var x of a) { try { if (x === 2) continue; if (x === 5) break; s += f(x); } catch (e) { s += '(' + e + ')'; continue; } finally { s += '.'; } s += ';'; } return s; }
function throws(m, at) { var n = 0; try { for (var r of m) for (var x of r) { n++; if (x === at) throw x; } } catch (e) { return n + ':' + e; } return 'none' + n; }
function deep(m, f) { var s = ''; for (var r of m) { try { for (var x of r) { try { s += f(x); } catch (e) { s += '<' + x + '>'; if (x === 8) throw 'out'; } } } catch (e) { s += e; } } return s; }
function grow(a) { var n = 0; for (var x of a) { try { if (x < 3) a.push(x + 1); n += x; if (n > 60) throw 1; } catch (e) { return -n; } } return n; }
function pairs(p) { var s = ''; for (var [k, v] of p) for (var [k2, v2] of p) s += k + k2 + v * v2; return s; }
function rethrow(a, f) { var s = 0; for (var x of a) { try { s += f(x); } catch (e) { if (e === 'stop') throw s + 'at' + x; s += 100; } } return s; }
function* gen(m) { for (var r of m) for (var x of r) { try { if (x === 5) throw 'five'; yield x; } catch (e) { yield e; } } }
function* quiet(m) { var s = 0; for (var r of m) for (var x of r) { try { if (x === 5) throw 1; s += x; } catch (e) { s += 0.5; } } yield s; }
function late(m, f) { var c = 0; for (var r of m) { for (var x of r) { c += f(x); } try { c += f(r); } catch (e) { c += 1; } } return c; }
function held(a) { var fs = []; for (let x of a) { try { fs.push(() => x); if (x === 2) throw x; } catch (e) { fs.push(() => -x); } } return fs.map(f => f()).join(); }
function id(x) { return x; } function bad(x) { if (x === 3 || x === 8) throw 'three'; return x; } function stop(x) { if (x === 4) throw 'stop'; if (x === 2) throw 'go'; return x; }
var closed = 0;
function run(k) {
  var r = [rows(M), three(M), tryIn([1, 2, 3, 4], bad), tryIn([1, 2, 4], id), tryNext([1, 2, 3, 4, 5, 6], bad), throws(M, 5), throws(M, 50), deep(M, bad), grow([1, 2]), pairs(P)];
  try { r.push(rethrow([1, 2, 3], stop)); r.push(rethrow([1, 2, 3, 4, 5], stop)); } catch (e) { r.push(e); }
  r.push([...gen(M)].join('/'), [...quiet(M)].join(), late(M, x => typeof x === 'number' ? x : bad(8)), held([1, 2, 3]));
  return r.join(' ');
}
var first = run(0), same = 0;
for (var k = 0; k < 600; k++) if (run(k) === first) same++;
out.push(first, same);
// what the loops cannot take: holes, other iterables, what grows past the dense elements, the prototypes changed
out.push(rows([[1, , 3], new Set([4, 5]), 'ab', new Map([[1, 2]]), [6]]), tryIn(new Set([1, 3, 5]), bad), deep([[1, , 3], [8, 2], 'xy'], bad));
class It { constructor(a) { this.a = a; } [Symbol.iterator]() { var i = 0, a = this.a; return { next: () => ({ done: i >= a.length, value: a[i++] }), return() { closed++; return {}; } }; } }
out.push(rows([[1, 2], new It([3, 4]), [5]]), throws([[1, 2], new It([3, 5, 7]), [5]], 5), throws(new It([[1, 5]]), 5), closed);
var AP = Object.getPrototypeOf([][Symbol.iterator]());
AP.return = function () { closed += 100; return {}; };
out.push(throws(M, 5), closed, deep(M, bad), closed, tryNext([1, 3, 5, 6], bad), closed, run(0) === first, closed);
delete AP.return;
out.push(run(0) === first, closed);
var next = AP.next, calls = 0; AP.next = function () { calls++; return next.call(this); };
out.push(run(0) === first, calls); AP.next = next; out.push(run(1) === first, calls);
out.join('\n');
