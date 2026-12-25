package dev.mooner.neonjs.compiler

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.Random

class PackedIntsTest {
    private fun check(a: IntArray, stride: Int, rest: IntArray) {
        val r = PackedInts.Reader(PackedInts.pack(a, stride, rest))
        assertArrayEquals(a, r.ints(stride))
        assertArrayEquals(rest, r.ints(0))
    }

    @Test
    fun whatIsPackedComesBack() {
        val edges = intArrayOf(0, 1, -1, 63, 64, -64, -65, 127, 128, 8191, 8192, -8193, 1 shl 20, 1 shl 27, 1 shl 28, Int.MAX_VALUE, Int.MIN_VALUE, Int.MIN_VALUE + 1)
        for (stride in 0..3) {
            check(IntArray(0), stride, IntArray(0))
            check(edges, stride, edges)
            // (differences that overflow)
            check(intArrayOf(Int.MIN_VALUE, Int.MAX_VALUE, Int.MAX_VALUE, Int.MIN_VALUE, Int.MIN_VALUE, Int.MAX_VALUE), stride, IntArray(0))
        }
        val rnd = Random(7)
        repeat(3000) {
            val bits = 1 + rnd.nextInt(32)
            fun some() = IntArray(rnd.nextInt(40)) { rnd.nextInt() shr (32 - bits) }
            check(some(), rnd.nextInt(4), some())
        }
    }

    @Test
    fun smallNumbersTakeAByte() = assertEquals(102, PackedInts.pack(IntArray(100) { it % 64 }, 0).size)

    private class Unit : CodeUnit("u") {
        var told: IntArray? = null
        override fun unpacked(rest: IntArray) {
            assertEquals(null, told)
            told = rest
        }
    }

    @Test
    fun aUnitIsUnpackedOnce() {
        val code = IntArray(500) { it * 37 % 301 - 1 }
        val lines = IntArray(80) { it * 11 }
        repeat(200) {
            val u = Unit()
            u.code = code
            u.lineTable = lines
            u.pack(intArrayOf(4, 9))
            assertEquals(null, u.told)
            // several contexts of an engine may run a unit for the first time at once
            val seen = arrayOfNulls<IntArray>(4)
            val told = arrayOfNulls<IntArray>(4)
            val threads = List(4) { k -> Thread { seen[k] = u.code; told[k] = u.told } }
            threads.forEach { it.start() }
            threads.forEach { it.join() }
            for (k in 0..3) {
                assertArrayEquals(code, seen[k])
                assertArrayEquals(intArrayOf(4, 9), told[k])
            }
            assertArrayEquals(lines, u.lineTable)
        }
    }
}
