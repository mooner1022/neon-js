package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.jit.JitClassWriter
import dev.mooner.neonjs.jit.VM_FRAME_D
import dev.mooner.neonjs.vm.VmFrame
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.tree.MethodNode

/** What the methods of [MethodSplitterTest] read: how often their loop runs. */
object SplitInput {
    @JvmField var n = 0
}

/**
 * The method splitter on methods written by hand, each run as it is and split into regions of a few bytes, a few
 * dozen and a few hundred, for the same input: the results are the same, and the JVM's verifier accepts every class
 * (it is defined and run). The methods hold what the code of a dialect may: locals of every kind live across
 * regions, loops in loops, a switch, exception ranges whose handlers are in other regions and read locals the range
 * assigned, jumps that carry values on the operand stack, and an object under construction across a jump.
 */
@Timeout(60)
class MethodSplitterTest {
    @Test
    fun localsOfEveryKindCrossRegions() = same("numbers", 8) { mv ->
        val head = Label(); val end = Label(); val after = Label(); val inner = Label(); val innerEnd = Label()
        val c0 = Label(); val c1 = Label(); val c2 = Label(); val cd = Label()
        // n: 2, i: 3, l: 4, f: 6, d: 7, s: 9, j: 10
        mv.visitFieldInsn(GETSTATIC, INPUT, "n", "I"); mv.visitVarInsn(ISTORE, 2)
        mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, 3)
        mv.visitInsn(LCONST_1); mv.visitVarInsn(LSTORE, 4)
        mv.visitLdcInsn(0.5f); mv.visitVarInsn(FSTORE, 6)
        mv.visitLdcInsn(0.25); mv.visitVarInsn(DSTORE, 7)
        mv.visitLdcInsn(""); mv.visitVarInsn(ASTORE, 9)
        mv.visitLabel(head)
        mv.visitVarInsn(ILOAD, 3); mv.visitVarInsn(ILOAD, 2); mv.visitJumpInsn(IF_ICMPGE, end)
        mv.visitVarInsn(ILOAD, 3); mv.visitInsn(ICONST_4); mv.visitInsn(IREM)
        mv.visitTableSwitchInsn(0, 2, cd, c0, c1, c2)
        mv.visitLabel(c0)
        mv.visitVarInsn(LLOAD, 4); mv.visitLdcInsn(31L); mv.visitInsn(LMUL); mv.visitVarInsn(ILOAD, 3); mv.visitInsn(I2L); mv.visitInsn(LADD)
        mv.visitVarInsn(LSTORE, 4); mv.visitJumpInsn(GOTO, after)
        mv.visitLabel(c1)
        mv.visitVarInsn(FLOAD, 6); mv.visitVarInsn(ILOAD, 3); mv.visitInsn(I2F); mv.visitLdcInsn(0.5f); mv.visitInsn(FMUL); mv.visitInsn(FADD)
        mv.visitVarInsn(FSTORE, 6); mv.visitJumpInsn(GOTO, after)
        mv.visitLabel(c2)
        mv.visitVarInsn(DLOAD, 7); mv.visitLdcInsn(1.0001); mv.visitInsn(DMUL); mv.visitVarInsn(ILOAD, 3); mv.visitInsn(I2D); mv.visitInsn(DADD)
        mv.visitVarInsn(DSTORE, 7); mv.visitJumpInsn(GOTO, after)
        mv.visitLabel(cd)
        mv.visitVarInsn(ALOAD, 9); mv.visitVarInsn(ILOAD, 3); valueOf(mv, "I"); concat(mv); mv.visitVarInsn(ASTORE, 9)
        mv.visitLabel(after)
        mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, 10)
        mv.visitLabel(inner)
        mv.visitVarInsn(ILOAD, 10); mv.visitInsn(ICONST_3); mv.visitJumpInsn(IF_ICMPGE, innerEnd)
        mv.visitVarInsn(LLOAD, 4); mv.visitVarInsn(ILOAD, 10); mv.visitInsn(I2L); mv.visitInsn(LADD); mv.visitVarInsn(LSTORE, 4)
        mv.visitIincInsn(10, 1); mv.visitJumpInsn(GOTO, inner)
        mv.visitLabel(innerEnd)
        mv.visitIincInsn(3, 1); mv.visitJumpInsn(GOTO, head)
        mv.visitLabel(end)
        mv.visitVarInsn(ALOAD, 9); mv.visitLdcInsn("|"); concat(mv)
        mv.visitVarInsn(LLOAD, 4); valueOf(mv, "J"); concat(mv); mv.visitLdcInsn("|"); concat(mv)
        mv.visitVarInsn(FLOAD, 6); valueOf(mv, "F"); concat(mv); mv.visitLdcInsn("|"); concat(mv)
        mv.visitVarInsn(DLOAD, 7); valueOf(mv, "D"); concat(mv)
        mv.visitInsn(ARETURN)
    }

    @Test
    fun aHandlerInAnotherRegionReadsWhatTheRangeAssigned() = same("handlers", 6) { mv ->
        val head = Label(); val end = Label(); val next = Label(); val noThrow = Label()
        val from = Label(); val to = Label(); val arith = Label(); val any = Label()
        mv.visitTryCatchBlock(from, to, arith, "java/lang/ArithmeticException")
        mv.visitTryCatchBlock(from, to, any, null)
        // n: 2, i: 3, caught: 4, acc: 5, last: 6, q: 7, e: 8
        mv.visitFieldInsn(GETSTATIC, INPUT, "n", "I"); mv.visitVarInsn(ISTORE, 2)
        for (v in 3..5) { mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, v) }
        mv.visitInsn(ACONST_NULL); mv.visitVarInsn(ASTORE, 6)
        mv.visitLabel(head)
        mv.visitVarInsn(ILOAD, 3); mv.visitVarInsn(ILOAD, 2); mv.visitJumpInsn(IF_ICMPGE, end)
        mv.visitLabel(from)
        mv.visitIincInsn(5, 1)
        // (by zero every fifth time)
        mv.visitIntInsn(BIPUSH, 100); mv.visitVarInsn(ILOAD, 3); mv.visitInsn(ICONST_5); mv.visitInsn(IREM); mv.visitInsn(IDIV); mv.visitVarInsn(ISTORE, 7)
        mv.visitVarInsn(ILOAD, 5); mv.visitVarInsn(ILOAD, 7); mv.visitInsn(IADD); mv.visitVarInsn(ISTORE, 5)
        mv.visitVarInsn(ILOAD, 3); mv.visitIntInsn(BIPUSH, 7); mv.visitInsn(IREM); mv.visitInsn(ICONST_3); mv.visitJumpInsn(IF_ICMPNE, noThrow)
        mv.visitTypeInsn(NEW, "java/lang/IllegalStateException"); mv.visitInsn(DUP); mv.visitVarInsn(ILOAD, 3); valueOf(mv, "I")
        mv.visitMethodInsn(INVOKESPECIAL, "java/lang/IllegalStateException", "<init>", "(Ljava/lang/String;)V", false); mv.visitInsn(ATHROW)
        mv.visitLabel(noThrow)
        mv.visitIincInsn(5, 2)
        mv.visitLabel(to)
        mv.visitJumpInsn(GOTO, next)
        mv.visitLabel(arith)
        mv.visitVarInsn(ASTORE, 8)
        mv.visitVarInsn(ILOAD, 4); mv.visitVarInsn(ILOAD, 5); mv.visitInsn(IADD); mv.visitVarInsn(ISTORE, 4)
        mv.visitVarInsn(ALOAD, 8); mv.visitVarInsn(ASTORE, 6); mv.visitJumpInsn(GOTO, next)
        mv.visitLabel(any)
        mv.visitVarInsn(ASTORE, 8)
        mv.visitIincInsn(4, -1); mv.visitVarInsn(ALOAD, 8); mv.visitVarInsn(ASTORE, 6); mv.visitJumpInsn(GOTO, next)
        mv.visitLabel(next)
        mv.visitIincInsn(3, 1); mv.visitJumpInsn(GOTO, head)
        mv.visitLabel(end)
        mv.visitVarInsn(ILOAD, 4); valueOf(mv, "I"); mv.visitLdcInsn(":"); concat(mv)
        mv.visitVarInsn(ILOAD, 5); valueOf(mv, "I"); concat(mv); mv.visitLdcInsn(":"); concat(mv)
        mv.visitVarInsn(ALOAD, 6); valueOf(mv, "Ljava/lang/Object;"); concat(mv)
        mv.visitInsn(ARETURN)
    }

    @Test
    fun jumpsThatCarryValuesStayInARegion() = same("stack", 3) { mv ->
        val head = Label(); val end = Label(); val odd = Label(); val small = Label(); val join = Label(); val a = Label(); val b = Label()
        // n: 2, i: 3, acc: 4, sb: 5
        mv.visitFieldInsn(GETSTATIC, INPUT, "n", "I"); mv.visitVarInsn(ISTORE, 2)
        for (v in 3..4) { mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, v) }
        mv.visitLabel(head)
        mv.visitVarInsn(ILOAD, 3); mv.visitVarInsn(ILOAD, 2); mv.visitJumpInsn(IF_ICMPGE, end)
        // acc + (i even ? i * 3 : i > 10 ? i - 7 : 2), acc on the stack throughout
        mv.visitVarInsn(ILOAD, 4)
        mv.visitVarInsn(ILOAD, 3); mv.visitInsn(ICONST_1); mv.visitInsn(IAND); mv.visitJumpInsn(IFNE, odd)
        mv.visitVarInsn(ILOAD, 3); mv.visitInsn(ICONST_3); mv.visitInsn(IMUL); mv.visitJumpInsn(GOTO, join)
        mv.visitLabel(odd)
        mv.visitVarInsn(ILOAD, 3); mv.visitIntInsn(BIPUSH, 10); mv.visitJumpInsn(IF_ICMPLE, small)
        mv.visitVarInsn(ILOAD, 3); mv.visitIntInsn(BIPUSH, 7); mv.visitInsn(ISUB); mv.visitJumpInsn(GOTO, join)
        mv.visitLabel(small)
        mv.visitInsn(ICONST_2)
        mv.visitLabel(join)
        mv.visitInsn(IADD); mv.visitVarInsn(ISTORE, 4)
        // new StringBuilder(i & 2 == 0 ? "y" : "xx"): the object not yet constructed across the jumps
        mv.visitTypeInsn(NEW, "java/lang/StringBuilder"); mv.visitInsn(DUP)
        mv.visitVarInsn(ILOAD, 3); mv.visitInsn(ICONST_2); mv.visitInsn(IAND); mv.visitJumpInsn(IFEQ, a)
        mv.visitLdcInsn("xx"); mv.visitJumpInsn(GOTO, b)
        mv.visitLabel(a)
        mv.visitLdcInsn("y")
        mv.visitLabel(b)
        mv.visitMethodInsn(INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "(Ljava/lang/String;)V", false); mv.visitVarInsn(ASTORE, 5)
        mv.visitVarInsn(ILOAD, 4); mv.visitVarInsn(ALOAD, 5); mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/StringBuilder", "length", "()I", false)
        mv.visitInsn(IADD); mv.visitVarInsn(ISTORE, 4)
        mv.visitIincInsn(3, 1); mv.visitJumpInsn(GOTO, head)
        mv.visitLabel(end)
        mv.visitVarInsn(ILOAD, 4); mv.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
        mv.visitInsn(ARETURN)
    }

    /**
     * An interpreter's loop: a switch at its start, each way through a block of a jump alone to an arm that jumps
     * back. One arm has a loop of its own, one goes on in the middle of another, one throws to a handler, one moves
     * the loop's counter. Each arm is a region the loop's region calls, where they do not all fit one.
     */
    @Test
    fun aLoopWithASwitchCallsItsArms() {
        same("arms", 10) { mv -> armsLoop(mv, between = false) }
        assertTrue(calls > 0, "no region of any of the splits calls another")
    }

    /**
     * The same loop with the block of each way's jump before its arm, behind the arm before (and one way through two
     * such blocks): where every block is a region, the region of such a block is one nothing enters. A region that
     * leaves for the arm goes there, and not to a region that would only name the next.
     */
    @Test
    fun aJumpAloneInAnotherRegionIsPassedBy() {
        same("edges", 10) { mv -> armsLoop(mv, between = true) }
        assertTrue(passed >= 8, "regions nothing enters, where every block is one: $passed")
    }

    private fun armsLoop(mv: MethodVisitor, between: Boolean) {
        run {
            val head = Label(); val end = Label(); val next = Label(); val shared = Label(); val inner = Label(); val innerEnd = Label()
            val from = Label(); val to = Label(); val caught = Label(); val even = Label()
            val edges = Array(7) { Label() }
            val arms = Array(7) { Label() }
            val second = Label()
            /** The block of way [k]'s jump (and for way 3, a second one it jumps to), where the arms have them between them. */
            fun edge(k: Int) {
                if (!between) return
                mv.visitLabel(edges[k])
                if (k == 3) {
                    mv.visitJumpInsn(GOTO, second)
                    mv.visitLabel(second)
                }
                mv.visitJumpInsn(GOTO, arms[k])
            }
            mv.visitTryCatchBlock(from, to, caught, "java/lang/IllegalStateException")
            // n: 2, i: 3, acc: 4, s: 6, k: 7, e: 8
            mv.visitFieldInsn(GETSTATIC, INPUT, "n", "I"); mv.visitVarInsn(ISTORE, 2)
            mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, 3)
            mv.visitInsn(LCONST_1); mv.visitVarInsn(LSTORE, 4)
            mv.visitLdcInsn(""); mv.visitVarInsn(ASTORE, 6)
            mv.visitLabel(head)
            mv.visitVarInsn(ILOAD, 3); mv.visitVarInsn(ILOAD, 2); mv.visitJumpInsn(IF_ICMPGE, end)
            mv.visitVarInsn(ILOAD, 3); mv.visitIntInsn(BIPUSH, 7); mv.visitInsn(IREM)
            mv.visitTableSwitchInsn(0, 5, edges[6], *edges.copyOf(6))
            if (!between) for (k in 0..6) { mv.visitLabel(edges[k]); mv.visitJumpInsn(GOTO, arms[k]) }
            edge(0)
            mv.visitLabel(arms[0])
            mv.visitVarInsn(LLOAD, 4); mv.visitLdcInsn(31L); mv.visitInsn(LMUL); mv.visitVarInsn(ILOAD, 3); mv.visitInsn(I2L); mv.visitInsn(LADD)
            mv.visitVarInsn(LSTORE, 4); mv.visitJumpInsn(GOTO, next)
            edge(1)
            mv.visitLabel(arms[1])
            mv.visitVarInsn(ALOAD, 6); mv.visitVarInsn(ILOAD, 3); valueOf(mv, "I"); concat(mv); mv.visitVarInsn(ASTORE, 6); mv.visitJumpInsn(GOTO, next)
            edge(2)
            mv.visitLabel(arms[2])
            mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, 7)
            mv.visitLabel(inner)
            mv.visitVarInsn(ILOAD, 7); mv.visitInsn(ICONST_3); mv.visitJumpInsn(IF_ICMPGE, innerEnd)
            mv.visitVarInsn(LLOAD, 4); mv.visitVarInsn(ILOAD, 7); mv.visitInsn(I2L); mv.visitInsn(LADD); mv.visitVarInsn(LSTORE, 4)
            mv.visitIincInsn(7, 1); mv.visitJumpInsn(GOTO, inner)
            mv.visitLabel(innerEnd)
            mv.visitJumpInsn(GOTO, next)
            edge(3)
            mv.visitLabel(arms[3])
            mv.visitVarInsn(LLOAD, 4); mv.visitVarInsn(ILOAD, 3); mv.visitInsn(I2L); mv.visitInsn(LXOR); mv.visitVarInsn(LSTORE, 4); mv.visitJumpInsn(GOTO, shared)
            edge(4)
            mv.visitLabel(arms[4])
            mv.visitVarInsn(LLOAD, 4); mv.visitLdcInsn(7L); mv.visitInsn(LADD); mv.visitVarInsn(LSTORE, 4)
            mv.visitLabel(shared)
            mv.visitVarInsn(LLOAD, 4); mv.visitLdcInsn(3L); mv.visitInsn(LMUL); mv.visitVarInsn(LSTORE, 4); mv.visitJumpInsn(GOTO, next)
            edge(5)
            mv.visitLabel(arms[5])
            mv.visitLabel(from)
            mv.visitVarInsn(LLOAD, 4); mv.visitLdcInsn(100L); mv.visitInsn(LADD); mv.visitVarInsn(LSTORE, 4)
            mv.visitVarInsn(ILOAD, 3); mv.visitInsn(ICONST_1); mv.visitInsn(IAND); mv.visitJumpInsn(IFEQ, even)
            mv.visitTypeInsn(NEW, "java/lang/IllegalStateException"); mv.visitInsn(DUP)
            mv.visitMethodInsn(INVOKESPECIAL, "java/lang/IllegalStateException", "<init>", "()V", false); mv.visitInsn(ATHROW)
            mv.visitLabel(even)
            mv.visitVarInsn(LLOAD, 4); mv.visitInsn(LCONST_1); mv.visitInsn(LADD); mv.visitVarInsn(LSTORE, 4)
            mv.visitLabel(to)
            mv.visitJumpInsn(GOTO, next)
            edge(6)
            mv.visitLabel(arms[6])
            mv.visitIincInsn(3, 1); mv.visitJumpInsn(GOTO, next)
            mv.visitLabel(caught)
            mv.visitVarInsn(ASTORE, 8)
            mv.visitVarInsn(LLOAD, 4); mv.visitLdcInsn(5L); mv.visitInsn(LSUB); mv.visitVarInsn(LSTORE, 4)
            mv.visitVarInsn(ALOAD, 6); mv.visitLdcInsn("!"); concat(mv); mv.visitVarInsn(ASTORE, 6); mv.visitJumpInsn(GOTO, next)
            mv.visitLabel(next)
            mv.visitIincInsn(3, 1); mv.visitJumpInsn(GOTO, head)
            mv.visitLabel(end)
            mv.visitVarInsn(ALOAD, 6); mv.visitLdcInsn("|"); concat(mv); mv.visitVarInsn(LLOAD, 4); valueOf(mv, "J"); concat(mv)
            mv.visitInsn(ARETURN)
        }
    }

    private fun valueOf(mv: MethodVisitor, type: String) = mv.visitMethodInsn(INVOKESTATIC, "java/lang/String", "valueOf", "($type)Ljava/lang/String;", false)
    private fun concat(mv: MethodVisitor) = mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "concat", "(Ljava/lang/String;)Ljava/lang/String;", false)

    /** The method [body] writes gives the same result as it is and split into regions of each of several sizes ([most]: at least so many of the smallest). */
    private fun same(name: String, most: Int, body: (MethodVisitor) -> Unit) {
        val whole = define("Whole_$name", 0, body).first
        for (budget in intArrayOf(1, 12, 40, 150)) {
            val (split, regions) = define("Split_${name}_$budget", budget, body)
            if (budget == 1) assertTrue(regions >= most, "$name in regions of $budget bytes: $regions")
            for (n in intArrayOf(0, 1, 4, 23, 400)) {
                SplitInput.n = n
                assertEquals(run(whole), run(split), "$name, $n times, in $regions regions of $budget bytes")
            }
        }
    }

    /** The exits that call a region, in the splits [define] has made; the most regions of one of them that nothing enters. */
    private var calls = 0
    private var passed = 0

    private fun run(cls: Class<*>): Any? = cls.getMethod("run", VmFrame::class.java).invoke(cls.getDeclaredConstructor().newInstance(), null)

    /** The class [name] whose `run` is [body]'s code, split into regions of [budget] bytes (0: not split), and how many. */
    private fun define(name: String, budget: Int, body: (MethodVisitor) -> Unit): Pair<Class<*>, Int> {
        val owner = "dev/mooner/neonjs/jit/opt/$name"
        val run = MethodNode(ASM9, ACC_PUBLIC or ACC_FINAL, "run", "($VM_FRAME_D)Ljava/lang/Object;", null, null)
        run.visitCode()
        body(run)
        run.visitMaxs(0, 0)
        run.visitEnd()
        val cw = JitClassWriter()
        cw.visit(V17, ACC_PUBLIC or ACC_FINAL or ACC_SUPER, owner, null, "java/lang/Object", null)
        val init = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null)
        init.visitCode()
        init.visitVarInsn(ALOAD, 0)
        init.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        init.visitInsn(RETURN)
        init.visitMaxs(0, 0)
        init.visitEnd()
        var regions = 1
        if (budget == 0) run.accept(cw) else {
            val splitter = MethodSplitter(owner, run)
            val s = splitter.split(splitter.partition(budget))
            regions = s.regions.size
            calls += s.counts.sumOf { it[5] }
            passed = maxOf(passed, s.counts.count { it[0] == 0 })
            for (m in s.regions) m.accept(cw)
            s.run.accept(cw)
        }
        cw.visitEnd()
        val bytes = cw.toByteArray()
        val loader = object : ClassLoader(MethodSplitterTest::class.java.classLoader) {
            fun define(): Class<*> = defineClass(owner.replace('/', '.'), bytes, 0, bytes.size)
        }
        return loader.define() to regions
    }

    private companion object {
        const val INPUT = "dev/mooner/neonjs/jit/opt/SplitInput"
    }
}
