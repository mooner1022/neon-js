package dev.mooner.neonjs.android

import dev.mooner.neonjs.jit.CodeDefiner
import dev.mooner.neonjs.jit.GeneratedClass
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Defines the engine's generated classes on Android: JVM class files are translated to dex by [converter] (dx unless
 * `neonjs-android-d8` or `-Dneonjs.dexConverter` selects another, see [DexConverters.default]) and loaded by a class
 * loader for the dex file. A batch of classes ([defineAll], as the background compiler hands them over) shares one dex
 * file and one loader, which spreads the converter's and the runtime's fixed costs over the batch.
 *
 *  - `dalvik.system.InMemoryDexClassLoader` (API 26, the engine's minimum): nothing touches the disk. This is what the
 *    [java.util.ServiceLoader] registration of this module uses, so adding the module to an app is enough.
 *  - With a [cacheDir] (pass `context.codeCacheDir`), converted dex files are kept and reused across launches
 *    (generated class files are deterministic): each class file's hash points to the dex file that holds it, which
 *    saves the conversion for code compiled before. Dex files are made read-only, as Android 14+ requires for
 *    dynamically loaded code. Where in-memory loading is unavailable, `dalvik.system.DexClassLoader` loads them. The
 *    optimizing tier's classes ([defineOnce]) differ from run to run and are not kept.
 */
class DexCodeDefiner internal constructor(
    private val cacheDir: File?,
    private val minSdk: Int,
    val converter: DexConverter,
    private val loaders: DexLoaders,
) : CodeDefiner {
    @JvmOverloads constructor(cacheDir: File? = null, minSdk: Int = 26, converter: DexConverter = DexConverters.default) :
        this(cacheDir, minSdk, converter, DexLoaders.PLATFORM)

    /** Loaders of cached dex files already open, for the engine's class loader as parent (dex file name -> loader). */
    private val open = ConcurrentHashMap<String, WeakReference<ClassLoader>>()

    override val classFileVersion: Int get() = converter.classFileVersion

    override fun isSupported(): Boolean = loaders.hasInMemory || (loaders.hasFile && cacheDir != null)

    override fun define(name: String, bytes: ByteArray, parent: ClassLoader): Class<*> =
        defineAll(listOf(GeneratedClass(name, bytes)), parent)[0]

    /** In memory, with a [cacheDir] too: files of it would pile up there, launch after launch, and never be read. */
    override fun defineOnce(name: String, bytes: ByteArray, parent: ClassLoader): Class<*> =
        if (cacheDir == null || !loaders.hasInMemory) define(name, bytes, parent)
        else load(loaders.inMemory(dexOf(listOf(GeneratedClass(name, bytes))), parent)!!, name)

    /**
     * Whether ART compiles [method]: by the dex code [converter] makes of it, which must stay within ART's limit (10,000
     * code units, `--huge-method-max`; past it a method only ever runs interpreted). JVM code past HotSpot's 8,000 bytes
     * often fits once translated (dx optimizes large methods, D8 all). The dex made is kept for the [define] that
     * usually follows, so the class is translated once.
     */
    override fun compilesMethod(name: String, bytes: ByteArray, method: String, codeLength: Int): Boolean {
        if (codeLength <= CodeDefiner.HOTSPOT_MAX) return true
        val dex = try {
            converter.toDex(listOf(GeneratedClass(name, bytes)), minSdk)
        } catch (_: Throwable) {
            return false
        }
        lastTranslated = Translated(bytes, dex)
        val units = DexSizes.largestMethod(dex, method)
        return units in 0..ART_HUGE_METHOD
    }

    override fun splitSize(wide: Boolean): Int = converter.splitSize(wide)

    /** (ART's limits are the registers and the compiled instructions of what it inlines, not a method's size.) */
    override fun clipsInlining(): Boolean = false

    /** The last class [compilesMethod] translated (by identity of its class file), and its dex file. */
    private class Translated(val bytes: ByteArray, val dex: ByteArray)
    @Volatile private var lastTranslated: Translated? = null

    /** One class's dex: the one [compilesMethod] just made for these very bytes, else translated now. */
    private fun dexOf(classes: List<GeneratedClass>): ByteArray {
        val t = lastTranslated
        if (t != null && classes.size == 1 && classes[0].bytes === t.bytes) {
            lastTranslated = null
            return t.dex
        }
        return converter.toDex(classes, minSdk)
    }

    override fun defineAll(classes: List<GeneratedClass>, parent: ClassLoader): List<Class<*>> {
        val dir = cacheDir
        if (dir == null) {
            val dex = dexOf(classes)
            val loader = loaders.inMemory(dex, parent) ?: throw UnsupportedOperationException("no in-memory dex class loader: DexCodeDefiner needs a cacheDir")
            return classes.map { load(loader, it.name) }
        }
        val keys = classes.map { cacheKey(it.bytes) }
        val result = arrayOfNulls<Class<*>>(classes.size)
        val missing = ArrayList<Int>()
        for (i in classes.indices) {
            val file = cachedDex(dir, keys[i])
            result[i] = if (file == null) null else try {
                load(loaderFor(file, parent, null), classes[i].name)
            } catch (_: ClassNotFoundException) {
                null // stale index entry: convert again
            }
            if (result[i] == null) missing.add(i)
        }
        if (missing.isNotEmpty()) {
            val dex = dexOf(missing.map { classes[it] })
            val file = store(dir, dex, missing.map { keys[it] })
            val loader = if (file != null) loaderFor(file, parent, dex)
            else loaders.inMemory(dex, parent) ?: throw java.io.IOException("cannot store dex file in $dir")
            for (i in missing) result[i] = load(loader, classes[i].name)
        }
        return result.map { it!! }
    }

    /**
     * Class [name] of [loader]. The first class of a dex file has ART register the file, and before Android 10 threads that
     * do so at once can stop for good: one holds ART's lock of dex files and waits for the garbage collector to let it read
     * weak references, the collector waits for every thread to reach a checkpoint, and the others, waiting for the lock,
     * never do. (Android 10 keeps the collector out of it: ClassLinker::RegisterDexFile.) A thread that waits for a
     * monitor of its own does not keep the collector waiting.
     */
    private fun load(loader: ClassLoader, name: String): Class<*> =
        if (loaders.registersAtOnce) loader.loadClass(name) else synchronized(REGISTERING) { loader.loadClass(name) }

    /** The dex file the index of [dir] names for class file key [key], if it is there. */
    private fun cachedDex(dir: File, key: String): File? {
        val index = File(dir, "$key.idx")
        if (!index.isFile) return null
        val name = try {
            index.readText().trim()
        } catch (_: java.io.IOException) {
            return null
        }
        return File(dir, name).takeIf { name.endsWith(".dex") && it.isFile }
    }

    /** A loader for dex [file] ([bytes] if already in memory), shared while alive when [parent] is the engine's loader. */
    private fun loaderFor(file: File, parent: ClassLoader, bytes: ByteArray?): ClassLoader {
        val shared = parent === ENGINE_LOADER
        if (shared) open[file.name]?.get()?.let { return it }
        val loader = loaders.inMemory(bytes ?: file.readBytes(), parent)
            ?: loaders.fromFile(file, cacheDir!!, parent)
            ?: throw UnsupportedOperationException("no dex class loader on this platform")
        if (shared) open[file.name] = WeakReference(loader)
        return loader
    }

    /** Writes [dex] (read-only) and points [keys] at it; null if the file cannot be written. */
    private fun store(dir: File, dex: ByteArray, keys: List<String>): File? = try {
        dir.mkdirs()
        val target = File(dir, sha256(dex, "") + ".dex")
        if (!target.isFile) {
            val tmp = File.createTempFile("neonjs", ".tmp", dir)
            tmp.writeBytes(dex)
            // Android 14+ refuses to load dynamically loaded code from writable files
            tmp.setReadOnly()
            if (!tmp.renameTo(target)) tmp.delete()
        }
        if (!target.isFile) null else {
            for (k in keys) {
                val tmp = File.createTempFile("neonjs", ".tmp", dir)
                tmp.writeText(target.name)
                val index = File(dir, "$k.idx")
                if (!tmp.renameTo(index)) {
                    index.delete()
                    if (!tmp.renameTo(index)) tmp.delete()
                }
            }
            target
        }
    } catch (_: java.io.IOException) {
        null
    }

    /** SHA-256 of the class file, the converter and the API level: each of them changes the dex. */
    private fun cacheKey(bytes: ByteArray): String = sha256(bytes, "${converter.id}:$minSdk:")

    private fun sha256(bytes: ByteArray, prefix: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(prefix.toByteArray())
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    internal companion object {
        private val ENGINE_LOADER: ClassLoader? = CodeDefiner::class.java.classLoader

        /** Held while a class is loaded where threads must not at once ([load]), by all definers: ART's lock is one, too. */
        private val REGISTERING = Any()

        /** ART's largest method its compilers take, in dex code units (`--huge-method-max`). */
        const val ART_HUGE_METHOD = 10_000
    }
}

/** How dex files become class loaders; the platform's `dalvik.system` loaders, reached through reflection. */
internal interface DexLoaders {
    val hasInMemory: Boolean
    val hasFile: Boolean

    /** Whether threads may load the first classes of dex files at the same time ([DexCodeDefiner.load]). */
    val registersAtOnce: Boolean get() = true

    /** A loader over dex file contents [dex], or null without in-memory loading (below API 26). */
    fun inMemory(dex: ByteArray, parent: ClassLoader): ClassLoader?

    /** A loader over dex [file] (optimized code goes to [dir]), or null without file loading. */
    fun fromFile(file: File, dir: File, parent: ClassLoader): ClassLoader?

    companion object {
        val PLATFORM: DexLoaders = object : DexLoaders {
            private val IN_MEMORY: Constructor<*>? = try {
                Class.forName("dalvik.system.InMemoryDexClassLoader").getConstructor(ByteBuffer::class.java, ClassLoader::class.java)
            } catch (_: Throwable) {
                null
            }
            private val DEX_FILE: Constructor<*>? = try {
                Class.forName("dalvik.system.DexClassLoader")
                    .getConstructor(String::class.java, String::class.java, String::class.java, ClassLoader::class.java)
            } catch (_: Throwable) {
                null
            }

            override val hasInMemory get() = IN_MEMORY != null
            override val hasFile get() = DEX_FILE != null

            override val registersAtOnce: Boolean = try {
                Class.forName($$"android.os.Build$VERSION").getField("SDK_INT").getInt(null) >= 29
            } catch (_: Throwable) {
                true // not Android
            }

            override fun inMemory(dex: ByteArray, parent: ClassLoader): ClassLoader? =
                IN_MEMORY?.newInstance(ByteBuffer.wrap(dex), parent) as ClassLoader?

            override fun fromFile(file: File, dir: File, parent: ClassLoader): ClassLoader? =
                DEX_FILE?.newInstance(file.path, dir.path, null, parent) as ClassLoader?
        }
    }
}

/** Reads method sizes out of a dex file. */
internal object DexSizes {
    /**
     * The most code units (`insns_size`) of a method named [method] in dex file [dex], or -1 when there is none or the
     * file cannot be read.
     */
    fun largestMethod(dex: ByteArray, method: String): Int {
        var best = -1
        return try {
            methods(dex) { _, name, units -> if (name() == method) best = maxOf(best, units) }
            best
        } catch (_: RuntimeException) {
            -1
        }
    }

    /** The most code units of a method of each class (by internal name) with one in dex file [dex]; none of a file that cannot be read. */
    fun largestMethods(dex: ByteArray): Map<String, Int> = try {
        val most = HashMap<String, Int>()
        methods(dex) { cls, _, units -> most.merge(cls, units, ::maxOf) }
        most
    } catch (_: RuntimeException) {
        emptyMap()
    }

    /** Calls [each] with the class (its internal name), the name and the code units of every method with code in [dex]. */
    private inline fun methods(dex: ByteArray, each: (String, () -> String, Int) -> Unit) {
        val b = ByteBuffer.wrap(dex).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val stringIdsOff = b.getInt(0x3C)
        val typeIdsOff = b.getInt(0x44)
        val methodIdsOff = b.getInt(0x5C)
        val classDefsSize = b.getInt(0x60)
        val classDefsOff = b.getInt(0x64)
        for (c in 0 until classDefsSize) {
            val def = classDefsOff + c * 32
            val classDataOff = b.getInt(def + 24)
            if (classDataOff == 0) continue
            // (Lname;)
            val cls = stringAt(dex, b.getInt(stringIdsOff + b.getInt(typeIdsOff + b.getInt(def) * 4) * 4)).drop(1).dropLast(1)
            val r = intArrayOf(classDataOff)
            val staticFields = uleb(dex, r)
            val instanceFields = uleb(dex, r)
            val direct = uleb(dex, r)
            val virtual = uleb(dex, r)
            repeat((staticFields + instanceFields) * 2) { uleb(dex, r) }
            for (list in intArrayOf(direct, virtual)) {
                var methodIdx = 0
                for (m in 0 until list) {
                    methodIdx += uleb(dex, r)
                    uleb(dex, r) // access flags
                    val codeOff = uleb(dex, r)
                    if (codeOff == 0) continue
                    val id = methodIdsOff + methodIdx * 8
                    each(cls, { stringAt(dex, b.getInt(stringIdsOff + b.getInt(id + 4) * 4)) }, b.getInt(codeOff + 12))
                }
            }
        }
    }

    private fun uleb(d: ByteArray, at: IntArray): Int {
        var result = 0
        var shift = 0
        while (true) {
            val v = d[at[0]++].toInt() and 0xff
            result = result or ((v and 0x7f) shl shift)
            if (v and 0x80 == 0) return result
            shift += 7
        }
    }

    /** The (ASCII) string of a `string_data_item` at [off]; method names here are ASCII. */
    private fun stringAt(d: ByteArray, off: Int): String {
        val at = intArrayOf(off)
        val len = uleb(d, at)
        return String(d, at[0], len, Charsets.ISO_8859_1)
    }
}
