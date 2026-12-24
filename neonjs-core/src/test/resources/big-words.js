// BigInts that compiled code holds as 64-bit words (BigWords): at the bounds of what fits, in loops, in exits, in arrays of them
var out = [];
const M = 0xffffffffffffffffn;
function show(v) { return typeof v === 'bigint' ? v + 'n' : v instanceof Error ? v.name : ArrayBuffer.isView(v) ? '[' + Array.prototype.join.call(v) + ']' : Array.isArray(v) ? '(' + v.map(show) + ')' : String(v); }
function run(name, f, cases) {
  var r, i, k, call = c => { try { return f(c[0], c[1], c[2]); } catch (e) { return e; } };
  for (i = 0; i < 30; i++) for (k = 0; k < cases.length; k++) { r = show(call(cases[k])); if (i === 0 || i === 29) out.push(name + ' ' + r); }
}
var edges = [0n, 1n, -1n, 255n, 0x7fffffffn, -0x80000000n, 0xffffffffn, 0x100000000n, 2n ** 53n, 2n ** 63n - 1n, -(2n ** 63n), 2n ** 63n, 2n ** 64n - 1n, 2n ** 64n, -(2n ** 63n) - 1n, 3n ** 60n, -(3n ** 60n)];
var pairs = []; for (var i = 0; i < edges.length; i++) for (var j = 0; j < edges.length; j += 3) pairs.push([edges[i], edges[(i + j) % edges.length]]);
var singles = edges.map(x => [x]), odd = [[5n, 1], ['5', 1n], [1.5, 2n], [undefined, 1n], [null, null], [{ valueOf() { return 7n; } }, 2n], [Symbol.iterator, 1n], [true, 3n]];

// what the operators give, each of operands of a known size
run('unsigned', (a, b) => { a &= M; b &= M; return [a + b & M, a - b & M, a * b & M, a ^ b, a | b, a & b, ~a & M, -a & M]; }, pairs);
run('signed', (a, b) => { a = BigInt.asIntN(64, a); b = BigInt.asIntN(64, b); return [BigInt.asIntN(64, a + b), BigInt.asIntN(64, a - b), BigInt.asIntN(64, a * b), a ^ b, a | b, a & b, ~a, -a]; }, pairs);
run('mixed', (a, b) => { a = BigInt.asUintN(64, a); b = BigInt.asIntN(64, b); return [a + b, a * b, a & b, a | b, a ^ b, BigInt.asUintN(64, a * b), BigInt.asIntN(33, a - b)]; }, pairs);
run('unsigned order', (a, b) => { a &= M; b &= M; return [a < b, a > b, a <= b, a >= b, a === b, a !== b, a == b, !a, a ? 1 : 2].map(Number); }, pairs);
run('signed order', (a, b) => { a = BigInt.asIntN(64, a); b = BigInt.asIntN(64, b); return [a < b, a > b, a <= b, a >= b, a === b, a !== b, a == b, !b, b ? 1 : 2].map(Number); }, pairs);
run('mixed order', (a, b) => { a = BigInt.asUintN(64, a); b = BigInt.asIntN(64, b); return [a < b, a > b, a <= b, a >= b, a === b, a != b].map(Number); }, pairs);
run('unsigned division', (a, b) => { a &= M; b = b & M | 1n; return [a / b, a % b, a / 10n, a % 1000000007n, a / M, a % M, a / (1n << 63n)]; }, pairs);
run('signed division', (a, b) => { a = BigInt.asIntN(64, a); b = (b & 0xffffn) + 1n; return [a / b, a % b, a / -b, a % -b, a / -1n, a % -1n, a % (1n << 62n)]; }, pairs);
run('division by 0', (a, b) => (a & M) / (b & 1n) + (a & M) % (b & 1n), pairs);
run('left', a => { a &= M; return [a << 0n & M, a << 1n & M, a << 63n & M, a << 64n & M, a << 100n & M, a << 7n, a << 3000n & M, a << -3n]; }, singles);
run('right', a => { var s = BigInt.asIntN(64, a), u = a & M; return [s >> 0n, s >> 1n, s >> 63n, s >> 64n, s >> 500n, u >> 0n, u >> 1n, u >> 63n, u >> 64n, u >> 500n, u >> -2n, (u * u) >> 64n]; }, singles);
run('widths', a => [0, 1, 7, 8, 31, 32, 33, 63, 64, 65, 200].map(n => BigInt.asIntN(n, a)).concat([BigInt.asIntN(1, a & M), BigInt.asIntN(32, a & M), BigInt.asIntN(63, a & M), BigInt.asIntN(0, a & M), BigInt.asUintN(0, a & M), BigInt.asUintN(1, a & M), BigInt.asUintN(63, -(a & M)), BigInt.asUintN(65, -(a & M)), BigInt.asUintN(64, -(a & M))]), singles);
run('rotated', (a, b) => { var rotl = (x, k) => (x << k | x >> 64n - k) & M; return [rotl(a & M, 23n), rotl(b & M, 1n), rotl(a & M, 64n), rotl(a & M, 65n)]; }, pairs);
run('numbers', a => [Number(a & M), Number(BigInt.asIntN(64, a)), Number((a & M) - 1n), String(a & M), typeof (a & M), (a & M) == 255, (a & M) < 1.5, `${a & M}`], singles);
run('of numbers', (a, b) => [BigInt(a | 0) * 3n, BigInt.asUintN(64, BigInt(a | 0)), BigInt.asUintN(64, BigInt(b)), BigInt(b) & M], [[1, 2], [-1, -2], [2147483647, 2 ** 53], [-2147483648, -(2 ** 70)], [0, -0], [1.5, 1e300], [NaN, 1.5], [1, NaN]]);

// loops, the variables of which are held as longs, or cannot be
run('hash', (seed, n) => { var h = seed; for (var i = 0; i < n; i++) h = BigInt.asUintN(64, (h ^ BigInt(i & 255)) * 0x100000001b3n); return h; }, [[0xcbf29ce484222325n, 60], [0n, 5], [-1n, 40], [1n << 80n, 40], [5, 3], [undefined, 0], ['1', 9]]);
run('signed steps', (seed, n) => { var h = BigInt.asIntN(64, seed), k = 0; for (var i = 0; i < n; i++) { h = BigInt.asIntN(64, h * 6364136223846793005n + 1442695040888963407n); if (h < 0n) k++; } return [h, k]; }, [[1n, 60], [-1n, 60], [1n << 90n, 60]]);
run('grows', n => { var a = 1n, s = 0n; for (var i = 0; i < n; i++) { s += a & M; a = a * 3n; if (i % 50 === 49) a &= M; } return [a, s]; }, [[10], [120]]);
run('counts', (n, m) => { var k = 0; for (var i = 0n; i < n; i++) if ((i & m) === 0n) k++; return k; }, [[50n, 3n], [50n, 0n], [3n, 1n << 70n], [2, 1n], ['4', 1n]]);
run('swapped', n => { var a = 1n, b = 2n, c; for (var i = 0; i < n; i++) { c = a; a = b; b = BigInt.asUintN(64, b * 5n - c); } return [a, b, c]; }, [[0], [1], [2], [70]]);
run('two sorts', n => { var x = 0n; for (var i = 0; i < n; i++) x = i % 7 === 6 ? BigInt.asIntN(64, ~x) : BigInt.asUintN(64, x * 31n + 7n); return x; }, [[1], [7], [8], [90]]);
run('in a handler', n => { var x = 1n, y = 0n; for (var i = 0; i < n; i++) try { x = x * 7n & M; if (i % 9 === 8) throw x; y ^= x; } catch (e) { y = BigInt.asIntN(64, y + e); } finally { y = BigInt.asIntN(64, y << 1n); } return [x, y]; }, [[3], [80]]);
run('left in the middle', (a, n, o) => { var h = BigInt.asUintN(64, a), last; for (var i = 0; i < n; i++) { var p = h * 0x9e3779b97f4a7c15n, q = p - 1n << 3n; last = o.f; h = p & M; if (i === n - 1) last = [last, p, q, -p, ~q]; } return [h, last, q & M]; },
  [[3n, 40, { f: 1 }], [5n, 40, { get f() { return 'g'; } }], [M, 9, { g: 1, f: 2 }], [7n, 3, null], [1n, 2, 'x']]);

// arrays of BigInts, and what else is given to them
var views = T => [new T(8), new T(new ArrayBuffer(64)), new T(new ArrayBuffer(96), 16, 8), new T(12).subarray(2, 10), new T(new ArrayBuffer(64, { maxByteLength: 72 }))];
var fill = (a, v, n) => { for (var i = 0; i < n; i++) { a[i & 7] = v; v = a[i + 3 & 7] * 3n + 1n ^ a[i & 7]; a[i & 3] += 5n; a[i & 1]++; } return a; };
for (var T of [BigInt64Array, BigUint64Array]) {
  run(T.name, (k, v, n) => fill(views(T)[k], v, n), [0, 1, 2, 3, 4].flatMap(k => [[k, 1n, 30], [k, -(3n ** 50n), 30]]));
  run(T.name + ' of others', (a, v) => fill(a, v, 20), odd.map(c => [new T(8), c[0]]).concat([[new T(4), 1n], [new Float64Array(8), 1n], [[1n, 2n, 3n, 4n, 5n, 6n, 7n, 8n], 3n], [new T(0), 2n]]));
  run(T.name + ' beyond', (a, i, v) => { var x = a[i]; a[i] = v; return [x, a[i], a]; }, [[new T(3), 1, 9n], [new T(3), 3, 9n], [new T(3), -1, 9n], [new T(3), 1.5, 9n], [new T(3), '2', 9n], [new T(3), 2, 9]]);
  run(T.name + ' sums', a => { var s = 0n, most = a[0]; for (var i = 0; i < a.length; i++) { s = BigInt.asIntN(64, s + a[i]); if (a[i] > most) most = a[i]; } return [s, most, a[1] / 3n, a[2] >> 5n]; }, [[T.from(edges)], [new T(edges)], [new T(4)]]);
  run(T.name + ' methods', () => { var a = T.from(edges), b = a.slice(2, 9), c = new BigUint64Array(a), d = new BigInt64Array(c.buffer, 8, 6); b.set(d, 1); a.fill(-7n, 1, 3); a.reverse(); a.copyWithin(0, 5, 9); d.set(b.subarray(0, 3)); a.set(new T(new BigInt64Array([-1n, 5n]).buffer), 2);
    return [a, b, c, d, a.at(-1), a.indexOf(0n), a.includes(-7n), b.join('|'), [...d.entries()].join(), a.toSorted(), a.with(1, M), a.map(x => x >> 1n), a.filter(x => x & 1n), new Uint8Array(a.buffer, 8, 16), new DataView(c.buffer).getBigInt64(16), new T(new T(new ArrayBuffer(16)))]; }, [[]]);
}
run('one memory', n => { var a = new BigInt64Array(4), b = new BigUint64Array(a.buffer), f; for (var i = 0; i < n; i++) { a[i & 3] = BigInt(-i); f = b[i & 3]; b[i + 1 & 3] = f + 1n; f = a[i + 1 & 3]; } return [a, b, f]; }, [[1], [50]]);
run('taken away', n => { var a = new BigInt64Array(4), s = 0n; for (var i = 0; i < n; i++) { a[i & 3] = 5n; s += a[i & 3] ?? 100n; if (i === 25) a.buffer.transfer(); } return [s, a.length]; }, [[10], [40]]);

// signed and unsigned ones together
const BOUNDS = [0n, 1n, -1n, 5n, 0x7fffffffffffffffn, 0x8000000000000000n, 0xffffffffffffffffn, -0x8000000000000000n];
function mixed(a, b) {
  a = BigInt.asIntN(64, a); b = BigInt.asUintN(64, b);
  const c = b | 1n;
  return [a < b, a > b, a <= b, a >= b, a === b, a == b, a / c, a % c, b < a, c === a, BigInt.asIntN(64, b / 3n - a), a & b, a | c, a ^ b].join();
}
for (let k = 0; k < 40; k++) for (const a of BOUNDS) for (const b of BOUNDS) { const r = mixed(a, b); if (k % 39 === 0) out.push('mixed ' + a + ' ' + b + ' ' + r); }
// a loop entered with a value its code does not make: the way that made it was not taken while the interpreter counted
for (let at = 1; at < 9; at++) {
  const f = new Function('n', 'at', 'let x = 1n, s = 0n, id = ' + at + '; for (let i = 0; i < n; i++) { if (i === at) x = 5n; s = BigInt.asIntN(64, s * 31n + (x * 0x4000000000000000n >> 60n)); if (x < 4n) x = BigInt.asUintN(2, BigInt(i)); } return s + " " + x;');
  for (let k = 0; k < 40; k++) f(50, -1);
  out.push('entered ' + at + ' ' + f(9000, at * 500));
}
// unsigned ones compared and turned into numbers in loops, where they are longs
run('largest', (a, b, n) => { var x = BigInt.asUintN(64, a), y = BigInt.asUintN(64, b), most = 0n, least = M, k = 0, c = [0, 0, 0, 0, 0, 0]; for (var i = 0; i < n; i++) {
  x = x * 0x5851f42d4c957f2dn + 0x14057b7ef767814fn & M; y = y * 0x2545f4914f6cdd1dn + 1n & M;
  if (x > most) { most = x; k++; } if (x < least) { least = x; k += 100; } if (x >= 1n << 63n) c[0]++; if (x < y) c[1]++; if (x <= y) c[2]++; if (x > y) c[3]++; if (x >= y) c[4]++; if (x === y) c[5]++; if (i % 5 === 4) y = x; }
  return [x, y, most, least, k, c.join()]; }, [[1n, 2n, 60], [M, M, 60], [0n, -1n, 7], [1n << 63n, 1n << 62n, 30]]);
run('nearest', (a, step, n) => { var x = BigInt.asUintN(64, a), r = []; for (var i = 0; i < n; i++) { r.push(Number(x)); x = x + step & M; } return r.join(); },
  [[(1n << 63n) + 1022n, 1n, 6], [(1n << 63n) + 3070n, 1n, 6], [M - 1027n, 1n, 9], [(1n << 62n) + 510n, 1n, 6], [(1n << 63n) - 515n, 1n, 9], [1n, 3n ** 39n, 12]]);
run('nearest in a loop of longs', (a, n) => { var x = BigInt.asUintN(64, a), y = BigInt.asIntN(64, a), r = []; for (var i = 0; i < n; i++) { r.push(Number(x & M), Number(BigInt.asIntN(64, y * 1n))); x = x + 1n & M; y = BigInt.asIntN(64, y + 1n); } return r.join(); },
  [[(1n << 63n) + 1022n, 6], [(1n << 63n) + 3070n, 6], [M - 1027n, 9], [(1n << 62n) + 510n, 6], [(1n << 63n) - 515n, 9], [-3n, 7]]);
run('nearest signed', (a, step, n) => { var x = BigInt.asIntN(64, a), r = []; for (var i = 0; i < n; i++) { r.push(Number(x)); x = BigInt.asIntN(64, x + step); } return r.join(); },
  [[-(1n << 62n) - 510n, -1n, 6], [(1n << 63n) - 515n, 1n, 9], [1n, -(3n ** 39n), 12]]);
// memory that other arrays made, in the form of theirs, and elements moved between the two forms
for (var T of [BigInt64Array, BigUint64Array]) for (var U of [Float64Array, Int32Array, Uint8Array, Uint16Array, Float32Array]) run(T.name + ' over ' + U.name, () => {
  var f = U.from({ length: 32 }, (_, i) => i * 1.5 - 7), a = new T(f.buffer, 8, 2), v = new DataView(f.buffer), r = [a[0], a[1], v.getBigInt64(8, true), v.getBigUint64(16)]; a[1] = 0x0102030405060708n; f[2] = 9; a[0] += 1n;
  var b = new T(6), c = new T(new ArrayBuffer(48)); b.set(a, 3); c.set(b, 0); b.set(c.subarray(3, 5)); c.set(b.subarray(1, 4), 2); return r.concat([a, b, c, f, b.slice(1, 5), c.slice(2), new T(c), new T(a)]); }, [[]]);
out.join('\n');
