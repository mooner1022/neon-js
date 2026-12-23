// Strings appended to one by one, compared with constants, taken apart; arrays and collections made of them.
var out = [], P = (...a) => { out.push(a.map(String).join(' ')); };
function grow(n, x) { var s = ''; for (var i = 0; i < n; i++) s += x; return s; }
function versions(n) { var s = '', all = []; for (var i = 0; i < n; i++) { s += String.fromCharCode(97 + i % 26); if (i % 7 == 0) all.push(s); if (i % 50 == 49) { var t = s + 'X', u = s + 'Y'; t += 'Z'; u += 'W'; all.push(t, u); s += '!'; } } var h = 0; for (var a of all) { h = (h * 31 + a.length) | 0; h = (h * 31 + a.charCodeAt(a.length - 1)) | 0; h = (h * 31 + a.charCodeAt(a.length >> 1)) | 0; } return h + ' ' + all.length + ' ' + all[all.length - 1].slice(-9); }
function mixed(n) { var s = ''; for (var i = 0; i < n; i++) { s += i; if (i % 40 == 39) s = s.slice(1); if (i % 100 == 99) s = '(' + s + ')'; s += i % 3 ? 'é' : '\u4e00'; if (i % 77 == 0 && s.indexOf('9') < 0) s += '9'; } return s.length + s.slice(0, 40) + s.slice(-40); }
function pre(n) { var s = ''; for (var i = 0; i < n; i++) s = 'ab' + s; return s.length + s.slice(0, 5); }
function big() { var s = 'q'.repeat(300), r = ''; for (var i = 0; i < 40; i++) r += s; for (i = 0; i < 40; i++) r += 'z'; for (i = 0; i < 9; i++) r += s; return r.length + r.slice(11990, 12045) + (r === r + '') + r.lastIndexOf('z'); }
function sw(s) { switch (s) { case 'w1': return 1; case 'w2': return 2; case 'w3': return 3; case '': return 4; case 5: return 5; case null: return 6; default: return 0; } }
function eq(s) { return (s === 'w1') + 2 * (s !== 'w1') + 4 * ('w2' === s) + 8 * ('w2' !== s); }
var ws = ['w1', 'w2', 'w3', 'w' + 1, grow(3, 'w'), 'w4', '', 5, null, undefined, {}, 'w1' + '', new String('w1'), 1n, true]; var long1 = grow(40, 'a'), long2 = grow(40, 'a');
for (var r = 0; r < 60; r++) { for (var w of ws) { sw(w); eq(w); } grow(100, 'x'); versions(120); mixed(150); pre(60); if (r % 9 == 0) big(); }
P(ws.map(sw).join(), ws.map(eq).join(), long1 === long2, long1 === long2 + 'a', sw(long1)); P(grow(5000, 'xy').length, versions(1000), mixed(2000), pre(500), big());
var o = {}; o[grow(50, 'k')] = 1; P(o['k'.repeat(50)], Object.keys(o)[0].length); var s0 = grow(100, 'm'); var m = new Map([[s0, 1]]); s0 += 'n'; P(m.get('m'.repeat(100)), m.has(s0), s0.length);
P(grow(1100000, 'x').length, grow(300, 'ab'.repeat(60)).length); P('a-b-c'.split(''), 'abc'.split('', 2), ''.split(''), 'x\ud83d\ude00'.split('').length, 'abc'.split('', -1), 'abc'.split('', 0));
P(Array.from('héy'), Array.from({ length: 3 }, (v, i) => i), Array.from([1, , 3]), Array.from(new Set([1, 2]), String).join('+')); class MA extends Array {} P(MA.from([1, 2]) instanceof MA, JSON.stringify(Array.from.call(Object, [1, 2])), Array.from.call(undefined, [1]).length); try { Array.from([1, 2], x => { if (x == 2) throw 'E' + x; }); } catch (e) { P(e); }
var sets = 0; class S2 extends Set { add(v) { sets++; return super.add(v); } } P(new S2([1, 2, 2]).size, sets); var om = Map.prototype.set; Map.prototype.set = function (k, v) { sets++; return om.call(this, k, v); }; P(new Map([[1, 2], [3, 4]]).size, sets); Map.prototype.set = om; P(new Map([[1, 2], [3, 4]]).size, sets, new Set('hello').size); try { new Map([1]); } catch (e) { P(e.name); }
out.join('\n')
