// obj[key] where the key always is one symbol or string (compiler.KeyedSite), and what comes after another one; template objects.
var out = [];
function show(v) {
  if (v instanceof Error) return v.name;
  if (typeof v === 'symbol') return v.toString();
  if (typeof v === 'function') return 'fn ' + v.name;
  if (typeof v === 'object' && v !== null) return Array.isArray(v) ? '[' + v.map(show).join() + ']' : '{' + Reflect.ownKeys(v).map(function (k) { return String(k) + ':' + show(v[k]); }).join() + '}';
  return Object.is(v, -0) ? '-0' : typeof v === 'string' ? "'" + v + "'" : String(v);
}
function attempt(name, f, sets) {
  var r = [];
  for (var i = 0; i < sets.length; i++) {
    try { r.push(show(f.apply(undefined, sets[i]))); } catch (e) { r.push(show(e)); }
  }
  out.push(name + ' ' + r.join(' | '));
}
var A = Symbol('a'), B = Symbol('b'), KEY = 'name', other = ['na', 'me'].join('');
class Base { get [B]() { return this.x + 1; } set [B](v) { this.x = v * 2; } [A](k) { return k + this.x; } }
class Sub extends Base { constructor(x) { super(); this.x = x; } }
function frozen(o) { return Object.freeze(o); }
function receivers() {
  return [{ [A]: 1, name: 'n' }, { name: 5, [A]: 'x', [B]: 2 }, { q: 1 }, new Sub(4), [1, 2], 'text', 7, null, undefined, true, new Proxy({ [A]: 'p', name: 'q' }, {}),
    Object.create({ [A]: 'inherited', name: 'up' }), frozen({ [A]: 3, name: 4 }), new Uint8Array(3), function named() {}, new Map([[1, 2]]), 5n, Symbol('s')];
}
var each = receivers;
function get(o, k) { return o[k]; }
function gets(name, key, more) {
  var f = new Function('o', 'k', 'return o[k];'), i;
  for (i = 0; i < 5000; i++) f({ [A]: i, name: i, [B]: i }, key);
  attempt(name, f, each().map(function (o) { return [o, key]; }));
  attempt(name + ' other', f, more.map(function (k) { return [{ [A]: 1, [B]: 2, name: 3, 5: 4, '05': 5, length: 6, null: 7, undefined: 8 }, k]; }));
}
var others = [A, B, KEY, other, 'length', 5, '5', '05', null, undefined, { toString: function () { return 'name'; } }, 1.5, -0];
gets('sym', A, others); gets('sym2', B, others); gets('str', KEY, others); gets('len', 'length', others); gets('num', '5', others); gets('ctor', 'constructor', [A, KEY]);

for (var i = 0; i < 5000; i++) get({ a: i }, '__proto__');
out.push('proto ' + [{}, [], 'x', new Sub(1), Object.create(null)].map(function (o) { var p = get(o, '__proto__'); return p === Object.getPrototypeOf(Object(o)); }));

function sets(name, key, strict) {
  var f = new Function('o', 'k', 'v', (strict ? "'use strict'; " : '') + 'o[k] = v; return o;'), i;
  for (i = 0; i < 5000; i++) f({ [A]: 0, name: 0 }, key, i);
  attempt(name, f, each().map(function (o) { return [o, key, 9]; }));
  attempt(name + ' other', f, others.map(function (k) { return [{ name: 1, 5: 2 }, k, 'v']; }));
}
sets('put', A, false); sets('put strict', A, true); sets('put str', KEY, true); sets('put len', 'length', false);

// a new property each time, and layouts that differ
function add(k, v) { var o = { z: 1 }; o[k] = v; o.after = v; return o; }
for (var i = 0; i < 5000; i++) add(A, i);
attempt('add', add, [[A, 1], [B, 2], [KEY, 's'], ['after', 3], [3, 3], [A, undefined]]);
Object.defineProperty(Object.prototype, B, { set: function (v) { this.caught = v; }, configurable: true });
attempt('add caught', add, [[A, 1], [B, 2]]);
delete Object.prototype[B];
function made(x) { this[A] = x; this[KEY] = x + 1; }
made.prototype.sum = function () { return this[A] + this[KEY]; };
function makes(n) { var s = 0; for (var i = 0; i < n; i++) s += new made(i).sum(); return s; }
out.push('made ' + makes(3000) + ' ' + show(new made(1)) + ' ' + new made('q').sum());

// compound, updates, calls, deletes
function count(o, k, n) { for (var i = 0; i < n; i++) { o[k]++; o[k] += 0.5; ++o[k]; } return o[k]; }
attempt('count', count, [[{ [A]: 0 }, A, 3000], [{ [A]: 0 }, A, 3], [{ [A]: 's' }, A, 2], [{ [B]: 1, [A]: 5n }, B, 2], [{}, A, 1], [[7], 0, 3], [{ [A]: 5n }, A, 1], [null, A, 1]]);
function call(o, k, n) { var s = 0; for (var i = 0; i < n; i++) s += o[k](i); return s; }
attempt('call', call, [[new Sub(2), A, 3000], [new Sub(2), A, 4], [{ x: 3, [A]: function (k) { return this.x; } }, A, 4], [{ [A]: 1 }, A, 1], [new Sub('t'), A, 2], [Math, 'floor', 5]]);
function iterate(a) { var it = a[Symbol.iterator](), s = '', r; while (!(r = it.next()).done) s += r.value; return s; }
for (i = 0; i < 2000; i++) iterate([1, 2]);
attempt('iterate', iterate, [[[1, 2, 3]], ['xyz'], [new Set([4, 5])], [{}], [{ [Symbol.iterator]: function () { return { next: function () { return { done: true }; } }; } }]]);
function removes(o, k) { var v = o[k]; delete o[k]; return [v, o[k], k in o]; }
for (i = 0; i < 3000; i++) removes({ [A]: i }, A);
attempt('removes', removes, [[{ [A]: 1 }, A], [{ [A]: 1, name: 2 }, KEY], [Object.create({ [A]: 'up' }), A]]);

// one object whose property changes its kind while the loop runs
function changes(n) {
  var o = { [A]: 1, name: 0 }, s = [];
  for (var i = 0; i < n; i++) {
    if (i === n - 3) Object.defineProperty(o, A, { get: function () { return 'got'; }, configurable: true });
    if (i === n - 2) { delete o[A]; o[A] = 'again'; }
    if (i === n - 1) Object.setPrototypeOf(o, { [B]: 5 });
    var v = o[A];
    if (i > n - 5) s.push(v, o[B]);
  }
  return s;
}
changes(2000); attempt('changes', changes, [[3000], [6]]);
var name = 'global', table = { red: 1, green: 2, blue: 3 }, RED = 'red';
function enumLike(n) { var s = 0; for (var i = 0; i < n; i++) { table[RED] = table[RED] + 1; s += table[RED]; } return s; }
out.push('enum ' + enumLike(3000) + ' ' + show(table));
function varied(n, ks) { var s = 0; for (var i = 0; i < n; i++) s += table[ks[i % ks.length]]; return s; }
varied(3000, ['red']); out.push('varied ' + varied(10, ['red', 'green']) + ' ' + varied(4, ['blue', other]));

// template objects: one for each place, the same each time
function tag(s) { return s; }
function here(k) { return tag`a${k}b`; }
function there(k) { return tag`a${k}b`; }
function twice(n) { var first = null, same = 0; for (var i = 0; i < n; i++) { var t = tag`x${i}\n${i}y`; if (first === null) first = t; if (t === first) same++; } return [same, first.raw[1], first[1], Object.isFrozen(first), Object.isFrozen(first.raw)]; }
for (i = 0; i < 3000; i++) { here(i); there(i); }
out.push('templates ' + (here(1) === here(2)) + (here(1) === there(1)) + ' ' + show(twice(3000)) + show(twice(2)));
function length(s, a) { return s.length + s.raw[0].length + a; }
function uses(n) { var s = 0; for (var i = 0; i < n; i++) s += i % 7 ? length`ab${i}` : length`c${1}d${2}`; return s; }
out.push('uses ' + uses(5000) + ' ' + uses(8));
function never(n) { for (var i = 0; i < n; i++) if (i < 0) tag`no`; return n; }
out.push('never ' + never(3000));
if (typeof print === 'function') print(out.join('\n'));
else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
