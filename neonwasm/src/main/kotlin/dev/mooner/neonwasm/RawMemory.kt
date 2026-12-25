package dev.mooner.neonwasm

/**
 * How compiled code reads and writes 32 and 64 bits of a memory's bytes at once where the JVM's view handles are no use:
 * on ART, whose handles are calls (and, where they are not, fast only at aligned addresses, which a byte array's data is
 * not at), and where four or eight bytes put together were most of the time of code that works on memory.
 * `sun.misc.Unsafe`'s accesses of an array by an offset are ART's own instructions, for any address on the 64-bit
 * processors.
 *
 * They check nothing. ART's optimizer moves none of them over the check: they are calls that may throw and write, to it.
 * So nothing uses them but the code [WasmCodegen.rawAddress] is in: the bytes' array, once in a
 * local, its length compared with the address of the access as a `long` (33 bits: no sum wraps), and right after it the
 * access, of the same local at the same address. It is not used by the interpreter and the runtime's helpers ([LE]), and
 * the object is given to nothing but the code's environment ([WasmEnv.raw]), which no host is given; its class is among
 * those NeonJS denies scripts (HostAccess.defaultDenied).
 *
 * `-Dneonwasm.rawMemory=true|false` turns it on (on the JVM: the spec tests then cover the code ART runs) or off.
 */
internal object RawMemory {
    const val CLASS = "sun/misc/Unsafe"

    private val unsafe: Any?

    /** Where an array's bytes start, from its address; -1: no such accesses here. */
    @JvmField val base: Int

    init {
        val on = when (System.getProperty("neonwasm.rawMemory")) {
            "true" -> true
            "false" -> false
            // (a 32-bit process's 64-bit accesses have to be aligned to 32 bits)
            else -> System.getProperty("java.vm.name") == "Dalvik" && System.getProperty("os.arch") in setOf("aarch64", "x86_64")
        }
        val found = if (on) try {
            probe()
        } catch (_: Throwable) {
            null
        } else null
        unsafe = found?.first
        base = found?.second ?: -1
    }

    /** What the code accesses memory by, or null. */
    internal fun handle(): Any? = unsafe

    /** The platform's object and its arrays' offset, tried at every alignment: null unless it does what [LE]'s bytes do. */
    private fun probe(): Pair<Any, Int>? {
        val c = Class.forName("sun.misc.Unsafe")
        val u = c.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) ?: return null
        val array = ByteArray(0).javaClass
        val base = c.getMethod("arrayBaseOffset", Class::class.java).invoke(u, array) as Int
        if (base !in 1..64 || c.getMethod("arrayIndexScale", Class::class.java).invoke(u, array) as Int != 1) return null
        val any = Any::class.java
        val long = Long::class.javaPrimitiveType!!
        val int = Int::class.javaPrimitiveType!!
        val getInt = c.getMethod("getInt", any, long)
        val getLong = c.getMethod("getLong", any, long)
        val putInt = c.getMethod("putInt", any, long, int)
        val putLong = c.getMethod("putLong", any, long, long)
        val a = ByteArray(32) { (it * 37 + 129).toByte() }
        for (i in 0..16) {
            var w = 0L
            for (k in 7 downTo 0) w = (w shl 8) or (a[i + k].toLong() and 0xFF)
            val at = (base + i).toLong()
            if (getLong.invoke(u, a, at) != w || getInt.invoke(u, a, at) != w.toInt()) return null
            val b = ByteArray(32)
            putLong.invoke(u, b, at, w)
            for (k in b.indices) if (b[k] != (if (k in i until i + 8) a[k] else 0)) return null
            b.fill(0)
            putInt.invoke(u, b, at, w.toInt())
            for (k in b.indices) if (b[k] != (if (k in i until i + 4) a[k] else 0)) return null
        }
        return u to base
    }
}
