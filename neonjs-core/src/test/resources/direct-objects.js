// Builtins of Map, Set, WeakMap, DataView, Date and arrays called directly, and arithmetic of small BigInts
var out = [];
function show(name, v) { out.push(name + ': ' + (typeof v === 'string' ? v : JSON.stringify(v))); }
function err(f) { try { return f(); } catch (e) { return e.name; } }
function times(n, f) { var r; for (var i = 0; i < n; i++) r = f(i); return r; }
function text(v) { return Object.is(v, -0) ? '-0' : typeof v === 'bigint' ? v + 'n' : typeof v === 'string' ? "'" + v + "'" : v && typeof v === 'object' ? Object.prototype.toString.call(v) : String(v); }
var N = 40;

// keys of every kind, at sites that saw numbers or strings only
var num = [0, -0, 1, 1.5, NaN, -1, 2 ** 31, 2 ** 53, Infinity, 1e300, 0.1], str = ['', 'a', '0', 'NaN', 'long' + 'er key', 'a'.repeat(50)];
function byNumber(m, a) { var s = ''; for (var i = 0; i < a.length; i++) { var k = +a[i]; m.set(k, i); s += m.has(k) + text(m.get(k)) + m.has(k + 7); } return s + m.size; }
function byString(m, a) { var s = ''; for (var i = 0; i < a.length; i++) { var k = a[i] + '!'; m.set(k, k); s += m.has(k) + text(m.get(k)) + m.has(k + 'x'); } return s + m.size; }
function setNumber(m, a) { var s = ''; for (var i = 0; i < a.length; i++) { var k = +a[i]; s += m.has(k); s += m.add(k) === m; s += m.has(k); } return s + m.size + [...m].map(text); }
function setString(m, a) { var s = ''; for (var i = 0; i < a.length; i++) { var k = a[i] + '!'; s += m.has(k); m.add(k); s += m.has(k); } return s + m.size + [...m].map(text); }
show('Map numbers', times(N, i => byNumber(new Map, num))); show('Map strings', times(N, i => byString(new Map, str)));
show('Set numbers', times(N, i => setNumber(new Set, num))); show('Set strings', times(N, i => setString(new Set, str)));
show('Map keys', times(N, i => { var m = new Map; for (var k of num) m.set(k, 1); return [...m.keys()].map(text).join(); }));
show('another receiver', [() => byNumber(new Set, num), () => setNumber(new Map, num), () => byNumber({ set() { }, has() { return 1; }, get(k) { return k; }, size: 9 }, num), () => byNumber(new WeakMap, num), () => byString(null, str)].map(err));
class Sub extends Map { get(k) { return 'sub' + super.get(k); } } show('a subclass', times(N, i => byNumber(new Sub, num)));
var big = new Map, big2 = new Set; for (var i = 0; i < 3000; i++) { big.set(i * 0.5, i); big2.add('k' + i); }
show('many', times(N, i => { var s = 0; for (var k = 0; k < 100; k++) { s += big.get(k * 7) + big2.has('k' + k * 31); } return s; }));
show('Map deleted', times(N, i => { var m = new Map; for (var k = 0; k < 60; k++) m.set(k, k); for (var k = 0; k < 60; k += 2) m.delete(k); var s = 0; for (var k = 0; k < 60; k++) s += m.has(k) ? m.get(k) : 1000; return s; }));

var objs = [{}, [], () => 1, Symbol('s'), new Map, Object.create(null)], wm = new WeakMap, ws = new WeakSet;
function weak(m, s, k, v) { var before = [m.has(k), text(m.get(k)), s.has(k)]; m.set(k, v); s.add(k); return [before, m.has(k), text(m.get(k)), s.has(k), m.delete(k), m.delete(k), s.delete(k), m.has(k)].join(); }
show('weak', times(N, i => objs.map(o => weak(wm, ws, o, i)).join(' ')));
show('weak keys', times(N, i => [1, 'a', null, undefined, Symbol.for('x'), Symbol.iterator].map(k => [wm.has(k), text(wm.get(k)), wm.delete(k), err(() => typeof wm.set(k, 1)), err(() => typeof ws.add(k))].join()).join(' ')));
show('weak receivers', [err(() => WeakMap.prototype.get.call(ws, {})), err(() => WeakMap.prototype.has.call(ws, {})), err(() => WeakSet.prototype.add.call(wm, {})), err(() => weak(new Map, new Set, {}, 1))]);
show('weak many', times(3, i => { var m = new WeakMap, ks = []; for (var k = 0; k < 500; k++) { var o = { k }; ks.push(o); m.set(o, k); } m.set(ks[3], 'x'); var s = 0; for (var o of ks) s += m.get(o) === o.k ? 1 : 100; for (var k = 0; k < 500; k += 3) m.delete(ks[k]); return [s, ks.filter(o => m.has(o)).length]; }));
show('weak garbage', times(3, i => { var m = new WeakMap; for (var k = 0; k < 20000; k++) m.set({ k }, k); var o = {}; m.set(o, 5); return m.get(o); }));

var types = ['Int8', 'Uint8', 'Int16', 'Uint16', 'Int32', 'Uint32', 'Float32', 'Float64'], dv = new DataView(new ArrayBuffer(40), 3, 30);
var vals = [0, -0, 1, -1, 127, 128, 255, 256, 65535, 2 ** 31, 2 ** 32 + 5, -2147483649, 1.5, -1.75, NaN, Infinity, 1e40, 3.4e38, 5e-324];
function view(v, le) { return types.map(t => vals.map((x, i) => { v['set' + t](i % 9, x, le); return text(v['get' + t](i % 9, le)) + '/' + text(v['get' + t](i % 9, !le)); }).join()).join(' '); }
show('DataView', times(N, i => view(dv, true)) === times(N, i => view(dv, true)) ? view(dv, true) : 'differs'); show('DataView big', times(N, i => view(dv, false)));
function i32(v, at, x) { v.setInt32(at, x, true); return v.getInt32(at, true) + v.getInt32(at); }
function f64(v, at, x) { v.setFloat64(at, x); return v.getFloat64(at); }
function u8(v, at, x) { v.setUint8(at, x); return v.getUint8(at) + v.getInt8(at); }
show('DataView at', times(N, i => [i32(dv, 26, i), f64(dv, 22, i / 3), u8(dv, 29, i + 200)].join()));
show('DataView ends', [27, 30, -1, 1.9, NaN, 2 ** 40, Infinity, -0.5].map(at => [err(() => i32(dv, at, 5)), err(() => f64(dv, at, 5)), err(() => u8(dv, at, 5))].join()));
show('DataView order', times(N, i => [0, 1, '', 'x', null, undefined, {}, NaN].map(le => { dv.setInt16(0, 258, le); return dv.getInt16(0, true) + dv.getInt16(0, le); }).join()));
show('DataView values', times(N, i => ['7', null, undefined, true, { valueOf() { return 9; } }].map(x => { dv.setInt32(4, x); return dv.getInt32(4); }).join()));
show('DataView missing', [err(() => dv.getInt32()), err(() => dv.setInt32()), err(() => dv.setInt32(100)), err(() => DataView.prototype.getInt8.call({}, 0)), err(() => dv.setInt32(1, 1n))]);
show('a NaN', times(N, i => { dv.setInt32(0, 0x7ff8dead); dv.setInt32(4, 1); return text(dv.getFloat64(0)); }));
if (ArrayBuffer.prototype.resize) { var rb = new ArrayBuffer(8, { maxByteLength: 16 }), rv = new DataView(rb); show('DataView resized', times(N, i => { rb.resize(16); rv.setInt32(12, i); var a = rv.getInt32(12); rb.resize(8); return [a, err(() => rv.getInt32(12)), rv.getInt32(0)]; })); }
show('DataView detached', (() => { var b = new ArrayBuffer(8), v = new DataView(b); times(N, i => i32(v, 0, i)); structuredCloneOr(b); return [err(() => i32(v, 0, 1)), err(() => u8(v, 0, 1))]; })());
function structuredCloneOr(b) { if (b.transfer) b.transfer(); else structuredClone(b, { transfer: [b] }); }

var fields = ['Date', 'Day', 'FullYear', 'Hours', 'Milliseconds', 'Minutes', 'Month', 'Seconds'], dates = [0, -1, 1.7e12, -1e13, 951782400000, 951868799999, 8.64e15, -8.64e15, NaN, 1e9, 4102444800000];
function read(d) { return [d.getDate(), d.getDay(), d.getFullYear(), d.getHours(), d.getMilliseconds(), d.getMinutes(), d.getMonth(), d.getSeconds(), d.getUTCDate(), d.getUTCDay(), d.getUTCFullYear(), d.getUTCHours(), d.getUTCMilliseconds(), d.getUTCMinutes(), d.getUTCMonth(), d.getUTCSeconds(), d.getTime(), d.valueOf()].map(text).join(); }
show('Date', times(N, i => dates.map(t => read(new Date(t))).join(' ')));
show('Date moved', times(N, i => { var d = new Date(1.7e12), s = ''; for (var k = 0; k < 5; k++) { d.setHours(d.getHours() + 7); d.setMonth(d.getMonth() + 5); s += read(d) + ' '; } d.setTime(NaN); s += d.getHours() + ' '; d.setTime(0); return s + d.getHours() + d.getUTCHours(); }));
show('Date receiver', [err(() => Date.prototype.getHours.call({})), err(() => read({ getDate() { return 1; } }))]);

function drain(a) { var s = 0, x; while ((x = a.pop()) !== undefined) s = s * 3 % 1000 + x; return s + '/' + a.length; }
function queue(a) { var s = 0, x; while ((x = a.shift()) !== undefined) s = s * 3 % 1000 + x; return s + '/' + a.length; }
show('pop', times(N, i => drain([1, 2, 3, i]))); show('shift', times(N, i => queue([1, 2, 3, i])));
show('push and pop', times(N, i => { var a = [1], s = 0; for (var k = 0; k < 20; k++) { a.push(k); s += a.pop(); s += a.length; } return s; }));
show('holes', times(N, i => { var a = [1, , 3, ,]; Array.prototype[3] = 'proto'; var r = [a.pop(), a.length, a.pop(), a.pop(), a.shift(), a.length]; delete Array.prototype[3]; return r.map(text).join(); }));
show('frozen', [err(() => drain(Object.freeze([1]))), err(() => queue(Object.freeze([1]))), err(() => drain(Object.freeze([]))), err(() => drain(Object.seal([1]))), err(() => queue(Object.preventExtensions([1, 2])))]);
show('array-likes', times(N, i => [drain({ length: 2, 0: 5, 1: 6, pop: Array.prototype.pop }), queue({ length: 2, 0: 5, 1: 6, shift: Array.prototype.shift })].join()));
class Stack extends Array { } show('a subclass of Array', times(N, i => { var s = Stack.from([1, 2, 3]); return [s.pop(), s.shift(), s.length, s instanceof Stack].join(); }));
show('length read around', times(N, i => { var a = [1, 2, 3], s = []; for (var k = 0; k < 3; k++) { s.push(a.length); a.pop(); s.push(a.length, a[a.length - 1]); } return s.map(text).join(); }));

// what a loop knows of an array that push, pop and shift change
function grows(n) { var a = [], s = 0; for (var i = 0; i < n; i++) { s += a.length; a.push(i); s = s * 2 % 10007 + a.length + a[a.length - 1]; } return s; }
function doubles(a, n) { for (var i = 0; i < n; i++) { a.push(a[i] + 1); a[i] = a.length; } return a.join(); }
function other(a, b, n) { var s = ''; for (var i = 0; i < n; i++) { s += a.length; b.push(i); s += a.length + '|' + a[a.length - 1] + ' '; if (i % 3 == 2) b.shift(); } return s; }
function until(a) { var s = 0; for (var i = 0; i < a.length; i++) { s += a[i]; if (a.length > 4) a.pop(); if (i == 1) a.shift(); } return s + '/' + a.length; }
show('grows', times(N, i => grows(60))); show('doubles', times(N, i => doubles([1], 40)));
show('the same array twice', times(N, i => { var a = [7]; return other(a, a, 9) + other(a, [], 4); }));
show('until', times(N, i => until([1, 2, 3, 4, 5, 6, 7, 8, 9])));
function add(a, v) { return a.push(v); }
show('push', times(N, i => { var a = [i]; return [add(a, 1), add(a, a) , a.length, a[2] === a].join(); }));
show('push refused', [Object.freeze([1]), Object.seal([1]), Object.preventExtensions([]), Object.defineProperty([1, 2], 'length', { writable: false })].map(a => [err(() => add(a, 3)), a.length].join()));
show('push on others', times(N, i => { var o = { length: 3, push: Array.prototype.push }, h = [1, , 3], l = []; l.length = 4; l.push(9); return [add(o, 'x'), o[3], add(h, 4), h.length, 1 in h, add(l, 5), l.length, 2 in l, add(Stack.from([1]), 2)].join(); }));
show('push and a setter on the prototype', (() => { var log = []; Object.defineProperty(Array.prototype, 2, { set(v) { log.push(v); }, get() { return 'p'; }, configurable: true }); var a = [0, 1], r = [err(() => add(a, 'v')), a.length, a[2]]; delete Array.prototype[2]; return r.concat(log.length); })());
show('push of another', times(N, i => { class Q { constructor() { this.n = 0; } push(v) { return this.n += v; } } return [add(new Q, i), add([], i)].join(); }));
show('the prototype itself', times(3, i => { add(Array.prototype, 'e'); var a = [], r = [a[0], a.length, add(a, 1), a[0], Array.prototype.length]; Array.prototype.pop(); return r.concat(a[0], [][0] === undefined).join(); }));

// BigInts around the size of a long
var bigs = [0n, 1n, -1n, 3n, -7n, 2n ** 31n, 2n ** 61n, 2n ** 62n - 1n, 2n ** 62n, -(2n ** 62n), -(2n ** 62n) - 1n, 2n ** 63n - 1n, 2n ** 63n, -(2n ** 63n), 2n ** 64n, 10n ** 30n, -(10n ** 30n)];
function arith(a, b) { return [a + b, a - b, a * b, b ? a / b : 0n, b ? a % b : 0n, a & b, a | b, a ^ b, -a, ~a, a < b, a <= b, a > b, a >= b, a == b, a === b].join(); }
var sum = 0; times(3, i => { sum = 0; for (var a of bigs) for (var b of bigs) { var s = arith(a, b); for (var c = 0; c < s.length; c++) sum = (sum * 31 + s.charCodeAt(c)) % 1000000007; } }); show('BigInt', String(sum));
show('BigInt some', arith(2n ** 62n - 1n, 2n ** 62n - 1n) + ' ' + arith(-(2n ** 63n), -1n));
show('BigInt shifts', bigs.map(a => [0n, 1n, 5n, 31n, 62n, 63n, 64n, 100n].map(b => [a << b, a >> b, a << -b].join()).join()).join(' '));
show('BigInt steps', times(N, i => { var a = 2n ** 62n - 3n; for (var k = 0; k < 6; k++) a++; var b = -(2n ** 62n) + 3n; for (var k = 0; k < 6; k++) b--; return [a, b].join(); }));
show('BigInt and others', [err(() => 1n + 1), err(() => 1n + 'a'), err(() => 1n * undefined), err(() => 1n / 0n), err(() => 1n % 0n), 1n < 2, 2n > '1', 1n == 1, 2n ** 64n > 1e19]);
if (typeof print === 'function') print(out.join('\n')); else if (typeof console === 'object' && typeof require === 'function') console.log(out.join('\n'));
out.join('\n');
