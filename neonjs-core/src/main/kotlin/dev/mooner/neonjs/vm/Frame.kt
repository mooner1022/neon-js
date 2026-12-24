package dev.mooner.neonjs.vm

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.runtime.*

/**
 * Activation record of an interpreted function, script or eval: JavaScript's [VmFrame]. Registers and operand stack
 * share [slots] (the core's, with [args], [sp], [pc] and [inlinePc]); [code] is the frame's code block, [realm] its
 * realm, and [fn], [thisValue], [newTarget], [env] and the rest are JavaScript's.
 */
open class Frame(
    @JvmField var fn: JSClosure?,
    @JvmField var code: CodeBlock,
    @JvmField var realm: Realm,
    @JvmField var thisValue: Any?,
    args: Array<Any?>,
    @JvmField var newTarget: Any?,
    @JvmField var env: Env?,
    /**
     * Compiled code to run this activation with (the code block's entry code), or null to interpret it. Not kept: a
     * frame run by compiled code has [NO_SLOTS] (see [isCompiled]), and every version of a block's code runs such a
     * frame; a deoptimization gives it slots and the interpreter continues it (dev.mooner.neonjs.jit.Deopt).
     */
    compiled: dev.mooner.neonjs.jit.CompiledCode? = code.compiled as dev.mooner.neonjs.jit.CompiledCode?,
) : VmFrame(args, if (compiled != null) VmFrame.NO_SLOTS else VmFrame.slotsFor(code), code.numRegs) {
    override val unit: dev.mooner.neonjs.compiler.CodeUnit get() = code
    override val agent: dev.mooner.neonjs.runtime.VmAgent get() = realm.agent

    /**
     * Generator / async and tail-call state, created on first use: most frames never need it, and every call allocates
     * a frame (a smaller one is cheaper, notably on ART).
     */
    @JvmField var ext: FrameExt? = null

    /**
     * Bumped each time the frame starts another activation (Agent.framePool): where an error was captured is a frame
     * and its activation (JSErrorObject.capturedAt).
     */
    @JvmField var activation = 0

    /**
     * The frame of the calls compiled code makes directly from this one (T2Code.direct), one after the other, whose
     * [parent] is this frame for good; null before the first, and once such a frame is not to be used again.
     */
    @JvmField var next: Frame? = null

    /** Tail calls directly nested in the call this frame is making (JitRt.tailTarget): each replaced the one before. */
    @JvmField var tails = 0

    override fun interpreted() {
        val p = parent
        if (p != null && p.next === this) p.next = null
    }

    /**
     * The frame of a returned call of compiled code (from Agent.framePool) made the frame of a new one, as the
     * constructor makes it for compiled code (nothing else holds a frame once its call returned: the stack traces
     * captured are strings, error objects hold a frame weakly with its activation, arguments objects hold the
     * arguments and the environment).
     */
    fun reuse(fn: JSClosure, code: CodeBlock, realm: Realm, thisValue: Any?, args: Array<Any?>, newTarget: Any?, env: Env?) {
        this.fn = fn
        this.code = code
        this.realm = realm
        this.thisValue = thisValue
        this.args = args
        this.newTarget = newTarget
        this.env = env
        sp = code.numRegs
        pc = 0
        activation++
    }

    /** A returned frame going into Agent.framePool: it keeps none of the call's values alive there. */
    fun release() {
        fn = null
        thisValue = null
        args = NO_SLOTS
        env = null
        slots = NO_SLOTS
        parent = null
        next = null
        leaveAllInlined()
        inlinePc = 0
    }

    /** As [reuse], of a frame with slots ([finish]ed): made that of a new call of [fn], as the constructor makes it for the interpreter. */
    fun restart(fn: JSClosure, code: CodeBlock, realm: Realm, thisValue: Any?, args: Array<Any?>, env: Env?) {
        reuse(fn, code, realm, thisValue, args, Undefined, env)
        if (slots.size < code.numRegs + code.maxStack) slots = VmFrame.slotsFor(code)
        initSlots()
    }

    /** As [release], of a frame with slots, which it keeps empty for [restart]. */
    fun finish() {
        val s = slots
        java.util.Arrays.fill(s, null)
        release()
        slots = s
        ext?.clear()
    }

    private fun ext(): FrameExt = ext ?: FrameExt().also { ext = it }

    // generator / async state
    var resumeMode: Int
        get() = ext?.resumeMode ?: 0
        set(v) { ext().resumeMode = v }
    var suspendKind: Int
        get() = ext?.suspendKind ?: 0
        set(v) { ext().suspendKind = v }
    var suspendValue: Any?
        get() = ext?.suspendValue
        set(v) { ext().suspendValue = v }
    var generator: Any?
        get() = ext?.generator
        set(v) { ext().generator = v }
    /** pc of the await instruction the frame is suspended at. */
    var awaitPc: Int
        get() = ext?.awaitPc ?: 0
        set(v) { ext().awaitPc = v }

    /** Set by instructions outside the main loop that requested a tail call. */
    var tailPending: Boolean
        get() = ext?.tailPending ?: false
        set(v) { ext().tailPending = v }

    /**
     * Deoptimization (dev.mooner.neonjs.jit.Deopt): a call that compiled code ran inlined and that this frame, now
     * interpreted, completes first when the interpreter continues it (a Deopt.Inlined); then an exception to throw at
     * [throwPc] before anything else (one that call threw).
     */
    var deoptCall: Any?
        get() = ext?.deoptCall
        set(v) { ext().deoptCall = v }
    var pendingThrow: Throwable?
        get() = ext?.pendingThrow
        set(v) { ext().pendingThrow = v }
    var throwPc: Int
        get() = ext?.throwPc ?: 0
        set(v) { ext().throwPc = v }

    /** Home object for scripts/eval executed in a method context (unused for functions: taken from fn). */
    var homeObject: JSObject?
        get() = ext?.homeObject
        set(v) { ext().homeObject = v }
    /** Active function for eval code inside functions. */
    @JvmField var parent: Frame? = null
    /**
     * The function whose body compiled code is running inlined in this frame (dev.mooner.neonjs.jit.Inlining), and the
     * pc in that body; [pc] stays at the call. Stack traces show the inlined call as a frame of its own. Calls inlined
     * into it, the optimizing tier's, make it the innermost one; the others are [outerFn]'s.
     */
    @JvmField var inlineFn: JSClosure? = null

    /**
     * Calls compiled inlined into one another (the optimizing tier's), but the innermost ([inlineFn]): [inlineCount] of
     * them, the function of each, outermost first, and its position, the call of the next one. Two have fields: a frame with a
     * [FrameExt] is not used again (Agent.framePool), and few calls are inlined deeper.
     */
    @JvmField var inlineCount = 0
    private var outerFn0: JSClosure? = null
    private var outerFn1: JSClosure? = null
    private var outerPc0 = 0
    private var outerPc1 = 0

    fun outerFn(level: Int): JSClosure = (if (level == 0) outerFn0 else if (level == 1) outerFn1 else ext!!.outerFns!![level - 2])!!
    fun outerPc(level: Int): Int = if (level == 0) outerPc0 else if (level == 1) outerPc1 else ext!!.outerPcs!![level - 2]

    /** The innermost inlined call is at the call at [at] of its body, of [callee]: that one is the innermost now. */
    fun enterInlined(callee: JSClosure, at: Int) {
        val n = inlineCount
        if (n == 0) {
            outerFn0 = inlineFn
            outerPc0 = at
        } else if (n == 1) {
            outerFn1 = inlineFn
            outerPc1 = at
        } else ext().enter(n - 2, inlineFn!!, at)
        inlineCount = n + 1
        inlinePc = 0
        inlineFn = callee
    }

    /** That call returned: the one it was made in is the innermost again. */
    fun leaveInlined() {
        val n = inlineCount - 1
        inlineCount = n
        if (n == 0) {
            inlineFn = outerFn0
            inlinePc = outerPc0
            outerFn0 = null
        } else if (n == 1) {
            inlineFn = outerFn1
            inlinePc = outerPc1
            outerFn1 = null
        } else {
            inlineFn = outerFn(n)
            inlinePc = outerPc(n)
            ext!!.outerFns!![n - 2] = null
        }
    }

    /** Ends all inlined calls: how many there were. */
    fun leaveAllInlined(): Int {
        if (inlineFn == null) return 0
        inlineFn = null
        val n = inlineCount
        if (n > 0) {
            inlineCount = 0
            outerFn0 = null
            outerFn1 = null
            ext?.outerFns?.let { java.util.Arrays.fill(it, null) }
        }
        return n + 1
    }

    init {
        if (compiled == null) initSlots()
    }

    private fun initSlots() {
        val regs = code.numRegs
        for (i in 0 until regs) slots[i] = Undefined
        val pr = code.paramRegs
        if (pr != null) {
            val n = minOf(pr.size, args.size)
            for (i in 0 until n) {
                val r = pr[i]
                if (r >= 0) slots[r] = args[i]
            }
        }
    }

    /** The rarely used part of a [Frame]. */
    class FrameExt {
        @JvmField var resumeMode = 0
        @JvmField var suspendKind = 0
        @JvmField var suspendValue: Any? = null
        @JvmField var generator: Any? = null
        @JvmField var awaitPc = 0
        @JvmField var tailPending = false
        @JvmField var homeObject: JSObject? = null
        @JvmField var deoptCall: Any? = null
        /** The arguments object, where one had to be made of a function that has none (Rt.argumentsObject). */
        @JvmField var argumentsObject: JSObject? = null
        @JvmField var pendingThrow: Throwable? = null
        @JvmField var throwPc = 0
        /** The inlined calls [outerFn] has no fields for, from the third on. */
        @JvmField var outerFns: Array<JSClosure?>? = null
        @JvmField var outerPcs: IntArray? = null

        fun enter(n: Int, fn: JSClosure, pc: Int) {
            var fns = outerFns
            var pcs = outerPcs
            if (fns == null || n == fns.size) {
                fns = (fns ?: arrayOfNulls(4)).copyOf(maxOf(4, n * 2))
                pcs = (pcs ?: IntArray(4)).copyOf(maxOf(4, n * 2))
                outerFns = fns
                outerPcs = pcs
            }
            fns[n] = fn
            pcs!![n] = pc
        }

        /** As new. */
        fun clear() {
            resumeMode = 0
            suspendKind = 0
            suspendValue = null
            generator = null
            awaitPc = 0
            tailPending = false
            homeObject = null
            deoptCall = null
            argumentsObject = null
            pendingThrow = null
            throwPc = 0
            outerFns = null
            outerPcs = null
        }
    }

    companion object {
        /** VmFrame.NO_SLOTS (the code generated reads it here). */
        @JvmField val NO_SLOTS: Array<Any?> = VmFrame.NO_SLOTS
        /** The [args] of a directly called frame (T2Code.direct), whose function reads none from there. */
        @JvmField val ARGS_NOT_KEPT: Array<Any?> = arrayOfNulls(0)
        const val SUSPEND_YIELD = 1
        const val SUSPEND_AWAIT = 2
        const val SUSPEND_INITIAL = 3
        const val SUSPEND_YIELD_RAW = 4

        const val MODE_NEXT = 0
        const val MODE_THROW = 1
        const val MODE_RETURN = 2
    }
}

/** Interpreted (bytecode) function object. */
class JSClosure(realm: Realm, @JvmField val code: CodeBlock, @JvmField val env: Env?, proto: JSObject?) : JSFunction(realm, proto) {
    @JvmField var homeObject: JSObject? = null
    /**
     * For arrow functions: `this` of the frame that created the closure. Arrows nested in functions read `this` through
     * a captured binding; this covers arrows whose enclosing `this` is the script/module/eval top level.
     */
    @JvmField var lexicalThis: Any? = Undefined
    /** Class constructor data: instance field records and private methods. */
    @JvmField var fields: ArrayList<FieldRecord>? = null
    @JvmField var privateMethods: ArrayList<PrivateElement>? = null
    /** Initializers added by decorators of instance methods / accessors: run before fields are initialized. */
    @JvmField var extraInitializers: ArrayList<JSObject>? = null
    /** What instances get without running code, made at the first construction (Rt.initializeInstanceElements). */
    @JvmField var instancePlan: InstancePlan? = null

    init {
        special = special or CALLABLE
        if (code.flags and CodeBlock.CONSTRUCTOR != 0) special = special or CONSTRUCTOR
        if (code.flags and CodeBlock.CLASS_CTOR != 0) special = special or CLASS_CONSTRUCTOR
    }

    override fun call(thisArg: Any?, args: Array<Any?>): Any? = Interpreter.callClosure(this, thisArg, args)

    override fun construct(args: Array<Any?>, newTarget: JSObject): Any? = Interpreter.constructClosure(this, args, newTarget)

    /** The `prototype` object of a function never read (Rt.makeClosure): made for the first that reads it. */
    override fun lazyValue(i: Int): Any = Rt.closurePrototype(this).also { put(i, it) }

    override fun sourceText(): String = code.sourceText() ?: "function ${debugName()}() { [native code] }"
}

/**
 * What the closures of a code block start with (CodeBlock.closureSite): immutable, for closures whose prototype has the
 * shape roots [roots] (its JSObject.childShapes, which are one prototype's, hence one realm's). [prototype]: the entry of
 * their `prototype`, made when first read; 0: none.
 */
class ClosureSite(@JvmField val roots: Any?, @JvmField val shape: Shape, @JvmField val length: Any?, @JvmField val name: String?, @JvmField val prototype: Int)

/** Class field definition record. [key] is a property key or a PrivateName. */
class FieldRecord(@JvmField val key: Any, @JvmField val initializer: Any?) {
    /** Initializers returned by field / accessor decorators: each maps the value to the next one. */
    @JvmField var decoratorInitializers: List<JSObject>? = null
    /** Functions registered with context.addInitializer by field decorators: run after the field is defined. */
    @JvmField var extraInitializers: List<JSObject>? = null
    /**
     * How the initializer gives the value (Rt.fieldValue): 0 until looked at; [CONST], [constant] without a call (a
     * literal: its code is one push and a return); [CALL], called with no arguments; [CALL_KEY], called with the key
     * (the code reads it: an anonymous function of a computed key is named after it).
     */
    @JvmField var mode = 0
    @JvmField var constant: Any? = null
    /**
     * The transition the field's definition last made on an object (an object of shape `before` without the key gets
     * shape `after`), a [FieldStep]: instances of a class get their fields in the same order from the same start.
     */
    @JvmField var step: FieldStep? = null

    companion object {
        const val CONST = 1
        const val CALL = 2
        const val CALL_KEY = 3
    }
}

/** A field's definition as a transition between two shared shapes ([FieldRecord.step]), several fields' ([InstancePlan]): immutable. */
open class FieldStep(@JvmField val before: Shape, @JvmField val after: Shape)

/**
 * What instances of a class get without running code ([JSClosure.instancePlan]): its [methods] private methods and the
 * constant fields of distinct keys its [fields] fields start with ([planned] of them), added at once to an ordinary
 * object of a shared shape that has none of the keys. [steps]: from which shape to which, the last ones used (a class's
 * instances start from one shape, its subclasses' each from another), replaced with one write.
 */
class InstancePlan(
    @JvmField val keys: Array<Any>, @JvmField val attrs: IntArray, @JvmField val values: Array<Any?>,
    @JvmField val planned: Int, @JvmField val methods: Int, @JvmField val fields: Int,
) {
    private class Step(before: Shape, after: Shape, @JvmField val link: Step?, @JvmField val depth: Int) : FieldStep(before, after)

    private var steps: Step? = null

    /** The step taken, where it was always the same one. */
    fun onlyStep(): FieldStep? = steps?.takeIf { it.link == null }

    /** The step for [o] as it is, or null where its elements are to be added one by one. */
    fun stepFrom(o: JSObject): FieldStep? {
        if (keys.isEmpty() || o.special and (JSObject.SPECIAL_ALL or JSObject.NOT_EXTENSIBLE) != 0) return null
        val s = o.shape ?: Shape.emptyShapeOf(o) ?: return null
        var e = steps
        while (e != null) {
            if (e.before === s) return e
            e = e.link
        }
        if (!s.shared) return null
        val l = s.layout!!
        for (k in keys) if (l.find(k, s.size) >= 0) return null
        val next = s.appendAll(keys, attrs) ?: return null
        val old = steps?.takeIf { it.depth < MAX_STEPS }
        return Step(s, next, old, (old?.depth ?: 0) + 1).also { steps = it }
    }

    companion object {
        /** Steps kept; one more starts over. */
        const val MAX_STEPS = 6
    }
}
