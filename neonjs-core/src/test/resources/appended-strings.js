// Strings appended to in loops, and what else may have them: arrays, closures, other variables, handlers, generators.
var result = [], P = (...a) => { result.push(a.map(String).join(' ')); };
function H(s) { s = String(s); var h = 0; for (var i = 0; i < s.length; i++) h = (h * 31 + s.charCodeAt(i)) | 0; return s.length + ':' + h + ':' + s.slice(0, 12) + '..' + s.slice(-12); }
function plain(n) { var s = ''; for (var i = 0; i < n; i++) s += 'x'; return s; }
function nums(n) { var s = ''; for (var i = 0; i < n; i++) s += i / 2; return s; }
function mixed(n) { var s = ''; for (var i = 0; i < n; i++) { s += 'a' + i; s += i; s += ','; } return s; }
function prev(n) { var s = '', p = '', out = []; for (var i = 0; i < n; i++) { p = s; s += 'ab' + i; if (i % 7 === 3) out.push(p); } return out.join('|') + s + p; }
function kept(n) { var s = '', a = []; for (var i = 0; i < n; i++) { s += 'q' + i; a.push(s); } return a.map(H).join(); }
function sometimes(n) { var s = '', a = []; for (var i = 0; i < n; i++) { s += 'long piece ' + i; if (i % 5 === 0) a.push(s); } return a.map(H).join() + H(s); }
function cond(n) { var s = 'start of it all, long enough to be a rope', t = s; for (var i = 0; i < n; i++) { if (i & 1) s += 'odd'; else if (i % 3) s += i; } return s + '#' + t; }
function two(n) { var s = '', t = ''; for (var i = 0; i < n; i++) { s += 'left' + i; t += 'right'; if (i % 6 === 5) { var x = s; s = t; t = x; } } return s + '#' + t; }
function same(n) { var s = '', t; for (var i = 0; i < n; i++) { s += 'abcdefgh'; t = s; t += 'T'; s += t.length; } return s + t; }
function self(n) { var s = 'ab'; for (var i = 0; i < Math.min(n, 10); i++) { s += s; s += '-'; } return s; }
function nest(n) { var s = ''; for (var i = 0; i < n; i++) { var r = s; for (var j = 0; j < 5; j++) r += j + ' '; s += r.length; for (var k = 0; k < 3; k++) s += 'k'; } return s + r; }
function outer(n) { var a = [], s = 'seed of forty characters, so it is a rope'; s += plain(9); for (var i = 0; i < n; i++) { var u = s; for (var j = 0; j < 4; j++) u += i; a.push(u); } return a.join() + s; }
function len(n) { var s = ''; for (var i = 0; s.length < n * 10; i++) { s += 'abc'; if (s.length % 7 === 0) s += '!'; } return s; }
function tr(n) { var s = ''; for (var i = 0; i < n; i++) { try { s += 'try' + i; if (i % 4 === 1) throw s; s += 'ok'; } catch (e) { s += 'c' + e.length; } finally { s += 'f'; } } return s; }
function cap(n) { var s = '', f = []; for (var i = 0; i < n; i++) { s += 'closure'; if (i % 9 === 0) f.push(() => s.length); } return s + f.map(g => g()); }
function lets(n) { var f = []; for (let i = 0, s = ''; i < n; i++) { s += 'per turn '; f.push(() => s); } return f.map(g => H(g())).join(); }
function each(n) { var s = ''; for (var x of Array.from({ length: n }, (_, i) => i)) s += x + ';'; [1, 2, 3, 4, 5, 6, 7, 8, 9].forEach(x => { s += 'each' + x; }); return s; }
function objs(n) { var o = { toString() { return s; } }, s = 'forty characters of some text to be a rope'; for (var i = 0; i < n; i++) { s += i % 5 ? 'z' : o; if (s.length > 5000) s = s.slice(0, 50); } return s; }
function kinds(n, z) { var s = z; for (var i = 0; i < n; i++) s += i % 2 ? 'st' : i; return s; }
function big(n) { var s = 1n; for (var i = 0; i < n; i++) s += 2n; var t = ''; for (i = 0; i < n; i++) t += s; return t; }
function eq(n) { var s = '', t = '', c = 0; for (var i = 0; i < n; i++) { s += 'same'; t += 'same'; if (s === t) c++; if (i % 11 === 10) t += '?'; } return s + t + c; }
function* gen(n) { var s = ''; for (var i = 0; i < n; i++) { s += 'gen' + i; if (i % 3 === 0) yield s; } return s; }
function ret(n) { var s = ''; for (var i = 0; ; i++) { s += 'r' + i; if (i > n) return s; } }
function longs(n) { var s = '', p = 'p'.repeat(300), e = ''; for (var i = 0; i < n; i++) { s += i % 3 ? p : 'short'; s += e; } return s; }
function deop(n, v) { var s = '', p; for (var i = 0; i < n; i++) { p = s; s += 'deopt here '; if (i === 40) v = { valueOf() { return p.length + s.length; } }; s += v * 2; } return p + '|' + s; }
function chars(str) { var r = ''; for (var i = 0; i < str.length; i++) { var c = str[i]; r += c === 'a' ? '&a;' : c; } return r; }
function rev(str) { var r = ''; for (var c of str) r = c + r; return r; } function pad(n) { var s = '', a = []; for (var i = 0; i < n; i++) { var t = '' + i; while (t.length < 40) t = t + '0'; s += t; a.push(t); } return s + a.join(''); }
var F = { plain, nums, mixed, prev, kept, sometimes, cond, two, same, self, nest, outer, len, tr, cap, lets, each, objs, k1: n => kinds(n, 0), k2: n => kinds(n, ''), k3: n => kinds(n, 'a string that is longer than thirty two'), k4: n => kinds(n, null), big, eq, g: n => [...gen(n)].map(H).join(), ret, longs, deop: n => deop(n, 3), chars: n => chars(plain(n) + 'abcabc' + nums(n)), rev: n => rev(nums(n)), pad };
for (var name in F) for (var r = 0; r < 40; r++) { var n = [3, 50, 0, 17, 120][r % 5], x; try { x = H(F[name](n)); } catch (e) { x = e.name + e.message; } if (r % 8 === 0 || r > 34) P(name, r, x); }
result.join('\n')
