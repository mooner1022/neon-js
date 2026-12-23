// Properties read, written and called through objects of several layouts and classes: as many as a cache holds, more, and
// others that come once the code is compiled (JsIr.LOAD_SLOTS, STORE_SLOTS, IrBuilder.inlineTargets, Shape.found).
var out = [];
function show(v) { return Object.is(v, -0) ? '-0' : typeof v === 'object' && v ? '{' + Object.keys(v) + '}' : typeof v === 'function' ? 'function' : typeof v + ' ' + String(v); }
function attempt(f) { try { return f(); } catch (e) { return e.name; } }

// objects of n layouts, `v` in another slot of each
function layouts(n) { var l = []; for (var k = 0; k < n; k++) { var o = {}; for (var j = 0; j < k; j++) o['p' + j] = j; o.v = k + 1; o.w = 'w' + k; l.push(o); } return l; }
function readAll(l, turns) { var s = 0; for (var i = 0; i < turns; i++) s += l[i % l.length].v; return s; }
function writeAll(l, turns) { for (var i = 0; i < turns; i++) l[i % l.length].v = i; var s = 0; for (var o of l) s += o.v; return s; }
function addAll(l, turns) { for (var i = 0; i < turns; i++) { var o = l[i % l.length]; o.v += 0.5; if (o.v > 90) o.v = 1; } return l.map(o => o.v).join(); }
[1, 2, 3, 4, 7, 8, 9, 14, 40].forEach(function (n) {
  var r = eval('(' + readAll + ')'), w = eval('(' + writeAll + ')'), a = eval('(' + addAll + ')'), l = layouts(n);
  out.push(n + ' ' + r(l, 4000) + ' ' + w(l, 4000) + ' ' + r(l, 4000) + ' ' + a(l, 4000));
  // what the code has not seen: other layouts, an array, a function, primitives, null, an accessor, one absent
  var others = [{ v: 5, z: 1 }, Object.create({ v: 6 }), [1, 2], function v() {}, 'text', 7, Object.freeze({ v: 8 }), { get v() { return 9; }, set v(x) { this.seen = x; } }, new Proxy({ v: 10 }, {}), null, undefined];
  others.forEach(function (o) {
    out.push(show(attempt(() => r([o], 40))) + ' ' + show(attempt(() => (function (l) { 'use strict'; return w(l, 40); })([o]))) + ' ' + show(o) + ' ' + (o ? o.seen : ''));
  });
  out.push(r(l, 400) + ' ' + w(l, 400));
});

// a value of another kind, late: a string, undefined, an object where numbers were; the cell of a number shared
(function () {
  function f(l, n) { var s = ''; for (var i = 0; i < n; i++) { var o = l[i % l.length]; s = o.v + i; o.v = i & 3 ? i : -0; } return show(s) + show(l[0].v); }
  var l = layouts(3);
  for (var k = 0; k < 200; k++) f(l, 9);
  out.push(f(l, 9));
  l[1].v = 'str'; out.push(f(l, 2)); l[2].v = undefined; out.push(f(l, 3)); l[0].v = { valueOf: () => 3 }; out.push(f(l, 1) + f(l, 9));
})();
(function () {
  // the same object under two names, its number held in a cell by one of them
  function f(a, l, n) { var s = 0; for (var i = 0; i < n; i++) { a.v += 1; l[i % l.length].v = i % 5 === 4 ? i / 2 : i; s += a.v; } return s + ' ' + a.v; }
  var l = layouts(3);
  for (var k = 0; k < 200; k++) f(layouts(1)[0], l, 9);
  out.push(f(l[0], l, 9) + ' ' + f(l[1], l, 10) + ' ' + f(l[2], l, 11));
  l[1].v = 1; l[0].v = 'x'; out.push(f(l[0], l, 9));
})();

// methods of several classes, called in place: their results, `this`, arguments, errors; a method replaced late
function classes(n) {
  var made = [];
  for (let k = 0; k < n; k++) {
    let C = class { constructor(v) { this['q' + k] = 0; this.v = v; } };
    C.prototype.m = [function (x) { return this.v * x; }, function (x, y) { return y === undefined ? this.v : y; }, function () { return arguments.length + this.v; },
      function (x) { if (x >= 7777) throw new RangeError('at ' + x); return this.v - x; }, function (x) { 'use strict'; this.v = x; return x; }, (x) => x + 0.5,
      function (x) { return [x, this.v]; }, function (x) { for (var j = 0, t = 0; j < 3; j++) t += this.v; return t; }, function () { return this; }, function () {}][k % 10];
    made.push(C);
  }
  return made;
}
[2, 3, 5, 8, 10].forEach(function (n) {
  var call = eval('(function (l, n, x) { var s = []; for (var i = 0; i < n; i++) { var r = l[i % l.length].m(x + i); if (i % 97 === 5) s.push(show(r)); } return s.join(); })');
  var C = classes(n), l = C.map((K, k) => new K(k + 0.5));
  for (var k = 0; k < 30; k++) call(l, 100, k & 7);
  out.push(n + ' ' + call(l, 600, 1));
  out.push(attempt(() => call(l, 100, 7700)) + ' ' + attempt(() => call(l.concat([{ m: null }]), 100, 1)) + ' ' + attempt(() => call(l.concat([{ m: Math.abs }]), 200, -120)));
  C[0].prototype.m = function (x) { return 'other' + x; };
  out.push(call(l, 600, 1));
  l[1].m = (x) => 'own' + x;
  out.push(call(l, 600, 1));
  Object.setPrototypeOf(l[0], C[1].prototype);
  out.push(call(l, 600, 1));
});

// where a call was made from, in a trace through one of several bodies built in place
(function () {
  function a() { return new Error('x').stack.split('\n').length > 1; } function b() { return 1; } function c(f) { return f(); }
  var s = 0; for (var i = 0; i < 3000; i++) s += c(i % 3 ? a : b); out.push(s);
  function tail(f, n) { 'use strict'; return f(n); } function d(n) { return n + 1; } function e(n) { return n - 1; } function g(n) { return n > 0 ? tail(g, n - 1) : 'end'; }
  var t = 0; for (i = 0; i < 3000; i++) t += tail(i & 1 ? d : e, i); out.push(t + tail(g, 50));
})();

// prototypes that change under caches given up on: a property added nearer, removed, made an accessor
(function () {
  var base = { p: 'base' }, l = [];
  for (var k = 0; k < 60; k++) { var o = Object.create(k & 1 ? base : Object.create(base)); o['k' + k] = k; l.push(o); }
  function read() { var s = ''; for (var i = 0; i < l.length; i++) s += l[i].p; return s; }
  function put(v) { for (var i = 0; i < l.length; i++) l[i].p = v; }
  for (k = 0; k < 40; k++) read();
  out.push(read() === 'base'.repeat(60));
  Object.getPrototypeOf(l[0]).p = 'near'; out.push(read());
  delete base.p; out.push(read().length);
  Object.defineProperty(base, 'p', { get() { return Object.keys(this)[0] === 'k3' ? 'three' : 'g'; }, set(v) { this.got = v; }, configurable: true }); out.push(read());
  for (k = 0; k < 40; k++) put(k);
  out.push(l[0].p + ' ' + l[1].got + ' ' + Object.keys(l[3]) + ' ' + Object.keys(l[4]));
  Object.defineProperty(base, 'p', { value: 1, writable: false }); put('no'); out.push(show(l[0].p) + show(l[1].p) + Object.keys(l[5]));
  Object.preventExtensions(l[2]); l.forEach(o => { o.fresh = 1; }); out.push(l.map(o => o.fresh ? 1 : 0).join(''));
})();
if (typeof print === 'function') print(out.join('\n')); else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
