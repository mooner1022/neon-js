package dev.mooner.neonjs.runtime

import dev.mooner.neonjs.builtins.define

/**
 * A builtin method or accessor of a realm: what its function objects are made of. They are made when something first reads
 * the property ([PropertyMap.LAZY]): a realm has some nine hundred, of which a program reads a few tens.
 *
 * It is no realm's, where its Kotlin captures nothing: realms whose objects have the same ones share the [Layout] that
 * holds them ([Layout.common]).
 */
class NativeDef private constructor(
    @JvmField val name: Any,
    @JvmField val length: Int,
    /** The function; of an accessor, its getter. */
    @JvmField val impl: NativeImpl,
    @JvmField val setter: NativeImpl?,
    @JvmField val accessor: Boolean,
) {
    /** The function where it was made at once, by [makeNow]. */
    private var made: NativeFunction? = null

    /** [NativeFunction.intrinsic] of the function; of an accessor, its getter's. */
    var intrinsic = 0
        set(v) {
            field = v
            made?.intrinsic = v
        }

    /** The property's value in [realm], new: the function, or an [Accessor] with its functions. */
    internal fun make(realm: Realm): Any {
        if (!accessor) return NativeFunction(realm, name, length, impl).also { it.intrinsic = intrinsic }
        val set = setter
        return Accessor(
            NativeFunction(realm, name, 0, impl, namePrefix = "get").also { it.intrinsic = intrinsic },
            if (set == null) Undefined else NativeFunction(realm, name, 1, set, namePrefix = "set"),
        )
    }

    /** [make] for an object whose functions cannot be made later: of a definition no other realm sees ([NativeDefs]). */
    internal fun makeNow(realm: Realm): Any = make(realm).also { made = (if (it is Accessor) it.getter else it) as NativeFunction }

    /** Whether this makes what [o] makes. */
    internal fun same(o: NativeDef): Boolean =
        accessor == o.accessor && length == o.length && intrinsic == o.intrinsic && name == o.name && same(impl, o.impl, 0) && same(setter, o.setter, 2)

    /** Whether [impl] (the lower two bits) and [setter] hold something: 0 until asked, 1: nothing, 2: something. */
    @Volatile private var captures = 0

    /**
     * Whether [a], this definition's, and [b] are the same function: one object, or the same Kotlin, of a class that holds
     * nothing. (A lambda without captures is one object on HotSpot. D8 makes a class of it, and a new object each time.)
     */
    private fun same(a: NativeImpl?, b: NativeImpl?, at: Int): Boolean {
        if (a === b) return true
        if (a == null || b == null || a.javaClass !== b.javaClass) return false
        var c = captures ushr at and 3
        if (c == 0) {
            c = if (holdsNothing(a.javaClass)) 1 else 2
            captures = captures or (c shl at)
        }
        return c == 1
    }

    companion object {
        private fun holdsNothing(c: Class<*>): Boolean =
            c.superclass == Any::class.java && c.declaredFields.all { java.lang.reflect.Modifier.isStatic(it.modifiers) }

        fun method(name: Any, length: Int, impl: NativeImpl) = NativeDef(name, length, impl, null, false)
        fun accessor(name: Any, get: NativeImpl, set: NativeImpl?) = NativeDef(name, 0, get, set, true)
    }
}

/**
 * Builtins of every realm, made once: their Kotlin holds what tells one from the next (a name, a type) and nothing of a
 * realm, which there is none of here. They ask their function for it ([NativeFunction.realm]).
 */
class NativeDefs(fill: NativeDefs.() -> Unit) {
    private val all = ArrayList<NativeDef>()

    init {
        fill()
        all.trimToSize()
    }

    fun method(name: Any, length: Int, impl: NativeImpl): NativeDef = NativeDef.method(name, length, impl).also { all.add(it) }
    fun getter(name: Any, impl: NativeImpl): NativeDef = accessor(name, impl, null)
    fun accessor(name: Any, get: NativeImpl, set: NativeImpl?): NativeDef = NativeDef.accessor(name, get, set).also { all.add(it) }

    /** Defines them, in order, as properties of [o], one of [realm]'s own. */
    fun installOn(o: JSObject, realm: Realm) {
        for (d in all) o.define(realm, d, if (d.accessor) Attr.CONFIGURABLE or Attr.ACCESSOR else Attr.WC)
    }
}

/** An ordinary object of a [realm]'s own, a prototype or a namespace, whose functions are made when they are read ([NativeDef]). */
class BuiltinObject(@JvmField val realm: Realm, proto: JSObject?) : JSObject(proto) {
    override val home: Realm get() = realm

    init {
        realm.setUp(this)
    }
}

/** [BuiltinObject] for String.prototype, which is a String object. */
internal class StringPrototype(@JvmField val realm: Realm) : JSStringObject(realm.objectPrototype, "") {
    override val home: Realm get() = realm
}

/** [BuiltinObject] for Number.prototype and Boolean.prototype, objects of a [primitive]. */
internal class WrapperPrototype(@JvmField val realm: Realm, primitive: Any) : JSPrimitiveWrapper(realm.objectPrototype, primitive) {
    override val home: Realm get() = realm
}
