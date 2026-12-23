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
}
