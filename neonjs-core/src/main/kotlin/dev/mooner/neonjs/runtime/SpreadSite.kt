package dev.mooner.neonjs.runtime

import dev.mooner.neonjs.vm.Rt

/**
 * A spread in an object literal, with the sources it saw. The first thing in the literal (Op.SPREAD_OBJECT), it [create]s
 * the object: of sources of one shape whose own properties are all enumerable data ones with string keys, in the shape those
 * give it. A later one (Op.COPY_DATA_PROPS) [add]s to it. The optimizing tier builds both as a literal of the source's
 * properties (IrBuilder.spreadLiteral).
 */
class SpreadSite {
    /**
     * Of sources of shape [from]: its [keys] in property order and the [slots] of their values; [plain]: such an object is of
     * no class of its own (a shape's objects are of one class), so that it has no properties but these. Of a literal's first
     * spread also the object's shape [to], with prototype children [roots] (as in [ObjectLiteralSite.Made]). Immutable,
     * published with a single write.
     */
    class Copy internal constructor(@JvmField val from: Shape, @JvmField val keys: Array<Any?>, @JvmField val slots: IntArray,
                                    @JvmField val plain: Boolean, @JvmField val roots: Any?, @JvmField val to: Shape?)

    @Volatile var copy: Copy? = null
        private set
    /** How many [copy] there were: from [CHANGES] on the last stays. */
    @JvmField var changes = 0

    fun create(proto: JSObject, src: Any?): JSObject {
        val o = JSObject(proto)
        val shape = shapeOf(src)
        if (shape != null) {
            var c = copy
            if (c == null || c.from !== shape || c.roots !== proto.childShapes) c = learn(src as JSObject, shape, o)
            if (c != null) {
                src as JSObject
                if (c.to === shape && o.startAs(src)) return o
                val slots = c.slots
                o.start(c.to!!, Array(slots.size) { src.at(slots[it]) })
                return o
            }
        }
        Rt.copyDataProperties(o, src, null)
        return o
    }

    fun add(target: JSObject, src: Any?) {
        val shape = shapeOf(src)
        if (shape != null && copy?.from !== shape) learn(src as JSObject, shape, null)
        Rt.copyDataProperties(target, src, null)
    }

    private fun shapeOf(src: Any?): Shape? = if (src is JSObject && src.special and JSObject.SPECIAL_ALL == 0) src.shape else null

    private fun learn(src: JSObject, shape: Shape, o: JSObject?): Copy? {
        if (changes >= CHANGES || !shape.cacheable || !shape.shared) return null
        val e = EnumCache.of(src) ?: return null
        val n = e.keys.size
        if (!e.complete || e.hasAccessor || n == 0 || n > MAX_KEYS) return null
        val to = if (o == null) null else Shape.emptyShapeOf(o)?.appendAll(e.keys.requireNoNulls()) ?: return null
        changes++
        return Copy(shape, e.keys, e.slots, src.javaClass === JSObject::class.java, o?.proto?.childShapes, to).also { copy = it }
    }

    companion object {
        const val CHANGES = 8
        const val MAX_KEYS = 32
    }
}
