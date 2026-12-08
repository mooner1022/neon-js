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
                Op.LOCAL_GET, Op.LOCAL_GET_REF -> stack.add(regs[a]!!)
                Op.LOCAL_SET, Op.LOCAL_SET_REF -> regs[a] = pop()
                Op.LOCAL_TEE, Op.LOCAL_TEE_REF -> regs[a] = stack[stack.size - 1]
                Op.GLOBAL_GET -> make(op, NO_VALUES, a, 0, module.allGlobals[a].valType, result = true)
                Op.GLOBAL_GET_REF -> inst(op, NO_VALUES, result = true)
                Op.GLOBAL_SET, Op.GLOBAL_SET_REF -> inst(op, arrayOf(pop()), result = false)
                Op.TABLE_GET -> inst(op, arrayOf(pop()), result = true)
                Op.TABLE_SET -> inst(op, take(2), result = false)
                in Op.I32_LOAD..Op.I64_LOAD32_U -> inst(op, arrayOf(pop()), result = true)
                in Op.I32_STORE..Op.I64_STORE32 -> inst(op, take(2), result = false)
                Op.MEMORY_SIZE -> inst(op, NO_VALUES, result = true)
                Op.MEMORY_GROW -> inst(op, arrayOf(pop()), result = true)
                Op.I32_CONST, Op.F32_CONST -> stack.add(Const(a))
                Op.I64_CONST, Op.F64_CONST -> stack.add(Const((a.toLong() and 0xFFFFFFFFL) or (bb.toLong() shl 32)))
                Op.REF_NULL -> stack.add(Const(null))
                Op.REF_IS_NULL -> inst(op, arrayOf(pop()), result = true)
                Op.REF_FUNC -> inst(op, NO_VALUES, result = true)
                Op.MEMORY_INIT, Op.MEMORY_COPY, Op.MEMORY_FILL, Op.TABLE_INIT, Op.TABLE_COPY, Op.TABLE_FILL -> inst(op, take(3), result = false)
                Op.DATA_DROP, Op.ELEM_DROP -> inst(op, NO_VALUES, result = false)
                Op.TABLE_GROW -> inst(op, take(2), result = true)
                Op.TABLE_SIZE -> inst(op, NO_VALUES, result = true)
                else -> inst(op, take(if (Numeric.unary(op)) 1 else 2), result = true)
            }
            false
        }

        /**
         * A call of a function of type [t]: its arguments (and [extra] operands after them: `call_indirect`'s element)
         * are the instruction's inputs, written to the frame at the height the interpreter has them at, and its results
         * are read from there after it.
         */
        private fun call(at: At, t: FuncType, op: Int, a: Int, b: Int, extra: Int) = with(at) {
            val inputs = take(t.params.size + extra)
            val base = nregs + stack.size
            make(op, inputs, a, b, base, result = false)
            for ((k, r) in t.results.withIndex()) make(WasmIr.RESULT, NO_VALUES, base + k, 0, r, result = true)
        }

        /**
         * A tail call of a function of type [t]: the instruction's inputs are the arguments (and [extra] operands
         * after them), its result the function called, which the code returns in place of a result of its own.
         */
        private fun tailCall(at: At, t: FuncType, extra: Int) = with(at) {
            val callee = add(cur, Inst(op, take(t.params.size + extra), a, bb, 0, pc, stmt))
            callee.hasResult = true
            add(cur, Inst(Ir.RETURN, arrayOf(callee), 0, 0, 0, pc, stmt))
            end()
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
    }
}
