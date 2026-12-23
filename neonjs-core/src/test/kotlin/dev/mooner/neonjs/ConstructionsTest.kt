package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Objects made by `new` in place (IrBuilder.newInstance), where something first takes them or not at all (MadeObjects). */
class ConstructionsTest {
    @Test
    fun asTheInterpreter() = Programs.assertAsTheInterpreter("constructions.js", 68)

    private val classes = "class P { x = 0; #n = 1; constructor(x, y) { this.x = x; this.y = y } get n() { return this.#n } sum() { return this.x + this.y } } " +
        "class Q extends P { z = 3; constructor(x) { super(x, 1); this.w = 2 } } " +
        "class R extends P { constructor(x) { super(x, 2) } } "

    private fun ir(f: String, call: String) = Programs.ir(classes + f, "f", call)

    /** The instructions from the first loop header on. */
    private fun loop(ir: String) = ir.substring(ir.indexOf(" loop\n"))

    private fun String.count(op: String) = lines().count { op in it && "virtual" !in it }

    @Test
    fun anObjectOnlyReadIsNotMade() {
        for (k in listOf("new P(i, 1).x", "new P(i, 1).sum()", "new P(i, 1).n", "new Q(i).w", "new R(i).sum()")) {
            val ir = ir("function f(n) { var s = 0; for (var i = 0; i < n; i++) s += $k; return s }", "f(20)")
            assertEquals(0, ir.count("NewInstance") + ir.count("NewThis") + ir.count("AddSlot") + ir.count("NEW"), "$k\n$ir")
            // what it relies on is checked once
            assertEquals(0, loop(ir).count("Check") + loop(ir).count("CtorProto"), "$k\n$ir")
        }
    }

    @Test
    fun writesAreValues() {
        val ir = ir("function f(n) { var s = 0; for (var i = 0; i < n; i++) { var p = new P(i, 1); p.x += 2; p.y = p.x * 2; s += p.y } return s }", "f(20)")
        assertEquals(0, ir.count("NewInstance") + ir.count("Slot") - ir.count("LoadGlobalSlot"), ir)
    }

    /** All its properties at once, after every check on the way. */
    @Test
    fun anObjectReturnedIsMadeLast() {
        val ir = ir("function f(a) { return new Q(a) }", "f(20)").lines().map { it.trim() }
        val at = ir.indexOfFirst { "NewInstance" in it }
        assertTrue(at > 0 && ir[at + 1].startsWith("AddSlots") && ir[at + 2].startsWith("Return"), ir.joinToString("\n"))
        assertTrue(ir.subList(at, ir.size).none { "Check" in it }, ir.joinToString("\n"))
    }

    /** Where one way gives it away and the other does not, only that way makes it. */
    @Test
    fun anObjectGivenAwaySometimesIsMadeThere() {
        val ir = ir("var kept = []; function f(a) { var p = new P(a, 1); if (a > 100) { encodeURI(p); return 1 } return p.x }", "f(20)")
        val blocks = ir.split(Regex("\n(?=B)"))
        assertEquals(1, blocks.count { "NewInstance" in it }, ir)
        assertTrue(blocks.single { "NewInstance" in it }.let { "CALL" in it || "encodeURI" in it }, ir)
    }

    /** One made before a loop that writes it is made, and so is one that is one of two. */
    @Test
    fun anObjectOfSeveralStatesIsMade() {
        val written = ir("function f(n) { var p = new P(0, 1); for (var i = 0; i < n; i++) p.x += i; return p.x }", "f(20)")
        assertEquals(1, written.count("NewInstance"), written)
        val either = ir("function f(a) { var p = a % 2 ? new P(a, 1) : new P(a, 2); return p.x + p.y }", "f(w)")
        assertEquals(2, either.count("NewInstance"), either)
    }

    /** What instances start with may change after the code was compiled; every exit makes the objects it holds once. */
    @Test
    fun exitsMakeWhatTheyHold() = Programs.context(ExecutionMode.ADAPTIVE, 8).use { ctx ->
        val r = ctx.eval("""
            $classes
            function f(v, i) { var p = new P(i, 1), q = p; var t = v.k; q.x = t; return [p === q, p instanceof P, p.x, p.y, p.n, Object.keys(p).join()].join() }
            for (var i = 0; i < 300; i++) f({ k: i }, i);
            var out = [f({ k: 'a' }, 1), f({ z: 1, k: 'b' }, 2)];
            P.prototype.extra = 1;
            out.push(f({ k: 3 }, 3), new P(1, 2).extra);
            Object.defineProperty(P.prototype, 'y', { set(v) { this._y = v }, get() { return 'got' + this._y }, configurable: true });
            out.push(f({ k: 4 }, 4));
            out.join(';')
        """).asString()
        assertEquals("true,true,a,1,1,x,y;true,true,b,1,1,x,y;true,true,3,1,1,x,y;1;true,true,4,got1,1,x,_y", r)
    }
}
