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
    val self: Probe get() = this
    fun maybe(some: Boolean): Probe? = if (some) this else null
    fun unit() = Unit
    fun klass(): Class<*> = String::class.java
    fun value(v: NeonValue): NeonValue = v
    fun day(): java.time.DayOfWeek = java.time.DayOfWeek.MONDAY

    companion object {
        @JvmField var total = 3
        @JvmStatic fun add(a: Int, b: Int) = a + b
    }
}

class Callbacks {
    private var kept: Any? = null
    fun keep(f: java.util.function.Function<Any?, Any?>) { kept = f }
    fun kept(): Any? = kept
    fun apply(x: Any?): Any? = @Suppress("UNCHECKED_CAST") (kept as java.util.function.Function<Any?, Any?>).apply(x)
    fun run(r: Runnable): String { r.run(); return r.javaClass.name.substringBefore('$').substringAfterLast('.').take(4) }
    fun ints(op: java.util.function.IntBinaryOperator, a: Int, b: Int) = op.applyAsInt(a, b)
    fun compare(c: Comparator<Any?>, a: Any?, b: Any?) = c.compare(a, b)
    fun reversed(c: Comparator<Any?>, a: Any?, b: Any?): String = try { c.reversed().compare(a, b).toString() } catch (e: Exception) { e.javaClass.simpleName }
    fun greet(g: Greeter, who: String) = g.twice(who)
    fun same(a: Runnable, b: Runnable, c: Runnable) = "${a == b},${a.hashCode() == b.hashCode()},${a == c},$a"
    fun supply(s: java.util.function.Supplier<String>): String = try { s.get() } catch (e: Throwable) { "host saw " + e.javaClass.simpleName }
    fun predicate(p: java.util.function.Predicate<Any?>, v: Any?) = p.test(v) && p.negate().test(v)
    fun doubles(f: java.util.function.DoubleUnaryOperator, x: Double) = f.applyAsDouble(x)
    fun sorted(l: List<Any?>, c: Comparator<Any?>): String = l.sortedWith(c).joinToString(",")
    fun callable(c: java.util.concurrent.Callable<Any?>): Any? = c.call()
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
            // results of final host classes are wrapped directly: the same wrapper each time, null as null
            assertEquals("true,true,null,true", both("[p.self === p, p.maybe(true) === p, String(p.maybe(false)), p.day() === p.day()].join()"))
            assertEquals("undefined,function,object", both("[String(p.unit()), typeof p.klass(), typeof p.value({a: 1})].join()"))
        }
        assertEquals(19, n)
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

    /**
     * [names] of [src] compiled by the optimizing tier after [warm] ran interpreted (the sites' caches filled, the
     * invokers made and run), then [expr]; the tier's IR of each function too.
     */
    private fun withT2(src: String, names: List<String>, warm: String, expr: String, setup: (NeonContext) -> Unit): Pair<String, String> {
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(1 shl 30).backgroundCompilation(false).console(null)
            .hostAccess(access).build().newContext().use { ctx ->
                setup(ctx)
                ctx.eval(src)
                ctx.eval(warm)
                val ir = StringBuilder()
                for (n in names) {
                    val cb = (ctx.eval(n).raw as dev.mooner.neonjs.vm.JSClosure).code
                    val base = cb.baseline ?: dev.mooner.neonjs.jit.JvmCompiler.compile(cb)!!.also { cb.baseline = it; cb.compiled = it }
                    ir.append(dev.mooner.neonjs.jit.opt.IrPrinter.print(dev.mooner.neonjs.jit.opt.IrBuilder(cb, ints = true, elems = true).build()))
                    val t2 = dev.mooner.neonjs.jit.opt.T2.compile(cb, dev.mooner.neonjs.jit.CodeDefiners.default)
                        ?: fail("$n not compiled by T2: ${dev.mooner.neonjs.jit.opt.T2.failureReasons.keys}")
                    assertNotSame(base, t2)
                    dev.mooner.neonjs.jit.Jit.install(cb, t2)
                }
                return ctx.eval(expr).asString() to ir.toString()
            }
    }

    @Test
    fun optimizingTierCallsInvokersInPlace() {
        val src = """
            function lens(n) { var s = 0; for (var i = 0; i < n; i++) s += p.len(); return s }
            function calls(o, n) { var s = ''; for (var i = 0; i < n; i++) s += o.echo('a' + i) + o.twice(i) + o.join('x', i, i > 1, 0.5); return s }
            function text(o) { try { return String(o.twice(1.5)) } catch (e) { return e.name } }
            function fails(o) { try { return o.fail() } catch (e) { return 'caught ' + e.message } }
            function over(o) { return o.over(1) + o.over('s') }
            function count(o) { o.nothing(); o.nothing(); return o.calls }
            function reads(o, n) { var s = 0; for (var i = 0; i < n; i++) s += o.count + o.name.length + (o.label === null ? 1 : 0) + o.calls; return s }
        """.trimIndent()
        val expr = "[lens(10), calls(p, 3), text(p), fails(p), over(p), count(p), reads(p, 5), reads({count: 1, name: 'ab', label: null, calls: 2}, 3), " +
            // another receiver than the class the site saw: a JS object with the same names, a host object of another class
            "calls({echo: x => '[' + x + ']', twice: x => -x, join: () => '!'}, 2), lens(1), text({twice: x => x * 2})].join('|')"
        val warm = "lens(3); calls(p, 3); text(p); fails(p); over(p); count(p); reads(p, 3)"
        val expected = ctx(false).use { c -> c["p"] = Probe(); c.eval(src); c.eval(warm); c.eval(expr).asString() }
        for (stress in listOf(0, 3)) {
            val saved = dev.mooner.neonjs.jit.Jit.DEOPT_STRESS
            dev.mooner.neonjs.jit.Jit.DEOPT_STRESS = stress
            try {
                val (actual, ir) = withT2(src, listOf("lens", "calls", "text", "fails", "over", "count", "reads"), warm, expr) { it["p"] = Probe() }
                assertEquals(expected, actual, "deoptStress=$stress")
                // one overload: read and called in place; several: as any call
                assertEquals(8, Regex("HostCall").findAll(ir).count(), ir)
                assertEquals(8, Regex("HostMethod").findAll(ir).count(), ir)
                // fields and bean properties: read in place (count's `o.calls` and the four of reads)
                assertEquals(5, Regex("HostGet").findAll(ir).count(), ir)
            } finally {
                dev.mooner.neonjs.jit.Jit.DEOPT_STRESS = saved
            }
        }
    }

    @Test
    fun optimizingTierCallsInvokersInInlinedBodies() {
        // the host call and read are in a function compiled inlined: the frame's position is the inlined body's, as the
        // stack of an error thrown by a callback of the host method shows
        val src = """
            function inner(o, i) { return o.twice(i) + o.count }
            function outer(o, n) { var s = 0; for (var i = 0; i < n; i++) s += inner(o, i); return s }
            function inner2(o, f) { var r = o.apply(f, 1); return r }
            function outer2(o, f, n) { var s = 0; for (var i = 0; i < n; i++) s += inner2(o, f); return s }
            function stackOf(o) { try { return outer2(o, function boom(x) { throw new Error('in') }, 1) } catch (e) { return String(e.stack).split('\n').slice(0, 4).join(';') } }
        """.trimIndent()
        val warm = "outer(p, 40); outer2(p, x => x + 1, 40)"
        val expr = "[outer(p, 10), outer({twice: x => 1, count: 1}, 3), outer2(p, x => x * 2, 3), stackOf(p)].join('|')"
        val expected = ctx(false).use { c -> c["p"] = Probe(); c.eval(src); c.eval(warm); c.eval(expr).asString() }
        assertTrue(expected.contains("at boom") && expected.contains("at inner2") && expected.contains("at outer2"), expected)
        val (actual, ir) = withT2(src, listOf("outer", "outer2"), warm, expr) { it["p"] = Probe() }
        assertEquals(expected, actual)
        assertEquals(2, Regex("HostCall").findAll(ir).count(), ir)
        assertEquals(1, Regex("HostGet").findAll(ir).count(), ir)
        assertEquals(2, Regex("InlineEnter").findAll(ir).count(), ir)
    }

    private fun callbacks(script: String, times: Int = 2) = both(script, times) { it["c"] = Callbacks(); it["q"] = PackageTypes() }

    @Test
    fun interfacesImplementedByGeneratedClasses() {
        val n = made {
            // (the class's name: a generated one, not a proxy)
            assertEquals("3,Neon", callbacks("(function () { var k = 0; var name = c.run(() => { k += 3 }); return k + ',' + name })()", times = 1))
            assertEquals("7", callbacks("c.ints((a, b) => a + b, 3, 4)"))
            assertEquals("-1", callbacks("c.compare((a, b) => a - b, 1, 2)"))
            assertEquals("2.5", callbacks("c.doubles(x => x / 2, 5)"))
            assertEquals("1,2,3", callbacks("c.sorted([3, 1, 2], (a, b) => a - b)"))
            assertEquals("null", callbacks("String(c.callable(() => null))"))
            // a function answers every method, the interface's defaults too; an object the methods it has
            assertEquals("hi a/hi a", callbacks("c.greet({greet: w => 'hi ' + w}, 'a')"))
            assertEquals("twice a", callbacks("c.greet({greet: w => 'hi ' + w, twice: w => 'twice ' + w}, 'a')"))
            assertEquals("fn a", callbacks("c.greet(w => 'fn ' + w, 'a')"))
            assertTrue(callbacks("c.greet({}, 'a')").startsWith("threw TypeError: greet is not implemented"))
            callbacks("c.reversed((a, b) => a - b, 1, 2)")
            callbacks("c.predicate(v => v > 1, 2)")
            // what the function throws goes through the host's code; a result the method's type does not take is a TypeError
            assertEquals("host saw JSException", callbacks("c.supply(() => { throw new Error('no') })"))
            callbacks("c.supply(() => 5)")
            callbacks("c.ints(() => 'x', 1, 2)")
            callbacks("c.ints(() => 1.5, 1, 2)")
        }
        // Runnable, IntBinaryOperator, Comparator, DoubleUnaryOperator, Callable, Greeter, Predicate, Supplier (and the
        // methods of Callbacks called twice or more)
        assertTrue(n >= 8, "made: $n")
    }

    @Test
    fun implementationsKeepTheJsValuesIdentity() {
        // the function comes back as itself; two implementations of one function are equal; text as the proxies'
        assertEquals("true,5", callbacks("(function () { var f = x => x + 1; c.keep(f); return (c.kept() === f) + ',' + c.apply(4) })()"))
        assertEquals("true,true,false,JSProxy[Runnable]", callbacks("(function () { var f = () => 1, g = () => 2; return c.same(f, f, g) })()"))
        // an interface generated code cannot implement keeps its proxy
        assertEquals("to you/true", callbacks("q.ask(to => 'to ' + to)"))
    }

    @Test
    fun implementationsAreMadeAfterTheProxiesCalls() {
        HostInvokers.threshold = 8
        try {
            val a = HostAccess.builder(HostAccess.Level.ALL).build()
            ctx(true, a).use { c ->
                c["c"] = Callbacks()
                val f = c.eval("(function (n) { var s = 0; for (var i = 0; i < n; i++) s += c.ints((x, y) => x * y, i, 2); return s })")
                val name = c.eval("(function () { return c.run(() => {}) })")
                assertEquals(56.0, f.call(8).asDouble())
                // (the proxy class's name, then the generated one's once it is made)
                val deadline = System.nanoTime() + 20_000_000_000L
                while (System.nanoTime() < deadline) {
                    assertEquals(2.0 * (0 + 1 + 2 + 3), f.call(4).asDouble())
                    name.call()
                    if (name.call().asString() == "Neon") break
                    Thread.sleep(5)
                }
                assertEquals("Neon", name.call().asString())
                assertEquals(999000.0, f.call(1000).asDouble())
            }
        } finally {
            HostInvokers.threshold = 0
        }
    }
}
