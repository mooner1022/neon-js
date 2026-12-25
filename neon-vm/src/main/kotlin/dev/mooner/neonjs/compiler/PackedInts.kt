package dev.mooner.neonjs.compiler

/**
 * Int arrays of a code unit in as few bytes as they need: small numbers in one byte, of seven bits and one that says that
 * more follow. Most functions of a program are never called, and what a big library keeps was four fifths their
 * bytecode and tables.
 *
 * The first number is the array's size, then come its elements, each as its difference from the one [stride] before it
 * (0: as it is), then what the caller put after them.
 */
object PackedInts {
    fun pack(a: IntArray, stride: Int, rest: IntArray = NONE): ByteArray {
        var n = length(a.size) + length(rest.size)
        for (i in a.indices) n += length(coded(a, i, stride))
        for (v in rest) n += length(zigzag(v))
        val out = ByteArray(n)
        var p = put(out, 0, a.size)
        for (i in a.indices) p = put(out, p, coded(a, i, stride))
        p = put(out, p, rest.size)
        for (v in rest) p = put(out, p, zigzag(v))
        return out
    }

    private fun coded(a: IntArray, i: Int, stride: Int): Int = zigzag(if (stride == 0 || i < stride) a[i] else a[i] - a[i - stride])

    /** Small where [v] is near 0, on either side. */
    private fun zigzag(v: Int): Int = (v shl 1) xor (v shr 31)

    private fun length(v: Int): Int = if (v ushr 7 == 0) 1 else if (v ushr 14 == 0) 2 else if (v ushr 21 == 0) 3 else if (v ushr 28 == 0) 4 else 5

    private fun put(out: ByteArray, at: Int, v: Int): Int {
        var p = at
        var r = v
        while (r ushr 7 != 0) {
            out[p++] = (r or 0x80).toByte()
            r = r ushr 7
        }
        out[p++] = r.toByte()
        return p
    }

    /** Reads the arrays [pack] wrote, one after the other. */
    class Reader(private val b: ByteArray) {
        private var p = 0

        private fun next(): Int {
            var v = 0
            var shift = 0
            while (true) {
                val x = b[p++].toInt()
                v = v or ((x and 0x7F) shl shift)
                if (x >= 0) return v
                shift += 7
            }
        }

        fun ints(stride: Int): IntArray {
            val a = IntArray(next())
            for (i in a.indices) {
                val z = next()
                val v = (z ushr 1) xor -(z and 1)
                a[i] = if (stride == 0 || i < stride) v else v + a[i - stride]
            }
            return a
        }
    }

    val NONE = IntArray(0)
}
