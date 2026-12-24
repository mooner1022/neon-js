// BigInts of a long, of some words and of many; the conversions that compiled code calls directly, with all they may be given
var out = []; function log() { out.push(Array.prototype.map.call(arguments, String).join(' ')); }
function attempt(f, a, b) { try { return f(a, b); } catch (e) { return e instanceof Error ? e.name : 'thrown ' + e; } }
function each(f, common, rare) { for (var i = 0; i < 400; i++) f.apply(null, common); log(f.name, rare.map(r => attempt(f, r[0], r[1])).join(), f.apply(null, common)); }
var odd = [[5n], [5], [-0], [2.5], [NaN], [1e30], ['12'], [' 0x1f '], ['x'], [true], [null], [undefined], [Symbol.iterator], [{ valueOf() { log('valueOf'); return 7n; } }], [[3]], [-(1n << 70n)], [1n << 5000n]].map(a => [a[0], a[0]]);
function make(x) { return typeof BigInt(x) === 'bigint' ? String(BigInt(x) + 1n).slice(0, 30) : '?'; }
function unused(x) { BigInt(x); return 1; }
function low(x) { return String(BigInt.asUintN(64, x)); }
function lowSigned(x) { return String(BigInt.asIntN(64, x)); }
function lowUnused(x) { BigInt.asUintN(8, x); return 2; }
function bits(n) { return BigInt.asUintN(n, -3n) + ' ' + BigInt.asIntN(n, 0xffffffffffffffffffn); }
function back(x) { return Number(BigInt.asIntN(16, BigInt(x) * 3n)) + 1; }
function backOf(a, b) { return Number(a * 2n + b * 1n); }
function hash(n) { var h = 0xcbf29ce484222325n; for (var i = 0; i < n; i++) h = BigInt.asUintN(64, (h ^ BigInt(i & 255)) * 0x100000001b3n); return h; }
function fact(n) { var f = 1n; for (var i = 1n; i <= n; i++) f *= i; return f; }
function fib(n) { var a = 0n, b = 1n; while (n-- > 0) [a, b] = [b, a + b]; return a; }
function gcd(a, b) { while (b) [a, b] = [b, a % b]; return a; }
function power(b, e, m) { var r = 1n; for (b %= m; e > 0n; e >>= 1n) { if (e & 1n) r = r * b % m; b = b * b % m; } return r; }
function root(n) { if (n < 2n) return n; var x = n, y = (x + 1n) / 2n; while (y < x) { x = y; y = (x + n / x) / 2n; } return x; }
for (var f of [make, unused, low, lowSigned, lowUnused, back]) { each(f, [f === low || f === lowSigned || f === lowUnused ? 9n : 9], odd); each(f, [77n], odd); }
each(bits, [64], [[0], [1], [2], [63], [65], [4096], [4097].slice(1).concat(300), [-1], ['8'], [1.5], [NaN], [2 ** 53]]);
each(backOf, [3n, 4n], [[1n << 60n, 1n], [3, 4n], [3n, 4], [-(1n << 80n), 5n], [1n << 2000n, 1n], ['3', 1n]]);
for (var r = 0; r < 60; r++) hash(20);
log(hash(100), hash(1000), fact(20n), fact(21n), fact(60n), String(fact(700n)).length, fib(90), fib(100), fib(400), gcd(fact(30n), fib(300)), gcd(1n << 100n, 6n ** 50n));
log(power(3n, 1n << 100n, (1n << 127n) - 1n), power(7n, 560n, 561n), root(10n ** 80n + 12345n), root(2n * 10n ** 60n));
// the edges between the forms
for (var k of [31n, 32n, 62n, 63n, 64n, 95n, 96n, 127n, 128n, 4095n, 4096n, 4097n]) for (var d of [-1n, 0n, 1n]) {
  var x = (1n << k) + d, y = -x, s = v => { var t = v.toString(16); return t.length > 24 ? t.slice(0, 8) + '~' + t.length + '~' + t.slice(-8) : t; };
  log(k, d, [x, y, ~x, ~y, -y, x + 1n, y - 1n, x + y, x - y, x * y, x / 3n, y / 3n, x % 1000n, y % 1000n, y / x, x >> 1n, y >> 1n, y >> k, y >> (k + 5n), x << 1n, x & y, x | y, x ^ y, x & 255n, y & 255n, y | 1n].map(s).join());
  log(Number(x), Number(y), x > Number(x), x == Number(x), y < Number(y), x > y, y < x, x === -y, BigInt.asIntN(Number(k), x) + BigInt.asUintN(Number(k), y) < x, BigInt(String(x)) === x, BigInt('0x' + x.toString(16)) === x, String(y).length, new Map([[x, 1]]).get(-y));
}
for (var z of [2n ** 1024n - 2n ** 970n, 2n ** 1024n - 2n ** 970n - 1n, 2n ** 1024n, 2n ** 5000n, -(2n ** 5000n), (1n << 53n) + 1n, (1n << 54n) + 2n, (1n << 54n) + 6n, (1n << 64n) + (1n << 11n), (1n << 64n) + (1n << 11n) + 1n]) log(Number(z), z > 1e308, z < Infinity, z > -Infinity, z == Number(z));
for (var h of [2147483647n, 2147483648n, -2147483648n, 2147483649n, 1n << 40n, 1n << 90n]) log(h, attempt(() => 1n >> h), attempt(() => -5n >> h), attempt(() => 0n << h), h < 0n ? attempt(() => -9n << h) : attempt(() => 1n << -h));
log(attempt(() => 1n / 0n), attempt(() => 1n % 0n), attempt(() => 2n ** -1n), attempt(() => 1n >>> 0n), attempt(() => 1n + 1), attempt(() => +1n), attempt(() => Math.max(1n)), attempt(() => 5n * null), 0n ** 0n, (-1n) ** 5n, (-1n) ** 4n, 1n + 'a', 2n > '1', '0x10' == 16n, 1n == true, 0n == '', !0n, !5n, typeof -0n, 1n < 1.5, 2n > 1.5, -1n < -0.5, 5n == 5.5, 1n < NaN, 1n >= NaN);
var i64 = new BigInt64Array([1n, -1n, 1n << 63n, (1n << 64n) + 5n]), u64 = new BigUint64Array(i64.buffer); log(i64.join(), u64.join()); u64[0] = -1n; log(i64[0], u64[0], i64.includes(-1n), attempt(() => { i64[0] = 1; }));
log([3n, 1, 2n, -5n, 1n << 70n, 0.5].sort((a, b) => a < b ? -1 : a > b ? 1 : 0).join(), JSON.stringify({ a: 1 }, (k, v) => typeof v === 'number' ? String(BigInt(v)) : v), attempt(() => JSON.stringify(1n)), Object(5n) + 1n, 0b101n + 0o17n + 0xffn + 1_000n, ({ 5n: 'k', 18446744073709551616n: 'l' })['18446744073709551616']);
out.join('\n');
