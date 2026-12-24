package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.compiler.InlinePlace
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
                Op.CREATE_ARGUMENTS, Op.CREATE_REST, Op.ARGS_LENGTH, Op.ARGS_ELEM, Op.APPLY_ARGS, Op.SPREAD_ARGS, Op.CALL_EVAL, Op.CALL_EVAL_SPREAD, Op.DECLARE_EVAL,
                Op.INIT_THIS_REG, Op.INIT_THIS_ENV, Op.INIT_THIS_NAME, Op.SUPER_CALL, Op.SUPER_CALL_SPREAD, Op.DERIVED_RETURN,
                Op.DECLARE_GLOBALS, Op.LOAD_NEW_TARGET -> true
                else -> false
            }
        }
        return if (excluded) -1 else n
    }

    /** `-Dneonjs.jit.numberCalls=true|false`: numbers are passed and returned unboxed. */
    @JvmField val NUMBERS = System.getProperty("neonjs.jit.numberCalls")?.toBoolean() ?: true
    /** The most arguments a call with numbers unboxed has. */
    const val MAX_NUMBERS = 3

    /**
     * How the calls of [g]'s code pass and return numbers, and with which of its parameters and results held unboxed.
     * What a call's function takes as doubles is known where the interpreter saw one function called there, this one or
     * one compiled already; a function not compiled yet is given doubles for numbers. (A guess: a form the function's
     * code does not have goes through its boxed one, T2Code.)
     */
    class Forms(private val g: Graph) {
        /** The arguments a call passes as doubles, and whether it takes the result as one (null: where it is read so). */
        class Form(@JvmField val numbers: Int, @JvmField val result: Boolean?)

        private val forms = HashMap<Inst, Form>()

        fun of(i: Inst): Form = forms.getOrPut(i) { find(i) }

        private fun find(i: Inst): Form {
            if (!NUMBERS || i.a > MAX_NUMBERS) return BOXED
            val code = (i.origin ?: i.block!!.site?.code ?: g.code) as CodeBlock
            val target = code.callFeedback?.getOrNull(i.pc)?.let { if (i.op == Op.CALL && i.b and JsIr.CALL_THROUGH != 0) it.inner else it }
                ?.takeIf { it.count >= Inlining.MIN_COUNT }?.target
                ?: return if (STRESS) guess(i) else BOXED
            if (target === g.code) return if (i.a == g.direct) Form(g.numbers, g.numResult) else BOXED
            val c = target.compiled
            if (c is T2Code && c.direct) return if (c.params == i.a) Form(c.numbers, c.numResult) else BOXED
            return if (params(target) == i.a) guess(i) else BOXED
        }

        private fun guess(i: Inst): Form {
            var numbers = 0
            for (k in 0 until i.a) if (isNumber(i.inputs[2 + k])) numbers = numbers or (1 shl k)
            return Form(numbers, null)
        }

        fun isNumber(v: Value) = JT.isNum(if (v is Const) g.kindSystem.constKind(v.value) else v.kind)

        /**
         * The parameters and results of calls that are numbers wherever the code uses them: checked as such, passed to
         * a function that takes a double there, returned by one that returns a double. They are held as doubles, with
         * what they are where they are none beside it (IrCodegen.duals); exits box them.
         */
        fun duals(): Set<Inst> {
            if (!NUMBERS) return emptySet()
            val checked = HashSet<Value>()
            val other = HashSet<Value>()
            for (b in g.blocks) {
                for (p in b.phis) other.addAll(p.inputs)
                // (an entry in the middle of the code gives the registers their values: boxed ones)
                b.entryRegs?.let { other.addAll(it) }
                b.site?.let { other.add(it.env) }
                for (i in b.insts) when {
                    (i.op == JsIr.CHECK_NUMBER || i.op == JsIr.CHECK_INT32) && i.state != null -> checked.add(i.inputs[0])
                    i.op == Op.CALL || i.op == Op.TAIL_CALL -> {
                        val f = of(i)
                        for ((k, v) in i.inputs.withIndex()) if (k < 2 || f.numbers shr (k - 2) and 1 == 0) other.add(v)
                    }
                    i.op == Ir.RETURN && g.numResult -> {}
                    else -> other.addAll(i.inputs)
                }
            }
            val found = HashSet<Inst>()
            for (b in g.blocks) for (i in b.insts) {
                if (i.virtual || !i.hasResult || i in other) continue
                val number = when (i.op) {
                    JsIr.PARAM -> i.a < g.direct && i in checked
                    Op.CALL -> of(i).let { it.result ?: (i in checked) }
                    else -> false
                }
                if (number) found.add(i)
            }
            return found
        }

        private companion object {
            val BOXED = Form(0, false)
            /** The tier's stress mode compiles before any call was seen: every call is taken for one of its functions. */
            val STRESS = T2.STRESS
        }
    }

    /** Which of [g]'s function's [n] parameters are passed as doubles, and whether its result is one (Graph.numbers). */
    fun numbers(g: Graph, n: Int) {
        g.numbers = 0
        g.numResult = false
        if (!NUMBERS || n !in 0..MAX_NUMBERS || !(g.code as CodeBlock).calledAtSites && !T2.STRESS) return
        g.direct = n
        val returns = g.blocks.flatMap { b -> b.insts.filter { it.op == Ir.RETURN } }
        val params = g.blocks.flatMap { b -> b.insts.filter { it.op == JsIr.PARAM && it.a < n } }
        // as many as may be, then fewer until the calls the function makes of itself agree
        if (!has(g.code as CodeBlock) { it == Op.LOAD_ARG }) for (p in params) g.numbers = g.numbers or (1 shl p.a)
        val checked = g.blocks.flatMap { b -> b.insts.filter { it.op == JsIr.CHECK_NUMBER || it.op == JsIr.CHECK_INT32 }.map { it.inputs[0] } }
        g.numResult = !g.tailCalls && Forms(g).let { f -> returns.any { r -> r.inputs[0].let { f.isNumber(it) || it in params && it in checked } } }
        while (true) {
            val f = Forms(g)
            val duals = f.duals()
            var numbers = g.numbers
            for (p in params) if (p !in duals) numbers = numbers and (1 shl p.a).inv()
            val result = g.numResult && returns.all { r ->
                val v = r.inputs[0]
                f.isNumber(v) || v in duals
            }
            if (numbers == g.numbers && result == g.numResult) return
            g.numbers = numbers
            g.numResult = result
        }
    }

    /** Pushes the calling frame's agent ([frame]: the local of the frame). */
    private fun JsEmit.agentOf(frame: Int) {
        mv.visitVarInsn(ALOAD, frame)
        mv.visitTypeInsn(CHECKCAST, FRAME)
        mv.visitFieldInsn(GETFIELD, FRAME, "realm", REALM_D)
        mv.visitFieldInsn(GETFIELD, "dev/mooner/neonjs/runtime/Realm", "agent", AGENT_D)
    }

    /**
     * The double on the stack, what a call that returns a number gave, to local [d], and to local [o] what it returned
     * where that was no number, else null (VmAgent.notNumber). [agent] pushes the agent. Calls nothing: the value is taken
     * whatever comes next.
     */
    fun JsEmit.takeResult(d: Int, o: Int, agent: () -> Unit) {
        val done = Label()
        mv.visitVarInsn(DSTORE, d)
        mv.visitInsn(ACONST_NULL)
        mv.visitVarInsn(ASTORE, o)
        mv.visitVarInsn(DLOAD, d)
        mv.visitVarInsn(DLOAD, d)
        mv.visitInsn(DCMPL)
        mv.visitJumpInsn(IFEQ, done)
        agent()
        mv.visitFieldInsn(GETFIELD, AGENT, "notNumber", OBJ)
        mv.visitVarInsn(ASTORE, o)
        agent()
        mv.visitInsn(ACONST_NULL)
        mv.visitFieldInsn(PUTFIELD, AGENT, "notNumber", OBJ)
        mv.visitLabel(done)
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
        /** agent.depth before the call. */
        private val depth = em.temp()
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
            val calls = em.temp()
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
            mv.visitVarInsn(ISTORE, depth)
            // (and the calls the caller's code has inlined around this one: Frame.inlined)
            mv.visitVarInsn(ILOAD, depth)
            em.frame()
            mv.visitFieldInsn(GETFIELD, FRAME, "inlined", "I")
            em.iconst(InlinePlace.DEPTH)
            mv.visitInsn(IAND)
            mv.visitInsn(IADD)
            mv.visitVarInsn(ISTORE, calls)
            mv.visitVarInsn(ILOAD, calls)
            mv.visitVarInsn(ALOAD, L_AGENT)
            mv.visitFieldInsn(GETFIELD, AGENT, "maxDepth", "I")
            mv.visitJumpInsn(IF_ICMPGE, limits)
            count()
            mv.visitVarInsn(ALOAD, L_AGENT)
            mv.visitFieldInsn(GETFIELD, AGENT, "callBudget", "I")
            mv.visitJumpInsn(IFGE, counted)
            mv.visitLabel(limits)
            mv.visitVarInsn(ALOAD, L_AGENT)
            mv.visitVarInsn(ILOAD, calls)
            em.rt("directLimits", "(${AGENT_D}I)V")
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
            mv.visitVarInsn(ALOAD, L_AGENT)
            mv.visitVarInsn(ILOAD, calls)
            mv.visitInsn(ICONST_1)
            mv.visitInsn(IADD)
            mv.visitFieldInsn(PUTFIELD, AGENT, "depth", "I")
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
                mv.visitInsn(ICONST_0)
                mv.visitVarInsn(ISTORE, depth)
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
            mv.visitVarInsn(ALOAD, L_AGENT)
            mv.visitVarInsn(ILOAD, depth)
            mv.visitFieldInsn(PUTFIELD, AGENT, "depth", "I")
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

        /** agent.callBudget less 1. */
        private fun count() {
            mv.visitVarInsn(ALOAD, L_AGENT)
            mv.visitInsn(DUP)
            mv.visitFieldInsn(GETFIELD, AGENT, "callBudget", "I")
            mv.visitInsn(ICONST_1)
            mv.visitInsn(ISUB)
            mv.visitFieldInsn(PUTFIELD, AGENT, "callBudget", "I")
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
     * Where the code is a method given its frame (Graph.body), the direct call's that makes it as well. Where the code
     * takes or returns numbers unboxed, also the forms of it with the arguments boxed and with the result boxed.
     */
    fun entries(g: Graph, cw: ClassWriter, name: String) {
        val n = g.direct
        val main = IrCodegen.directName(n, g.numResult)
        val mainDesc = IrCodegen.directDesc(n, g.numbers, g.numResult)
        method(cw, "run", "($VM_FRAME_D)$OBJ", 2) {
            val args = IntArray(n) { temp() }
            for (k in 0 until n) {
                mv.visitVarInsn(ALOAD, 1)
                mv.visitTypeInsn(CHECKCAST, FRAME)
                iconst(k)
                rt("arg", "(${FRAME_D}I)$OBJ")
                mv.visitVarInsn(ASTORE, args[k])
            }
            mv.visitVarInsn(ALOAD, 0)
            mv.visitVarInsn(ALOAD, 1)
            if (!g.body) {
                mv.visitInsn(ACONST_NULL)
                mv.visitInsn(ACONST_NULL)
            }
            unboxed(g, args)
            mv.visitMethodInsn(INVOKEVIRTUAL, name, g.codeMethod, if (g.body) IrCodegen.bodyDesc(g) else mainDesc, false)
            returnBoxed(g)
        }
        if (g.body) method(cw, main, mainDesc, 4 + IrCodegen.paramSlots(n, g.numbers)) {
            val from = Label()
            val to = Label()
            // (the locals kept for good, the agent's, are among the parameters')
            val args = keepParams(g)
            mv.visitVarInsn(ALOAD, 1)
            mv.visitTypeInsn(CHECKCAST, FRAME)
            mv.visitVarInsn(ASTORE, L_FRAME)
            val a = Activation(this, g.code as CodeBlock, args)
            a.enter(orRun = false)
            mv.visitLabel(from)
            mv.visitVarInsn(ALOAD, 0)
            frame()
            for ((k, l) in args.withIndex()) mv.visitVarInsn(if (g.numbers shr k and 1 != 0) DLOAD else ALOAD, l)
            mv.visitMethodInsn(INVOKEVIRTUAL, name, g.codeMethod, IrCodegen.bodyDesc(g), false)
            mv.visitLabel(to)
            a.leave()
            mv.visitInsn(if (g.numResult) DRETURN else ARETURN)
            a.thrown(from, to)
        }
        // the forms with the arguments boxed and with the result boxed
        for (numbers in setOf(g.numbers, 0)) for (num in setOf(g.numResult, false)) {
            if (numbers == g.numbers && num == g.numResult) continue
            method(cw, IrCodegen.directName(n, num), IrCodegen.directDesc(n, numbers, num), 4 + IrCodegen.paramSlots(n, numbers)) {
                for (k in 0 until 4) mv.visitVarInsn(ALOAD, k)
                if (numbers == g.numbers) forEachParam(n, numbers) { l, d -> mv.visitVarInsn(if (d) DLOAD else ALOAD, l) }
                else unboxed(g, IntArray(n) { 4 + it })
                mv.visitMethodInsn(INVOKEVIRTUAL, name, main, mainDesc, false)
                if (num) mv.visitInsn(DRETURN) else returnBoxed(g)
            }
        }
        for (m in 0..MAX_ARGS) if (m != n) method(cw, "direct$m", IrCodegen.directDesc(m), 4 + m) {
            for (k in 0 until 4 + minOf(m, n)) mv.visitVarInsn(ALOAD, k)
            for (k in m until n) pushUndefined()
            mv.visitMethodInsn(INVOKEVIRTUAL, name, "direct$n", IrCodegen.directDesc(n), false)
            mv.visitInsn(ARETURN)
        }
    }

    /** [f] with the local of each of a direct method's [n] parameters (and `odd`), and whether it is a double. */
    private inline fun forEachParam(n: Int, numbers: Int, first: Int = 4, f: (Int, Boolean) -> Unit) {
        var l = first
        for (k in 0 until n) {
            val d = numbers shr k and 1 != 0
            f(l, d)
            l += if (d) 2 else 1
        }
        if (numbers != 0) f(l, false)
    }

    /** The parameters of the method of [g]'s code or of its frame's (`odd` last, if any) in locals of their own. */
    fun JsEmit.keepParams(g: Graph): IntArray {
        val to = ArrayList<Int>()
        forEachParam(g.direct, g.numbers, if (g.codeMethod == "body" && this is JsCodegen) 2 else 4) { l, d ->
            val t = if (d) tempD() else temp()
            mv.visitVarInsn(if (d) DLOAD else ALOAD, l)
            mv.visitVarInsn(if (d) DSTORE else ASTORE, t)
            to.add(t)
        }
        return to.toIntArray()
    }

    /** Pushes the arguments in locals [args], Objects, as [g]'s code takes them. */
    private fun JsEmit.unboxed(g: Graph, args: IntArray) {
        for ((k, l) in args.withIndex()) {
            mv.visitVarInsn(ALOAD, l)
            if (g.numbers shr k and 1 != 0) rt("numArg", "($OBJ)D")
        }
        if (g.numbers == 0) return
        for (k in 0 until MAX_NUMBERS) if (g.numbers shr k and 1 != 0) mv.visitVarInsn(ALOAD, args[k]) else mv.visitInsn(ACONST_NULL)
        rt("oddArgs", "($OBJ$OBJ$OBJ)$OBJ")
    }

    /** Returns what [g]'s code did, on the stack, as an Object. */
    private fun JsEmit.returnBoxed(g: Graph) {
        if (g.numResult) {
            val d = tempD()
            val o = temp()
            takeResult(d, o) { agentOf(1) }
            mv.visitVarInsn(DLOAD, d)
            mv.visitVarInsn(ALOAD, o)
            rt("either", "(D$OBJ)$OBJ")
        }
        mv.visitInsn(ARETURN)
    }
}
