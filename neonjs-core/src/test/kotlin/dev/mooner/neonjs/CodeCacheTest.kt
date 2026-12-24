package dev.mooner.neonjs

import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

/** `new Function` and indirect `eval` of the same text again run the code already compiled (dev.mooner.neonjs.vm.CodeCache). */
class CodeCacheTest {
    /** Each evaluation gives what a new compilation of the text would: the results are Node.js's. */
    @Test
    fun evaluationsAreIndependent() {
        val src = """
            var log = [], kinds = [Function, (function* () {}).constructor, (async () => 1).constructor, (async function* () {}).constructor], e = eval;
            class Sub extends Function {}
            for (var i = 0; i < 4; i++) {
                var f = new Function('a', 'b = 2', 'this.n = a; return a + b'), g = new Function('a', 'b = 2', 'this.n = a; return a + b');
                f.own = i;
                log.push(f !== g, g.own, f.prototype !== g.prototype, f.name, f.length, f.toString() === g.toString(), new f(i).n, f(i), new g(i) instanceof f);
                // the parameters and the body are apart: the same text cut elsewhere is another function
                log.push(new Function('a', 'return [a]')(i)[0], new Function('return arguments.length')(1, 2), Function('a,b', 'return b')(1, i), Function('a', 'b', 'return a')(i, 1));
                var tag = s => s, t = () => new Function('t', 'return t`x`;'), h = t();
                log.push(h(tag) === h(tag), h(tag) === t()(tag), e('(s => s)`y`') === e('(s => s)`y`'));
                for (var k of kinds) { var made = k('return 1'); log.push(Object.getPrototypeOf(made) === k.prototype, made.constructor === k); }
                log.push(new Sub('return 5') instanceof Sub, new Sub('return 5')(), new Function('return 5') instanceof Sub);
                try { new Function('return +'); } catch (x) { log.push(x instanceof SyntaxError); }
                try { new Function('/*', '*/){'); } catch (x) { log.push(x instanceof SyntaxError); }
                try { new Function('throw new TypeError(arguments[0])')(i); } catch (x) { log.push(x.name + x.message); }
                log.push(e('var ev = typeof ev === "undefined" ? 1 : ev + 1; let l = 1; l++; function ef() { return l } ev'), ef(), delete globalThis.ev && i < 3 ? typeof ev : 'kept');
                log.push(e('({ re: /x/g, f() {} })') !== e('({ re: /x/g, f() {} })'), new Function('return /x/g')() !== new Function('return /x/g')(), e('class A { static c = (globalThis.count = (globalThis.count || 0) + 1) }; A.c'));
                log.push(new Function('s', 'with (s) return v')({ v: i }), new Function('"use strict"; return this')(), new Function('return typeof this')());
            }
            log.join(' ')"""
        val round = { i: Int ->
            "true  true anonymous 1 true $i ${i + 2} false $i 2 $i $i true false false true true true true true true true true true 5 false true true TypeError$i 1 2 ${if (i < 3) "undefined" else "kept"} true true ${i + 1} $i  object"
        }
        for (mode in ExecutionMode.entries) Programs.context(mode, 3).use { c ->
            assertEquals((0 until 4).joinToString(" ") { round(it) }, c.eval(src).asString(), "$mode")
        }
    }

    @Test
    fun theSameTextIsCompiledOnce() {
        Programs.context(ExecutionMode.ADAPTIVE, 10, false).use { c ->
            fun code(src: String) = (c.eval(src).raw as JSClosure).code
            c.eval("for (var i = 0; i < 30; i++) new Function('a', 'return a * 3')(i)")
            assertNotNull(code("new Function('a', 'return a * 3')").compiled)
            c.eval("var e = eval; for (var i = 0; i < 3; i++) e('(a => a - 1)')")
            assertSame(code("e('(a => a - 1)')"), code("e('(a => a - 1)')"))
            // texts used once, and more than are kept
            c.eval("for (var i = 0; i < 500; i++) new Function('return ' + i)(); for (var i = 0; i < 500; i++) if (new Function('return ' + i)() !== i) throw i")
        }
    }
}
