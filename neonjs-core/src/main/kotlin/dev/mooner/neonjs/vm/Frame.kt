package dev.mooner.neonjs.vm

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.compiler.InlinePlace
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
        inlined = 0
        inlinePc = 0
        if (inlineFn1 != null) {
            inlineFn1 = null
            inlineFn2 = null
            inlineFn3 = null
            inlineFn4 = null
            inlineFn5 = null
            inlineFn6 = null
        }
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
     * The call whose body compiled code is running inlined in this frame (docs/OPTIMIZING_TIER.md): 0 in none, else what
     * tells which (InlinePlace.id), its last bits in how many. The closures called, the outermost first, are kept until the
     * next call there; [inlinePc] is the position in the innermost body. Stack traces show each as a frame of its own, and the
     * frames of the calls made from there count them (Interpreter.runFrame): entering one stores two fields, leaving it one.
     */
    @JvmField var inlined = 0
    @JvmField var inlineFn1: JSClosure? = null
    @JvmField var inlineFn2: JSClosure? = null
    @JvmField var inlineFn3: JSClosure? = null
    @JvmField var inlineFn4: JSClosure? = null
    @JvmField var inlineFn5: JSClosure? = null
    @JvmField var inlineFn6: JSClosure? = null

    /** How many calls compiled code is in here without a frame of their own. */
    val inlinedDepth: Int get() = inlined and InlinePlace.DEPTH

    /** The closure of the inlined call [depth] calls deep (from 1). */
    fun inlineFn(depth: Int): JSClosure = (when (depth) {
        1 -> inlineFn1
        2 -> inlineFn2
        3 -> inlineFn3
        4 -> inlineFn4
        5 -> inlineFn5
        else -> inlineFn6
    })!!

    /** The code running: the innermost inlined body's, or the frame's own. */
    val body: CodeBlock get() = if (inlined == 0) code else inlineFn(inlinedDepth).code

    /** Each activation the frame stands for, the innermost first: its closure (null: none), its code and its position. */
    inline fun activations(take: (JSClosure?, CodeBlock, Int) -> Unit) {
        val at = inlined
        var pc = pc
        if (at != 0) {
            if (at and InlinePlace.BASELINE != 0) {
                val fn = inlineFn1!!
                take(fn, fn.code, inlinePc)
            } else {
                var p: InlinePlace? = code.place(at)
                pc = inlinePc
                while (p != null) {
                    take(inlineFn(p.depth), p.code, pc)
                    pc = p.callPc
                    p = p.parent
                }
            }
        }
        take(fn, code, pc)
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
