package dev.mooner.neonwasm

import dev.mooner.neonjs.compiler.CodeUnit
import dev.mooner.neonjs.jit.VmRt
import dev.mooner.neonjs.jit.opt.T2Code
import dev.mooner.neonjs.runtime.VmAgent
import dev.mooner.neonjs.vm.VmFrame

// Calls between compiled functions: the arguments are JVM parameters and the result is the JVM call's, with nothing on
// the value stack and no frame made. A function whose type allows it ([FuncType.direct]) and whose code is one method has
// that code in `callN` (N the slots of its parameters). A number is a
// `long`, as in the interpreter's slots: an i32 or an f32 by its low 32 bits, a float by its bits. So one method per
// number of parameters serves every type, and a call_indirect's callee needs no adapter.
//
// A call site calls `link.entry.callN(env, fp, ...)`: [WasmLink] is the function's, for all instances of its module, and
// its entry is the compiled code, or, while there is none (or none that can be called so), a [WasmStub] that passes the
// arguments on the value stack as the interpreter's calls do. The other way round, the interpreter calls such code by
// WasmRt.enter. `fp` is where the callee's frame would start on the value stack: code that calls in the interpreter's way
// writes its arguments there, above whatever the callers have on it.

/**
 * What a function's code runs in: its instance and the context running it, with what the code reads of the two in one
 * place. An instance has one for its own context ([WasmInstance.env]); code of another context's instance (a function
 * put in a table both see) runs in one made for the pair ([WasmRt.envFor]).
 */
internal class WasmEnv(@JvmField val ctx: WasmContext, @JvmField val instance: WasmInstance) {
    @JvmField val agent: VmAgent = ctx.agent
    /** memory 0, if there is one */
    @JvmField val memory: WasmMemory? = instance.memory
    @JvmField val globals: Array<WasmGlobal> = instance.globals
    @JvmField val funcs: Array<WasmFunction> = instance.funcs
    @JvmField val tables: Array<WasmTable> = instance.tables
    @JvmField val types: Array<FuncType> = instance.module.types
    /** The links of the functions the module defines (function [WasmModule.importedFuncs] first). */
    @JvmField val links: Array<WasmLink> = instance.module.links
    /** What the code accesses the memory's bytes by, where it does so without the JVM's checks ([RawMemory]). */
    @JvmField val raw: Any? = RawMemory.handle()
    /**
     * The interpreted loop the code called next is continued from ([WasmCode.run]): its slots hold the function's locals,
     * its pc the loop's header. Code with loops takes it at its start, and where it is null starts from its parameters.
     */
    @JvmField var resumed: WasmFrame? = null
    /** The last environment made for this context and another's instance ([WasmRt.envFor]). */
    @JvmField var other: WasmEnv? = null
}

/** Where a function's calls go: its compiled code, or what stands for it ([WasmStub]). */
internal class WasmLink(@JvmField var entry: WasmCode)

/**
 * The superclass of the classes of wasm code, compiled ones (WasmDialect.codeClass) and the stand-ins for them. The
 * `callN` a class has is by its [form]; the others are never called, since a call's type is its function's.
 */
internal abstract class WasmCode(data: Array<Any?>, block: CodeUnit) : T2Code(data, block) {
    /**
     * The slots of the parameters of a function whose code is called with them as JVM parameters, and [RESULT] where it
     * has a result; -1 where the code is `run`, called with a frame.
     */
    @JvmField val form: Int = formOf()

    protected open fun formOf(): Int = -1
    open fun call0(e: WasmEnv, fp: Int): Long = throw IllegalStateException()
    open fun call1(e: WasmEnv, fp: Int, a0: Long): Long = throw IllegalStateException()
    open fun call2(e: WasmEnv, fp: Int, a0: Long, a1: Long): Long = throw IllegalStateException()
    open fun call3(e: WasmEnv, fp: Int, a0: Long, a1: Long, a2: Long): Long = throw IllegalStateException()
    open fun call4(e: WasmEnv, fp: Int, a0: Long, a1: Long, a2: Long, a3: Long): Long = throw IllegalStateException()
    open fun call5(e: WasmEnv, fp: Int, a0: Long, a1: Long, a2: Long, a3: Long, a4: Long): Long = throw IllegalStateException()
    open fun call6(e: WasmEnv, fp: Int, a0: Long, a1: Long, a2: Long, a3: Long, a4: Long, a5: Long): Long = throw IllegalStateException()
    open fun call7(e: WasmEnv, fp: Int, a0: Long, a1: Long, a2: Long, a3: Long, a4: Long, a5: Long, a6: Long): Long = throw IllegalStateException()
    open fun call8(e: WasmEnv, fp: Int, a0: Long, a1: Long, a2: Long, a3: Long, a4: Long, a5: Long, a6: Long, a7: Long): Long = throw IllegalStateException()

    /** The function called with its arguments at [fp] of [e]'s value stack, where its result is left. */
    fun enter(e: WasmEnv, fp: Int) {
        val r = call(e, fp)
        if (form and RESULT != 0) e.ctx.stack[fp] = r
    }

    private fun call(e: WasmEnv, fp: Int): Long {
        val s = e.ctx.stack
        return when (form and SLOTS) {
            0 -> call0(e, fp)
            1 -> call1(e, fp, s[fp])
            2 -> call2(e, fp, s[fp], s[fp + 1])
            3 -> call3(e, fp, s[fp], s[fp + 1], s[fp + 2])
            4 -> call4(e, fp, s[fp], s[fp + 1], s[fp + 2], s[fp + 3])
            5 -> call5(e, fp, s[fp], s[fp + 1], s[fp + 2], s[fp + 3], s[fp + 4])
            6 -> call6(e, fp, s[fp], s[fp + 1], s[fp + 2], s[fp + 3], s[fp + 4], s[fp + 5])
            7 -> call7(e, fp, s[fp], s[fp + 1], s[fp + 2], s[fp + 3], s[fp + 4], s[fp + 5], s[fp + 6])
            else -> call8(e, fp, s[fp], s[fp + 1], s[fp + 2], s[fp + 3], s[fp + 4], s[fp + 5], s[fp + 6], s[fp + 7])
        }
    }

    /**
     * The function gone on with from the loop's header [f] is at, and again as often as a loop leaves the code for that
     * ([WasmRt.reenter]): its result, but where the code has no entry there ([WasmFrame.declined]).
     */
    fun resume(f: WasmFrame): Long {
        val e = f.env
        f.declined = false
        var r: Long
        do {
            f.again = false
            e.resumed = f
            r = try {
                start(e, f.fp)
            } finally {
                // (the code has taken it, unless the thread's stack ran out at the call)
                e.resumed = null
            }
        } while (f.again)
        return r
    }

    /** `callN` for a frame to resume, which takes nothing from the parameters. */
    private fun start(e: WasmEnv, fp: Int): Long = when (form and SLOTS) {
        0 -> call0(e, fp)
        1 -> call1(e, fp, 0)
        2 -> call2(e, fp, 0, 0)
        3 -> call3(e, fp, 0, 0, 0)
        4 -> call4(e, fp, 0, 0, 0, 0)
        5 -> call5(e, fp, 0, 0, 0, 0, 0)
        6 -> call6(e, fp, 0, 0, 0, 0, 0, 0)
        7 -> call7(e, fp, 0, 0, 0, 0, 0, 0, 0)
        else -> call8(e, fp, 0, 0, 0, 0, 0, 0, 0, 0)
    }

    /** (of a class whose code is `callN`: that of a frame, or of one an interpreted loop is continued in) */
    override fun run(f: VmFrame): Any? {
        f as WasmFrame
        if (f.slots === VmFrame.NO_SLOTS) {
            enter(f.env, f.fp)
            return null
        }
        val agent = f.ctx.agent
        val depth = agent.depth
        val r = resume(f)
        if (f.declined) return VmRt.NO_OSR
        if (form and RESULT != 0) f.ctx.stack[f.fp] = r
        // (the interpreted activation counted itself; the code gives back what its own start counts, not run here)
        agent.depth = depth - 1
        return null
    }

    companion object {
        /** Most slots of parameters passed as JVM parameters. */
        const val MAX_SLOTS = 8
        const val RESULT = 0x100
        const val SLOTS = 0xFF
        /**
         * The largest frame of a function called so: a callee's frame starts where its caller's operands end, unchecked
         * (what is stored there is checked, WasmContext.ensure), and is an int's sum of at most as many as the call depth.
         */
        const val MAX_FRAME = 1024
    }
}

/** What a function's calls go to while it has no code to call so: the arguments are put where the interpreter takes them. */
internal abstract class WasmStub(block: CodeUnit) : WasmCode(NO_DATA, block) {
    /** Calls the function with its arguments at [fp] of the value stack, where its results are left. */
    protected abstract fun call(e: WasmEnv, fp: Int)

    private fun room(e: WasmEnv, fp: Int): LongArray {
        e.ctx.ensure(fp + MAX_SLOTS + 1)
        return e.ctx.stack
    }

    private fun go(e: WasmEnv, fp: Int): Long {
        call(e, fp)
        return e.ctx.stack[fp]
    }

    override fun call0(e: WasmEnv, fp: Int): Long {
        room(e, fp)
        return go(e, fp)
    }

    override fun call1(e: WasmEnv, fp: Int, a0: Long): Long {
        val s = room(e, fp)
        s[fp] = a0
        return go(e, fp)
    }

    override fun call2(e: WasmEnv, fp: Int, a0: Long, a1: Long): Long {
        val s = room(e, fp)
        s[fp] = a0
        s[fp + 1] = a1
        return go(e, fp)
    }

    override fun call3(e: WasmEnv, fp: Int, a0: Long, a1: Long, a2: Long): Long {
        val s = room(e, fp)
        s[fp] = a0
        s[fp + 1] = a1
        s[fp + 2] = a2
        return go(e, fp)
    }

    override fun call4(e: WasmEnv, fp: Int, a0: Long, a1: Long, a2: Long, a3: Long): Long {
        val s = room(e, fp)
        s[fp] = a0
        s[fp + 1] = a1
        s[fp + 2] = a2
        s[fp + 3] = a3
        return go(e, fp)
    }

    override fun call5(e: WasmEnv, fp: Int, a0: Long, a1: Long, a2: Long, a3: Long, a4: Long): Long {
        val s = room(e, fp)
        s[fp] = a0
        s[fp + 1] = a1
        s[fp + 2] = a2
        s[fp + 3] = a3
        s[fp + 4] = a4
        return go(e, fp)
    }

    override fun call6(e: WasmEnv, fp: Int, a0: Long, a1: Long, a2: Long, a3: Long, a4: Long, a5: Long): Long {
        val s = room(e, fp)
        s[fp] = a0
        s[fp + 1] = a1
        s[fp + 2] = a2
        s[fp + 3] = a3
        s[fp + 4] = a4
        s[fp + 5] = a5
        return go(e, fp)
    }

    override fun call7(e: WasmEnv, fp: Int, a0: Long, a1: Long, a2: Long, a3: Long, a4: Long, a5: Long, a6: Long): Long {
        val s = room(e, fp)
        s[fp] = a0
        s[fp + 1] = a1
        s[fp + 2] = a2
        s[fp + 3] = a3
        s[fp + 4] = a4
        s[fp + 5] = a5
        s[fp + 6] = a6
        return go(e, fp)
    }

    override fun call8(e: WasmEnv, fp: Int, a0: Long, a1: Long, a2: Long, a3: Long, a4: Long, a5: Long, a6: Long, a7: Long): Long {
        val s = room(e, fp)
        s[fp] = a0
        s[fp + 1] = a1
        s[fp + 2] = a2
        s[fp + 3] = a3
        s[fp + 4] = a4
        s[fp + 5] = a5
        s[fp + 6] = a6
        s[fp + 7] = a7
        return go(e, fp)
    }

    private companion object {
        val NO_DATA = arrayOfNulls<Any?>(0)
    }
}

/** A module's function [index], by the interpreter's calls: interpreted, or in code that is not called with JVM parameters. */
internal class FunctionStub(unit: CodeUnit, private val index: Int) : WasmStub(unit) {
    override fun call(e: WasmEnv, fp: Int) = Interpreter.enter(e.ctx, e.funcs[index] as ModuleFunction, fp)
}

/** A host's function. */
internal class HostStub(private val fn: HostFunction) : WasmStub(HostUnit) {
    override fun call(e: WasmEnv, fp: Int) = e.ctx.callHost(fn, fp, fp + fn.type.paramSlots)
}

/** The code unit of the stubs of the host's functions, which have no code. */
private object HostUnit : CodeUnit("host")
