// Loops in, around and next to exception handlers (handler-loops.txt: Node.js 24's results).
var out = [], log = [];
function show(v) { return typeof v === 'string' ? v : v instanceof Error ? v.name : v === undefined ? 'undefined' : JSON.stringify(v); }
function run(name, f, n = 40) { var last = []; for (var i = 0; i < n; i++) { log.length = 0; var r; try { r = f(i); } catch (e) { r = 'threw ' + show(e); } last.push(show(r) + (log.length ? ' ' + log.join() : '')); } out.push(name + ': ' + last.slice(-6).join(' ; ')); }
var objs = []; for (var q = 0; q < 50; q++) objs.push({ v: q, w: { k: q % 7 } });
var scale = 2, table = [1, 2, 3, 4, 5, 6, 7, 8];

// what the loop reads and does not change, moved out of it; the handler reads and changes the loop's numbers
run('each', i => { var s = 0, bad = 0; for (var k = 0; k < 60; k++) { try { s += objs[(k + i) % 53].v * scale; } catch (e) { bad++; s -= k; } } return [s, bad]; });
run('thrown', i => { var s = 0.5; for (var k = 0; k < 60; k++) { try { if (k % 7 === i % 7) throw k; s += table[k & 7]; } catch (e) { s += e * 2; } } return s; });
run('kinds', i => { var s = 0, t = 1; for (var k = 0; k < 40; k++) { try { if (k === 30) t = 'x'; if (k % 9 === 8) throw t; s += k; } catch (e) { s = s + e; t = 1; } } return s; });
run('finally', i => { var s = 0; for (var k = 0; k < 50; k++) { try { if (k % 10 === 9) continue; if (k === 45 + i % 8) break; s += objs[k].w.k; } finally { s += 0.25; } } return s; });
// what the handler changes: the loop's globals, its table, the shape of its objects
run('globals', i => { var s = 0; for (var k = 0; k < 40; k++) { try { if (k === 20) throw 1; s += scale * table[k & 7]; } catch (e) { scale = i % 3 + 0.5; table = table.slice(1).concat(k); } } scale = 2; table = [1, 2, 3, 4, 5, 6, 7, 8]; return s; });
run('holder', i => { var o = { a: 1, b: i }, s = 0; for (var k = 0; k < 40; k++) { try { s += o.a; if (k === 25) throw o; s += o.b; } catch (e) { if (i % 4 === 3) o = { b: 1, a: k }; else e.a = 'y'; } } return s; });
run('added', i => { var o = { a: 1 }, s = ''; for (var k = 0; k < 12; k++) { try { o['p' + k % 5] = k; if (k & 1) null.x; s += o.p2; } catch { delete o.p1; o.q = k; s += Object.keys(o).length; } } return s; });
// a loop in the block, its counter and what it read last read by the handler
run('inside', i => { var k = 0, last; try { for (; k < 60; k++) { last = objs[k + i % 5]; last.w.k; } } catch (e) { return [e.name, k, last]; } return 'end'; });
run('insideLate', i => { var s = 0, k = 0; try { while (true) { s += table[k & 7] * 1.5; if (++k > 30 + i % 9) throw s; } } catch (e) { return [e === s, k, s]; } finally { log.push(k); } });
run('both', i => { var s = 0; for (var a = 0; a < 6; a++) { try { for (var b = 0; b < 12; b++) { s += objs[a * 9 + b].v; if (b === 10 && a % 3 === i % 3) throw b; } s += 1000; } catch (e) { s += typeof e === 'number' ? 0.5 : 0.125; } } return s; });
// handlers around handlers: the block of one may be left through the other
run('nested', i => { var s = 0; for (var k = 0; k < 30; k++) { try { try { if (k % 5 === 0) throw k; if (k % 5 === 1) null.f; s += k; } catch (e) { if (typeof e !== 'number') throw e.name.length; s += 0.5; } finally { s *= 2; if (s > 1e6) s = 1; } } catch (e) { s += e; } } return s; });
run('nestedLoops', i => { var s = 0, n = 0; outer: for (var a = 0; a < 9; a++) { try { for (var b = 0; b < 9; b++) { try { if (b === a) continue outer; if (a + b === 11) break outer; if ((a ^ b) === 5) throw a; s += table[b & 7]; } catch (e) { n += e; if (n > 40) return 'many' + s; } finally { s += 0.5; } } } finally { n++; } } return [s, n]; });
run('rethrown', i => { var s = 0; for (var k = 0; k < 25; k++) { try { try { throw k; } finally { s += k; if (k % 4 === 0) continue; } } catch (e) { s += e * 100; } } return s; });
run('handlerLoop', i => { var s = 0; for (var k = 0; k < 6; k++) { try { objs[60 + k].v; } catch (e) { for (var m = 0; m < 20; m++) { try { if (m === 7 + k) throw m; s += m; } catch (x) { s += x * 1000; break; } } } } return s; });
// ways into the block other than from the code before it, and out of its middle
run('either', i => { var s = 0; for (var k = 0; k < 40; k++) { if (k & 1) { try { s += k; if (k % 7 === 0) throw s; } catch (e) { s = e / 2; } } else s += 1; } return s; });
run('cases', i => { var s = 0; for (var k = 0; k < 40; k++) { switch (k % 5) { case 0: try { s += objs[k * 2].v; } catch { s += 1; } case 1: s += 2; break; case 3: try { throw s; } catch (e) { s = e + 3; break; } finally { s += 0.5; } default: s -= 1; } } return s; });
run('gaps', i => { var s = 0; function f(k) { for (var m = 0; m < 9; m++) { try { if (m === k) return m; if (m === 7) throw 'seven'; } catch (e) { return e; } finally { s += m; } } return 'none'; } return [f(i % 9), f(i % 5), s]; });
run('first', function (i) { try { while (i < 100) { i += 7; if (i === 77) throw i; } } catch (e) { return -e; } return i; });
run('again', i => { var n = 0; do { try { n++; if (n % 3) throw n; } catch (e) { n += 0.5; continue; } } while (n < 40 + i % 3); return n; });
run('conditional', i => { var s = 0, k = 0; while (k < 30 ? (k++, true) : false) try { s += k % 6 === i % 6 ? undefinedName : k; } catch (e) { s += e.name.length; } return s; });
// variables a closure keeps, an object not made, a string built, in the loop and its handler
run('kept', i => { var fs = []; for (let k = 0; k < 12; k++) { try { let t = k * 2; fs.push(() => t++ + k); if (k % 4 === 0) throw t; } catch (e) { fs.push(() => k + '!' + e); } } return fs.map(f => (f(), f())).join(); });
run('unmade', i => { var s = 0; for (var k = 0; k < 40; k++) { var p = { x: k, y: 1 }; try { p.y = p.x * 2; if (k % 6 === 0) throw p; s += p.y; } catch (e) { e.x++; s += p.x + e.y; } } return s; });
run('unmadeLost', i => { var s = 0; for (var k = 0; k < 40; k++) { var p = { x: k, y: 1 }; try { if (k % 6 === 0) null[p.x]; p.y = k; } catch { p.x = -p.y; } s += p.x * 3 + p.y; } return s; });
run('text', i => { var s = ''; for (var k = 0; k < 20; k++) { try { s += k; if (s.length > 15) throw s.length; s += '-'; } catch (e) { s = s.slice(e - 5) + '|'; } } return s; });
run('arrays', i => { var a = [], s = 0; for (var k = 0; k < 30; k++) { try { a.push(k); if (k % 8 === 7) throw a; a[k & 3] += 0.5; } catch (e) { s += e.length; a = [k]; } s += a[a.length - 1]; } return s; });
// arguments, this and a call that throws from below
run('receiver', i => { var o = { n: 0, add(k) { if (k % 5 === 4) throw new TypeError('k' + k); this.n += k; return this.n; }, all(n) { for (var k = 0; k < n; k++) { try { this.add(k); } catch (e) { this.n += e.message.length; arguments[0] = n; } } return this.n; } }; return o.all(30 + i % 4); });
run('iterators', i => { var s = 0; for (var k = 0; k < 10; k++) { try { for (var x of k & 1 ? objs.slice(0, k) : new Set([k, 5])) { s += typeof x === 'number' ? x : x.v; if (s % 11 === 0) throw x; } } catch (e) { s += 7; } } return s; });
run('depth', i => { function down(n) { try { return n ? 1 + down(n - 1) : null.x; } catch (e) { if (n < 3) throw e; return n; } } var s = 0; for (var k = 3; k < 12; k++) s += down(k); return s; });
// blocks that only throw, whose changes the loop sees the next time around, and loops that only an exception ends
var step = x => x + 1, list = [5, 6, 7, 8];
run('throwsGlobal', i => { var s = 0; for (var k = 0; k < 40; k++) { s += scale; try { if (k === 11 + i % 9) { scale = 7; throw 1; } s += scale; } catch { s += 0.5; } } scale = 2; return s; });
run('throwsShape', i => { var o = { a: 1, b: 2 }, s = 0; for (var k = 0; k < 40; k++) { s += o.b === 'z' ? 7 : o.b; try { if (k === 11 + i % 9) { delete o.a; o.b = 'z'; throw 1; } s += o.a === undefined ? 100 : o.a; } catch { s += 0.5; } } return s + o.b; });
run('throwsLength', i => { var s = 0; for (var k = 0; k < 40; k++) { s += list[k & 1] * 2 + list.length; try { if (k === 11 + i % 9) { list.length = 2; list[1] = 0.5; throw 1; } s += list[k & 3] === undefined ? 100 : list[k & 1] + list.length; } catch { s += 0.5; } } list = [5, 6, 7, 8]; return s; });
run('throwsFunction', i => { var s = 0; for (var k = 0; k < 40; k++) { s = step(s) % 1000; try { if (k === 11 + i % 9) { step = x => x * 2; throw 1; } s = step(s); } catch { s += 0.5; } } step = x => x + 1; return s; });
run('throwsKept', i => { var t = 1, get = () => t, s = 0; for (var k = 0; k < 40; k++) { s += t; try { if (k === 11 + i % 9) { t = 9; throw 1; } s += t + get(); } catch { s += 0.5; } } return s; });
run('endless', i => { var s = 0, b = 0; for (var a = 0; a < 8; a++) { try { for (;;) { s = step(s) + objs[b++ % 50].v * scale; if (b % 7 === i % 7) throw b; } } catch (e) { s += e; } } return [s, b]; });
run('endlessChanges', i => { var s = 0, b = 0; for (var a = 0; a < 8; a++) { s = step(s) + list[1]; try { s += list[a & 1]; for (;;) { s = step(s); if (++b % 9 === 0) { step = a & 1 ? x => x + 1 : x => x + 3; list = a & 1 ? [5, 6, 7, 8] : [0.5, 'q'.length]; throw null; } } } catch (e) { s += list[0]; } } step = x => x + 1; list = [5, 6, 7, 8]; return [s, b]; });
run('endlessNested', i => { var s = 0, b = 0, o = { n: 0 }; function f(o) { o.n++; if (o.n % 5 === 0) throw o; return o.n; } for (var a = 0; a < 5; a++) { try { while (true) { try { while (true) s += f(o) * scale; } catch (e) { if (++b % 3 === 0) throw e; s += 0.25; } } } catch (e) { if (e !== o) throw e; o = { m: 1, n: e.n }; s++; } } return [s, b, o.n]; });
// activations that suspend in the block
function* gen(n) { var s = 0; for (var k = 0; k < n; k++) { try { s += yield k; if (k % 5 === 4) throw k; } catch (e) { s -= typeof e === 'number' ? e : 50; } finally { log.push(s); } } return s; }
run('suspended', i => { var g = gen(14), r = g.next(), s = 0; while (!r.done) { s += r.value; r = r.value === 6 ? g.throw('t') : g.next(i % 5); } return [s, r.value, log.splice(0).length]; });
out.join('\n');
