package dev.mooner.neonjs

import dev.mooner.neonjs.interop.HostInvokers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes

class Probe {
    @JvmField var count = 7
    @JvmField var label: String? = null
    @JvmField val big = 1L shl 60
    var calls = 0

    fun len(): Double = 5.0
    fun text(): String? = label
    fun nothing() { calls++ }
    fun twice(x: Int) = x * 2
    fun half(x: Double) = x / 2
    fun wide(x: Long): Long = x + 1
    fun flag(b: Boolean) = !b
    fun letter(i: Int): Char = 'a' + i
    fun tiny(b: Byte): Byte = b
    fun echo(s: String) = "<$s>"
    fun seq(s: CharSequence) = s.length
    fun kind(o: Any?): String = if (o == null) "null" else o.javaClass.simpleName
    fun boxed(i: Int?): String = i?.toString() ?: "none"
    fun same(p: Probe) = p === this
    fun size(l: List<*>) = l.size
    fun arr(xs: IntArray, n: Int) = xs.size + n
    fun join(a: String, b: Int, c: Boolean, d: Double) = "$a|$b|$c|$d"
    fun fail(): String = throw IllegalStateException("boom")
    fun over(x: Int) = "int"
    fun over(x: String) = "string"
    fun over(x: Int, y: Int) = "two"
    fun many(vararg xs: Int) = xs.sum()
    fun apply(f: java.util.function.IntUnaryOperator, x: Int) = f.applyAsInt(x)
    fun uuid(u: java.util.UUID) = u.version()
    val name: String get() = "probe"

    companion object {
        @JvmField var total = 3
        @JvmStatic fun add(a: Int, b: Int) = a + b
    }
}

/**
 * Host members called by their generated invokers (dev.mooner.neonjs.interop.HostInvokers) give what reflection gives:
 * every script here runs in a context with invokers made at the first call and in one without them.
 */
class HostInvokerTest {
    companion object {
        private var saved = 0

        @BeforeAll @JvmStatic
        fun direct() {
            saved = HostInvokers.threshold
            HostInvokers.threshold = 0
        }

        @AfterAll @JvmStatic
        fun restore() {
            HostInvokers.threshold = saved
        }
    }

    private val access = HostAccess.builder(HostAccess.Level.ALL).allowLookup { true }.build()

    private fun ctx(direct: Boolean, access: HostAccess = this.access) =
        NeonEngine.builder().hostAccess(access).directHostCalls(direct).console(null)
            .sandbox(SandboxPolicy.builder().exposeJavaGlobal(true).build()).build().newContext()

    /** What [script] (run [times] times) gives with invokers and without, which must be the same; errors as their text. */
    private fun both(script: String, times: Int = 3, access: HostAccess = this.access, setup: (NeonContext) -> Unit = { it["p"] = Probe() }): String {
        val results = listOf(true, false).map { direct ->
            ctx(direct, access).use { c ->
                setup(c)
                val f = c.eval("(function () { try { return String($script) } catch (e) { return 'threw ' + e } })")
                (0 until times).map { f.call().asString() }.joinToString("\n")
            }
        }
        assertEquals(results[1], results[0], script)
        return results[0].lineSequence().last()
    }

    private fun made(block: () -> Unit): Int {
        val before = HostInvokers.made.get()
        block()
        return HostInvokers.made.get() - before
    }

    @Test
    fun resultsOfEveryKind() {
        val n = made {
            assertEquals("5", both("p.len()"))
            assertEquals("null", both("p.text()"))
            assertEquals("x", both("(p.label = 'x', p.text())"))
            assertEquals("undefined", both("p.nothing()"))
            assertEquals("42", both("p.twice(21)"))
            assertEquals("1.25", both("p.half(2.5)"))
            assertEquals("9007199254740993", both("p.wide(9007199254740992)"))
            assertEquals("bigint", both("typeof p.wide(9007199254740992)"))
            assertEquals("number", both("typeof p.wide(1)"))
            assertEquals("true", both("p.flag(false)"))
            assertEquals("c", both("p.letter(2)"))
            assertEquals("7", both("p.tiny(7)"))
            assertEquals("<a>", both("p.echo('a')"))
            assertEquals("a|1|true|2.5", both("p.join('a', 1, true, 2.5)"))
            assertEquals("true", both("p.same(p)"))
            assertEquals("probe", both("p.name"))
        }
        assertEquals(13, n)
    }

    @Test
    fun argumentsAsTheBridgeConvertsThem() {
        // the kinds converted in the generated code, and the others, which go through the bridge
        assertEquals("3", both("p.seq('abc')"))
        assertEquals("6", both("p.seq('abc' + String(123))"))
        assertEquals("String,Integer,Long,Double,Boolean,null,null,Probe", both(
            "[p.kind('s'), p.kind(1), p.kind(2 ** 40), p.kind(1.5), p.kind(true), p.kind(null), p.kind(undefined), p.kind(p)].join()"))
        assertEquals("7,none,none", both("[p.boxed(7), p.boxed(null), p.boxed(undefined)].join()"))
        assertEquals("3", both("p.size([1, 2, 3])"))
        assertEquals("2", both("p.size(Java.type('java.util.Arrays').asList('a', 'b'))"))
        assertEquals("<1>", both("p.echo(Java.type('java.lang.String').valueOf(1))"))
        assertEquals("11", both("p.apply(x => x + 1, 10)"))
        assertEquals("-4", both("p.twice(-2)"))
        assertEquals("0", both("p.twice(-0)"))
        assertEquals("4294967296", both("p.wide(4294967295)"))
    }

    @Test
    fun callsThatAreNotTheMembers() {
        // what the member does not take is refused as reflection's path refuses it, before anything is converted
        for (s in listOf("p.twice(1.5)", "p.twice('1')", "p.twice()", "p.twice(1, 2)", "p.twice(2 ** 31)", "p.twice(NaN)", "p.twice(null)",
            "p.wide(2 ** 63)", "p.wide(-(2 ** 63))", "p.wide(0.5)", "p.flag(1)", "p.echo(1)", "p.echo({})", "p.same({})", "p.same(null)",
            "p.half('x')", "p.tiny(300)", "p.letter('a')", "p.join('a', 1, true)", "p.join(1, 1, true, 1)",
            "p.join('a', 1, true, {valueOf() { throw 1 }})", "p.size(1)")) {
            both(s)
        }
        assertTrue(both("p.twice(1.5)").startsWith("threw TypeError: No applicable overload"))
        assertEquals("9223372036854775808", both("p.wide(2 ** 63 - 1024) + 1023n"))
        // an argument is converted only once all are known to be taken: the array's getter must not run
        assertEquals("0,1", both("(function () { var n = 0, a = [1]; Object.defineProperty(a, 0, {get() { n++; return 1 }}); " +
            "try { p.arr(a, 'x') } catch (e) {} var before = n; p.arr(a, 1); return before + ',' + (n > before ? 1 : 0) })()", times = 2))
    }

    @Test
    fun exceptionsAreTheHosts() {
        val text = both("(function () { try { p.fail() } catch (e) { return [e.name, e.message, e instanceof Error].join() } })()")
        assertTrue(text.contains("boom"), text)
        ctx(true).use { c ->
            c["p"] = Probe()
            repeat(3) {
                val e = assertThrows(NeonException::class.java) { c.eval("p.fail()") }
                assertTrue(e.cause is IllegalStateException || generateSequence(e as Throwable) { it.cause }.any { it is IllegalStateException }, e.toString())
            }
        }
    }

    @Test
    fun overloadsStaticsAndFields() {
        assertEquals("int,string,two", both("[p.over(1), p.over('1'), p.over(1, 2)].join()"))
        assertEquals("threw TypeError: No applicable overload for over with arguments (boolean)", both("p.over(true)"))
        assertEquals("5", both("P.add(2, 3)") { it.exposeClass("P", Probe::class.java) })
        assertEquals("7,8,,x", both("[(p.count = 7, p.count), (p.count = 8, p.count), (p.label = null, p.label), (p.label = 'x', p.label)].join()"))
        assertEquals("1152921504606846976", both("p.big"))
        assertEquals("3", both("P.total") { it.exposeClass("P", Probe::class.java) })
        assertEquals("6", both("p.many(1, 2, 3)"))
        assertEquals("true,true,false", both("[q.hidden(null), q.hidden(undefined), q.hidden(q.make())].join()") { it["q"] = PackageTypes() })
    }

    @Test
    fun membersLeftToReflection() {
        // varargs, a parameter type generated code cannot name, methods that look at their caller
        ctx(true, HostAccess.builder(HostAccess.Level.ALL).defaultDenyList(false).allowLookup { true }.build()).use { c ->
            c["p"] = Probe()
            c["q"] = PackageTypes()
            assertEquals(0, made { repeat(3) { c.eval("p.many(1, 2); q.hidden(null); q.make()") } })
            assertEquals(0, made { repeat(3) { c.eval("Java.type('java.lang.Class').forName('java.lang.String'); Java.type('java.lang.Thread').currentThread()") } })
            assertEquals(1, made { repeat(3) { c.eval("Java.type('java.lang.Math').abs(-1.5)") } })
        }
    }

    @Test
    fun mappedTypesGoThroughTheBridge() {
        val mapped = HostAccess.builder(HostAccess.Level.ALL)
            .targetTypeMapping(String::class.java, java.util.UUID::class.java, { it.length == 36 }, { java.util.UUID.fromString(it) })
            .targetTypeMapping(java.lang.Double::class.java, String::class.java, null, { "n$it" })
            .build()
        assertEquals("4", both("p.uuid('123e4567-e89b-42d3-a456-426614174000')", access = mapped))
        assertEquals("<n1.0>,<a>", both("[p.echo(1), p.echo('a')].join()", access = mapped))
        assertTrue(both("p.uuid('short')", access = mapped).startsWith("threw TypeError"))
    }

    @Test
    fun classOfAnotherLoader() {
        // a class the engine's loader does not see: the generated class is defined under the class's own loader
        val cw = ClassWriter(ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC or Opcodes.ACC_SUPER, "elsewhere/Thing", null, "java/lang/Object", null)
        cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode(); visitVarInsn(Opcodes.ALOAD, 0); visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitInsn(Opcodes.RETURN); visitMaxs(0, 0); visitEnd()
        }
        cw.visitMethod(Opcodes.ACC_PUBLIC, "self", "(Lelsewhere/Thing;I)Lelsewhere/Thing;", null, null).apply {
            visitCode(); visitVarInsn(Opcodes.ALOAD, 1); visitInsn(Opcodes.ARETURN); visitMaxs(0, 0); visitEnd()
        }
        cw.visitMethod(Opcodes.ACC_PUBLIC, "three", "()I", null, null).apply {
            visitCode(); visitInsn(Opcodes.ICONST_3); visitInsn(Opcodes.IRETURN); visitMaxs(0, 0); visitEnd()
        }
        cw.visitEnd()
        val bytes = cw.toByteArray()
        val loader = object : ClassLoader(javaClass.classLoader) {
            val cls: Class<*> = defineClass("elsewhere.Thing", bytes, 0, bytes.size)
        }
        val thing = loader.cls.getDeclaredConstructor().newInstance()
        val n = made {
            assertEquals("3,true", both("[t.three(), t.self(t, 1) === t].join()") { it["t"] = thing })
        }
        assertEquals(2, n)
    }

    @Test
    fun invokersAreSharedByThePolicysContexts() {
        val a = HostAccess.builder(HostAccess.Level.ALL).build()
        val first = made { ctx(true, a).use { c -> c["p"] = Probe(); repeat(2) { assertEquals(4.0, c.eval("p.twice(2)").asDouble()) } } }
        val second = made { ctx(true, a).use { c -> c["p"] = Probe(); repeat(2) { assertEquals(4.0, c.eval("p.twice(2)").asDouble()) } } }
        assertEquals(1, first)
        assertEquals(0, second)
        // and none where the engine turns them off
        assertEquals(0, made { ctx(false, HostAccess.builder(HostAccess.Level.ALL).build()).use { c -> c["p"] = Probe(); repeat(3) { c.eval("p.twice(2)") } } })
    }

    @Test
    fun madeInTheBackgroundAfterTheThreshold() {
        HostInvokers.threshold = 8
        try {
            ctx(true, HostAccess.builder(HostAccess.Level.ALL).build()).use { c ->
                c["p"] = Probe()
                val before = HostInvokers.made.get()
                val f = c.eval("(function (n) { var s = 0; for (var i = 0; i < n; i++) s += p.twice(i) + p.count; return s })")
                assertEquals(8.0 * 7 + 56, f.call(8).asDouble())
                assertEquals(before, HostInvokers.made.get())
                f.call(4)
                val deadline = System.nanoTime() + 20_000_000_000L
                while (HostInvokers.made.get() < before + 2 && System.nanoTime() < deadline) Thread.sleep(5)
                assertEquals(before + 2, HostInvokers.made.get())
                assertEquals(1000.0 * 7 + 999000, f.call(1000).asDouble())
            }
        } finally {
            HostInvokers.threshold = 0
        }
    }
}
