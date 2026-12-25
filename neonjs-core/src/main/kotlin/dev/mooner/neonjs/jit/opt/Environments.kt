package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.compiler.Op

/**
 * Environments as values of the graph (docs/OPTIMIZING_TIER.md, "Environments as values"): in a body that enters scopes, the
 * environment is a register of the builder's (GraphBuilder.Body.hidden) and what reads, writes or captures variables takes it
 * as an input. The frame's own is written only where the interpreter goes on: at an exit, at a suspension.
 */
internal object Environments {
    /**
     * Whether a body of [code] is built so: it enters scopes, and nothing in it asks the frame for its environment by
     * another way (names looked up as the code runs, `with`, a direct eval, `arguments` mapped to variables, a debugger).
     */
    fun explicit(code: CodeBlock): Boolean {
        if (code.flags and CodeBlock.HAS_EVAL != 0) return false
        val bc = code.code
        var pc = 0
        var scopes = false
        while (pc < bc.size) {
            when (bc[pc]) {
                Op.PUSH_SCOPE -> scopes = true
                Op.LOAD_NAME, Op.LOAD_NAME_TYPEOF, Op.LOAD_NAME_CALL, Op.STORE_NAME, Op.STORE_NAME_VAR, Op.DELETE_NAME, Op.INIT_NAME,
                Op.RESOLVE_NAME, Op.GET_REF, Op.PUT_REF, Op.INIT_THIS_ENV, Op.INIT_THIS_NAME, Op.PUSH_WITH, Op.CALL_EVAL, Op.CALL_EVAL_SPREAD,
                Op.DECLARE_EVAL, Op.DECLARE_GLOBALS, Op.DEBUGGER -> return false
                Op.CREATE_ARGUMENTS -> if (bc[pc + 1] != 0) return false
            }
            pc += Op.length(bc, pc)
        }
        return scopes
    }

    /** Whether an activation of [code] keeps the environment it starts with: it enters no scope. */
    fun keepsFrames(code: CodeBlock): Boolean {
        val bc = code.code
        var pc = 0
        while (pc < bc.size) {
            when (bc[pc]) {
                Op.PUSH_SCOPE, Op.POP_SCOPE, Op.COPY_SCOPE, Op.SET_ENV, Op.PUSH_WITH, Op.DECLARE_EVAL -> return false
            }
            pc += Op.length(bc, pc)
        }
        return true
    }

    /** Whether [code] ever has another environment than the one it starts with (SET_ENV puts one back that it had). */
    fun changes(code: CodeBlock): Boolean {
        val bc = code.code
        var pc = 0
        while (pc < bc.size) {
            when (bc[pc]) {
                Op.PUSH_SCOPE, Op.POP_SCOPE, Op.COPY_SCOPE, Op.PUSH_WITH, Op.DECLARE_EVAL -> return true
            }
            pc += Op.length(bc, pc)
        }
        return code.flags and CodeBlock.HAS_EVAL != 0
    }

    /** Whether instruction [op] takes the environment ([explicit] bodies). */
    fun reads(op: Int): Boolean = when (op) {
        Op.PUSH_SCOPE, Op.POP_SCOPE, Op.COPY_SCOPE, Op.GET_ENV, Op.LOAD_ENV, Op.LOAD_ENV_TDZ, Op.CHECK_ENV_TDZ, Op.STORE_ENV, Op.LOAD_IMPORT,
        Op.MAKE_CLOSURE, Op.MAKE_METHOD, Op.MAKE_CLASS -> true
        else -> false
    }

    /** Whether constant [k] of [code], a function's code, is an arrow function's. */
    fun arrow(code: CodeBlock, k: Int): Boolean = (code.constants[k] as CodeBlock).flags and CodeBlock.ARROW != 0
}
