// Builtins the optimizing tier calls as static methods (builtins.Direct): each one in functions of its own, warm on the
// values it is made for, then on every kind of value there is, the same results and errors as from the builtin.
var out = [], log = '';
function show(v) { return typeof v === 'string' ? JSON.stringify(v) : typeof v === 'object' && v !== null ? 'object:' + String(v) : Object.is(v, -0) ? '-0' : typeof v === 'bigint' ? v + 'n' : String(v); }
function ob(k, v) { return { valueOf: function () { log += 'v' + k; return v; }, toString: function () { log += 's' + k; return 'S' + v; } }; }
var strings = ['', 'a', 'abc', 'Hello, World', '  \t trim me \u00a0\n', 'aXbXc', '12', '-7', '0x1F', '1e3', '3.75px', '\u00df\u0130i\u0307', '\ud83d\ude00z', 'z\ud83d', 'abcabcabc', '\ufeffx\u3000', 'Infinity', '00012', '99999999999999999999', '.5', '$&$1', 'ZEBRA', 'zebra', '0'];
var numbers = [0, 1, 2, 3, 5, -1, -2, -100, 100, 0.5, -0.5, 2.9, -2.9, 1e10, -1e10, 4294967297, 2147483648, -2147483649, 1e21, 1.5e300, 1e-7, 9007199254740993, -0, NaN, Infinity, -Infinity, 65, 0x1F600, 36, 37];
var odd = [undefined, null, true, false, 10n, Symbol('q'), [], [1], ['ab'], {}, /b/, function () {}, new String('abc'), new Number(3), ob(1, 2), ob(2, 'b')];
function run(name, params, body, usual, tables) {
  var f = new Function(params, 'return ' + body), hash = 0, lines = [];
  for (var i = 0; i < 40; i++) for (var u = 0; u < usual.length; u++) f.apply(null, usual[u]);
  function one(args) { var r; log = ''; try { r = show(f.apply(null, args)); } catch (e) { r = e.name + ': ' + e.message; } r += log; for (var i = 0; i < r.length; i++) hash = (hash * 31 + r.charCodeAt(i)) | 0; if (lines.length < 6) lines.push(r); }
  // (each combination twice: with the code made for the usual values, and with the one made after)
  function all(args, k) { if (k === tables.length) return one(args); for (var i = 0; i < tables[k].length; i++) all(args.concat([tables[k][i]]), k + 1); }
  all([], 0); usual.forEach(one); all([], 0);
  out.push(name + ' ' + body + ' | ' + hash + ' ' + lines.join(' '));
}
var S1 = [['abc'], ['Hello'], ['  x ']], SN = [['Hello, World', 3], ['abcabc', 1], ['abc', 0]], SS = [['Hello', 'l'], ['abcabc', 'ca'], ['abc', 'abc']], SNN = [['Hello, World', 3, 7], ['abcabc', 1, 2]], SSN = [['Hello, World', 'o', 5], ['abcabc', 'ab', 0]];
var few = [undefined, null, true, 'b', 5n, ob(3, 1), Symbol('w'), NaN];
var N1 = [[3], [0.5], [-7]];
['slice', 'substring', 'substr'].forEach(function (m) {
  run(m, 's,a', 's.' + m + '(a)', SN, [strings, numbers]); run(m, 's,a', 's.' + m + '(a)', SN, [strings.slice(0, 5).concat(odd), few]);
  run(m, 's,a,b', 's.' + m + '(a,b)', SNN, [strings.slice(2, 6), numbers, numbers]); run(m, 's,a,b', 's.' + m + '(a,b)', SNN, [['abcdef'].concat(odd), few, few]); run(m, 's', 's.' + m + '()', S1, [strings]);
});
['indexOf', 'lastIndexOf', 'includes', 'startsWith', 'endsWith'].forEach(function (m) {
  run(m, 's,a', 's.' + m + '(a)', SS, [strings, strings]); run(m, 's,a', 's.' + m + '(a)', SS, [['abc', 'undefined', 'x1y'].concat(odd), odd.concat([1])]);
  run(m, 's,a,b', 's.' + m + '(a,b)', SSN, [strings, ['', 'b', 'abc', 'X'], numbers]); run(m, 's,a,b', 's.' + m + '(a,b)', SSN, [['abcabc'], ['b', 'c', /b/, 3], few]);
});
['codePointAt', 'at', 'repeat', 'padStart', 'padEnd', 'charAt', 'charCodeAt'].forEach(function (m) {
  var fine = m === 'repeat' || m[0] === 'p' ? numbers.filter(function (n) { return !(n > 1000 && n < 1e10); }) : numbers;
  run(m, 's,a', 's.' + m + '(a)', SN, [strings, fine]); run(m, 's,a', 's.' + m + '(a)', SN, [strings.slice(0, 5).concat(odd), few]);
});
['padStart', 'padEnd'].forEach(function (m) { run(m, 's,a,b', 's.' + m + '(a,b)', [['ab', 9, 'xyz'], ['q', 3, '0']], [['', 'ab', 'abcdefgh'], [0, 2, 3, 7, 8, 9, 20.7, -1, NaN, 300], ['', '0', 'xyz', '\ud83d\ude00']]); run(m, 's,a,b', 's.' + m + '(a,b)', [['ab', 9, 'xyz']], [['ab'].concat(odd), few, few]); });
['trim', 'trimStart', 'trimEnd', 'toUpperCase', 'toLowerCase', 'toString', 'valueOf'].forEach(function (m) { run(m, 's', 's.' + m + '()', S1, [strings.concat(['x'.repeat(5000) + ' ', ' '.repeat(70) + '\u00df'.repeat(1500)])]); run(m, 's', 's.' + m + '()', S1, [odd]); });
run('replace', 's,a,b', 's.replace(a,b)', [['aXb', 'X', '-'], ['abc', 'q', 'w']], [strings, ['', 'X', 'abc', 'b', '$'], ['', '-', '$&', '[$`]', "$$'", 'long one']]); run('replace', 's,a,b', 's.replace(a,b)', [['aXb', 'X', '-']], [['abc', 'undefined'], odd, [undefined, 'r', 5, function (m) { return '<' + m + '>'; }]]);
run('localeCompare', 's,a', 's.localeCompare(a)', SS, [['', 'a', 'A', 'b', 'B', 'ab', 'aB', 'Ab', 'abc', 'a1', '1', '10', '2', 'Zebra', 'zebra'], ['', 'a', 'A', 'b', 'B', 'ab', 'aB', 'Ab', 'abc', 'a1', '1', '10', '2', 'Zebra', 'zebra']]);
run('fromCharCode', 'a', 'String.fromCharCode(a)', [[65], [98]], [numbers.concat(strings, odd)]);
run('parseInt', 'a', 'parseInt(a)', [['12'], ['345']], [strings.concat(numbers, odd, ['123456789', '1234567890', ' 42', '4 2', '0b1', '-0', '+5', '-', '0x', 'a'])]); run('parseInt', 'a', 'parseInt(a*1)', N1, [numbers.concat([1e-6, 9.99e-7, -1e-6, -1e-7, 123456.789, 1e20, 123456789012345680000])]);
run('parseInt', 'a,b', 'parseInt(a,b)', [['12', 10], ['ff', 16]], [strings.concat(['zz', '101', '-0xf', '777']), numbers.concat([10, 16, 8, 2])]); run('parseInt', 'a,b', 'parseInt(a,b)', [['12', 10]], [['12', 12, null], odd]);
run('parseFloat', 'a', 'parseFloat(a)', [['1.5'], ['27']], [strings.concat(numbers, odd, ['-.5e1x', '1.e2', '-Infinityx', '1e400', '+7'])]);
['isNaN', 'isFinite', 'Number.isNaN', 'Number.isFinite', 'Number.isInteger', 'Number.isSafeInteger', 'Number', 'String', 'Math.sign', 'Math.log10', 'Math.fround', 'Math.clz32', 'Math.sqrt', 'Math.trunc', 'Math.round'].forEach(function (m) { run(m, 'a', m + '(a)', N1, [numbers.concat(strings, odd)]); if (m === 'Number' || m === 'String') run(m, 'a', m + '(a)', [['5'], ['x']], [strings.concat(numbers, odd)]); });
// (the JDK's and node's last digit may differ)
['cbrt', 'log2', 'log1p', 'expm1', 'sinh', 'cosh', 'tanh', 'asin', 'acos'].forEach(function (m) { run(m, 'a', 'Math.' + m + '(a).toPrecision(9)', N1, [[0, -0, 0.5, -0.5, 1, 2, NaN, Infinity, -Infinity, 1e-9, '0.25', null, undefined, ob(4, 0.5)]]); });
run('toFixed', 'a,b', 'a.toFixed(b)', [[1.25, 1], [3, 2]], [numbers.concat([1.005, 123.456, 1e20, 0.000001]), [0, 1, 2, 7, 20, 100, 101, -1, NaN, 1.9, Infinity]]); run('toFixed', 'a,b', 'a.toFixed(b)', [[1.25, 1]], [[1.5, '1.5', new Number(2.5), null], few]); run('toFixed', 'a', 'a.toFixed()', N1, [numbers]);
run('hypot', 'a,b', 'Math.hypot(a,b)', [[3, 4], [1, 1]], [numbers, numbers]);
['Math.max', 'Math.min'].forEach(function (m) { run(m, 'a,b,c', m + '(a,b,c)', [[1, 2, 3], [3.5, 1, 2]], [[0, -0, 5, NaN, -3, Infinity], [0, -0, 4, NaN, 7.5], [0, -0, 6, NaN, -Infinity]]); run(m, 'a,b,c,d', m + '(a,b,c,d)', [[1, 2, 3, 4]], [[1, -0, 'x'].concat(odd), [2, ob(5, 7)], [ob(6, 3), 0], [ob(7, 9), 1n, 9]]); run(m, 'a', m + '(a)', N1, [numbers]); run(m, 'a', m + '()', N1, [[1]]); });
// a function put in the builtin's place while the code runs, `this` of another kind at the same call, a call with spare arguments
function swapped(n) { var s = '', real = String.prototype.slice, nan = isNaN; for (var i = 0; i < n; i++) { if (i === 20) String.prototype.slice = function (a) { return '[' + typeof this + a + ']'; }; if (i === 25) isNaN = function (v) { return 'fake'; }; s += 'abcdef'.slice(i % 4) + isNaN(i) + ','; } String.prototype.slice = real; isNaN = nan; return s; }
swapped(5); swapped(5); out.push(swapped(30)); out.push(swapped(30));
var arr = [1, 2, 3, 4]; function either(o) { return o.slice(1) + '/' + o.indexOf(2) + '/' + o.includes('2'); } for (var i = 0; i < 40; i++) either('1234'); out.push(either(arr) + either('1234') + either(arr));
function spare(s, x) { return s.slice(1, 2, x) + s.trim(x) + parseInt('7', 10, x) + Math.sign(-2, x); } for (var i = 0; i < 40; i++) spare('abc', i); out.push(spare('abc', ob(8, 1)));
function sum(n) { var h = 0; for (var i = 0; i < n; i++) { var s = 'k' + i; h = (h * 31 + s.indexOf('1') + s.codePointAt(s.length - 1) + (s.startsWith('k1') ? 1 : 0) + s.slice(1, 3).length + Math.max(i, 5, h % 7) + parseInt(s.slice(1)) + (Number.isInteger(i / 2) ? 3 : 4) + Number(s.substring(1))) | 0; } return h; }
out.push(sum(10) + ' ' + sum(3000) + ' ' + sum(20000));
if (typeof print === 'function') print(out.join('\n')); else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
