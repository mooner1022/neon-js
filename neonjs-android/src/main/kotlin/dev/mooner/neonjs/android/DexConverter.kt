package dev.mooner.neonjs.android

import com.android.dx.cf.attrib.AttCode
import com.android.dx.cf.direct.DirectClassFile
import com.android.dx.cf.direct.StdAttributeFactory
import com.android.dx.command.dexer.DxContext
import com.android.dx.dex.DexOptions
import com.android.dx.dex.cf.CfOptions
import com.android.dx.dex.cf.CfTranslator
import com.android.dx.dex.file.DexFile
import com.android.dx.rop.code.RegisterSpec
import com.android.dx.rop.cst.CstType
import com.android.dx.rop.type.Prototype
import com.android.dx.rop.type.Type
import dev.mooner.neonjs.jit.CodeDefiner
import dev.mooner.neonjs.jit.GeneratedClass
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentMap

/**
 * Translates generated JVM class files into a dex file, in memory. [DxConverter] (dx) is built in; the
 * `neonjs-android-d8` module adds one based on D8.
 */
interface DexConverter {
    /** Short name of the converter; part of [DexCodeDefiner]'s cache key, since converters emit different dex. */
    val id: String

    /** Highest class file major version the converter reads; the engine generates code for it. */
    val classFileVersion: Int

    /** The most bytes of JVM code of the methods a larger one is split into ([dev.mooner.neonjs.jit.CodeDefiner.splitSize]). */
    fun splitSize(wide: Boolean): Int = CodeDefiner.HOTSPOT_MAX

    /**
     * One dex file holding all of [classes] (distinct names, none referring to another), for devices of API level
     * [minSdk] and up. Throws when a class cannot be translated or the classes do not fit one dex file.
     */
    fun toDex(classes: List<GeneratedClass>, minSdk: Int): ByteArray

    /** The dex file holding just the class [name] (binary name) of class file [classBytes]. */
    fun toDex(name: String, classBytes: ByteArray, minSdk: Int): ByteArray = toDex(listOf(GeneratedClass(name, classBytes)), minSdk)
}

/** dx, the class-file-to-dex translator of the Android SDK before D8, as rhino-android uses it. */
object DxConverter : DexConverter {
    // with the size from which classes are optimized: cached dex files made under another are not reused
    override val id: String get() = "dx-m$optimizeFrom"

    /**
     * Classes with a method that unoptimized dx makes this many code units or more are translated with dx's optimizer,
     * the others without (`-Dneonjs.dx.optimizeFrom=N`; 0 optimizes all): by default those ART would not compile
     * otherwise.
     *
     * Unoptimized, dx gives each JVM local and stack slot a register of its own, and a large compiled function can pass
     * the size above which ART never compiles a method (10,000 code units): it then runs interpreted. The optimizer
     * brings such a method to about a third; the optimizing tier's `nbody` of bench/compare.js went from 14,922 code
     * units to 4,570. But it takes several times as long as the rest of a large method's translation (a 14 KB script
     * body: 0.3 s on the emulator), and what ART compiles runs no faster for it: ART's compiler has registers of its
     * own to give.
     */
    private val optimizeFrom = Integer.getInteger("neonjs.dx.optimizeFrom", DexCodeDefiner.ART_HUGE_METHOD + 1)

    /** dx reads class files up to Java 8. */
    override val classFileVersion: Int get() = 52

    /** Methods that need no optimizer ([optimizeFrom]): one that does has all of its class optimized. */
    override fun splitSize(wide: Boolean): Int =
        if (optimizeFrom < 5000) CodeDefiner.HOTSPOT_MAX
        else minOf(CodeDefiner.HOTSPOT_MAX, ((optimizeFrom - 1) / if (wide) PER_BYTE_WIDE else PER_BYTE).toInt())

    /**
     * dx's intern tables are concurrent, but `com.android.dx.ssa.Optimizer` keeps its options in static fields (dx's
     * only ones) that every translation that optimizes writes: those are serialized.
     */
    private val lock = Any()

    override fun toDex(classes: List<GeneratedClass>, minSdk: Int): ByteArray = toDex(classes, minSdk, optimizeFrom)

    /**
     * The dex of [classes], those optimized that have a method of [optimizeFrom] code units or more without: found by
     * the class file where that tells ([unoptimizedSize]), else by the dex made without, which is then most often the
     * one asked for.
     */
    internal fun toDex(classes: List<GeneratedClass>, minSdk: Int, optimizeFrom: Int): ByteArray = DxTables.translating(classes) {
        val optimize = BooleanArray(classes.size)
        val unsure = ArrayList<Int>()
        for ((i, c) in classes.withIndex()) {
            val cf = parse(c)
            if (unoptimizedSize(cf, least = true) >= optimizeFrom) optimize[i] = true
            else if (unoptimizedSize(cf) >= optimizeFrom) unsure.add(i)
        }
        val dex = translate(classes, minSdk, optimize)
        if (unsure.isEmpty()) return@translating dex
        val sizes = DexSizes.largestMethods(dex)
        for (i in unsure) if ((sizes[classes[i].name.replace('.', '/')] ?: Int.MAX_VALUE) >= optimizeFrom) optimize[i] = true
        if (unsure.any { optimize[it] }) translate(classes, minSdk, optimize) else dex
    }

    private fun parse(c: GeneratedClass): DirectClassFile {
        val cf = DirectClassFile(c.bytes, c.name.replace('.', '/') + ".class", true)
        cf.setAttributeFactory(StdAttributeFactory.THE_ONE)
        cf.magic // parses the class file now, so a malformed one fails here
        return cf
    }

    private fun translate(classes: List<GeneratedClass>, minSdk: Int, optimize: BooleanArray): ByteArray {
        // the registers of translations before (see [DxTables]) are the most of what dx keeps, 100,000 after 300 classes,
        // and their hashes collide
        RegisterSpec.clearInternTable()
        val options = DexOptions()
        options.minSdkVersion = minSdk
        val dex = DexFile(options)
        val context = DxContext()
        val plain = CfOptions()
        val optimized = CfOptions().apply { this.optimize = true }
        for ((i, c) in classes.withIndex()) {
            val cf = parse(c)
            dex.add(
                if (!optimize[i]) CfTranslator.translate(context, cf, null, plain, options, dex)
                else synchronized(lock) { CfTranslator.translate(context, cf, null, optimized, options, dex) }
            )
        }
        return dex.toDex(null, false)
    }

    /**
     * About the most code units unoptimized dx makes of a method of [cf], or with [least] about the fewest it makes of
     * the largest: per byte of JVM code, 1 to 1.6 for a method of at most 256 locals and stack slots, whose registers
     * dex instructions address directly, and 1.5 to 2.6 for one of more, which takes moves (over the code of the
     * baseline, the optimizing tier and NeonWasm).
     */
    internal fun unoptimizedSize(cf: DirectClassFile, least: Boolean = false): Int {
        val methods = cf.methods
        var max = 0.0
        for (i in 0 until methods.size()) {
            val code = methods.get(i).attributes.findFirst(AttCode.ATTRIBUTE_NAME) as AttCode? ?: continue
            val wide = code.maxLocals + code.maxStack > 256
            val perByte = if (least) (if (wide) 1.5 else 1.0) else if (wide) PER_BYTE_WIDE else PER_BYTE
            max = maxOf(max, code.code.size() * perByte)
        }
        return max.toInt()
    }

    /** The most code units of a byte of JVM code, but for a few methods; and where a method has more than 256 registers. */
    private const val PER_BYTE = 1.6
    private const val PER_BYTE_WIDE = 2.6
}

/**
 * What dx keeps of the classes it translated, in static tables that nothing empties: the signatures of methods, the
 * registers (one for each constant and register), the types and the class constants. Each generated class has a name of
 * its own, which is in the signatures of all calls of its methods, so each left entries that no other class uses: a
 * program that goes on compiling filled its heap with them (30 MB after 95 s of Test262 on Android).
 */
internal object DxTables {
    /** The classes being translated, by descriptor, each with the number of translations it is in. */
    private val translated = HashMap<String, Int>()

    /** The classes that were translated since the tables were last rid of them. */
    private val done = HashSet<String>()

    /**
     * The most classes the tables have entries of, but for those being translated. (Not none: every thread would look
     * through the tables, of 16,000 places each, after every class, and the others wait for it.)
     */
    const val MOST_KEPT = 32

    /**
     * The types in dx's table of them, and in its table of class constants. Both have a `clearInternTable`, but dx
     * compares types by identity: a translation fails that had one before and gets another for the same class after.
     * That would be any running at the time, of this converter or of others in the process that use dx (another script
     * engine). So the types of single classes are removed, once no translation has them. Without access to the tables,
     * they stay.
     */
    private val types: List<MutableCollection<Type>> = try {
        listOf(table(Type::class.java, "internTable").values, table(CstType::class.java, "interns").keys).map {
            @Suppress("UNCHECKED_CAST")
            it as MutableCollection<Type>
        }
    } catch (_: Exception) {
        emptyList() // another version of dx
    }

    private fun table(of: Class<*>, field: String): ConcurrentMap<*, *> =
        of.getDeclaredField(field).apply { isAccessible = true }.get(null) as ConcurrentMap<*, *>

    /** The result of [translate], which has dx read or translate [classes]; what dx keeps of them goes some time after. */
    inline fun <T> translating(classes: List<GeneratedClass>, translate: () -> T): T {
        val names = classes.map { "L${it.name.replace('.', '/')};" }
        synchronized(translated) {
            for (n in names) {
                translated[n] = (translated[n] ?: 0) + 1
                done.remove(n)
            }
        }
        try {
            return translate()
        } finally {
            synchronized(translated) { release(names) }
        }
    }

    private fun release(names: List<String>) {
        for (n in names) {
            val others = translated.getValue(n) - 1
            if (others > 0) translated[n] = others
            else {
                translated.remove(n)
                done.add(n)
            }
        }
        if (done.size < MOST_KEPT) return
        // these compare by content: a running translation makes what it lost again. (They hold types, and must not
        // outlast them: a class can be translated more than once.)
        Prototype.clearInternTable()
        RegisterSpec.clearInternTable()
        for (t in types) t.removeIf { classOf(it) in done }
        done.clear()
    }

    /**
     * The descriptor of the class that [type] is, is an array of, or is before its constructor ran. (Not by
     * [Type.getComponentType]: it puts the type it returns back in the table.)
     */
    private fun classOf(type: Type): String =
        (if (type.isUninitialized) type.initializedType else type).descriptor.trimStart('[')
}

object DexConverters {
    /**
     * The converter used when a definer is not given one: `-Dneonjs.dexConverter=dx|d8|<class name>`, else the first
     * [ServiceLoader] provider (adding `neonjs-android-d8` selects D8), else [DxConverter].
     */
    @JvmStatic
    val default: DexConverter by lazy {
        when (val p = System.getProperty("neonjs.dexConverter")) {
            null, "" -> {}
            "dx" -> return@lazy DxConverter
            else -> {
                val name = if (p == "d8") "dev.mooner.neonjs.android.d8.D8Converter" else p
                return@lazy Class.forName(name).getDeclaredConstructor().newInstance() as DexConverter
            }
        }
        val loaders = listOfNotNull(Thread.currentThread().contextClassLoader, DexConverter::class.java.classLoader).distinct()
        for (l in loaders) {
            try {
                for (c in ServiceLoader.load(DexConverter::class.java, l)) return@lazy c
            } catch (_: Throwable) {
                // a broken provider must not prevent code generation (dx is always there)
            }
        }
        DxConverter
    }

    /** Whether [bytes] look like a dex file ("dex\n" magic). */
    @JvmStatic
    fun isDex(bytes: ByteArray): Boolean =
        bytes.size > 8 && bytes[0] == 'd'.code.toByte() && bytes[1] == 'e'.code.toByte() && bytes[2] == 'x'.code.toByte() && bytes[3] == '\n'.code.toByte()

    /** Number of classes defined in dex file [bytes] (`class_defs_size` in the header). */
    @JvmStatic
    fun classCount(bytes: ByteArray): Int =
        (bytes[0x60].toInt() and 0xff) or ((bytes[0x61].toInt() and 0xff) shl 8) or
            ((bytes[0x62].toInt() and 0xff) shl 16) or ((bytes[0x63].toInt() and 0xff) shl 24)
}
