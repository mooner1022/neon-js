package dev.mooner.neonjs

import dev.mooner.neonjs.builtins.OrderedTable
import dev.mooner.neonjs.builtins.TableCursor
import dev.mooner.neonjs.runtime.Undefined
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import dev.mooner.neonjs.runtime.JSBigInt
import java.util.Random

/** The table of Maps and Sets ([OrderedTable]). */
class OrderedTableTest {
    private fun eval(src: String): String = NeonEngine.builder().console(null).build().newContext().use { it.eval(src).asString() }

    /** Random operations on a table and on a list of entries in the order added, with cursors going over both. */
    @Test
    fun likeAnOrderedListOfEntries() {
        val objects = Array(20) { Any() }
        for (seed in 0L until 60) {
            val rnd = Random(seed)
            val isMap = seed % 2 == 0L
            val t = OrderedTable(isMap)
            // (each entry an object of its own: a key deleted and added again is another entry)
            val model = ArrayList<Array<Any?>>()
            // a cursor and the entries it has been past
            class Walk(val c: TableCursor, val past: MutableSet<Array<Any?>> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap()))
            val walks = ArrayList<Walk>()
            val range = intArrayOf(10, 100, 3000)[rnd.nextInt(3)]
            fun key(): Any? = when (rnd.nextInt(6)) {
                0 -> "k" + rnd.nextInt(range)
                1 -> rnd.nextInt(range) + 0.5
                2 -> objects[rnd.nextInt(objects.size)]
                3 -> JSBigInt.of(rnd.nextInt(range).toLong())
                else -> rnd.nextInt(range).toDouble()
            }
            repeat(6000) { step ->
                val k = key()
                val at = model.indexOfFirst { it[0] == k }
                when (rnd.nextInt(if (step % 2000 < 1000) 12 else 20)) {
                    in 0..5 -> {
                        val v: Any = step.toDouble()
                        if (isMap) t.set(k, v) else t.add(k)
                        if (at < 0) model.add(arrayOf(k, v)) else if (isMap) model[at][1] = v
                    }
                    6, 7 -> {
                        assertEquals(at >= 0, t.has(k))
                        assertEquals(if (at < 0) Undefined else model[at][if (isMap) 1 else 0], t.get(k))
                    }
                    8 -> if (walks.isEmpty() || rnd.nextInt(3) > 0) walks.add(Walk(t.cursor())) else {
                        val w = walks[rnd.nextInt(walks.size)]
                        walks.add(Walk(t.cursor(w.c), java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Array<Any?>, Boolean>()).also { it.addAll(w.past) }))
                    }
                    in 9..11 -> if (walks.isNotEmpty()) {
                        val w = walks[rnd.nextInt(walks.size)]
                        // the first entry the cursor has not been past, in order
                        val next = if (w.c.done) null else model.firstOrNull { it !in w.past }
                        assertEquals(next != null, t.advance(w.c))
                        if (next != null) {
                            assertEquals(next[0], w.c.key)
                            assertEquals(next[if (isMap) 1 else 0], w.c.value)
                            for (e in model) { w.past.add(e); if (e === next) break }
                        }
                    }
                    else -> {
                        assertEquals(at >= 0, t.delete(k))
                        if (at >= 0) model.removeAt(at)
                    }
                }
                // the oldest ones, as a queue or a cache deletes them, and now and then no iterator is left
                if (step % 1500 > 1300 && model.isNotEmpty()) {
                    val c = t.cursor()
                    assertTrue(t.advance(c))
                    assertEquals(model[0][0], c.key)
                    assertTrue(t.delete(c.key))
                    if (seed % 4 < 2) t.rest(c, false)
                    model.removeAt(0)
                }
                if (rnd.nextInt(1000) == 0) {
                    val all = rnd.nextBoolean()
                    for (w in walks) if (all || rnd.nextBoolean()) assertArrayEquals((if (w.c.done) listOf() else model.filter { it !in w.past }.map { it[if (isMap) 1 else 0] }).toTypedArray(), t.rest(w.c, isMap))
                    walks.clear()
                }
                if (rnd.nextInt(3000) == 0) { t.clear(); model.clear() }
                assertEquals(model.size, t.size)
            }
            val all = ArrayList<Any?>()
            t.forEachLive { k, _ -> all.add(k) }
            assertEquals(model.map { it[0] }, all)
        }
    }

    @Test
    fun keysAreEqualBySameValueZero() {
        assertEquals("1|b|Infinity|0,0|-Infinity|2|1|x|true|3", eval("""
            var m = new Map([[NaN, 'a']]); m.set(0 / 0, 'b');
            var z = new Map(); z.set(-0, -0); var s = new Set([-0, 0]);
            var w = new Map([['1', 1], [1, 2]]);
            var c = new Map(); c.set('a' + String('b'), 'x');
            [m.size, m.get(NaN), 1 / [...z.keys()][0], [...s.entries()][0].join(), 1 / z.get(0), w.size, w.get('1'), c.get(['a', 'b'].join('')),
             new Set([10n]).has(5n + 5n), new Map([[1.5, 1], [2 ** 40, 2], [-1, 3]]).size].join('|')"""))
    }

    @Test
    fun keysOfOneHashAreSpread() {
        // numbers and bigints of one hash each (strings: SecurityLimitsTest): n^2 steps of chains, were they not
        val n = 1 shl 17
        val doubles = Array<Any?>(n) { i -> java.lang.Double.longBitsToDouble((i.toLong() shl 32) or (i.toLong() xor 0x3ff80000L) or (0x3ff80000L shl 32)) }
        val hashes = doubles.map { it.hashCode() }.toSet()
        assertTrue(hashes.size < n / 2, "hashes: ${hashes.size}")
        val big = Array<Any?>(n) { i -> JSBigInt.of((i.toLong() + 1 shl 32) or (i.toLong() + 1 xor 0x12345L)) }
        // (of two words and a sign: 31 times the lower and the higher make the hash)
        val wide = Array<Any?>(n) { i -> JSBigInt.of(java.math.BigInteger.valueOf(-1L - 31L * i and 0xffffffffL).shiftLeft(32).add(java.math.BigInteger.valueOf(i.toLong())).add(java.math.BigInteger.ONE.shiftLeft(64))) }
        assertTrue(big.map { it.hashCode() }.toSet().size < 40, "${big.map { it.hashCode() }.toSet().size}")
        assertTrue(wide.map { it.hashCode() }.toSet().size < 40, "${wide.map { it.hashCode() }.toSet().size}")
        for (ks in listOf(doubles, big, wide)) {
            val start = System.nanoTime()
            val t = OrderedTable(false)
            for (k in ks) t.add(k)
            assertEquals(n, t.size)
            for (k in ks) assertTrue(t.has(k))
            for (i in 0 until n step 2) assertTrue(t.delete(ks[i]))
            for (i in 0 until n) assertEquals(i % 2 == 1, t.has(ks[i]))
            val ms = (System.nanoTime() - start) / 1_000_000
            assertTrue(ms < 3000, "took $ms ms")
        }
    }

    /** One iterator alone, half way when entries behind and before it are moved. */
    @Test
    fun oneIteratorGoesOnAfterCompactions() {
        assertEquals("10,11,12,x,|,9,10,11,12,x", eval("""
            var m = new Map(); for (var i = 0; i < 60; i++) m.set(i, i);
            var it = m.keys(), r = []; for (var i = 0; i < 10; i++) it.next();
            for (var i = 12; i < 60; i++) if (i % 4) m.delete(i);
            m.delete(3); r.push(it.next().value); m.set(3, 0); for (var i = 16; i < 60; i += 4) m.delete(i); m.set('x', 1); for (var i = 0; i < 9; i++) m.delete(i);
            r.concat([...it], '|', [...m.keys()]).join()"""))
    }

    /** The oldest key again and again, an iterator each time that is dropped: no step looks at all that were deleted. */
    @Test
    fun theOldestKeyIsFoundAtOnce() {
        val n = 200_000
        val t = OrderedTable(true)
        for (i in 0 until n) t.set(i.toDouble(), null)
        val start = System.nanoTime()
        for (i in 0 until 3 * n) {
            val c = t.cursor()
            assertTrue(t.advance(c))
            assertEquals(i.toDouble(), c.key)
            t.delete(c.key)
            t.set((n + i).toDouble(), null)
        }
        val ms = (System.nanoTime() - start) / 1_000_000
        assertEquals(n, t.size)
        assertTrue(ms < 3000, "took $ms ms")
    }

    @Test
    fun aClearedTableIsEmptyForItsIterators() {
        assertEquals("1,3,4|0|3,4", eval("""
            var s = new Set([1, 2]), r = []; for (var x of s) { r.push(x); if (x === 1) { s.clear(); s.add(3); s.add(4) } }
            var n = new Set([1]); n.clear(); [r.join(), n.size, [...s].join()].join('|')"""))
    }
}
