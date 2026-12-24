// Two characters compared with each other, by every operator, read in every way, where there may be none of either; and
// numbers only stored: in arrays that grow one after another, and by several ways at one place.
var out = [], id = 0;
function attempt(f) { try { return String(f()); } catch (e) { return e.name; } }
var ops = ['<', '<=', '>', '>=', '==', '!=', '===', '!=='];
var reads = { charAt: (s, i) => s + '.charAt(' + i + ')', element: (s, i) => s + '[' + i + ']', at: (s, i) => s + '.at(' + i + ')' };
var s = 'ab\0z\u00e9a', t = 'ba\0\ud83dza';
var within = [], past = [], odd = [];
for (var i = 0; i < 6; i++) for (var j = 0; j < 6; j++) within.push([i, j]);
for (var i = -2; i < 9; i += 2) for (var j = -1; j < 9; j += 3) past.push([i, j], [j, i]);
for (var i of ['1', undefined, NaN, 1.5, -0, 1e10, null, {}]) odd.push([i, 1], [1, i], [i, i], [i, 7], [7, i]);
for (var a in reads) for (var b in reads) for (var seen of [within, within.concat(past)]) {
  var body = 'var c = ' + reads[a]('s', 'i') + ', d = ' + reads[b]('t', 'j') + '; return ' + ops.map((op, k) => '(c ' + op + ' d ? ' + (1 << k) + ' : 0)').join(' + ') + ' // ' + id++;
  var f = new Function('s', 't', 'i', 'j', body), g = new Function('s', 't', 'i', 'j', 'o', body.replace('; return', '; o.c = c; o.d = d; return')), l = '', o = {};
  for (var i = 0; i < 230; i++) f(s, t, ...seen[i % seen.length]), g(s, t, ...seen[i % seen.length], o);
  for (var p of within.concat(past, odd)) { var x = f(s, t, ...p).toString(36), y = g(s, t, ...p, o).toString(36); l += x + (x === y ? ' ' : '!' + y + ' '); }
  out.push(a + ' ' + b + ' ' + l + attempt(() => f(['a'], 'a', 0, 0)) + attempt(() => f('a', 5, 0, 0)) + JSON.stringify([o.c, o.d]));
}
// above and below only, or equal only: no other use of them
for (var op of ops) for (var r of ['charAt', 'element']) {
  var f = new Function('s', 't', 'i', 'j', 'return ' + reads[r]('s', 'i') + op + reads[r]('t', 'j') + ' // ' + id++), g = new Function('s', 't', 'i', 'j', 'return ' + reads[r]('s', 'i | 0') + op + reads.charAt('t', 'j | 0') + ' // ' + id++), l = '', m = '';
  for (var i = 0; i < 230; i++) for (var h of [f, g]) h(s, t, ...within[i % 36]), h(s, t, ...past[i % past.length]);
  for (var p of within.concat(past, odd)) l += +f(s, t, ...p), m += +g(s, t, ...p);
  out.push(op + ' ' + l + ' ' + m);
}
// what an exit or a handler finds of them
function held(s, t, i, j, v) { var c = s.charAt(i), d = t.charAt(j), r = 0; if (c === d) r = 1; if (c < d) r = 2; try { r = v * 2 + r; if (r > 90) throw r; } catch (e) { return [c, d, e]; } return c <= d ? r : [c, d, r]; }
for (var i = 0; i < 230; i++) held(s, t, i % 6, i % 5, i % 40);
for (var v of [1, 0.5, 60, '4', 3n, null, undefined, { valueOf() { throw 'v'; } }]) out.push([[0, 1], [0, 0], [9, 9], [9, 0], [0, 9], [3, 3]].map(p => attempt(() => JSON.stringify(held(s, t, ...p, v)))).join(' '));
// a distance of two texts: rows that grow by one number after another
function distance(a, b) { var m = []; for (var i = 0; i <= b.length; i++) m[i] = [i]; for (var j = 0; j <= a.length; j++) m[0][j] = j;
  for (var i = 1; i <= b.length; i++) for (var j = 1; j <= a.length; j++) m[i][j] = b.charAt(i - 1) === a.charAt(j - 1) ? m[i - 1][j - 1] : Math.min(m[i - 1][j - 1] + 1, m[i][j - 1] + 1, m[i - 1][j] + 1); return m[b.length][a.length] + ' ' + m[1].length; }
for (var i = 0; i < 60; i++) distance('kitten', 'sitting');
out.push(distance('kitten sitting', 'sitting kitten') + ' ' + distance('', 'a') + ' ' + distance('\u00e9a', 'e\u00e9'));
// a number by several ways, only stored, compared or added; taken to be an int, and late none
var forms = { stored: 'l[l.length] = x;', set: 'o.x = x;', both: 'l[i] = x; if (x > 3) n++;', added: 'n += x;', used: 'n += x | 0; l[i] = x;', key: 'l[i] = k[x];', compared: 'if (x < i) n++; l[i] = x;', counted: 'if (x === w) n++; w = x;' };
for (var name in forms) {
  var f = new Function('a', 'k', 'l', 'o', 'var n = 0, w = 0; for (var i = 0; i < a.length; i++) { var x = i & 1 ? a[i] : i % 3 ? a[0] : 2; ' + forms[name] + ' } return n; // ' + id++);
  for (var i = 0; i < 120; i++) f([1, 2, 3, 4, i], [5, 6, 7], [], {});
  for (var a of [[1, 2, 3, 4, 5], [1.5, 2, 2.5, 3, -0], [-0, -0], [0, NaN, 1, 1e300], [2147483648, -2147483648, 1, 2147483647], ['a', 'b'], [1, null, 3, undefined], [, 1], [1n, 2n]]) { var l = [], o = {}; out.push(name + ' ' + attempt(() => f(a, [5, 6, 7], l, o)) + ' ' + l.map(v => Object.is(v, -0) ? '-0' : typeof v + String(v)).join() + ' ' + l.length + ' ' + (Object.is(o.x, -0) ? '-0' : String(o.x))); }
}
// arrays that take no number more, or not as others do: written by code that knows it is a number, and code that does not
var adds = { any: (l, i, v) => { l[i] = v; return l; }, number: (l, i, v) => { l[i] = v * 1; return l; }, int: (l, i, v) => { l[i] = v | 0; return l; }, strict: (l, i, v) => { 'use strict'; l[i] = v * 1; return l; } }, add;
class List extends Array { }
var kinds = { plain: l => l, sealed: l => Object.seal(l), fixed: l => Object.preventExtensions(l), frozen: l => Object.freeze(l), length: l => Object.defineProperty(l, 'length', { writable: false }), longer: l => { l.length = 14; return l; }, shorter: l => { l.length = 4; return l; },
  bare: l => Object.setPrototypeOf(l, null), other: l => Object.setPrototypeOf(l, { get 10() { return 'g'; }, set 10(v) { out.push('set ' + v); } }), sub: l => Object.setPrototypeOf(l, List.prototype), readOnly: l => Object.setPrototypeOf(l, Object.defineProperty([], 10, { value: 'r', writable: false })), popped: l => { l.pop(); l.pop(); return l; }, hole: l => { delete l[9]; return l; } };
var shown = l => l.length + ':' + Array.prototype.map.call(l, v => v).join() + ':' + Object.keys(l).length;
for (var a in adds) {
  add = eval('(' + adds[a] + ')');
  for (var i = 0; i < 230; i++) { var l = []; for (var j = 0; j < 12; j++) add(l, j, j / 2); }
  var filled = () => { var l = []; for (var j = 0; j < 10; j++) add(l, j, j + 0.5); return l; };
  for (var k in kinds) for (var v of [7, 'v']) { var r = [a, k]; for (var i of [10, 11, 13, 4, 9]) { var l = kinds[k](filled()), e = attempt(() => { add(l, i, v); add(l, i + 1, 8.5); return ''; }); r.push(e + shown(l)); } out.push(r.join(' ')); }
}
Object.defineProperty(Array.prototype, 10, { set(v) { out.push('proto ' + v); }, configurable: true }); out.push(attempt(() => shown(add(filled(), 10, 3)))); delete Array.prototype[10]; Array.prototype.length = 0; out.push(attempt(() => shown(add(filled(), 10, 3))));
Object.defineProperty(Object.prototype, 10, { value: 'q', writable: false, configurable: true }); out.push(attempt(() => shown(add(filled(), 10, 3)))); delete Object.prototype[10]; out.push(attempt(() => shown(add(filled(), 10, 3))));
out.join('\n');
