package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** `instanceof` through its site's caches (InstanceOfSite), and in place (JsIr.INSTANCE_OF). */
class InstanceOfTest {
    @Test
    fun asTheInterpreter() = Programs.assertAsTheInterpreter("instanceof.js", 39)

    private val classes = "class A { } class B extends A { constructor(x) { super(); this.x = x } } "

    /** Its right operand is looked at once, and the answer for an object that is the same in every pass is, too. */
    @Test
    fun aLoopAsksOnce() {
        val ir = Programs.ir(classes + "function f(v, n) { var s = 0; for (var i = 0; i < n; i++) if (v instanceof A) s++; return s }", "f", "f(new B(1), 9)")
        assertTrue("InstanceOf" in ir && "INSTANCEOF" !in ir, ir)
        val loop = ir.substring(ir.indexOf(" loop\n"))
        assertFalse("InstanceOf" in loop || "Check" in loop || "LoadSlot" in loop, ir)
    }

    /** An object made for the question alone is not made. */
    @Test
    fun aNewObjectIsNotMadeForIt() {
        val ir = Programs.ir(classes + "function f(i) { return new B(i) instanceof A }", "f", "f(9)")
        assertTrue("InstanceOf" in ir && "NewInstance" !in ir && "NewThis" !in ir, ir)
    }

    /** Its handler or its prototype something else than a value: asked as the specification does. */
    @Test
    fun whatIsNoPlainFunctionIsAsked() {
        val ir = Programs.ir("class E { static [Symbol.hasInstance](n) { return n > 1 } } function f(i) { return i instanceof E }", "f", "f(9)")
        assertTrue("INSTANCEOF" in ir, ir)
    }
}
