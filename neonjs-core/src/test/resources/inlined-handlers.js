// Calls of functions with exception handlers and for-of loops, compiled in place (inlined-handlers.txt: Node.js 24's results).
var out = [], log = [];
function show(v) { return typeof v === 'string' ? v : v instanceof Error ? v.name : v === undefined ? 'undefined' : JSON.stringify(v); }
function run(name, f, n = 60) { var last = []; for (var i = 0; i < n; i++) { log.length = 0; var r; try { r = f(i); } catch (e) { r = 'threw ' + show(e); } last.push(show(r) + (log.length ? ' ' + log.join() : '')); } out.push(name + ': ' + last.filter((_, i) => i % 7 === 0 || i > n - 4).join(' | ')); }

// what a handler gives, with the caller's values used after it
function safe(o) { try { return o.v.w; } catch (e) { return 'none'; } }
run('safe', i => { var a = i * 2, r = safe(i % 3 ? { v: { w: i } } : {}); return [a, r, i]; });
function twice(o) { var r = 0; try { r = 1; o.f(); r = 2; o.f(); r = 3; } catch (e) { r = [r, e]; } finally { log.push('f' + r); } return r; }
run('twice', i => { var k = 0, before = 'b' + i; var r = twice({ f() { if (k++ === i % 3) throw i; } }); return [before, k, r]; });
// an object made before the call, changed in the block and read by the handler and after
function change(p, i) { try { p.x = i; if (i % 4 === 1) null.y; p.y = i + 1; if (i % 4 === 2) undefined.z; p.x = p.y; } catch { p.z = p.x + p.y; } return p; }
run('change', i => { var p = { x: -1, y: -2 }; change(p, i); return [p.x, p.y, p.z]; });
run('changeNew', i => { class P { constructor() { this.x = -1; this.y = -2; } } var p = new P; var q = change(p, i); return [p === q, p.x, p.y, 'z' in p]; });
// a string appended to in the block, read as it was by the handler
function append(s, i) { var t = s; try { t += 'a'; t += i; if (i & 1) throw t; t += 'c'; } catch (e) { return s + '|' + t + '|' + e; } return s + t; }
run('append', i => { var s = 'x'; for (var k = 0; k < 3; k++) s += k; var r = append(s, i); s += '!'; return r + s; });
// a variable a callback made in place changes
run('captured', i => { var n = 0, inc = k => { n += k; if (n > 5 && i & 1) throw n; return n; }; function go(a) { try { for (var k of a) inc(k); return 'done'; } catch (e) { return e; } } var r = go([1, 2, 3, i]); return [r, n]; });
// nested: which handler, and the calls a trace has
function inner(i) { try { if (i % 5 === 0) throw new RangeError('inner'); if (i % 5 === 1) throw i; return 'i'; } catch (e) { if (e === i) throw 'again' + e; return e.message; } }
function middle(i) { var r = 'm'; try { r += inner(i); } finally { log.push(r); } return r; }
function outer(i) { try { return middle(i) + 'o'; } catch (e) { return 'caught ' + e; } }
run('nested', outer);
function at(e, n) { return e.stack.split('\n').slice(1, 1 + n).map(l => (/at (?:new )?(\w+)/.exec(l) || [])[1]).join('<'); }
function make(i) { try { null.x; } catch (e) { return new Error('m'); } }
function trace(i) { try { return make(i); } catch (e) { return e; } }
run('trace', i => at(trace(i), 2));
function late(i) { try { null.x; } catch { } return new Error('late'); }
run('traceAfter', i => { var a = late(i); return at(a, 1); });
// how deep calls go is counted right however often a handler ran
function deep(n) { return n === 0 ? 0 : 1 + deep(n - 1); }
run('depth', i => { for (var k = 0; k < 300; k++) { safe({}); outer(k); } return deep(500); }, 30);
// loops over arrays: changed, with holes, left early, their iterator watched
function sum(a) { var s = 0; for (var x of a) s += x; return s; }
run('sum', i => sum(i % 9 === 8 ? [1, , 3] : i % 9 === 7 ? new Set([4, 5]) : i % 9 === 6 ? 'ab' : [1, 2, i]));
function grow(a) { var n = 0; for (var x of a) { n += x; if (a.length < 9) a.push(x + 1); if (x === 3) a.shift(); } return [n, a.length]; }
run('grow', i => grow([1, i % 4]));
function shrink(a) { var s = ''; for (const x of a) { s += x; a.length = a.length - 1; } return s; }
run('shrink', i => shrink(Array.from({ length: i % 7 }, (_, k) => k)));
function find(a, v) { for (const o of a) if (o.v === v) return o; return null; }
run('find', i => { var a = [{ v: 1 }, { v: 2 }, { v: 3 }]; return [find(a, i % 4), a.length]; });
function rows(m) { var t = 0; for (const r of m) for (const [k, v] of r) { if (v === 7) break; if (k === 2) continue; t += k * v; } return t; }
run('rows', i => rows([[[1, 2], [2, 3]], [[3, i % 8], [4, 1]], []]));
function calls(a, ...more) { for (var f of a) f(...more); }
run('calls', i => { var s = 0; calls([(x, y) => { s += x * y; }, x => { s -= x; }, () => { log.push('n'); }], i, 3); return s; });
function mapLoop(m) { var s = ''; for (var [k, v] of m) s += k + v; for (var k of m.keys()) s += k; return s; }
run('mapLoop', i => mapLoop(new Map([[i, 1], ['b', i]])));
function throwsIn(a, i) { for (var x of a) if (x === i % 5) throw 'x' + x; return 'end'; }
run('throwsIn', i => throwsIn([0, 1, 2, 9], i));
function* gen(a) { for (const x of a) { try { yield x; } finally { log.push('g' + x); } } }
run('gen', i => { var s = 0; for (const x of gen([1, 2, 3])) { s += x; if (s > i % 7) break; } return s; });
function keys(o) { var s = ''; for (var k in o) { if (k === 'z') break; s += k; } return s; }
run('keys', i => keys(i % 4 ? { a: 1, b: i, z: 1, c: 2 } : [5, 6]));
function pattern([a, b = 'd', ...c], { p, ...q }) { return [a, b, c, p, q]; }
run('pattern', i => pattern(i % 5 === 4 ? 'xyz' : [i, undefined, 3, 4], { p: i, r: 1 }));
function swap(a) { [a[0], a[1]] = [a[1], a[0]]; return a; }
run('swap', i => swap([i, 'b']));
function jump(a) { for (;;) { try { for (var x of a) { try { if (x > 2) return 'r' + x; if (x === 2) break; } finally { log.push(x); } } return 'end'; } finally { log.push('o'); } } }
run('jump', i => jump([0, i % 4, 5]));

// then the iterators' prototype gets a return method, in the middle of a loop too; and another next, and another @@iterator
var AIP = Object.getPrototypeOf([][Symbol.iterator]()), next = AIP.next;
function leave(a, i) { for (var x of a) { if (x === 1 && i > 40) AIP.return = function () { log.push('return'); return {}; }; if (x === 2) break; if (x === 3) throw x; } return x; }
run('leave', i => leave([0, 1, i % 4], i));
run('leaveFind', i => find([{ v: 1 }, { v: 2 }], i % 3));
run('leaveThrow', i => throwsIn([4, 3, 2, 1, 0], i));
run('leavePattern', i => pattern([i, 1, 2], { p: 1 }));
delete AIP.return;
run('intactAgain', i => find([{ v: 1 }, { v: 2 }], i % 3));
function change2(a, i) { var s = 0; for (var x of a) { if (x === 1 && i > 30) AIP.next = function () { log.push('n'); return next.call(this); }; s += x; } return s; }
run('next', i => change2([0, 1, 2], i));
AIP.next = next;
var iterator = Array.prototype[Symbol.iterator];
Array.prototype[Symbol.iterator] = function () { log.push('it'); return iterator.call(this); };
run('iterator', i => sum([i, 1]));
Array.prototype[Symbol.iterator] = iterator;
run('sumAgain', i => sum([i, 1]));
class Sub extends Array { [Symbol.iterator]() { log.push('sub'); return super[Symbol.iterator](); } }
run('sub', i => sum(i % 2 ? Sub.of(1, i) : [1, i]));
var holes = 0;
run('hole', i => {
  var a = [1, , i], r;
  if (i > 30) Object.defineProperty(Array.prototype, 1, { get() { holes++; return 5; }, configurable: true });
  try { r = sum(a); } finally { delete Array.prototype[1]; }
  return [r, holes];
});
// what iterating is, written between loops that are compiled together, by code that wrote the same until now
function other() { log.push('o'); return next.call(this); }
function between(a, q) { var s = 0; for (const x of a) s += x; AIP.next = q; for (const x of a) s += x; AIP.next = next; for (const x of a) s += x; return s; }
run('between', i => between([1, 2], i > 50 ? other : next));
function inLoop(a, q, o) { var s = 0; for (var k = 0; k < 3; k++) { for (const x of a) { s += x; o.v = s; } AIP.next = k === 1 ? q : next; } AIP.next = next; return s; }
run('inLoop', i => inLoop([1, 2], i > 50 ? other : next, { v: 0 }));
function counted() { log.push('c'); return iterator.call(this); }
function symbols(a, q) { var s = 0; for (var k = 0; k < 3; k++) { for (const x of a) s += x; Array.prototype[Symbol.iterator] = k === 1 ? q : iterator; } Array.prototype[Symbol.iterator] = iterator; return s; }
run('symbols', i => symbols([1, 2], i > 50 ? counted : iterator));
var IP = Object.getPrototypeOf(AIP);
function returning(a, p, i) { var s = 0; for (var k = 0; k < 3; k++) { for (const x of a) { s += x; if (x === 2) break; } if (k === 1 && i > 50) p.return = function () { log.push('r'); return {}; }; else p.other = i; } delete p.return; return s; }
run('returning', i => returning([1, 2, 3], i > 50 ? IP : {}, i));
delete IP.other;
run('afterAll', i => find([{ v: 1 }, { v: 2 }], i % 3));
out.join('\n');
