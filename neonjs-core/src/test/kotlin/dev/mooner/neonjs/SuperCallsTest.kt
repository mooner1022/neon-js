package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Constructors of classes whose parents are derived classes too, built in place (IrBuilder.superCall). */
class SuperCallsTest {
    @Test
    fun asTheInterpreter() = Programs.assertAsTheInterpreter("supers.js", 40, 6, 110)

    /** Node.js 24's results. */
    @Test
    fun asNode() {
        val source = javaClass.getResource("/supers.js")!!.readText()
        val expected = javaClass.getResource("/supers.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() }.trimEnd('\n'))
    }

    private val classes = "class A { constructor(x) { this.a = x } } class B extends A { constructor(x) { super(x); this.b = 1 } } " +
        "class C extends B { constructor(x) { super(x); this.c = 2 } } class D extends C { constructor(x) { super(x); this.d = 3 } } "

    /** All of them in one body, the object made once with all its properties. */
    @Test
    fun inPlace() {
        val ir = Programs.ir(classes + "function f(x) { return new D(x) }", "f", "f(1)")
        assertFalse("SUPER_CALL" in ir || "PUT_PROP" in ir || "DERIVED_RETURN" in ir, ir)
        assertTrue("AddSlots" in ir && ir.lines().count { "= NewInstance" in it } == 1, ir)
    }

    /** new.target of each is the class made, in an arrow function's super() too. */
    @Test
    fun newTargetOfAll() {
        val ir = Programs.ir("class A { constructor() { this.t = 1 } } class B extends A { constructor() { super(); this.n = new.target } } " +
            "class C extends B { constructor() { super(); this.m = new.target } } function f() { return new C() }", "f", "f()")
        assertFalse("SUPER_CALL" in ir || "LOAD_NEW_TARGET" in ir, ir)
    }

    /** The classes are each context's own; the code is the engine's. */
    @Test
    fun byContext() {
        val engine = NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(120).backgroundCompilation(false).optimizingTier(true).console(null).build()
        engine.newContext().use { a ->
            engine.newContext().use { b ->
                val f = engine.compile(classes + "function f(x) { return new D(x) } for (var i = 0; i < 300; i++) f(i)")
                for (c in arrayOf(a, b)) c.eval(f)
                a.eval("B.prototype.of = 'a'; Object.setPrototypeOf(C, class extends A { constructor(x) { super(x * 2); this.other = 1 } })")
                b.eval("B.prototype.of = 'b'")
                val shown = "(o => JSON.stringify(o) + o.of + (o instanceof B) + (Object.getPrototypeOf(o) === D.prototype))(f(4))"
                assertEquals("{\"a\":8,\"other\":1,\"c\":2,\"d\":3}atruetrue", a.eval(shown).toString())
                assertEquals("{\"a\":4,\"b\":1,\"c\":2,\"d\":3}btruetrue", b.eval(shown).toString())
            }
        }
    }
}
