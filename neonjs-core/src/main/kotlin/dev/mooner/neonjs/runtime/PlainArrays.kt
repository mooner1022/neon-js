package dev.mooner.neonjs.runtime

import dev.mooner.neonjs.builtins.ArrayBuiltins
import dev.mooner.neonjs.vm.Iteration
import java.lang.ref.WeakReference

/**
 * Whether the arrays of a realm do what they were made to do: iterating one reads its elements and nothing else, closing
 * its iterator does nothing, what `slice` and others make of it is an array, `concat` spreads it, and a missing element is
 * undefined. Five objects say so: Array.prototype, Array, %ArrayIteratorPrototype%, %IteratorPrototype% and
 * Object.prototype, by their keys and by some values. It was asked at each of these steps, up to nine reads each on
 * another object (a fifth of the time of a program that joins small arrays, on ART). A bit of Array.prototype has the
 * answer now, and any change of one of the five takes it back ([PropertyMap.watch]): what was found then holds, but for
 * the elements of Array.prototype itself, which are no properties of its map (JSArray.protoChainClean).
 */
object PlainArrays {
    /** Whether all of it is so in [realm]; false: some may not be. */
    @JvmStatic
    fun known(realm: Realm): Boolean {
        val s = realm.arrayPrototype.special
        return s and JSObject.INTACT != 0 || s and JSObject.BROKEN == 0 && look(realm)
    }

    private fun look(realm: Realm): Boolean {
        if (realm.arrayValues == null || realm.arraySpeciesGetter == null) return false
        val a = realm.arrayPrototype
        val by = WeakReference(a)
        val of = arrayOf(a, realm.arrayConstructor, realm.arrayIteratorPrototype, realm.iteratorPrototype, realm.objectPrototype)
        for (o in of) o.ensureProps().watch(by)
        val intact = intact(realm)
        a.special = a.special or if (intact) JSObject.INTACT else JSObject.BROKEN
        return intact
    }

    private fun intact(realm: Realm): Boolean {
        val a = realm.arrayPrototype
        val o = realm.objectPrototype
        if (a.proto !== o || o.proto != null || a.special and JSObject.SPECIAL_ALL != JSObject.EXOTIC_OWN || o.special and JSObject.SPECIAL_ALL != 0) return false
        if (a.hasIndexKeys || o.hasIndexKeys || a.find(JSSymbol.isConcatSpreadable) >= 0 || o.find(JSSymbol.isConcatSpreadable) >= 0) return false
        return Iteration.arrayIterationIntact(realm) && Iteration.closesQuietly(realm) && ArrayBuiltins.speciesIntact(realm)
    }
}
