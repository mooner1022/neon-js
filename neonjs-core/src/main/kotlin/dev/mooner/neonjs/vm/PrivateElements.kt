package dev.mooner.neonjs.vm

import dev.mooner.neonjs.runtime.*

/** Private name (unique per class evaluation): the key of a private element in the map of each object that has it. */
class PrivateName(@JvmField val description: String) : IdentityKey() {
    override fun toString() = description
}

/** Private method or accessor element: the value of its key in the map of each object that has it. */
class PrivateElement(@JvmField val key: PrivateName, @JvmField val kind: Int, @JvmField var value: Any?, @JvmField var getter: Any?, @JvmField var setter: Any?) {
    companion object {
        const val FIELD = 0
        const val METHOD = 1
        const val ACCESSOR = 2
    }
}

/**
 * The operand of GET_PRIVATE and PUT_PRIVATE: the site's inline cache, as a named property's ([PropSite]: shared by the
 * engine's contexts, entries immutable and published with one write). An entry holds for one private name: the class of
 * the site's code has another each time it is evaluated.
 */
class PrivateSite {
    @JvmField var entry: PrivateIC? = null
    @JvmField var fills = 0

    override fun toString(): String = "#" + (entry?.name?.description ?: "")
}

/** Objects of [shape] have the element of [name] in slot [slot]: of [kind] [PrivateElement.FIELD], its value, else a [PrivateElement]. */
class PrivateIC(@JvmField val shape: Shape, @JvmField val name: PrivateName, @JvmField val slot: Int, @JvmField val kind: Int, @JvmField val link: PrivateIC?) {
    @JvmField val field = kind == PrivateElement.FIELD
    val method: Boolean get() = kind == PrivateElement.METHOD
}

/**
 * The private elements of objects. They stand among the object's properties, keyed by their [PrivateName], a field with
 * its value and the attributes [FIELD], a method or accessor with its [PrivateElement] and [ELEMENT]: the shape says
 * where, as for a property, and whatever lists an object's keys takes the strings and symbols only.
 */
object PrivateElements {
    const val FIELD = Attr.WRITABLE
    const val ELEMENT = Attr.NONE

    private const val MAX_POLY = 4
    private const val MAX_FILLS = 32

    @JvmStatic
    fun get(o: Any?, pn: PrivateName, site: PrivateSite): Any? {
        if (o is JSObject) {
            val sh = o.shape
            var e = site.entry
            while (e != null) {
                if (e.shape === sh && e.name === pn) {
                    val v = o.at(e.slot)
                    return if (e.field) v else elementValue(v, o, pn)
                }
                e = e.link
            }
            val i = o.props?.find(pn) ?: -1
            if (i >= 0) fill(site, o, pn, i)
        }
        return get(o, pn)
    }

    @JvmStatic
    fun get(o: Any?, pn: PrivateName): Any? {
        val i = if (o is JSObject) o.props?.find(pn) ?: -1 else -1
        if (i < 0) throw JSException.typeError("Cannot read private member ${pn.description} from an object whose class did not declare it")
        val v = (o as JSObject).at(i)
        return if (v is PrivateElement) elementValue(v, o, pn) else v
    }

    private fun elementValue(v: Any?, o: JSObject, pn: PrivateName): Any? {
        v as PrivateElement
        if (v.kind == PrivateElement.METHOD) return v.value
        val g = v.getter
        if (g !is JSObject) throw JSException.typeError("'${pn.description}' was defined without a getter")
        return g.call(o, EMPTY_ARGS)
    }

    @JvmStatic
    fun set(o: Any?, pn: PrivateName, value: Any?, site: PrivateSite) {
        if (o is JSObject) {
            val sh = o.shape
            var e = site.entry
            while (e != null) {
                if (e.shape === sh && e.name === pn) {
                    if (!e.field) break
                    return o.put(e.slot, value)
                }
                e = e.link
            }
            if (e == null) {
                val i = o.props?.find(pn) ?: -1
                if (i >= 0) fill(site, o, pn, i)
            }
        }
        set(o, pn, value)
    }

    @JvmStatic
    fun set(o: Any?, pn: PrivateName, value: Any?) {
        val i = if (o is JSObject) o.props?.find(pn) ?: -1 else -1
        if (i < 0) throw JSException.typeError("Cannot write private member ${pn.description} to an object whose class did not declare it")
        o as JSObject
        val v = o.at(i)
        if (v !is PrivateElement) return o.put(i, value)
        if (v.kind == PrivateElement.METHOD) throw JSException.typeError("Private method ${pn.description} is not writable")
        val s = v.setter
        if (s !is JSObject) throw JSException.typeError("'${pn.description}' was defined without a setter")
        s.call(o, arrayOf(value))
    }

    /** Notes in [site] where [o] has the element of [pn], keeping up to MAX_POLY - 1 entries of others. */
    private fun fill(site: PrivateSite, o: JSObject, pn: PrivateName, slot: Int) {
        val sh = o.shape!!
        if (!sh.cacheable || site.fills >= MAX_FILLS) return
        site.fills++
        val olds = ArrayList<PrivateIC>(MAX_POLY)
        var x = site.entry
        while (x != null && olds.size < MAX_POLY - 1) {
            if (x.shape !== sh || x.name !== pn) olds.add(x)
            x = x.link
        }
        var tail: PrivateIC? = null
        for (e in olds.asReversed()) tail = PrivateIC(e.shape, e.name, e.slot, e.kind, tail)
        site.entry = PrivateIC(sh, pn, slot, (o.at(slot) as? PrivateElement)?.kind ?: PrivateElement.FIELD, tail)
    }

    /** `#name in o` */
    @JvmStatic
    fun has(pn: PrivateName, o: Any?): Boolean {
        if (o !is JSObject) throw JSException.typeError("Cannot use 'in' operator to search for '${pn.description}' in ${Ops.toDisplayString(o)}")
        return (o.props?.find(pn) ?: -1) >= 0
    }

    private fun has(o: JSObject, pn: PrivateName) = (o.props?.find(pn) ?: -1) >= 0

    @JvmStatic
    fun addField(o: JSObject, pn: PrivateName, value: Any?) {
        if (has(o, pn)) throw JSException.typeError("Cannot initialize ${pn.description} twice on the same object")
        if (!o.isExtensible()) throw JSException.typeError("Cannot define private field ${pn.description} on a non-extensible object")
        // (a proxy's trap ran, and may have added it)
        if (has(o, pn)) set(o, pn, value) else o.ensureProps().add(pn, value, FIELD)
    }

    @JvmStatic
    fun addMethod(o: JSObject, el: PrivateElement) {
        if (has(o, el.key)) throw JSException.typeError("Cannot initialize private methods of class twice on the same object")
        if (!o.isExtensible()) throw JSException.typeError("Cannot add private methods to a non-extensible object")
        if (!has(o, el.key)) o.ensureProps().add(el.key, el, ELEMENT)
    }

    /** ADD_PRIVATE_METHOD: a method ([kind] 0), getter (1) or setter (2) that instances of [ctor] get. */
    @JvmStatic
    fun declare(ctor: JSClosure, pn: PrivateName, fn: Any?, kind: Int, rename: Boolean = true) {
        var list = ctor.privateMethods
        if (list == null) {
            list = ArrayList()
            ctor.privateMethods = list
        }
        if (rename) name(pn, fn, kind)
        for (e in list) if (e.key === pn) return merge(e, fn, kind)
        list.add(element(pn, fn, kind))
    }

    /** STATIC_PRIVATE_METHOD: [declare] of an element of [obj] itself. */
    @JvmStatic
    fun define(obj: JSObject, pn: PrivateName, fn: Any?, kind: Int, rename: Boolean = true) {
        if (rename) name(pn, fn, kind)
        val pm = obj.ensureProps()
        val i = pm.find(pn)
        if (i < 0) pm.add(pn, element(pn, fn, kind), ELEMENT) else merge(pm.at(i) as PrivateElement, fn, kind)
    }

    private fun name(pn: PrivateName, fn: Any?, kind: Int) {
        if (fn !is JSFunction) return
        fn.defineOwn("name", when (kind) { 1 -> "get ${pn.description}"; 2 -> "set ${pn.description}"; else -> pn.description }, Attr.CONFIGURABLE)
    }

    private fun element(pn: PrivateName, fn: Any?, kind: Int) = when (kind) {
        0 -> PrivateElement(pn, PrivateElement.METHOD, fn, null, null)
        1 -> PrivateElement(pn, PrivateElement.ACCESSOR, null, fn, null)
        else -> PrivateElement(pn, PrivateElement.ACCESSOR, null, null, fn)
    }

    private fun merge(e: PrivateElement, fn: Any?, kind: Int) {
        if (kind == 1) e.getter = fn else if (kind == 2) e.setter = fn
    }
}
