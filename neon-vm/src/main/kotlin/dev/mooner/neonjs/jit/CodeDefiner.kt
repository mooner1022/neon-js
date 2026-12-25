package dev.mooner.neonjs.jit

import org.objectweb.asm.Opcodes.*

import java.lang.invoke.MethodHandles
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap

/**
 * Turns the JVM class files the engine generates at run time (JIT-compiled functions, `Java.extend` adapters) into
 * classes.
 *
 * The default ([JvmCodeDefiner]) works on standard JVMs. Platforms that cannot define JVM classes provide another
 * implementation, found with [ServiceLoader] or passed to `NeonEngine.Builder.codeDefiner`: on Android the
 * `neonjs-android` module converts each class to dex and loads it with `InMemoryDexClassLoader`. Generated classes
 * reference only public engine members and are self-contained (no generated class refers to another), so each can
 * live in its own class loader.
 */
interface CodeDefiner {
    /** Highest class file major version the generated code may use (52 = Java 8, what dex converters accept). */
    val classFileVersion: Int get() = 61

    /** Whether this definer works on the running platform (consulted when it is found with [ServiceLoader]). */
    fun isSupported(): Boolean = true

    /** Defines the public class [name] (binary name) from [bytes]; the classes it references resolve through [parent]. */
    fun define(name: String, bytes: ByteArray, parent: ClassLoader): Class<*>

    /**
     * [define] for a class no other run of the program makes again: the optimizing tier's, made for the shapes and values
     * one context saw and named by a counter. A definer that keeps classes across runs (DexCodeDefiner's cache
     * directory) has nothing to gain from keeping it.
     */
    fun defineOnce(name: String, bytes: ByteArray, parent: ClassLoader): Class<*> = define(name, bytes, parent)

    /**
     * Defines [classes] (distinct names, none referring to another) together; element i of the result is the class
     * of `classes[i]`. Definers whose unit of definition is costly (a dex file and a class loader on Android)
     * override this to define a batch at once; if it throws, the caller defines the classes one by one.
     */
    fun defineAll(classes: List<GeneratedClass>, parent: ClassLoader): List<Class<*>> =
        classes.map { define(it.name, it.bytes, parent) }

    /**
     * Whether the platform's JIT compiles [method] of class [name] (class file [bytes]), whose JVM code is
     * [codeLength] bytes, larger than the size every platform compiles (8,000 bytes: HotSpot's
     * `DontCompileHugeMethods`). A method it does not compile runs interpreted, far slower than smaller code would; the
     * optimizing tier then keeps the baseline's code (dev.mooner.neonjs.jit.opt.T2).
     */
    fun compilesMethod(name: String, bytes: ByteArray, method: String, codeLength: Int): Boolean = codeLength <= HOTSPOT_MAX

    /**
     * Whether [compilesMethod] is worth asking of a method past the size every platform compiles: false where the
     * platform compiles none (the optimizing tier then splits such a method without writing its class to ask).
     */
    fun compilesLargeMethods(): Boolean = true

    /**
     * The most bytes of JVM code a method that a larger one is split into may have, [wide] one of more than 256 locals
     * and stack slots: at most the size every platform compiles, less where the definer's work on smaller ones is less.
     */
    fun splitSize(wide: Boolean): Int = HOTSPOT_MAX

    /**
     * Whether the platform's JIT inlines nothing more into a method once its bytes and those of what it inlined come to
     * 8,000: HotSpot's `ClipInlining`. Every call of a method near that size stays one, however small what it calls.
     */
    fun clipsInlining(): Boolean = true

    companion object {
        /** The largest method HotSpot compiles by default (`-XX:+DontCompileHugeMethods`). */
        const val HOTSPOT_MAX = 8000
    }
}

/** A class generated at run time: binary name and class file. */
class GeneratedClass(@JvmField val name: String, @JvmField val bytes: ByteArray)

/**
 * The definer for standard JVMs: JIT code becomes hidden classes (unloaded with their code block); other classes get a
 * class loader each.
 */
open class JvmCodeDefiner : CodeDefiner {
    /** HotSpot compiles methods of any size where `-XX:-DontCompileHugeMethods` is given. */
    override fun compilesMethod(name: String, bytes: ByteArray, method: String, codeLength: Int): Boolean =
        codeLength <= CodeDefiner.HOTSPOT_MAX || HUGE_METHODS_COMPILED

    override fun compilesLargeMethods(): Boolean = HUGE_METHODS_COMPILED

    override fun define(name: String, bytes: ByteArray, parent: ClassLoader): Class<*> {
        if (name.startsWith(JIT_PACKAGE) && parent === JvmCodeDefiner::class.java.classLoader) {
            val l = if (VISIBLE_CLASSES) MethodHandles.privateLookupIn(LOOKUP.defineClass(bytes), LOOKUP)
            // profilers (JFR) leave hidden classes out of stack traces: -Dneonjs.jit.visibleClasses defines ordinary
            // (never unloaded) classes instead, so compiled JS code shows up in profiles
            else LOOKUP.defineHiddenClass(bytes, true)
            return l.lookupClass()
        }
        return OwnLoader(parent).define(name, bytes)
    }

    /** A class loader holding one generated class. */
    class OwnLoader(parent: ClassLoader) : ClassLoader(parent) {
        fun define(name: String, bytes: ByteArray): Class<*> = defineClass(name, bytes, 0, bytes.size)
    }

    companion object {
        private const val JIT_PACKAGE = "dev.mooner.neonjs.jit."
        private val LOOKUP = MethodHandles.lookup()
        /** Whether JIT code is defined as ordinary (never unloaded) classes, which profilers show: `-Dneonjs.jit.visibleClasses`. */
        val VISIBLE_CLASSES = System.getProperty("neonjs.jit.visibleClasses") != null

        /** Whether this HotSpot runs with `-XX:-DontCompileHugeMethods` (false where that cannot be told). */
        val HUGE_METHODS_COMPILED: Boolean = try {
            val cls = Class.forName("com.sun.management.HotSpotDiagnosticMXBean")
            @Suppress("UNCHECKED_CAST")
            val bean = java.lang.management.ManagementFactory.getPlatformMXBean(cls as Class<out java.lang.management.PlatformManagedObject>)
            val option = cls.getMethod("getVMOption", String::class.java).invoke(bean, "DontCompileHugeMethods")
            option.javaClass.getMethod("getValue").invoke(option) == "false"
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * Defines every class in a class loader of its own, from Java 8 class files: the conditions of a dex-based platform,
 * reproduced on a standard JVM to test that generated code does not depend on JVM-only features (selected with
 * `-Dneonjs.codeDefiner=isolated`).
 */
class IsolatedCodeDefiner : CodeDefiner {
    override val classFileVersion: Int get() = 52

    override fun define(name: String, bytes: ByteArray, parent: ClassLoader): Class<*> =
        JvmCodeDefiner.OwnLoader(parent).define(name, bytes)
}

object CodeDefiners {
    /**
     * The definer used when an engine is not given one: `-Dneonjs.codeDefiner=isolated|jvm|<class name>`, else the
     * first supported [ServiceLoader] provider, else [JvmCodeDefiner].
     */
    @JvmStatic
    val default: CodeDefiner by lazy {
        when (val p = System.getProperty("neonjs.codeDefiner")) {
            null, "" -> {}
            "isolated" -> return@lazy IsolatedCodeDefiner()
            "jvm" -> return@lazy JvmCodeDefiner()
            else -> return@lazy Class.forName(p).getDeclaredConstructor().newInstance() as CodeDefiner
        }
        val loaders = listOfNotNull(Thread.currentThread().contextClassLoader, CodeDefiner::class.java.classLoader).distinct()
        for (l in loaders) {
            try {
                for (d in ServiceLoader.load(CodeDefiner::class.java, l)) if (d.isSupported()) return@lazy d
            } catch (_: Throwable) {
                // a broken provider must not prevent the engine from running (it falls back to the JVM definer)
            }
        }
        JvmCodeDefiner()
    }

    private val usable = ConcurrentHashMap<CodeDefiner, Boolean>()

    /**
     * Whether [d] can define classes here, tested once with a trivial class before any real code is generated. On a
     * platform without a working definer (Android without neonjs-android) the engine then stays in the interpreter
     * instead of generating bytecode for every function and failing.
     */
    @JvmStatic
    fun isUsable(d: CodeDefiner): Boolean = usable.computeIfAbsent(d) {
        try {
            val bytes = probeClass(d.classFileVersion)
            val c = d.define(PROBE_CLASS, bytes, CodeDefiner::class.java.classLoader)
            c.getDeclaredConstructor().newInstance() is CompiledCode
        } catch (e: Throwable) {
            if (System.getProperty("neonjs.jit.debug") != null) e.printStackTrace()
            false
        }
    }


    /** Binary name of the class [CodeDefiners.isUsable] defines to test a definer. */
    const val PROBE_CLASS = "dev.mooner.neonjs.jit.JSProbe"

    /** A trivial [CompiledCode] class (its run returns null) for testing a definer. */
    fun probeClass(version: Int): ByteArray {
        val cw = JitClassWriter()
        cw.visit(version, ACC_PUBLIC or ACC_FINAL or ACC_SUPER, PROBE_CLASS.replace('.', '/'), null, "java/lang/Object", arrayOf("dev/mooner/neonjs/jit/CompiledCode"))
        val init = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null)
        init.visitCode()
        init.visitVarInsn(ALOAD, 0)
        init.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        init.visitInsn(RETURN)
        init.visitMaxs(0, 0)
        init.visitEnd()
        val mv = cw.visitMethod(ACC_PUBLIC or ACC_FINAL, "run", "($VM_FRAME_D)$OBJ", null, null)
        mv.visitCode()
        mv.visitInsn(ACONST_NULL)
        mv.visitInsn(ARETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
        cw.visitEnd()
        return cw.toByteArray()
    }
}
