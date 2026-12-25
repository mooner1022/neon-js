// Values of every kind as conditions, in functions that saw only some of them before; numbers of properties used as ints
var out = [], id = 0;
var kinds = {
  true: true, false: false, undefined: undefined, null: null, zero: 0, minusZero: -0, nan: NaN, one: 1, half: 0.5, empty: '', text: 'a', rope: 'ab'.repeat(3) + id,
  big0: 0n, big1: 1n, sym: Symbol.iterator, object: {}, array: [], fn: function () {}, boxedFalse: new Boolean(false), boxed0: new Number(0), regexp: /x/, date: new Date(NaN), proxy: new Proxy({}, {}),
};
var names = Object.keys(kinds);
var forms = [
  'if (v) return 1; return 2', 'if (!v) return 1; return 2', 'return v ? 1 : 2', 'return String(v && 7)', 'return String(v || 7)', 'return String(v ?? 7)', 'return !!v', 'var n = 0; while (v) { if (++n > 2) break } return n',
  'var n = 0; do { n++ } while (v && n < 3); return n', 'return v === undefined ? 1 : 2', 'return v === null ? 1 : 2', 'return v == null ? 1 : 2', 'return v != null ? 1 : 2', 'return String(v?.length)', 'return String(v?.x?.y)',
  'var [x = 5] = [v]; return String(x)', 'var { p = 5 } = { p: v }; return String(p)', 'return (v && w) ? 1 : 2', 'return (v || w) ? 1 : 2', 'return (v ?? w) ? 1 : 2', 'return v ? (w ? 1 : 2) : (w ? 3 : 4)', 'v ||= 3; return String(v)', 'v &&= 3; return String(v)', 'v ??= 3; return String(v)',
  'return (function (a = 9) { return String(a) })(v)', 'for (; v;) { if (w) return 1; return 2 } return 3',
];
function made(form) { return new Function('v', 'w', form + ' // ' + id++); }
function text(f, v, w) { try { return String(f(v, w)); } catch (e) { return e.name; } }
// (ran with one kind only, with two, and with all, then every kind)
var before = [['true'], ['false'], ['object'], ['null'], ['undefined'], ['one'], ['text'], ['true', 'false'], ['object', 'null'], ['object', 'undefined'], ['array', 'zero'], ['fn', 'empty'], names];
for (var form of forms) {
  var line = [], first = null;
  for (var set of before) {
    var f = made(form);
    for (var i = 0; i < 250; i++) text(f, kinds[set[i % set.length]], kinds[set[(i >> 1) % set.length]]);
    var r = names.map(n => text(f, kinds[n], kinds[names[(names.indexOf(n) * 7 + 3) % names.length]])).join();
    if (first === null) { first = r; line.push(r); } else line.push(r === first ? '=' : r);
  }
  out.push(form + ' : ' + line.join(' '));
}

// a condition in a loop: held in a property that changes its kind
var P = made('var s = 0; for (var i = 0; i < 40; i++) { if (v.on) s += i; else s -= 1; if (v.next) s ^= 3; if (i === v.at) { v.on = v.to; v.next = w } } return s');
for (var i = 0; i < 200; i++) P({ on: i % 2 === 0, next: null, at: 20, to: i % 3 === 0 }, null);
for (var n of names) out.push('loop ' + n + ' ' + P({ on: true, next: null, at: 7, to: kinds[n] }, kinds[n]) + ' ' + P({ on: false, next: {}, at: 7, to: kinds[n] }, undefined));

// numbers of properties read as ints, kept in cells for they are written: what they are later is something else
var use = [
  'return (o.n | 0) + a[o.n & 3]', 'var s = 0; for (var i = 0; i < 5; i++) s = s + o.n + i | 0; return s', 'return a[o.n]', 'return o.n << 2 ^ o.n', 'var s = 0; for (var i = 0; i < 4; i++) { a[i] = (a[i] + i + o.n) % 26; s += a[i] } return s',
  'var x = o.n; o.n = x + 1; return a[x & 1] + (o.n & 7)', 'return o.n % 4 === 0 ? a[o.n % 4] : -1', 'return o.n >>> 1', 'var q = o.m; return a[o.n] + q', 'var q = o.m, x = o.n; return (x + q) % 7 + a[x & 1]', 'var x = o.n; return [x, x | 0].join()',
];
var later = [2.5, -0, NaN, 1e10, 2147483648, -2147483649, '3', '', null, undefined, true, {}, { valueOf() { return 2; } }, { valueOf() { throw new TypeError('v'); } }, 5n, [1], 3];
for (var u of use) {
  var line = [];
  for (var k = 0; k < later.length; k++) {
    var f = new Function('o', 'a', u + ' // ' + id++), a = [1, 2, 3, 4], o = { m: 1, n: 0 };
    for (var i = 0; i < 250; i++) { o.n = 0; o.n += i % 5; f(o, a); }
    a = [1, 2, 3, 4]; o.n = later[k]; line.push(text(f, o, a) + '/' + String(typeof o.n === 'object' ? 'o' : o.n));
    o.n = 0; o.n += 3; line.push(text(f, o, [1, 2, 3, 4]));
  }
  out.push(u + ' : ' + line.join(' '));
}
// (a function's `prototype`, made when it is first read)
var made1 = function () {}, reads = new Function('f', 'return f.prototype + 1 // ' + id++);
made1.prototype = 4;
for (var i = 0; i < 250; i++) reads(made1);
out.push('prototype ' + reads(function () {}) + ' ' + reads(made1));
out.join('\n');
