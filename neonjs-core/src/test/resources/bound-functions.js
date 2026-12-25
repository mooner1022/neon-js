// Calls of bound functions in compiled code: the target's body in place, with what it is bound to.
var out = [];
function say(k, v) { out.push(k + ': ' + String(v)); }
function attempt(f) { try { return f(); } catch (e) { return e.constructor.name + ' ' + e.message; } }
function add(a, b) { return a + b; }
function list() { return arguments.length + ':' + Array.prototype.join.call(arguments); }
function loose() { return typeof this + ' ' + (this === globalThis ? 'global' : String(this && this.k)); }
function strict() { 'use strict'; return typeof this + ' ' + String(this && this.k); }
class C {
  constructor(k) { this.k = k; this.m = this.m.bind(this); }
  m(x) { return this.k + x; }
  twice(x) { return this.m(x) + this.m(x + 1); }
}
function calls(f, n) { let s = 0; for (let i = 0; i < n; i++) s += f(i); return s; }

const one = add.bind(null, 1), both = add.bind(null, 20, 3), none = add.bind(null);
function fixed(n) { let s = 0; for (let i = 0; i < n; i++) s += one(i); return s; }
for (let r = 0; r < 60; r++) fixed(5);
say('one', [fixed(6), calls(one, 6)]);
function local(k, n) { const f = add.bind(null, k); let s = 0; for (let i = 0; i < n; i++) s += f(i); return s; }
for (let r = 0; r < 60; r++) local(r, 4);
say('local', [local(2, 5), local(0.5, 5), local('a', 3), local(undefined, 3)]);
function arities() { return [one(5), both(), both(1, 2, 3), none(1, 2), none(4), one(5, 6)].join(); }
for (let r = 0; r < 60; r++) arities();
say('arities', arities());

// one place that gets others in turn: bound to other counts, not bound, of another target, builtins
const others = [one, both, none, add, Math.max.bind(null, 3), (x) => x * 2, list.bind(null, 'a', 'b'), one.bind(null, 9), new Proxy(one, {}), add.bind.bind(add)];
function gets(f, x) { return f(x); }
for (let r = 0; r < 60; r++) gets(one, r);
say('others', others.map((f) => { const v = gets(f, 7); return typeof v === 'function' ? 'function' : v; }));
for (let r = 0; r < 200; r++) gets(others[r % 9], r);
say('others again', others.slice(0, 9).map((f) => gets(f, 7)));
say('no function', attempt(() => gets(5, 1)));

// what `this` is
const o = { k: 5, loose, strict };
const bounds = [loose.bind(o), strict.bind(o), loose.bind(null), strict.bind(null), loose.bind(7), strict.bind(7), (() => typeof this).bind(o)];
function thises(k) { return bounds[k]() + '/' + bounds[k].call({ k: 'no' }); }
function thisLoose() { return bounds[0](); } function thisStrict() { return bounds[1](); }
function thisNull() { return bounds[2]() + bounds[3](); } function thisSeven() { return bounds[4]() + bounds[5](); }
for (let r = 0; r < 60; r++) { thisLoose(); thisStrict(); thisNull(); thisSeven(); thises(r % 7); }
say('this', [thisLoose(), thisStrict(), thisNull(), thisSeven()].join(' | '));
say('this all', bounds.map((_, k) => thises(k)).join(' | '));

// methods bound in a constructor, callbacks, methods of an object
const c = new C(3), d = new C('s');
function methods(c, n) { let s = 0; for (let i = 0; i < n; i++) { s += c.m(i); s += c.twice(i); } return s; }
for (let r = 0; r < 60; r++) methods(c, 4);
say('methods', [methods(c, 5), methods(d, 2), methods({ m: c.m, twice: C.prototype.twice }, 3)]);
const nums = [1, 2, 3, 4, 5];
function callbacks(a, c) { let s = 0; a.forEach(function (x) { s += this.k + x; }.bind(c)); return s + '/' + a.map(c.m) + '/' + a.filter(add.bind(null, -2)) + '/' + a.reduce(add.bind(null)); }
for (let r = 0; r < 60; r++) callbacks(nums, c);
say('callbacks', callbacks(nums, c)); say('callbacks of others', [callbacks(nums, d), callbacks([1.5, 'x'], c), attempt(() => callbacks([], c))].join(' '));
function sorts(a, by) { return a.slice().sort(by).join(); }
const by = function (sign, a, b) { return sign * (a - b); };
for (let r = 0; r < 60; r++) sorts([3, 1, 2, r], by.bind(null, 1));
say('sorts', [sorts([3, 1, 2], by.bind(null, 1)), sorts([3, 1, 2], by.bind(null, -1)), sorts([3, 1, 2], by.bind(null)), sorts(['b', 'a'], undefined)].join(' '));

// `arguments`, rest and default parameters, spread calls
const bl = list.bind(null, 1, 2), rest = ((a, ...r) => a + '|' + r).bind(null, 'x'), dflt = ((a, b = a + 1) => a + ',' + b).bind(null, 4);
function lists(x) { return bl(x) + ' ' + bl() + ' ' + rest(x, x) + ' ' + rest() + ' ' + dflt() + ' ' + dflt(x) + ' ' + bl(...nums); }
for (let r = 0; r < 60; r++) lists(r);
say('lists', lists(8));

// thrown in the target, caught in it and around the call; the state left behind
function throwsAt(k, x) { if (x === k) throw new RangeError('at ' + x); return x; }
const t3 = throwsAt.bind(null, 3);
function catches(n) { let s = 0; for (let i = 0; i < n; i++) { try { s += t3(i); } catch (e) { s += 100; } } return s; }
for (let r = 0; r < 60; r++) catches(r % 6);
say('catches', [catches(6), attempt(() => calls(t3, 5))]);
function trace(k) { return new Error('t').stack.split('\n').slice(1, 4).map((l) => l.trim().split(' ')[1]).join(); }
const bt = trace.bind(null, 1);
function traces() { const s = bt(); return s; }
for (let r = 0; r < 60; r++) traces();
say('trace', traces());

// tail calls, recursion, bound functions of bound functions
function tail(x) { 'use strict'; return one(x); }
for (let r = 0; r < 60; r++) tail(r);
say('tail', tail(4));
const down = function (step, n) { return n <= 0 ? n : down1(n - step); }, down1 = down.bind(null, 1);
for (let r = 0; r < 60; r++) down1(20);
say('recursion', [down1(50), attempt(() => { const f = function () { return g() + 1; }, g = f.bind(null); return g(); }).slice(0, 10)]);
let deep = add.bind(null, 1); for (let k = 0; k < 5; k++) deep = deep.bind({ k });
function deeper(n) { let s = 0; for (let i = 0; i < n; i++) s += deep(i); return s; }
for (let r = 0; r < 60; r++) deeper(4);
say('deep', deeper(5));

// what cannot be called so; builtins; generators and async functions; constructions
const bc = C.bind(null, 4), gen = function* (a, b) { yield a; yield b + this.k; }.bind({ k: 1 }, 'g');
function classes() { return attempt(() => bc()); }
function makes() { const x = new bc(); return x.k + ' ' + (x instanceof C) + ' ' + (x instanceof bc); }
function gens(x) { return [...gen(x)].join(); }
const has = Object.prototype.hasOwnProperty.call.bind(Object.prototype.hasOwnProperty), char = String.prototype.charCodeAt.bind('abc'), push = [].push.bind(nums);
function builtins(k) { return [has(o, 'k'), has(o, 'z'), char(k), char(9)].join(); }
for (let r = 0; r < 60; r++) { classes(); makes(); gens(r); builtins(r % 3); }
say('classes', classes()); say('makes', makes()); say('gens', gens(2)); say('builtins', builtins(1)); say('push', [push(6), nums.length]);
say('names', [one.name, one.length, both.length, deep.name, typeof one.prototype]);
if (typeof print === 'function') print(out.join('\n'));
else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
