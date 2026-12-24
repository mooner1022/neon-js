package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.compiler.ElemForm
import dev.mooner.neonjs.compiler.Op
import dev.mooner.neonjs.jit.JT
import dev.mooner.neonjs.jit.JitInput
import dev.mooner.neonjs.jit.Emit
import dev.mooner.neonjs.jit.rt
import dev.mooner.neonjs.jit.JsEmit

/**
 * JavaScript's kinds ([JT]): the rules of the baseline's type analysis (JitTypes, ARCHITECTURE "Unboxed numbers")
 * applied to SSA values. A value is a number only when every way of producing it gives one, nothing comes from
 * profiles but through a check that exits, and the code generator emits exactly the kinds [resultKind] gives.
 * Without [ints], nothing is INT; without [elems], an element store's result is boxed.
 */
internal class JsKinds private constructor(@JvmField val ints: Boolean, private val elems: Boolean) : KindSystem {
    private val intKind = if (ints) JT.INT else JT.NUM

    override fun rep(kind: Byte): Rep = when (kind) {
        JT.NUM -> Rep.DOUBLE
        JT.INT, JT.BOOL -> Rep.INT
        JT.S64, JT.U64 -> Rep.LONG
        else -> Rep.OBJECT
    }

    override fun join(a: Byte, b: Byte): Byte = JT.join(a, b)

    override fun isNumeric(kind: Byte): Boolean = JT.isNum(kind)

    override fun constKind(value: Any?): Byte = when (JitInput.constKind(value)) {
        JitInput.CONST_INT -> intKind
        JitInput.CONST_NUMBER -> JT.NUM
        else -> if (value is Boolean) JT.BOOL else JT.ANY
    }

    override fun resultKind(i: Inst, kinds: Kinds): Byte {
        val op = i.op
        val inp = i.inputs
        // (IrBuilder.lowBits)
        if (i.wraps) return JT.INT
        return when (op) {
            Op.ADD, Op.SUB, Op.MUL, Op.DIV, Op.MOD, Op.EXP, Op.BAND, Op.BOR, Op.BXOR, Op.SHL, Op.SAR, Op.SHR,
            Op.LT, Op.GT, Op.LE, Op.GE, Op.EQ, Op.NE, Op.SEQ, Op.SNE ->
                // int32 arithmetic speculated (JsIr.intArith): an int of ints
                if (i.state != null && JsIr.intArith(op) && kinds.of(inp[0]) == JT.INT && kinds.of(inp[1]) == JT.INT) JT.INT
                else if (JT.isCompare(op)) JT.BOOL
                else JT.binaryResult(op, JT.binaryClass(op, kinds.of(inp[0]), kinds.of(inp[1])), intKind)
            Op.NEG, Op.BNOT, Op.INC, Op.DEC, Op.TO_NUMERIC ->
                if (i.state != null && JsIr.intArith(op) && kinds.of(inp[0]) == JT.INT) JT.INT else unaryResult(op, kinds.of(inp[0]))
            Op.TO_PART -> kinds.of(inp[0]).let { if (JT.isNum(it)) it else JT.ANY }
            Op.TO_NUMBER -> when (kinds.of(inp[0])) {
                JT.INT -> JT.INT
                JT.BOOL -> intKind
                else -> JT.NUM
            }
            Op.NOT, Op.RESUME_DISPATCH, JsIr.YSTAR_DONE, JsIr.DISPOSE_MORE -> JT.BOOL
            JsIr.CHECK_NUMBER, JsIr.CELL_LOAD -> JT.NUM
            Ir.IS_CLOSURE -> JT.BOOL
            JsIr.MATH -> if (i.a == dev.mooner.neonjs.runtime.MathIntrinsic.IMUL) intKind else JT.NUM
            // (with a state: an exit where the index is not one of the string, but for CHAR_OPEN)
            JsIr.CHAR_CODE -> if (i.c == JsIr.CHAR_LESS || i.state != null && i.a != JsIr.CHAR_OPEN) intKind else JT.NUM
            JsIr.BUILTIN -> when (i.a) {
                dev.mooner.neonjs.runtime.MathIntrinsic.ARRAY_PUSH -> JT.NUM
                dev.mooner.neonjs.runtime.MathIntrinsic.MAP_HAS, dev.mooner.neonjs.runtime.MathIntrinsic.SET_HAS -> JT.BOOL
                else -> JT.ANY
            }
            JsIr.DIRECT -> when (dev.mooner.neonjs.builtins.Direct.entries[i.a].result) {
                'D' -> JT.NUM
                'I' -> intKind
                'Z' -> JT.BOOL
                else -> JT.ANY
            }
            JsIr.PREDICATE, JsIr.TYPEOF_IS, JsIr.INSTANCE_OF, JsIr.BIG_COMPARE, JsIr.ELEM_IN -> JT.BOOL
            JsIr.BIG_BITS, JsIr.BIG_OP -> i.b.toByte()
            JsIr.BIG_INT -> JT.S64
            JsIr.BIG_NUMBER -> JT.NUM
            JsIr.ONE_OF -> if (i.a == 0) JT.BOOL else intKind
            JsIr.LENGTH, JsIr.ARGS_COUNT -> intKind
            JsIr.CHECK_INT32, JsIr.ELEM_LEN, JsIr.ELEM_OFF, JsIr.NEXT_INDEX, JsIr.DENSE_LEN -> JT.INT
            JsIr.TYPED_LENGTH -> intKind
            JsIr.ELEM_LOAD -> when (ElemForm.code(i.a)) {
                ElemForm.ARRAY -> JT.ANY
                ElemForm.NUMS -> if (i.a == ElemForm.NUMS || i.b == 1) JT.NUM else JT.ANY
                ElemForm.UINT32, ElemForm.FLOAT32, ElemForm.FLOAT64 -> JT.NUM
                ElemForm.BIGINT64 -> if (i.b == 1) JT.S64 else JT.ANY
                ElemForm.BIGUINT64 -> if (i.b == 1) JT.U64 else JT.ANY
                else -> intKind
            }
            JsIr.ELEM_KEY -> kinds.of(inp[1]).let { if (JT.isNum(it)) it else JT.NUM }
            // (a number stays the key it is)
            Op.TO_KEY_FOR_BASE -> kinds.of(inp[1]).let { if (JT.isNum(it)) it else JT.ANY }
            Op.PUT_ELEM -> {
                val k = kinds.of(inp[1])
                val v = kinds.of(inp[2])
                if (elems && JT.isNum(k) && JT.isNum(v)) v else JT.ANY
            }
            else -> JT.ANY
        }
    }

    /** As TypeAnalysis.unaryResult. */
    fun unaryResult(op: Int, t: Byte): Byte = when {
        !JT.isNum(t) -> JT.ANY
        op == Op.BNOT -> intKind
        op == Op.TO_NUMERIC -> t
        else -> JT.NUM // -0 is -0, and ++ / -- can leave the int32 range
    }

    override fun initial(em: Emit, kind: Byte) {
        val r = rep(kind)
        if (r == Rep.OBJECT) (em as JsEmit).pushUndefined() else r.zero(em.mv)
    }

    override fun convert(em: Emit, from: Byte, to: Byte) = (em as JsEmit).convert(from, to)

    override fun osrCode(kind: Byte): Char = when (kind) {
        JT.NUM -> 'N'
        JT.INT -> 'I'
        JT.BOOL -> 'B'
        JT.S64 -> 'S'
        JT.U64 -> 'U'
        else -> '.'
    }

    /**
     * For JitRt.osrKinds: the kind (1 a number, 2 an int32, 3 a boolean, 4 a BigInt that is a long, 5 one that is an unsigned
     * long, 6 one of any size, 0 any) and below it what is assumed of the value
     * ([KnownValues.assumed]), above 0x1000; '.' where nothing is.
     */
    override fun osrCode(v: Value): Char {
        val kind = when (v.kind) {
            JT.NUM -> 1
            JT.INT -> 2
            JT.BOOL -> 3
            JT.S64 -> 4
            JT.U64 -> 5
            else -> if (JsIr.isBigInt(v)) 6 else 0
        }
        val assumed = KnownValues.assumed(v)
        return if (kind == 0 && assumed == KnownValues.ALL) '.' else (0x1000 or (kind shl 8) or assumed).toChar()
    }

    /** (a string as the java.lang.String the code has it as: the interpreter's may be a rope) */
    override fun osrRead(em: Emit, v: Value) {
        if (JsIr.isString(v)) em.rt("slotString", "([Ljava/lang/Object;I)Ljava/lang/Object;") else osrRead(em, v.kind)
    }

    override fun osrCheck(em: Emit, kinds: String) {
        em.mv.visitLdcInsn(kinds)
        em.rt("osrKinds", "([Ljava/lang/Object;Ljava/lang/String;)Z")
    }

    override fun osrRead(em: Emit, kind: Byte) {
        when (kind) {
            JT.NUM -> em.rt("slotNum", "([Ljava/lang/Object;I)D")
            JT.INT -> em.rt("slotInt", "([Ljava/lang/Object;I)I")
            JT.BOOL -> em.rt("slotBool", "([Ljava/lang/Object;I)Z")
            JT.S64, JT.U64 -> em.rt("slotBits", "([Ljava/lang/Object;I)J")
            else -> em.mv.visitInsn(org.objectweb.asm.Opcodes.AALOAD)
        }
    }

    override fun resumeKind(kind: Byte): Byte = if (kind == JT.NUM || kind == JT.INT || kind == JT.BOOL) kind else JT.ANY

    override fun resumed(em: Emit, kind: Byte, slot: Int, other: org.objectweb.asm.Label) {
        val mv = em.mv
        val box = if (kind == JT.BOOL) "java/lang/Boolean" else "java/lang/Double"
        mv.visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, slot)
        mv.visitTypeInsn(org.objectweb.asm.Opcodes.INSTANCEOF, box)
        mv.visitJumpInsn(org.objectweb.asm.Opcodes.IFEQ, other)
        fun value() {
            mv.visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, slot)
            mv.visitTypeInsn(org.objectweb.asm.Opcodes.CHECKCAST, box)
            if (kind == JT.BOOL) mv.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKEVIRTUAL, box, "booleanValue", "()Z", false)
            else mv.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKEVIRTUAL, box, "doubleValue", "()D", false)
        }
        if (kind == JT.INT) {
            value()
            em.rt("isInt32", "(D)Z")
            mv.visitJumpInsn(org.objectweb.asm.Opcodes.IFEQ, other)
        }
        value()
        if (kind == JT.INT) mv.visitInsn(org.objectweb.asm.Opcodes.D2I)
    }

    override fun name(kind: Byte): String = when (kind) {
        JT.NUM -> " :num"
        JT.INT -> " :int"
        JT.BOOL -> " :bool"
        JT.S64 -> " :s64"
        JT.U64 -> " :u64"
        else -> ""
    }

    companion object {
        private val all = Array(4) { JsKinds(it and 1 != 0, it and 2 != 0) }

        /** The kinds with or without int32s ([ints]) and unboxed element stores ([elems]). */
        fun of(ints: Boolean, elems: Boolean): JsKinds = all[(if (ints) 1 else 0) or (if (elems) 2 else 0)]
    }
}
