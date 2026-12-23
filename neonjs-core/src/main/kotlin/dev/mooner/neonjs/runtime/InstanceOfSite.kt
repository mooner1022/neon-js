package dev.mooner.neonjs.runtime

/**
 * An `instanceof` (Op.INSTANCEOF's operand): how its right operand's `Symbol.hasInstance` and `prototype` were found, as
 * a property access's site holds it.
 */
class InstanceOfSite {
    @JvmField val handler = PropSite(JSSymbol.hasInstance)
    @JvmField val prototype = PropSite("prototype")
    /** The handler, where it was Function.prototype's own: which of the realms', so that code can compare it. */
    @JvmField var ordinary: NativeFunction? = null

    companion object {
        /** What Function.prototype[Symbol.hasInstance] runs, in every realm. */
        @JvmField val ORDINARY = NativeImpl { _, t, args, _ -> Ops.ordinaryHasInstance(t, if (args.isEmpty()) Undefined else args[0]) }
    }
}
