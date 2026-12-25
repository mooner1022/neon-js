// Global variables in compiled code: `var`s (properties of the global object) and lexical ones, read and written in
// functions, loops and at the top level, while something else changes them, or what they are.
var out = [];
var count = 0, text = 'a', mixed = 1, gone = 5, hidden = 3, frozen = 7, unused;
let total = 0, word = '', any = 0, small = 0;
const step = 3, name = 'n', big = 2 ** 40;
function say(k, v) { out.push(k + ': ' + String(v) + (Object.is(v, -0) ? ' (-0)' : '')); }
function attempt(f) { try { return f(); } catch (e) { return e.constructor.name; } }

function countUp(n) { for (var i = 0; i < n; i++) count++; return count; }
function sum(n) { for (let i = 0; i < n; i++) total += i * step; return total; }
function both(n) { for (let i = 0; i < n; i++) { count += 2; total -= count; } return total + count; }
function halves(n) { for (let i = 0; i < n; i++) { small = small / 2 + 1; count = count + 0.5; } return small + count; }
for (let r = 0; r < 60; r++) { countUp(7); sum(5); both(3); halves(2); }
say('count', count); say('total', total); say('small', small);

// numbers and other values in turn, read back at once and by code that was not compiled for it
function put(v) { mixed = v; any = v; return [typeof mixed, typeof any, mixed === any || v !== v]; }
for (let r = 0; r < 60; r++) put(r);
say('put', [put(1.5), put(-0), put('s'), put(null), put(undefined), put(2n), put(NaN), put(7)].join(' | '));
put(-0); say('zero var', mixed); say('zero let', any);
function add(v) { mixed += v; any += v; return mixed + '/' + any; }
for (let r = 0; r < 60; r++) add(1);
say('add', add(0.5)); say('add string', add('x')); say('add more', add(1));

// the same property through another name
function alias(o, n) { let s = 0; for (let i = 0; i < n; i++) { count = i; o.count = o.count + 1; s += count; } return s; }
for (let r = 0; r < 60; r++) alias(globalThis, 4);
say('alias', alias(globalThis, 9)); say('alias of another', alias({ count: 100 }, 9)); say('after', count);
function aliasKind(o, v) { count = 1; o.count = v; return count; }
for (let r = 0; r < 60; r++) aliasKind(globalThis, r);
say('alias kind', [aliasKind(globalThis, 'str'), aliasKind(globalThis, 4), aliasKind({ count: 0 }, 9), typeof count]);

// a call in the loop that writes what the loop reads
function bump() { count += 10; total += 1; return count; }
function calls(n) { let s = 0; for (let i = 0; i < n; i++) { s += count; if (i % 3 === 0) bump(); s += total; } return s; }
count = 0; total = 0;
for (let r = 0; r < 60; r++) calls(5);
say('calls', calls(8));
const changing = { valueOf() { count = 1000; total = 'changed'; return 1; } };
function converts(o) { count = 1; total = 2; const x = o + 1; return [count, total, x].join(); }
for (let r = 0; r < 60; r++) converts(4);
say('converts', converts(changing)); say('converts after', converts(4)); total = 0;

// what is thrown leaves the variables as they were written
function throwsAt(n) { for (let i = 0; i < 10; i++) { count = i; total = i * 0.5; if (i === n) null.x; } }
for (let r = 0; r < 60; r++) attempt(() => throwsAt(r % 9));
attempt(() => throwsAt(6)); say('thrown', [count, total]);
function catches(n) { let s = 0; for (let i = 0; i < n; i++) { try { count = i + 0.25; if (i & 1) throw i; total = i; } catch (e) { s += e + count + total; } } return s; }
for (let r = 0; r < 60; r++) catches(6);
say('catches', catches(9));

// constants, and writes to them
function constants(n) { let s = 0; for (let i = 0; i < n; i++) s += step * i + big; return s + name; }
for (let r = 0; r < 60; r++) constants(4);
say('constants', constants(6));
function writesConstant() { step = 4; }
for (let r = 0; r < 60; r++) attempt(writesConstant);
say('constant', [attempt(writesConstant), step]);

// not initialized yet
function readsLate() { return late; }
function writesLate(v) { late = v; }
function readsUnused() { late; return 'read'; }
function readsThenWrites(v) { late; late = v; return late; }
for (let r = 0; r < 60; r++) { attempt(readsLate); attempt(() => writesLate(1)); attempt(readsUnused); }
say('late', [attempt(readsLate), attempt(() => writesLate(1)), attempt(readsUnused), attempt(() => readsThenWrites(1)), attempt(() => typeof late)]);
let late = 1;
for (let r = 0; r < 60; r++) { readsLate(); writesLate(r); readsUnused(); readsThenWrites(r); }
say('late then', [attempt(readsLate), readsUnused(), readsThenWrites(5), late]);

// the property goes, comes again, is an accessor's, cannot be written
function readsGone() { return gone; }
function writesGone(v) { gone = v; return gone; }
function strictly(v) { 'use strict'; gone = v; return gone; }
globalThis.gone = 5; for (let r = 0; r < 60; r++) { readsGone(); writesGone(r); strictly(r); }
say('var stays', [delete globalThis.gone, readsGone()]);
globalThis.extra = 1;
function readsExtra() { return extra; }
function writesExtra(v) { extra = v; return extra; }
function strictExtra(v) { 'use strict'; extra = v; return extra; }
for (let r = 0; r < 60; r++) { readsExtra(); writesExtra(r); strictExtra(r); }
delete globalThis.extra;
say('deleted', [attempt(readsExtra), typeof extra, attempt(() => strictExtra(1)), typeof extra, writesExtra(3), extra, strictExtra(4)]);
let got = 0, set = [];
Object.defineProperty(globalThis, 'extra', { get() { got++; return got; }, set(v) { set.push(v); }, configurable: true });
say('accessor', [readsExtra(), writesExtra(9), strictExtra(8), got, set]);
Object.defineProperty(globalThis, 'extra', { value: 42, writable: false, configurable: true });
say('not writable', [readsExtra(), writesExtra(9), attempt(() => strictExtra(8)), extra]);
Object.defineProperty(globalThis, 'extra', { writable: true });
say('writable again', [writesExtra(9), strictExtra(8.5), extra]);

// new globals while a loop runs: the global object's layout changes under it
function grows(n) { let s = 0; for (let i = 0; i < n; i++) { hidden = hidden + 1; if (i === n - 2) globalThis['g' + n] = i; s += hidden; } return s; }
for (let r = 0; r < 60; r++) { hidden = 0; grows(5); }
say('grows', [grows(6), grows(7), grows(6), g6, g7]);

// inlined into another's loop, in generators and in closures
function next() { return ++count; }
function inlined(n) { let s = 0; for (let i = 0; i < n; i++) s += next() + total++; return s; }
count = 0; total = 0; for (let r = 0; r < 60; r++) inlined(6);
say('inlined', [inlined(5), count, total]);
function* steps(n) { for (let i = 0; i < n; i++) { count += 1; yield count; total += count; } }
for (let r = 0; r < 60; r++) for (const v of steps(3)) count += v & 1;
say('generator', [[...steps(4)], count, total]);
const closures = []; for (let k = 0; k < 3; k++) closures.push(() => { count += k; return count; });
for (let r = 0; r < 60; r++) closures[r % 3]();
say('closures', closures.map((f) => f()));

// updates and what they give
function updates() { count = 5; total = 5.5; return [count++, ++count, count--, --count, total++, ++total, count, total].join(); }
for (let r = 0; r < 60; r++) updates();
say('updates', updates());
function wraps() { count = 2147483647; count++; total = -2147483648; total--; return [count, total, count | 0, total | 0].join(); }
for (let r = 0; r < 60; r++) wraps();
say('wraps', wraps());
function strings(n) { word = ''; for (let i = 0; i < n; i++) { word += i; text = word + text.length; } return word + ' ' + text; }
for (let r = 0; r < 60; r++) strings(4);
say('strings', strings(12));
function swaps(n) { for (let i = 0; i < n; i++) { const t = count; count = total; total = t; } return count + ':' + total; }
count = 1; total = 2.5; for (let r = 0; r < 60; r++) swaps(3);
say('swaps', swaps(3));
function exponents(x) { count = x ** 2; total = x ** 2 + (-x) ** 2; return [count, total, (x + 'a').length ** 2].join(); }
for (let r = 0; r < 60; r++) exponents(r / 4);
say('exponents', [exponents(3), exponents(-0), exponents(1.1), exponents(1e200), exponents(5e-324), exponents(NaN), exponents(-Infinity)].join(' '));

// loops at the top level
var acc = 0; for (var i = 0; i < 500; i++) { acc += i % 7; if (i === 300) acc += 0.5; } say('top var', [acc, i]);
let acc1 = 0; for (let j = 0; j < 500; j++) { acc1 += j % 7; if (j === 400) acc1 = -acc1; } say('top let', acc1);
var kinds = 0; for (var i = 0; i < 300; i++) { if (i === 250) kinds = 'k'; kinds += 1; } say('top kinds', kinds.length + kinds.slice(0, 4));
say('unused', unused); say('typeof', [typeof count, typeof total, typeof unknown, typeof step]);
if (typeof print === 'function') print(out.join('\n'));
else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
