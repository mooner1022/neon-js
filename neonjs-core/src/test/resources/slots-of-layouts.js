// One slot of two layouts is another property in each. What the functions at the end call has only seen objects of
// other layouts when they are compiled, in their loop, before the calls after it ever ran.
var out = [], N = 6000, log = function (name, v) { out.push(name + ': ' + JSON.stringify(v, function (k, x) { return x === undefined ? 'undefined' : x; })); };
function getX(o) { return o.x; }
function getY(o) { return o.y; }
function setY(o, v) { o.y = v; }
function incX(o) { o.x += 1; return o.x; }
function incY(o) { o.y += 1; return o.y; }
function addW(o, v) { o.w = v; }
function getW(o) { return o.w; }
function mk(x, y) { return { x: x, y: y }; }
function Made(x, y) { this.x = x; this.y = y; }
function both({ x, y = 3 }) { return x === undefined ? y : x; }
class A { #p; constructor(p) { this.#p = p; } static p(o) { return o.#p; } }
class B { #q; constructor(q) { this.#q = q; } static q(o) { return o.#q; } }
function reads(o, p) { return [getY(o), getX(p), getY(o), getX(p)]; }
function writes(o, p) { setY(o, 'new'); return [getX(p), getY(o)]; }
function counts(o, p) { return [incY(o), incX(p), incY(o), incX(p)]; }
function adds(o, p) { addW(o, 'w'); return [getW(o), getX(p), getY(p)]; }
function privates(o, p) { return [A.p(o), B.q(p)]; }
function throughPattern(o, p) { return [getY(o), both(p)]; }
function getter(o, p) { return [getY(o), getX(p)]; }
for (var i = 0; i < 300; i++) {
  reads({ y: i, q: 1 }, { x: i, q: 1 }); writes({ y: i, q: 1 }, { x: i, q: 1 }); counts({ y: i, q: 1 }, { x: i, q: 1 }); adds({}, { x: i, y: i });
  privates(new A(i), new B(i)); throughPattern({ y: i, q: 1 }, { y: i, x: i + 1 }); getter({ y: i, q: 1 }, { get x() { return 'got'; }, q: 1 }); mk(i, i); new Made(i, i);
}
// (each called once: compiled with the object it is called with)
var o;
function read0(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return reads(o, o); } o = { y: 1, q: 2 }; log('read0', [read0(o, N), o]);
function read1(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return reads(o, o); } o = { x: 1, q: 2 }; log('read1', [read1(o, N), o]);
function read2(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return reads(o, o); } o = { y: 1, x: 2 }; log('read2', [read2(o, N), o]);
function read3(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return reads(o, o); } o = { x: 1, y: 2 }; log('read3', [read3(o, N), o]);
function read4(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return reads(o, o); } o = Object.create({ x: 7, y: 8 }); log('read4', [read4(o, N), o]);
function read5(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return reads(o, o); } o = {}; log('read5', [read5(o, N), o]);
function written0(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return writes(o, o); } o = { y: 1, q: 2 }; log('written0', [written0(o, N), o]);
function written1(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return writes(o, o); } o = { x: 1, q: 2 }; log('written1', [written1(o, N), o]);
function written2(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return writes(o, o); } o = { y: 1, x: 2 }; log('written2', [written2(o, N), o]);
function written3(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return writes(o, o); } o = { x: 1, y: 2 }; log('written3', [written3(o, N), o]);
function written4(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return writes(o, o); } o = Object.create({ x: 7, y: 8 }); log('written4', [written4(o, N), o]);
function written5(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return writes(o, o); } o = {}; log('written5', [written5(o, N), o]);
function counted0(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return counts(o, o); } o = { y: 1, q: 2 }; log('counted0', [counted0(o, N), o]);
function counted1(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return counts(o, o); } o = { x: 1, q: 2 }; log('counted1', [counted1(o, N), o]);
function counted2(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return counts(o, o); } o = { y: 1, x: 2 }; log('counted2', [counted2(o, N), o]);
function counted3(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return counts(o, o); } o = { x: 1, y: 2 }; log('counted3', [counted3(o, N), o]);
function counted4(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return counts(o, o); } o = Object.create({ x: 7, y: 8 }); log('counted4', [counted4(o, N), o]);
function counted5(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return counts(o, o); } o = {}; log('counted5', [counted5(o, N), o]);
function added0(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return adds(o, o); } o = { y: 1, q: 2 }; log('added0', [added0(o, N), o]);
function added1(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return adds(o, o); } o = { x: 1, q: 2 }; log('added1', [added1(o, N), o]);
function added2(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return adds(o, o); } o = { y: 1, x: 2 }; log('added2', [added2(o, N), o]);
function added3(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return adds(o, o); } o = { x: 1, y: 2 }; log('added3', [added3(o, N), o]);
function added4(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return adds(o, o); } o = Object.create({ x: 7, y: 8 }); log('added4', [added4(o, N), o]);
function added5(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return adds(o, o); } o = {}; log('added5', [added5(o, N), o]);
function pattern0(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return throughPattern(o, o); } o = { y: 1, q: 2 }; log('pattern0', [pattern0(o, N), o]);
function pattern1(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return throughPattern(o, o); } o = { x: 1, q: 2 }; log('pattern1', [pattern1(o, N), o]);
function pattern2(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return throughPattern(o, o); } o = { y: 1, x: 2 }; log('pattern2', [pattern2(o, N), o]);
function pattern3(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return throughPattern(o, o); } o = { x: 1, y: 2 }; log('pattern3', [pattern3(o, N), o]);
function pattern4(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return throughPattern(o, o); } o = Object.create({ x: 7, y: 8 }); log('pattern4', [pattern4(o, N), o]);
function pattern5(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return throughPattern(o, o); } o = {}; log('pattern5', [pattern5(o, N), o]);
function got0(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return getter(o, o); } o = { y: 1, q: 2 }; log('got0', [got0(o, N), o]);
function got1(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return getter(o, o); } o = { x: 1, q: 2 }; log('got1', [got1(o, N), o]);
function got2(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return getter(o, o); } o = { y: 1, x: 2 }; log('got2', [got2(o, N), o]);
function got3(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return getter(o, o); } o = { x: 1, y: 2 }; log('got3', [got3(o, N), o]);
function got4(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return getter(o, o); } o = Object.create({ x: 7, y: 8 }); log('got4', [got4(o, N), o]);
function got5(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return getter(o, o); } o = {}; log('got5', [got5(o, N), o]);
function inLoop0(o, n) { var s = 0, l; for (var i = 0; i < n; i++) { s += i & 1; if (i === n - 1) l = reads(o, o); } return l; } log('inLoop0', inLoop0({ y: 1, q: 2 }, N));
function inLoop1(o, n) { var s = 0, l; for (var i = 0; i < n; i++) { s += i & 1; if (i === n - 1) l = reads(o, o); } return l; } log('inLoop1', inLoop1({ x: 1, q: 2 }, N));
function inLoop2(o, n) { var s = 0, l; for (var i = 0; i < n; i++) { s += i & 1; if (i === n - 1) l = reads(o, o); } return l; } log('inLoop2', inLoop2({ y: 1, x: 2 }, N));
function inLoop3(o, n) { var s = 0, l; for (var i = 0; i < n; i++) { s += i & 1; if (i === n - 1) l = reads(o, o); } return l; } log('inLoop3', inLoop3({ x: 1, y: 2 }, N));
function made0(v, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return both(mk(v, 'y')); } log('made0', made0(1, N));
function made1(v, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return both(mk(v, 'y')); } log('made1', made1(undefined, N));
function made2(v, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return both(mk(v, 'y')); } log('made2', made2('a', N));
function made3(v, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return both(mk(v, 'y')); } log('made3', made3(NaN, N));
function madeRead0(v, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; var o = mk(v, 'y'); return reads(o, o); } log('madeRead0', madeRead0(1, N));
function madeRead1(v, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; var o = mk(v, 'y'); return reads(o, o); } log('madeRead1', madeRead1(undefined, N));
function madeRead2(v, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; var o = mk(v, 'y'); return reads(o, o); } log('madeRead2', madeRead2('a', N));
function madeRead3(v, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; var o = mk(v, 'y'); return reads(o, o); } log('madeRead3', madeRead3(NaN, N));
function newRead0(v, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; var o = new Made(v, 'y'); return reads(o, o); } log('newRead0', newRead0(1, N));
function newRead1(v, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; var o = new Made(v, 'y'); return reads(o, o); } log('newRead1', newRead1(undefined, N));
function newRead2(v, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; var o = new Made(v, 'y'); return reads(o, o); } log('newRead2', newRead2('a', N));
function newRead3(v, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; var o = new Made(v, 'y'); return reads(o, o); } log('newRead3', newRead3(NaN, N));
function madeCounted0(v, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; var o = mk(v, 5); return counts(o, o); } log('madeCounted0', madeCounted0(1, N));
function madeCounted1(v, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; var o = mk(v, 5); return counts(o, o); } log('madeCounted1', madeCounted1(undefined, N));
function madeCounted2(v, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; var o = mk(v, 5); return counts(o, o); } log('madeCounted2', madeCounted2('a', N));
function madeCounted3(v, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; var o = mk(v, 5); return counts(o, o); } log('madeCounted3', madeCounted3(NaN, N));
function madeWritten0(v, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; var o = mk(v, 5); return writes(o, o); } log('madeWritten0', madeWritten0(1, N));
function madeWritten1(v, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; var o = mk(v, 5); return writes(o, o); } log('madeWritten1', madeWritten1(undefined, N));
function madeWritten2(v, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; var o = mk(v, 5); return writes(o, o); } log('madeWritten2', madeWritten2('a', N));
function madeWritten3(v, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; var o = mk(v, 5); return writes(o, o); } log('madeWritten3', madeWritten3(NaN, N));
function priv(o, n) { var s = 0; for (var i = 0; i < n; i++) s += i & 1; return privates(o, o); } try { log('privates', priv(new A(1), N)); } catch (e) { log('privates', e.name); }
if (typeof print === 'function') print(out.join('\n')); else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
