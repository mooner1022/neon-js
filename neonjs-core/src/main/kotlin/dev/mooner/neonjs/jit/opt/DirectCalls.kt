package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.compiler.Op
import dev.mooner.neonjs.jit.*
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*

/**
 * Calls between functions the optimizing tier compiled, without the generic call's steps (T2Code.direct): the arguments
 * are JVM parameters, and the function called makes its activation itself, in the frame the last such call from the same
 * caller used (Frame.next). The frame is a [dev.mooner.neonjs.vm.Frame] like any other, on the agent's frame chain:
 * stack traces, exits to the interpreter, the depth limit and interrupts work on it as on a generic call's.
 */
internal object DirectCalls {
    /** `-Dneonjs.jit.directCalls=true|false`. */
    @JvmField val ENABLED = System.getProperty("neonjs.jit.directCalls")?.toBoolean() ?: true
    /** The most arguments (and parameters) a direct call has. */
    const val MAX_ARGS = 4

    private const val EXCLUDED = CodeBlock.GENERATOR or CodeBlock.ASYNC or CodeBlock.CLASS_CTOR or CodeBlock.DERIVED or
        CodeBlock.TOP_LEVEL or CodeBlock.SCRIPT or CodeBlock.HAS_EVAL

    /**
     * The parameters of [cb], or -1 where it cannot be called directly: code that suspends or constructs, that reads its
     * frame's arguments as a list (how many there were is not known).
     */
    fun params(cb: CodeBlock): Int {
        if (!ENABLED || cb.flags and EXCLUDED != 0) return -1
        val n = maxOf(cb.formalCount, cb.paramRegs?.size ?: 0)
        if (n > MAX_ARGS) return -1
        val excluded = has(cb) {
            when (it) {
                Op.CREATE_ARGUMENTS, Op.CREATE_REST, Op.CALL_EVAL, Op.CALL_EVAL_SPREAD, Op.DECLARE_EVAL,
                Op.INIT_THIS_REG, Op.INIT_THIS_ENV, Op.INIT_THIS_NAME, Op.SUPER_CALL, Op.SUPER_CALL_SPREAD, Op.DERIVED_RETURN,
                Op.DECLARE_GLOBALS, Op.LOAD_NEW_TARGET -> true
                else -> false
            }
        }
        return if (excluded) -1 else n
    }

    /** Whether [cb]'s code reads its frame's `this` (a closure it makes may take it: an arrow function). */
    fun readsThis(cb: CodeBlock) = has(cb) { it == Op.LOAD_THIS || it == Op.MAKE_CLOSURE }

    fun tailCalls(cb: CodeBlock) = has(cb) { it == Op.TAIL_CALL }

    /** Whether [cb]'s code gives its frame other environments than its function's. */
    fun changesEnv(cb: CodeBlock) =
        has(cb) { it == Op.PUSH_SCOPE || it == Op.POP_SCOPE || it == Op.COPY_SCOPE || it == Op.SET_ENV || it == Op.PUSH_WITH }

    private inline fun has(cb: CodeBlock, test: (Int) -> Boolean): Boolean {
        val code = cb.code
        var pc = 0
        while (pc < code.size) {
            if (test(code[pc])) return true
            pc += Op.length(code, pc)
        }
        return false
    }

    /**
     * The code around a function's in a direct call: [enter] at the start of a method T2Code.direct gives its parameters
     * (the caller's frame, the function, `this`), [leave] with the result on the stack, [thrown] for exceptions.
     */
    class Activation(private val em: JsEmit, private val cb: CodeBlock, private val args: IntArray) {
        private val mv = em.mv
        private val storesThis = readsThis(cb)
        private val storesEnv = changesEnv(cb)
        /** Whether the code reads arguments from its frame (those closures capture), which gets an array of them. */
        private val storesArgs = has(cb) { it == Op.LOAD_ARG }
        private val tailCalls = tailCalls(cb)
        val caller = em.temp()
        private var orRun = false

        /**
         * L_FRAME, the caller's frame, becomes the call's: the depth and the call budget counted, the frame the last
         * such call from it used taken again. With [orRun], a null function says that `run` called: L_FRAME is the
         * activation's own frame, and stays.
         */
        fun enter(orRun: Boolean) {
            this.orRun = orRun
            val fn = em.temp()
            val thisV = em.temp()
            val me = em.temp()
            val ordinary = Label()
            val limits = Label()
            val counted = Label()
            val make = Label()
            val made = Label()
            val done = Label()
            mv.visitVarInsn(ALOAD, 2)
            mv.visitTypeInsn(CHECKCAST, CLOSURE)
            mv.visitVarInsn(ASTORE, fn)
            mv.visitVarInsn(ALOAD, 3)
            mv.visitVarInsn(ASTORE, thisV)
            if (orRun) {
                mv.visitVarInsn(ALOAD, fn)
                mv.visitJumpInsn(IFNULL, ordinary)
            }
            em.frame()
            mv.visitFieldInsn(GETFIELD, FRAME, "realm", REALM_D)
            mv.visitFieldInsn(GETFIELD, "dev/mooner/neonjs/runtime/Realm", "agent", AGENT_D)
            mv.visitVarInsn(ASTORE, L_AGENT)
            mv.visitVarInsn(ALOAD, L_AGENT)
            mv.visitFieldInsn(GETFIELD, AGENT, "depth", "I")
            mv.visitVarInsn(ALOAD, L_AGENT)
            mv.visitFieldInsn(GETFIELD, AGENT, "maxDepth", "I")
            mv.visitJumpInsn(IF_ICMPGE, limits)
            count("callBudget", ISUB)
            mv.visitVarInsn(ALOAD, L_AGENT)
            mv.visitFieldInsn(GETFIELD, AGENT, "callBudget", "I")
            mv.visitJumpInsn(IFGE, counted)
            mv.visitLabel(limits)
            mv.visitVarInsn(ALOAD, L_AGENT)
            em.rt("directLimits", "($AGENT_D)V")
            mv.visitLabel(counted)
            em.frame()
            mv.visitVarInsn(ASTORE, caller)
            em.frame()
            mv.visitFieldInsn(GETFIELD, FRAME, "next", FRAME_D)
            mv.visitVarInsn(ASTORE, me)
            mv.visitVarInsn(ALOAD, me)
            mv.visitJumpInsn(IFNULL, make)
            mv.visitVarInsn(ALOAD, me)
            mv.visitFieldInsn(GETFIELD, FRAME, "fn", CLOSURE_D)
            mv.visitVarInsn(ALOAD, fn)
            mv.visitJumpInsn(IF_ACMPEQ, made)
            mv.visitLabel(make)
            em.frame()
            mv.visitVarInsn(ALOAD, fn)
            em.rt("directFrame", "($FRAME_D$CLOSURE_D)$FRAME_D")
            mv.visitVarInsn(ASTORE, me)
            mv.visitLabel(made)
            if (storesThis) {
                mv.visitVarInsn(ALOAD, me)
                mv.visitVarInsn(ALOAD, thisV)
                val arrow = cb.flags and CodeBlock.ARROW != 0
                if (arrow || cb.flags and CodeBlock.STRICT == 0) {
                    // (as the call binds it: Interpreter.thisFor)
                    val bound = Label()
                    if (!arrow) {
                        mv.visitVarInsn(ALOAD, thisV)
                        mv.visitTypeInsn(INSTANCEOF, "dev/mooner/neonjs/runtime/JSObject")
                        mv.visitJumpInsn(IFNE, bound)
                    }
                    mv.visitInsn(POP)
                    mv.visitVarInsn(ALOAD, fn)
                    mv.visitVarInsn(ALOAD, thisV)
                    em.rt("inlineThis", "($CLOSURE_D$OBJ)$OBJ")
                    mv.visitLabel(bound)
                }
                mv.visitFieldInsn(PUTFIELD, FRAME, "thisValue", OBJ)
            }
            if (storesEnv) {
                mv.visitVarInsn(ALOAD, me)
                mv.visitVarInsn(ALOAD, fn)
                mv.visitFieldInsn(GETFIELD, CLOSURE, "env", ENV_D)
                mv.visitFieldInsn(PUTFIELD, FRAME, "env", ENV_D)
            }
            if (storesArgs) {
                mv.visitVarInsn(ALOAD, me)
                em.iconst(args.size)
                mv.visitTypeInsn(ANEWARRAY, "java/lang/Object")
                for ((k, l) in args.withIndex()) {
                    mv.visitInsn(DUP)
                    em.iconst(k)
                    mv.visitVarInsn(ALOAD, l)
                    mv.visitInsn(AASTORE)
                }
                mv.visitFieldInsn(PUTFIELD, FRAME, "args", CONSTS_D)
            }
            mv.visitVarInsn(ALOAD, me)
            mv.visitInsn(ICONST_0)
            mv.visitFieldInsn(PUTFIELD, FRAME, "pc", "I")
            mv.visitVarInsn(ALOAD, me)
            mv.visitInsn(DUP)
            mv.visitFieldInsn(GETFIELD, FRAME, "activation", "I")
            mv.visitInsn(ICONST_1)
            mv.visitInsn(IADD)
            mv.visitFieldInsn(PUTFIELD, FRAME, "activation", "I")
            count("depth", IADD)
            mv.visitVarInsn(ALOAD, L_AGENT)
            mv.visitVarInsn(ALOAD, me)
            mv.visitFieldInsn(PUTFIELD, AGENT, "topFrame", FRAME_D)
            mv.visitVarInsn(ALOAD, me)
            mv.visitVarInsn(ASTORE, L_FRAME)
            if (orRun) {
                mv.visitJumpInsn(GOTO, done)
                mv.visitLabel(ordinary)
                mv.visitInsn(ACONST_NULL)
                mv.visitVarInsn(ASTORE, caller)
                mv.visitLabel(done)
            }
        }

        /** The caller's frame is the agent's top one again; the values the call's held go. */
        fun leave() {
            val ordinary = Label()
            if (orRun) {
                mv.visitVarInsn(ALOAD, caller)
                mv.visitJumpInsn(IFNULL, ordinary)
            }
            pop()
            if (tailCalls) tail(ordinary)
            mv.visitLabel(ordinary)
        }

        /** Out of the call's frame. */
        private fun pop() {
            if (storesThis) clear("thisValue", OBJ)
            if (storesEnv) clear("env", ENV_D)
            if (storesArgs) clear("args", CONSTS_D, "ARGS_NOT_KEPT")
            count("depth", ISUB)
            mv.visitVarInsn(ALOAD, L_AGENT)
            mv.visitVarInsn(ALOAD, caller)
            mv.visitFieldInsn(PUTFIELD, AGENT, "topFrame", FRAME_D)
        }

        /**
         * The frame left, with the result on the stack: a tail call asked for (Interpreter.TAIL) is made here, unless the
         * call was itself a nested tail call (Frame.tails): then by the first of those. Goes on at [done] otherwise.
         */
        private fun tail(done: Label) {
            mv.visitInsn(DUP)
            em.getstatic("dev/mooner/neonjs/vm/Interpreter", "TAIL", OBJ)
            mv.visitJumpInsn(IF_ACMPNE, done)
            mv.visitVarInsn(ALOAD, caller)
            mv.visitFieldInsn(GETFIELD, FRAME, "tails", "I")
            mv.visitJumpInsn(IFNE, done)
            mv.visitInsn(POP)
            mv.visitVarInsn(ALOAD, caller)
            em.rt("directTail", "($FRAME_D)$OBJ")
        }

        /**
         * A tail call made in place of the call whose frame the code is in, outside the range of [thrown]: the frame is
         * left, and [call] calls from the caller's. The nested call counted in Frame.tails even where it throws.
         */
        fun tailCall(call: () -> Unit) {
            val from = Label()
            val to = Label()
            val handler = Label()
            val done = Label()
            pop()
            nested(IADD)
            mv.visitLabel(from)
            call()
            mv.visitLabel(to)
            nested(ISUB)
            tail(done)
            mv.visitLabel(done)
            mv.visitInsn(ARETURN)
            mv.visitTryCatchBlock(from, to, handler, "java/lang/Throwable")
            mv.visitLabel(handler)
            nested(ISUB)
            mv.visitInsn(ATHROW)
        }

        private fun nested(op: Int) {
            mv.visitVarInsn(ALOAD, caller)
            mv.visitInsn(DUP)
            mv.visitFieldInsn(GETFIELD, FRAME, "tails", "I")
            mv.visitInsn(ICONST_1)
            mv.visitInsn(op)
            mv.visitFieldInsn(PUTFIELD, FRAME, "tails", "I")
        }

        /** The handler of what the code from [from] to [to] throws, the method's last (after every handler of JS). */
        fun thrown(from: Label, to: Label) {
            val handler = Label()
            val rethrow = Label()
            mv.visitTryCatchBlock(from, to, handler, "java/lang/Throwable")
            mv.visitLabel(handler)
            val t = em.temp()
            mv.visitVarInsn(ASTORE, t)
            if (orRun) {
                mv.visitVarInsn(ALOAD, caller)
                mv.visitJumpInsn(IFNULL, rethrow)
            }
            mv.visitVarInsn(ALOAD, t)
            em.frame()
            mv.visitVarInsn(ALOAD, caller)
            em.rt("directThrown", "(Ljava/lang/Throwable;$FRAME_D$FRAME_D)Ljava/lang/Throwable;")
            mv.visitInsn(ATHROW)
            if (orRun) {
                mv.visitLabel(rethrow)
                mv.visitVarInsn(ALOAD, t)
                mv.visitInsn(ATHROW)
            }
        }

        private fun clear(field: String, desc: String, to: String? = null) {
            em.frame()
            if (to == null) mv.visitInsn(ACONST_NULL) else mv.visitFieldInsn(GETSTATIC, FRAME, to, desc)
            mv.visitFieldInsn(PUTFIELD, FRAME, field, desc)
        }

        /** agent.[field] plus or minus 1 ([op]). */
        private fun count(field: String, op: Int) {
            mv.visitVarInsn(ALOAD, L_AGENT)
            mv.visitInsn(DUP)
            mv.visitFieldInsn(GETFIELD, AGENT, field, "I")
            mv.visitInsn(ICONST_1)
            mv.visitInsn(op)
            mv.visitFieldInsn(PUTFIELD, AGENT, field, "I")
        }

        private companion object {
            const val ENV_D = "Ldev/mooner/neonjs/runtime/Env;"
        }
    }

    /** An emitter of one of the methods around the code, its locals from [first] on. */
    private class Entry(mv: MethodVisitor, private var first: Int) : JvmEmitter(mv), JsEmit {
        override fun alloc(n: Int): Int = first.also { first += n }
    }

    /** A method of class [cw] with the code [code] gives it. */
    private fun method(cw: ClassWriter, name: String, desc: String, locals: Int, code: Entry.() -> Unit) {
        val mv = cw.visitMethod(ACC_PUBLIC or ACC_FINAL, name, desc, null, null)
        mv.visitCode()
        Entry(mv, maxOf(locals, L_REGS)).code()
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    /**
     * `run`, with the frame's arguments, and T2Code.direct0..4 but [g]'s own, with undefined for the arguments missing.
     * Where the code is a method given its frame (Graph.body), the direct call's that makes it as well.
     */
    fun entries(g: Graph, cw: ClassWriter, name: String) {
        val n = g.direct
        val desc = if (g.body) IrCodegen.bodyDesc(n) else IrCodegen.directDesc(n)
        method(cw, "run", "($VM_FRAME_D)$OBJ", 2) {
            mv.visitVarInsn(ALOAD, 0)
            mv.visitVarInsn(ALOAD, 1)
            if (!g.body) {
                mv.visitInsn(ACONST_NULL)
                mv.visitInsn(ACONST_NULL)
            }
            for (k in 0 until n) {
                mv.visitVarInsn(ALOAD, 1)
                mv.visitTypeInsn(CHECKCAST, FRAME)
                iconst(k)
                rt("arg", "(${FRAME_D}I)$OBJ")
            }
            mv.visitMethodInsn(INVOKEVIRTUAL, name, g.codeMethod, desc, false)
            mv.visitInsn(ARETURN)
        }
        if (g.body) method(cw, "direct$n", IrCodegen.directDesc(n), 4 + n) {
            val from = Label()
            val to = Label()
            // (the locals kept for good, the agent's, are among the parameters')
            val args = IntArray(n) { temp() }
            for (k in 0 until n) {
                mv.visitVarInsn(ALOAD, 4 + k)
                mv.visitVarInsn(ASTORE, args[k])
            }
            mv.visitVarInsn(ALOAD, 1)
            mv.visitTypeInsn(CHECKCAST, FRAME)
            mv.visitVarInsn(ASTORE, L_FRAME)
            val a = Activation(this, g.code as CodeBlock, args)
            a.enter(orRun = false)
            mv.visitLabel(from)
            mv.visitVarInsn(ALOAD, 0)
            frame()
            for (l in args) mv.visitVarInsn(ALOAD, l)
            mv.visitMethodInsn(INVOKEVIRTUAL, name, g.codeMethod, desc, false)
            mv.visitLabel(to)
            a.leave()
            mv.visitInsn(ARETURN)
            a.thrown(from, to)
        }
        for (m in 0..MAX_ARGS) if (m != n) method(cw, "direct$m", IrCodegen.directDesc(m), 4 + m) {
            for (k in 0 until 4 + minOf(m, n)) mv.visitVarInsn(ALOAD, k)
            for (k in m until n) pushUndefined()
            mv.visitMethodInsn(INVOKEVIRTUAL, name, "direct$n", IrCodegen.directDesc(n), false)
            mv.visitInsn(ARETURN)
        }
    }
}
