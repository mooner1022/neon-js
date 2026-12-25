package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Private elements in the slots of the objects that have them (vm.PrivateElements). */
class PrivateElementsTest {
    @Test
    fun asTheInterpreter() = Programs.assertAsTheInterpreter("private-elements.js", 60)

    private val cls = "class A { #x = 1; #n = 0.5; #m(v) { return v + this.#x } sum(n) { var s = 0; for (var i = 0; i < n; i++) s += this.#x; return s } " +
        "add(v) { this.#n += v } call(v) { var r = this.#m(v); return r } get #g() { return 1 } g() { return this.#g } }"

    /** A field is read from its slot, and in a loop the checks are made before it. */
    @Test
    fun aFieldIsASlot() {
        val sum = Programs.ir(cls, "A.prototype.sum", "new A().sum(9)")
        assertFalse("GET_PRIVATE" in sum, sum)
        val loop = sum.substringAfter(" loop\n")
        assertTrue("CheckIs" in sum && "CheckIs" !in loop && "LoadSlot" !in loop, sum)
        val add = Programs.ir(cls, "A.prototype.add", "new A().add(w / 3)")
        assertTrue(("StoreSlot" in add || "CellStore" in add) && "PUT_PRIVATE" !in add, add)
    }

    @Test
    fun aMethodIsCalledInPlace() {
        val ir = Programs.ir(cls, "A.prototype.call", "new A().call(w)")
        assertTrue("PrivateMethod" in ir && "CALL" !in ir, ir)
        // (an accessor runs code: the instruction)
        assertTrue("GET_PRIVATE" in Programs.ir(cls, "A.prototype.g", "new A().g()"))
    }

    /** Nothing that lists or copies an object's properties sees them, whatever way it takes. */
    @Test
    fun nothingListsThem() = Programs.context(ExecutionMode.ADAPTIVE, 8).use { ctx ->
        val r = ctx.eval("""
            class P { #a = 1; b = 2; #c() {} static has(o) { return #a in o || #c in o } }
            var bad = [], ways = {
                spread: o => ({ ...o }), assign: o => Object.assign({}, o), same: o => Object.assign(Object.create(P.prototype), o),
                rest: o => { var { ...r } = o; return r }, entries: o => Object.fromEntries(Object.entries(o)), json: o => JSON.parse(JSON.stringify(o)),
                descriptors: o => Object.defineProperties({}, Object.getOwnPropertyDescriptors(o)), create: o => Object.create(o), forIn: o => { var r = {}; for (var k in o) r[k] = o[k]; return r },
            };
            for (var i = 0; i < 40; i++) for (var w in ways) {
                var o = new P; if (i % 3 == 1) o.d = i; if (i % 3 == 2) delete o.b;
                var c = ways[w](o);
                if (P.has(c) || Object.keys(c).some(k => typeof k !== 'string') || c.b !== o.b || c.d !== o.d) bad.push(w);
                if (Reflect.ownKeys(o).join() !== Object.keys(o).join()) bad.push('keys');
            }
            bad.join()
        """)
        assertEquals("", r.asString())
    }
}
