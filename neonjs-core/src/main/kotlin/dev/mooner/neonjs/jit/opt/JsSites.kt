package dev.mooner.neonjs.jit.opt

/**
 * JavaScript's frame of a call compiled inlined ([InlineSite.frame]): the closure called, `this` as the call binds it
 * (undefined where the callee does not read it), the arguments, the environment; and whether the call is a construction
 * (`new`: `this` is the object made for it, JsIr.NEW_THIS, and the result that unless the body returns an object).
 */
internal const val SITE_CONSTRUCT = 1
/**
 * With [SITE_CONSTRUCT]: the construction of a derived class's constructor. Its `this` is what its super() gives, kept
 * in a register of the body ([InlineSite.thisValue] is undefined), and its result is its DERIVED_RETURN's
 * (JsIr.DERIVED_RESULT).
 */
internal const val SITE_DERIVED = 2
/** A tail call: the body takes the caller's place in a trace of the stack (Rt.replaced). */
internal const val SITE_TAIL = 4

internal fun jsFrame(fn: Value, thisValue: Value, args: Array<Value>, env: Value): Array<Value> = arrayOf(fn, thisValue, *args, env)

internal val InlineSite.fn: Value get() = frame[0]
internal val InlineSite.thisValue: Value get() = frame[1]
internal val InlineSite.args: Array<Value> get() = frame.copyOfRange(2, frame.size - 1)
internal val InlineSite.env: Value get() = frame[frame.size - 1]
internal val InlineSite.construct: Boolean get() = flags and SITE_CONSTRUCT != 0
/** Whether the body is a builtin's bytecode ([HostedSite]): the frame has no record of the call, as of any builtin's. */
internal val InlineSite.hosted: Boolean get() = code.flags and dev.mooner.neonjs.compiler.CodeBlock.HOSTED != 0
/** This site, or the innermost around it that the frame has a record of; null: the function compiled itself. */
internal fun InlineSite?.shown(): InlineSite? {
    var s = this
    while (s != null && s.hosted) s = s.parent
    return s
}

/** How many calls the frame records in code of this one (Frame.inlineFn and those before it). */
internal fun InlineSite?.records(): Int {
    var n = 0
    var s = shown()
    while (s != null) {
        n++
        s = s.parent.shown()
    }
    return n
}
/** The pc, in the code of [shown], of what is at [pc] in this site's: where a stack trace has it. */
internal fun InlineSite?.shownPc(pc: Int): Int {
    var s = this
    var at = pc
    while (s != null && s.hosted) {
        at = s.callPc
        s = s.parent
    }
    return at
}
internal val InlineSite.derived: Boolean get() = flags and SITE_DERIVED != 0
