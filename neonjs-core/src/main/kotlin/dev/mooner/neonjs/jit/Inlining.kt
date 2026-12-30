package dev.mooner.neonjs.jit

import dev.mooner.neonjs.compiler.CallFeedback
import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.compiler.Op

/**
 * Which calls compiled code inlines (docs/ARCHITECTURE.md, section JIT, "Inlined calls").
 *
 * The interpreter records, at each CALL, the code block of the JS function called most ([CallFeedback], a majority
 * vote); without such feedback, the compiler's static targets stand in (CodeBlock.callHintPcs). When the caller is
 * compiled, a call whose recorded callee is small and simple enough gets the callee's body compiled into the caller
 * behind a guard: the function called is a [dev.mooner.neonjs.vm.JSClosure] whose code block
 * is that very block (`CodeBlock.inlineTargets`, an object identity) in the caller's realm. Anything else takes the
 * ordinary call. Nothing is assumed beyond the guard, and inlined bodies never inline further.
 */
internal object Inlining {
    /** `-Dneonjs.jit.inline=false` turns inlining off (part of the class identity). */
    @JvmField val ENABLED = System.getProperty("neonjs.jit.inline") != "false"

    /** `-Dneonjs.jit.inlineHandlers=false`: no body with exception handlers is inlined (the optimizing tier), to compare. */
    private val HANDLERS = System.getProperty("neonjs.jit.inlineHandlers") != "false"
    /** Exception handlers of an inlined body, at most. */
    private const val MAX_HANDLERS = 6

    /** Longest callee inlined, in bytecode ints. */
    const val MAX_CALLEE_CODE = 96
    /** Most calls inlined into one function. */
    const val MAX_SITES = 8
    /**
     * Calls a site must have recorded for its majority callee before it is inlined; `-Dneonjs.jit.inlineMinCount=N`
     * changes it (1 inlines nearly every call that ran: for stress tests).
     */
    @JvmField val MIN_COUNT: Int = Integer.getInteger("neonjs.jit.inlineMinCount", 16)

    /** The instructions an inlined body may contain: those the code generator compiles for it (JvmCompiler, Gen). */
    private val ALLOWED = BooleanArray(256).also { a ->
        for (op in intArrayOf(
            Op.NOP, Op.PUSH_UNDEF, Op.PUSH_NULL, Op.PUSH_TRUE, Op.PUSH_FALSE, Op.PUSH_CONST, Op.PUSH_INT,
            Op.POP, Op.DUP, Op.DUP2, Op.SWAP, Op.ROT3,
            Op.LOAD_REG, Op.STORE_REG, Op.LOAD_REG_TDZ, Op.CHECK_REG_TDZ,
            Op.LOAD_ENV, Op.STORE_ENV, Op.LOAD_ENV_TDZ, Op.CHECK_ENV_TDZ,
            Op.LOAD_GLOBAL, Op.LOAD_GLOBAL_TYPEOF, Op.STORE_GLOBAL, Op.LOAD_THIS,
            // (a parameter with a default value or a pattern: the call's argument)
            Op.LOAD_ARG, Op.REQUIRE_COERCIBLE,
            Op.GET_PROP, Op.PUT_PROP, Op.GET_ELEM, Op.PUT_ELEM, Op.GET_PRIVATE, Op.PUT_PRIVATE, Op.HAS_PRIVATE,
            Op.ADD, Op.SUB, Op.MUL, Op.DIV, Op.MOD, Op.EXP, Op.SHL, Op.SAR, Op.SHR, Op.BAND, Op.BOR, Op.BXOR,
            Op.EQ, Op.NE, Op.SEQ, Op.SNE, Op.LT, Op.GT, Op.LE, Op.GE, Op.INSTANCEOF, Op.IN,
            Op.NEG, Op.TO_NUMBER, Op.NOT, Op.BNOT, Op.TYPEOF, Op.TO_NUMERIC, Op.INC, Op.DEC, Op.TO_PART, Op.CONCAT,
            Op.JUMP, Op.JUMP_IF_TRUE, Op.JUMP_IF_FALSE, Op.JUMP_IF_NULLISH, Op.JUMP_IF_NOT_NULLISH,
            Op.JUMP_IF_UNDEFINED, Op.JUMP_IF_NOT_UNDEFINED,
            Op.RETURN, Op.CALL, Op.NEW, Op.THROW, Op.THROW_ERROR,
            Op.NEW_OBJECT, Op.NEW_ARRAY, Op.ARRAY_PUSH, Op.ARRAY_HOLE, Op.NEW_OBJECT_LITERAL,
        )) a[op] = true
    }

    /**
     * Whether [callee] can be inlined into [caller]: an ordinary function (not a generator, async function or class
     * constructor), no exception handlers (but in the optimizing tier: [handled]), and only [ALLOWED] instructions: none that reads the callee's own frame but
     * for its arguments one by one (not `arguments`, `new.target`, the function itself), creates scopes or closures, or
     * resolves names dynamically. `this` is bound when the body is entered, as a call binds it (JitRt.inlineThis). A
     * callee of the other strictness (class methods are strict, scripts mostly sloppy) is inlined as any other: the
     * helpers that behave differently in strict code (a failed assignment throws) read the strictness of the innermost
     * call the frame records (JitRt.strict).
     */
    fun eligible(callee: CodeBlock, maxCode: Int = MAX_CALLEE_CODE): Boolean {
        val f = callee.flags
        if (f and (CodeBlock.GENERATOR or CodeBlock.ASYNC or CodeBlock.CLASS_CTOR or CodeBlock.DERIVED or CodeBlock.NO_JIT) != 0) return false
        return bodyEligible(callee, maxCode)
    }

    /**
     * Whether a construction (`new`) of [callee] can be inlined into [caller] (the optimizing tier): a constructor whose
     * `this` is made before its body runs (not a derived class's: Interpreter.constructClosure) and that has a body (not
     * a class's default one), whose body [eligible] would inline (a class constructor's too: it is constructed here).
     */
    fun constructible(callee: CodeBlock, maxCode: Int): Boolean {
        val f = callee.flags
        if (f and CodeBlock.CONSTRUCTOR == 0 || f and (CodeBlock.DERIVED or CodeBlock.DEFAULT_CTOR or CodeBlock.NO_JIT) != 0) return false
        return bodyEligible(callee, maxCode, CONSTRUCTOR_ALLOWED)
    }

    /**
     * Whether a construction of [callee], a derived class's constructor with a body, can be inlined (the optimizing
     * tier): its body may also read the function and new.target, call super() and initialize `this` in its register
     * ([DERIVED_ALLOWED]; a `this` kept in an environment, for an arrow function or eval, is not).
     */
    fun constructibleDerived(callee: CodeBlock, maxCode: Int): Boolean {
        val f = callee.flags
        if (f and CodeBlock.CONSTRUCTOR == 0 || f and CodeBlock.DERIVED == 0 || f and (CodeBlock.DEFAULT_CTOR or CodeBlock.NO_JIT) != 0) return false
        return bodyEligible(callee, maxCode, DERIVED_ALLOWED)
    }

    /**
     * [eligible] for the optimizing tier, whose inlined bodies may also read `super.name` (the home object is the
     * callee closure's: JsIr.CLOSURE_HOME), have a rest parameter (an array of the arguments left, whose number the
     * call gives), enter scopes and make functions ([SCOPES]).
     */
    fun eligibleInTier(callee: CodeBlock, maxCode: Int): Boolean {
        val f = callee.flags
        if (f and (CodeBlock.GENERATOR or CodeBlock.ASYNC or CodeBlock.CLASS_CTOR or CodeBlock.DERIVED or CodeBlock.NO_JIT) != 0) return false
        return bodyEligible(callee, maxCode, TIER_ALLOWED)
    }

    /** Those that read the call's arguments: known where it is built in place. */
    private val ARGUMENTS = intArrayOf(Op.ARGS_LENGTH, Op.ARGS_ELEM, Op.APPLY_ARGS, Op.SPREAD_ARGS)

    /** Scopes and closures: the environment is a value of the tier's graphs (Environments). */
    private val SCOPES = intArrayOf(Op.PUSH_SCOPE, Op.POP_SCOPE, Op.COPY_SCOPE, Op.MAKE_CLOSURE)

    /** What object literals and rest patterns do besides [Op.NEW_OBJECT_LITERAL]: none reads the frame but for its realm. */
    private val OBJECTS = intArrayOf(Op.SPREAD_OBJECT, Op.COPY_DATA_PROPS, Op.COPY_DATA_PROPS_EXCL, Op.DEFINE_FIELD, Op.DEFINE_FIELD_ELEM, Op.TO_PROPERTY_KEY, Op.SET_PROTO)

    /**
     * Iteration, whose state is in the body's registers, the way on from a `finally`, and the environment a `try` keeps for
     * its handler.
     */
    private val STATEMENTS = intArrayOf(Op.GET_ENV, Op.SET_ENV, Op.GET_ITERATOR, Op.ITER_STEP, Op.ITER_STEP_U, Op.ITER_REST, Op.ITER_CLOSE, Op.ITER_CLOSE_THROW,
        Op.FOR_IN_START, Op.FOR_IN_NEXT, Op.JUMP_TABLE)

    private val TIER_ALLOWED = ALLOWED.copyOf().also { a ->
        for (op in SCOPES) a[op] = true
        for (op in STATEMENTS) a[op] = true
        for (op in OBJECTS) a[op] = true
        for (op in intArrayOf(Op.LOAD_HOME, Op.GET_SUPER_BASE, Op.GET_SUPER_PROP, Op.CREATE_REST, Op.CALL_SPREAD, Op.ARRAY_SPREAD, Op.NEW_SPREAD, Op.PROMISE_OF)) a[op] = true
        for (op in ARGUMENTS) a[op] = true
        // (a call like any other there: the body it would replace has no frame of its own)
        a[Op.TAIL_CALL] = true
    }

    private val CONSTRUCTOR_ALLOWED = ALLOWED.copyOf().also { a ->
        for (op in SCOPES) a[op] = true
        for (op in STATEMENTS) a[op] = true
        for (op in OBJECTS) a[op] = true
        for (op in intArrayOf(Op.CREATE_REST, Op.CALL_SPREAD, Op.ARRAY_SPREAD, Op.NEW_SPREAD)) a[op] = true
        for (op in ARGUMENTS) a[op] = true
    }

    private val DERIVED_ALLOWED = ALLOWED.copyOf().also { a ->
        for (op in STATEMENTS) a[op] = true
        for (op in intArrayOf(Op.LOAD_FUNCTION, Op.GET_PROTO_OF, Op.LOAD_NEW_TARGET, Op.SUPER_CALL, Op.INIT_THIS_REG, Op.INIT_INSTANCE, Op.DERIVED_RETURN, Op.CREATE_REST,
            Op.SUPER_CALL_SPREAD, Op.CALL_SPREAD, Op.ARRAY_SPREAD, Op.NEW_SPREAD)) a[op] = true
        for (op in ARGUMENTS) a[op] = true
    }

    fun readsArguments(callee: CodeBlock): Boolean {
        val code = callee.code
        var pc = 0
        while (pc < code.size) {
            if (code[pc] in Op.ARGS_LENGTH..Op.SPREAD_ARGS) return true
            pc += Op.length(code, pc)
        }
        return false
    }

    /**
     * Whether the optimizing tier inlines a body with [callee]'s exception handlers: few, and none that needs what its
     * code had on the operand stack (one that only closes an iterator and throws on does not).
     */
    private fun handled(callee: CodeBlock): Boolean {
        val h = callee.handlers
        if (!HANDLERS || h.size > 4 * MAX_HANDLERS) return false
        val code = callee.code
        for (k in h.indices step 4) if (h[k + 3] > 0) {
            val pc = h[k + 2]
            if (code[pc] != Op.ITER_CLOSE_THROW || code[pc + Op.length(code, pc)] != Op.THROW) return false
        }
        return true
    }

    private fun bodyEligible(callee: CodeBlock, maxCode: Int, allowed: BooleanArray = ALLOWED): Boolean {
        if (callee.strictPcs != null || callee.handlers.isNotEmpty() && (allowed === ALLOWED || !handled(callee))) return false
        val code = callee.code
        if (code.size > maxCode) return false
        // null: no parameter in a register (none at all, or ones read with LOAD_ARG)
        if (allowed === ALLOWED) callee.paramRegs?.let { pr -> for (r in pr) if (r < 0) return false }
        // (its scopes are the graph's own, whoever may name their variables: not the frame's)
        else if (callee.flags and CodeBlock.HAS_EVAL != 0) return false
        var pc = 0
        while (pc < code.size) {
            val op = code[pc]
            if (op < 0 || op >= allowed.size || !allowed[op]) return false
            pc += Op.length(code, pc)
        }
        return true
    }

    /**
     * The calls of [cb] to inline: (pc of the CALL, callee), at most [MAX_SITES]. From the interpreter's feedback; for a
     * block that has none (compiled mode records no calls, and adaptive mode may compile a loop before any call), from
     * the compiler's static targets (CodeBlock.callHint). The generated code checks the target either way.
     */
    fun plan(cb: CodeBlock): List<Pair<Int, CodeBlock>> {
        if (!ENABLED) return emptyList()
        val fb = cb.callFeedback
        if (fb == null && cb.callHintPcs == null) return emptyList()
        val code = cb.code
        val out = ArrayList<Pair<Int, CodeBlock>>()
        var pc = 0
        while (pc < code.size && out.size < MAX_SITES) {
            if (code[pc] == Op.CALL) {
                val target = if (fb == null) cb.callHint(pc) else fb.getOrNull(pc)?.takeIf { it.count >= MIN_COUNT }?.target
                if (target != null && eligible(target)) out.add(pc to target)
            }
            pc += Op.length(code, pc)
        }
        return out
    }
}
