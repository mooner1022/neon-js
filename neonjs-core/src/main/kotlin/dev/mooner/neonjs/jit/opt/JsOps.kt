package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.builtins.Direct
import dev.mooner.neonjs.compiler.ElemForm
import dev.mooner.neonjs.compiler.Op
import dev.mooner.neonjs.runtime.ObjectLiteralSite
import dev.mooner.neonjs.runtime.PropSite
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.ALLOCATES
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.ANYTHING
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.HOIST_ALWAYS
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.HOIST_CONTAINER
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.HOIST_ELEMENT
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.CHANGES_ENV
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.HOIST_ENV_CONSTANT
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.HOIST_ENV_LOAD
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.HOIST_ARRAY_LOAD
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.HOIST_LOAD
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.HOIST_NEVER
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.HOIST_NUMERIC
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.HOIST_NUMERIC_ARITH
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.HOIST_OBJECT_LOAD
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.HOIST_SLOT_LOAD
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.IN_PLACE
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.LICM_BARRIER
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.MAKES_NEW
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.NUMERIC_PURE
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.OBJECT_OPERANDS
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.REMOVABLE
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.SPECULATES
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.RUNS_CODE
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.THROWS
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.UNBOXES
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.WRITES_ELEMENT
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.WRITES_ENV
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.WRITES_FIRST
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.WRITES_HEAP
import dev.mooner.neonjs.jit.opt.OpInfo.Companion.WRITES_SLOT

/**
 * The JavaScript bytecode's operations ([Op]) and those the optimizing tier's builder makes for it ([Ir]), as the
 * passes see them. An operation not listed may do anything ([OpInfo.ANYTHING]).
 */
internal object JsOps : OpTable {
    /** The bytecode's, the core's (from 1000) and JsIr's (from 2000). */
    private val ops = arrayOfNulls<OpInfo>(Op.COUNT)
    private val coreOps = arrayOfNulls<OpInfo>(1000)
    private val jsOps = arrayOfNulls<OpInfo>(1000)

    override fun info(op: Int): OpInfo {
        val (table, k) = when {
            op >= 2000 -> jsOps to op - 2000
            op >= 1000 -> coreOps to op - 1000
            else -> ops to op
        }
        return table[k] ?: OpInfo(JsIr.name(op), ANYTHING).also { table[k] = it }
    }

    /** (of a string and an index, the index only: they compute too; `s[i]` exits for any other index, or reads prototypes past the end) */
    override fun numeric(i: Inst, kinds: Kinds): Boolean =
        if (i.op == JsIr.CHAR_CODE || i.op == JsIr.CHAR_AT) i.a != JsIr.CHAR_OPEN && JsIr.isString(i.inputs[0]) &&
            (i.a == 1 || kinds.system.isNumeric(kinds.of(i.inputs[1])))
        else super.numeric(i, kinds)

    override fun earlyOf(i: Inst): Int = when (i.op) {
        JsIr.LOAD_SLOT, JsIr.LOAD_SLOTS, JsIr.SLOT_CELL, JsIr.STRING_SLOT, JsIr.CHECK_CHAIN, JsIr.CHECK_ABSENT, JsIr.CTOR_PROTO, JsIr.CHECK_IS,
        JsIr.CHECK_NUMBER, JsIr.CHECK_INT32, JsIr.CHECK_STRING, Ir.CHECK_CLOSURE, JsIr.CHECK_INTRINSIC, JsIr.CHECK_EPOCH,
        JsIr.GLOBAL_BINDING, JsIr.ELEM_OBJ, JsIr.ELEM_LOAD, JsIr.CHECK_CLASS -> OpInfo.EARLY_CHECK
        // (its input an array as ELEM_OBJ or CHECK_CLASS gives it: wherever that is made, it is one)
        JsIr.APPENDABLE -> OpInfo.EARLY_CHECK
        JsIr.LENGTH -> if (JsIr.isString(i.inputs[0])) OpInfo.EARLY_VALUE else OpInfo.EARLY_CHECK
        // (as values: what makes them says what they are)
        JsIr.CELL_LOAD, JsIr.ELEM_DATA, JsIr.ELEM_LEN, JsIr.ELEM_OFF, JsIr.DENSE_LEN, JsIr.ELEM_NUMS, JsIr.TYPED_LENGTH, JsIr.ENV_PARENT, JsIr.ACCESSOR,
        JsIr.GLOBAL_OBJECT, JsIr.DATA, Op.LOAD_THIS, Op.LOAD_FUNCTION, Op.ADD, Op.SUB, Op.MUL, Op.DIV, Op.NEG, Op.BAND, Op.BOR, Op.BXOR, Op.SHL, Op.SAR,
        Op.SHR, Op.BNOT, Op.TO_NUMERIC, Op.TO_NUMBER -> OpInfo.EARLY_VALUE
        JsIr.CLOSURE_ENV, JsIr.CLOSURE_HOME, JsIr.INLINE_THIS -> OpInfo.EARLY_CLOSURE
        // (a variable not asked whether it is initialized may be so by the time the program is there)
        JsIr.ENV_LOAD -> if (i.c and JsIr.ENV_CHECKED != 0) OpInfo.EARLY_CHECK else OpInfo.EARLY_QUIET
        JsIr.LOAD_GLOBAL_LEX -> if (i.state != null) OpInfo.EARLY_CHECK else OpInfo.EARLY_QUIET
        else -> OpInfo.EARLY_NEVER
    }

    /** (the shapes a prototype's objects start from are its alone) */
    override fun alike(a: Inst, b: Inst): Boolean = rootsOf(a).let { it >= 0 && it == rootsOf(b) }

    private fun rootsOf(i: Inst) = if (i.op == JsIr.CTOR_PROTO) i.c else if (i.op == JsIr.OBJECT_PROTO) i.a else -1

    override fun asks(i: Inst, g: Graph): Pair<Any, Any?>? = when (i.op) {
        JsIr.LOAD_SLOT, JsIr.STORE_SLOT, JsIr.SLOT_CELL, JsIr.CHECK_SHAPE, JsIr.CHECK_ABSENT, JsIr.CTOR_PROTO, JsIr.ADD_SLOT -> "what" to g.data[i.a]
        JsIr.LOAD_SLOTS, JsIr.STORE_SLOTS -> "what" to (g.data[i.a] as JsIr.SlotCases).shapes.map { g.data[it] }
        JsIr.CHECK_NUMBER, JsIr.CHECK_INT32 -> "what" to "number"
        JsIr.CHECK_STRING -> "what" to "string"
        Ir.CHECK_CLOSURE -> "function" to g.data[i.a]
        JsIr.CHECK_INTRINSIC -> "function" to i.a
        JsIr.CHECK_CLASS -> "class" to i.a
        JsIr.CHECK_IS -> "which" to g.data[i.a]
        JsIr.ELEM_OBJ -> "elements" to ElemForm.isArray(i.a)
        else -> null
    }

    override fun operandText(i: Inst): String = when {
        i.op < Op.COUNT && Op.operands[i.op] > 0 -> " ${i.a}" + (if (Op.operands[i.op] > 1) " ${i.b}" else "")
        i.op == JsIr.PARAM || i.op == JsIr.CHECK_TDZ || i.op == JsIr.HOST_CALL || i.op == JsIr.HOST_GET || i.op == JsIr.PREDICATE || i.op == JsIr.CHAR_AT || i.op == JsIr.BUILTIN || i.op == JsIr.HELD_NUMBER || i.op == JsIr.NUMBER_STRING || i.op == JsIr.ARRAY_ITEM || i.op == JsIr.ARRAY_REST || i.op == JsIr.HELD_ITERATOR || i.op == JsIr.ACCESSOR -> " ${i.a}"
        i.op == JsIr.LOAD_SLOTS || i.op == JsIr.STORE_SLOTS -> " ${i.a}" + (if (i.b == 1) " or any" else "")
        i.op == JsIr.NEW_ENV -> " ${i.a}"
        i.op == JsIr.ENV_LOAD -> " ${i.a} ${i.b}" + (if (i.c and JsIr.ENV_CONSTANT != 0) " constant" else "")
        i.op == JsIr.DIRECT -> " ${Direct.entries[i.a]}"
        i.op == JsIr.ONE_OF -> if (i.a == 0) "" else " index"
        i.op == JsIr.BIG_OP || i.op == JsIr.BIG_COMPARE || i.op == JsIr.HELD_BIG ->
            " " + (if (i.a >= 0) info(i.a).name else arrayOf("copy", "unsigned", "signed")[-1 - i.a]) + (if (i.c != 0) " ${i.c}" else "")
        i.op == Op.ADD && i.c == JsIr.APPENDS -> " in place"
        i.op == JsIr.TYPEOF_IS -> " ${i.a} ${i.b}"
        i.op in JsIr.ELEM_OBJ..JsIr.ELEM_KEY -> " ${i.a}" + if (i.b != 0) ".${i.b}" else ""
        else -> ""
    }

    private fun def(op: Int, flags: Int, hoist: Int = HOIST_NEVER) = def(op, OpInfo(JsIr.name(op), flags, hoist))

    private fun def(op: Int, info: OpInfo) {
        when {
            op >= 2000 -> jsOps[op - 2000] = info
            op >= 1000 -> coreOps[op - 1000] = info
            else -> ops[op] = info
        }
    }

    /**
     * Whether [store] (WRITES_ELEMENT: an ELEM_STORE, or a DataView's, say) leaves an element read of [form] before as it is;
     * [isObject]: it is known to be an object, and to have been one when it was read.
     *
     * An array's elements are boxed or not, never both ([JsIr.ELEM_OBJ]): a store to boxes is none to numbers read unboxed, for
     * only what is no store puts these in boxes. The other way they may be unboxed in between (ELEM_DATA): those of an array
     * that holds numbers alone, not one with an object among them.
     */
    fun keepsElement(form: Int, store: Inst, isObject: Boolean): Boolean {
        val into = if (store.op == JsIr.ELEM_STORE) store.a else 0
        if (!ElemForm.isArray(into) || !ElemForm.isArray(form)) return ElemForm.isArray(into) != ElemForm.isArray(form)
        return when (form) {
            ElemForm.NUMS -> into == ElemForm.ARRAY
            ElemForm.ARRAY -> into == ElemForm.NUMS && isObject
            else -> false
        }
    }

    /** A slot of an object of the shape the graph's data holds at [Inst.a] ([JsIr.LOAD_SLOT]: the holder's, past a chain at [Inst.c]). */
    private open class SlotOp(op: Int, flags: Int, hoist: Int) : OpInfo(JsIr.name(op), flags, hoist) {
        override fun location(i: Inst, g: Graph): Pair<Any?, Int> =
            (if (i.op == JsIr.LOAD_SLOT && i.c >= 0) (g.data[i.c] as Array<*>).last() else g.data[i.a]) to i.b
    }

    init {
        // arithmetic, comparisons and conversions: numbers only compute (no valueOf, no BigInt mixing); arithmetic
        // moves out of loops, comparisons and steps do not (they stay with their branch)
        val moved = intArrayOf(Op.ADD, Op.SUB, Op.MUL, Op.DIV, Op.MOD, Op.EXP, Op.BAND, Op.BOR, Op.BXOR, Op.SHL, Op.SAR,
            Op.SHR, Op.NEG, Op.BNOT, Op.TO_NUMERIC, Op.TO_NUMBER)
        for (op in moved) def(op, ANYTHING or NUMERIC_PURE, HOIST_NUMERIC_ARITH)
        for (op in intArrayOf(Op.LT, Op.GT, Op.LE, Op.GE, Op.EQ, Op.NE, Op.INC, Op.DEC)) def(op, ANYTHING or NUMERIC_PURE)
        def(JsIr.MATH, ANYTHING or NUMERIC_PURE, HOIST_NUMERIC)
        // a string of strings and numbers (too long a one throws)
        def(Op.TO_PART, ANYTHING or NUMERIC_PURE)
        def(Op.CONCAT, THROWS or ALLOCATES)
        // Object.is only computes; Array.isArray throws for a revoked proxy
        def(JsIr.PREDICATE, object : OpInfo(JsIr.name(JsIr.PREDICATE), REMOVABLE) {
            override fun flagsOf(i: Inst) = if (i.a == dev.mooner.neonjs.runtime.MathIntrinsic.IS_ARRAY) THROWS else flags
        })

        def(JsIr.ARRAY_PROTO, REMOVABLE, HOIST_LOAD)
        def(JsIr.ONE_OF, REMOVABLE or OBJECT_OPERANDS)
        for (op in intArrayOf(Op.SEQ, Op.SNE, Op.NOT, Op.TYPEOF, JsIr.TYPEOF_IS)) def(op, REMOVABLE)
        // `this`, the function and new.target are the activation's for good (but the `this` of a derived constructor's frame,
        // a == 1: set by super())
        def(Op.LOAD_THIS, object : OpInfo(JsIr.name(Op.LOAD_THIS), REMOVABLE, HOIST_ALWAYS) {
            override fun flagsOf(i: Inst) = if (i.a == 0) flags else ANYTHING
            override fun hoistOf(i: Inst) = if (i.a == 0) hoist else HOIST_NEVER
        })
        for (op in intArrayOf(Op.LOAD_FUNCTION, Op.LOAD_NEW_TARGET)) def(op, REMOVABLE, HOIST_ALWAYS)
        def(JsIr.ENV_LOAD, object : OpInfo(JsIr.name(JsIr.ENV_LOAD), REMOVABLE) {
            // (a variable not initialized is an error, read for nothing or not)
            override fun flagsOf(i: Inst) = if (i.c and JsIr.ENV_CHECKED != 0) 0 else flags
            override fun hoistOf(i: Inst) = when {
                i.c and JsIr.ENV_CONSTANT == 0 -> HOIST_ENV_LOAD
                i.inputs.isEmpty() -> HOIST_ENV_CONSTANT
                else -> HOIST_ALWAYS
            }
        })
        // (scopes: an environment made, none written)
        def(Op.GET_ENV, REMOVABLE)
        for (op in intArrayOf(Op.PUSH_SCOPE, Op.POP_SCOPE, Op.COPY_SCOPE, Op.SET_ENV, Op.PUSH_WITH)) def(op, ALLOCATES or THROWS or LICM_BARRIER or CHANGES_ENV)
        // (as values: the activation's at its start for good, the one around another too)
        def(JsIr.FRAME_ENV, REMOVABLE)
        def(JsIr.ENV_PARENT, REMOVABLE, HOIST_ALWAYS)
        for (op in intArrayOf(JsIr.NEW_ENV, JsIr.COPY_ENV)) def(op, REMOVABLE or ALLOCATES)
        for (op in intArrayOf(JsIr.HELD_ENV, JsIr.HELD_CLOSURE)) def(op, REMOVABLE or OBJECT_OPERANDS)
        def(JsIr.STAND_IN, REMOVABLE, HOIST_ALWAYS)
        // a function made: a new object, over the environment
        def(Op.MAKE_CLOSURE, REMOVABLE or ALLOCATES or OBJECT_OPERANDS)
        // (made once, at the first time, and the same from then on: no change a script could see)
        def(Op.TEMPLATE_OBJECT, REMOVABLE, HOIST_ALWAYS)
        def(Op.CREATE_REST, ALLOCATES or THROWS or LICM_BARRIER)
        def(Op.REQUIRE_COERCIBLE, THROWS)
        // (of a primitive only a new object; an object may have a `then` to read, and a rejection is told to the host)
        def(Op.PROMISE_OF, object : OpInfo(JsIr.name(Op.PROMISE_OF), ANYTHING) {
            override fun flagsOf(i: Inst) = if (i.a == 0 && KnownValues.primitive(i.inputs[0], 4)) REMOVABLE or ALLOCATES else flags
        })
        def(Op.HAS_PRIVATE, THROWS)
        def(Op.CHECK_ENV_TDZ, THROWS)
        // a TDZ check throws
        def(Op.LOAD_ENV_TDZ, THROWS)
        def(JsIr.CHECK_TDZ, THROWS or LICM_BARRIER)
        def(Op.STORE_ENV, WRITES_ENV or OBJECT_OPERANDS)

        // objects made: an object literal's map is made with its layout; the rest are not looked at by LICM yet
        // (its keys are static and distinct, its properties writable data ones: a read of one is its value until written)
        def(Op.NEW_OBJECT_LITERAL, object : OpInfo(JsIr.name(Op.NEW_OBJECT_LITERAL), ALLOCATES or THROWS or OBJECT_OPERANDS) {
            override fun fields(i: Inst, g: Graph): Array<Any>? =
                (ScalarReplacement.codeOf(g, i).constants[i.a] as? ObjectLiteralSite)?.keys
        })
        def(Op.NEW_OBJECT, ALLOCATES or THROWS or LICM_BARRIER)
        def(Op.NEW_ARRAY, REMOVABLE or ALLOCATES)
        def(Op.NEW_ARRAY_OF, ALLOCATES or THROWS or LICM_BARRIER)
        def(Op.HOSTED_COPY, ALLOCATES or THROWS or LICM_BARRIER)
        // (entering a builtin's bytecode: reads the array and the builtin, no code runs)
        def(JsIr.HOSTED_ENTER, 0)
        def(Op.ARRAY_PUSH, ALLOCATES or THROWS or LICM_BARRIER or OBJECT_OPERANDS)
        def(Op.ARRAY_HOLE, ALLOCATES or THROWS or LICM_BARRIER)
        // (array patterns: what iteration is is read of objects' shapes, which code that runs may change)
        def(JsIr.ARRAY_LITERAL, REMOVABLE or ALLOCATES or OBJECT_OPERANDS)
        for (op in intArrayOf(JsIr.PLAIN_ITERATION, JsIr.PLAIN_ITERABLE)) def(op, object : OpInfo(JsIr.name(op), 0, HOIST_OBJECT_LOAD) {
            override fun outlives(at: Pair<Any?, Int>) = !JsIr.iterationSlot(at.first, at.second)
        })
        def(JsIr.ARRAY_ITEM, 0)
        def(JsIr.ARRAY_STEP, 0)
        def(JsIr.ARRAY_END, 0)
        def(JsIr.NEXT_INDEX, REMOVABLE)
        def(JsIr.ARRAY_OF, 0)
        def(JsIr.CHECK_FUNCTION, THROWS)
        def(JsIr.CHECK_BOUND, REMOVABLE or SPECULATES, HOIST_ALWAYS)
        def(JsIr.BOUND_PART, REMOVABLE, HOIST_ALWAYS)
        def(JsIr.ARGS_ARRAY, REMOVABLE or SPECULATES, HOIST_ALWAYS)
        def(JsIr.ARGS_COUNT, REMOVABLE, HOIST_ALWAYS)
        def(JsIr.ARGS_ITEM, REMOVABLE)
        def(JsIr.CHECK_ARGS, 0, HOIST_ALWAYS)
        def(JsIr.ARRAY_REST, ALLOCATES)
        for (op in intArrayOf(JsIr.HELD_ITERATOR, JsIr.HELD_ENTRY)) def(op, REMOVABLE)
        def(JsIr.CLOSE_STRING, 0)
        for (op in intArrayOf(JsIr.CHECK_IS, JsIr.CHECK_WAY)) def(op, 0, HOIST_ALWAYS)
        def(JsIr.CHECK_CLASS, REMOVABLE, HOIST_ALWAYS)
        def(JsIr.PRIVATE_METHOD, REMOVABLE, HOIST_ALWAYS)
        // `this` of a construction compiled inlined: a class constructor's fields are defined by code
        def(JsIr.NEW_THIS, object : OpInfo(JsIr.name(JsIr.NEW_THIS), ALLOCATES or OBJECT_OPERANDS) {
            override fun flagsOf(i: Inst) = if (i.a == 0) flags else flags or ANYTHING
        })
        def(JsIr.CONSTRUCT_RESULT, REMOVABLE or OBJECT_OPERANDS)
        // (what they read changes where code runs, no property of a known shape being a `prototype`: JsIr.lazySlot)
        def(JsIr.CTOR_PROTO, REMOVABLE or SPECULATES, HOIST_LOAD)
        def(JsIr.CHECK_PLAN, 0, HOIST_LOAD)
        def(JsIr.CHECK_SHAPE, 0)
        def(JsIr.CHECK_CHAIN, 0, HOIST_LOAD)
        def(JsIr.CHECK_ABSENT, 0, HOIST_LOAD)
        def(JsIr.OBJECT_PROTO, REMOVABLE, HOIST_LOAD)
        def(JsIr.NEW_INSTANCE, ALLOCATES or MAKES_NEW or REMOVABLE or OBJECT_OPERANDS)
        def(JsIr.DATA, REMOVABLE, HOIST_ALWAYS)
        def(JsIr.REGEXP_PROTO, REMOVABLE, HOIST_ALWAYS)
        def(JsIr.HELD_REGEXP, REMOVABLE)
        def(JsIr.HELD_OBJECT, REMOVABLE or OBJECT_OPERANDS)
        // (an object's prototype changes only where code runs)
        def(JsIr.INSTANCE_OF, REMOVABLE, HOIST_LOAD)
        // (the function's own prototype, read for its super(): a field of a closure)
        def(Op.GET_PROTO_OF, REMOVABLE, HOIST_LOAD)
        // (a method's home object, the function's for good; its prototype, the base of `super.name`)
        def(Op.LOAD_HOME, REMOVABLE, HOIST_ALWAYS)
        def(Op.GET_SUPER_BASE, REMOVABLE, HOIST_LOAD)
        // (a derived constructor's return: the object, or a record of what was wrong with it)
        def(Op.DERIVED_RETURN, REMOVABLE or OBJECT_OPERANDS)
        def(JsIr.CHECK_UNINIT, THROWS or OBJECT_OPERANDS)
        def(JsIr.DERIVED_RESULT, THROWS or OBJECT_OPERANDS)

        // the builder's own: parameters, exception handlers' registers, guards, inlined calls
        def(JsIr.PARAM, LICM_BARRIER)
        // (what was thrown becomes a value: at most an error is made, or given its trace, which is no property. What the code
        // that threw did is that code's, which is in the loop the handler is in: Licm.body)
        def(Ir.CATCH_VALUE, 0)
        def(Ir.LOAD_HOME, 0)
        def(Ir.SET_HOME, 0)
        def(Ir.STRESS_EXIT, 0)
        def(Ir.LEAVE, 0)
        for (op in intArrayOf(JsIr.CHECK_NUMBER, JsIr.CHECK_INT32)) def(op, REMOVABLE or SPECULATES or UNBOXES, HOIST_ALWAYS)
        for (op in intArrayOf(JsIr.CLOSURE_ENV, JsIr.ITER_FUNCTION, JsIr.ITER_OBJECT)) def(op, REMOVABLE, HOIST_ALWAYS)
        def(JsIr.CLOSURE_HOME, REMOVABLE, HOIST_ALWAYS)
        for (op in intArrayOf(Ir.CHECK_CLOSURE, Ir.IS_CLOSURE, JsIr.CHECK_INTRINSIC)) def(op, 0, HOIST_ALWAYS)
        // (`this` bound without allocating, a == 1, moves with its call's guard)
        def(JsIr.INLINE_THIS, object : OpInfo(JsIr.name(JsIr.INLINE_THIS), 0) {
            override fun hoistOf(i: Inst) = if (i.a == 1) HOIST_ALWAYS else HOIST_NEVER
        })
        def(Ir.INLINE_ENTER, 0)
        def(Ir.INLINE_EXIT, 0)

        // loads and stores through what the caches saw
        def(JsIr.LOAD_SLOT, object : SlotOp(JsIr.LOAD_SLOT, REMOVABLE, HOIST_SLOT_LOAD) {
            // an own property's, made from the GET_PROP at its pc (a GET_ELEM's names its key nowhere)
            override fun readsField(i: Inst, g: Graph): Any? {
                if (i.c >= 0) return null
                val code = ScalarReplacement.codeOf(g, i)
                if (code.code[i.pc] == Op.GET_ELEM) return null
                return (code.constants[code.code[i.pc + 1]] as? PropSite)?.key
            }
        })
        def(JsIr.LOAD_SLOTS, object : OpInfo(JsIr.name(JsIr.LOAD_SLOTS), REMOVABLE, HOIST_OBJECT_LOAD) {
            override fun flagsOf(i: Inst) = if (i.b == 1) ANYTHING else flags
            override fun hoistOf(i: Inst) = if (i.b == 1) HOIST_NEVER else hoist
            override fun readsField(i: Inst, g: Graph): Any? =
                (ScalarReplacement.codeOf(g, i).constants[(g.data[i.a] as JsIr.SlotCases).site] as? PropSite)?.key
        })
        def(JsIr.STORE_SLOTS, object : OpInfo(JsIr.name(JsIr.STORE_SLOTS), WRITES_SLOT or WRITES_FIRST or OBJECT_OPERANDS, HOIST_NEVER) {
            override fun flagsOf(i: Inst) = if (i.b == 1) ANYTHING or OBJECT_OPERANDS else flags
            override fun locations(i: Inst, g: Graph) = (g.data[i.a] as JsIr.SlotCases).let { c -> c.shapes.indices.map { g.data[c.shapes[it]] to c.slots[it] } }
        })
        def(JsIr.STORE_SLOT, object : SlotOp(JsIr.STORE_SLOT, WRITES_SLOT or WRITES_FIRST or OBJECT_OPERANDS, HOIST_NEVER) {
            override fun flagsOf(i: Inst) = if (i.known and KnownShapes.NUMBER != 0) flags or IN_PLACE else flags
        })
        def(JsIr.SLOT_CELL, SlotOp(JsIr.SLOT_CELL, REMOVABLE, HOIST_CONTAINER))
        def(JsIr.CELL_LOAD, SlotOp(JsIr.CELL_LOAD, REMOVABLE, HOIST_SLOT_LOAD))
        def(JsIr.CELL_STORE, SlotOp(JsIr.CELL_STORE, WRITES_SLOT or IN_PLACE, HOIST_NEVER))
        // (the object's shape moves on)
        def(JsIr.ADD_SLOT, WRITES_HEAP or WRITES_FIRST or OBJECT_OPERANDS)
        def(JsIr.ADD_SLOTS, WRITES_HEAP or WRITES_FIRST or OBJECT_OPERANDS)
        def(JsIr.ACCESSOR, REMOVABLE, HOIST_LOAD)
        // (a global environment's bindings are never replaced, nor is its object)
        def(JsIr.GLOBAL_BINDING, REMOVABLE or SPECULATES, HOIST_ALWAYS)
        def(JsIr.GLOBAL_OBJECT, REMOVABLE, HOIST_ALWAYS)
        def(JsIr.CHECK_EPOCH, 0, HOIST_LOAD)
        def(JsIr.STORE_GLOBAL_LEX, SlotOp(JsIr.STORE_GLOBAL_LEX, WRITES_SLOT, HOIST_NEVER))
        def(JsIr.LOAD_GLOBAL_LEX, object : SlotOp(JsIr.LOAD_GLOBAL_LEX, REMOVABLE, HOIST_SLOT_LOAD) {
            // (c == 1: a constant)
            override fun hoistOf(i: Inst) = if (i.c == 1) HOIST_ALWAYS else hoist
        })
        def(JsIr.LENGTH, REMOVABLE, HOIST_ARRAY_LOAD)
        // (a string never changes)
        def(JsIr.CHECK_STRING, REMOVABLE or SPECULATES, HOIST_ALWAYS)
        def(JsIr.STRING_SLOT, SlotOp(JsIr.STRING_SLOT, REMOVABLE, HOIST_SLOT_LOAD))
        for (op in intArrayOf(JsIr.CHAR_CODE, JsIr.CHAR_AT)) def(op, object : OpInfo(JsIr.name(op), ANYTHING or NUMERIC_PURE) {
            override fun flagsOf(i: Inst): Int = if (i.a == JsIr.CHAR_OPEN) 0 else flags
        })
        def(JsIr.ELEM_ABSENT, 0)
        def(JsIr.ELEM_PRESENT, 0)
        def(JsIr.ELEM_IN, REMOVABLE)
        def(JsIr.NUMBER_STRING, REMOVABLE)
        // (a random number not used is one of the sequence all the same)
        def(JsIr.DIRECT, object : OpInfo(JsIr.name(JsIr.DIRECT), REMOVABLE) {
            override fun flagsOf(i: Inst): Int {
                val e = Direct.entries[i.a]
                val f = if ('*' in e.params || 'J' in e.params || 'B' in e.params) OBJECT_OPERANDS else 0
                if (e.heap) return THROWS or WRITES_HEAP or f
                // (unused, what it does of an object it leaves for is not nothing)
                if (e.id in Direct.KEYS..Direct.ENTRIES) return ALLOCATES or f
                if (Direct.constructs(e.id)) return REMOVABLE or ALLOCATES
                if (e.id == Direct.ARRAY_SLICE || e.id == Direct.ARRAY_FROM || e.id == Direct.CREATE || e.id == Direct.ARRAY_CONCAT || e.id == Direct.SPLIT ||
                    e.id == Direct.TYPED_SLICE) return ALLOCATES or f
                // (a push or a pop has nothing to throw: what is not as it takes it leaves)
                return if (e.array) (if (e.id == Direct.ARRAY_PUSH || e.id == Direct.ARRAY_POP) 0 else THROWS) or OpInfo.WRITES_ARRAY or f else if (e.writes) WRITES_ELEMENT or f else if (e.id == Direct.RANDOM) f else flags or f
            }
        })
        def(JsIr.BUILTIN, ANYTHING or OBJECT_OPERANDS)
        for (op in intArrayOf(JsIr.HELD_NUMBER, JsIr.HELD_CHAR, JsIr.HELD_BIG)) def(op, REMOVABLE)
        for (op in JsIr.BIG_BITS..JsIr.BIG_NUMBER) def(op, REMOVABLE, HOIST_ALWAYS)
        // elements in place: the array and its view are for good, what holds the elements changes where code runs
        for (op in intArrayOf(JsIr.ELEM_OBJ, JsIr.ELEM_LEN, JsIr.ELEM_OFF)) def(op, REMOVABLE, HOIST_ALWAYS)
        def(JsIr.ELEM_DATA, REMOVABLE, HOIST_ARRAY_LOAD)
        // (unboxing the elements changes nothing for the program; what was read of the array before is empty then, and exits)
        for (op in intArrayOf(JsIr.DENSE_LEN, JsIr.ELEM_NUMS)) def(op, REMOVABLE, HOIST_ARRAY_LOAD)
        def(JsIr.TYPED_LENGTH, REMOVABLE, HOIST_ARRAY_LOAD)
        def(JsIr.APPENDABLE, REMOVABLE, HOIST_LOAD)
        def(JsIr.ELEM_KEY, REMOVABLE)
        def(JsIr.ELEM_LOAD, object : OpInfo(JsIr.name(JsIr.ELEM_LOAD), REMOVABLE, HOIST_ELEMENT) {
            // (a typed array's stay where they are: another thread may write one, and a loop wait for that)
            override fun hoistOf(i: Inst) = if (ElemForm.isArray(i.a)) hoist else HOIST_NEVER
            override fun keeps(load: Inst, store: Inst) = keepsElement(load.a, store, load.c != 0)
            override fun moved(i: Inst) {
                if (i.c == JsIr.ELEM_USED) i.c = JsIr.ELEM_OBJECT
                i.known = 0
            }
        })
        def(JsIr.ELEM_STORE, WRITES_ELEMENT)
        def(JsIr.ELEM_NEXT, OpInfo.WRITES_ARRAY)
        // (a host object's bound method: made once per object, nothing else)
        def(JsIr.HOST_METHOD, REMOVABLE)

        // suspensions (generators, async functions): where an activation resumes, a slot of its frame
        def(Ir.RESUME_SLOT, REMOVABLE)
        for (op in intArrayOf(JsIr.YSTAR_DONE, JsIr.YSTAR_VALUE, JsIr.YSTAR_MODE)) def(op, REMOVABLE)

        // terminators
        for (op in intArrayOf(Ir.GOTO, Ir.BRANCH, Ir.SWITCH, Ir.TRY)) def(op, 0)
        def(Ir.RETURN, OBJECT_OPERANDS)
        def(Ir.THROW, THROWS or OBJECT_OPERANDS)
        def(Ir.THROW_ERROR, THROWS)

        // operations that may do anything and take Objects
        for (op in intArrayOf(Op.CALL, Op.NEW, Op.STORE_GLOBAL, Op.PUT_PROP, JsIr.HOST_CALL, JsIr.HOST_GET, JsIr.CALL_LIST)) def(op, ANYTHING or OBJECT_OPERANDS)
        def(Op.GET_PROP, object : OpInfo(JsIr.name(Op.GET_PROP), ANYTHING) {
            override fun readsField(i: Inst, g: Graph): Any? = (ScalarReplacement.codeOf(g, i).constants[i.a] as? PropSite)?.key
        })
    }
}
