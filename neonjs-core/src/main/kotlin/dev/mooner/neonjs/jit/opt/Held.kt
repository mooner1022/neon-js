package dev.mooner.neonjs.jit.opt

/**
 * What is held for the interpreter: by the exits' states and suspensions', the calls compiled inlined (their records
 * and their callers' states, which only exits read); and the values held where no exit makes them ([fixed]: a loop
 * header's registers, which on-stack replacement fills).
 */
internal class Held(g: Graph) {
    private val states = HashSet<FrameState>()
    private val sites = HashSet<InlineSite>()
    private val values = HashSet<Value>()
    val fixed = HashSet<Value>()

    init {
        fun state(s0: FrameState) {
            var s = s0
            while (states.add(s)) {
                values.addAll(s.values)
                s = (s.site ?: return).callerState
            }
        }
        fun site(s0: InlineSite?) {
            var s = s0
            while (s != null && sites.add(s)) {
                values.addAll(s.frame)
                state(s.callerState)
                s = s.parent
            }
        }
        for (b in g.blocks) {
            b.entryRegs?.let { fixed.addAll(it) }
            site(b.site)
            site(b.entrySite)
            for (i in b.insts) i.state?.let {
                state(it)
                site(it.site)
            }
        }
    }

    /** Whether a state or a record holds [v]. */
    fun holds(v: Value) = v in values

    /** What holds a key of [made] for the interpreter holds its value instead. */
    fun replace(made: Map<out Value, Value>) {
        if (made.isEmpty()) return
        for (s in states) for (k in s.values.indices) made[s.values[k]]?.let { s.values[k] = it }
        for (s in sites) s.mapFrame { made[it] ?: it }
    }
}
