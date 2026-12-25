package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** `arguments`, as an object and where none is made (FnInfo.plainArguments). */
class ArgumentsTest {
    /** A function declared by a parameter's name is that parameter's value, which the arguments object is mapped to. */
    @Test
    fun functionNamedAsAParameter() {
        val js = """(function () {
            function f(a) { function a() { } var x = arguments; return typeof x[0] + x.length }
            function g(a, b) { function b() { } var x = arguments; b = 'b'; x[0] = 'a'; return a + typeof b + x[1] + x.length }
            return [f(1), f(), g(1, 2), g(1)].join() })()"""
        for (mode in arrayOf(ExecutionMode.INTERPRETER, ExecutionMode.COMPILED)) {
            assertEquals("function1,undefined0,astringb2,astringundefined1", Programs.context(mode, 1).use { it.eval(js).asString() })
        }
    }

    @Test
    fun asTheInterpreter() = Programs.assertAsTheInterpreter("arguments.js", 78)

    private fun flags(src: String): Boolean = Programs.context(ExecutionMode.INTERPRETER, 1).use {
        val code = (it.eval("($src)").raw as dev.mooner.neonjs.vm.JSClosure).code.code
        var pc = 0
        while (pc < code.size) {
            if (code[pc] == dev.mooner.neonjs.compiler.Op.CREATE_ARGUMENTS) return false
            pc += dev.mooner.neonjs.compiler.Op.length(code, pc)
        }
        true
    }

    /** What is read of `arguments` alone needs no object; what may see one, or change a parameter through it, does. */
    @Test
    fun withoutAnObject() {
        for (f in arrayOf("function () { return arguments.length + arguments[0] }", "function (a) { return arguments[a] }", "function () { return f.apply(this, arguments) }",
            "function () { return f(1, ...arguments) }", "function (a) { 'use strict'; a = 1; return f.apply(null, arguments) }", "function (a, b = 1) { a = 2; return arguments[0] }")) assertTrue(flags(f), f)
        for (f in arrayOf("function () { return arguments }", "function (a) { a = 1; return arguments[0] }", "function (a) { return f.apply(null, arguments) }", "function () { arguments[0] = 1 }",
            "function () { return () => arguments[0] }", "function () { return arguments[0]() }", "function () { return f.apply(null, arguments, arguments) }", "function () { return f(arguments) }",
            "function () { arguments.length++ }", "function () { delete arguments[0] }", "function () { return arguments.callee }", "function (a) { function a() {} return arguments[0] }",
            "function () { return eval('arguments') }", "function () { return arguments?.length }", "function* () { return arguments[0] }")) assertFalse(flags(f), f)
    }

    /** Passed on in a body built in place, they are the caller's values: no call, no array, no `arguments`. */
    @Test
    fun passedOn() {
        val add = "function add(a, b) { return a + b } class A { constructor(a) { this.a = a } } class B extends A { constructor() { super(...arguments) } }"
        for ((inner, warm) in arrayOf("return add.apply(this, arguments)" to "", "return add(...arguments)" to "", "return arguments[0] + arguments[1]" to "", "return arguments.length > 2 ? add(1, 2) : arguments[1]" to "",
            "return new B(...arguments).a" to "")) {
            val ir = Programs.ir("$add; function g() { $inner } function f(k) { return g(k, 1) $warm }", "f", "f(w)")
            assertFalse(Regex("CALL|NEW |SPREAD|Args|Branch").containsMatchIn(ir), "$inner\n$ir")
        }
    }
}
