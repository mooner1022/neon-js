package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/** Array.prototype.join, which reads a dense array's elements directly. */
class ArrayJoinTest {
    private fun assertJoins(expected: String, code: String) = NeonEngine.create().newContext().use { assertEquals(expected, it.eval(code).asString(), code) }

    @Test
    @Timeout(20)
    fun arraysMadeLong() {
        assertJoins("RangeError: Invalid string length", "try { new Array(4294967295).join() } catch (e) { String(e) }")
        assertJoins("0", "String(new Array(4294967295).join('').length)")
        assertJoins("199999999", "String(new Array(200000000).join().length)")
    }

    @Test
    fun holes() {
        assertJoins("abababab|1--3--|,,0,0,a,1,2,[object Object],true,5", "[new Array(5).join('ab'), [1, , 3, , ,].join('-'), [null, undefined, 0, -0, 'a', [1, [2]], {}, true, 5n].join()].join('|')")
        assertJoins("1,,proto,4|,,proto,", "Array.prototype[2] = 'proto'; [1, , , 4].join() + '|' + new Array(4).join()")
        assertJoins("1,got,3", "var a = [1, , 3]; Object.defineProperty(a, 1, { get() { return 'got'; } }); a.join()")
    }

    /** Elements converted by code that changes the array: each is read when its turn comes, up to the length at the start. */
    @Test
    fun changedMeanwhile() {
        assertJoins("1,cut,,", "var a = [1, 2, 3, 4]; a[1] = { toString() { a.length = 2; return 'cut'; } }; a.join()")
        assertJoins("1,grow,new|4", "var a = [1, { toString() { a.push(9); a[2] = 'new'; return 'grow'; } }, 3]; a.join() + '|' + a.length")
        assertJoins("1,x,up,", "var a = [1, { toString() { Object.setPrototypeOf(a, { 2: 'up' }); return 'x'; } }, , ,]; Array.prototype.join.call(a)")
    }
}
