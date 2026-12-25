// Characters and strings compared with one constant character, by every operator and from both sides.
var out = [], id = 0;
function attempt(f) { try { return String(f()); } catch (e) { return e.name; } }
var ops = ['<', '<=', '>', '>=', '==', '!=', '===', '!=='], letters = ['m', 'a', '0', '\u00e9', '\ud83d', '\0'];
var text = 'az mM09_\u00e9\ud83d\ude00\0x', more = ['', 'm', 'ma', 'l', 'n', 'mm', 'a', 'A', '\u00e9e', '\ud83d\ude00', '\ud83d', '\0', '\0\0', '5', '05'];
var odd = [5, 0, -0, NaN, undefined, null, true, {}, { valueOf() { return 'n'; } }, { toString() { return 'm'; } }, [], ['m'], 5n, 0n, Symbol('m'), new String('n'), new Date(NaN), function m() {}];
var lit = c => JSON.stringify(c);
// what is read, and what else takes the character (kept: a string is made of it too)
var reads = { element: 's[i]', charAt: 's.charAt(i)', at: 's.at(i)', slice: 's.slice(i, i + 1)', code: 'String.fromCharCode(s.charCodeAt(i))' };
var uses = { only: '', kept: 'o.last = c;', joined: 'o.last = c + "!";', stored: 'o.c = c;', looped: 'for (var k = 0; k < 2; k++) if (c === "z") o.last = k;' };
var o = {};
for (var r in reads) for (var u in uses) for (var c of letters) {
  var body = 'var c = ' + reads[r] + ', n = 0; ' + ops.map((op, k) => 'if (c ' + op + ' ' + lit(c) + ') n += ' + (1 << k) + '; if (' + lit(c) + ' ' + op + ' c) n += ' + (256 << k) + ';').join(' ') + uses[u] + ' return n; // ' + id++;
  var f = new Function('s', 'i', 'o', body), l = [];
  for (var i = 0; i < 230; i++) f(text, i % text.length, o);
  for (var i = 0; i < text.length; i++) l.push(f(text, i, o).toString(36));
  for (var i of [-1, text.length, 99, 0.5, '1', undefined]) l.push(attempt(() => f(text, i, o).toString(36)));
  l.push(attempt(() => f(['m', 'q'], 0, o)), attempt(() => f('mm', 1, o).toString(36)), JSON.stringify([o.last, o.c]));
  out.push(r + ' ' + u + ' ' + lit(c) + ' ' + l.join(' '));
}
// a value of any kind, where the code saw strings, or strings of one character, or anything
for (var c of letters) for (var seen of [more, ['a', 'z'], ['m'], more.concat(odd.slice(0, 7))]) {
  var body = 'var n = 0; ' + ops.map((op, k) => 'if (v ' + op + ' ' + lit(c) + ') n += ' + (1 << k) + '; if (' + lit(c) + ' ' + op + ' v) n += ' + (256 << k) + ';').join(' ') + ' return n; // ' + id++;
  var f = new Function('v', body), l = [];
  for (var i = 0; i < 230; i++) f(seen[i % seen.length]);
  for (var v of more.concat(odd)) l.push(attempt(() => f(v).toString(36)));
  l.push(f('m' + more[i % 5]).toString(36), f(more[2] + more[3] + text.repeat(3)).toString(36));
  out.push(lit(c) + ' ' + l.join(' '));
}
// two strings, neither constant
for (var op of ops) {
  var f = new Function('a', 'b', 'return a ' + op + ' b // ' + id++), l = '';
  for (var i = 0; i < 230; i++) f(more[i % 15], more[i % 7]);
  for (var a of more) for (var b of more) l += +f(a, b);
  for (var a of odd) for (var b of ['m', 5]) l += attempt(() => +f(a, b)) + attempt(() => +f(b, a));
  out.push(op + ' ' + l);
}
// the character is what an exit or a handler finds
function scan(s, stop) { var r = ''; for (var i = 0; i < s.length; i++) { var c = s[i]; if (c >= 'a' && c <= 'z' || c === '_') r += c; else if (c >= '0' && c <= '9') { try { r += stop(c); } catch (e) { r += '<' + c + e + '>'; } } else r += c < 'A' ? '.' : c; } return r; }
for (var i = 0; i < 200; i++) scan('ab_9Z ', c => c);
out.push(scan('x7Y{ \u00e9', c => c + 1), scan('5a6', c => { throw c; }), scan('q1', c => ({ toString() { return 'O'; } })));
out.join('\n');
