package dev.mooner.neonjs.runtime

/**
 * An object whose elements are a host collection's: a Java array or `List` shown as a JS array, with
 * `Array.prototype` behind it and [JSObject.FOREIGN_ARRAY] set (GraalJS's foreign arrays).
 *
 * `Array.prototype`'s methods that change the length (`push`, `pop`, `shift`, `unshift`, `splice`) hand their work to
 * [spliceElements] instead of moving elements one at a time. A collection whose length cannot change then fails
 * before any element has changed, rather than half shifted.
 */
interface ForeignArray {
    /**
     * Removes [deleteCount] elements at [start] and inserts [items] (JS values) there; both lie within the current
     * length. Returns the removed elements as JS values. Throws a TypeError, with nothing changed, when the
     * collection's length cannot change and [items] is not as long as [deleteCount].
     */
    fun spliceElements(start: Int, deleteCount: Int, items: Array<Any?>): Array<Any?>

    /** The collection's length: what its `length` reads. */
    fun foreignLength(): Int

    /**
     * Element [i] (`0 <= i < foreignLength()`) as a JS value: what a read of index [i] gives, without the property key
     * and `length` lookups of the general [[Get]] (iterating a List element by element made both for each).
     */
    fun foreignElement(i: Int): Any?
}

/** Element [i] of [o] where [o] is a foreign array that has it, else [NotFound] (take the general [[Get]]). */
@Suppress("NOTHING_TO_INLINE")
inline fun foreignElementOrNotFound(o: Any?, i: Int): Any? {
    if (o is JSObject && o.special and JSObject.FOREIGN_ARRAY != 0 && o is ForeignArray && i >= 0 && i < o.foreignLength()) return o.foreignElement(i)
    return NotFound
}
