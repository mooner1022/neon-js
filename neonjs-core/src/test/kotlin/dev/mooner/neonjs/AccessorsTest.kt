package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Getters and setters compiled in place, and `prototype` objects made when first read (Rt.closurePrototype). */
class AccessorsTest {
    @Test
    fun asTheInterpreter() = Programs.assertAsTheInterpreter("accessors.js", 90)

    private val cls = "class A { constructor() { this.x = 1.5 } get dbl() { return this.x * 2 } set dbl(v) { this.x = v / 2 } " +
        "twice() { var d = this.dbl; return d + 1 } put(v) { return this.dbl = v } }"

    @Test
    fun aGetterIsInPlace() {
        val ir = Programs.ir(cls, "A.prototype.twice", "new A().twice()")
        assertTrue("Accessor" in ir && "InlineEnter" in ir && "GET_PROP" !in ir && "MUL" in ir, ir)
    }

    @Test
    fun aSetterIsInPlace() {
        val ir = Programs.ir(cls, "A.prototype.put", "new A().put(w)")
        assertTrue("Accessor 1" in ir && "PUT_PROP" !in ir && "DIV" in ir, ir)
    }

    /** What the code in place throws has the accessor's frame. */
    @Test
    fun aGettersErrorNamesIt() = Programs.context(ExecutionMode.ADAPTIVE, 8).use { ctx ->
        val r = ctx.eval("""
            var o = { get boom() { return this.none.x } };
            function read() { var v = o.boom; return v }
            var s; for (var i = 0; i < 300; i++) try { read() } catch (e) { s = e.stack }
            s
        """).asString()
        val lines = r.lines().map { it.trim() }
        val at = lines.indexOfFirst { "boom" in it && it.startsWith("at") }
        assertTrue(at >= 0 && "read" in lines[at + 1], r)
    }

    /** A function never asked for its `prototype` has made none; the first that asks gets the object all others get. */
    @Test
    fun aPrototypeIsMadeOnce() = Programs.context(ExecutionMode.ADAPTIVE, 8).use { ctx ->
        val r = ctx.eval("""
            var bad = 0;
            for (var i = 0; i < 400; i++) {
                var f = i % 2 ? function () {} : (() => { 'use strict'; return function () {} })(), g = f;
                if (i % 3 === 0) f.extra = i;
                if (i % 5 === 0) Object.defineProperty(f, 'name', { value: 'n' });
                var p = f.prototype;
                if (p !== g.prototype || p !== Object.getOwnPropertyDescriptor(f, 'prototype').value || p.constructor !== f || !(new f() instanceof f)) bad++;
            }
            bad
        """)
        assertEquals(0, r.asInt())
    }
}
