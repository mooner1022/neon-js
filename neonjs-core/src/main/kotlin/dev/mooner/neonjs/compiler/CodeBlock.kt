package dev.mooner.neonjs.compiler

import dev.mooner.neonjs.parser.FunctionKind

/** Source text holder shared by all code blocks of one script/module/eval. */
class Source(val name: String, val text: String) {
    private var lineStarts: IntArray? = null
    /** Owning script or module record (used for import.meta and import() referrers). */
    @JvmField var owner: Any? = null

    /** 1-based line and column for an offset. */
    fun lineCol(pos: Int): Pair<Int, Int> {
        var ls = lineStarts
        if (ls == null) {
            val list = ArrayList<Int>()
            list.add(0)
            var i = 0
            while (i < text.length) {
                val c = text[i]
                if (c == '\n' || c == ' ' || c == ' ') list.add(i + 1)
                else if (c == '\r') {
                    if (i + 1 < text.length && text[i + 1] == '\n') i++
                    list.add(i + 1)
                }
                i++
            }
            ls = list.toIntArray()
            lineStarts = ls
        }
        var lo = 0
        var hi = ls.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (ls[mid] <= pos) lo = mid else hi = mid - 1
        }
        return (lo + 1) to (pos - ls[lo] + 1)
    }
}

/** Runtime descriptor of a declarative environment created for a [Scope]. */
class ScopeInfo(
    @JvmField val names: Array<String>,
    @JvmField val flags: IntArray,
    @JvmField val kind: ScopeKind,
) {
    @JvmField val size = names.size
    private val index: HashMap<String, Int>? = if (names.size > 6) HashMap<String, Int>().also { m -> names.forEachIndexed { i, n -> m[n] = i } } else null

    /** True when sloppy direct eval may add bindings to environments of this scope. */
    @JvmField var evalVarTarget = false
    @JvmField var isFunctionScope = false

    fun lookup(name: String): Int {
        if (index != null) return index[name] ?: -1
        for (i in names.indices) if (names[i] == name) return i
        return -1
    }

    /** Initial slot values: lexical bindings start uninitialized. */
    fun newSlots(): Array<Any?> {
        val a = arrayOfNulls<Any?>(size)
        for (i in 0 until size) a[i] = if (flags[i] and F_TDZ != 0) dev.mooner.neonjs.runtime.Uninitialized else dev.mooner.neonjs.runtime.Undefined
        return a
    }

    companion object {
        const val F_TDZ = 1
        const val F_CONST = 2
        /** Named function expression binding: assignments are ignored in sloppy mode. */
        const val F_CALLEE = 4
        const val F_LEXICAL = 8
        const val F_PSEUDO = 16
        const val F_FUNCTION = 32
        const val F_CATCH = 64
        const val F_PRIVATE = 128

        fun from(s: Scope): ScopeInfo {
            val bs = s.bindings.values.filter { it.inEnv }.sortedBy { it.slot }
            val names = Array(bs.size) { bs[it].name }
            val flags = IntArray(bs.size) { i ->
                val b = bs[i]
                var f = 0
                if (b.needsTdz) f = f or F_TDZ
                if (b.kind.isConst) f = f or F_CONST
                if (b.kind == BKind.CALLEE) f = f or F_CALLEE
                if (b.kind.isLexical) f = f or F_LEXICAL
                if (b.kind == BKind.THIS || b.kind == BKind.NEW_TARGET || b.kind == BKind.HOME || b.kind == BKind.FN) f = f or F_PSEUDO
                if (b.kind == BKind.FUNCTION) f = f or F_FUNCTION
                if (b.kind == BKind.CATCH) f = f or F_CATCH
                if (b.kind == BKind.PRIVATE) f = f or F_PRIVATE
                f
            }
            val info = ScopeInfo(names, flags, s.kind)
            info.evalVarTarget = s.evalVarTarget
            info.isFunctionScope = s.kind == ScopeKind.FUNCTION || s.kind == ScopeKind.BODY || s.kind == ScopeKind.EVAL
            return info
        }
    }
}

/** The callee a CALL site saw most: a majority vote (Boyer-Moore) over the code blocks called there. */
class CallFeedback {
    @JvmField var target: CodeBlock? = null
    @JvmField var count = 0
    /** The builtin intrinsic (NativeFunction.intrinsic) called there: 0 none, -1 more than one. */
    @JvmField var intrinsic = 0

    fun recordIntrinsic(id: Int) {
        intrinsic = if (intrinsic == 0 || intrinsic == id) id else -1
    }

    /**
     * Of a builtin that calls a function for each element of an array: that function's code, by majority as [target]
     * is, and what the array's elements were ([ValueProfile] bits, of a few of them).
     */
    @JvmField var callback: CallFeedback? = null
    @JvmField var elements = 0
    /** Of a call of Function.prototype.call or apply, or of a bound function (MathIntrinsic.callsThis): the call it made. */
    @JvmField var inner: CallFeedback? = null
    /**
     * The number of elements of the array spread there, or given to `apply`, or of the arguments a function was bound
     * to: -1 none seen, -2 no one number, [NO_ARRAY] where some were no arrays.
     */
    @JvmField var length = -1

    fun recordLength(v: Any?) = recordLength(if (v is dev.mooner.neonjs.runtime.JSArray) v.denseLen else NO_ARRAY)

    private fun recordLength(n: Int) {
        length = if (length == -1 || length == n) n else if (length == NO_ARRAY || n == NO_ARRAY) NO_ARRAY else -2
    }

    /** The call of bound function [fn]. */
    fun recordBound(fn: dev.mooner.neonjs.runtime.BoundFunction) {
        recordIntrinsic(dev.mooner.neonjs.runtime.MathIntrinsic.BOUND)
        recordLength(fn.boundArgs.size)
        val inner = inner ?: CallFeedback().also { inner = it }
        when (val target = fn.target) {
            is dev.mooner.neonjs.vm.JSClosure -> inner.record(target.code)
            is dev.mooner.neonjs.runtime.NativeFunction -> inner.recordIntrinsic(target.intrinsic)
            else -> inner.recordIntrinsic(-1)
        }
    }

    /** The builtin as the optimizing tier builds it at the call (a jit.opt.HostedSite). */
    @JvmField var hosted: Any? = null

    fun recordHosted(array: Any?, fn: Any?) {
        if (fn is dev.mooner.neonjs.runtime.BoundFunction) (callback ?: CallFeedback().also { callback = it }).recordBound(fn)
        if (fn is dev.mooner.neonjs.vm.JSClosure) (callback ?: CallFeedback().also { callback = it }).let {
            if (it.target === fn.code) it.count++ else if (it.count == 0) { it.target = fn.code; it.count = 1 } else it.count--
        }
        if (array is dev.mooner.neonjs.runtime.JSArray) {
            val n = array.denseLen
            if (n > 0) for (i in intArrayOf(0, n / 2, n - 1)) {
                val v = array.denseAt(i)
                if (v != null && v !== dev.mooner.neonjs.runtime.Hole) elements = elements or ValueProfile.kindOf(v)
            }
        }
    }

    fun record(cb: CodeBlock) {
        if (target === cb) {
            if (++count == dev.mooner.neonjs.jit.Inlining.MIN_COUNT) cb.calledAtSites = true
            return
        }
        target?.let {
            saw(it)
            saw(cb)
        }
        if (count == 0) {
            target = cb
            count = 1
        } else count--
    }

    /**
     * Where more than one function was called: the first [MAX_TARGETS] of them, in the order seen, and how often each was
     * where the one before was another; [more] where there were others.
     */
    @JvmField var targets: Array<CodeBlock?>? = null
    @JvmField var changes: IntArray? = null
    @JvmField var more = false

    private fun saw(cb: CodeBlock) {
        val all = targets ?: arrayOfNulls<CodeBlock>(MAX_TARGETS).also {
            changes = IntArray(MAX_TARGETS)
            targets = it
        }
        for (k in all.indices) {
            val c = all[k]
            if (c == null) all[k] = cb
            if (c == null || c === cb) {
                changes!![k]++
                return
            }
        }
        more = true
    }

    companion object {
        const val MAX_TARGETS = 8
        const val NO_ARRAY = -3
    }
}

/**
 * How an element access reads or writes memory, as compiled code does it in place: the element's code (an array's dense
 * element, or a typed array's element type), whether the typed array's buffer holds its elements as such
 * (JSArrayBuffer.store) or as bytes, and whether the view covers all of it.
 */
internal object ElemForm {
    /** The element's code: ElementType's ordinal plus 1 (JSTypedArray.elemCode), or [ARRAY]. */
    const val CODE = 15
    /** An element of a JSArray within its dense elements, no hole. */
    const val ARRAY = 13
    /** A character of a string within it (loads only). */
    const val STRING = 14
    /** As [ARRAY], of an array that has its elements unboxed (JSArray.nums). */
    const val NUMS = 15
    /** An element of a JSArray, boxed or not. */
    const val EITHER = 31
    /** The buffer holds elements of the type (always bytes for the types of one byte). */
    const val NATIVE = 16
    /** The view starts past its buffer's start, or ends before its end. */
    const val PART = 32
    /** Loads: at an index that is none of an element too, past the end mostly. */
    const val OPEN = 64
    /** Loads of an array: a hole too. */
    const val HOLES = 128
    /** Anything else, or more than one. */
    const val NONE = 0xFF

    const val INT8 = 1
    const val UINT8 = 2
    const val UINT8C = 3
    const val INT16 = 4
    const val UINT16 = 5
    const val INT32 = 6
    const val UINT32 = 7
    const val FLOAT32 = 9
    const val FLOAT64 = 10
    const val BIGINT64 = 11
    const val BIGUINT64 = 12

    fun code(form: Int) = form and CODE
    /** Whether it is of a JSArray's elements: [ARRAY], [NUMS] or [EITHER]. */
    fun isArray(form: Int) = form and ARRAY == ARRAY
    /** What tells the objects of [form] from others: [ARRAY], or a typed array's code. */
    fun of(form: Int) = if (isArray(form)) ARRAY else code(form)

    /**
     * Where [dev.mooner.neonjs.compiler.CodeUnit.t2Failed] has it that an access of an array's elements at [pc] found them
     * boxed or not, or a value of another sort, where the code took it for the other: the code made next takes [EITHER], and
     * only what that leaves for is noted at [pc].
     */
    fun noted(code: CodeUnit, pc: Int) = code.code.size + 2 + pc
    /** The place of a load at [pc] that takes an index without an element too ([OPEN], [HOLES]): what failed there is noted by it. */
    fun opened(code: CodeUnit, pc: Int) = 2 * (code.code.size + 2) + pc
    fun isNative(form: Int) = form and NATIVE != 0
    fun isPart(form: Int) = form and PART != 0
    /** The element size's shift of a typed array's form. */
    fun shift(form: Int) = when (code(form)) {
        INT8, UINT8, UINT8C -> 0
        INT16, UINT16 -> 1
        FLOAT64, BIGINT64, BIGUINT64 -> 3
        else -> 2
    }
    /** Whether the elements are BigInts (of 64 bits). */
    fun isBigInt(form: Int) = code(form).let { it == BIGINT64 || it == BIGUINT64 }
    /** Whether a store of an int into such an element keeps the int's low bits (as a bitwise operator would). */
    fun truncates(form: Int) = code(form).let { it == INT8 || it == UINT8 || it in INT16..UINT32 }
    fun isInteger(form: Int) = code(form) in INT8..UINT32

    /** The form of an access of [o] at [key]; a typed array's store past its end counts (it does nothing), a [load] is [OPEN]. */
    fun of(o: Any?, key: Any?, load: Boolean): Int {
        val i = when (key) {
            is Double -> key.toInt().also { if (it.toDouble() != key) return NONE }
            is Int -> key
            else -> return NONE
        }
        if (o is dev.mooner.neonjs.runtime.JSArray) {
            val form = if (o.nums != null) NUMS else ARRAY
            if (i !in 0 until o.denseLen) return if ((load || i == o.denseLen) && !o.sparse) form or OPEN else NONE
            return if (form == NUMS || o.elems[i] !== dev.mooner.neonjs.runtime.Hole) form else if (load) ARRAY or HOLES else NONE
        }
        if (o is CharSequence) return if (!load) NONE else if (i >= 0 && i < o.length) STRING else STRING or OPEN
        if (o !is dev.mooner.neonjs.builtins.JSTypedArray || o.elemCode == 0) return NONE
        val n = o.fixedLength
        val at = if (load && (i < 0 || i >= n)) OPEN else 0
        val s = o.buffer.store
        // (elements of another type: the access makes bytes of them)
        if (s !is ByteArray && !dev.mooner.neonjs.builtins.BufferOps.holds(s, o.type))
            return at or o.elemCode or (if (o.buffer.byteLength() == n shl o.type.shift) 0 else PART)
        return at or when (s) {
            is ByteArray -> o.elemCode or (if (s.size == n shl o.type.shift) 0 else PART)
            is DoubleArray -> o.elemCode or NATIVE or (if (s.size == n) 0 else PART)
            is LongArray -> o.elemCode or NATIVE or (if (s.size == n) 0 else PART)
            is FloatArray -> o.elemCode or NATIVE or (if (s.size == n) 0 else PART)
            is IntArray -> o.elemCode or NATIVE or (if (s.size == n) 0 else PART)
            is ShortArray -> o.elemCode or NATIVE or (if (s.size == n) 0 else PART)
            else -> NONE
        }
    }

    /**
     * The form of accesses of forms [a] and [b], [a] not [NONE]: [NONE] but where only [PART] and what a load found none at
     * ([OPEN], [HOLES]) differ, or both are of arrays.
     */
    fun join(a: Int, b: Int): Int {
        if (b == NONE) return NONE
        if (isArray(a) && isArray(b)) return (if (a and EITHER == b and EITHER) a else EITHER) or ((a or b) and (OPEN or HOLES))
        return if (a or PART or OPEN == b or PART or OPEN) a or b else NONE
    }
}

/** An element access by one key: the value itself ([key], compared by identity) and the cache of the property it names. */
class KeyedSite private constructor(@JvmField val key: Any) {
    @JvmField val site = dev.mooner.neonjs.runtime.PropSite(key)

    companion object {
        /** No one key. */
        @JvmField val SEVERAL = KeyedSite("")
        private const val MAX_LENGTH = 64

        fun of(key: Any): KeyedSite =
            if (key is String && (key.length > MAX_LENGTH || dev.mooner.neonjs.runtime.PK.fromString(key) !is String)) SEVERAL else KeyedSite(key)
    }
}

/**
 * Kinds of the values the interpreter saw a code block produce, for the optimizing tier's speculation
 * (docs/OPTIMIZING_TIER.md, "Feedback"): at the pc of each GET_PROP, GET_ELEM, CALL and LOAD_ENV, and for each formal
 * parameter at entry, a set of [kindOf] bits. Written without synchronization: a lost bit only means a speculation
 * that fails and deoptimizes.
 */
class ValueProfile(codeSize: Int, params: Int) {
    @JvmField val values = ByteArray(codeSize)
    @JvmField val params = ByteArray(params)

    fun record(pc: Int, v: Any?) {
        val k = kindOf(v)
        val old = values[pc].toInt()
        if (old and k != k) values[pc] = (old or k).toByte()
    }

    /**
     * The conditional jump at [pc] was [taken], or not: [WAY_TAKEN] or [WAY_NOT], and above these two bits how many times,
     * up to 63; both of them alone once both were seen.
     */
    fun way(pc: Int, taken: Boolean) {
        val old = values[pc].toInt()
        if (old == WAY_TAKEN or WAY_NOT) return
        val w = if (taken) WAY_TAKEN else WAY_NOT
        if (old and (WAY_TAKEN or WAY_NOT) == w) {
            if (old and 0xFC != 0xFC) values[pc] = (old + 4).toByte()
        } else values[pc] = (if (old == 0) w or 4 else WAY_TAKEN or WAY_NOT).toByte()
    }

    /** The way the conditional jump at [pc] always went, where it did so [times] times or more: [WAY_TAKEN] or [WAY_NOT]; else 0. */
    fun onlyWay(pc: Int, times: Int): Int {
        val v = values[pc].toInt() and 0xFF
        val w = v and (WAY_TAKEN or WAY_NOT)
        return if (w != (WAY_TAKEN or WAY_NOT) && v shr 2 >= times) w else 0
    }

    /** GET_ITERATOR at [pc] made [rec]: whether it was only of arrays iterated by the original iterator ([ARRAY]). */
    fun iterated(pc: Int, rec: dev.mooner.neonjs.vm.IteratorRecord) {
        val k = if (rec.array != null) ARRAY else OTHER
        val old = values[pc].toInt()
        if (old and k != k) values[pc] = (old or k).toByte()
    }

    /** What each GET_ELEM and PUT_ELEM reads and writes ([ElemForm]), 0 where none ran; null before the first. */
    @JvmField var elems: ByteArray? = null

    /** GET_ELEM ([load]) or PUT_ELEM at [pc] of [o] and [key]. */
    fun recordElem(pc: Int, o: Any?, key: Any?, load: Boolean) {
        val e = elems ?: ByteArray(values.size).also { elems = it }
        val old = e[pc].toInt() and 0xFF
        if (old == ElemForm.NONE) return
        val f = ElemForm.of(o, key, load)
        if (old != f) e[pc] = (if (old == 0) f else ElemForm.join(old, f)).toByte()
    }

    /**
     * The one key each GET_ELEM and PUT_ELEM of an object used, a symbol or a string that names no index, with a cache of
     * its property ([KeyedSite]); [KeyedSite.SEVERAL] where there were more, or others. Null before the first.
     */
    @JvmField var keyed: Array<KeyedSite?>? = null

    /** The cache for GET_ELEM or PUT_ELEM at [pc] by [key], where all keys were this very one; else null. */
    fun keyed(pc: Int, key: Any?): KeyedSite? {
        val all = keyed
        if (key !is String && key !is dev.mooner.neonjs.runtime.JSSymbol) {
            if (all != null && all[pc] != null) all[pc] = KeyedSite.SEVERAL
            return null
        }
        val s = all?.get(pc)
        if (s != null) {
            if (s.key === key) return s
            all[pc] = KeyedSite.SEVERAL
            return null
        }
        val made = KeyedSite.of(key)
        (all ?: arrayOfNulls<KeyedSite>(values.size).also { keyed = it })[pc] = made
        return made.takeIf { it !== KeyedSite.SEVERAL }
    }

    fun recordArgs(args: Array<Any?>) {
        for (i in params.indices) {
            val k = kindOf(if (i < args.size) args[i] else dev.mooner.neonjs.runtime.Undefined)
            val old = params[i].toInt()
            if (old and k != k) params[i] = (old or k).toByte()
        }
    }

    companion object {
        /** A number that is an int32 (not -0). */
        const val INT = 1
        /** Of a GET_ITERATOR ([iterated]); [OTHER]: something else. */
        const val ARRAY = 1
        /** Of a conditional jump ([way]). */
        const val WAY_TAKEN = 1
        const val WAY_NOT = 2
        /** Any other number. */
        const val DOUBLE = 2
        const val STRING = 4
        const val BOOLEAN = 8
        /** `undefined` or `null`. */
        const val NULLISH = 16
        /** An object that is not callable. */
        const val OBJECT = 32
        const val FUNCTION = 64
        /** BigInt, Symbol, anything else. */
        const val OTHER = 128

        @JvmStatic
        fun kindOf(v: Any?): Int = when (v) {
            is Double -> {
                val i = v.toInt()
                if (i.toDouble() == v && (i != 0 || 1.0 / v > 0)) INT else DOUBLE
            }
            is CharSequence -> STRING
            is Boolean -> BOOLEAN
            is dev.mooner.neonjs.runtime.JSObject -> if (v.special and dev.mooner.neonjs.runtime.JSObject.CALLABLE != 0) FUNCTION else OBJECT
            else -> if (v === dev.mooner.neonjs.runtime.Undefined || v === dev.mooner.neonjs.runtime.Null) NULLISH else OTHER
        }
    }
}

/**
 * Compiled function template (bytecode + metadata): JavaScript's [CodeUnit]. What the execution core reads is the unit's
 * (bytecode, constants, handlers, registers, flags, the JIT's state); the rest is JavaScript's. [CodeUnit.lineTable]
 * holds pairs (pc, source position).
 */
class CodeBlock(name: String, @JvmField val kind: FunctionKind) : CodeUnit(name) {
    init {
        dialect = dev.mooner.neonjs.jit.opt.JsDialect
    }

    /** Value of the "length" property. */
    @JvmField var length = 0
    /** Triples (pc of a call or `new` instruction, source start, source end of its callee) sorted by pc. */
    var callSites: IntArray
        get() = calls.let { if (it is IntArray) it else PackedInts.Reader(it as ByteArray).ints(3).also { t -> calls = t } }
        set(v) { calls = if (v.isEmpty()) NO_CALLS else PackedInts.pack(v, 3) }
    @Volatile private var calls: Any = NO_CALLS
    @JvmField var source: Source? = null
    @JvmField var srcStart = 0
    @JvmField var srcEnd = 0
    /** Register holding the completion value for script/eval code, or -1. */
    @JvmField var completionReg = -1
    /** Mapped arguments: env slot of each parameter in the function scope env. */
    @JvmField var mappedSlots: IntArray? = null
    /**
     * Interpreter feedback for the JIT's inlining (dev.mooner.neonjs.jit.Inlining): at the pc of each CALL that called a
     * JS function, the code block called most. Created on the first such call; written without synchronization (a
     * heuristic only: the generated code checks its target at every call).
     */
    @JvmField var callFeedback: Array<CallFeedback?>? = null

    /** 0 until asked, 1: a call can tell whether it was given a second argument, 2: it cannot ([seesSecondArgument]). */
    private var secondArgument = 0

    /** Whether a call of this code can tell if it was given a second argument: it has a parameter for it, or its arguments as a whole. */
    fun seesSecondArgument(): Boolean {
        if (secondArgument == 0) secondArgument = if (readsSecondArgument()) 1 else 2
        return secondArgument == 1
    }

    private fun readsSecondArgument(): Boolean {
        if (formalCount > 1 || flags and HAS_EVAL != 0) return true
        var pc = 0
        while (pc < code.size) {
            val op = code[pc]
            if (op == Op.CREATE_ARGUMENTS || op == Op.CREATE_REST || op in Op.ARGS_LENGTH..Op.SPREAD_ARGS || op == Op.LOAD_ARG && code[pc + 1] > 0) return true
            pc += Op.length(code, pc)
        }
        return false
    }
    /** Whether a call in JS code was seen to call this block most (else builtins do, with their arguments boxed). */
    @JvmField var calledAtSites = false
    /**
     * Where the closures of this constructor were last seen to hold their `prototype`, and what objects of it start as
     * (Interpreter.constructorPrototype): closures of one block share their shape. One object, so that a reader sees a
     * shape with its slot.
     */
    @JvmField var instances: dev.mooner.neonjs.runtime.InstanceStart? = null
    /**
     * What instances get without running code (a vm.InstancePlan), where that is all their class's elements are and only
     * one closure of this constructor was seen to construct; else, once one did, [NO_PLAN].
     */
    @JvmField var instancePlan: Any? = null
    /** What this block's closures start with (a vm.ClosureSite), as the last of them did. */
    @JvmField var closureSite: Any? = null
    /** Value kinds the interpreter saw, with the optimizing tier on (adaptive mode); created on first use. */
    @JvmField var profile: ValueProfile? = null
    /**
     * Static call targets, for the JIT's inlining where there is no feedback (compiled mode): the pcs of CALLs whose
     * callee is a name that a function declaration, or a `var`/`let`/`const` declaration with a function or arrow,
     * binds, sorted, and the code blocks of those functions ([callHintTargets]). Written by the compiler once the
     * whole source is compiled. A hint only, as the feedback: the binding may be assigned something else, and the
     * generated code checks its target at every call.
     */
    @JvmField var callHintPcs: IntArray? = null
    @JvmField var callHintTargets: Array<CodeBlock>? = null

    /** The static call target of the CALL at [pc] ([callHintPcs]), or null. */
    fun callHint(pc: Int): CodeBlock? {
        val pcs = callHintPcs ?: return null
        val i = java.util.Arrays.binarySearch(pcs, pc)
        return if (i >= 0) callHintTargets!![i] else null
    }
    /**
     * The code blocks the [baseline] code inlines, by site: the generated code inlines site k's body when the function
     * called is a closure of exactly `inlineTargets[k]`. Set before the baseline is installed, never changed after.
     */
    @JvmField var inlineTargets: Array<CodeBlock?>? = null

    /** Where the optimizing tier's code of this block is in the calls it has inlined, by [InlinePlace.number]. Only grows. */
    @Volatile private var places = NO_PLACES

    /** The place in the body of [code], inlined at the call at [callPc] of [parent]'s body (null: this block's own). */
    @Synchronized
    fun placeOf(parent: InlinePlace?, callPc: Int, code: CodeBlock): InlinePlace {
        val all = places
        for (p in all) if (p!!.parent === parent && p.callPc == callPc && p.code === code) return p
        val made = InlinePlace(all.size, code, callPc, parent)
        places = all.copyOf(all.size + 1).also { it[all.size] = made }
        return made
    }

    /** The place that [Frame.inlined][dev.mooner.neonjs.vm.Frame.inlined] of a frame of this block, its optimized code's, tells. */
    fun place(inlined: Int): InlinePlace = places[InlinePlace.number(inlined)]!!
    /** Context flags for direct eval inside this function (CTX_*). */
    @JvmField var evalCtx = 0
    /** Private names visible to direct eval inside this function. */
    @JvmField var privateNames: Set<String>? = null
    /**
     * In sloppy code: the start offsets of instructions that are strict mode code nonetheless (all parts of a class,
     * e.g. its heritage and computed keys, are strict). Null when there are none. Such code blocks stay interpreted.
     */
    @JvmField var strictPcs: java.util.BitSet? = null

    /**
     * The LOAD_ENV and LOAD_ENV_TDZ of variables that nothing changes once they are initialized (a `const`, a class's name
     * in its body, a private name, a function's `this` captured), for the optimizing tier; null: none.
     */
    @JvmField var constantPcs: java.util.BitSet? = null

    /** Whether the instruction at [pc] of this sloppy code block is strict mode code (see [strictPcs]). */
    fun strictAt(pc: Int): Boolean {
        val s = strictPcs ?: return false
        return s.get(pc)
    }

    /**
     * Makes the inline cache of each access, which the constants have the key of until here. (Those made by a call before
     * stay: it may have ended half way, out of stack or memory.)
     */
    public override fun unpacked(rest: IntArray) {
        val k = constants
        for (s in rest) {
            val i = s ushr 2
            val v = k[i]
            k[i] = when (s and 3) {
                PROP_SITE -> v as? dev.mooner.neonjs.runtime.PropSite ?: dev.mooner.neonjs.runtime.PropSite(v!!)
                PRIVATE_SITE -> v ?: dev.mooner.neonjs.vm.PrivateSite()
                else -> v as? dev.mooner.neonjs.runtime.GlobalSite ?: dev.mooner.neonjs.runtime.GlobalSite(v as String)
            }
        }
    }

    val isGenerator get() = flags and GENERATOR != 0
    /** Whether calls give promises: code that awaits ([ASYNC]) and code that does not ([PROMISES]). */
    val isAsync get() = flags and (ASYNC or PROMISES) != 0
    /** Whether an activation may suspend. */
    val suspends get() = flags and (GENERATOR or ASYNC) != 0
    val isClassConstructor get() = flags and CLASS_CTOR != 0
    /**
     * For a derived class's default constructor: the code of the parent its constructions constructed (the interpreter
     * notes it, Interpreter.constructClosure: the class has no super() instruction to hold the feedback), and whether
     * they were of more than one. The optimizing tier builds such a class's `new` as its parent's.
     */
    @JvmField var superTarget: CodeBlock? = null
    @JvmField var superMixed = false

    val isDerived get() = flags and DERIVED != 0
    val isConstructor get() = flags and CONSTRUCTOR != 0

    companion object {
        private val NO_PLACES = arrayOfNulls<InlinePlace>(0)
        private val NO_CALLS = IntArray(0)

        /** The kinds of the constants [CodeUnit.pack] leaves as their keys, in two bits below their index. */
        const val PROP_SITE = 0
        const val PRIVATE_SITE = 1
        const val GLOBAL_SITE = 2

        /** [instancePlan] of a constructor whose instances' elements the optimizing tier does not define in place. */
        @JvmField val NO_PLAN = Any()

        const val STRICT = 1
        const val ARROW = 2
        const val GENERATOR = CodeUnit.GENERATOR
        const val ASYNC = CodeUnit.ASYNC
        const val CLASS_CTOR = 16
        const val DERIVED = 32
        const val METHOD = 64
        const val USES_THIS = 128
        const val DEFAULT_CTOR = 256
        const val CONSTRUCTOR = 512
        const val TOP_LEVEL = 1024
        const val HAS_EVAL = 2048
        const val NO_JIT = CodeUnit.NO_JIT
        /** A classic script's top-level code (eval code and module bodies are TOP_LEVEL without it). */
        const val SCRIPT = 8192
        /**
         * A class constructor whose class has no instance field, accessor, private method or decorator: its instances
         * have nothing to initialize but what the constructor's body does (Rt.initializeInstanceElements does nothing
         * for its closures), which the optimizing tier's inlined constructions rely on.
         */
        const val PLAIN_INSTANCES = 16384
        /** A builtin's steps as bytecode (jit.opt.HostedSite): its frames show nowhere, as a builtin has none. */
        const val HOSTED = 32768
        /**
         * An async function that awaits nothing and has no loop: its code is that of a function returning a promise of what
         * the body returns or throws (Op.PROMISE_OF), and it is called, compiled and inlined as any other.
         */
        const val PROMISES = 65536

        const val CTX_NEW_TARGET = 1
        const val CTX_SUPER_PROP = 2
        const val CTX_SUPER_CALL = 4
        const val CTX_FIELD_INIT = 8
    }

    /** Source position for a pc (offset in source), or -1. */
    fun positionAt(pc: Int): Int {
        // (pc, position) pairs in increasing pc: the last pair at or before [pc], by binary search
        val t = lineTable
        var lo = 0
        var hi = t.size / 2 - 1
        var best = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (t[mid * 2] <= pc) {
                best = t[mid * 2 + 1]
                lo = mid + 1
            } else hi = mid - 1
        }
        return best
    }

    fun sourceText(): String? {
        val s = source ?: return null
        if (srcEnd <= srcStart || srcEnd > s.text.length) return null
        return s.text.substring(srcStart, srcEnd)
    }

    fun disassemble(): String {
        val sb = StringBuilder()
        sb.append("function ").append(name).append(" regs=").append(numRegs).append(" stack=").append(maxStack).append('\n')
        var pc = 0
        while (pc < code.size) {
            val op = code[pc]
            sb.append(String.format("%5d  %-20s", pc, Op.names[op]))
            val len = Op.length(code, pc)
            for (i in 1 until len) sb.append(' ').append(code[pc + i])
            if (op == Op.PUSH_CONST || op == Op.GET_PROP || op == Op.PUT_PROP || op == Op.GET_SUPER_PROP || op == Op.LOAD_GLOBAL || op == Op.STORE_GLOBAL || op == Op.LOAD_NAME) {
                val c = constants[code[pc + 1]]
                sb.append("   ; ").append(if (c is CodeBlock) "<fn ${c.name}>" else c.toString().take(40))
            }
            sb.append('\n')
            pc += len
        }
        for (i in handlers.indices step 4) sb.append("handler [${handlers[i]}, ${handlers[i + 1]}) -> ${handlers[i + 2]} depth ${handlers[i + 3]}\n")
        return sb.toString()
    }
}

/**
 * The body of [code] as compiled code has it inlined in the body of another ([parent]; null: in the function compiled) at
 * the call at [callPc] there. The frame has [id] while the code is in it (Frame.inlined): what a stack trace needs to
 * know is known where the code is made, but for the closures.
 */
class InlinePlace(number: Int, @JvmField val code: CodeBlock, @JvmField val callPc: Int, @JvmField val parent: InlinePlace?) {
    /** How many inlined calls the code is in there. */
    @JvmField val depth: Int = (parent?.depth ?: 0) + 1
    @JvmField val id: Int = number shl SHIFT or depth

    companion object {
        /** The most calls inlined into one another: Frame has a field for the closure of each. */
        const val MOST = 6
        /** The bits of [id] that are the depth. */
        const val DEPTH = 7
        /** A baseline's (JvmCompiler), which inlines no call in another: the frame's pc is the call's, its closure tells the body. */
        const val BASELINE = 8
        private const val SHIFT = 4

        fun number(id: Int) = id ushr SHIFT
    }
}
