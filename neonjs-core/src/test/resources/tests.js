// ||, &&, ??, ?., ternaries and defaults: values tested, and tested again where they meet.
var out = [], P = (...a) => { out.push(a.map(String).join(' ')); };
var objs = []; for (var i = 0; i < 50; i++) objs.push(i % 11 === 10 ? null : i % 13 === 12 ? undefined : { id: i % 7 === 6 ? undefined : i % 9 === 8 ? null : i, n: { m: i / 2, s: 's' + i }, z: i % 3 ? 0 : '' });
function opt(i) { return objs[i]?.id ?? 1; } function deep(i) { return objs[i]?.n?.m ?? -1; } function deep2(i) { return objs[i]?.n.m; } function meth(i) { return objs[i]?.n.s?.slice(1) ?? 'none'; }
function or2(a, b, c) { if ((a || b) && c) return 1; return 2; } function or3(a, b, c) { return (a || b) && c; } function and(a, b, c) { return a && b || c; } function mix(a, b, c) { return (a && b) ?? c; } function tern(a, b, c) { return (a ? b : c) ? 'y' : 'n'; }
function nn(a, b, c) { return (a ?? b) || c; } function chain(a, b, c) { return !(a && !b) || (c && a !== c); } function def(a, b) { var { x = 5, y = x } = a || {}; return S(x) + S(y || b); }
function same(a, b) { return (a || a) && (b && b); } function keep(a, b) { var t = a && b; if (t) return [t, a]; return t === undefined ? 'u' : t; } function keep2(a, b) { var t = a ?? b; if (t ?? 0) t += typeof t === 'bigint' ? 1n : 1; return t; }
function loop(n) { var s = 0, last = null; for (var i = 0; i < n; i++) { s += objs[i % 50]?.id ?? 1; last = (i & 1 && last) || i; if (last && i & 2) s += last; } return s; }
function wl(n) { var i = 0, s = 0, f = true; while ((f && i < n) || i < 5) { i++; if (i > 20 || !f) f = false; s += f ? i : 0.5; } return s + ',' + i; }
function dw(n) { var i = 0, x; do { x = i % 5 ? i : null; i += 2; } while ((x ?? 1) && i < n); return i; }
function sw(a) { var r = a === 1 ? 'a' : a === 2 ? null : undefined; return r ?? (a > 3 ? 'big' : 'small'); } function tr(a, b) { try { return (a?.x.y ?? b) || a.q.r; } catch (e) { return e.name + (a ?? 'nul'); } finally { if ((a || b) && b) fin++; } }
var fin = 0, inl = (a, b) => a || b, use = (a, b, c) => inl(a, b) ? inl(b, c) : inl(c, a);
function* gen(n) { for (var i = 0; i < n; i++) { var g = yield (objs[i]?.id ?? 'd') || i; if (g || (g ?? i > 3)) yield g; } }
var vs = [0, 1, -0, NaN, '', 'x', null, undefined, true, false, 2.5, {}, 3n, 0n], res = []; function S(v) { return Object.is(v, -0) ? '-0' : typeof v + (typeof v === "object" ? JSON.stringify(v, (k, x) => typeof x === 'bigint' ? 'B' + x : x) : v); }
for (var r = 0; r < 30; r++) { res = []; for (var a of vs) for (var b of vs) { res.push(keep(a, b), S(same(a, b)), S(keep2(a, typeof b === 'bigint' ? 7 : b === undefined ? 1 : b) ), S(use(a, b, r & 1)), S(tern(a, b, 1)), S(def(a && { x: a, y: b }, 3))); res.push(tr(a, b)); for (var c of [0, 'c', null, undefined]) res.push(or2(a, b, c), S(or3(a, b, c)), S(and(a, b, c)), S(mix(a, b, c)), S(nn(a, b, c)), S(chain(a, b, c))); } }
res = res.map(x => typeof x === 'object' ? S(x) : typeof x === 'bigint' ? 'B' + x : x); var h = 0; for (var x of res.join('|')) h = (h * 31 + x.charCodeAt(0)) | 0; P(h, res.length, fin); P(res.slice(0, 60).join());
for (r = 0; r < 60; r++) { res = []; for (i = 0; i < 50; i++) res.push(opt(i), deep(i), deep2(i), meth(i), sw(i % 6)); } P(res.join()); for (r = 0; r < 20; r++) h = [loop(500), wl(40), dw(30), [...gen(50)].join()]; P(h.join(' '));
out.join('\n')
