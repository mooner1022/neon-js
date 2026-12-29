package dev.mooner.neonjs.jit

import java.io.File

/**
 * How often each basic block of the methods the tier split ran (MethodSplitter): counted in one run of a program
 * and read in the next, where the blocks of a split method that ran seldom are put apart from those that ran often,
 * in regions of their own. What runs often then crosses fewer regions and moves fewer locals between them.
 *
 * A method is known by its code as the tier generated it (MethodSplitter.keyOf) and its number of blocks: counts of
 * other code, of another program or of another version of the tier, name no method of this run and change nothing.
 * Counts are a hint: a block that is put apart and then runs often runs as it would have, slower. They are of the
 * work the counting run did, and of use to runs that do that work: a run that does other work in the same methods
 * has other blocks run often, and with the counts of both read, what is left to put apart may be too little to
 * gain by (docs/NEONWASM.md §4 has a case).
 *
 * [record] starts counting (the run is slower: every block of a split method counts), [save] writes the counts and
 * [load] reads them; `-Dneonjs.jit.splitRecord=FILE` counts and writes FILE when the JVM exits, and
 * `-Dneonjs.jit.splitProfile=FILE` reads FILE. A run that counts moves no blocks.
 */
object SplitProfile {
    private const val HEAD = "neonjs split profile 1"

    /** The count of a method's most-run block as it is kept: the others are shares of it. */
    const val FULL: Long = 1L shl 40

    /** Read: per method (its key), the times each of its blocks ran. */
    private val known: MutableMap<String, LongArray> = java.util.concurrent.ConcurrentHashMap()

    /**
     * Counted: per method ("key blocks"), the place of its first block's count in [counts]. A place is given once:
     * code that counted before [clear] may still run, and counts where it did.
     */
    private val counted = LinkedHashMap<String, Int>()
    private var next = 0
    @Volatile private var counting = false
    private val moved = java.util.concurrent.atomic.AtomicInteger()

    /**
     * Another number whenever what a split method is made with changes ([record], [load], [clear]): code made
     * before is not taken for code made after (GraphIdentity).
     */
    @Volatile var state = 0
        private set

    /** The counts of a run that counts (not exact where threads run the same block: a count may be lost). */
    @JvmField @Volatile var counts: LongArray = LongArray(0)

    init {
        System.getProperty("neonjs.jit.splitProfile")?.let { f -> File(f).takeIf { it.isFile }?.let { load(it) } }
        System.getProperty("neonjs.jit.splitRecord")?.let { f ->
            record()
            Runtime.getRuntime().addShutdownHook(Thread { runCatching { save(File(f)) } })
        }
    }

    /** Whether split methods are looked up here at all: counts were read, or this run counts. */
    val active: Boolean get() = counting || known.isNotEmpty()

    /** The methods split with blocks put apart so far. */
    val used: Int get() = moved.get()

    /** The methods counts were read for. */
    val methods: Int get() = known.size

    /** Called by a counting block of generated code. */
    @JvmStatic fun tick(id: Int) {
        val c = counts
        if (id < c.size) c[id]++
    }

    /** From here on the blocks of methods that are split count, up to [blocks] blocks in all. */
    @Synchronized fun record(blocks: Int = 1 shl 21) {
        if (counting) return
        counts = LongArray(next + blocks)
        counted.clear()
        counting = true
        state++
    }

    /** Writes the counts of the methods that ran, as shares of [FULL], in place of what [file] held. */
    @Synchronized fun save(file: File) {
        val all = counts
        val out = LinkedHashMap<String, LongArray>()
        for ((k, first) in counted) {
            val nb = k.substringAfter(' ').toInt()
            var most = 0L
            for (b in 0 until nb) most = maxOf(most, all[first + b])
            if (most == 0L) continue
            val shares = LongArray(nb) { b -> share(all[first + b], most) }
            merge(out, k.substringBefore(' '), shares)
        }
        val tmp = File(file.path + ".tmp")
        tmp.bufferedWriter().use { w ->
            w.write(HEAD)
            w.newLine()
            for ((k, shares) in out) {
                w.write("M $k ${shares.size}")
                w.newLine()
                for (b in shares.indices) if (shares[b] != 0L) {
                    w.write("$b ${shares[b]}")
                    w.newLine()
                }
            }
        }
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    /**
     * Reads counts [save] wrote; the number of methods read. With counts read before, each block has the larger
     * share of the two: a block is put apart if it ran seldom in every run read. A file that is not one of counts
     * reads as none.
     */
    fun load(file: File): Int {
        val read = parse(file)
        for ((k, shares) in read) merge(known, k, shares)
        if (read.isNotEmpty()) synchronized(this) { state++ }
        return read.size
    }

    /** A count as a share of [FULL], the method's largest count (one that is not 0 stays so). */
    private fun share(count: Long, most: Long): Long =
        if (count <= 0L) 0L else maxOf(1L, (count.toDouble() / most.toDouble() * FULL.toDouble()).toLong())

    private fun merge(into: MutableMap<String, LongArray>, key: String, shares: LongArray) {
        val had = into[key]
        // (counts of the same method with another number of blocks: not this method's)
        if (had == null) into[key] = shares else if (had.size == shares.size) for (b in had.indices) had[b] = maxOf(had[b], shares[b])
    }

    private fun parse(file: File): LinkedHashMap<String, LongArray> {
        val out = LinkedHashMap<String, LongArray>()
        file.bufferedReader().use { r ->
            if (r.readLine() != HEAD) return out
            var into: LongArray? = null
            while (true) {
                val line = r.readLine() ?: break
                val p = line.split(' ')
                if (p[0] == "M") {
                    val nb = p.getOrNull(2)?.toIntOrNull()
                    into = if (p.size < 3 || nb == null || nb <= 0 || nb > 1 shl 24 || p[1] in out) null else LongArray(nb).also { out[p[1]] = it }
                    continue
                }
                val b = p[0].toIntOrNull() ?: continue
                val c = p.getOrNull(1)?.toLongOrNull() ?: continue
                val a = into ?: continue
                if (b >= 0 && b < a.size && c > 0) a[b] = c
            }
        }
        // (as shares, whatever the file's numbers are)
        for (a in out.values) {
            val most = a.max()
            if (most > 0L && most != FULL) for (b in a.indices) a[b] = share(a[b], most)
        }
        return out
    }

    /** Forgets the counts read, and stops counting. */
    @Synchronized fun clear() {
        known.clear()
        counting = false
        counted.clear()
        state++
    }

    /** Whether this run counts. */
    internal fun counts(): Boolean = counting

    /** Where the first of a method's [blocks] blocks counts in this run (-1: the run does not count, or has no room). */
    @Synchronized internal fun countingFrom(key: String, blocks: Int): Int {
        if (!counting) return -1
        val k = "$key $blocks"
        counted[k]?.let { return it }
        if (blocks > counts.size - next) return -1
        val first = next
        next += blocks
        counted[k] = first
        return first
    }

    /** The times each of a method's blocks ran in the run whose counts were read (null: not known). */
    internal fun of(key: String): LongArray? = known[key]

    internal fun applied() {
        moved.incrementAndGet()
    }
}
