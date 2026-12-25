package dev.mooner.neonjs

import dev.mooner.neonjs.jit.CodeDefiner
import dev.mooner.neonjs.jit.CodeDefiners
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.jit.opt.T2Code
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/** What is made once instead of at every turn of a loop: strings that grow (Appends), and scopes (T2Code.startedAgain). */
class LoopsTest {
    @Test
    fun appendedStrings() = Programs.assertAsTheInterpreter("appended-strings.js", 250, 6, 40)

    @Test
    fun stringsAreClosedBeforeOthersHaveThem() {
        val ir = Programs.ir("var a = []; function f(n) { var s = ''; for (var i = 0; i < n; i++) { s += 'x'; if (i & 1) a.push(s) } return s }", "f", "f(9)")
        val lines = ir.lines()
        assertTrue(lines.any { "ADD in place" in it }, ir)
        for (use in listOf("arrayPush", "Return")) assertTrue("CloseString" in lines[lines.indexOfFirst { use in it } - 1], ir)
    }

    /** The string before the last turn's is still to be read: a new one is made then. */
    @Test
    fun aStringReadLaterIsNotAppendedTo() {
        val ir = Programs.ir("function f(n) { var s = '', p; for (var i = 0; i < n; i++) { p = s; s += 'x' } return p }", "f", "f(9)")
        val at = ir.lines().indexOfFirst { "ADD in place" in it }
        assertTrue(at > 0 && "CloseString" in ir.lines()[at - 1], ir)
    }

    /**
     * A function whose loops asked for its code gets one they can be entered at, which makes the scope its closures have;
     * called again, one for the calls, which does not. A loop goes on in the first, whichever is installed.
     */
    @Test
    fun aFunctionCalledAgainGetsCodeForItsCalls() {
        val src = "function f(n, o) { var s = 0; for (var i = 0; i < n; i++) { [i, 1].forEach(x => { s += x }); if (i === 9) s += o.v } return s }"
        fun run(mode: ExecutionMode): String = Programs.context(mode, 200).use { ctx ->
            val before = T2.forCalls.get()
            ctx.eval(src)
            val out = ArrayList<String>()
            for (call in listOf("f(200000, { v: 1 })", "f(20, { v: 1 })", "f(20, { v: 1 })")) out.add(ctx.eval(call).toString())
            if (mode == ExecutionMode.ADAPTIVE) {
                assertTrue(T2.forCalls.get() > before)
                val code = (ctx.eval("f").raw as JSClosure).code.compiled as T2Code
                val loops = code.atLoops!!
                assertTrue(loops.osrPcs.isNotEmpty() && loops.osrPcs.all { code.enteredAt(it) != null })
            }
            // (exits in either, and what is compiled after them)
            for (call in listOf("f(100000, { v: 1 })", "f(100000, { get v() { return 2.5 } })", "f(100000, { v: 'x' }).slice(-40)", "f(20, { v: 1 })")) {
                out.add(ctx.eval(call).toString())
            }
            out.joinToString()
        }
        assertEquals(run(ExecutionMode.INTERPRETER), run(ExecutionMode.ADAPTIVE))
    }

    /**
     * HotSpot compiles a loop that is running only where the JVM's operand stack has nothing on it ("stack not empty at
     * OSR entry point"): a function with another loop would stay in its interpreter. The baseline tier has what is below
     * an inlined call in locals while a loop of the callee runs.
     */
    @Test
    fun nothingIsOnTheStackAtLoops() {
        val classes = HashMap<String, ByteArray>()
        val real = CodeDefiners.default
        val definer = object : CodeDefiner by real {
            override fun define(name: String, bytes: ByteArray, parent: ClassLoader): Class<*> {
                classes[name] = bytes
                return real.define(name, bytes, parent)
            }

            override fun defineAll(classes: List<dev.mooner.neonjs.jit.GeneratedClass>, parent: ClassLoader) = classes.map { define(it.name, it.bytes, parent) }
        }
        val src = """
            function find(r, k) { while (r) { if (k === r.k) return 1; r = k < r.k ? r.l : r.r } return 0 }
            var t = { k: 5, l: { k: 3, l: null, r: { k: 4, l: null, r: null } }, r: { k: 9, l: null, r: null } }
            function stackedLoops(n) { var s = 0.5; for (var i = 0; i < n; i++) s += i + (i & 1 ? 'x' : 1).length + find(t, i % 11) * 2; return s }
            var r = []; for (var q = 0; q < 60; q++) r.push(stackedLoops(q)); r.join()
        """
        fun run(mode: ExecutionMode) = NeonEngine.builder().executionMode(mode).jitThreshold(20).backgroundCompilation(false)
            .codeDefiner(definer).console(null).build().newContext().use { it.agent.config.tier2 = false; it.eval(src).asString() }
        assertEquals(run(ExecutionMode.INTERPRETER), run(ExecutionMode.ADAPTIVE))
        val name = classes.keys.single { "stackedLoops" in it }
        val loops = loopStacks(classes[name]!!)
        assertEquals(2, loops.size, "its own loop and the one of the call inlined: $loops")
        assertEquals(listOf(0, 0), loops)
    }

    /** How many values are on the operand stack at each target of a backward jump in method `run` of the class [bytes]. */
    private fun loopStacks(bytes: ByteArray): List<Int> {
        val at = HashMap<Label, Int>()
        val targets = LinkedHashSet<Label>()
        ClassReader(bytes).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(access: Int, name: String, desc: String, signature: String?, exceptions: Array<String>?): MethodVisitor? =
                if (name != "run") null else object : MethodVisitor(Opcodes.ASM9) {
                    private val seen = HashSet<Label>()
                    private val here = ArrayList<Label>()
                    override fun visitLabel(label: Label) { seen.add(label); here.add(label) }
                    override fun visitFrame(type: Int, numLocal: Int, local: Array<Any>?, numStack: Int, stack: Array<Any>?) {
                        for (l in here) at[l] = numStack
                    }
                    override fun visitInsn(opcode: Int) = here.clear()
                    override fun visitVarInsn(opcode: Int, varIndex: Int) = here.clear()
                    override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) = here.clear()
                    override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) = here.clear()
                    override fun visitJumpInsn(opcode: Int, label: Label) { here.clear(); if (label in seen) targets.add(label) }
                }
        }, ClassReader.EXPAND_FRAMES)
        return targets.map { at[it]!! }
    }
}
