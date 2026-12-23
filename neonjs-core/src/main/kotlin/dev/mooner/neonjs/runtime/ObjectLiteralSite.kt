package dev.mooner.neonjs.runtime

/**
 * An object literal whose properties are all `key: value` with static, distinct keys (Op.NEW_OBJECT_LITERAL). The
 * object is created after its values are evaluated, directly in its final shape. That is kept per prototype (shapes belong
 * to one context; code blocks, and so sites, are shared): an immutable record published with a single write.
 */
class ObjectLiteralSite(@JvmField val keys: Array<Any>) {
    /**
     * The shape of the site's objects whose prototype has [roots] as its [JSObject.childShapes]: that of one prototype alone, and
     * with the empty shape of its plain objects in it, which stays.
     */
    class Made internal constructor(@JvmField val roots: Any?, @JvmField val shape: Shape)

    @Volatile var made: Made? = null
        private set

    /** The object `{ keys[0]: values[from], ... }` with [proto]. */
    fun create(proto: JSObject, values: Array<Any?>, from: Int): JSObject {
        val o = JSObject(proto)
        val s = shapeUnder(proto)
        // (`{}`: no map until it has a property)
        if (keys.isEmpty()) return o
        if (s != null) o.start(s, values, from)
        else for (i in keys.indices) o.createDataProperty(keys[i], values[from + i])
        return o
    }

    /** The shape of the site's objects with prototype [proto]; null where they are to be made property by property. */
    fun shapeUnder(proto: JSObject): Shape? {
        val m = made
        return if (m != null && m.roots === proto.childShapes) m.shape else build(proto)
    }

    private fun build(proto: JSObject): Shape? {
        val s = Shape.emptyShapeOf(JSObject(proto))?.appendAll(keys) ?: return null
        made = Made(proto.childShapes, s)
        return s
    }

    companion object {
        /** Properties a literal is made at once with, at most: their values are all held until then. */
        const val MAX_KEYS = 32
    }
}
