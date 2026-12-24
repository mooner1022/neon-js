package dev.mooner.neonjs.jit

import dev.mooner.neonjs.compiler.Op
import dev.mooner.neonjs.runtime.Env
import dev.mooner.neonjs.runtime.JSObject
import dev.mooner.neonjs.runtime.NotFound
import dev.mooner.neonjs.runtime.Undefined
import dev.mooner.neonjs.vm.Frame
import dev.mooner.neonjs.vm.Interpreter
import dev.mooner.neonjs.vm.JSClosure
import java.util.concurrent.atomic.AtomicLong

/**
 * Deoptimization (docs/OPTIMIZING_TIER.md, "Deoptimization"): compiled code leaves an activation to the interpreter in
 * the middle of its function, at an exit, with the interpreter state of every frame live there.
 *
 * The frame compiled code runs becomes an interpreted frame in place (it keeps its identity, which error objects,
 * frame chains and the agent's top frame hold). A call compiled inlined that is live at the exit becomes a frame of
 * its own: the innermost runs first, its result goes on its caller's operand stack and the caller continues after the
 * CALL; an exception it throws is thrown in the caller at the CALL, through the caller's handlers. A construction (at a
 * NEW, or a parent's at a SUPER_CALL) is resumed as one: the frame's `new.target` is the constructor (a derived
 * class's at a SUPER_CALL has the caller's), and the result is `this` unless the body returned an object (a derived
 * constructor's: its DERIVED_RETURN's, checked).
 */
object Deopt {
    /**
     * A call compiled inlined, live at an exit: the closure called, its `this` (bound as the call bound it), arguments
     * and environment, and its state: at [pc] with [values] (registers, then the operand stack), or, with [inner],
     * at the CALL at [pc] with [values] below that call's operands. [tail]: a tail call, whose caller's frame would not
     * be there in the interpreter: it waits after the call, for a trace of the stack (Rt.replaced).
     */
    class Inlined(
        @JvmField val fn: JSClosure,
        @JvmField val thisValue: Any?,
        @JvmField val args: Array<Any?>,
        @JvmField val env: Env?,
        @JvmField val pc: Int,
        @JvmField val values: Array<Any?>,
        @JvmField val inner: Inlined?,
        @JvmField val tail: Boolean = false,
    )

    /** Exits taken, and those inside calls compiled inlined; loops moved to a later version of their code (VmDeopt). */
    @JvmField val count = AtomicLong()
    @JvmField val inlinedCount = AtomicLong()
    @JvmField val tierUps: AtomicLong = VmDeopt.tierUps

    /**
     * Continues [f], the frame of an activation of compiled code, in the interpreter: at [pc] with [values] (registers,
     * then the operand stack), or, with [inner], after the CALL at [pc] (with [values] below its operands) once the call
     * [inner] completed. Returns the frame's result; when the code was given [f] interpreted (on-stack replacement), it
     * returns [JitRt.DEOPTED] instead and the interpreter that called it continues the frame, so that a loop entering
     * compiled code and leaving it again does not nest interpreters.
     *
     * The call of this method must lie outside every exception range of the compiled method: the interpreter runs the
     * frame's handlers on what the rest of the function throws.
     */
    @JvmStatic
    fun resume(f: Frame, pc: Int, values: Array<Any?>, inner: Inlined?): Any? {
        count.incrementAndGet()
        val entered = !f.isCompiled
        // the calls compiled code ran inlined in the frame end here: they get frames of their own (finishCall)
        f.inlined = 0
        VmDeopt.write(f, values)
        f.pc = pc
        if (inner != null) {
            inlinedCount.incrementAndGet()
            f.deoptCall = inner
            // the frame is the agent's top frame already (compiled code or the interpreter runs it)
            finishCall(f)
        }
        return if (entered) JitRt.DEOPTED else Interpreter.run(f)
    }

    /**
     * Completes the call [f] waits for ([Frame.deoptCall]) at its CALL (or the access a getter or a setter is called for)
     * at [Frame.pc]: the callee runs in the
     * interpreter as a frame of its own, then its result is pushed and [f] is after the CALL, or the exception it threw
     * is [f]'s pending throw at the CALL. [f] is the agent's top frame.
     */
    @JvmStatic
    fun finishCall(f: Frame) {
        val c = f.deoptCall as Inlined
        f.deoptCall = null
        val callPc = f.pc
        try {
            // a construction's new.target: the constructor at a NEW; at a super() what a derived parent's record has
            // (SITE_SUPER; a base constructor inlined does not read it)
            val op = f.code.code[callPc]
            if (c.tail) f.pc = callPc + Op.length(f.code.code, callPc)
            val r = call(c, if (op == Op.NEW || op == Op.NEW_SPREAD) c.fn else if (op == Op.SUPER_CALL || op == Op.SUPER_CALL_SPREAD) superTarget(c) else null)
            if (op == Op.ITER_STEP) {
                // (an iterator's next: the step goes on with the result, as Iteration.stepInLoop does)
                val v = JitRt.iterResultStep(f.slots[f.code.code[callPc + 1]], r)
                if (v === NotFound) {
                    f.pc = f.code.code[callPc + 2]
                    return
                }
                f.slots[f.sp++] = v
            }
            // (a setter's result is nothing: the value assigned is on the stack already)
            else if (op != Op.PUT_PROP) f.slots[f.sp++] = r
        } catch (t: Throwable) {
            f.pendingThrow = t
            f.throwPc = callPc
        }
        f.pc = callPc + Op.length(f.code.code, callPc)
    }

    /** new.target of the parent's constructor [c] at a super(). */
    private fun superTarget(c: Inlined): Any? = if (c.fn.code.flags and dev.mooner.neonjs.compiler.CodeBlock.DERIVED != 0) c.thisValue else c.fn

    /** Runs the call [c] in the interpreter: a construction for [newTarget] where there is one. */
    private fun call(c: Inlined, newTarget: Any?): Any? {
        val fn = c.fn
        val derived = newTarget != null && fn.code.flags and dev.mooner.neonjs.compiler.CodeBlock.DERIVED != 0
        val g = Frame(fn, fn.code, fn.realm, if (derived) Undefined else c.thisValue, c.args, newTarget ?: Undefined, c.env, null)
        VmDeopt.write(g, c.values)
        g.pc = c.pc
        // a call of its own completes once the frame is on the agent's frame chain (Interpreter.run)
        if (c.inner != null) g.deoptCall = c.inner
        val r0 = Interpreter.execute(g, null)
        val r = if (r0 === Interpreter.TAIL) Interpreter.callTail(g.realm.agent) else r0
        // (as Interpreter.constructClosure: a derived constructor's result with its checks, else `this` unless the
        // body returned an object)
        return if (newTarget == null) r
        else if (derived) Interpreter.derivedResult(r)
        else r as? JSObject ?: c.thisValue
    }
}
