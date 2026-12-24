// Values of the script's constants, which the optimizing tier compiles in.
const out = [];
const N = 10, HALF = 0.5, NEG0 = -0, NAN = NaN, INF = -Infinity, BIG = 4294967296, YES = true, NO = false;
const M64 = 0xffffffffffffffffn, SMALL = -7n, LARGE = 1n << 70n, NAME = 'n', NUL = null, UNDEF = undefined, LIST = [1, 2];
const show = v => Array.isArray(v) ? '[' + v.map(show).join() + ']' : typeof v === 'bigint' ? v + 'n' : Object.is(v, -0) ? '-0' : String(v);
function run(name, f) {
  let r;
  for (let i = 0; i < 60; i++) { try { r = f(i); } catch (e) { r = e.name + ': ' + e.message; } if (i % 20 === 19) out.push(name + ' ' + i + ' ' + show(r)); }
}
run('sum', i => { let s = 0; for (let k = 0; k < N; k++) s += k * HALF; return s + i; });
run('zero', i => [NEG0, NEG0 + 0, 1 / NEG0, NEG0 * i, Math.min(NEG0, 0), i % N]);
run('nan', i => [NAN === NAN, NAN, i < NAN, NAN | i, INF, INF + i, Math.max(INF, i)]);
run('big', i => [BIG, BIG | 0, BIG + i, BIG >>> 1, BIG * BIG, i / BIG]);
run('cond', i => [YES ? i : -i, NO ? i : -i, YES && i, NO || i, !NO, YES + i, YES === NO]);
run('bits', i => [BigInt(i) * SMALL & M64, M64, SMALL, SMALL + M64, LARGE, LARGE + BigInt(i), M64 === BigInt.asUintN(64, -1n)]);
run('other', i => [NAME + i, NUL, UNDEF, NUL ?? i, UNDEF === undefined, LIST[i & 1], LIST.length]);
run('kept', i => { const o = { a: HALF, b: N, c: M64, d: YES }, f = () => HALF + o.a; return [o.a, o.b, o.c, o.d, f(), [HALF, BIG, SMALL]]; });
run('assign', i => { N = i; });
run('assigned', i => { try { HALF = i; } catch (e) { return [HALF, e instanceof TypeError]; } });
run('typeof', i => [typeof HALF, typeof M64, typeof YES, typeof NUL]);
// not initialized yet where first used
const early = () => LATE + 1;
for (let i = 0; i < 40; i++) { try { early(); } catch (e) { if (i % 39 === 0) out.push(e.name); } }
const LATE = 41;
run('late', i => early() + LATE);
// (a function's own, and a variable of the same name inside)
run('shadow', i => { const N = i; let r = 0; { const HALF = 2; r = HALF * N; } return r + HALF; });
// left in the middle, with what the constants made
run('exit', i => { let a = HALF, b = M64, c = NEG0; const g = x => x.v; const v = g(i < 50 ? { v: 1 } : { w: 0, v: 'x' }); return [a, b, c, v + HALF]; });
let changing = 5;
run('variable', i => { if (i === 30) changing = 'x'; return changing + N; });
out.join('\n');
