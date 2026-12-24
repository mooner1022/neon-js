// Async functions that await nothing: what a call gives, when it goes on, what is caught where
var log = [];
var show = v => v instanceof TypeError ? v.name : v instanceof Error ? v.name + '(' + v.message + ')' : v instanceof Promise ? 'promise' : typeof v === 'object' && v ? JSON.stringify(v) : String(v);
async function twice(x) { return x * 2; }
var same = async x => x;
async function fails(x) { throw new RangeError('no ' + x); }
async function byDefault(x = (() => { throw 'default'; })()) { return x; }
async function pattern({ a }) { return a; }
var o = { v: 3, async plus(x) { return this.v + x; }, async itself() { return this === o; } };
class List extends Array { async all() { return super.concat([4]).length; } static async made(...a) { return new this(...a); } }
async function finishes(f) { try { return f(); } finally { log.push('finally'); } }
async function overrides(f) { try { return f(); } finally { return 'kept'; } }
async function catches(f) { try { return f(); } catch (e) { return 'caught ' + show(e); } }
async function doesNotCatch(f) { try { return Promise.reject(f()); } catch (e) { return 'not here'; } }
async function nothing() { }
async function thenable(x) { return { then(r) { log.push('then'); r(x); } }; }
async function badThen(x) { return { get then() { log.push('get then'); throw 'then ' + x; } }; }
async function down(n) { return n === 0 ? 'bottom' : down(n - 1); }
async function counts() { return arguments.length + ' ' + (new.target === undefined); }
async function closure(x) { var y = x; var add = () => y++; add(); add(); return y; }
async function early(x) { if (x > 2) return 'early'; { let z = x; if (z === 1) throw z; } return z2; var z2; }
async function hoisted() { return inner(); function inner() { return 'inner'; } }
async function many(x) { switch (x % 3) { case 0: return 'zero'; case 1: throw x; default: return [x]; } }
var values = [5, 'text', undefined, null, true, -0, 7n];
var step = async (name, p) => {
  var line = name + (p instanceof Promise ? '' : ' no promise') + ':';
  try { line += ' ' + show(await p); } catch (e) { line += ' !' + show(e); }
  log.push(line);
};
async function all() {
  for (var round = 0; round < 30; round++) {
    var keep = round === 0 || round === 29;
    if (keep) log.push('round ' + round);
    var before = log.length;
    await step('twice', twice(round)); await step('same', same(values[round % 7])); await step('fails', fails(round)); await step('default', byDefault());
    await step('default given', byDefault(round)); await step('pattern', pattern({ a: round })); await step('pattern of nothing', pattern(null));
    await step('method', o.plus(round)); await step('itself', o.itself()); await step('taken', (0, o.itself)()); await step('super', new List(1, 2, 3).all());
    await step('static', List.made(1, 2)); await step('finally', finishes(() => round)); await step('finally, thrown', finishes(() => { throw round; }));
    await step('overrides', overrides(() => { throw 1; })); await step('catches', catches(() => { throw round; })); await step('catches nothing', catches(() => round));
    await step('rejected inside', doesNotCatch(() => round)); await step('nothing', nothing()); await step('thenable', thenable(round)); await step('bad then', badThen(round));
    await step('down', down(20)); await step('arguments', counts(1, 2, 3)); await step('closure', closure(round)); await step('early', early(round % 4));
    await step('hoisted', hoisted()); await step('many', many(round)); await step('a promise', same(twice(round))); await step('itself given', same(Promise.reject(round)));
    if (!keep) log.length = before;
  }
  // the order of steps
  var order = [];
  same(1).then(v => order.push('value')).then(() => order.push('value 2')).then(() => order.push('value 3')).then(() => order.push('value 4'));
  same(Promise.resolve(1)).then(v => order.push('promise'));
  fails(1).catch(() => order.push('error')).then(() => order.push('error 2'));
  thenable(1).then(() => order.push('thenable'));
  order.push('called');
  for (var i = 0; i < 8; i++) await 0;
  log.push(order.join(', '));
  // what the functions are
  var kind = f => Object.prototype.toString.call(f) + ' ' + Object.getOwnPropertyNames(f).join() + ' ' + (Object.getPrototypeOf(f) === Object.getPrototypeOf(async () => { await 1; })) + ' ' + ('prototype' in f);
  for (var f of [twice, same, o.plus, List.made]) log.push(kind(f));
  try { new twice(1); } catch (e) { log.push(show(e)); }
  log.push(same(o) === same(o), (await same(o)) === o, twice.length, twice.name, String(same));
}
