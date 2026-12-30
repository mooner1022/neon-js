package dev.mooner.neonjs.android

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
import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.compiler.Compiler
import dev.mooner.neonjs.compiler.Source
import dev.mooner.neonjs.jit.CodeDefiner
import dev.mooner.neonjs.jit.GeneratedClass
import dev.mooner.neonjs.jit.IsolatedCodeDefiner
import dev.mooner.neonjs.jit.JvmCompiler
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.parser.ParseOptions
import dev.mooner.neonjs.parser.Parser
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** dx's translation of large compiled functions, measured in the dex it writes. */
class DxConverterTest {
    /** Keeps the classes it defines (as class files for dx: version 52). */
    private class Capturing : CodeDefiner {
        val classes = ArrayList<GeneratedClass>()
        private val isolated = IsolatedCodeDefiner()
        override val classFileVersion: Int get() = 52
        // (code past the size every platform compiles: the tests ask what the dex makes of it)
        override fun compilesMethod(name: String, bytes: ByteArray, method: String, codeLength: Int): Boolean = true
        override fun define(name: String, bytes: ByteArray, parent: ClassLoader): Class<*> {
            classes.add(GeneratedClass(name, bytes))
            return isolated.define(name, bytes, parent)
        }
    }

    /** The class of function [name] of [src], compiled by the baseline compiler, or the optimizing tier's with [t2]. */
    private fun compiled(src: String, name: String, t2: Boolean = false): GeneratedClass {
        val script = Compiler.compileScript(Parser.parse(src, ParseOptions()), Source("t.js", src))
        val fn = script.constants.filterIsInstance<CodeBlock>().first { it.name == name }
        val definer = Capturing()
        if (t2) T2.compile(fn, definer)!! else JvmCompiler.compile(fn, definer)!!
        return definer.classes.last()
    }

    @Test
    fun largeFunctionsStayUnderArtsCompileLimit() {
        // the optimizing tier gives values JVM locals, which unoptimized dx makes registers of their own: a function of
        // 80 statements has code past ART's limit unoptimized, and well under it optimized
        val body = (0 until 80).joinToString("\n") { k -> "  s = s * 1.000001 + a[(i + $k) % 7] - (s > 1e6 ? $k : 1);" }
        val cls = compiled("function big(a, i) { var s = 0;\n$body\n  return s; }", "big", t2 = true)
        val plain = largestCodeItem(DxConverter.toDex(listOf(cls), 26, Int.MAX_VALUE))
        val optimized = largestCodeItem(DxConverter.toDex(listOf(cls), 26, 9000))
        assertTrue(plain > ART_HUGE_METHOD, "unoptimized: $plain code units, optimized $optimized")
        assertTrue(optimized < ART_HUGE_METHOD && optimized * 2 < plain, "optimized: $optimized code units, unoptimized $plain")
    }

    @Test
    fun methodSizesAreReadFromTheDex() {
        val body = (0 until 80).joinToString("\n") { k -> "  s = s * 1.000001 + a[(i + $k) % 7] - (s > 1e6 ? $k : 1);" }
        val cls = compiled("function big(a, i) { var s = 0;\n$body\n  return s; }", "big", t2 = true)
        for (optimizeFrom in intArrayOf(9000, Int.MAX_VALUE)) {
            val dex = DxConverter.toDex(listOf(cls), 26, optimizeFrom)
            // `run` is the class's largest method (its exits are small)
            assertEquals(largestCodeItem(dex), DexSizes.largestMethod(dex, "run"))
        }
        assertEquals(-1, DexSizes.largestMethod(DxConverter.toDex(listOf(cls), 26, 9000), "noSuchMethod"))
    }

    @Test
    fun theDefinerAsksTheDexWhetherArtCompilesAMethod() {
        val body = (0 until 80).joinToString("\n") { k -> "  s = s * 1.000001 + a[(i + $k) % 7] - (s > 1e6 ? $k : 1);" }
        val cls = compiled("function big(a, i) { var s = 0;\n$body\n  return s; }", "big", t2 = true)
        // within ART's limit once dx optimizes it, whatever its JVM size; past it unoptimized
        assertTrue(DexCodeDefiner(converter = DxConverter).compilesMethod(cls.name, cls.bytes, "run", 9_000))
        val plain = object : DexConverter by DxConverter {
            override fun toDex(classes: List<GeneratedClass>, minSdk: Int): ByteArray = DxConverter.toDex(classes, minSdk, Int.MAX_VALUE)
        }
        assertFalse(DexCodeDefiner(converter = plain).compilesMethod(cls.name, cls.bytes, "run", 9_000))
        // at most HotSpot's size, nothing is translated
        assertTrue(DexCodeDefiner(converter = plain).compilesMethod(cls.name, cls.bytes, "run", 8_000))
    }

    @Test
    fun smallFunctionsAreNotOptimized() {
        val cls = compiled("function small(a, b) { return a * b + 1 }", "small")
        val dex = DxConverter.toDex(listOf(cls), 26, 9000)
        assertTrue(dex.contentEquals(DxConverter.toDex(listOf(cls), 26, Int.MAX_VALUE)))
    }

    @Test
    fun onlyClassesPastTheLimitAreOptimized() {
        val line = "  s = s * 1.000001 + a[(i + K) % 7] - (s > 1e6 ? K : 1);"
        val (large, small) = listOf(80, 12).map { n ->
            compiled("function big$n(a, i) { var s = 0;\n${(0 until n).joinToString("\n") { k -> line.replace("K", "$k") }}\n  return s; }", "big$n", t2 = true)
        }
        // the small one's own size without the optimizer: past a limit by the estimate, within it once made
        val made = largestCodeItem(DxConverter.toDex(listOf(small), 26, Int.MAX_VALUE))
        val cf = DirectClassFile(small.bytes, small.name.replace('.', '/') + ".class", true)
        cf.setAttributeFactory(StdAttributeFactory.THE_ONE)
        assertTrue(DxConverter.unoptimizedSize(cf) > made + 1)
        assertTrue(DxConverter.unoptimizedSize(cf, least = true) <= made, "made $made, at least ${DxConverter.unoptimizedSize(cf, least = true)}")
        val plain = DxConverter.toDex(listOf(small), 26, Int.MAX_VALUE)
        assertTrue(plain.contentEquals(DxConverter.toDex(listOf(small), 26, made + 1)), "within the limit")
        assertFalse(plain.contentEquals(DxConverter.toDex(listOf(small), 26, made)), "at the limit")
        // each class of a batch by its own size
        val sizes = DexSizes.largestMethods(DxConverter.toDex(listOf(large, small), 26, made + 1))
        val without = DexSizes.largestMethods(DxConverter.toDex(listOf(large, small), 26, Int.MAX_VALUE))
        val (l, s) = listOf(large, small).map { it.name.replace('.', '/') }
        assertEquals(setOf(l, s), sizes.keys)
        assertEquals(made, sizes[s])
        assertTrue(sizes[l]!! * 2 < without[l]!!, "$sizes, without the optimizer $without")
    }

    @Test
    fun translationsAtOnceMakeTheSameDex() {
        val line = "  s = s * 1.000001 + a[(i + K) % 7] - (s > 1e6 ? K : 1);"
        val classes = listOf(5, 12, 20, 80).map { n ->
            compiled("function f$n(a, i) { var s = 0;\n${(0 until n).joinToString("\n") { k -> line.replace("K", "$k") }}\n  return s; }", "f$n", t2 = true)
        }
        val alone = classes.map { DxConverter.toDex(listOf(it), 26) }
        val pool = Executors.newFixedThreadPool(4)
        try {
            val made = (0 until 80).map { k -> pool.submit<ByteArray> { DxConverter.toDex(listOf(classes[k % classes.size]), 26) } }
            for ((k, m) in made.withIndex()) assertTrue(alone[k % classes.size].contentEquals(m.get()), "translation $k")
        } finally {
            pool.shutdownNow()
        }
        translateOthers()
        for (c in classes) assertEquals(emptyList<String>(), keptByDx(c), c.name)
    }

    /** Has the tables of dx rid of the classes translated before: as many others are, as leave entries in them. */
    private fun translateOthers() {
        for (c in others) DxConverter.toDex(listOf(c), 26)
    }

    private val others by lazy { (0 until DxTables.MOST_KEPT).map { compiled("function other$it(a, b) { return a * b + $it }", "other$it") } }

    @Test
    fun dxKeepsLittleOfTheClassesItTranslated() {
        // each generated class has a name of its own: what dx's static tables kept of them filled the heap of a program
        // that goes on compiling
        val body = (0 until 80).joinToString("\n") { k -> "  s = s * 1.000001 + a[(i + $k) % 7] - (s > 1e6 ? $k : 1);" }
        val small = (0 until 20).map { compiled("function small$it(a, b) { return a * b + $it }", "small$it", t2 = it % 2 == 0) }
        val large = compiled("function big(a, i) { var s = 0;\n$body\n  return s; }", "big", t2 = true)
        for (c in small) DxConverter.toDex(listOf(c), 26)
        DxConverter.toDex(small + large, 26, 9000) // (dx's optimizer has the large one)
        val kept = (small + large + others).onEach { DxConverter.toDex(listOf(it), 26) }.count { keptByDx(it).isNotEmpty() }
        assertTrue(kept < DxTables.MOST_KEPT, "entries of $kept classes")
        for (c in small + large) assertEquals(emptyList<String>(), keptByDx(c), c.name)
        // nor of one it cannot translate
        val broken = GeneratedClass(large.name, large.bytes.copyOf(large.bytes.size / 2))
        assertThrows(RuntimeException::class.java) { DxConverter.toDex(small + broken, 26) }
        translateOthers()
        for (c in small + broken) assertEquals(emptyList<String>(), keptByDx(c), c.name)
        // nor of a class that makes arrays of itself, as an enum class does: the type of such an array is in all of the
        // tables. (What the check looks for is there once dx itself translates it.)
        for (e in listOf(LazyThreadSafetyMode::class, DeprecationLevel::class, AnnotationTarget::class, RegexOption::class, CharCategory::class)) {
            val enum = GeneratedClass(e.java.name, e.java.getResourceAsStream("${e.java.simpleName}.class")!!.readBytes())
            dxAlone(enum)
            assertEquals(setOf("Prototype", "RegisterSpec", "Type", "CstType"), keptByDx(enum).map { it.substringBefore(' ') }.toSet())
            DxConverter.toDex(listOf(enum), 26)
            translateOthers()
            assertEquals(emptyList<String>(), keptByDx(enum))
        }
    }

    @Test
    fun aTranslationKeepsItsTypesWhenAnotherOfTheClassEnds() {
        val body = (0 until 80).joinToString("\n") { k -> "  s = s * 1.000001 + a[(i + $k) % 7] - (s > 1e6 ? $k : 1);" }
        val small = compiled("function small(a, b) { return a * b + 1 }", "small")
        val large = (0 until 8).map { compiled("function big$it(a, i) { var s = 0;\n$body\n  return s; }", "big$it", t2 = true) }
        val (descriptor, started) = listOf(small, large[0]).map { "L${it.name.replace('.', '/')};" }
        val types = dxTable(Type::class.java, "internTable")
        val pool = Executors.newSingleThreadExecutor()
        var seen = false
        try {
            for (attempt in 1..20) {
                translateOthers()
                DxConverter.toDex(listOf(small), 26) // (its entries are to go with the next ones, but for the translation that follows)
                // small first, then the optimizer's work on the large ones
                val long = pool.submit<ByteArray> { DxConverter.toDex(listOf(small) + large, 26, 9000) }
                while (types[started] == null && !long.isDone) Thread.onSpinWait()
                val type = types[descriptor]
                DxConverter.toDex(listOf(small), 26)
                translateOthers()
                val after = types[descriptor]
                seen = !long.isDone // (else this thread had to wait for a processor: once more)
                long.get()
                if (seen) {
                    assertSame(type!!, after)
                    break
                }
            }
        } finally {
            pool.shutdown()
        }
        assertTrue(seen, "no translation ended during the longer one")
        translateOthers()
        assertEquals(emptyList<String>(), keptByDx(small))
    }

    @Test
    fun othersMayUseDxAtTheSameTime() {
        // another library that translates with dx has its types in the same tables, and compares them by identity
        val body = (0 until 40).joinToString("\n") { k -> "  s = s * 1.000001 + a[(i + $k) % 7] - (s > 1e6 ? $k : 1);" }
        val theirs = compiled("function theirs(a, i) { var s = 0;\n$body\n  return s; }", "theirs", t2 = true)
        val ours = (0 until 20).map { compiled("function ours$it(a, b) { return a * b + $it }", "ours$it") }
        val expected = dxAlone(theirs)
        val done = AtomicBoolean()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val converters = List(2) { pool.submit { while (!done.get()) for (c in ours) DxConverter.toDex(listOf(c), 26) } }
            repeat(100) { assertTrue(expected.contentEquals(dxAlone(theirs)), "translation $it") }
            done.set(true)
            for (c in converters) c.get()
        } finally {
            done.set(true)
            pool.shutdown()
        }
    }

    @Test
    fun theSizeEstimateIsNoLessThanWhatDxMakes() {
        // the estimate decides which classes are optimized: one under what dx makes could leave a method past ART's
        // limit; checked over code of both tiers, with few locals and with hundreds
        val shapes = listOf(
            "  s = s * 1.000001 + a[(i + K) % 7] - (s > 1e6 ? K : 1);",
            "  o.x = o.x + a[K % 7] * s; s = s + o.y;",
            "  if (a[K % 7] > s) s = s - K; else s = s + a.length;",
        )
        for (shape in shapes) for (n in listOf(10, 25, 40, 80)) for (t2 in listOf(false, true)) {
            val body = (0 until n).joinToString("\n") { k -> shape.replace("K", k.toString()) }
            val cls = try {
                compiled("function big(a, i, o) { var s = 0;\n$body\n  return s; }", "big", t2)
            } catch (_: NullPointerException) {
                continue // past the optimizing tier's limit
            }
            val cf = DirectClassFile(cls.bytes, cls.name.replace('.', '/') + ".class", true)
            cf.setAttributeFactory(StdAttributeFactory.THE_ONE)
            val plain = largestCodeItem(DxConverter.toDex(listOf(cls), 26, Int.MAX_VALUE))
            assertTrue(DxConverter.unoptimizedSize(cf) >= plain, "$n of '$shape' (t2 $t2): estimated ${DxConverter.unoptimizedSize(cf)}, made $plain")
        }
    }

    private companion object {
        /** ART does not compile a method of more code units than this (CompilerOptions' huge method threshold). */
        const val ART_HUGE_METHOD = 10_000

        /** The dex of [c] made by dx itself, as any other user of it does. */
        fun dxAlone(c: GeneratedClass): ByteArray {
            val options = DexOptions().apply { minSdkVersion = 26 }
            val dex = DexFile(options)
            val cf = DirectClassFile(c.bytes, c.name.replace('.', '/') + ".class", true)
            cf.setAttributeFactory(StdAttributeFactory.THE_ONE)
            dex.add(CfTranslator.translate(DxContext(), cf, null, CfOptions(), options, dex))
            return dex.toDex(null, false)
        }

        /** What dx's static tables hold of class [c]. */
        fun keptByDx(c: GeneratedClass): List<String> {
            val descriptor = "L${c.name.replace('.', '/')};"
            return listOf(
                Prototype::class.java to "internTable", RegisterSpec::class.java to "theInterns",
                Type::class.java to "internTable", CstType::class.java to "interns",
            ).flatMap { (of, field) -> dxTable(of, field).map { (k, v) -> "${of.simpleName} $k $v" }.filter { descriptor in it } }
        }

        fun dxTable(of: Class<*>, field: String) = of.getDeclaredField(field).apply { isAccessible = true }.get(null) as Map<*, *>

        /** The `insns_size` of the largest code item in dex file [dex]. */
        fun largestCodeItem(dex: ByteArray): Int {
            val r = Reader(dex)
            r.pos = r.int(0x34) // map_list
            val n = r.u4()
            var codeOff = -1
            var codeCount = 0
            repeat(n) {
                val type = r.u2()
                r.u2()
                val size = r.u4()
                val off = r.u4()
                if (type == 0x2001) { codeOff = off; codeCount = size }
            }
            check(codeOff >= 0) { "no code items" }
            r.pos = codeOff
            var max = 0
            repeat(codeCount) {
                r.pos = (r.pos + 3) and 3.inv()
                r.u2(); r.u2(); r.u2()
                val tries = r.u2()
                r.u4()
                val insns = r.u4()
                max = maxOf(max, insns)
                r.pos += insns * 2
                if (tries > 0) {
                    if (insns % 2 == 1) r.pos += 2
                    r.pos += tries * 8
                    repeat(r.uleb()) {
                        val handlers = r.sleb()
                        repeat(abs(handlers)) { r.uleb(); r.uleb() }
                        if (handlers <= 0) r.uleb()
                    }
                }
            }
            return max
        }
    }

    private class Reader(val b: ByteArray) {
        var pos = 0
        fun int(at: Int) = (b[at].toInt() and 0xff) or ((b[at + 1].toInt() and 0xff) shl 8) or
            ((b[at + 2].toInt() and 0xff) shl 16) or ((b[at + 3].toInt() and 0xff) shl 24)
        fun u2() = ((b[pos].toInt() and 0xff) or ((b[pos + 1].toInt() and 0xff) shl 8)).also { pos += 2 }
        fun u4() = int(pos).also { pos += 4 }
        fun uleb(): Int {
            var result = 0
            var shift = 0
            while (true) {
                val v = b[pos++].toInt() and 0xff
                result = result or ((v and 0x7f) shl shift)
                if (v < 0x80) return result
                shift += 7
            }
        }
        fun sleb(): Int {
            var result = 0
            var shift = 0
            var v: Int
            do {
                v = b[pos++].toInt() and 0xff
                result = result or ((v and 0x7f) shl shift)
                shift += 7
            } while (v >= 0x80)
            return if (shift < 32 && (v and 0x40) != 0) result or (-1 shl shift) else result
        }
    }
}
