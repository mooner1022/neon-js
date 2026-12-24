// Calls whose arguments are a list of another length each time, by apply and by spread.
var out = [], id = 0, log = [];
function show(v) { return v === undefined ? 'u' : Object.is(v, -0) ? '-0' : Array.isArray(v) ? '[' + v.map(show).join() + ']' : typeof v === 'symbol' ? 'sym' : typeof v === 'string' ? JSON.stringify(v) : String(v); }
function attempt(f) { try { return show(f()); } catch (e) { return e.name + (e.name === 'RangeError' ? ': ' + e.message : ''); } }
var sum2 = '(a, b) { return a + b; }', all = '() { return arguments.length + ":" + [].slice.call(arguments).map(show).join(); }';
var targets = {
  none: 'function () { return 7; }', one: 'function (a) { return [a]; }', two: 'function ' + sum2, three: 'function (a, b, c) { return [c, b, a]; }',
  five: 'function (a, b, c, d, e) { return [e, d, c, b, a]; }', args: 'function ' + all, rest: 'function (a, ...r) { return [a, r.length, r]; }',
  dflt: 'function (a = 1, b = a + 1) { return [a, b]; }', pattern: 'function ([x] = [5], { y } = { y: 6 }) { return [x, y]; }',
  arrow: '(a, b) => [b, a]', self: 'function (a) { "use strict"; return [this === undefined ? "none" : typeof this, a]; }',
  loose: 'function (a, b) { return [typeof this, b]; }', closure: '(n => function (a, b) { n = (n + 1) % 3; return [n, a, b]; })(0)',
  gen: 'function* (a, b) { yield a; yield b; }', thrower: 'function (a, b) { if (b === undefined) throw new RangeError("no b " + a); return b; }',
  bound: '(function (a, b, c) { return [this.k, a, b, c]; }).bind({ k: 1 }, "x")', max: 'Math.max', chars: 'String.fromCharCode', push: 'Array.prototype.concat',
  made: 'function (a, b) { return () => [a, b]; }', assigned: 'function (a, b) { a = b; b = 1; return [a, b, arguments.length]; }',
};
var lists = [[1, 2], [3], [], [1, 2, 3], [4, 5, 6, 7], ['s', 't'], [1.5], [8, 9], [undefined, null], [1, 2, 3, 4, 5, 6, 7, 8, 9, 10]];
var ways = {
  apply: 'return f.apply(t, l);', applySelf: '"use strict"; return f.apply(this, l);', spread: 'return f(...l);', spreadOne: 'return f("p", ...l);', spreadTwo: 'return f("p", l.length, ...l);',
  spreadThree: 'return f(1, 2, 3, ...l);', member: 'var o = { f }; return o.f(...l);', memberOne: 'var o = { f }; return o.f(l[0], ...l);', both: 'return f(...l, ...l);', after: 'return f(...l, "z");',
};
function result(v) { return typeof v === 'function' ? v() : v && typeof v === 'object' && v.next ? [...v] : v; }
for (var t in targets) for (var w in ways) {
  var f = new Function('show', 'return ' + targets[t] + '//' + id++)(show), call = new Function('f', 't', 'l', ways[w] + '//' + id++), r = [];
  for (var i = 0; i < 240; i++) { var v = attempt(() => result(call(f, 'T', lists[i % 7 % 3]))); if (i < 3) r.push(v); }
  for (var l of lists) r.push(attempt(() => result(call(f, 'T', l))));
  out.push(t + ' ' + w + ' ' + r.join(' '));
}
// what is no plain array, and holes: seen once the code is made for arrays
var odd = {
  hole: () => [1, , 3], hole2: () => [, 2], sparse: () => { var a = [1]; a[5] = 6; return a; }, args: () => (function () { return arguments; })(1, 2), typed: () => new Int8Array([5, 6]),
  like: () => ({ length: 2, 0: 'a', 1: 'b' }), string: () => 'xy', nothing: () => undefined, nul: () => null, number: () => 5, set: () => new Set([1, 2]), sub: () => (class extends Array {}).from([3, 4]),
  long: () => { var a = [1, 2]; a.length = 4; return a; }, own: () => { var a = [1, 2]; a[Symbol.iterator] = function* () { yield 'i'; }; return a; }, getter: () => Object.defineProperty([1, 2], 0, { get() { return 'g'; } }),
};
for (var o in odd) for (var w of ['apply', 'spread', 'spreadOne', 'member']) for (var t of ['two', 'args', 'three', 'max', 'dflt']) {
  var f = new Function('show', 'return ' + targets[t] + '//' + id++)(show), call = new Function('f', 't', 'l', ways[w] + '//' + id++);
  for (var i = 0; i < 240; i++) call(f, 0, lists[i % 3]);
  out.push(o + ' ' + w + ' ' + t + ' ' + attempt(() => call(f, 0, odd[o]())) + ' ' + attempt(() => call(f, 0, [1, 2])) + ' ' + attempt(() => call(f, 0, odd[o]())));
}
// other functions at the call, several, and what is none
for (var w of ['apply', 'spread', 'spreadTwo', 'member']) {
  var fs = ['two', 'three', 'args', 'none', 'five', 'rest', 'max'].map(t => new Function('show', 'return ' + targets[t] + '//' + id++)(show));
  for (var n of [1, 2, 3, 7]) {
    var call = new Function('f', 't', 'l', ways[w] + '//' + id++), r = [];
    for (var i = 0; i < 400; i++) call(fs[i % n], 0, lists[i % 3]);
    for (var i = 0; i < 14; i++) r.push(attempt(() => call(fs[i % 7], 0, lists[i % 10])));
    for (var bad of [undefined, {}, 'f', 5]) r.push(attempt(() => call(bad, 0, [1])));
    out.push('of ' + n + ' ' + w + ' ' + r.join(' '));
  }
}
// one function all through a loop, then another that reads the list itself; and what has apply but is no function
for (var w of ['f.apply(null, l)', 'f(...l)', 'f("p", ...l)']) {
  var loop = new Function('f', 'l', 'n', 'var r = []; for (var i = 0; i < n; i++) r[i % 3] = ' + w + '; return r //' + id++), two = (a, b) => [b, a];
  for (var i = 0; i < 60; i++) loop(two, lists[i % 3], 9);
  out.push('loop ' + show([loop(function () { return arguments.length; }, [1, 2, 3], 5), loop((...a) => a, [1, 2, 3], 5), loop(two, [1, 2, 3], 5)]));
}
function called(f, l) { try { return f.apply(null, l); } catch (e) { return e.message.includes('Function.prototype.apply was called on'); } }
for (var i = 0; i < 300; i++) called(i % 2 ? function () { return arguments[0]; } : a => a, lists[i % 3]);
out.push('no function ' + called(Object.create(Function.prototype), [1]) + called(a => a, [1]));
// wrappers: the list is what the wrapper was called with
function wrap(f) { return function (...a) { return f.apply(this, a); }; }
function wrap2(f) { return (...a) => f(...a); }
function wrap3(f) { return (x, ...a) => f(x, ...a); }
for (var mk of [wrap, wrap2, wrap3]) {
  var g = mk((a, b) => [a, b]), h = mk(function () { return arguments.length; }), r = '';
  for (var i = 0; i < 300; i++) { r = show([g(i), g(i, 2), g(), g(1, i, 3), h(i), h(1, 2, 3)]); }
  out.push('wrap ' + r);
}
// where the list changes as it is read, or while the call's operands are
var grow = [1, 2], early = new Function('f', 'l', 'return f.apply(l.push(9), l) // e'), late = new Function('f', 'l', 'return f(l.pop(), ...l) // l');
for (var i = 0; i < 300; i++) { early((a, b, c) => c, i % 2 ? [1] : [1, 2]); late((a, b, c) => c, i % 2 ? [1] : [1, 2, 3]); }
out.push(show([early((a, b, c) => [a, b, c], grow), late((a, b, c) => [a, b, c], grow), grow]));
// the prototype's elements and iterator changed later
var viaApply = new Function('f', 'l', 'return f.apply(null, l) // p'), viaSpread = new Function('f', 'l', 'return f(...l) // s'), three = (a, b, c) => [a, b, c];
for (var i = 0; i < 300; i++) { viaApply(three, lists[i % 4]); viaSpread(three, lists[i % 4]); }
Array.prototype[1] = 'P';
out.push(show([viaApply(three, [1]), viaSpread(three, [1]), viaApply(three, [1, , 3]), viaSpread(three, [1, , 3])]));
delete Array.prototype[1];
out.push(show([viaApply(three, [1]), viaApply(three, [1, , 3])]));
var it = Array.prototype[Symbol.iterator];
Array.prototype[Symbol.iterator] = function () { var k = 0; return { next: () => ({ done: k > 2, value: 'n' + k++ }) }; };
var changed = [viaApply(three, [1, 2]), viaSpread(three, [1, 2])];
Array.prototype[Symbol.iterator] = it;
out.push(show(changed), show([viaApply(three, [1, 2]), viaSpread(three, [1, 2])]));
// the trace names the callers, and an exception goes to the handler around the call
function where() { return new Error('w').stack.split('\n').slice(1, 4).map(l => /at (\w+)/.exec(l)[1]).join('<'); }
function deep(a, b) { return b === 'where' ? where() : a; }
function byApply(l) { return deep.apply(null, l); }
function bySpread(l) { return deep(...l); }
function guarded(f, l) { try { return f(...l); } catch (e) { return 'caught ' + e.message; } finally { log.push(l.length); } }
for (var i = 0; i < 300; i++) { byApply(lists[i % 4]); bySpread(lists[i % 4]); guarded((a, b) => { if (b === 3) throw new Error('x'); return a; }, lists[i % 4]); }
out.push(byApply([1, 'where']), bySpread([1, 'where']), guarded((a, b) => { throw new Error(a + b); }, [1, 2, 3]), String(log.length), 'end');
out.join('\n');
