package dev.mooner.neonjs.jit.opt

/**
 * What the optimizing tier's passes know of an operation (docs/IR_NEUTRALITY.md, "OpInfo"): its effects as flags, and
 * how loop-invariant code motion may move it. A language's operations come from its [OpTable]; the passes ask these
 * questions of the table and list no operations of their own.
 *
 * The flags say what an operation may do. An exit (leaving for the interpreter where a speculation fails) is none of
 * them: it is the instruction's state ([Inst.state]), which every pass keeps.
 */
open class OpInfo(@JvmField val name: String, @JvmField val flags: Int, @JvmField val hoist: Int = HOIST_NEVER) {
    /** The flags of [i]: [flags], unless what the operation does depends on its operands. */
    open fun flagsOf(i: Inst): Int = flags

    /** How LICM may move [i] out of a loop: [hoist], unless that depends on its operands. */
    open fun hoistOf(i: Inst): Int = hoist

    /**
     * For a load moved as [HOIST_SLOT_LOAD] and a store with [WRITES_SLOT]: the location it reads or writes, a token
     * (the shape it is guarded by) and a slot. A loop's store to a location keeps the loads of that location in it.
     */
    open fun location(i: Inst, g: Graph): Pair<Any?, Int>? = null

    /** For a store with [WRITES_SLOT]: the locations it may write, one of them. */
    open fun locations(i: Inst, g: Graph): List<Pair<Any?, Int>> = listOf(location(i, g)!!)

    /**
     * For an allocation whose object's fields are its inputs, in order, and nothing else until written (an object
     * literal): their keys; null for every other instruction. Scalar replacement does not make such an object where
     * it is only read.
     */
    open fun fields(i: Inst, g: Graph): Array<Any>? = null

    /** For a read of a field of the object that is [i]'s first input: the field's key; null for anything else. */
    open fun readsField(i: Inst, g: Graph): Any? = null

    /** For a load moved as [HOIST_OBJECT_LOAD]: whether a store to location [at] (of [locations]) leaves what it reads. */
    open fun outlives(at: Pair<Any?, Int>): Boolean = false

    /** For a load moved as [HOIST_ELEMENT]: whether [store] (one that [WRITES_ELEMENT]) leaves what [load] reads. */
    open fun keeps(load: Inst, store: Inst): Boolean = false

    /** [i] was moved out of a loop. */
    open fun moved(i: Inst) {}

    override fun toString() = name

    companion object {
        /**
         * The result is all it computes: unused, it may be removed. Not where it has an exit: what the interpreter would
         * do there instead (a getter's call, an error) is not nothing. But for [SPECULATES].
         */
        const val REMOVABLE = 1
        /**
         * Its exit only tests what the value is said to be from there on, for those that take it: where nothing does, nothing
         * is lost with it (an unused operation that did takes it for granted: GraphBuilder.removeDeadCode).
         */
        const val SPECULATES = 65536
        /**
         * With every input a number (the kind system's), the operation computes its result and nothing else: as
         * [REMOVABLE], and none of the effects below. Its other flags say what it may do otherwise.
         */
        const val NUMERIC_PURE = 2
        /** It takes every operand as an Object, whatever its kind: a number checked only for it would be boxed again. */
        const val OBJECT_OPERANDS = 4
        /** It may run code of the program (a call, a getter, a conversion calling a method). */
        const val RUNS_CODE = 8
        /** It may throw. */
        const val THROWS = 16
        /** It may write anything in the heap but environments, objects' shapes included. */
        const val WRITES_HEAP = 32
        /** It writes one slot of an object of a known layout, given by [location]. */
        const val WRITES_SLOT = 64
        /** It writes a variable of an environment. */
        const val WRITES_ENV = 128
        /**
         * A check whose result is its input as an unboxed kind (a number check): worth it only where something takes the
         * value unboxed (GraphBuilder drops it where every use takes Objects).
         */
        const val UNBOXES = 1024
        /** It makes an object. */
        const val ALLOCATES = 256
        /**
         * LICM moves no load out of a loop that runs it, as if it wrote anything: what it does was not looked at closely
         * enough to say (no more than that; it may be cleared once it has been).
         */
        const val LICM_BARRIER = 512

        /**
         * With [WRITES_SLOT]: the location is a container that stays the same, and only what it holds changes. A load of
         * the container ([HOIST_CONTAINER]) is not a load of what it holds.
         */
        const val IN_PLACE = 2048

        /** It gives the activation another environment (a scope entered or left). */
        const val CHANGES_ENV = 4096

        /** What it writes ([WRITES_HEAP], [WRITES_SLOT]) is its first input's alone. */
        const val WRITES_FIRST = 8192

        /** Its result is an object it made, which nothing else holds yet. */
        const val MAKES_NEW = 16384

        /** It writes an array: its elements, how many there are, what holds them; no shape or slot of any object. */
        const val WRITES_ARRAY = 32768

        /** It writes an element of an array, one that is there (or of what a typed array views), and no more: [keeps]. */
        const val WRITES_ELEMENT = 131072

        /** What an operation of no table may do: anything. */
        const val ANYTHING = RUNS_CODE or THROWS or WRITES_HEAP

        /** LICM moves it: never; always (its inputs invariant); with numbers for inputs (a builtin; arithmetic). */
        const val HOIST_NEVER = 0
        const val HOIST_ALWAYS = 1
        const val HOIST_NUMERIC = 2
        const val HOIST_NUMERIC_ARITH = 3
        /** A load: out of a loop that writes nothing ([OpTable.clean]). */
        const val HOIST_LOAD = 4
        /** A load of a [location]: out of a loop that writes nothing but other locations. */
        const val HOIST_SLOT_LOAD = 5
        /** A load of a variable of an environment (the activation's, or its input): out of a loop that writes no environment. */
        const val HOIST_ENV_LOAD = 6
        /** A load of a constant of the activation's environment ([Inst.b]): out of a loop that keeps that environment. */
        const val HOIST_ENV_CONSTANT = 9
        /** A load of the container at a [location]: out of a loop whose writes there are all [IN_PLACE]. */
        const val HOIST_CONTAINER = 7
        /** A load of objects no location names: out of a loop that writes no object at all, or only what it [outlives]. */
        const val HOIST_OBJECT_LOAD = 8
        /** A load of an array's length or of what holds its elements: as [HOIST_LOAD], and out of a loop that writes no array. */
        const val HOIST_ARRAY_LOAD = 10
        /** Not moved out of a loop that may not get to it. */
        const val EARLY_NEVER = 0
        /** It checks all it takes for granted, and leaves where that is not so. */
        const val EARLY_CHECK = 1
        /** What it takes for granted its inputs are, wherever they came from. */
        const val EARLY_VALUE = 2
        /** It takes for granted that its first input is the function a CHECK_CLOSURE asks for: with that check. */
        const val EARLY_CLOSURE = 3
        /** It reads what is there once the program got to it: out of a loop that writes nothing it reads. */
        const val EARLY_QUIET = 4

        /** A load of an element: as [HOIST_ARRAY_LOAD], and out of a loop whose writes of elements all leave it ([keeps]). */
        const val HOIST_ELEMENT = 11
    }
}

/**
 * The operations of a language's IR: those of its bytecode and those its builder makes.
 * (Part of the core's interface for languages: public for NeonJS's language modules, not a stable API.)
 */
interface OpTable {
    fun info(op: Int): OpInfo

    /** How LICM may move [i] out of a loop that does not run it each time round ([OpInfo.EARLY_NEVER] and the others). */
    fun earlyOf(i: Inst): Int = OpInfo.EARLY_NEVER

    /**
     * What a check moved so asks of its first input: a kind of question and the answer that passes. A loop with two answers to
     * one question looks at values of both sorts there (a `typeof` before each, say): neither is asked before it.
     */
    fun asks(i: Inst, g: Graph): Pair<Any, Any?>? = null

    /** Whether two instructions' results, each past its own checks, are one value: a phi of them is any of them. */
    fun alike(a: Inst, b: Inst): Boolean = false

    /** Whether every input of [i] is a number. */
    fun numeric(i: Inst, kinds: Kinds): Boolean = i.inputs.all { kinds.system.isNumeric(kinds.of(it)) }

    private fun flags(i: Inst, kinds: Kinds): Int {
        val info = info(i.op)
        val f = info.flagsOf(i)
        return if (f and OpInfo.NUMERIC_PURE != 0 && numeric(i, kinds)) OpInfo.REMOVABLE else f
    }

    /** Whether [i] only computes its result: unused, it may go. */
    fun removable(i: Inst, kinds: Kinds): Boolean = flags(i, kinds) and OpInfo.REMOVABLE != 0 &&
        (i.state == null || info(i.op).flagsOf(i) and (OpInfo.SPECULATES or OpInfo.NUMERIC_PURE) != 0)

    /** Whether [i] is a check of what its input is, for those that take its result ([OpInfo.SPECULATES]). */
    fun speculates(i: Inst): Boolean = info(i.op).flagsOf(i) and OpInfo.SPECULATES != 0

    /** Whether [i] neither runs code nor throws (an exit is not a throw). */
    fun quiet(i: Inst, kinds: Kinds): Boolean = flags(i, kinds) and (OpInfo.RUNS_CODE or OpInfo.THROWS) == 0

    /** Whether [i] neither runs code nor writes anything but a slot of a known layout or an environment variable. */
    fun clean(i: Inst, kinds: Kinds): Boolean =
        flags(i, kinds) and (OpInfo.RUNS_CODE or OpInfo.WRITES_HEAP or OpInfo.LICM_BARRIER) == 0

    /** Whether [i] neither runs code nor writes an object (its shape or its slots). */
    fun keepsObjects(i: Inst, kinds: Kinds): Boolean =
        flags(i, kinds) and (OpInfo.RUNS_CODE or OpInfo.WRITES_HEAP or OpInfo.WRITES_SLOT) == 0

    /** Whether [i] may write what a [OpInfo.HOIST_ARRAY_LOAD] reads. */
    fun writesArray(i: Inst, kinds: Kinds): Boolean = !clean(i, kinds) || flags(i, kinds) and OpInfo.WRITES_ARRAY != 0

    /** Whether [i] may run code of the program. */
    fun runsCode(i: Inst, kinds: Kinds): Boolean = flags(i, kinds) and OpInfo.RUNS_CODE != 0

    /** The operands of [i] as the IR's printed form shows them (after its name), "" for none. */
    fun operandText(i: Inst): String = ""

    /** Whether [i] takes its operands as Objects whatever their kinds. */
    fun objectOperands(i: Inst): Boolean = info(i.op).flagsOf(i) and OpInfo.OBJECT_OPERANDS != 0
}
