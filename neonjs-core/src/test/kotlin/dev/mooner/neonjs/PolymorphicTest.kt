package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Properties and calls of objects of several layouts at one place: caches of several entries, compiled in place. */
class PolymorphicTest {
    @Test
    fun program() = Programs.assertAsTheInterpreter("polymorphic.js", 100, 6, 40, 1000)

    /** Reads, writes and calls are made in place for as many layouts and functions as the caches and the feedback hold. */
    @Test
    fun inPlace() {
        val src = "var l = []; for (let k = 0; k < 4; k++) { let C = class { constructor() { this['q' + k] = 0; this.v = k; } }; " +
            "C.prototype.m = [function () { return this.v; }, function (x) { return x; }, function () { return 1; }, function (x) { return x + this.v; }][k]; l.push(new C()); }"
        val access = Programs.ir("$src function f(o) { o.v = o.v + 1; }", "f", "for (var o of l) f(o)")
        assertTrue("LoadSlots" in access && "StoreSlots" in access, access)
        assertFalse("GET_PROP" in access || "PUT_PROP" in access, access)
        val call = Programs.ir("$src function f(o) { return o.m(2); }", "f", "for (var o of l) f(o)")
        assertEquals(4, call.lines().count { "InlineEnter" in it }, call)
        assertFalse(" CALL" in call, call)
    }
}
