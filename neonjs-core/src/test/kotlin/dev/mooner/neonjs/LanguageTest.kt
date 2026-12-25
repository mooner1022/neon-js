package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** Engine-level language behaviour not covered (or not exercised in both execution modes) by Test262. */
class LanguageTest {
    private fun eval(code: String, mode: ExecutionMode): NeonValue =
        NeonEngine.builder().executionMode(mode).console(null).build().newContext().eval(code)

    private fun both(code: String, expected: String) {
        for (mode in listOf(ExecutionMode.INTERPRETER, ExecutionMode.COMPILED)) {
            assertEquals(expected, eval(code, mode).asString(), "mode $mode")
        }
    }

    @Test
    fun int32ConversionOfLargeNumbers() {
        // ToInt32 truncates through a long below 2^63, and takes the modulo path from there
        both(
            "[2 ** 31, 2 ** 32 + 5, -(2 ** 31) - 1, 2 ** 53 + 2, -(2 ** 53) - 2, 2 ** 63 - 1024, -(2 ** 63) + 1024, -(2 ** 63), 2 ** 63, 2 ** 64 + 4096, " +
                "1e300, -1e300, NaN, Infinity, -Infinity, -0, 0.9, -0.9, -1.5, 4294967295.5].map(function (x) { return [x | 0, x >>> 0, ~x].join(' ') }).join(',')",
            "-2147483648 2147483648 2147483647,5 5 -6,2147483647 2147483647 -2147483648,2 2 -3,-2 4294967294 1,-1024 4294966272 1023,1024 1024 -1025," +
                "0 0 -1,0 0 -1,4096 4096 -4097,0 0 -1,0 0 -1,0 0 -1,0 0 -1,0 0 -1,0 0 -1,0 0 -1,0 0 -1,-1 4294967295 0,-1 4294967295 0",
        )
    }

    @Test
    fun directEvalInModulesSeesImportedValues() {
        for (mode in listOf(ExecutionMode.INTERPRETER, ExecutionMode.COMPILED, ExecutionMode.ADAPTIVE)) {
            NeonEngine.builder().executionMode(mode).console(null).build().newContext().use { c ->
                c.setModuleLoader(MapModuleLoader(mapOf(
                    "lib.js" to "export function foo() { return 'foo!' } export let n = 1; export function bump() { n++ }",
                )))
                val received = ArrayList<Boolean>()
                c["host"] = c.createFunction("host") { a -> received.add(a[0].isFunction); null }
                val ns = c.evalModule(
                    """
                    import { foo, n, bump } from './lib.js';
                    export const type = eval('typeof foo');
                    export const called = eval('foo()');
                    export const nested = (() => eval('(() => foo())()'))();
                    eval('host(foo)');
                    bump();
                    export const live = eval('n');
                    let error;
                    try { eval('foo = 1') } catch (e) { error = e.name }
                    export const assigned = error + ' ' + typeof foo;
                    """.trimIndent(), "main.js",
                )
                assertEquals("function", ns.getMember("type").asString(), "mode $mode")
                assertEquals("foo!", ns.getMember("called").asString(), "mode $mode")
                assertEquals("foo!", ns.getMember("nested").asString(), "mode $mode")
                assertEquals(2, ns.getMember("live").asInt(), "mode $mode: imports stay live bindings")
                assertEquals("TypeError function", ns.getMember("assigned").asString(), "mode $mode: imports are immutable")
                assertEquals(listOf(true), received, "mode $mode")
            }
        }
    }

    @Test
    fun notCallableMessagesNameTheCallee() {
        val setup = "var o = { f() { return {} }, a: [1] }; function m(f) { try { f() } catch (e) { return e.message } } "
        both(setup + "m(() => o.f().g())", "o.f(...).g is not a function")
        both(setup + "m(() => o.f(1, 'a)b', [2]).g())", "o.f(...).g is not a function")
        both(setup + "m(() => o\n  .f()\n  .g())", "o.f(...).g is not a function")
        both(setup + "m(() => o.a[0]())", "o.a[0] is not a function")
        both(setup + "m(() => o?.f().zz())", "o?.f(...).zz is not a function")
        both(setup + "m(() => (0, o.zz)())", "(0, o.zz) is not a function")
        both(setup + "m(() => o.f`q`.k())", "o.f`q`.k is not a function")
        both(setup + "m(() => new o.a())", "o.a is not a constructor")
        both(setup + "m(() => o.nope())", "o.nope is not a function")
    }

    @Test
    fun properTailCalls() {
        both("'use strict'; function f(n, acc) { return n === 0 ? acc : f(n - 1, acc + 1) } String(f(200000, 0))", "200000")
        both("'use strict'; function e(n) { return n === 0 || o(n - 1) } function o(n) { return n !== 0 && e(n - 1) } String(e(100001))", "false")
        both("'use strict'; var o = { m(n) { return n ? this.m(n - 1) : 'done' } }; o.m(100000)", "done")
        both("'use strict'; function F(n) { return n ? F(n - 1) : { ok: 'yes' } } new F(50000).ok", "yes")
        // not in tail position: still bounded by the call-depth limit
        both("'use strict'; function g(n) { return n ? 1 + g(n - 1) : 0 } try { g(1e6) } catch (e) { e.name }", "RangeError")
        both("function s(n) { return n ? s(n - 1) : 0 } try { s(1e6) } catch (e) { e.name }", "RangeError")
        both("'use strict'; function t(n) { try { return n ? t(n - 1) : 0 } finally {} } try { t(1e6) } catch (e) { e.name }", "RangeError")
    }

    @Test
    fun classPartsAreStrictInSloppyCode() {
        both("function f() { try { class C extends (Object.preventExtensions({}).p = 1, Object) {} } catch (e) { return e.name } return 'none' } f()", "TypeError")
        both("function f() { try { (class { [(undeclaredX = 1, 'k')]() {} }) } catch (e) { return e.name } return 'none' } f()", "ReferenceError")
        both("function f() { var o = Object.freeze({}); try { (class { [o.p = 1]() {} }) } catch (e) { return e.name } return 'none' } f()", "TypeError")
        both("function f() { var o = Object.freeze({a: 1}); try { (class { [delete o.a]() {} }) } catch (e) { return e.name } return 'none' } f()", "TypeError")
        // direct eval in a computed key is strict: its var declarations stay local
        both("function f() { (class { [eval('var leak = 1; \"m\"')]() {} }); return typeof leak } f()", "undefined")
        // the surrounding sloppy code is unaffected
        both("function f() { Object.freeze({}).p = 1; undeclaredY = 2; class C {} eval('var e1 = 1'); return typeof undeclaredY + typeof e1 } f()", "numbernumber")
    }

    @Test
    fun sloppyFunctionsWithClassesAreStillCompiled() {
        NeonEngine.builder().executionMode(ExecutionMode.COMPILED).console(null).build().newContext().use { ctx ->
            val plain = ctx.eval("function f(x) { class C extends Object { static [x]() {} } return C } f('a'); f").raw as dev.mooner.neonjs.vm.JSClosure
            assertNotNull(plain.code.compiled, "no strict-sensitive instruction in the class: JIT-compiled")
            assertNull(plain.code.strictPcs)
            val sensitive = ctx.eval("function g(o) { return class { [o.k = 'm']() {} } } g({}); g").raw as dev.mooner.neonjs.vm.JSClosure
            assertNotNull(sensitive.code.strictPcs)
            assertEquals("TypeError", ctx.eval("try { g(Object.freeze({})) } catch (e) { e.name }").asString())
        }
    }

    @Test
    fun awaitInClassFieldInitializer() {
        // field initializers are parsed with [~Await]: `await` is an identifier there in scripts, even in async code
        both("var await = 1, r; async function g() { r = new (class { x = await })().x } g(); String(r)", "1")
        both("var out = []; for (const src of ['async () => class { x = await 1 }', 'async () => class { [await] = 1 }']) { try { eval(src); out.push('ok') } catch (e) { out.push(e.name) } } out.join()",
            "SyntaxError,SyntaxError")
    }

    @Test
    fun engineErrorsPointAtTheFailingStatement() {
        // found by the fuzzer: errors raised by the engine (not by `new Error`) used to report the last call site
        val code = """
            var r = [];
            function g(o) {
              var a = 1;
              return o.x.y;
            }
            try { g({}) } catch (e) { r.push(e.stack.split('\n')[1].trim()) }
            try {
              g({ x: {} });
              undefinedName;
            } catch (e) { r.push(e.stack.split('\n')[1].trim()) }
            r.join(' | ')
        """.trimIndent()
        both(code, "at g (<eval>:4:10) | at <script> (<eval>:9:3)")
        // an engine error swallowed by native code and rethrown later keeps the place where it was raised
        val rethrown = """
            var r = [];
            async function h() {
              const p = new Promise(JSON.parse);
              await p;
            }
            h().catch(e => r.push(e.stack.split('\n')[1].trim()));
        """.trimIndent()
        for (mode in listOf(ExecutionMode.INTERPRETER, ExecutionMode.COMPILED)) {
            NeonEngine.builder().executionMode(mode).console(null).build().newContext().use { ctx ->
                ctx.eval(rethrown)
                assertEquals("at h (<eval>:3:13)", ctx.eval("r.join()").asString(), "mode $mode")
            }
        }
    }

    @Test
    fun arrowThisAtTopLevel() {
        both("var u = {}; var r; [1].forEach(() => { r = (this === u) }, u); String(r)", "false")
        both("String((() => this).call(5) === globalThis)", "true")
    }

    @Test
    fun arrayCallbacksSeeWhatCallbacksChange() {
        // the result array, reached through Symbol.species, changed by the callback between two elements
        val species = "var keep; function C(n) { keep = new Array(n); return keep } function src(a) { a.constructor = {}; a.constructor[Symbol.species] = C; return a } "
        both(
            species + "var r; try { src([1, 2, 3]).map(function (x, i) { if (i === 1) Object.freeze(keep); return x * 2 }); r = 'no error' } catch (e) { r = e.name } " +
                "r + ' ' + keep.length + ' ' + keep[0] + ' ' + (1 in keep)",
            "TypeError 3 2 false",
        )
        // preventExtensions keeps the elements dense: new ones are refused, existing ones can still be redefined
        both(
            species + "var r; try { src([1, 2, 3]).map(function (x, i) { if (i === 1) Object.preventExtensions(keep); return x * 2 }); r = 'no error' } catch (e) { r = e.name } " +
                "r + ' ' + keep.length + ' ' + keep[0] + ' ' + (1 in keep)",
            "TypeError 3 2 false",
        )
        both(
            "function F(n) { keep = [7, 7, 7]; return keep } var keep, a = [1, 2, 3]; a.constructor = {}; a.constructor[Symbol.species] = F; " +
                "a.map(function (x, i) { if (i === 0) Object.preventExtensions(keep); return x * 2 }).join()",
            "2,4,6",
        )
        both(
            species + "var r; try { src([1, 2, 3]).filter(function (x, i) { if (i === 1) Object.defineProperty(keep, 'length', { writable: false }); return true }); r = 'no error' } " +
                "catch (e) { r = e.name } r + ' ' + keep.length + ' ' + keep[0]",
            "TypeError 1 1",
        )
        both(
            species + "var out = src([1, 2, 3, 4]).map(function (x, i) { if (i === 1) keep[5000000] = 'far'; return x * 10 }); " +
                "[out === keep, out[0], out[1], out[2], out[3], out[5000000], out.length].join()",
            "true,10,20,30,40,far,5000001",
        )
        both(
            "var log = []; function P() { return new Proxy([], { defineProperty: function (t, k, d) { log.push(k + ':' + d.value + d.writable + d.enumerable + d.configurable); " +
                "return Reflect.defineProperty(t, k, d) } }) } var a = [1, 2]; a.constructor = {}; a.constructor[Symbol.species] = P; a.map(function (x) { return x + 1 }); log.join()",
            "0:2truetruetrue,1:3truetruetrue",
        )
        // the source array changed by the callback
        both(
            "var a = [1, 2, 3, 4, 5], seen = []; a.forEach(function (x, i) { seen.push(i + '=' + x); if (i === 0) delete a[2]; if (i === 1) a.length = 4; if (i === 3) a.push(9) }); seen.join()",
            "0=1,1=2,3=4,4=9",
        )
        both(
            // (seen is a string: with that getter on Array.prototype, pushing to an array would throw)
            "var a = [1, , 3], seen = ''; Object.defineProperty(Array.prototype, 1, { get: function () { return 'p' }, configurable: true }); " +
                "var r = a.map(function (x) { seen += x; return x }); var own = r.hasOwnProperty(1); delete Array.prototype[1]; seen + ' ' + r.join() + ' ' + own",
            "1p3 1,p,3 true",
        )
        both("var a = [1, 2, 3], seen = []; a.forEach(function (x, i) { seen.push(x); if (i === 0) a[3000000] = 'z' }); seen.join() + ' ' + a.length", "1,2,3 3000001")
        both("String([1, 2, 3, 4].reduce(function (acc, x, i, arr) { if (i === 1) arr.pop(); return acc + x }))", "6")
        both("var r = [1, 2, 3, 4].filter(function (x, i, arr) { if (i === 0) arr[1] = 20; return x % 2 === 0 }); r.join()", "20,4")
        both("var r = Array.prototype.slice.call({ length: 3, 0: 'a', 2: 'c' }); r.join() + ' ' + (1 in r) + ' ' + [1, 2].concat([3, , 5]).length", "a,,c false 5")
    }

    /** Iterators of a Map or Set go on where they were after a compaction moved the entries. */
    @Test
    fun mapAndSetIteratorsSurviveCompactionAndManyIterations() {
        // 200 iterators two steps in, then enough deletions to compact: each goes on at the first key left
        both("""var s = new Set(); for (var i = 1; i <= 40; i++) s.add(i);
            var its = []; for (var i = 0; i < 200; i++) { var it = s.values(); it.next(); it.next(); its.push(it) }
            for (var i = 1; i <= 30; i++) s.delete(i);
            String(its.every(function (it) { return it.next().value === 31 })) + ' ' + s.size""", "true 10")
        // many finished iterations between, with one iterator kept across them
        both("""var m = new Map(); for (var i = 0; i < 40; i++) m.set(i, i);
            var kept = m.keys(); kept.next(); var n = 0;
            for (var r = 0; r < 500; r++) { for (var e of m) n += e[1]; m.forEach(function (v) { n += v }); n += [...m.values()].length }
            for (var i = 0; i < 35; i++) m.delete(i);
            n + ' ' + kept.next().value + ' ' + [...kept].join()""", "800000 35 36,37,38,39")
        // an iterator at its end stays there; forEach sees what its callback adds
        both("""var s = new Set([1]); var it = s.values(); it.next(); it.next(); s.add(2);
            var seen = []; var m = new Map([[1, 1]]); m.forEach(function (v, k) { seen.push(k); if (k < 5) m.set(k + 1, 1) });
            it.next().done + ' ' + seen.join()""", "true 1,2,3,4,5")
    }

    /** pop, shift and slice move a dense array's elements directly; anything else about the array takes the generic steps. */
    @Test
    fun arrayMethodsOnDenseArraysAndTheOthers() {
        both("var a = [1, 2, 3, 4]; [a.pop(), a.shift(), a.join(), a.length, a.slice(1).join(), a.slice().length, a.slice(5).length, a.slice(-1)[0]].join('|')", "4|1|2,3|2|3|2|0|3")
        // holes read the prototype, so they are not moved directly
        both("Array.prototype[1] = 'p'; var a = [0, , 2]; var r = [a.slice().join(), a.shift(), a.join(), a.pop(), a.length].join('|'); delete Array.prototype[1]; r", "0,p,2|0|p,2|2|1")
        both("var a = [1, , 3]; a.pop(); a.pop(); String(a.length) + (0 in a) + (1 in a)", "1truefalse")
        // frozen and length-locked arrays throw; an empty array gives undefined
        both("var a = Object.freeze([1, 2]); var r = []; try { a.pop() } catch (e) { r.push(e.name) } try { a.shift() } catch (e) { r.push(e.name) } r.join() + a.length + [].pop() + [].shift()",
            "TypeError,TypeError2undefinedundefined")
        both("var a = [1, 2]; Object.defineProperty(a, 'length', { writable: false }); try { a.pop() } catch (e) { e.name + a.length }", "TypeError2")
        // species: a constructor of its own, a changed Array.prototype.constructor, a subclass
        both("var a = [1, 2, 3]; a.constructor = { [Symbol.species]: function (n) { return { length: 0, made: n } } }; String(a.slice(1).made)", "2")
        both("class A extends Array {} var a = A.from([1, 2, 3]); String(a.slice(1) instanceof A) + a.map(function (x) { return x }).constructor.name", "trueA")
        both("var seen = 0; var d = Object.getOwnPropertyDescriptor(Array, Symbol.species); Object.defineProperty(Array, Symbol.species, { get: function () { seen++; return undefined }, configurable: true });" +
            "[1, 2].slice(); [1].map(function (x) { return x }); Object.defineProperty(Array, Symbol.species, d); String(seen)", "2")
        // the arguments of slice may change the array before it is read
        both("var a = [1, 2, 3, 4]; a.slice({ valueOf: function () { a.length = 2; return 0 } }).length + ',' + a.length", "4,2")
    }

    @Test
    fun numbersFromStringsAndToFixed() {
        both("[+'42', +'007', +'', +' 5 ', +'-5', +'1e3', +'0x10', +'123456789012345', +'1234567890123456789', Number('12a'), 1 / +'-0', 1 / +'0'].join()",
            "42,7,0,5,-5,1000,16,123456789012345,1234567890123456800,NaN,-Infinity,Infinity")
        both("[(1.45).toFixed(1), (1.005).toFixed(2), (2.5).toFixed(0), (-2.5).toFixed(0), (0.000001).toFixed(7), (-0.0001).toFixed(2), (-0).toFixed(2), (123.456).toFixed(10)," +
            "(1e20).toFixed(2), (0.5).toFixed(0), (1.5).toFixed(0), (8.345).toFixed(2), (1234.5678).toFixed(15), (0.1).toFixed(20)].join()",
            "1.4,1.00,3,-3,0.0000010,-0.00,0.00,123.4560000000,100000000000000000000.00,1,2,8.35,1234.567800000000034,0.10000000000000000555")
    }

    /** Closures and arguments objects get their own properties from a layout: the same keys, order and attributes as before. */
    @Test
    fun functionAndArgumentsObjectsHaveTheirProperties() {
        both("""function f(a, b) {} var g = () => 1; function* h(x) {} class C { static m() {} } var o = { get x() { return 1 }, m() {} };
            var d = Object.getOwnPropertyDescriptor, j = JSON.stringify;
            [Reflect.ownKeys(f).join(), Reflect.ownKeys(g).join(), Reflect.ownKeys(h).join(), Reflect.ownKeys(C).join(), Reflect.ownKeys(o.m).join(), d(o, 'x').get.name,
             f.length, j(d(f, 'prototype')), j(d(f, 'length')), j(d(f, 'caller')), f.prototype.constructor === f, j(d(f.prototype, 'constructor')).length,
             new f() instanceof f, (f.x = 1, delete f.name, Reflect.ownKeys(f).join())].join(' | ')""",
            "length,name,arguments,caller,prototype | length,name | length,name,prototype | length,name,prototype,m | length,name | get x | 2 | " +
            "{\"value\":{},\"writable\":true,\"enumerable\":false,\"configurable\":false} | {\"value\":2,\"writable\":false,\"enumerable\":false,\"configurable\":true} | " +
            "{\"writable\":false,\"enumerable\":false,\"configurable\":false} | true | 56 | true | length,arguments,caller,prototype,x")
        both("""function s() { 'use strict'; return arguments } function l() { return arguments } function p(a) { a = 9; return arguments }
            var a = s(1, 2), b = l(7), d = Object.getOwnPropertyDescriptor, r = [Reflect.ownKeys(a).map(String).join(), a.length, a[1], b.callee === l,
              d(a, 'callee').get === d(a, 'callee').set, JSON.stringify(d(a, '0')), [...a].join(), s(1, 2, 3, 4, 5, 6, 7).length, p(1)[0], Object.prototype.toString.call(a)];
            try { a.callee } catch (e) { r.push(e.name) } a[5] = 9; a.length = 1; delete a[0]; r.push(Reflect.ownKeys(a).map(String).join()); r.join(' | ')""",
            "0,1,length,callee,Symbol(Symbol.iterator) | 2 | 2 | true | true | {\"value\":1,\"writable\":true,\"enumerable\":true,\"configurable\":true} | 1,2 | 7 | 9 | [object Arguments] | " +
            "TypeError | 1,5,length,callee,Symbol(Symbol.iterator)")
    }

    /** Object spread, rest and Object.assign copy a plain object's map or slots: the same keys, order, attributes and setter calls. */
    @Test
    fun spreadRestAndAssignCopyPlainObjects() {
        both("""var sym = Symbol('s'), show = o => Reflect.ownKeys(o).map(k => String(k) + '=' + o[k] + (Object.getOwnPropertyDescriptor(o, k).enumerable ? '' : '!')).join(),
              a = { x: 1, y: 2, z: 3 }, b = { x: 1, [sym]: 2 }, c = { x: 1 }, d = { get g() { return 7 }, x: 1 }, r = [];
            Object.defineProperty(c, 'h', { value: 5, enumerable: false }); Object.defineProperty(c, 'ro', { value: 6, enumerable: true });
            var cp = { ...a }; cp.x = 100; cp.n = 5; delete cp.y; var c2 = { ...c }; c2.ro = 8;
            class K { constructor() { this.p = 1 } m() {} } var k = { ...new K() }; var { x, ...rest } = a; var { [sym]: sv, ...r2 } = b;
            var big = {}; for (var i = 0; i < 40; i++) big['k' + i] = i; var bc = { ...big }; bc.k0 = -1; var del = { x: 1, y: 2, z: 3 }; delete del.y;
            r.push(show({ ...a }), show({ w: 0, x: 9, ...a, v: 4 }), show(a), show(cp), show({ ...b }), show(c2), show({ ...d }), show({ ...{ b: 1, 2: 'two', a: 3, 1: 'one' } }),
              show(k), Object.getPrototypeOf(k) === Object.prototype, show(rest), sv + show(r2), big.k0 + '/' + bc.k39 + '/' + Object.keys(bc).length, show({ ...del }),
              show({ ...[1, 2] }), show({ ...'ab' }), show({ ...null }), show({ ...new Proxy({ p: 1 }, {}) }), Object.isFrozen({ ...Object.freeze({ q: 1 }) }));
            r.join(' | ')""",
            "x=1,y=2,z=3 | w=0,x=1,y=2,z=3,v=4 | x=1,y=2,z=3 | x=100,z=3,n=5 | x=1,Symbol(s)=2 | x=1,ro=8 | g=7,x=1 | 1=one,2=two,b=1,a=3 | p=1 | true | y=2,z=3 | " +
            "2x=1 | 0/39/40 | x=1,z=3 | 0=1,1=2 | 0=a,1=b |  | p=1 | false")
        both("""var sym = Symbol('s'), show = o => Reflect.ownKeys(o).map(k => String(k) + '=' + o[k]).join(), a = { x: 1, y: 2, z: 3 }, r = [], log = [];
            var as = Object.assign({}, a); as.q = 1; as.x = 7; r.push(show(as), show(a), show(Object.assign({ x: 0 }, a, { x: 1, [sym]: 2 }, null, 'ab')));
            var src = { x: 1, y: 2, z: 3 }, t = { set x(v) { log.push('x=' + v); delete src.y; src.w = 9 }, set z(v) { log.push('z=' + v) } };
            Object.assign(t, src); r.push(log.join(), show(src));
            var ro = {}; Object.defineProperty(ro, 'x', { value: 1 }); try { Object.assign(ro, a) } catch (e) { r.push(e.name) }
            var pr = Object.assign({}, { ['__proto__']: Array.prototype }); r.push(pr instanceof Array, Object.keys(pr).length);
            var P1 = { set x(v) { log.push('P1.x=' + v) } }, o1 = Object.create(P1); o1.y = 1; Object.defineProperty(o1, 'x', { value: 5, writable: true, enumerable: true, configurable: true });
            r.push(show(Object.assign(Object.create(P1), o1)), log.join());
            var P2 = {}; Object.defineProperty(P2, 'x', { value: 0 }); var o2 = Object.create(P2); Object.defineProperty(o2, 'x', { value: 5, writable: true, enumerable: true, configurable: true });
            try { Object.assign(Object.create(P2), o2); r.push('no throw') } catch (e) { r.push(e.name) }
            r.push(show(Object.assign({}, { get g() { return 7 }, x: 1 })));
            r.join(' | ')""",
            "x=7,y=2,z=3,q=1 | x=1,y=2,z=3 | 0=a,1=b,x=1,y=2,z=3,Symbol(s)=2 | x=1,z=3 | x=1,z=3,w=9 | TypeError | true | 0 | y=1 | x=1,z=3,P1.x=5 | TypeError | g=7,x=1")
    }

    /** Class fields: constants installed at once, the others one by one through the transitions noted, on whatever object the parent returned. */
    @Test
    fun classFieldsAreDefinedInOrder() {
        both("""var show = o => Reflect.ownKeys(o).map(k => String(k) + '=' + (typeof o[k] === 'function' ? 'fn:' + o[k].name : o[k]) + (Object.getOwnPropertyDescriptor(o, k).writable ? '' : '!')).join(), r = [], log = [];
            class A { x = 1; y = 'two'; z; w = -1.5; n = null; t = true }
            class B { a = 1; b = this.a + 1; c = [this.b].length; ['d' + 1] = function () {}; e = () => this.a; a = 5 }
            class P { x = 1; #p = 2; y = 3; static s = 4; getP() { return this.#p } static has(o) { return #p in o } }
            class D extends A { q = this.x + 10; x = 'over' }
            class R { constructor(o) { return o } } class S extends R { f = 1; g = 2 }
            class E extends Array { len = this.length; tag = 'e' }
            var a1 = new A(), a2 = new A(); a2.x = 9; a2.extra = 1; delete a2.y; var b = new B(), p = new P(), d = new D();
            r.push(show(a1), show(a2), show(new A()), show(b), b.e(), show(p), p.getP(), P.has(p), P.has({}), P.s, show(d));
            var given = { g: 0, k: 1 }; r.push(show(new S(given)), given === new S(given), show(new S({})));
            try { new S(Object.freeze({})) } catch (e) { r.push(e.name) }
            try { new S(Object.preventExtensions({ f: 0, g: 0 })); r.push('ok') } catch (e) { r.push(e.name) }
            var ro = {}; Object.defineProperty(ro, 'f', { value: 0, configurable: false }); try { new S(ro) } catch (e) { r.push(e.name) }
            var px = new Proxy({}, { defineProperty(t, k, d) { log.push('def ' + String(k)); return Reflect.defineProperty(t, k, d) } }); new S(px); r.push(log.join());
            var e1 = new E(3); r.push(e1.len, e1.tag, e1.length, Object.keys(e1).join());
            class Pv { #a = 1; static twice(o) { return new (class extends R { #z = 1 })(o) } } class T2 extends R { #k = 1; static add(o) { new T2(o); try { new T2(o) } catch (e) { return e.name } } }
            r.push(T2.add({}));
            class O1 { v = 1 } class O2 extends O1 { } class O3 extends O1 { m = 2 } r.push(show(new O2()), show(new O3()), Object.getPrototypeOf(new O2()) === O2.prototype);
            function mk() { return class { k = 7; j = 8 } } var M1 = mk(), M2 = mk(); r.push(show(new M1()), show(new M2()), new M1() instanceof M2);
            r.join(' | ')""",
            "x=1,y=two,z=undefined,w=-1.5,n=null,t=true | x=9,z=undefined,w=-1.5,n=null,t=true,extra=1 | x=1,y=two,z=undefined,w=-1.5,n=null,t=true | a=5,b=2,c=1,d1=fn:d1,e=fn:e | 5 | x=1,y=3 | 2 | true | false | 4 | x=over,y=two,z=undefined,w=-1.5,n=null,t=true,q=11 | g=2,k=1,f=1 | true | f=1,g=2 | TypeError | ok | TypeError | def f,def g | 3 | e | 3 | len,tag | TypeError | v=1 | v=1,m=2 | true | k=7,j=8 | k=7,j=8 | false")
    }

    /** A for-of or a destructuring of an array reads its dense elements in place: changes of the array during the loop, holes, a replaced next or an added return are seen as before. */
    @Test
    fun arrayIterationReadsElementsInPlace() {
        both("""var r = [], run = f => { try { return f() } catch (e) { return e.name } };
            r.push(run(() => { var a = [1, 2, 3], o = []; for (var x of a) { o.push(x); if (x === 1) a.push(4) } return o.join() }));
            r.push(run(() => { var a = [1, 2, 3, 4], o = []; for (var x of a) { o.push(x); if (x === 2) a.length = 2 } return o.join() }));
            r.push(run(() => { var a = [1, , 3], o = []; Array.prototype[1] = 'proto'; try { for (var x of a) o.push(x) } finally { delete Array.prototype[1] } return o.join() }));
            r.push(run(() => { var a = [1, 2, 3], o = []; for (var x of a) { o.push(x); if (x === 1) a[100000] = 'far' } return o.length + ':' + o[1] + ':' + o[o.length - 1] }));
            r.push(run(() => { var a = [1, 2, 3], o = []; for (var x of a) { o.push(x); if (x === 1) Object.defineProperty(a, 1, { get() { return 'g' } }) } return o.join() }));
            r.push(run(() => { var a = [1, 2, 3], o = []; for (var x of a) { o.push(x); if (x === 2) a.splice(0, 1) } return o.join() }));
            r.push(run(() => { var a = [1, 2, 3], o = []; for (var x of a) { o.push(x); a.shift() } return o.join() + '/' + a.join() }));
            r.push(run(() => { var a = [3, 1, 2], o = []; for (var x of a) { if (x === 1) continue; o.push(x); if (x === 2) break } for (var y of a) o.push(y); return o.join() }));
            r.push(run(() => { var a = [1, 2], o = []; outer: for (var x of a) for (var y of a) { if (y === 2) continue outer; o.push(x + '' + y) } return o.join() }));
            r.push(run(() => { var a = [1, 2, 3]; for (var x of a) if (x === 2) throw new RangeError('x') }));
            r.push(run(() => { var a = [5, 6, 7], [p, , q, z] = a, [h, ...t] = a; return [p, q, z, h, t.join()].join() }));
            r.push(run(() => { var a = [1, 2, 3], it = a[Symbol.iterator](), o = []; it.next(); for (var x of it) o.push(x); return o.join() }));
            r.push(run(() => { var a = [1, 2, 3], o = [], n = Object.getPrototypeOf([][Symbol.iterator]()).next, c = 0; try { Object.getPrototypeOf([][Symbol.iterator]()).next = function () { c++; return n.call(this) };
              for (var x of a) o.push(x) } finally { Object.getPrototypeOf([][Symbol.iterator]()).next = n } for (var y of a) o.push(y); return o.join() + '/' + c }));
            r.push(run(() => { var a = [1, 2, 3], o = [], log = []; var proto = Object.getPrototypeOf([][Symbol.iterator]()); proto.return = function () { log.push('ret'); return {} };
              try { for (var x of a) { o.push(x); break } } finally { delete proto.return } for (var y of a) { o.push(y); break } return o.join() + '/' + log.join() }));
            r.push(run(() => { class S extends Array {} var a = S.of(1, 2), o = []; for (var x of a) o.push(x); a[Symbol.iterator] = function* () { yield 9 }; for (var x of a) o.push(x); return o.join() }));
            r.push(run(() => { var s = 0, a = []; for (var i = 0; i < 3000; i++) a.push(i % 7 ? i : i + 0.5); for (var k = 0; k < 40; k++) for (var x of a) s += x; return s }));
            r.push(run(() => { var o = [], a = ['a', 1, null, undefined, {}, [2]]; for (var k = 0; k < 2000; k++) for (var x of a) if (k === 1999) o.push(typeof x); return o.join() }));
            r.push(run(() => new Set([1, 2, 2, 3]).size + [...[1, , 3]].length + Array.from([4, 5]).join() + Math.max(...[1, 9, 3])));
            r.join(' | ')""",
            "1,2,3,4 | 1,2 | 1,proto,3 | 100001:2:far | 1,g,3 | 1,2 | 1,3/3 | 3,2,3,1,2 | 11,21 | RangeError | 5,7,,5,6,7 | 2,3 | 1,2,3,1,2,3/4 | 1,1/ret | 1,2,9 | 179948580 | string,number,object,undefined,object,object | 64,59")
    }

    /** Derived constructors: the result and its checks, new.target's prototype, a parent replaced or not a constructor. */
    @Test
    fun derivedConstructionKeepsItsChecks() {
        both("""var r = [], run = f => { try { return f() } catch (e) { return e.name } };
            class A { constructor(x) { this.x = x; this.nt = new.target.name } f() { return this.x } }
            class B extends A { constructor(x) { super(x); this.y = 1 } f() { return super.f() + this.y } }
            class C extends B { } class D extends A { constructor() { return { own: 1 } } } class E extends A { constructor() { } }
            class F extends A { constructor() { super(1); return 5 } } class G extends A { constructor() { super(1); super(2) } }
            class H extends A { constructor() { var t = () => super(7); t(); this.z = this.x } }
            class I extends A { constructor() { super(1); return undefined } } class J extends A { constructor(o) { return o } }
            function OldBase(x) { this.x = x } OldBase.prototype.g = function () { return 'g' + this.x }; class K extends OldBase { constructor() { super(3); } }
            class L extends Array { constructor() { super(2); this.tag = 't' } } class M extends null { constructor() { return Object.create(M.prototype) } }
            function NT() { } NT.prototype = { nt: 1 };
            for (var i = 0; i < 3000; i++) { new B(i); new C(i) }
            var b = new B(4), c = new C(5);
            r.push(b.f(), b.nt, Object.getPrototypeOf(b) === B.prototype, c.f(), c.nt, Object.getPrototypeOf(c) === C.prototype, Object.keys(c).join());
            r.push(run(() => JSON.stringify(new D())), run(() => new E()), run(() => new F()), run(() => new G()), run(() => new H().z), run(() => new I().x), run(() => new J(7)), run(() => new J(b) === b));
            r.push(run(() => new K().g()), run(() => { var l = new L(); return l.length + l.tag + Array.isArray(l) }), run(() => new M() instanceof M));
            r.push(run(() => { var o = Reflect.construct(B, [9], NT); return o.nt + ':' + o.x + ':' + o.y + ':' + (Object.getPrototypeOf(o) === NT.prototype) }));
            r.push(run(() => { var o = Reflect.construct(A, [9], B); return o.nt + ':' + (o instanceof B) + ':' + o.y }));
            r.push(run(() => { function P() { } P.prototype = 5; var o = Reflect.construct(A, [1], P); return Object.getPrototypeOf(o) === Object.prototype }));
            r.push(run(() => { class Q extends A { } Object.setPrototypeOf(Q, OldBase); var q = new Q(8); return q.x + ':' + q.nt + ':' + (q instanceof A) }));
            r.push(run(() => { class R extends A { } Object.setPrototypeOf(R, null); return new R() }), run(() => { class S extends A { } Object.setPrototypeOf(S, () => 1); return new S() }));
            r.push(run(() => { var saved = B.prototype.constructor; class T extends B { constructor() { super(1) } } T.prototype = {}; return Object.getPrototypeOf(new T()) === T.prototype }));
            r.push(run(() => { function U() { } var o1 = new U(); U.prototype = { n: 2 }; var o2 = new U(); return (o1.n === undefined) + ':' + o2.n }));
            r.join(' | ')""",
            "5 | B | true | 6 | C | true | x,nt,y | {\"own\":1} | ReferenceError | TypeError | ReferenceError | 7 | 1 | TypeError | true | g3 | 2ttrue | true | NT:9:1:true | B:true:undefined | true | 8:undefined:true | TypeError | TypeError | true | true:2")
    }

    /** super.name read through its site's cache: getters get this, methods and prototypes replaced, missing keys, a proxy as the prototype. */
    @Test
    fun superPropertiesKeepTheirReceiver() {
        both("""var r = [], log = [], run = f => { try { return f() } catch (e) { return e.name } };
            class A { constructor(x) { this.x = x } f() { return this.x } get g() { return 'A.g:' + this.x } static s() { return 'A.s:' + this.name } set v(q) { log.push('A.v=' + q + '@' + this.x) } }
            class B extends A { f() { return super.f() + 1 } get g() { return 'B>' + super.g } static s() { return 'B>' + super.s() } h() { return super.missing } k() { return typeof super.f }
              m() { super.v = 5; return super.x } c(n) { return super[n]() } t() { var a = () => super.f() * 10; return a() } }
            class C extends B { f() { return super.f() + 100 } }
            var o = { __proto__: { p() { return 'proto.p:' + this.tag } }, tag: 'o', p() { return 'o>' + super.p() } };
            var b = new B(1), c = new C(2), s = 0;
            for (var i = 0; i < 4000; i++) { s += b.f() + c.f(); b.g; B.s(); o.p(); b.t() }
            r.push(s, b.f(), c.f(), b.g, c.g, B.s(), C.s(), b.h(), b.k(), b.m(), log.join(), b.c('f'), b.t(), o.p());
            var of = A.prototype.f; A.prototype.f = function () { return this.x * 1000 }; r.push(b.f(), c.f()); A.prototype.f = of; r.push(b.f());
            Object.setPrototypeOf(B.prototype, { f() { return 'other' }, get g() { return 'og' } }); r.push(b.f(), b.g, c.f()); Object.setPrototypeOf(B.prototype, A.prototype); r.push(b.f(), c.f());
            Object.defineProperty(A.prototype, 'f', { get() { return () => 'getter:' + this.x }, configurable: true }); r.push(b.f(), c.f());
            delete A.prototype.f; r.push(run(() => b.f())); A.prototype.f = of; r.push(b.f());
            Object.setPrototypeOf(o, null); r.push(run(() => o.p()));
            var m2 = { __proto__: new Proxy({}, { get(t, k, rc) { return () => String(k) + ':' + (rc === m2) } }), q() { return super.zz() } }; r.push(m2.q());
            r.join(' | ')""",
            "420000 | 2 | 103 | B>A.g:1 | B>A.g:2 | B>A.s:B | B>A.s:C |  | function |  | A.v=5@1 | 1 | 10 | o>proto.p:o | 1001 | 2101 | 2 | other1 | B>og | other1100 | 2 | 103 | getter:11 | getter:21100 | TypeError | 2 | TypeError | zz:true")
    }

    /** A return through finally leaves the scopes it is in: the block runs in the one its statement is in. */
    @Test
    fun finallyRunsInItsOwnScopeAfterReturn() {
        both("""var r = [];
            r.push((() => { let a = 1, b = 2, c = 3; const g = () => a + b + c; try { if (a) return a + g(); const f = () => g; f(); } finally { c--; r.push(g()); } })());
            r.push((() => { let a = 1, c = 3; const g = () => a + c; try { const f = () => a; return f(); } catch (e) { return e } finally { c--; r.push(g()); } })());
            r.push((() => { let a = 1; const out = []; for (let i = 0; i < 3; i++) { const h = () => i; try { for (let j = 0; j < 3; j++) { const k = () => i + j;
              try { if (j == 1) return out.join() + k() + h() } finally { a += k(); out.push('in' + a); } } } finally { a += h() + 1; r.push('out' + a + out.join()); } } })());
            r.push((() => { const o = []; function* gen() { let x = 5; const h = () => x; try { const y = 7, i = () => y; yield i(); } finally { x++; o.push(h()); } }
              for (const v of gen()) { o.push(v); break } return o.join() })());
            r.push((() => { let n = 0; class A {} class B extends A { constructor() { super(); const s = () => this; try { const q = 4, p = () => q; return } finally { n++; s().y = n } } } return new B().y })());
            r.push(new Function('o', 'var d = 5; var g = function () { return d }; with (o) { try { let q = 1; var h = function () { return q + d }; with ({ e: 2 }) { return h() + e } } finally { d++; o.p = g() + p } }')(r.o = { p: 100 }), r.o.p);
            r.join(' | ')""",
            "5 | 7 | 3 | 1 | out3in1,in2 | in110 | 7,6 | 1 | 8 | 106")
    }

    /** A generator returned to in the middle of an expression drops what the expression had on the stack before finally. */
    @Test
    fun returnFromTheMiddleOfAnExpressionRunsFinally() {
        both("""var r = [];
            function drive(it) { var x = it.next(), c = 0; while (!x.done && c++ < 100) x = it.return(5); r.push(c + ':' + x.value); }
            drive((function* (n) { var s = 1; for (var k = 0; k < n; k++) { try { s += yield k } finally { s += 0.5; continue } } return s })(50));
            drive((function* (n) { var s = 1; for (var k = 0; k < n; k++) { try { s += [1, 2, k, yield k].length } finally { s += 0.5; if (k < n - 1) continue } } return s })(50));
            function* inner(n) { try { yield n } finally { r.push(n) } }
            drive((function* (n) { while (n-- > 0) try { [n, yield* inner(n)].length } finally { continue } return 'end' })(3));
            drive((function* () { try { return Math.max(1, yield 1) } finally { r.push('f') } })());
            r.join(' | ')""",
            "50:26 | 50:5 | 2 | 1 | 0 | 3:end | f | 1:5")
    }

    @Test
    fun parsedNumbersAreThemselves() = NeonEngine.builder().build().newContext().use { c ->
        assertEquals("true,-1,1023,1024,-1024,-1025,123456789012345,-0.5,1,0", c.eval("""
            const v = JSON.parse('[-0, -1, 1023, 1024, -1024, -1025, 123456789012345, -0.5, 1, 0]');
            [Object.is(v[0], -0) && !Object.is(v[9], -0), ...v.slice(1)].join()""").toString())
    }
}
