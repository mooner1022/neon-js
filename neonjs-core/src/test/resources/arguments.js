// `arguments` where a function only reads its length and elements, spreads it or passes it to `apply`: no object is made,
// and nothing tells.
var out = [];
function log(name, v) { out.push(name + ': ' + (typeof v === 'string' ? v : JSON.stringify(v))); }
function hot(f, n) { var r; for (var i = 0; i < (n || 300); i++) r = f(i); return r; }
function err(f) { try { return f(); } catch (e) { return e.name; } }

function count() { return arguments.length; }
function sum() { var s = 0; for (var i = 0; i < arguments.length; i++) s += arguments[i]; return s; }
function join() { var s = ''; for (var i = 0; i < arguments.length; i++) s += typeof arguments[i] + arguments[i] + ' '; return s; }
function at(k) { return arguments[k]; }
function opt(a) { return a + (arguments[1] === undefined ? 100 : arguments[1]); }
function strictAt(k) { 'use strict'; return arguments[k]; }
function list(a) { return a + '|' + arguments[0] + '|' + arguments.length; }

log('count', hot(function (i) { return count() * 100 + count(i, 2) * 10 + count.apply(null, [1, 2, 3]); }));
log('sum', hot(function (i) { return sum(i, 1, 2) + sum() + sum(5); }));
log('join', hot(function (i) { return join(i, 'a', null, undefined, true) + join(); }));
log('at', hot(function (i) { return [at(0), at(1, 'x'), at(5), at(-1), at(1.5), at('1', 'y'), at('01'), at(NaN)].map(String).join(); }));
log('at length', hot(function (i) { return at('length', 1, 2) + ' ' + strictAt('length'); }));
log('at callee', hot(function (i) { return (at('callee') === at) + ' ' + err(function () { return strictAt('callee'); }); }));
log('at others', hot(function (i) { return typeof at('toString') + typeof at(Symbol.iterator) + at('nothing') + typeof at('hasOwnProperty'); }));
log('at key', (function () { var n = 0, k = { toString: function () { n++; return '1'; } }; var r = hot(function () { return at(k, 'keyed'); }); return r + ' ' + n; })());
log('opt', hot(function (i) { return opt(i) + opt(i, 1); }));
log('list', hot(function (i) { return list(i, 2) + list(); }));
log('prototype', (function () {
    hot(function (i) { return at(3); });
    Object.prototype[3] = 'proto'; Object.defineProperty(Object.prototype, 4, { get: function () { return this.length; }, configurable: true });
    try { return [at(3), at(4), strictAt(3), strictAt(4, 1, 2), at(3, 0, 0, 'own')]; } finally { delete Object.prototype[3]; delete Object.prototype[4]; }
})());

// what makes the object still: all of these are as they were
log('assigned', hot(function (i) { function f(a) { a = 9; return arguments[0]; } return f(i); }));
log('assigned strict', hot(function (i) { function f(a) { 'use strict'; a = 9; return arguments[0]; } return f(i); }));
log('assigned default', hot(function (i) { function f(a, b = 1) { a = 9; return arguments[0]; } return f(i); }));
log('updated', hot(function (i) { function f(a) { a++; return arguments[0]; } return f(i); }));
log('pattern', hot(function (i) { function f(a) { [a] = [7]; return arguments[0]; } return f(i); }));
log('for in', hot(function (i) { function f(a) { for (a in { k: 1 }); return arguments[0]; } return f(i); }));
log('var', hot(function (i) { function f(a) { var a = 6; return arguments[0]; } return f(i); }));
log('var only', hot(function (i) { function f(a) { var a; return arguments[0]; } return f(i); }));
log('inner', hot(function (i) { function f(a) { function g() { a = 5; } g(); return arguments[0]; } return f(i); }));
log('function', hot(function (i) { function f(a) { function a() { } return typeof arguments[0]; } return f(i); }));
log('function mapped', hot(function (i) {
    function f(a, b) { function b() { } var x = arguments; b = 'b'; x[0] = 'a'; return a + typeof b + x[1] + x.length; }
    function g(a) { function a() { } var x = arguments; return typeof x[0] + x.length; }
    return f(i, 1) + f(i) + g(i) + g();
}));
log('twice', hot(function (i) { var f = Function('a', 'a', 'return a + arguments[0] + arguments[1]'); return f(i, 1); }, 40));
log('written', hot(function (i) { function f(a) { arguments[0] = 4; return a; } return f(i); }));
log('deleted', hot(function (i) { function f(a) { delete arguments[0]; return arguments[0] + ' ' + arguments.length + a; } return f(i); }));
log('called', hot(function (i) { function f() { return arguments[0](); } return f(function () { return this.length; }, 1); }));
log('tagged', hot(function (i) { function f() { return arguments[0]`t`; } return f(function (s) { return this.length + s[0]; }, 1); }));
log('length written', hot(function (i) { function f() { arguments.length = 1; return arguments.length; } return f(1, 2, 3); }));
log('escapes', hot(function (i) { function f() { return arguments; } var a = f(i, 2); return Object.prototype.toString.call(a) + a.length + a[1]; }));
log('arrow', hot(function (i) { function f() { return (() => arguments[0] + arguments.length)(); } return f(i, 2); }));
log('arrow apply', hot(function (i) { function f() { return (() => sum.apply(null, arguments))(); } return f(i, 2); }));
log('eval', hot(function (i) { function f() { return eval('arguments[0]') + arguments.length; } return f(i, 2); }, 40));
log('reassigned', hot(function (i) { function f() { arguments = [1, 2, 3, 4]; return arguments.length; } return f(i); }));
log('declared', hot(function (i) { function f() { var arguments; return arguments.length; } return f(i, 1); }));
log('named', hot(function (i) { function f(arguments) { return arguments.length; } return f('four'); }));
log('optional', hot(function (i) { function f() { return arguments?.length + arguments?.[0] + arguments[0]?.length; } return f('ab'); }));
log('typeof', hot(function (i) { function f() { return typeof arguments + typeof arguments[0] + typeof arguments.length; } return f(1); }));
log('generator', hot(function (i) { function* f() { yield arguments.length; yield arguments[1]; } return [...f(1, i)]; }));
log('default', hot(function (i) { function f(a, b = arguments.length, c = arguments[0]) { return [a, b, c]; } return f(i); }));

// passed on
function show() { return typeof this + ' ' + Array.prototype.slice.call(arguments).join(); }
function wrap() { return show.apply(this, arguments); }
function wrapNamed(a) { return a + show.apply(null, arguments); }
function strictWrap(a) { 'use strict'; a = 'z'; return show.apply('s', arguments); }
function maxOf() { return Math.max.apply(null, arguments); }
function spread() { return show(...arguments); }
function spreadMix(a) { return show(0, ...arguments, 'end', ...arguments); }
function spreadArray() { return [...arguments, arguments.length]; }
log('wrap', hot(function (i) { return wrap(i, 'b') + wrap() + wrap.call(5, 1); }));
log('wrap named', hot(function (i) { return wrapNamed(i, 'b'); }));
log('wrap strict', hot(function (i) { return strictWrap(i, 'b'); }));
log('max', hot(function (i) { return maxOf(i, 7, 3); }));
log('spread', hot(function (i) { return spread(i, 'b') + spread(); }));
log('spread mix', hot(function (i) { return spreadMix(i, 'b'); }));
log('spread array', hot(function (i) { return spreadArray(i, 'b'); }));
log('many', (function () { var a = []; for (var i = 0; i < 40; i++) a.push(i); return hot(function () { return wrap.apply(null, a) + spread(...a) + sum(...a); }); })());
log('lengths', hot(function (i) { return i % 3 === 0 ? wrap(i) : i % 3 === 1 ? wrap(i, 1) : wrap(i, 1, 2, 3); }));
log('own apply', (function () {
    var seen = [], own = function () { }; own.apply = function (t, a) { a[0] = 'changed'; a.length = 1; seen.push(Object.prototype.toString.call(a)); return a; };
    function f(g) { return g.apply(null, arguments); }
    function h() { return arguments[1].apply(null, arguments); }
    function k() { var g = arguments[1], r = g.apply(null, arguments); return [arguments[0], arguments.length, r === g.apply(null, arguments)]; }
    hot(function (i) { return [f(show, 1), h(2, show), k(3, show)]; });
    return [Array.prototype.slice.call(f(own)), Array.prototype.slice.call(h(1, own)), k(1, own), k(1, show), seen[0]];
})());
log('not a function', hot(function (i) { function f() { return arguments[0].apply(null, arguments); } return [err(function () { return f({}); }), err(function () { return f({ apply: Function.prototype.apply }); }), err(function () { return f(null); })]; }));
log('iteration', (function () {
    hot(function (i) { return spread(1, 2); });
    var p = Object.getPrototypeOf([][Symbol.iterator]()), was = p.next;
    p.next = function () { var r = was.call(this); if (!r.done) r.value = r.value * 2; return r; };
    try { return spread(1, 2); } finally { p.next = was; }
})() + spread(1, 2));

// constructors and classes
function Base() { this.init.apply(this, arguments); }
Base.prototype.init = function (x, y) { this.x = x; this.y = y; this.n = arguments.length; };
function Derived() { Base.apply(this, arguments); this.d = arguments.length; }
Derived.prototype = Object.create(Base.prototype);
class A { constructor(a, b) { this.a = a; this.b = b; this.n = arguments.length; } }
class B extends A { constructor() { super(...arguments); this.c = arguments.length; } }
class C extends A { constructor(...r) { super(...r); this.r = r.length; } get first() { return this.of(1, 2); } of() { return arguments[0] + arguments.length; } }
log('constructors', hot(function (i) { return [new Base(i, 2), new Derived(i, 3, 4), new A(i), new B(i, 5), new C(i, 6), new C(1).first]; }));
log('trace', (function () { function inner() { throw new Error('x'); } function outer() { return inner.apply(null, arguments); } return hot(function (i) { try { outer(i); } catch (e) { return e.stack.split('\n').slice(1, 3).map(function (l) { return /at (\w+)/.exec(l)[1]; }).join(); } }); })());
log('recursive', (function () { function f(n) { return n === 0 ? arguments.length : arguments[0] + f(n - 1, n, n); } return hot(function (i) { return f(i % 10, 1); }); })());
log('pooled', (function () { var kept = []; function keep() { kept.push(async function (a) { await 0; return a; }.apply(null, arguments)); return arguments.length; } hot(function (i) { return keep(i, i); }); return kept.length; })());
// constructions with arguments spread
function Point(x, y) { this.x = x; this.y = y; this.n = arguments.length; }
class Named { constructor(...a) { this.a = a; this.t = new.target.name; } }
class Sub extends Named { }
class Sub2 extends Named { constructor(...a) { super(0, ...a, 'z'); this.own = a.length; } }
class Sub3 extends Sub2 { f = this.a.length; constructor(a, b) { super(...arguments, b); } }
class Ret extends Named { constructor(o, ...r) { super(...r); if (o) return o; } }
class Early extends Named { constructor(...a) { try { this.x = 1; } catch (e) { super(...a); this.early = e.name; return; } } }
class Arr extends Array { constructor(...a) { super(...a); } }
function make(C, list) { return new C(...list); }
function makeMore(C, list, k) { return new C(k, ...list, k); }
log('new spread', hot(function (i) { return [make(Point, [i, 2]), makeMore(Point, [i], 1), new Point(...[i], ...[3, 4])]; }));
log('new spread lengths', hot(function (i) { return make(Point, [i, 1, 2].slice(0, i % 4)); }));
log('new spread classes', hot(function (i) { return [make(Named, [i]), make(Sub, [i, 2]), make(Sub2, [i]), make(Sub3, [i, 'b']), make(Ret, [null, i]), make(Ret, [{ o: i }, 1]), make(Early, [i])]; }));
log('new spread sub', hot(function (i) { return [new Sub(...[i, 2]), new Sub2(...[i]), new Sub3(i, 'b'), new Ret(null, i), new Ret({ o: i }, 1), new Early(i)]; }));
log('new spread arrays', hot(function (i) { var a = make(Arr, [i, 2, 3]); return [a.length, a[0], a instanceof Arr, make(Array, [3]).length, make(Map, [[[1, i]]]).get(1), make(Date, [i]).getTime()]; }));
log('new spread not', hot(function (i) { return [err(function () { return make({}, [i]); }), err(function () { return make(show.bind, [i]); }), err(function () { return make(Point, i); }), err(function () { return make(Named, { length: 1 }); })]; }));
log('new spread throws', (function () {
    class T { constructor(a) { if (a > 290) throw new RangeError('big'); this.a = a; } } class U extends T { constructor(...a) { super(...a); this.b = 1; } }
    var n = 0, t = 0; for (var i = 0; i < 300; i++) try { n += make(U, [i]).b; } catch (e) { t += e.message.length; } return [n, t];
})());
log('spread this', hot(function (i) { class K extends Named { constructor(...a) { super(...a); this.g = () => this.a.length + a.length; } } return make(K, [i, 2]).g(); }));
log('super twice', hot(function (i) { class K extends Named { constructor(...a) { super(...a); super(...a); } } return err(function () { return make(K, [i]); }); }, 60));

// tests decided by what a call passes
function first(a, b) { return a === undefined ? 'none' : b === undefined ? 'one' : 'two'; }
function loose(a) { return a == null ? 'nullish' : a != undefined ? 'value' : 'never'; }
function nul(a) { return (a === null ? 'null' : 'no') + (a !== null ? 'no' : 'null'); }
function not(a) { return !a ? 'falsy' : !!a ? 'truthy' : 'never'; }
function many() { return arguments.length > 2 ? 'many' : arguments.length === 2 ? 'two' : arguments.length <= 0 ? 'none' : arguments.length != 1 ? 'never' : 'one'; }
function nan(a) { return [a < 1, a > 1, a <= 1, a >= 1, a === a, a !== a, a == 0].map(function (b) { return b ? 1 : 0; }).join(''); }
function cmp(a, b) { return (a < b ? 1 : 0) + (a > b ? 2 : 0) + (a <= b ? 4 : 0) + (a >= b ? 8 : 0) + (a === b ? 16 : 0) + (a !== b ? 32 : 0) + (a == b ? 64 : 0) + (a != b ? 128 : 0); }
log('decided', hot(function (i) { return [first(), first(i), first(i, i), first(null, 0), first(undefined, 1), loose(), loose(null), loose(i), loose(0), loose(''), nul(null), nul(), nul(i), nul(0)]; }));
log('decided not', hot(function (i) { return [not(), not(null), not(0), not(NaN), not(''), not('a'), not(1), not({}), not([]), not(true), not(false), not(-0), not(1n)]; }));
log('decided many', hot(function (i) { return [many(), many(i), many(i, i), many(i, i, i)]; }));
log('decided numbers', hot(function (i) { return [nan(NaN), nan(0), nan(-0), nan(1), nan(2), nan(), nan(null), nan('1')]; }));
log('decided pairs', hot(function (i) { return [cmp(1, 2), cmp(2, 1), cmp(1, 1), cmp(0, -0), cmp(NaN, NaN), cmp(NaN, 1), cmp(undefined, null), cmp(null, undefined), cmp(null, null), cmp(undefined, undefined), cmp(null, 0), cmp(undefined, 0), cmp('a', 'b'), cmp(true, 1)]; }));
log('decided loop', hot(function (i) { var a, b = null, s = ''; for (var k = 0; k < 4; k++) { s += (a === undefined) + ' ' + (b === null) + ' ' + !a + ' '; if (k === 1) a = 1; if (k === 2) b = 1; } return s; }));

// spread in constructions and arrays
function built() { return new Point(...arguments); }
function builtMore() { return new Point(1, ...arguments, 7); }
function listed() { return [...arguments]; }
function listedMore() { 'use strict'; return [0, ...arguments, , ...arguments, 'end']; }
function listedParams(a, b) { 'use strict'; a = 9; return [...arguments, a, b]; }
function listedMapped(a) { a = 9; return [...arguments, a]; }
function listedWritten() { [...arguments] = [4, 5]; return arguments; }
function listedOwn() { arguments = [8, 9]; return [...arguments]; }
function listedIn() { return () => [...arguments]; }
log('spread built', hot(function (i) { return [JSON.stringify(built(i, 2)), JSON.stringify(built()), JSON.stringify(built(i)), JSON.stringify(built(i, 2, 3)), JSON.stringify(builtMore(i)), built(i, 1) instanceof Point]; }));
log('spread listed', hot(function (i) { return [listed(), listed(i), listed(i, 'a', null), listed(undefined), listed(...listed(1, 2)), listed([i])].map(JSON.stringify); }));
log('spread listed more', hot(function (i) { var l = listedMore(i, 2); return [l.length, 3 in l, JSON.stringify(l), JSON.stringify(listedMore())]; }));
log('spread listed params', hot(function (i) { return [listedParams(i, 2, 3), listedParams(), listedParams(i), listedMapped(i, 2), listedMapped(), listedIn(i, 3)()].map(JSON.stringify); }));
log('spread listed written', hot(function (i) { return [JSON.stringify(listedWritten(i)), JSON.stringify(listedOwn(i, 1))]; }));
log('spread listed iterator', (function () {
    var r = [], it = Array.prototype[Symbol.iterator];
    for (var i = 0; i < 300; i++) {
        if (i === 250) Array.prototype[Symbol.iterator] = function* () { yield 'own'; yield* it.call(this); };
        r.push(listed(i, 2).length + built(i, 2).x);
    }
    Array.prototype[Symbol.iterator] = it;
    return [r[0], r[249], r[250], r[299]];
})());

// the arguments of a call of none, in a function that reads its own
function noneIn() { return [arguments.length, arguments[0], arguments[1], arguments[arguments.length]]; }
function around() { var a = noneIn(), i = arguments.length - 1; return [a, arguments.length, arguments[i], noneIn()]; }
class Bare { constructor(...r) { this.a = arguments[1] === undefined ? r.length : 'given'; this.n = arguments.length; } }
class Around extends Bare { constructor() { super(); this.first = arguments[0]; this.n = arguments.length; } }
log('none in some', hot(function (i) { return [around(i, 2), around(i), around(), around(i, 2, 3)]; }));
log('none built in some', hot(function (i) { return [new Around(i, 2), new Around(), new Around(i, 2, 3), new Bare(), new Bare(1, 2)]; }));
if (typeof print === 'function') print(out.join('\n')); else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
