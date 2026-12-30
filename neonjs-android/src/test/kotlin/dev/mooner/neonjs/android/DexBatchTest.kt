package dev.mooner.neonjs.android

import dev.mooner.neonjs.ExecutionMode
import dev.mooner.neonjs.NeonEngine
import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.compiler.Compiler
import dev.mooner.neonjs.compiler.Source
import dev.mooner.neonjs.jit.GeneratedClass
import dev.mooner.neonjs.jit.JvmCompiler
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.parser.ParseOptions
import dev.mooner.neonjs.parser.Parser
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Stands in for a dex converter on a JVM: the "dex file" is the dex magic followed by the class files. */
private class FakeConverter : DexConverter {
    val calls = AtomicInteger()
    val classes = AtomicInteger()
    override val id: String get() = "fake"
    override val classFileVersion: Int get() = 52

    override fun toDex(classes: List<GeneratedClass>, minSdk: Int): ByteArray {
        calls.incrementAndGet()
        this.classes.addAndGet(classes.size)
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { o ->
            o.write("dex\n035\u0000".toByteArray())
            o.writeInt(classes.size)
            for (c in classes) {
                o.writeUTF(c.name)
                o.writeInt(c.bytes.size)
                o.write(c.bytes)
            }
        }
        return out.toByteArray()
    }
}

/** Stands in for InMemoryDexClassLoader: defines the class files of a [FakeConverter] "dex file", each after [loading]. */
private class FakeLoaders(override val registersAtOnce: Boolean = true, private val loading: () -> Unit = {}) : DexLoaders {
    val created = AtomicInteger()
    override val hasInMemory get() = true
    override val hasFile get() = false

    override fun inMemory(dex: ByteArray, parent: ClassLoader): ClassLoader {
        created.incrementAndGet()
        return object : ClassLoader(parent) {
            private val classes = HashMap<String, ByteArray>()

            init {
                val inp = DataInputStream(dex.inputStream())
                inp.skipBytes(8)
                repeat(inp.readInt()) {
                    val name = inp.readUTF()
                    val bytes = ByteArray(inp.readInt())
                    inp.readFully(bytes)
                    classes[name] = bytes
                }
            }

            override fun findClass(name: String): Class<*> {
                val b = classes[name] ?: throw ClassNotFoundException(name)
                loading()
                return defineClass(name, b, 0, b.size)
            }
        }
    }

    override fun fromFile(file: File, dir: File, parent: ClassLoader): ClassLoader? = null
}

/** DexCodeDefiner's batching and cache directory, on a JVM (with stand-ins for dx and the dalvik class loaders). */
class DexBatchTest {
    private fun function(src: String, name: String): CodeBlock {
        val script = Compiler.compileScript(Parser.parse(src, ParseOptions()), Source("t.js", src))
        return script.constants.filterIsInstance<CodeBlock>().first { it.name == name }
    }

    private fun blocks() = listOf(
        function("function a(x) { return x + 1 }", "a"),
        function("function b(x) { return x * 2 }", "b"),
        function("function c(x) { return x - 3 }", "c"),
    )

    @Test
    fun aBatchSharesOneDexFileAndLoader() {
        val conv = FakeConverter()
        val loaders = FakeLoaders()
        val definer = DexCodeDefiner(null, 26, conv, loaders)
        val r = JvmCompiler.compileAll(blocks(), definer)
        assertTrue(r.all { it != null })
        assertEquals(2, conv.calls.get(), "the probe class, then the batch")
        assertEquals(2, loaders.created.get())
    }

    @Test
    fun theRealConverterPutsABatchInOneDexFile() {
        val before = DexCheckingDefiner.batches.get()
        val converted = DexCheckingDefiner.converted.get()
        val r = JvmCompiler.compileAll(blocks(), DexCheckingDefiner(DxConverter))
        assertTrue(r.all { it != null })
        assertEquals(2, DexCheckingDefiner.batches.get() - before, "the probe class, then the batch")
        assertEquals(4, DexCheckingDefiner.converted.get() - converted)
    }

    @Test
    fun whereArtMayStopOneThreadLoadsAtATime(@TempDir dir: File) {
        // ART before Android 10: DexCodeDefiner.load
        val classes = classesOf(blocks())
        val loading = AtomicInteger()
        val loaded = AtomicInteger()
        val loaders = FakeLoaders(registersAtOnce = false) {
            assertEquals(1, loading.incrementAndGet())
            Thread.sleep(1)
            loading.decrementAndGet()
            loaded.incrementAndGet()
        }
        // (new definers for each class: the lock is ART's, one for the process. With a directory: made, then found)
        atOnce(4) { thread ->
            for (c in classes) for (d in listOf(null, File(dir, "$thread"), File(dir, "$thread"))) {
                DexCodeDefiner(d, 26, FakeConverter(), loaders).define(c.name, c.bytes, javaClass.classLoader)
                DexCodeDefiner(d, 26, FakeConverter(), loaders).defineOnce(c.name, c.bytes, javaClass.classLoader)
            }
        }
        assertEquals(4 * classes.size * 6, loaded.get())
    }

    @Test
    fun elsewhereThreadsLoadAtTheSameTime() {
        val classes = classesOf(blocks())
        val both = CyclicBarrier(2)
        val definer = DexCodeDefiner(null, 26, FakeConverter(), FakeLoaders { both.await(30, TimeUnit.SECONDS) })
        atOnce(2) { for (c in classes) definer.define(c.name, c.bytes, javaClass.classLoader) }
    }

    /** The class files made of [blocks]. */
    private fun classesOf(blocks: List<CodeBlock>): List<GeneratedClass> {
        val made = ArrayList<GeneratedClass>()
        val conv = FakeConverter()
        val keeping = object : DexConverter by conv {
            override fun toDex(classes: List<GeneratedClass>, minSdk: Int) = conv.toDex(classes, minSdk).also { made.addAll(classes) }
        }
        assertTrue(JvmCompiler.compileAll(blocks, DexCodeDefiner(null, 26, keeping, FakeLoaders())).all { it != null })
        return made
    }

    /** Runs [body] in [threads] threads, given their numbers; throws what one of them threw. */
    private fun atOnce(threads: Int, body: (Int) -> Unit) {
        val pool = Executors.newFixedThreadPool(threads)
        try {
            for (f in (0 until threads).map { pool.submit { body(it) } }) f.get()
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun theCacheDirectoryKeepsConvertedCodeAcrossLaunches(@TempDir dir: File) {
        val conv = FakeConverter()
        val first = JvmCompiler.compileAll(blocks(), DexCodeDefiner(dir, 26, conv, FakeLoaders()))
        assertTrue(first.all { it != null })
        assertEquals(2, conv.calls.get())
        val dexFiles = dir.listFiles { f -> f.name.endsWith(".dex") }!!
        assertEquals(2, dexFiles.size, "the probe's dex file and the batch's")
        assertTrue(dexFiles.none { it.canWrite() }, "dex files are read-only")
        assertEquals(4, dir.listFiles { f -> f.name.endsWith(".idx") }!!.size, "one index entry per class")

        // a new definer, as after a restart: everything comes from the directory
        val loaders = FakeLoaders()
        // (on this thread: a block being compiled as the context closes would be stored while the directory is deleted)
        val engine = NeonEngine.builder().executionMode(ExecutionMode.COMPILED).backgroundCompilation(false)
            .codeDefiner(DexCodeDefiner(dir, 26, conv, loaders)).console(null).build()
        val again = JvmCompiler.compileAll(blocks(), engine.codeDefiner!!)
        assertTrue(again.all { it != null })
        assertEquals(2, conv.calls.get(), "nothing converted again")
        assertEquals(2, loaders.created.get(), "one loader per dex file")
        engine.newContext().use { assertEquals(8, it.eval("function b(x) { return x * 2 } b(4)").asInt()) }
    }

    /** The optimizing tier's classes are made for what one context saw: no launch reads another's, so none is kept. */
    @Test
    fun theOptimizingTiersCodeIsNotKept(@TempDir dir: File) {
        fun files() = dir.list()!!.sorted()
        val src = "function sq(x) { return x * x } function sum(n) { var s = 0; for (var i = 0; i < n; i++) s += sq(i); return s } sum(50); sum(50)"
        fun launch(tier2: Boolean): Int {
            val conv = FakeConverter()
            val engine = NeonEngine.builder().executionMode(ExecutionMode.COMPILED).optimizingTier(tier2).backgroundCompilation(false)
                .codeDefiner(DexCodeDefiner(dir, 26, conv, FakeLoaders())).console(null).build()
            engine.newContext().use { assertEquals(40425, it.eval(src).asInt()) }
            return conv.calls.get()
        }
        assertTrue(launch(true) > 0)
        val kept = files()
        assertTrue(kept.isNotEmpty())
        val before = T2.compiledCount.get()
        val converted = launch(true)
        assertTrue(T2.compiledCount.get() > before, "the tier made code")
        assertEquals((T2.compiledCount.get() - before).toInt(), converted, "its classes alone were converted again")
        assertEquals(kept, files(), "and not kept")
    }

    @Test
    fun aMissingDexFileIsConvertedAgain(@TempDir dir: File) {
        val conv = FakeConverter()
        JvmCompiler.compileAll(blocks(), DexCodeDefiner(dir, 26, conv, FakeLoaders()))
        for (f in dir.listFiles { f -> f.name.endsWith(".dex") }!!) {
            f.setWritable(true)
            assertTrue(f.delete())
        }
        val r = JvmCompiler.compileAll(blocks(), DexCodeDefiner(dir, 26, conv, FakeLoaders()))
        assertTrue(r.all { it != null })
        assertEquals(4, conv.calls.get())
        assertEquals(8, conv.classes.get())
    }
}
