package dev.mooner.neonjs.jit.opt

/**
 * Copies of exits' states, and of the records of the calls compiled inlined that they are in, with other values in place of
 * some: one copy for each content, for exits alike share their code.
 */
class StateCopies {
    private val states = HashMap<List<Any?>, FrameState>()
    private val sites = HashMap<List<Any?>, InlineSite>()

    /** [s] with [map]'s value in place of each; [s] itself where that changes none. */
    fun state(s: FrameState, map: (Value) -> Value): FrameState {
        val site = s.site?.let { site(it, map) }
        val values = Array(s.values.size) { map(s.values[it]) }
        if (site === s.site && values.indices.all { values[it] === s.values[it] }) return s
        return states.getOrPut(listOf(s.pc, site, *values)) { FrameState(s.pc, values, site) }
    }

    fun site(s: InlineSite, map: (Value) -> Value): InlineSite {
        val parent = s.parent?.let { site(it, map) }
        val caller = state(s.callerState, map)
        val frame = Array(s.frame.size) { map(s.frame[it]) }
        if (parent === s.parent && caller === s.callerState && frame.indices.all { frame[it] === s.frame[it] }) return s
        return sites.getOrPut(listOf(s, parent, caller, *frame)) {
            InlineSite(parent, s.code, s.callPc, caller, frame, s.flags).also {
                it.quiet = s.quiet
                it.hidden = s.hidden
            }
        }
    }
}
