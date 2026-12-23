// Number properties read and written again, held as their slot's cell by the optimizing tier (jit.opt.IrBuilder.cells):
// what every other way to the slot sees, and what the code sees after those. Prints a line for each step.
var out = [];
function show(name, v) { out.push(name + ' ' + (typeof v === 'object' ? JSON.stringify(v, function (k, x) { return typeof x === 'number' && (x !== x || Object.is(x, -0) || x === Infinity) ? 'n:' + (Object.is(x, -0) ? '-0' : x) : typeof x === 'bigint' ? x + 'n' : x === undefined ? 'undefined' : x; }) : String(v))); }
function warm(f, make, n) { var r; for (var i = 0; i < (n || 30); i++) r = f(make(i), i); return r; }
function P(x, y) { this.x = x; this.y = y; this.z = 0; this.u = 1.5; this.v = 2.5; this.w = 0; }
P.prototype.add = function (d) { this.x += d; this.w += d; return this.x; };
P.prototype.sum = function () { return this.x + this.y + this.z + this.u + this.v + this.w; };

// one object, slots of the object itself and of its array
function steps(p) { for (var i = 0; i < 20; i++) { p.x += 0.5; p.w += p.x; p.y -= 1; p.v *= 1.25; } return p; }
show('steps', warm(steps, function (i) { return new P(i, 2); }));

// the same object under two names, and another of its shape
function aliased(a, b) { for (var i = 0; i < 10; i++) { a.x += 1; b.x += 10; a.x += b.x; b.y += a.x; a.y -= b.y; } return a.x + ',' + b.x + ',' + a.y; }
var last; for (var i = 0; i < 40; i++) { var p = new P(i, 1), q = i % 3 ? p : new P(2, i); last = aliased(p, q); if (i > 30) show('aliased' + i, last + ' ' + p.x + ' ' + q.y); }

// a name that starts to hold something else, in the middle of a loop
function changes(a, b, k, v) { var s = ''; for (var i = 0; i < 8; i++) { a.x += 1; if (i === k) b.x = v; a.x += 2; s += typeof a.x + a.x + ';'; } return s; }
for (var i = 0; i < 60; i++) {
  var p = new P(i, 1), v = i < 40 ? 7 : [undefined, 'str', null, 4n, { valueOf: function () { return 3; } }, true, -0, NaN][i % 8], r;
  try { r = changes(p, i & 1 ? p : new P(1, 1), i % 8, v); } catch (e) { r = e.name; }
  if (i > 35) show('changes' + i, r);
}

// written as a string and as a number by the same loop
function mixed(a, b) { for (var i = 0; i < 12; i++) { a.x = +a.x + 1; b.x = 's' + i; b.x = i; a.x += 1; } return a.x; }
for (var i = 0; i < 40; i++) { var p = new P(i, 1); r = mixed(p, i % 4 ? new P(0, 0) : p); } show('mixed', r);

// read as a value under another name, in place: the cell stays the slot's
function boxes(a, b) { var r = []; for (var i = 0; i < 6; i++) { a.x += 0.5; r.push(b.x); a.x += 1; a.w += 1; r[0] = b.w; a.w += a.x; } return r + ',' + a.x + ',' + a.w; }
show('boxes', warm(function (p, i) { return boxes(p, i % 3 ? p : new P(1, 1)); }, function (i) { return new P(i, 2); }));

// read between by code that is not in place
var seen = [];
function reads(p) { for (var i = 0; i < 6; i++) { p.x += 0.25; JSON.stringify(p); p.x += 0.25; seen = Object.values(p); p.x += seen[0]; p.w += p.sum(); } return p; }
show('reads', warm(reads, function (i) { return new P(i, 2); }));
function values(p) { for (var i = 0; i < 6; i++) { p.x += 0.25; seen = Object.values(p); p.x += seen[0]; } return p; }
show('values', warm(values, function (i) { return new P(i, 2); }));
function entries(p) { for (var i = 0; i < 6; i++) { p.x += 0.25; seen = Object.entries(p); p.x += seen[0][1] + Object.keys(p).length; } return p; }
show('entries', warm(entries, function (i) { return new P(i, 2); }));

// copies have cells of their own
function copies(p) { var list = []; for (var i = 0; i < 6; i++) { p.x += 0.5; var c = { ...p }; c.x += 100; p.x += 1; list.push(c, Object.assign({}, p)); } p.x += 1; return list.concat(p); }
show('copies', warm(copies, function (i) { return new P(i, 2); }));

// properties added, deleted and defined again while the object is written
function grows(p) { for (var i = 0; i < 6; i++) { p.x += 1; p['k' + i] = i; p.x += 0.5; } for (var i = 0; i < 6; i++) { p.k3 += p.x; p.x -= 1; } return p; }
show('grows', warm(grows, function (i) { return new P(i, 2); }));
function shrinks(p, i) { for (var k = 0; k < 6; k++) { p.x += 1; if (k === 3) { delete p.y; p.y = 5; } p.x += 1; p.y += p.x; } return p; }
show('shrinks', warm(shrinks, function (i) { return new P(i, 2); }));
var log = 0;
function defines(p, i) { for (var k = 0; k < 6; k++) { p.x += 1; if (k === 4 && i > 20) Object.defineProperty(p, 'x', { get: function () { log++; return 40; }, set: function (v) { log += v; }, configurable: true }); p.x += 1; } return p.x + ',' + log; }
show('defines', warm(defines, function (i) { return new P(i, 2); }));
function frozen(p, i) { 'use strict'; var k = 0; try { for (; k < 6; k++) { p.x += 1; if (k === 4 && i > 20) Object.freeze(p); p.x += 1; } } catch (e) { return e.name + k + ',' + p.x; } return p.x; }
show('frozen', warm(frozen, function (i) { return new P(i, 2); }));

// ints: past their range, -0, the value of the expression
function ints(o) { var s = 0; for (var i = 0; i < 10; i++) { s += o.n++; s += ++o.n; s -= o.m--; o.big += 1000000000; o.zero *= -1; } return [s, o, Object.is(o.zero, -0)]; }
show('ints', warm(ints, function (i) { return { n: i, m: 5, big: 2147000000, zero: 0 }; }));
function posts(o) { var a = o.n++, b = o.n--, c = o.n += 5, d = (o.n -= 0.5); return [a, b, c, d, o.n]; }
show('posts', warm(posts, function (i) { return { n: i }; }, 200));

// methods compiled into their caller, `this` the object
function methods(p, i) { var s = 0; for (var k = 0; k < 10; k++) { s += p.add(k); s += p.sum(); p.y += s; } return s + ',' + p.y; }
show('methods', warm(methods, function (i) { return new P(i, 2); }));

// loops in loops: the object stays, the object changes, no iteration at all
function nested(a, i) { for (var i = 0; i < a.length; i++) { var p = a[i]; for (var j = i; j < a.length; j++) { var q = a[j]; p.x -= q.y * 0.5; p.w += 1; q.x += p.y * 0.25; q.w += p.w; } } return a; }
show('nested', warm(nested, function (i) { return [new P(i, 1), new P(2, i), new P(3, 3)]; }));
function none(p, n) { for (var i = 0; i < n; i++) p.x += 1; return typeof p.x; }
for (var i = 0; i < 40; i++) none({ x: 1 }, 5); show('none', none({ x: 'a' }, 0) + none({ x: 'a' }, 1) + none({}, 1));

// exceptions between the read and the write, and after
function bad(k) { if (k === 5) throw new Error('bad'); return k; }
function throws(p) { var s = ''; for (var i = 0; i < 8; i++) { try { p.x += 1; p.x += bad(i); p.y += 1; } catch (e) { s += p.x; p.x += 0.5; } finally { p.w++; } } return s + ',' + p.x + ',' + p.y + ',' + p.w; }
show('throws', warm(throws, function (i) { return new P(i, 2); }));

// suspended between, and written by others meanwhile
function* gen(p) { for (var i = 0; i < 6; i++) { p.x += 1; p.x += yield p.x; p.y += p.x; } }
function drive(p, i) { var g = gen(p), s = 0, r = g.next(); while (!r.done) { s += r.value; p.x = i % 2 ? p.x * 2 : p.x + 0.5; r = g.next(1); } return s + ',' + p.x + ',' + p.y; }
show('gen', warm(drive, function (i) { return new P(i, 2); }) + ' ' + warm(drive, function (i) { return new P(1, 2); }, 31));

// inherited until written
function inherits(o) { for (var i = 0; i < 6; i++) { o.x += 1; o.w += o.x; } return Object.keys(o) + JSON.stringify(o); }
var proto = new P(3, 4); show('inherits', warm(inherits, function () { return Object.create(proto); })); show('proto', proto);
function writesProto(o) { var h = Object.getPrototypeOf(o), s = 0; for (var i = 0; i < 6; i++) { h.x += 1; s += o.x; h.x += 0.5; s += o.x; } return s; }
show('writesProto', warm(writesProto, function () { return Object.create({ x: 1 }); }));

// entered from the interpreter in the middle of the loop
function long(a, b) { var s = 0; for (var i = 0; i < 4000; i++) { a.x += 0.5; b.x -= 0.25; if (i === 3000) b.y = 'now'; a.y += b.x; s += a.x; } return s + ',' + a.y; }
var p = new P(1, 2); show('long', long(p, p)); show('long', long(new P(1, 2), new P(3, 4))); show('long', p);
out.join('\n');
if (typeof print === 'function') print(out.join('\n')); else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
