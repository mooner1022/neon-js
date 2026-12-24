// The order of the steps of async functions, generators and promises, as the program sees it: the log is Node.js 24's
// (async-steps.txt). Each case runs with the builtins as they are, then with one of them changed by the program.
var log = [], name = '';
function L(...x) { log.push(name + ' ' + x.map(show).join(' ')); }
function show(v) {
  if (v instanceof Error) return v.name + (v.errors ? '[' + v.errors.map(show) + ']' : '');
  if (v instanceof Promise) return v.constructor === Sub ? 'Sub' : 'Promise';
  return typeof v === 'function' ? 'function' : typeof v === 'object' && v !== null ? JSON.stringify(v) : String(v);
}
var made = 0;
class Sub extends Promise { constructor(f) { super(f); made++; } }
class Plain extends Promise { static get [Symbol.species]() { return Promise; } }
var late = async (v, n) => { while (n-- > 0) await null; return v; };
var rejected = v => { var p = Promise.reject(v); p.catch(() => 0); return p; };
var then = f => ({ then: f });
/** Marks each turn of the job queue, so that the log shows in which one a step came. */
var turns = async n => { for (var i = 0; i < n; i++) { await null; L('-'); } };

var cases = {
  async values() {
    for (var v of [1, 2.5, 'text', undefined, null, { a: 1 }, [1], () => 1]) L(await v);
    for (var p of [Promise.resolve(1), Sub.resolve(2), Plain.resolve(3), late(4, 2), then(a => a(5)), then((a, b) => { a(6); b(7); throw 8; }), then(a => { a(Promise.resolve(9)); })]) L(await p);
    for (var q of [rejected(1), late(rejected(2), 1), then((a, b) => b(3)), then(() => { throw 4; }), { get then() { throw 5; } }, Sub.reject(6)]) try { await q; } catch (e) { L('caught', e); }
  },
  async calls() {
    async function plain(x) { return x; }
    async function waits(x) { var y = await x; return y + 1; }
    async function throws(x) { throw x; }
    async function passes(x) { return late(x, 1); }
    async function args() { arguments[0]++; await null; return arguments[0] + arguments.length; }
    async function rest(a, b = a + 1, ...c) { await null; return [a, b, c]; }
    async function self(n) { return n === 0 ? 'end' : (await self(n - 1)) + n; }
    L(plain(1), await plain(1), await waits(2), await passes(3), await args(4, 5), await rest(1), await rest(1, 2, 3, 4), await self(4));
    try { await throws(6); } catch (e) { L('caught', e); }
    L(await Promise.all([1, 2, 3].map(async x => (await waits(x)) * 2)));
    // both activations of one function wait at the same time
    var a = waits(late(10, 3)), b = waits(late(20, 1)), c = waits(30); L(await c, await b, await a);
  },
  async chains() {
    var p = Promise.resolve(1);
    p.then(v => { L('a', v); return v + 1; }).then(v => { L('b', v); throw v; }).then(L, e => { L('c', e); return late(9, 1); }).then(v => L('d', v)).finally(() => L('e')).then(v => L('f', v));
    p.then(1, 2).then(v => L('passed', v)); rejected(3).then(v => L('no')).catch(e => L('kept', e));
    p.then(() => p).then(v => L('native', v)); p.then(() => then(a => a(4))).then(v => L('thenable', v)); p.finally(() => rejected(5)).catch(e => L('finally', e));
    var s = Sub.resolve(1), n = made, t = s.then(v => v); L(t, made - n, Plain.resolve(1).then(v => v)); L(await t);
    var self = new Promise(a => setSelf = a); setSelf(self); await self.catch(e => L(e));
  },
  async made() {
    L(await new Promise(a => a(1)), await new Promise((a, b) => { a(2); b(3); a(4); throw 5; }), await new Promise(function () { arguments[0](6); }), await new Promise((...f) => f[0](7)));
    L(await new Promise(a => a(late(8, 1))), await new Promise((a, b = 0) => a(typeof b)), await new Promise(a => eval('a(9)')));
    for (var f of [() => { throw 1; }, (a, b) => b(2), function () { arguments[1](3); }, (...f) => f[1](4), a => a(rejected(5)), function (a) { this; a(rejected(6)); }]) try { await new Promise(f); } catch (e) { L('caught', e); }
    var ends; new Promise((a, b) => { ends = [a, b]; }).then(v => L('then', v)); L(ends[0].length, ends[1].length, ends[0].name === '', Object.keys(ends[0]).length, ends[0] !== ends[1]); ends[1].call(null, 1) ; ends[0](2);
    var w = Promise.withResolvers(); w.promise.then(v => L('first', v)); w.promise.then(v => L('second', v)); w.promise.then(v => L('third', v)); w.resolve(1); w.reject(2); await w.promise;
  },
  async combined() {
    var all = [1, late(2, 1), then(a => a(3)), Promise.resolve(4)], bad = [rejected(1), late(2, 1)];
    L(await Promise.all(all), await Promise.allSettled([...all, ...bad]), await Promise.any([...bad]), await Promise.race(all), await Promise.all([]), await Promise.allSettled([]));
    for (var f of [() => Promise.all(bad), () => Promise.any([rejected(1), rejected(2)]), () => Promise.any([]), () => Promise.race(bad), () => Promise.all(5), () => Promise.all([1], 2)]) try { L(await f()); } catch (e) { L('caught', e); }
    var n = made; L(Sub.all([1, Sub.resolve(2)]), Sub.race([3])); L(made - n); L(await Sub.all([1, Sub.resolve(2)]), await Sub.any([rejected(1), 4]));
    var it = { [Symbol.iterator]() { return { i: 0, next() { if (this.i === 2) throw 'next'; return { value: this.i++, done: false }; }, return() { L('closed'); return {}; } }; } };
    try { await Promise.all(it); } catch (e) { L('caught', e); }
  },
  async generators() {
    async function* g(n) { try { for (var i = 0; i < n; i++) L('got', yield i); return late('end', 1); } catch (e) { L('in', e); yield 'more'; } finally { L('fin'); } }
    for await (var v of g(2)) L(v);
    for await (var v of [1, Promise.resolve(2), late(3, 1)]) L(v);
    try { for await (var v of [1, rejected(2), 3]) L(v); } catch (e) { L('caught', e); }
    for await (var v of g(5)) { if (v === 1) break; }
    var it = g(3); it.next('a').then(L); it.next('b').then(L); it.throw('c').then(L); it.next('d').then(L); it.return('e').then(L); await it.next('f').then(L);
    var early = g(1); L(await early.return(late(7, 1)), await early.next());
    async function* outer() { L('result', yield* g(1)); yield* [late(1, 1), 2]; }
    for await (var v of outer()) L(v);
  },
};
/** What a program may do to the builtins; each gives what undoes it. */
var changes = {
  none() { return () => 0; },
  then() { var f = Promise.prototype.then; Promise.prototype.then = function (a, b) { L('then'); return f.call(this, a, b); }; return () => { Promise.prototype.then = f; }; },
  resolve() { var f = Promise.resolve; Promise.resolve = function (v) { L('resolve'); return f.call(this, v); }; return () => { Promise.resolve = f; }; },
  constructor() {
    Object.defineProperty(Promise.prototype, 'constructor', { get() { L('constructor'); return Promise; }, configurable: true });
    return () => { Object.defineProperty(Promise.prototype, 'constructor', { value: Promise, writable: true, enumerable: false, configurable: true }); };
  },
  species() {
    var d = Object.getOwnPropertyDescriptor(Promise, Symbol.species);
    Object.defineProperty(Promise, Symbol.species, { get() { L('species'); return this; }, configurable: true });
    return () => { Object.defineProperty(Promise, Symbol.species, d); };
  },
};
async function all() {
  for (var change of ['none', 'then', 'resolve', 'constructor', 'species', 'none']) for (var c in cases) {
    name = change + ' ' + c;
    var undo = changes[change]();
    turns(12);
    try { await cases[c](); } catch (e) { L('failed', e, e.message); }
    undo();
    name = 'after ' + c; await late(0, 14);
  }
}
