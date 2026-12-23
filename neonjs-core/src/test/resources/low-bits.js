// 32-bit arithmetic made on ints that wrap around (IrBuilder.lowBits), whose operands turn out to be past 2^53
var out = [], k = 3;
function captured(b) { let t = 0; for (let i = 0; i < 6; i++) { t += 1 | (k - b--); b *= b; } const f = () => b; return t; }
function local(b) { let t = 0; for (let i = 0; i < 6; i++) { t += 1 | (k - b--); b *= b; } return t; }
function sums(o, n) { let h = 0; for (let i = 0; i < n; i++) { h ^= (o.a + i) | 0; h ^= (o.a - k) ^ i; o.a = o.a * o.b + 1; } return h; }
function product(o, n) { let h = 0; for (let i = 0; i < n; i++) { h = (h + o.a * 3) | 0; o.a = o.a * o.b; } return h; }
function run(f, args) { try { return f(...args); } catch (e) { return e.name; } }
for (var r = 0; r < 60; r++) { captured(r & 1); local(r & 1); sums({ a: r, b: 1 }, 5); product({ a: r, b: 1 }, 5); }
for (var x of [0, 1, 5, 17, 1e4, 123456789, -7, 2.5, 2 ** 31, 2 ** 53 + 2, NaN, Infinity, '12', null, undefined, { valueOf() { return 41; } }, 5n]) {
  out.push('captured ' + run(captured, [x]) + ' ' + run(local, [x]));
  for (var b of [1, 3, 1e5, -2, 0.5]) out.push('sums ' + run(sums, [{ a: x, b: b }, 9]) + ' ' + run(product, [{ a: x, b: b }, 9]));
}
for (var r = 0; r < 40; r++) out.push([captured(r), local(r), sums({ a: r, b: r }, 12), product({ a: r, b: r }, 12)].join());
if (typeof print === 'function') print(out.join('\n')); else if (typeof console === 'object') console.log(out.join('\n'));
out.join('\n');
