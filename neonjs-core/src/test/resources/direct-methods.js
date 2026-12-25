// subarray, test, localeCompare and strings made of parts, as they are made and with what they read changed.
var out = [], P = (...a) => { out.push(a.map(String).join(' ')); };
function T(f) { try { return f(); } catch (e) { return e && e.name || e; } }
function sub(a, i, j) { return a.subarray(i, j); } function sub1(a, i) { return a.subarray(i); }
function sum(a) { var s = 0; for (var i = 0; i < a.length; i++) s += Number(a[i]); return s; }
var types = [Int8Array, Uint8Array, Uint8ClampedArray, Int16Array, Uint16Array, Int32Array, Uint32Array, Float32Array, Float64Array, BigInt64Array, BigUint64Array];
var arrs = types.map(C => C.from({ length: 12 }, (v, i) => C.name.startsWith('Big') ? BigInt(i) : i));
function all() { return arrs.map(a => [sum(sub(a, 2, 7)), sum(sub1(a, 3)), sum(sub(a, -4, -1)), sub(a, 5, 2).length, sub1(a, NaN).length, sub(a, 1.9, Infinity).length, sub(a, -100, 100).length, sub(sub1(a, 2), 1, 4).byteOffset, sub1(a, 2).buffer === a.buffer, sub1(a, 1).constructor.name, sum(a.slice(1, 5)), sum(a.map(x => x)), sum(a.filter(x => x > 3))].join()).join(';'); }
var h; for (var r = 0; r < 80; r++) h = all(); P(h);
var w = new Int32Array(8); for (r = 0; r < 300; r++) { var v = sub(w, 2, 6); v[1] = r; w[4] = r * 2; if (v[1] !== r || v[2] !== r * 2 || w[3] !== r) throw 'alias'; } P(w.join());
// species and constructor changed
var made = 0; class My extends Int32Array { constructor(...a) { super(...a); made++; } } var my = new My(6); for (r = 0; r < 100; r++) sub(my, 1, 3); P(made, sub(my, 1, 3) instanceof My);
var own = new Int32Array(6); own.constructor = { [Symbol.species]: Int32Array }; P(sub(own, 1, 3).length); own.constructor = { [Symbol.species]: Float64Array }; P(T(() => sub(own, 1, 3).constructor.name), T(() => sub(own, 2, 4).constructor.name)); own.constructor = undefined; P(sub(own, 1, 3).constructor.name);
var rb = new ArrayBuffer(16, { maxByteLength: 64 }), ra = new Int32Array(rb); P(sub1(ra, 1).length); var tr = sub1(ra, 1), fx = sub(ra, 1, 3); rb.resize(32); P(tr.length, fx.length); rb.resize(4); P(fx.length, T(() => sub(fx, 0, 1).length));
var det = new Int32Array(4); det.buffer.transfer(); P(T(() => sub(det, 0, 1).length));
var TA = Object.getPrototypeOf(Int32Array), sp = Object.getOwnPropertyDescriptor(TA, Symbol.species);
Object.defineProperty(TA, Symbol.species, { get() { made++; return this; }, configurable: true }); made = 0; for (r = 0; r < 50; r++) sub(w, 1, 3); w.slice(1); P(made);
Object.defineProperty(TA, Symbol.species, { get() { return Float32Array; }, configurable: true }); P(T(() => w.slice(0, 2).constructor.name)); Object.defineProperty(TA, Symbol.species, sp); P(sub(w, 1, 2).constructor.name);
Object.defineProperty(Int32Array, Symbol.species, { value: Int16Array, configurable: true }); P(w.slice(0, 2).constructor.name, T(() => sub(w, 1, 2).constructor.name)); delete Int32Array[Symbol.species]; P(w.slice(0, 2).constructor.name);
var ic = Int32Array.prototype.constructor; Int32Array.prototype.constructor = Uint8Array; P(w.slice(0, 2).constructor.name, w.slice(0, 2) instanceof Uint8Array); Int32Array.prototype.constructor = ic; for (r = 0; r < 40; r++) sub(w, 1, 2); P(w.slice(0, 2).constructor.name);
Object.defineProperty(Int32Array.prototype, 'constructor', { get() { made++; return ic; }, configurable: true }); made = 0; sub(w, 1, 2); sub(w, 1, 2); P(made); Object.defineProperty(Int32Array.prototype, 'constructor', { value: ic, configurable: true, writable: true, enumerable: false }); P(sub(w, 1, 2).length);
Object.setPrototypeOf(Int32Array, Function.prototype); P(w.slice(0, 2).constructor.name); Object.setPrototypeOf(Int32Array, TA); P(sub(w, 1, 2).length);
// test
function te(re, s) { return re.test(s); }
var res = [/a/, /b+/g, /c/y, /(\d+)-(\d+)/, /^x/m, /\u{1F600}/u], strs = ['abc', 'bbbcab', 'c', '12-34', 'y\nx', '😀', '', 'ccc'];
for (r = 0; r < 60; r++) h = strs.map(s => res.map(re => +te(re, s) + ':' + re.lastIndex).join()).join('|'); P(h, RegExp.$1, RegExp.lastMatch, RegExp.leftContext);
function loop(s) { var re = /b/g, n = 0, li = ''; while (re.test(s)) { n++; li += re.lastIndex + ','; if (n > 50) break; } return n + li + re.lastIndex; } for (r = 0; r < 200; r++) h = loop('abbabcb'); P(h);
var lit = 0; for (r = 0; r < 500; r++) if (te(/foo\d/, 'xfoo' + r)) lit++; P(lit);
var e1 = /b/; e1.exec = function () { return null; }; P(te(e1, 'b')); var e2 = /b/g; e2.lastIndex = { valueOf() { made++; return 1; } }; made = 0; P(te(e2, 'abab'), e2.lastIndex, made); e2.lastIndex = '3'; P(te(e2, 'abab'), e2.lastIndex); e2.lastIndex = -5; P(te(e2, 'abab'), e2.lastIndex); e2.lastIndex = 1.7; P(te(e2, 'abab'), e2.lastIndex); e2.lastIndex = NaN; P(te(e2, 'abab'), e2.lastIndex); e2.lastIndex = 99; P(te(e2, 'abab'), e2.lastIndex);
var fz = Object.freeze(/b/g); P(T(() => te(fz, 'b')), T(() => te(fz, 'a'))); var fz2 = Object.freeze(/b/); P(te(fz2, 'b')); class RX extends RegExp { exec(s) { made++; return super.exec(s); } } made = 0; P(te(new RX('b'), 'ab'), made); class RY extends RegExp { } P(te(new RY('b'), 'ab'), te(new RY('b', 'g'), 'a')); P(T(() => RegExp.prototype.test.call({ exec() { return 1; } }, 'x')), T(() => RegExp.prototype.test.call(1, 'x')));
var xe = RegExp.prototype.exec; RegExp.prototype.exec = function (s) { made++; return xe.call(this, s); }; made = 0; for (r = 0; r < 30; r++) te(/a/, 'a'); P(made); RegExp.prototype.exec = xe; P(te(/a/, 'a'), made); P(T(() => { try { te(/(?:a|a)*b/, 'aaaaaaaaaaaa'); return 'no'; } finally { made++; } }), te(/1/, 21), te(/undefined/));
// localeCompare
function lc(a, b) { return a.localeCompare(b); } var ls = ['a', 'B', 'b', 'A', 'z10', 'z9', 'é', 'e', 'f', '', ' ', 'a-b', 'ab', 'résumé', 'resume', 'Zeta', '10', '9'];
for (r = 0; r < 60; r++) h = ls.map(a => ls.map(b => lc(a, b)).join('')).join(';'); P(h); P(ls.slice().sort(lc).join(), ['b', 'a', 'C'].sort((a, b) => a.localeCompare(b)).join(), 'a'.localeCompare('b', 'de'), 'ä'.localeCompare('z', 'sv'), 'a'.localeCompare('A', undefined, { sensitivity: 'base' }), 'x'.localeCompare(), lc('null', null), 'chh'.localeCompare('d', 'cs'), 'chh'.localeCompare('d'));
// concat of numbers and strings
function c3(a, b, c) { return `${a}${b}${c}`; } function c4(a, b, c, d) { return `${a}${b}${c}${d}`; } function c5(a, b, c, d, e) { return `${a}-${b}:${c}/${d}+${e}`; } function plus(a, b) { return a + 'x' + b + 'y' + a; }
var vs = [0, -0, 1, -1, 2147483647, -2147483648, 1.5, 1e21, NaN, Infinity, 'x', '', 'a longer string, of more characters than some limit there may be for the short ones, so that it takes the other way round', null, undefined, true, 12n, [1, 2]];
for (r = 0; r < 12; r++) { h = 0; var sm; for (var x of vs) for (var y of vs) { sm = [c3(x, 'q', y), c3('q', x, y), c3(x, y, 'q'), c4(x, 'a', y, 'b'), c4('a', x, 'b', y), c4(x, y, x, y), c5(x, y, 1, 'z', 2), plus(x, y)].join('|'); for (var i = 0; i < sm.length; i++) h = (h * 31 + sm.charCodeAt(i)) | 0; } } P(h, c3(-0, 'a', -0), c4('a', -0, 'b', 5), c5(1, 2.5, 3, '4', -5));
out.join('\n')
