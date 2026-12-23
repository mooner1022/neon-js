package dev.mooner.neonwasm

import dev.mooner.neonjs.jit.opt.Block
import dev.mooner.neonjs.jit.opt.Const
import dev.mooner.neonjs.jit.opt.Graph
import dev.mooner.neonjs.jit.opt.GraphBuilder
import dev.mooner.neonjs.jit.opt.Inst
import dev.mooner.neonjs.jit.opt.Ir
import dev.mooner.neonjs.jit.opt.Value

/**
 * A function's graph from its interpreter code ([Code]): the locals are the registers, the operand stack the
 * builder's. The code's branches already name their positions and the heights their values move to, so a branch is a
 * move on the builder's stack and a jump; `local.get`, `local.set`, the constants and `drop` make no instruction.
 *
 * A v128 is two values, as it is two slots of the interpreter's (its low 64 bits and its high 64, `long`s): the code
 * already moves it as two, and a vector instruction is made the instructions that compute the words of its result
 * ([simd]): the i64 instructions where a word is one of them, an access of memory for each word read or written,
 * and for the rest [Op.SIMD]'s instruction, a call of the function of [SimdOps] that computes a word.
 *
 * A branch's test is the comparison before it where there is one ([cond]): `i32.lt_s; br_if` branches on the two
 * operands, and the comparison's 0 or 1 is made only where something else uses it.
 */
internal class WasmBuilder(private val unit: WasmUnit, speculate: Boolean) :
    GraphBuilder(unit, Graph(unit, WasmOps, WasmKinds, null, WasmDialect), stressExits = false, speculate = speculate) {
    private val wasm = unit.wasm
    private val module = unit.module

    override fun unbuildable(): String? = null

    override fun root(): Body = WasmBody()

    /** The function's entry, then its locals: the parameters read from the frame, the others zero. */
    override fun entry(start: Block): Array<Value> {
        add(start, Inst(WasmIr.ENTER, NO_VALUES, 0, 0, 0, -1, -1))
        return Array(wasm.nLocals) { r ->
            val t = unit.localType(r)
            if (r < wasm.nParams) add(start, Inst(WasmIr.PARAM, NO_VALUES, r, 0, t, -1, -1).also { it.hasResult = true })
            else zero(t)
        }
    }

    /** The type an instruction's [Inst.c] names a number of [type] by: a global's v128 is read a word at a time, i64s. */
    private fun word(type: Int): Int = if (type == ValType.V128) ValType.I64 else type

    private fun zero(type: Int): Value = when (type) {
        ValType.I32, ValType.F32 -> Const(0)
        ValType.I64, ValType.F64 -> Const(0L)
        else -> Const(null)
    }

    private inner class WasmBody : Body(unit, null) {
        override fun length(pc: Int): Int = Op.length(bc, pc)

        override fun operand(pc: Int, k: Int): Int = if (bc[pc] != Op.BR_TABLE && k < length(pc)) bc[pc + k] else 0

        override fun targets(pc: Int): IntArray? {
            val next = pc + length(pc)
            return when (bc[pc]) {
                Op.JUMP, Op.BR -> intArrayOf(bc[pc + 1])
                Op.IF, Op.BR_IF_JUMP, Op.BR_IF -> if (bc[pc + 1] == next) intArrayOf(next) else intArrayOf(bc[pc + 1], next)
                Op.BR_TABLE -> {
                    val out = LinkedHashSet<Int>()
                    for (k in 0..bc[pc + 1]) out.add(bc[pc + 2 + 3 * k])
                    out.toIntArray()
                }
                Op.RETURN, Op.RETURN_CALL, Op.RETURN_CALL_INDIRECT, Op.UNREACHABLE -> IntArray(0)
                else -> null
            }
        }

        override fun supported(pc: Int): Boolean = true

        override fun regsRead(pc: Int): IntArray = when (bc[pc]) {
            Op.LOCAL_GET, Op.LOCAL_GET_REF -> intArrayOf(bc[pc + 1])
            else -> NO_REGS
        }

        override fun regWritten(pc: Int): Int = when (bc[pc]) {
            Op.LOCAL_SET, Op.LOCAL_SET_REF, Op.LOCAL_TEE, Op.LOCAL_TEE_REF -> bc[pc + 1]
            else -> -1
        }

        override fun nameAt(pc: Int): String = "0x" + Integer.toHexString(bc[pc])

        /** The top [n] values of the stack, in order, taken off it. */
        private fun At.take(n: Int): Array<Value> {
            val from = stack.size - n
            val out = Array(n) { stack[from + it] }
            repeat(n) { stack.removeAt(stack.size - 1) }
            return out
        }

        /** The state after a branch that moves the top [arity] values to [height] of the frame: the registers, the stack. */
        private fun At.moved(arity: Int, height: Int): Array<Value> {
            val keep = height - nregs
            val from = stack.size - arity
            return Array(nregs + keep + arity) { k ->
                when {
                    k < nregs -> regs[k]!!
                    k < nregs + keep -> stack[k - nregs]
                    else -> stack[from + k - nregs - keep]
                }
            }
        }

        /** An instruction of [inputs] with operands [a], [b] and [c], its result pushed where it has one. */
        private fun At.make(op: Int, inputs: Array<Value>, a: Int, b: Int, c: Int, result: Boolean): Inst {
            val i = add(cur, Inst(op, inputs, a, b, c, pc, stmt))
            i.hasResult = result
            if (result) stack.add(i)
            return i
        }

        /**
         * A conditional branch to [a] where the value on the stack is not zero (zero, [whereZero]: `if`'s jump past
         * its then branch), which gives the stack [takenState] there (null: as it is).
         */
        private fun At.cond(whereZero: Boolean, takenState: (() -> Array<Value>)?): Boolean {
            val c = pop()
            val taken = blockAt[a]!!
            val next = blockAt[pc + len]!!
            if (taken === next) {
                // (a branch to the next instruction moves its values to where they are)
                end()
                goto(cur, next)
                return true
            }
            if (takenState != null) edgeOut[b] = taken to takenState()
            end()
            // the comparison the test is the result of, tested in its place
            val fused = c is Inst && fusable(c.op)
            val inputs = if (fused) (c as Inst).inputs.clone() else arrayOf(c)
            add(cur, Inst(Ir.BRANCH, inputs, if (fused) (c as Inst).op else 0, if (whereZero) 1 else 0, 0, pc, stmt)).targets = listOf(taken, next)
            return true
        }

        override fun buildOp(at: At): Boolean = with(at) {
            when (op) {
                Op.UNREACHABLE -> {
                    add(cur, Inst(Ir.THROW_ERROR, NO_VALUES, 0, 0, 0, pc, stmt))
                    end()
                    return true
                }
                Op.JUMP -> {
                    end()
                    goto(cur, blockAt[a]!!)
                    return true
                }
                Op.BR -> {
                    val state = moved(bb, c)
                    stack.clear()
                    for (k in nregs until state.size) stack.add(state[k])
                    end()
                    goto(cur, blockAt[a]!!)
                    return true
                }
                Op.IF -> return cond(whereZero = true, takenState = null)
                Op.BR_IF_JUMP -> return cond(whereZero = false, takenState = null)
                Op.BR_IF -> return cond(whereZero = false) { moved(bb, c) }
                Op.BR_TABLE -> {
                    brTable(at)
                    return true
                }
                Op.LOOP -> {}
                Op.RETURN -> {
                    add(cur, Inst(WasmIr.LEAVE, take(wasm.nResults), 0, 0, 0, pc, stmt))
                    add(cur, Inst(Ir.RETURN, arrayOf(Const(null)), 0, 0, 0, pc, stmt))
                    end()
                    return true
                }
                Op.RETURN_CALL -> {
                    tailCall(at, module.funcType(a), 0)
                    return true
                }
                Op.RETURN_CALL_INDIRECT -> {
                    tailCall(at, module.types[a], 1)
                    return true
                }
                Op.CALL -> call(at, module.funcType(a), Op.CALL, a, 0, 0)
                Op.CALL_INDIRECT -> call(at, module.types[a], Op.CALL_INDIRECT, a, bb, 1)
                Op.DROP -> pop()
                Op.SELECT, Op.SELECT_REF -> {
                    val c = pop()
                    val y = pop()
                    val x = pop()
                    inst(op, arrayOf(x, y, c), result = true)
                }
                Op.SELECT_V128 -> {
                    val c = pop()
                    val y = take(2)
                    val x = take(2)
                    for (k in 0..1) make(Op.SELECT, arrayOf(x[k], y[k], c), 0, 0, 0, result = true)
                }
                Op.LOCAL_GET, Op.LOCAL_GET_REF -> stack.add(regs[a]!!)
                Op.LOCAL_SET, Op.LOCAL_SET_REF -> regs[a] = pop()
                Op.LOCAL_TEE, Op.LOCAL_TEE_REF -> regs[a] = stack[stack.size - 1]
                Op.GLOBAL_GET -> make(op, NO_VALUES, a, 0, word(module.allGlobals[a].valType), result = true)
                Op.GLOBAL_GET_HI -> make(op, NO_VALUES, a, 0, ValType.I64, result = true)
                Op.GLOBAL_SET_HI -> inst(op, arrayOf(pop()), result = false)
                Op.GLOBAL_GET_REF -> inst(op, NO_VALUES, result = true)
                Op.GLOBAL_SET, Op.GLOBAL_SET_REF -> inst(op, arrayOf(pop()), result = false)
                Op.TABLE_GET -> inst(op, arrayOf(pop()), result = true)
                Op.TABLE_SET -> inst(op, take(2), result = false)
                // (an offset that differs between the class's functions: field Inst.b, from 1, in place of Inst.a)
                in Op.I32_LOAD..Op.I64_LOAD32_U -> slot().let { make(op, arrayOf(pop()), if (it > 0) 0 else a, it, 0, result = true) }
                in Op.I32_STORE..Op.I64_STORE32 -> slot().let { make(op, take(2), if (it > 0) 0 else a, it, 0, result = false) }
                Op.MEMORY_SIZE -> inst(op, NO_VALUES, result = true)
                Op.MEMORY_GROW -> inst(op, arrayOf(pop()), result = true)
                Op.I32_CONST, Op.F32_CONST -> if (slot() > 0) varying(at, ValType.I32) else stack.add(Const(a))
                Op.I64_CONST, Op.F64_CONST -> if (slot() > 0) varying(at, ValType.I64) else stack.add(Const((a.toLong() and 0xFFFFFFFFL) or (bb.toLong() shl 32)))
                Op.REF_NULL -> stack.add(Const(null))
                Op.REF_IS_NULL -> inst(op, arrayOf(pop()), result = true)
                Op.REF_FUNC -> inst(op, NO_VALUES, result = true)
                Op.MEMORY_INIT, Op.MEMORY_COPY, Op.MEMORY_FILL, Op.TABLE_INIT, Op.TABLE_COPY, Op.TABLE_FILL -> inst(op, take(3), result = false)
                Op.DATA_DROP, Op.ELEM_DROP -> inst(op, NO_VALUES, result = false)
                Op.TABLE_GROW -> inst(op, take(2), result = true)
                Op.TABLE_SIZE -> inst(op, NO_VALUES, result = true)
                else -> if (op >= Op.SIMD) simd(at) else inst(op, take(if (Numeric.unary(op)) 1 else 2), result = true)
            }
            false
        }

        /** The field, from 1, of the class for the constant of the instruction (0: it is the same in every function of it). */
        private fun At.slot(): Int = unit.slotAt?.get(pc) ?: 0

        private var varyingIn: Block? = null
        private val varying = HashMap<Pair<Int, Int>, Value>()

        /** The value of the field for the constant of the instruction ([WasmShapes]), of [type]: read once in a block. */
        private fun varying(at: At, type: Int) = with(at) {
            if (varyingIn !== cur) {
                varying.clear()
                varyingIn = cur
            }
            val k = slot() - 1 to type
            varying[k]?.let { stack.add(it) } ?: make(WasmIr.VARYING, NO_VALUES, k.first, 0, type, result = true).also { varying[k] = it }
        }

        /**
         * A call of a function of type [t]: its arguments (and [extra] operands after them: `call_indirect`'s element)
         * are the instruction's inputs, passed as JVM parameters where the type allows it ([FuncType.direct]). Where it
         * does not, they are written to the frame at the height the interpreter has them at, and the results are read
         * from there after the call.
         */
        private fun call(at: At, t: FuncType, op: Int, a: Int, b: Int, extra: Int) = with(at) {
            val inputs = take(t.paramSlots + extra)
            val base = nregs + stack.size
            if (t.direct && b < 1 shl 23) {
                val result = if (t.resultSlots == 0) 0 else t.resultSlotTypes[0]
                val defined = a - module.importedFuncs
                when {
                    op == Op.CALL_INDIRECT -> make(WasmIr.CALL_ELEMENT, inputs, a, (b shl 8) or result, base, result != 0)
                    defined >= 0 -> make(WasmIr.CALL, inputs, defined, result, base, result != 0)
                    else -> make(WasmIr.CALL_IMPORT, inputs, a, result, base, result != 0)
                }
                return@with
            }
            make(op, inputs, a, b, base, result = false)
            for ((k, r) in t.resultSlotTypes.withIndex()) make(WasmIr.RESULT, NO_VALUES, base + k, 0, r, result = true)
        }

        /**
         * A tail call of a function of type [t]: the instruction's inputs are the arguments (and [extra] operands
         * after them), its result the function called, which the code returns in place of a result of its own.
         */
        private fun tailCall(at: At, t: FuncType, extra: Int) = with(at) {
            val callee = add(cur, Inst(op, take(t.paramSlots + extra), a, bb, 0, pc, stmt))
            callee.hasResult = true
            add(cur, Inst(Ir.RETURN, arrayOf(callee), 0, 0, 0, pc, stmt))
            end()
        }

        // ------------------------------------------------------------------ the vector instructions

        /** An instruction of the graph with a result, which the caller pushes where it is one of the stack's. */
        private fun At.value(op: Int, a: Int, vararg inputs: Value): Value {
            val i = add(cur, Inst(op, arrayOf(*inputs), a, 0, 0, pc, stmt))
            i.hasResult = true
            return i
        }

        /** Numeric instruction [op] of the i64s (0x79 to 0xC4) on [inputs]. */
        private fun At.num(op: Int, vararg inputs: Value): Value = value(op, 0, *inputs)

        /** The high 32 bits of [w], as an i32 held in a long. */
        private fun At.high(w: Value): Value = num(I64_SHR_U, w, Const(32L))

        /** [w] with the lane of [bits] bits at bit [at] replaced by the low bits of [x]. */
        private fun At.replaced(w: Value, at: Int, bits: Int, x: Value): Value {
            if (bits == 64) return x
            val mask = (1L shl bits) - 1
            val lane = num(I64_AND, x, Const(mask))
            return num(I64_OR, num(I64_AND, w, Const((mask shl at).inv())), if (at == 0) lane else num(I64_SHL, lane, Const(at.toLong())))
        }

        /** A word read from memory at the address [addr] and [off]: `load`'s instruction [op]. */
        private fun At.read(op: Int, addr: Value, off: Int): Value = value(op, off, addr)

        /**
         * A vector instruction ([Simd]'s kinds): the words of its result pushed, the low one first. Where a word is
         * what an i64 instruction computes of the operands' words (the bits' instructions, the i64x2 and f64x2
         * arithmetic), it is that instruction; where it is not, it is [op]'s own instruction, whose inputs are the
         * arguments of the function of [SimdOps] that computes it ([Simd.NAME], [Simd.descriptor]): a long is taken
         * for an int by its low 32 bits, so half a word is the word, or the word shifted.
         */
        private fun simd(at: At) = with(at) {
            val sub = op - Op.SIMD
            val bits = Simd.LANE[sub].toInt()
            /** A word by the instruction's function of [SimdOps]. */
            fun call(vararg inputs: Value): Value = value(op, 0, *inputs)
            fun one(x: Value): Value = when (val scalar = UNARY64[sub]) {
                0 -> call(x)
                NOT -> num(I64_XOR, x, Const(-1L))
                NEG -> num(I64_SUB, Const(0L), x)
                else -> num(scalar, x)
            }
            fun two(x: Value, y: Value): Value = when (val scalar = BINARY64[sub]) {
                0 -> call(x, y)
                ANDNOT -> num(I64_AND, x, num(I64_XOR, y, Const(-1L)))
                else -> num(scalar, x, y)
            }
            /** The two words of the function of the two halves of [w]. */
            fun halves(w: Value) {
                val scalar = HALF64[sub]
                val h = high(w)
                stack.add(if (scalar == 0) call(w) else num(scalar, w))
                stack.add(if (scalar == 0) call(h) else num(scalar, h))
            }
            when (Simd.KIND[sub].toInt()) {
                Simd.CONST -> {
                    stack.add(Const((bc[pc + 1].toLong() and M32) or (bc[pc + 2].toLong() shl 32)))
                    stack.add(Const((bc[pc + 3].toLong() and M32) or (bc[pc + 4].toLong() shl 32)))
                }
                Simd.W1 -> {
                    val x = take(2)
                    stack.add(one(x[0]))
                    stack.add(one(x[1]))
                }
                Simd.W2 -> {
                    val y = take(2)
                    val x = take(2)
                    stack.add(two(x[0], y[0]))
                    stack.add(two(x[1], y[1]))
                }
                Simd.BITSELECT -> {
                    val c = take(2)
                    val y = take(2)
                    val x = take(2)
                    for (k in 0..1) {
                        stack.add(num(I64_OR, num(I64_AND, x[k], c[k]), num(I64_AND, y[k], num(I64_XOR, c[k], Const(-1L)))))
                    }
                }
                Simd.TEST -> {
                    val x = take(2)
                    // (v128.any_true as the comparison a branch can test in its place)
                    stack.add(if (sub == ANY_TRUE) num(I64_NE, num(I64_OR, x[0], x[1]), Const(0L)) else call(x[0], x[1]))
                }
                Simd.SHIFT -> {
                    val n = pop()
                    val x = take(2)
                    val scalar = BINARY64[sub]
                    for (k in 0..1) stack.add(if (scalar == 0) call(x[k], n) else num(scalar, x[k], n))
                }
                Simd.SPLAT -> {
                    val x = pop()
                    val w = if (bits == 64) x else call(x)
                    stack.add(w)
                    stack.add(w)
                }
                Simd.EXTRACT -> {
                    val x = take(2)
                    val lane = a * bits
                    val w = x[lane ushr 6]
                    val shifted = if (lane and 63 == 0) w else num(I64_SHR_U, w, Const((lane and 63).toLong()))
                    stack.add(when (sub) {
                        0x15 -> num(I32_EXTEND8_S, shifted)
                        0x16 -> num(I32_AND, shifted, Const(0xFF))
                        0x18 -> num(I32_EXTEND16_S, shifted)
                        0x19 -> num(I32_AND, shifted, Const(0xFFFF))
                        // (32 bits: an i32 or an f32 held in a long; 64: the word)
                        else -> shifted
                    })
                }
                Simd.REPLACE -> {
                    val v = pop()
                    val x = take(2)
                    val lane = a * bits
                    x[lane ushr 6] = replaced(x[lane ushr 6], lane and 63, bits, v)
                    stack.add(x[0])
                    stack.add(x[1])
                }
                Simd.LOW, Simd.HIGH -> {
                    val x = take(2)
                    halves(x[if (Simd.KIND[sub].toInt() == Simd.LOW) 0 else 1])
                }
                Simd.ZERO2 -> {
                    val x = take(2)
                    stack.add(call(x[0], x[1]))
                    stack.add(Const(0L))
                }
                Simd.NARROW -> {
                    val y = take(2)
                    val x = take(2)
                    stack.add(call(x[0], x[1]))
                    stack.add(call(y[0], y[1]))
                }
                Simd.MUL_LOW, Simd.MUL_HIGH -> {
                    val k = if (Simd.KIND[sub].toInt() == Simd.MUL_LOW) 0 else 1
                    val y = take(2)[k]
                    val x = take(2)[k]
                    stack.add(call(x, y))
                    stack.add(call(high(x), high(y)))
                }
                Simd.SWIZZLE -> {
                    val s = take(2)
                    val x = take(2)
                    stack.add(call(x[0], x[1], s[0]))
                    stack.add(call(x[0], x[1], s[1]))
                }
                Simd.SHUFFLE -> {
                    val y = take(2)
                    val x = take(2)
                    val words = arrayOf(x[0], x[1], y[0], y[1])
                    for (k in 0..1) {
                        val idx = (bc[pc + 1 + 2 * k].toLong() and M32) or (bc[pc + 2 + 2 * k].toLong() shl 32)
                        // (a word of the result that is a word of an operand, as where 64-bit lanes are shuffled)
                        val whole = (0..3).firstOrNull { idx == 0x0706050403020100L + it * 0x0808080808080808L }
                        stack.add(if (whole != null) words[whole] else call(x[0], x[1], y[0], y[1], Const(idx)))
                    }
                }
                // ---- memory: the words read and written by the i64s' loads and stores
                Simd.LOAD -> {
                    val addr = pop()
                    if (past(a)) {
                        // (no address and this offset are in a memory: the access that traps)
                        val w = read(Op.I64_LOAD, addr, a)
                        stack.add(w)
                        stack.add(w)
                    } else {
                        stack.add(read(Op.I64_LOAD, addr, a))
                        stack.add(read(Op.I64_LOAD, addr, a + 8))
                    }
                }
                Simd.LOAD_EXT -> halves(read(Op.I64_LOAD, pop(), a))
                Simd.LOAD_SPLAT -> {
                    val addr = pop()
                    val w = when (bits) {
                        8 -> call(read(Op.I32_LOAD8_U, addr, a))
                        16 -> call(read(Op.I32_LOAD16_U, addr, a))
                        32 -> call(read(Op.I32_LOAD, addr, a))
                        else -> read(Op.I64_LOAD, addr, a)
                    }
                    stack.add(w)
                    stack.add(w)
                }
                Simd.LOAD_ZERO -> {
                    stack.add(read(if (bits == 32) Op.I64_LOAD32_U else Op.I64_LOAD, pop(), a))
                    stack.add(Const(0L))
                }
                Simd.STORE -> {
                    val x = take(2)
                    val addr = pop()
                    if (past(a)) add(cur, Inst(Op.I64_STORE, arrayOf(addr, x[0]), a, 0, 0, pc, stmt))
                    else {
                        // the high word first: where it is in the memory the low one is, so a trap has written nothing
                        add(cur, Inst(Op.I64_STORE, arrayOf(addr, x[1]), a + 8, 0, 0, pc, stmt))
                        add(cur, Inst(Op.I64_STORE, arrayOf(addr, x[0]), a, 0, 0, pc, stmt))
                    }
                }
                Simd.LOAD_LANE -> {
                    val x = take(2)
                    val v = read(when (bits) {
                        8 -> Op.I64_LOAD8_U
                        16 -> Op.I64_LOAD16_U
                        32 -> Op.I64_LOAD32_U
                        else -> Op.I64_LOAD
                    }, pop(), a)
                    val lane = bb * bits
                    x[lane ushr 6] = replaced(x[lane ushr 6], lane and 63, bits, v)
                    stack.add(x[0])
                    stack.add(x[1])
                }
                Simd.STORE_LANE -> {
                    val x = take(2)
                    val addr = pop()
                    val lane = bb * bits
                    val w = x[lane ushr 6]
                    val v = if (lane and 63 == 0) w else num(I64_SHR_U, w, Const((lane and 63).toLong()))
                    add(cur, Inst(when (bits) {
                        8 -> Op.I64_STORE8
                        16 -> Op.I64_STORE16
                        32 -> Op.I64_STORE32
                        else -> Op.I64_STORE
                    }, arrayOf(addr, v), a, 0, 0, pc, stmt))
                }
                else -> throw IllegalStateException("simd opcode $sub")
            }
        }

        /**
         * `br_table`: a SWITCH whose targets are blocks of their own, one for each (position, values moved) the table
         * names, which jump on to the position with the stack as that branch leaves it. Two labels may be the same
         * position with different values moved, and an edge of the graph has one state.
         */
        private fun brTable(at: At) = with(at) {
            val index = pop()
            val n = bc[pc + 1]
            val made = LinkedHashMap<Triple<Int, Int, Int>, Block>()
            val targets = ArrayList<Block>(n + 1)
            for (k in 0..n) {
                val e = pc + 2 + 3 * k
                val key = Triple(bc[e], bc[e + 1], bc[e + 2])
                val t = made.getOrPut(key) {
                    val t = newBlock(pc, site)
                    val state = moved(key.second, key.third)
                    stateOut[t] = state
                    depthOut[t] = state.size - nregs
                    goto(t, blockAt[key.first]!!)
                    t
                }
                // (a predecessor as often as the table names it)
                t.preds.add(cur)
                targets.add(t)
            }
            end()
            // the positions' predecessors are those blocks, in place of this one
            for (tpc in made.keys.map { it.first }.distinct()) {
                val preds = blockAt[tpc]!!.preds
                val k = preds.indexOf(b)
                preds.removeAt(k)
                preds.addAll(k, made.filterKeys { it.first == tpc }.values)
            }
            add(cur, Inst(Ir.SWITCH, arrayOf(index), 0, 0, 0, pc, stmt)).targets = targets
        }
    }

    companion object {
        private val NO_REGS = IntArray(0)

        /** Whether [op] is a comparison a branch can test in place of its result: the integers'. */
        fun fusable(op: Int): Boolean = op in 0x45..0x5A

        private const val M32 = 0xFFFFFFFFL

        /** Whether offset [off] (unsigned) and 8 are past 32 bits: an access of 16 bytes there is in no memory. */
        private fun past(off: Int): Boolean = (off.toLong() and M32) + 8 > M32

        // the numeric instructions the vector instructions' words are made of
        private const val I64_NE = 0x52
        private const val I32_AND = 0x71
        private const val I64_SUB = 0x7D
        private const val I64_AND = 0x83
        private const val I64_OR = 0x84
        private const val I64_XOR = 0x85
        private const val I64_SHL = 0x86
        private const val I64_SHR_U = 0x88
        private const val I32_EXTEND8_S = 0xC0
        private const val I32_EXTEND16_S = 0xC1
        private const val ANY_TRUE = 0x53
        // (what is no numeric instruction, but a few of them)
        private const val NOT = -1
        private const val NEG = -2
        private const val ANDNOT = -3

        /** By 0xFD opcode: the i64 instruction that is a word of a one-operand vector instruction (0: none). */
        private val UNARY64 = IntArray(256).also { u ->
            u[0x4D] = NOT
            u[0xC1] = NEG
            // f64x2: abs, neg, sqrt, ceil, floor, trunc, nearest
            u[0xEC] = 0x99; u[0xED] = 0x9A; u[0xEF] = 0x9F; u[0x74] = 0x9B; u[0x75] = 0x9C; u[0x7A] = 0x9D; u[0x94] = 0x9E
        }

        /** By 0xFD opcode: the i64 instruction that is a word of a two-operand vector instruction, or of a shift. */
        private val BINARY64 = IntArray(256).also { b ->
            b[0x4E] = I64_AND; b[0x4F] = ANDNOT; b[0x50] = I64_OR; b[0x51] = I64_XOR
            // i64x2: add, sub, mul; shl, shr_s, shr_u
            b[0xCE] = 0x7C; b[0xD1] = I64_SUB; b[0xD5] = 0x7E
            b[0xCB] = I64_SHL; b[0xCC] = 0x87; b[0xCD] = I64_SHR_U
            // f64x2: add, sub, mul, div, min, max
            b[0xF0] = 0xA0; b[0xF1] = 0xA1; b[0xF2] = 0xA2; b[0xF3] = 0xA3; b[0xF4] = 0xA4; b[0xF5] = 0xA5
        }

        /** By 0xFD opcode: the instruction of an i32 that is a word of a vector instruction on half a word. */
        private val HALF64 = IntArray(256).also { h ->
            // i64x2.extend_{low,high}_i32x4_{s,u} (and the load of 32x2), f64x2.promote_low_f32x4, f64x2.convert_low_i32x4_{s,u}
            h[0xC7] = 0xAC; h[0xC8] = 0xAC; h[0x05] = 0xAC
            h[0xC9] = 0xAD; h[0xCA] = 0xAD; h[0x06] = 0xAD
            h[0x5F] = 0xBB; h[0xFE] = 0xB7; h[0xFF] = 0xB8
        }
    }
}
