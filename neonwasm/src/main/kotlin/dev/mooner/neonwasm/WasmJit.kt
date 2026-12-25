package dev.mooner.neonwasm

import dev.mooner.neonjs.compiler.CodeUnit
import dev.mooner.neonjs.jit.CompiledCode
import dev.mooner.neonjs.jit.Emit
import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.JitBailout
import dev.mooner.neonjs.jit.VmDeopt
import dev.mooner.neonjs.jit.VmRt
import dev.mooner.neonjs.jit.opt.ANY_KIND
import dev.mooner.neonjs.jit.opt.Dialect
import dev.mooner.neonjs.jit.opt.EntryMethod
import dev.mooner.neonjs.jit.opt.FactRules
import dev.mooner.neonjs.jit.opt.Graph
import dev.mooner.neonjs.jit.opt.Inst
import dev.mooner.neonjs.jit.opt.Ir
import dev.mooner.neonjs.jit.opt.IrCodegen
import dev.mooner.neonjs.jit.opt.KindSystem
import dev.mooner.neonjs.jit.opt.Kinds
import dev.mooner.neonjs.jit.opt.OpInfo
import dev.mooner.neonjs.jit.opt.OpTable
import dev.mooner.neonjs.jit.opt.Rep
import dev.mooner.neonjs.jit.opt.Resumer
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.jit.opt.T2Code
import dev.mooner.neonjs.runtime.VmAgent
import dev.mooner.neonjs.vm.VmFrame
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*

// WebAssembly as a language of the execution core's optimizing tier (docs/IR_NEUTRALITY.md): a function's code for
// the interpreter ([Code]) is the bytecode the tier reads. Its locals are the registers, its instructions the graph's
// (WasmBuilder), and each becomes JVM code (WasmCodegen) in a class the JIT's policy installs for the function: the
// tier's baseline, or, with the tier on, that made with the passes that speculate (loop-invariant code motion is
// what they do for wasm, which has nothing to speculate on). Either is the function's only code: it has no exits to
// the interpreter, so nothing needs a second (WasmDialect.speculates).
//
// Compiled functions call one another with JVM parameters (WasmCalls.kt). A function that cannot be called so (its type
// has references or too many values, it makes tail calls, its code is split into methods) keeps the interpreter's calling
// convention, by which either calls the other: the arguments are on the context's value stack at the callee's frame,
// where its results are left. In between, compiled code holds its locals and operands in JVM locals; the frame's slots
// on the value stack are used for the arguments and results of such calls, at the positions the interpreter would have
// them at.
//
// Nothing of an instance or a context is in the code: it reads them from its environment ([WasmEnv]), so that the
// instances of a module share it, and the functions of a module with the same graph share a class.

/**
 * What the JIT reads of a function: its interpreter code as the unit's bytecode, its locals as registers, the
 * operand stack above them. One per function of a module, whatever instantiates it.
 */
internal class WasmUnit(@JvmField val module: WasmModule, @JvmField val wasm: Code, private val body: FuncBody) :
    CodeUnit("wasm${wasm.index}") {
    init {
        code = wasm.code
        numRegs = wasm.nLocals
        maxStack = wasm.frameSize - wasm.nLocals
        dialect = WasmDialect
        if (!fits(wasm)) flags = flags or NO_JIT
    }

    // While the function is compiled ([WasmShapes]): its shape; the values its class has fields for, given to its
    // instance, by the class's constants; and by position in the code, the field (from 1) of the instruction's constant.
    @JvmField var shape: WasmShapes.Shape? = null
    @JvmField var values: LongArray? = null
    @JvmField var slots: IntArray? = null
    @JvmField var first: IntArray? = null
    @JvmField var slotAt: IntArray? = null

    /** Where the calls of the function go: its code, once there is some that is called with JVM parameters. */
    @JvmField val link = WasmLink(FunctionStub(this, wasm.index))

    /**
     * The type of register [r]: a slot of the frame's locals (the parameters first), which is a local but where one
     * is a v128, whose two slots are two registers, i64s.
     */
    fun localType(r: Int): Int = if (r < wasm.nParams) wasm.type.paramSlotTypes[r] else body.slotType(r - wasm.nParams)

    companion object {
        /**
         * The largest function compiled, in ints of its code (`-Dneonwasm.jit.maxCode`), in place of the core's
         * limit (Jit.MAX_CODE_SIZE, a quarter of it). A function's `run` has about 4 bytes for an int of its code, and
         * the JVM compiles no method of more than 8,000 bytes (T2.MAX_CODE): the core splits the `run` of a function
         * past some 2,000 ints into methods under that size (MethodSplitter), so a function of any size up to this
         * limit is compiled. The limit bounds what compiling one takes, which in compiled mode is the caller's time:
         * 1.6 s for a function of 88,808 ints (the largest of a Linux kernel's 15,328; a class of 1.3 MB), 0.6 to
         * 1.4 s, without the tier's passes and with them, for a loop over a `br_table` of 105,000 ints, and 2.8 s for one of
         * 114,000 ints the core then fails to split (its `br_table` has 2,000 ways).
         */
        @JvmField val MAX_CODE: Int = Integer.getInteger("neonwasm.jit.maxCode", 131072)

        /**
         * The most work the builder's liveness is given: it keeps a flag per local for every int of the code
         * (GraphBuilder), so a function of a few thousand instructions and 50,000 locals would take hundreds of MB.
         */
        private const val MAX_LIVENESS = 4_000_000L

        fun fits(c: Code): Boolean = c.code.size <= MAX_CODE && c.code.size.toLong() * c.nLocals <= MAX_LIVENESS
    }
}

/**
 * The frame compiled code runs: its context, its function and where its slots start on the value stack. The frames
 * of a context are reused by call depth ([WasmRt.frame]): compiled code reads its frame's fields at its start, and
 * after that only where a loop moves to a later version of the code, with the same frame.
 */
internal class WasmFrame(@JvmField val ctx: WasmContext, @JvmField var fn: ModuleFunction) : VmFrame(NO_ARGS, NO_SLOTS, 0) {
    @JvmField var fp = 0
    /** What [fn]'s code runs in. */
    @JvmField var env: WasmEnv = WasmRt.envFor(ctx, fn)
    /** The code had no entry at the frame's pc, where an interpreted loop was to be continued in it ([WasmCode.run]). */
    @JvmField var declined = false
    /** A loop left the code to enter it again at [pc] with the locals in [slots] ([WasmRt.reenter]). */
    @JvmField var again = false

    override val unit: CodeUnit get() = fn.code.unit
    override val agent: VmAgent get() = ctx.agent

    private companion object {
        val NO_ARGS = arrayOfNulls<Any?>(0)
    }
}

/** The instructions the builder makes besides the bytecode's (from 2000: the core's are 1000 to 1999). */
internal object WasmIr {
    /** The function's entry: the call depth, the interrupt check of calls, the frame's slots on the value stack. */
    const val ENTER = 2000
    /** Parameter [Inst.a], of value type [Inst.c], read from the frame. */
    const val PARAM = 2001
    /** After a call: its result at height [Inst.a] of the frame, of value type [Inst.c]. */
    const val RESULT = 2002
    /** (results...) the function's results written to the start of its frame, and the call depth left. */
    const val LEAVE = 2003
    /**
     * (arguments...) a call with JVM parameters ([WasmCode]) of function [Inst.a] of those the module defines: [Inst.b]
     * the value type of its result (0: none), which is the instruction's; [Inst.c] the height of its arguments.
     */
    const val CALL = 2004
    /** [CALL] of the imported function [Inst.a]. */
    const val CALL_IMPORT = 2005
    /** (arguments..., element) `call_indirect` with JVM parameters: [Inst.a] the type, [Inst.b] the table times 256 and the result's value type. */
    const val CALL_ELEMENT = 2006
    /** A constant that differs between the functions of a class ([WasmShapes]): field [Inst.a], of value type [Inst.c]. */
    const val VARYING = 2007
    // A tail call is the bytecode's instruction (Op.RETURN_CALL, Op.RETURN_CALL_INDIRECT) with the arguments as its
    // inputs (and the element): they are written to the start of the frame, the call depth is left, and the result is
    // the function called, which the code returns (WasmRt.run).
}

/**
 * Kinds: a reference (an Object), or a number held as an `int` or a `long`. Floats are held as their bits, as the
 * interpreter's slots hold them (the core has no `float` representation, and bits keep a NaN's payload whatever the
 * platform does with floats in locals).
 *
 * An i32 may be held as a `long` whose low 32 bits are its value, as in the interpreter's slots: the interpreter's
 * code has no instruction for `i32.wrap_i64`, so an i64's value goes on as the i32. Every use of an i32 takes it as an
 * `int` (a conversion where it is a long), and where an `int` and a `long` meet the value is a `long` ([join]).
 */
internal object WasmKinds : KindSystem {
    const val I32: Byte = 1
    const val I64: Byte = 2
    const val F64: Byte = 3
    const val F32: Byte = 4

    /**
     * The kind a value of [type] is made as where it comes from memory, a global, a parameter or a call: floats as their
     * bits, as whoever only passes them on wants them.
     */
    fun of(type: Int): Byte = when (type) {
        ValType.I32, ValType.F32 -> I32
        ValType.I64, ValType.F64 -> I64
        else -> ANY_KIND
    }

    override fun rep(kind: Byte): Rep = when (kind) {
        I32 -> Rep.INT
        I64 -> Rep.LONG
        F64 -> Rep.DOUBLE
        F32 -> Rep.FLOAT
        else -> Rep.OBJECT
    }

    /**
     * The numbers' kinds in their order: a value of an instruction that makes a float is held as one wherever it meets
     * others, so that a loop that adds to it converts nothing. The conversions keep every bit. An i32 may be a `long`,
     * its low half (`i32.wrap_i64` is no code); an [F32] is only ever where a type of 32 bits is, so that what meets it
     * is read for its low half.
     */
    override fun join(a: Byte, b: Byte): Byte = if (a == ANY_KIND || b == ANY_KIND) ANY_KIND else maxOf(a, b)

    override fun isNumeric(kind: Byte): Boolean = kind != ANY_KIND

    override fun constKind(value: Any?): Byte = when (value) {
        is Int -> I32
        is Long -> I64
        else -> ANY_KIND
    }

    override fun resultKind(i: Inst, kinds: Kinds): Byte = when (val op = i.op) {
        WasmIr.PARAM, WasmIr.RESULT, WasmIr.VARYING, Op.GLOBAL_GET, Op.GLOBAL_GET_HI -> of(i.c)
        WasmIr.CALL, WasmIr.CALL_IMPORT, WasmIr.CALL_ELEMENT -> of(i.b and 0xFF)
        Op.SELECT -> join(kinds.of(i.inputs[0]), kinds.of(i.inputs[1]))
        // a word of a vector instruction's result, or its test
        in Op.SIMD..Op.SIMD + 0xFF -> if (Simd.KIND[op - Op.SIMD].toInt() == Simd.TEST) I32 else I64
        Op.I32_LOAD, Op.F32_LOAD, Op.I32_LOAD8_S, Op.I32_LOAD8_U, Op.I32_LOAD16_S, Op.I32_LOAD16_U -> I32
        in Op.I32_LOAD..Op.I64_LOAD32_U -> I64
        Op.MEMORY_SIZE, Op.MEMORY_GROW, Op.TABLE_SIZE, Op.TABLE_GROW, Op.REF_IS_NULL -> I32
        in 0x45..0xC4, in Op.TRUNC_SAT_BASE..Op.TRUNC_SAT_BASE + 7 -> numeric(op)
        else -> ANY_KIND
    }

    /** The kind of numeric instruction [op]'s result. */
    fun numeric(op: Int): Byte = when (op) {
        in 0x45..0x78 -> I32
        in 0x79..0x8A -> I64
        // (the signs are the bits': neg, copysign)
        0x8C, 0x98 -> I32
        in 0x8B..0x97 -> F32
        0x9A, 0xA6 -> I64
        in 0x99..0xA5 -> F64
        in 0xA7..0xAB -> I32
        in 0xAC..0xB1 -> I64
        in 0xB2..0xB6 -> F32
        in 0xB7..0xBB -> F64
        0xBC, 0xBE -> I32
        0xBD, 0xBF -> I64
        0xC0, 0xC1 -> I32
        in 0xC2..0xC4 -> I64
        in Op.TRUNC_SAT_BASE..Op.TRUNC_SAT_BASE + 3 -> I32
        else -> I64
    }

    override fun initial(em: Emit, kind: Byte) = rep(kind).zero(em.mv)

    override fun convert(em: Emit, from: Byte, to: Byte) {
        when {
            from == to -> {}
            from == F64 -> {
                em.mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "doubleToRawLongBits", "(D)J", false)
                convert(em, I64, to)
            }
            from == F32 -> {
                em.mv.visitMethodInsn(INVOKESTATIC, "java/lang/Float", "floatToRawIntBits", "(F)I", false)
                convert(em, I32, to)
            }
            to == F64 -> {
                convert(em, from, I64)
                em.mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "longBitsToDouble", "(J)D", false)
            }
            to == F32 -> {
                convert(em, from, I32)
                em.mv.visitMethodInsn(INVOKESTATIC, "java/lang/Float", "intBitsToFloat", "(I)F", false)
            }
            from == I32 && to == I64 -> em.mv.visitInsn(I2L)
            from == I64 && to == I32 -> em.mv.visitInsn(L2I)
            from == I32 && to == ANY_KIND -> em.mv.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
            from == I64 && to == ANY_KIND -> em.mv.visitMethodInsn(INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false)
            else -> throw JitBailout("wasm: a reference as a number")
        }
    }

    // On-stack replacement: a frame's slots hold the locals boxed (WasmRt.osr, or an exit of the code's earlier
    // version); a local's type is the function's, so there is nothing to check.
    override fun osrCode(kind: Byte): Char = '.'
    override val speculates: Boolean get() = false

    override fun osrRead(em: Emit, kind: Byte) {
        when (kind) {
            I32 -> em.mv.visitMethodInsn(INVOKESTATIC, WasmCodegen.RT, "slotInt", "([Ljava/lang/Object;I)I", false)
            I64 -> em.mv.visitMethodInsn(INVOKESTATIC, WasmCodegen.RT, "slotLong", "([Ljava/lang/Object;I)J", false)
            F32, F64 -> (if (kind == F32) I32 else I64).let {
                osrRead(em, it)
                convert(em, it, kind)
            }
            else -> em.mv.visitInsn(AALOAD)
        }
    }

    override fun name(kind: Byte): String = when (kind) {
        I32 -> " :i32"
        I64 -> " :i64"
        F64 -> " :f64"
        F32 -> " :f32"
        else -> ""
    }
}

/**
 * What the passes know of wasm's instructions. Those that only compute may be removed unused and moved out of loops;
 * those that trap (the divisions, the truncations, every access of a memory or a table) stay where they are, as do
 * the reads of what a call may change.
 */
internal object WasmOps : OpTable {
    private val pure = OpInfo("Pure", OpInfo.REMOVABLE, OpInfo.HOIST_ALWAYS)
    private val read = OpInfo("Read", OpInfo.REMOVABLE)
    private val traps = OpInfo("Traps", OpInfo.THROWS)
    private val writes = OpInfo("Writes", OpInfo.THROWS or OpInfo.WRITES_HEAP)
    private val anything = OpInfo("Anything", OpInfo.ANYTHING)
    private val control = OpInfo("Control", 0)

    private val names = HashMap<Int, OpInfo>()

    private fun named(op: Int, name: String, like: OpInfo): OpInfo =
        synchronized(names) { names.getOrPut(op) { OpInfo(name, like.flags, like.hoist) } }

    /** Whether numeric instruction [op] may trap: the integer divisions and remainders, the truncations of floats. */
    fun trapping(op: Int): Boolean = op in 0x6D..0x70 || op in 0x7F..0x82 || op in 0xA8..0xAB || op in 0xAE..0xB1

    override fun info(op: Int): OpInfo = when (op) {
        Ir.GOTO, Ir.BRANCH, Ir.SWITCH, Ir.RETURN -> control
        Ir.THROW_ERROR -> named(op, "Unreachable", traps)
        WasmIr.ENTER -> named(op, "Enter", anything)
        WasmIr.PARAM -> named(op, "Param", read)
        WasmIr.RESULT -> named(op, "Result", read)
        // (not taken out of loops: a function may have hundreds, each a local that lives through them)
        WasmIr.VARYING -> named(op, "Varying", read)
        WasmIr.LEAVE -> named(op, "Leave", writes)
        Op.CALL -> named(op, "CallOnStack", anything)
        WasmIr.CALL -> named(op, "Call", anything)
        WasmIr.CALL_IMPORT -> named(op, "CallImport", anything)
        WasmIr.CALL_ELEMENT -> named(op, "CallElement", anything)
        Op.CALL_INDIRECT -> named(op, "CallElementOnStack", anything)
        Op.RETURN_CALL -> named(op, "ReturnCall", anything)
        Op.RETURN_CALL_INDIRECT -> named(op, "ReturnCallIndirect", anything)
        Op.SELECT, Op.SELECT_REF -> named(op, "Select", pure)
        Op.REF_IS_NULL -> named(op, "RefIsNull", pure)
        Op.GLOBAL_GET, Op.GLOBAL_GET_REF, Op.GLOBAL_GET_HI -> named(op, "GlobalGet", read)
        in Op.SIMD..Op.SIMD + 0xFF -> named(op, "Simd" + Integer.toHexString(op - Op.SIMD), pure)
        Op.MEMORY_SIZE -> named(op, "MemorySize", read)
        Op.TABLE_SIZE -> named(op, "TableSize", read)
        Op.REF_FUNC -> named(op, "RefFunc", read)
        in Op.I32_LOAD..Op.I64_LOAD32_U -> named(op, "Load${op - Op.I32_LOAD}", traps)
        Op.TABLE_GET -> named(op, "TableGet", traps)
        in 0x45..0xC4, in Op.TRUNC_SAT_BASE..Op.TRUNC_SAT_BASE + 7 ->
            named(op, "Num" + Integer.toHexString(op), if (trapping(op)) traps else pure)
        // the stores, the bulk instructions, the globals' and tables' writes, the grows
        else -> named(op, if (Ir.isCore(op)) Ir.name(op) else "Op" + Integer.toHexString(op), if (Ir.isCore(op)) anything else writes)
    }

    override fun operandText(i: Inst): String = when (i.op) {
        WasmIr.PARAM, WasmIr.RESULT, WasmIr.VARYING, Op.CALL, WasmIr.CALL, WasmIr.CALL_IMPORT, Op.GLOBAL_GET, Op.GLOBAL_SET -> " ${i.a}"
        else -> ""
    }
}

internal object WasmDialect : Dialect {
    override fun build(cb: CodeUnit, stressExits: Boolean, unswitch: Boolean, baseline: Boolean): Graph =
        WasmBuilder(cb as WasmUnit, speculate = !baseline).build().also { g -> cb.values?.let { g.data.add(0, it) } }

    override val maxCodeSize: Int get() = WasmUnit.MAX_CODE

    /** (No faster on ART than split, and the translation of a large one to tell takes longer than all else of its compilation.) */
    override val wholeIfCompiled: Boolean get() = false

    /** Wasm's code speculates on nothing: it has no exits to its interpreter. */
    override val resumer: Resumer = Resumer { _, _, _, _ -> throw IllegalStateException("wasm code has no exits") }

    /** So a function is compiled once: with the tier on, its first code is made with the tier's passes. */
    override val speculates: Boolean get() = false

    override fun facts(g: Graph, kinds: Kinds): FactRules? = null

    override val codeClass: String get() = "dev/mooner/neonwasm/WasmCode"

    /**
     * What the code generator reads of the function besides its graph: the loops' headers (a loop no branch goes back to
     * has none in the graph); of code called with JVM parameters, how many and whether it has a result, its frame's size
     * (WasmCodegen's room on the value stack), and which function it is, where it calls itself.
     */
    override fun identityExtras(g: Graph, out: java.io.DataOutputStream) {
        val t = WasmCodegen.loopHeaders(g.code.code)
        out.writeInt(t.size)
        for (pc in t) out.writeInt(pc)
        out.writeByte(if (!g.reenters) 0 else if (T2.REENTER_STRESS > 0) 2 else 1)
        val form = form(g)
        out.writeInt(form)
        if (form < 0) return
        out.writeInt((g.code as WasmUnit).wasm.frameSize)
        val self = selfLink(g)
        out.writeInt(if (g.blocks.any { b -> b.insts.any { it.op == WasmIr.CALL && it.a == self } }) self else -1)
    }

    /** The index of [g]'s function among those its module defines. */
    fun selfLink(g: Graph): Int = (g.code as WasmUnit).let { it.wasm.index - it.module.importedFuncs }

    /** `-Dneonwasm.jit.directCalls=false`: every function keeps the interpreter's calling convention. */
    private val DIRECT = System.getProperty("neonwasm.jit.directCalls") != "false"

    /** [WasmCode.form] of [g]'s code where it is one method: -1 where it is called with a frame. */
    private fun form(g: Graph): Int {
        val f = (g.code as WasmUnit).wasm
        // (a tail call's callee is returned to the caller, which code called with JVM parameters does not look for; code
        // that later code may replace while it runs is left with its frame)
        if (!DIRECT || !f.type.direct || g.tierUp || f.frameSize > WasmCode.MAX_FRAME) return -1
        for (b in g.blocks) for (i in b.insts) if (i.op == Op.RETURN_CALL || i.op == Op.RETURN_CALL_INDIRECT) return -1
        return f.nParams or (if (f.nResults != 0) WasmCode.RESULT else 0)
    }

    override fun entryMethod(g: Graph): EntryMethod? {
        val form = form(g)
        if (form < 0) return null
        val n = form and WasmCode.SLOTS
        return EntryMethod("call$n", WasmCodegen.callDesc(n), 2 + 2 * n)
    }

    fun hasLoops(g: Graph): Boolean = WasmCodegen.loopHeaders(g.code.code).isNotEmpty()

    override fun directEntries(g: Graph, cw: ClassWriter, name: String) {
        val mv = cw.visitMethod(ACC_PROTECTED or ACC_FINAL, "formOf", "()I", null, null)
        mv.visitCode()
        mv.visitIntInsn(SIPUSH, form(g))
        mv.visitInsn(IRETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    /** A field for each value the class's functions differ in ([WasmShapes]), from the array that is the first of the code's data. */
    override fun members(g: Graph, cw: ClassWriter, init: MethodVisitor, name: String) {
        val n = (g.data.firstOrNull() as? LongArray ?: return).size
        init.visitVarInsn(ALOAD, 1)
        init.visitInsn(ICONST_0)
        init.visitInsn(AALOAD)
        init.visitTypeInsn(CHECKCAST, "[J")
        init.visitVarInsn(ASTORE, 1)
        for (k in 0 until n) {
            cw.visitField(ACC_PRIVATE or ACC_FINAL, "v$k", "J", null, null).visitEnd()
            init.visitVarInsn(ALOAD, 0)
            init.visitVarInsn(ALOAD, 1)
            init.visitIntInsn(SIPUSH, k)
            init.visitInsn(LALOAD)
            init.visitFieldInsn(PUTFIELD, name, "v$k", "J")
        }
    }

    /** The code of a function whose class was made for another before, which differs in constants only, is an instance of it ([WasmShapes]). */
    override fun compileBaselines(blocks: List<CodeUnit>, definer: dev.mooner.neonjs.jit.CodeDefiner, tierUp: Boolean): List<CompiledCode?> {
        if (!dev.mooner.neonjs.jit.CodeDefiners.isUsable(definer)) return super.compileBaselines(blocks, definer, tierUp)
        val out = arrayOfNulls<CompiledCode>(blocks.size)
        val rest = ArrayList<Int>()
        for ((i, b) in blocks.withIndex()) {
            b as WasmUnit
            out[i] = b.baseline as CompiledCode? ?: WasmShapes.known(b, definer, tierUp)
            if (out[i] != null) continue
            WasmShapes.prepare(b, definer)
            rest.add(i)
        }
        if (rest.isEmpty()) return out.asList()
        val made = super.compileBaselines(rest.map { blocks[it] }, definer, tierUp)
        for ((n, i) in rest.withIndex()) {
            out[i] = made[n]
            WasmShapes.made(blocks[i] as WasmUnit, made[n], definer, tierUp)
        }
        return out.asList()
    }

    override fun codegen(g: Graph, mv: MethodVisitor, kinds: Kinds, cw: ClassWriter, className: String): IrCodegen =
        WasmCodegen(g, mv, kinds, cw, className)
}

/**
 * What compiled code calls (and the interpreter, where the two meet): the calls, the accesses of memory, and the
 * instructions the code has no JVM instructions for. Generated classes are defined in the execution core's package and
 * reach only what is public on the JVM: these members are (the object is not part of NeonWasm's API).
 */
internal object WasmRt {
    private const val MASK = 0xFFFFFFFFL

    // ------------------------------------------------------------------ frames, calls

    /** The frame of the activation at call depth [depth], for [fn]. */
    @JvmStatic
    fun frame(ctx: WasmContext, depth: Int, fn: ModuleFunction): WasmFrame {
        var frames = ctx.frames
        if (depth >= frames.size) {
            frames = frames.copyOf(maxOf(depth + 1, frames.size * 2))
            ctx.frames = frames
        }
        val f = frames[depth] ?: return WasmFrame(ctx, fn).also { frames[depth] = it }
        if (f.fn !== fn) {
            f.fn = fn
            f.env = envFor(ctx, fn)
        }
        return f
    }

    /** What [fn]'s code runs in where [ctx] runs it: the function's own, unless its instance is another context's. */
    @JvmStatic
    fun envFor(ctx: WasmContext, fn: WasmFunction): WasmEnv {
        val e = fn.env!!
        return if (e.ctx === ctx) e else WasmEnv(ctx, e.instance)
    }

    /** What a function called by code that runs in [e] runs in: its own ([envFor]), or, of the host's, its caller's. */
    @JvmStatic
    fun calleeEnv(e: WasmEnv, fn: WasmFunction): WasmEnv {
        val o = fn.env ?: return e
        if (o.ctx === e.ctx) return o
        e.other?.let { if (it.instance === o.instance) return it }
        return WasmEnv(e.ctx, o.instance).also { e.other = it }
    }

    /**
     * Runs [fn]'s compiled code [c], which is called with JVM parameters ([WasmCode.form]), with its arguments at [fp] of
     * the value stack; its result is left there. The function's calls go to it from now on.
     */
    @JvmStatic
    fun enter(ctx: WasmContext, fn: ModuleFunction, fp: Int, c: WasmCode) {
        val link = fn.link!!
        if (link.entry !== c) link.entry = c
        try {
            c.enter(envFor(ctx, fn), fp)
        } catch (e: IndexOutOfBoundsException) {
            throw outOfBounds(e)
        }
    }

    /**
     * Runs [fn]'s compiled code [c], its arguments at [fp] of the value stack, where its results are left. Code that
     * ends in a tail call returns the function it calls, the arguments at [fp] by then (null: it returned).
     */
    @JvmStatic
    fun run(ctx: WasmContext, fn: ModuleFunction, fp: Int, c: CompiledCode): WasmFunction? {
        val f = frame(ctx, ctx.agent.depth + 1, fn)
        f.fp = fp
        f.slots = VmFrame.NO_SLOTS
        try {
            return c.run(f) as WasmFunction?
        } catch (e: IndexOutOfBoundsException) {
            throw outOfBounds(e)
        }
    }

    /**
     * What an IndexOutOfBoundsException that leaves compiled code is: the trap of an access out of the memory's
     * bounds, where the code's accesses may be the JVM's own on the memory's bytes ([AccessInPlace],
     * [WasmCodegen.SITE_ACCESS]: wherever [LE] reads through view handles) and the failed check of the index is the
     * exception. Nothing else throws one through wasm code: a host function's is carried past it
     * ([HostIndexException]). The exception is the trap's cause, so that one of a fault of this runtime's is not
     * lost.
     */
    @JvmStatic
    fun outOfBounds(e: IndexOutOfBoundsException): RuntimeException =
        if (LE.USE_VAR_HANDLES || RawMemory.base >= 0) oob().also { it.initCause(e) } else e

    /**
     * An interpreted loop of [fn] at [pc] (its header), its operand stack empty: credited to the function (Jit.loop),
     * and, where it has compiled code with an entry there, continued in it. [VmRt.NO_OSR] where it was not; otherwise
     * the code ran the function to its end and this is what the code returned ([run]): its results are at [fp] and
     * its call depth is left, as after RETURN, or it ended in a tail call of the function returned.
     */
    @JvmStatic
    fun osr(ctx: WasmContext, fn: ModuleFunction, fp: Int, pc: Int): Any? {
        val code = fn.code
        val unit = code.unit
        if (!Jit.loop(unit, ctx.agent)) return VmRt.NO_OSR
        val c = unit.compiled
        if (c is T2Code && !c.hasEntry(pc) && (unit.baseline as? T2Code)?.hasEntry(pc) != true) return VmRt.NO_OSR
        val f = frame(ctx, ctx.agent.depth, fn)
        f.fp = fp
        f.pc = pc
        // the locals as the code's entries read them (WasmKinds.osrRead)
        val n = code.nLocals
        f.slots = locals(unit as WasmUnit, ctx.stack, ctx.refs, fp)
        f.sp = n
        return try {
            Jit.osr(f)
        } catch (e: IndexOutOfBoundsException) {
            throw outOfBounds(e)
        } finally {
            f.slots = VmFrame.NO_SLOTS
        }
    }

    /**
     * What VmDeopt.reenter is for NeonJS's code: a loop of an activation of [code] in [e], its frame from [fp] on, left the
     * code at header [pc] to enter it again, with the locals [bits] and, of references, [refs] (null: it has none). An
     * activation that went on from a loop already, in frame [f], says so to where it did ([WasmCode.resume], Jit.reenter);
     * one that started in the code goes on from here. Returns the result where the code returns it.
     */
    @JvmStatic
    fun reenter(f: WasmFrame?, code: Any, e: WasmEnv, fp: Int, pc: Int, bits: LongArray, refs: Array<Any?>?): Any? {
        code as WasmCode
        VmDeopt.reentries.incrementAndGet()
        val unit = code.block as WasmUnit
        val frame = f ?: WasmFrame(e.ctx, e.funcs[unit.wasm.index] as ModuleFunction).also {
            it.env = e
            it.fp = fp
        }
        val started = frame.slots === VmFrame.NO_SLOTS
        frame.pc = pc
        frame.slots = locals(unit, bits, refs, 0)
        val direct = code.form >= 0
        if (!started) {
            frame.again = true
            return if (direct) null else VmRt.REENTER
        }
        try {
            if (direct) return code.resume(frame).also { check(!frame.declined) { "no entry at $pc" } }
            var r: Any?
            do r = code.run(frame) while (r === VmRt.REENTER)
            check(r !== VmRt.NO_OSR) { "no entry at $pc" }
            return r
        } finally {
            frame.slots = VmFrame.NO_SLOTS
        }
    }

    /** The locals of [unit]'s function as its code's entries read them (WasmKinds.osrRead), from [at] of [bits] and [refs]. */
    private fun locals(unit: WasmUnit, bits: LongArray, refs: Array<Any?>?, at: Int): Array<Any?> {
        val slots = arrayOfNulls<Any>(unit.numRegs + unit.maxStack)
        for (r in 0 until unit.numRegs) {
            slots[r] = when (unit.localType(r)) {
                ValType.I32, ValType.F32 -> bits[at + r].toInt()
                ValType.I64, ValType.F64 -> bits[at + r]
                else -> refs?.get(at + r)
            }
        }
        return slots
    }

    /** What [reenter] returned, as code called with JVM parameters returns it. */
    @JvmStatic fun reentered(r: Any?): Long = if (r == null) 0L else r as Long

    @JvmStatic fun slotInt(slots: Array<Any?>, r: Int): Int = (slots[r] as Number?)?.toInt() ?: 0
    @JvmStatic fun slotLong(slots: Array<Any?>, r: Int): Long = (slots[r] as Number?)?.toLong() ?: 0L

    /** A function's entry, as the interpreter's: the call depth, the interrupt check of calls, the frame's slots. */
    @JvmStatic
    fun enter(f: WasmFrame) {
        val ctx = f.ctx
        val agent = ctx.agent
        if (++agent.depth > agent.maxDepth) throw WasmTrap("call stack exhausted")
        if (--agent.callBudget < 0) {
            agent.callBudget = 1024
            agent.checkInterrupt()
        }
        ctx.ensure(f.fp + f.fn.code.frameSize)
    }

    /**
     * The start of a function called with JVM parameters found its call depth past the limit, or the calls between two
     * interrupt checks used up.
     */
    @JvmStatic
    fun limits(agent: VmAgent, depth: Int) {
        if (depth > agent.maxDepth) throw WasmTrap("call stack exhausted")
        agent.callBudget = 1024
        agent.checkInterrupt()
    }

    /** Room up to slot [end] of the value stack, for code that has no frame of its own there and puts arguments on it. */
    @JvmStatic fun room(e: WasmEnv, end: Int) = e.ctx.ensure(end)

    /**
     * `call_indirect`'s function: element [i] of table [table], which must be one of type [type]. (Small, for the JVM's
     * compilers to put where it is called: what it traps with, and types equal but not the same, are [notElement]'s.)
     */
    @JvmStatic
    fun element(e: WasmEnv, i: Int, type: Int, table: Int): WasmFunction {
        val elems = e.tables[table].elems
        if (i >= 0 && i < elems.size) {
            val fn = elems[i] as WasmFunction?
            if (fn != null && fn.type === e.types[type]) return fn
        }
        return notElement(e, i, type, table)
    }

    private fun notElement(e: WasmEnv, i: Int, type: Int, table: Int): WasmFunction {
        val elems = e.tables[table].elems
        if (Integer.compareUnsigned(i, elems.size) >= 0) throw WasmTrap("undefined element")
        val fn = elems[i] as WasmFunction? ?: throw WasmTrap("uninitialized element")
        if (fn.type != e.types[type]) throw WasmTrap("indirect call type mismatch")
        return fn
    }

    /** `call`: function [index] of the instance, its arguments at [base] of the value stack. */
    @JvmStatic
    fun call(e: WasmEnv, index: Int, base: Int) {
        val fn = e.funcs[index]
        if (fn is ModuleFunction) Interpreter.enter(e.ctx, fn, base) else e.ctx.callHost(fn, base, base + fn.type.paramSlots)
    }

    /** `call_indirect`: element [i] of table [table], which must be a function of type [type]. */
    @JvmStatic
    fun callIndirect(e: WasmEnv, i: Int, base: Int, type: Int, table: Int) {
        val fn = element(e, i, type, table)
        if (fn is ModuleFunction) Interpreter.enter(e.ctx, fn, base) else e.ctx.callHost(fn, base, base + fn.type.paramSlots)
    }

    /** `return_call`: function [index] of the frame's instance, which the code returns to its caller to be called ([run]). */
    @JvmStatic
    fun tailCallee(e: WasmEnv, index: Int): WasmFunction = e.funcs[index]

    /** `return_call_indirect`: element [i] of table [table], which must be a function of type [type]. */
    @JvmStatic
    fun tailCalleeIndirect(e: WasmEnv, i: Int, type: Int, table: Int): WasmFunction = element(e, i, type, table)

    @JvmStatic fun unreachable(): WasmTrap = WasmTrap("unreachable")

    // ------------------------------------------------------------------ the instance

    @JvmStatic fun memory(e: WasmEnv): WasmMemory? = e.memory
    @JvmStatic fun globals(e: WasmEnv): Array<WasmGlobal> = e.globals
    @JvmStatic fun refs(e: WasmEnv): Array<Any?> = e.ctx.refs

    @JvmStatic fun memorySize(m: WasmMemory): Int = m.pages
    @JvmStatic fun memoryGrow(e: WasmEnv, m: WasmMemory, delta: Int): Int = m.grow(delta.toLong() and MASK, e.agent)

    @JvmStatic fun refFunc(e: WasmEnv, index: Int): Any? = e.funcs[index]

    @JvmStatic fun tableGet(e: WasmEnv, i: Int, table: Int): Any? {
        val t = e.tables[table]
        if (Integer.compareUnsigned(i, t.size) >= 0) throw WasmTrap("out of bounds table access")
        return t.elems[i]
    }

    @JvmStatic fun tableSet(e: WasmEnv, i: Int, v: Any?, table: Int) {
        val t = e.tables[table]
        if (Integer.compareUnsigned(i, t.size) >= 0) throw WasmTrap("out of bounds table access")
        t.elems[i] = v
    }

    @JvmStatic fun tableSize(e: WasmEnv, table: Int): Int = e.tables[table].size

    @JvmStatic fun tableGrow(e: WasmEnv, v: Any?, n: Int, table: Int): Int =
        e.tables[table].grow(n.toLong() and MASK, v, e.agent)

    @JvmStatic fun tableFill(e: WasmEnv, d: Int, v: Any?, n: Int, table: Int) = Bulk.tableFill(e.tables[table], d, v, n)

    @JvmStatic fun tableCopy(e: WasmEnv, d: Int, s: Int, n: Int, dst: Int, src: Int) {
        val inst = e.instance
        Bulk.tableCopy(inst.tables[dst], inst.tables[src], d, s, n)
    }

    @JvmStatic fun tableInit(e: WasmEnv, d: Int, s: Int, n: Int, elem: Int, table: Int) {
        val inst = e.instance
        inst.tableInit(inst.tables[table], inst.elems[elem], d, s, n)
    }

    @JvmStatic fun elemDrop(e: WasmEnv, elem: Int) {
        e.instance.elems[elem] = WasmInstance.NO_REFS
    }

    @JvmStatic fun memoryInit(e: WasmEnv, d: Int, s: Int, n: Int, data: Int) {
        val inst = e.instance
        inst.memoryInit(inst.datas[data], d, s, n)
    }

    @JvmStatic fun dataDrop(e: WasmEnv, data: Int) {
        e.instance.datas[data] = WasmInstance.NO_BYTES
    }

    @JvmStatic fun memoryCopy(m: WasmMemory, d: Int, s: Int, n: Int) = Bulk.memoryCopy(m, d, s, n)
    @JvmStatic fun memoryFill(m: WasmMemory, d: Int, v: Int, n: Int) = Bulk.memoryFill(m, d, v, n)

    // ------------------------------------------------------------------ memory

    @JvmStatic fun oob(): WasmTrap = WasmTrap("out of bounds memory access")

    // Two of each. `load32` and the like take any address and any offset. They are the flat form: what the JVM's first
    // compiler and its interpreter run them in is little more than the access, and most calls are in code that never gets
    // to the second one, or is there for a short while. `load32InLoop` and the like are for where [LE] reads through view
    // handles, an offset below 2^31 and a small function (WasmCodegen.forLoops): the index in the memory's
    // bytes is the address where that is below 2^31 and fails the check of an index otherwise, an
    // IndexOutOfBoundsException, the trap ([outOfBounds]). In ints and with checks of the JVM's own, its second compiler
    // takes them out of loops, which it does not with the address a long; its first makes several times the code of them.

    @JvmStatic fun load8S(m: WasmMemory, base: Int, off: Int): Int {
        val b = m.bytes
        val ea = (base.toLong() and MASK) + (off.toLong() and MASK)
        if (ea >= b.size) throw oob()
        return b[ea.toInt()].toInt()
    }

    @JvmStatic fun load8SInLoop(m: WasmMemory, base: Int, off: Int): Int = m.bytes[java.util.Objects.checkIndex(base, Int.MAX_VALUE) + off].toInt()

    @JvmStatic fun load8U(m: WasmMemory, base: Int, off: Int): Int {
        val b = m.bytes
        val ea = (base.toLong() and MASK) + (off.toLong() and MASK)
        if (ea >= b.size) throw oob()
        return b[ea.toInt()].toInt() and 0xFF
    }

    @JvmStatic fun load8UInLoop(m: WasmMemory, base: Int, off: Int): Int = m.bytes[java.util.Objects.checkIndex(base, Int.MAX_VALUE) + off].toInt() and 0xFF

    @JvmStatic fun load16S(m: WasmMemory, base: Int, off: Int): Int {
        val b = m.bytes
        val ea = (base.toLong() and MASK) + (off.toLong() and MASK)
        if (ea + 2 > b.size) throw oob()
        return LE.i16(b, ea.toInt())
    }

    @JvmStatic fun load16SInLoop(m: WasmMemory, base: Int, off: Int): Int = (LEViews.I16.get(m.bytes, java.util.Objects.checkIndex(base, Int.MAX_VALUE) + off) as Short).toInt()

    @JvmStatic fun load16U(m: WasmMemory, base: Int, off: Int): Int {
        val b = m.bytes
        val ea = (base.toLong() and MASK) + (off.toLong() and MASK)
        if (ea + 2 > b.size) throw oob()
        return LE.i16(b, ea.toInt()) and 0xFFFF
    }

    @JvmStatic fun load16UInLoop(m: WasmMemory, base: Int, off: Int): Int = (LEViews.I16.get(m.bytes, java.util.Objects.checkIndex(base, Int.MAX_VALUE) + off) as Short).toInt() and 0xFFFF

    @JvmStatic fun load32(m: WasmMemory, base: Int, off: Int): Int {
        val b = m.bytes
        val ea = (base.toLong() and MASK) + (off.toLong() and MASK)
        if (ea + 4 > b.size) throw oob()
        return LE.i32(b, ea.toInt())
    }

    @JvmStatic fun load32InLoop(m: WasmMemory, base: Int, off: Int): Int = LEViews.I32.get(m.bytes, java.util.Objects.checkIndex(base, Int.MAX_VALUE) + off) as Int

    @JvmStatic fun load64(m: WasmMemory, base: Int, off: Int): Long {
        val b = m.bytes
        val ea = (base.toLong() and MASK) + (off.toLong() and MASK)
        if (ea + 8 > b.size) throw oob()
        return LE.i64(b, ea.toInt())
    }

    @JvmStatic fun load64InLoop(m: WasmMemory, base: Int, off: Int): Long = LEViews.I64.get(m.bytes, java.util.Objects.checkIndex(base, Int.MAX_VALUE) + off) as Long

    @JvmStatic fun store8(m: WasmMemory, base: Int, v: Int, off: Int) {
        val b = m.bytes
        val ea = (base.toLong() and MASK) + (off.toLong() and MASK)
        if (ea >= b.size) throw oob()
        b[ea.toInt()] = v.toByte()
    }

    @JvmStatic fun store8InLoop(m: WasmMemory, base: Int, v: Int, off: Int) { m.bytes[java.util.Objects.checkIndex(base, Int.MAX_VALUE) + off] = v.toByte() }

    @JvmStatic fun store16(m: WasmMemory, base: Int, v: Int, off: Int) {
        val b = m.bytes
        val ea = (base.toLong() and MASK) + (off.toLong() and MASK)
        if (ea + 2 > b.size) throw oob()
        LE.set16(b, ea.toInt(), v)
    }

    @JvmStatic fun store16InLoop(m: WasmMemory, base: Int, v: Int, off: Int) { LEViews.I16.set(m.bytes, java.util.Objects.checkIndex(base, Int.MAX_VALUE) + off, v.toShort()) }

    @JvmStatic fun store32(m: WasmMemory, base: Int, v: Int, off: Int) {
        val b = m.bytes
        val ea = (base.toLong() and MASK) + (off.toLong() and MASK)
        if (ea + 4 > b.size) throw oob()
        LE.set32(b, ea.toInt(), v)
    }

    @JvmStatic fun store32InLoop(m: WasmMemory, base: Int, v: Int, off: Int) { LEViews.I32.set(m.bytes, java.util.Objects.checkIndex(base, Int.MAX_VALUE) + off, v) }

    @JvmStatic fun store64(m: WasmMemory, base: Int, v: Long, off: Int) {
        val b = m.bytes
        val ea = (base.toLong() and MASK) + (off.toLong() and MASK)
        if (ea + 8 > b.size) throw oob()
        LE.set64(b, ea.toInt(), v)
    }

    @JvmStatic fun store64InLoop(m: WasmMemory, base: Int, v: Long, off: Int) { LEViews.I64.set(m.bytes, java.util.Objects.checkIndex(base, Int.MAX_VALUE) + off, v) }
}
