// `/x/.test(s)`: a literal nothing but the call sees, and patterns that match one character.
var out = [], id = 0;
function attempt(f) { try { return String(f()); } catch (e) { return e.name; } }
var patterns = ['/[A-Za-z0-9_]/', '/\\d/', '/\\D/', '/\\s/', '/\\S/', '/\\w/', '/\\W/', '/./', '/./s', '/[^]/', '/[^a]/', '/a/', '/A/i', '/[k-m]/i', '/\\u212a/iu', '/[\\u017f]/iu', '/\\w/iu', '/[^k]/iu',
  '/\\ud83d/', '/\\ud83d/u', '/[\\u{1f600}]/u', '/[\\p{L}]/u', '/[[a-z]--[b-d]]/v', '/\\xe9/i', '/[a-c]/m', '/^a/', '/a$/m', '/(a)/', '/(?:a)/', '/(?<n>a)|b/', '/a|b/', '/ab/', '/a*/', '/a?b/', '/(?=a)/', '/\\ba/', '/[]/', '/$^/', '/a/g', '/a/y', '/\\d+(\\.\\d+)?/', '/^[a-z]+$/'];
var strings = ['', 'a', 'A', '5', ' ', '_', '\n', 'ab', 'xxa', '\u00e9', '\u00c9', '\u212a', '\u017f', 'K', 's', '\ud83d\ude00', '\ude00', '\ud83d', 'zz\ud83d\ude00a', 'the 12.5 of\nab', '-'.repeat(300) + 'a7', '-'.repeat(300), '\u2028', '\0'];
var statics = () => JSON.stringify([RegExp.lastMatch.slice(0, 9), RegExp.leftContext.length, RegExp.rightContext.length, RegExp.lastParen, RegExp.$1, RegExp.$2, RegExp.input.length]);
for (var p of patterns) {
  var body = 'return ' + p + '.test(s) // ' + id++, f = new Function('s', body), kept = new Function('r', 's', 'return r.test(s) // ' + id++), r = (0, eval)(p);
  for (var i = 0; i < 230; i++) f(strings[i % strings.length]), kept(r, strings[i % strings.length]);
  var l = '', m = '', st = '';
  for (var s of strings) { r.lastIndex = 0; l += +f(s); var x = statics(); if (x[2] !== '\0') /(z)(y)/.exec('-zy-'); var z = statics(), k = kept(r, s); m += +k; if (!k && statics() === z) x = z; if (statics() !== x) st += 'differs ' + JSON.stringify(s) + x + statics(); st += x.length % 10; }
  out.push(p + ' ' + l + (m === l ? '' : ' ' + m) + ' ' + st + ' ' + statics());
}
// what is asked may be no string, and may do anything
var values = [5, -0, null, undefined, true, {}, [], ['a'], 10n, { toString() { return 'a1'; } }, { toString() { throw new RangeError('no'); } }, Symbol('a'), 'a' + 'b'.repeat(20) + 'c'.repeat(20), new String('7')];
var digit = v => /\d/.test(v), word = v => /^\w+$/.test(v), none = () => /undefined/.test();
for (var i = 0; i < 230; i++) digit('a' + i % 3), word('b'), none();
for (var v of values) out.push(attempt(() => digit(v)) + ' ' + attempt(() => word(v)) + ' ' + none());
// between the literal and the call: what runs there sees the prototype as it is, and changes it
var proto = RegExp.prototype, test = proto.test, exec = proto.exec, seen;
function during(f) { return /[a-c]/.test(f()); }
for (var i = 0; i < 230; i++) during(() => 'abc'[i % 3]);
out.push(during(() => 'z') + ' ' + during(() => 'b') + ' ' + attempt(() => during(() => { throw new TypeError('x'); })));
out.push(during(() => { proto.test = function () { return 'replaced'; }; return 'a'; }) + ' ' + during(() => 'a')); proto.test = test;
out.push(during(() => { proto.exec = function (s) { seen = this; return s === 'q' ? {} : null; }; return 'q'; }) + ' ' + seen.source + ' ' + during(() => 'a')); proto.exec = exec;
out.push(during(() => 'a') + ' ' + during(() => 'q'));
// the objects an exit or another `test` sees: one for each time the literal is evaluated
var objects = [];
function sees(s) { var r = /[x-z]/i.test(s); return r; }
function twice(s) { return /k/.test(s) === /k/.test(s) ? /l/.test(s) : /m/.test(s); }
for (var i = 0; i < 230; i++) sees('x'), twice('kl');
proto.test = function (s) { objects.push(this); this.lastIndex++; return test.call(this, s); };
sees('x'); sees('y'); twice('kl');
out.push(objects.length + ' ' + new Set(objects).size + ' ' + objects.map(o => o.source + '/' + o.flags + o.lastIndex + Object.keys(o).length + (Object.getPrototypeOf(o) === proto)).join());
proto.test = test;
Object.defineProperty(proto, 'test', { get() { return function (s) { return 'got ' + this.source + s; }; }, configurable: true });
out.push(sees('x') + ' ' + twice('k')); Object.defineProperty(proto, 'test', { value: test, writable: true, configurable: true });
out.push(sees('x') + ' ' + sees('a') + ' ' + twice('l') + ' ' + twice('k'));
delete proto.test; out.push(attempt(() => sees('x'))); proto.test = test; proto.more = 1; out.push(sees('x') + ' ' + sees('q')); delete proto.more;
// in a loop, inlined, in a try, and beside other uses of the literal
function scan(s) { var n = 0, i = 0; while (i < s.length) { if (/[a-z]/.test(s[i])) { while (i < s.length && /[a-z0-9]/.test(s[i])) i++; n += 100; } else { try { if (/\d/.test(s.charAt(i))) n++; } finally { i++; } } } return n; }
var isSpace = c => /\s/.test(c), spaces = s => { var n = 0; for (var c of s) n += isSpace(c); return n; };
function used(s) { var r = /b/; return r.test(s) + r.source + (r.test(s) ? r.lastIndex : 'n'); }
function chosen(s, k) { return (k ? /a/ : /b/).test(s); }
function called(s) { return /c/.test.call(/d/, s); }
for (var i = 0; i < 230; i++) scan('ab1 2c'), spaces('a b'), used('ab'), chosen('a', i & 1), called('d');
out.push(scan('abc12 34 x9 \u00e9 7') + ' ' + spaces('a b\tc\u00a0\u3000d') + ' ' + used('b') + used('') + ' ' + chosen('a', 0) + chosen('a', 1) + ' ' + called('c') + called('d'));
out.join('\n');
