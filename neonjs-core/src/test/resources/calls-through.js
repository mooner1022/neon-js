// Calls made through Function.prototype.call and apply, with arguments spread, and in tail position: in place in the
// optimizing tier, seen by nothing.
var out = [];
function log(name, v) { out.push(name + ': ' + (typeof v === 'string' ? v : JSON.stringify(v))); }
function hot(f, n) { var r; for (var i = 0; i < (n || 300); i++) r = f(i); return r; }
function err(f) { try { return f(); } catch (e) { return e.name + (e.name === 'Error' ? ': ' + e.message : ''); } }

function add(a, b) { return a + b; }
function self() { return this === undefined ? 'none' : typeof this === 'object' && this ? this.name || 'object' : typeof this; }
function strictSelf() { 'use strict'; return this === undefined ? 'undefined' : this === null ? 'null' : typeof this + ' ' + String(this); }
function count() { return arguments.length; }
function rest(a, ...r) { return a + ':' + r.join(); }

log('call', hot(function (i) { return add.call(null, i, 1); }));
log('call this', hot(function (i) { return self.call({ name: 'o' + i }); }));
log('call none', hot(function () { return strictSelf.call() + strictSelf.call(null) + strictSelf.call(5) + self.call(5); }));
log('call few', String(hot(function (i) { return add.call(null, i); })));
log('call rest', hot(function (i) { return rest.call(null, 1, 2, i); }));
log('call count', hot(function (i) { return count.call(1, 2, i) + count.call(1) * 10 + count.call() * 100; }));
log('apply', hot(function (i) { return add.apply(null, [i, 2]); }));
var pair = [3, 4];
log('apply same', hot(function (i) { return add.apply(null, pair) + i; }));
log('apply none', String(hot(function () { return add.apply(null) + ' ' + add.apply(null, null) + ' ' + add.apply() + count.apply(1, undefined); })));
log('apply lengths', hot(function (i) { return count.apply(null, i % 3 ? pair : [i]); }));
log('apply late length', (function () { function f(a) { return count.apply(null, a); } hot(function () { return f(pair); }); return [f([1, 2, 3]), f([]), f({ length: 4 }), f(pair)]; })());
log('apply holes', (function () { function f(a) { return rest.apply(null, a); } hot(function () { return f([1, 2, 3]); }); Array.prototype[1] = 'p'; try { return f([1, , 3]); } finally { delete Array.prototype[1]; } })());
log('apply getter', (function () { function f(a) { return rest.apply(null, a); } hot(function () { return f([1, 2]); }); var g = [1, 2]; Object.defineProperty(g, 1, { get: function () { return 'got'; } }); return f(g); })());
log('apply builtin', hot(function (i) { return Math.max.apply(null, [i, 7, 3]); }));
log('call builtin', hot(function (i) { return Math.max.call(null, i, 7) + String.prototype.charCodeAt.call('abc', 1) + Array.prototype.indexOf.call([4, 5, 6], 6); }));
log('call map', hot(function (i) { return Array.prototype.map.call([1, 2, i], function (x) { return x * 2; }); }));
log('call has', hot(function (i) { return Object.prototype.hasOwnProperty.call({ a: i }, i % 2 ? 'a' : 'b'); }));
log('call slice', hot(function (i) { return Array.prototype.slice.call({ length: 2, 0: i, 1: 5 }); }));

log('spread', hot(function (i) { return add(...[i, 5]); }));
log('spread mix', hot(function (i) { return rest(i, ...pair, 'x', ...[]); }));
log('spread this', hot(function (i) { var o = { name: 'q', self: self }; return o.self(...pair); }));
log('spread builtin', hot(function (i) { return Math.max(...pair, i); }));
log('spread late', (function () { function f(a) { return count(...a); } hot(function () { return f(pair); }); return [f([1]), f('abc'), f(new Set([1, 2, 3, 4])), f(pair), err(function () { return f(5); })]; })());
log('spread iterator', (function () {
    function f(a) { return rest(...a); } hot(function () { return f(pair); });
    var own = [1, 2]; own[Symbol.iterator] = function () { return [7, 8, 9][Symbol.iterator](); };
    var r = [f(own)], next = Object.getPrototypeOf([][Symbol.iterator]()), was = next.next;
    next.next = function () { var x = was.call(this); if (!x.done) x.value = x.value + 'n'; return x; };
    try { r.push(f(pair)); } finally { next.next = was; }
    r.push(f(pair)); return r;
})());
log('spread array', hot(function (i) { return [0, ...pair, i, ...[1, 2]]; }));
log('spread order', (function () { var s = ''; function v(x) { s += x; return x; } hot(function (i) { s = ''; return rest(v(1), ...[v(2), v(3)], v(4)); }); return s; })());
log('spread throws', hot(function (i) { return err(function () { return rest(i, ...pair, (function () { throw new Error('in ' + i); })()); }); }));

// several functions at one site, and what is none
function each(a, f, self) { var s = 0; for (var i = 0; i < a.length; i++) s += f.call(self, a[i], i); return s; }
log('each', [hot(function () { return each([1, 2, 3], add); }), hot(function () { return each([1, 2, 3], function (x) { return x * this.k; }, { k: 10 }); }), hot(function () { return each([1, 2, 3], Math.max); })]);
log('each bad', [err(function () { return each([1], 5); }), err(function () { return each([1], { call: Function.prototype.call }); }), err(function () { return each([1], class K {}); })]);
var bare = Function.prototype.call, bareApply = Function.prototype.apply;
log('bad', hot(function (i) { return [err(function () { return bare.call(i); }), err(function () { return bareApply.call(i, null, []); }), err(function () { return add.apply(null, i); }), err(function () { return add(...undefined); })]; }));
log('bare', hot(function (i) { return bare.call(add, null, i, 1) + bare.apply(add, [null, i, 2]) + bareApply.call(add, null, [i, 3]); }));
log('replaced call', (function () {
    function f(g, i) { return g.call(null, i, 1); }
    hot(function (i) { return f(add, i); });
    var g = function (a) { return 'g' + a; }; g.call = function (t, a, b) { return 'own ' + a + b; };
    return [f(g, 5), f(add, 5), f({ call: function (t, a) { return 'object ' + a; } }, 6)];
})());

// tail calls
(function () {
    'use strict';
    class A {
        constructor(a) { this.a = a; }
        get(k) { return this.a + k; }
        via(k) { return this.get(k); }
        twice(k) { return this.via(this.via(k)); }
        pick(k) { return k % 2 ? this.get(k) : this.via(-k); }
        or(k) { return k % 3 && this.get(k) || this.via(100); }
        max(k) { return Math.max(this.a, k); }
        text(k) { return String(k).charAt(0); }
        map(k) { return [k, 2].map(x => this.get(x)); }
        call(k) { return this.get.call(this, k); }
        apply(...r) { return this.get.apply(this, r); }
        spread(...r) { return this.get(...r); }
        get early() { return this.via(1); }
        bad(k) { return this.nothing(k); }
        cls() { return A(1); }
        throws(k) { if (k > 250) throw new Error('at ' + k); return this.get(k); }
        viaThrows(k) { return this.throws(k); }
    }
    class B extends A { get(k) { return super.get(k) * 2; } via(k) { return super.via(k); } }
    for (const o of [new A(1), new B(2)]) {
        const n = o.constructor.name;
        for (const m of ['via', 'twice', 'pick', 'or', 'max', 'text', 'map', 'call', 'apply', 'spread']) log(n + '.' + m, hot(i => { const r = o[m](i); return r; }));
        log(n + '.early', hot(i => { const r = o.early; return r; }));
        log(n + '.bad', hot(i => err(() => { const r = o.bad(i); return r; })));
        log(n + '.cls', hot(i => err(() => { const r = o.cls(); return r; })));
        log(n + '.throws', hot(i => err(() => { const r = o.viaThrows(i); return r; })));
    }
    // without end but for their number
    function even(n) { return n === 0 ? true : odd(n - 1); }
    function odd(n) { return n === 0 ? false : even(n - 1); }
    function down(n, k) { return n === 0 ? k : down(n - 1, k + 1); }
    function first(n, f) { return n === 0 ? 'end' : f(n - 1, f); }
    function through(n) { return n === 0 ? 'done' : through.call(null, n - 1); }
    function applied(n) { return n === 0 ? 'applied' : applied.apply(null, [n - 1]); }
    log('even', hot(i => { const r = even(i); return r; }));
    log('even many', [typeof even(3000), down(3000, 0), first(3000, first)]);
    log('inside', hot(i => { let s = 0; for (let k = 0; k < 3; k++) s += even(k + i) ? 1 : 2; return s; }));
    log('through', [through(200), applied(200)]);
})();

// what a trace of the stack shows
(function () {
    function names(e) { return e.stack.split('\n').slice(1).map(function (l) { var m = /at (?:async )?([\w.<>]+)/.exec(l); return m ? m[1].replace(/^.*\./, '') : '?'; }).slice(0, 4).join(); }
    var trace;
    function leaf() { trace = names(new Error('t')); return 1; }
    function a(k) { return leaf.call(null, k) + 1; }
    function b(k) { return leaf(...[k]) + a(k); }
    hot(function (i) { b(i); return 0; });
    out.push('sloppy trace: ' + trace);
})();
if (typeof print === 'function') print(out.join('\n')); else if (typeof console !== 'undefined') console.log(out.join('\n'));
out.join('\n');
