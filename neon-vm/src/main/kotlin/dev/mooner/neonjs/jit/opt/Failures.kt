package dev.mooner.neonjs.jit.opt

import java.util.BitSet

/**
 * What a speculation was made on, where that is what the language's caches held of the program then (the shapes a
 * property's site saw, say). A cache goes on: a method added to a prototype gives it another shape, and each site that
 * reads through it another entry. The speculation that failed was right but for that, and can be made on the new one.
 */
abstract class Grounds {
    /** What it would be made on now; null where nothing says that it holds (a site that sees more shapes than it did). */
    abstract fun now(): Grounds?

    /** Whether [other], of the same place, says the same. */
    abstract fun same(other: Grounds): Boolean
}

/**
 * The speculations that failed in the code of one unit ([dev.mooner.neonjs.compiler.CodeUnit.t2Failed]), by their pc:
 * for good, or on the [Grounds] they were made on, up to [MOST_MOVED] different ones. (Grounds that come back, as those of
 * two contexts that run the unit in turn, are not tried twice.) Read by the thread that compiles, written by those that run.
 */
class Failures {
    private val at = BitSet()
    /** What failed at the pcs of [at] whose speculations may be made again on something else. */
    private var tried: HashMap<Int, List<Try>>? = null

    /**
     * Grounds a speculation failed on, and how often. Once says nothing yet: the caches see what is new when the interpreter
     * goes on from the exit, and a unit compiled before that would be left without the speculation, with no exit to tell.
     */
    private class Try(@JvmField val on: Grounds) {
        @JvmField var times = 1
    }

    /** The checks LICM is not to move out of loops that may not get to them ([Inst.early]): one did, and failed there. */
    private var late: BitSet? = null
    /** How many times the unit was compiled again for one of them. */
    @JvmField var early = 0

    @Synchronized
    fun isLate(pc: Int): Boolean = late?.get(pc) == true

    @Synchronized
    fun setLate(pc: Int) {
        (late ?: BitSet().also { late = it }).set(pc)
    }

    /** How many times the unit was compiled again because what its code was made on had moved on. */
    @JvmField var moved = 0

    /** Whether not to speculate at [pc]: it failed there, and what is known now is not something else. */
    @Synchronized
    operator fun get(pc: Int): Boolean {
        if (!at.get(pc)) return false
        val before = tried?.get(pc) ?: return true
        val now = before[0].on.now() ?: return true
        return before.any { it.times > 1 && it.on.same(now) }
    }

    /** Whether a speculation at [pc] failed on grounds that others came after ([get] is false then). */
    @Synchronized
    fun hasMoved(pc: Int): Boolean = at.get(pc) && !get(pc)

    /** The speculation at [pc] failed, made on [grounds] (null: on nothing that changes); [last]: it is not made again whatever comes. */
    @Synchronized
    fun add(pc: Int, grounds: Grounds?, last: Boolean = false) {
        val before = tried?.get(pc)
        if (grounds != null && !last && (before != null || !at.get(pc))) {
            val same = before?.find { it.on.same(grounds) }
            if (same != null) same.times++
            else if (before == null) (tried ?: HashMap<Int, List<Try>>().also { tried = it })[pc] = listOf(Try(grounds))
            else if (before.size < MOST_MOVED) tried!![pc] = before + Try(grounds)
            else tried!!.remove(pc)
        } else tried?.remove(pc)
        at.set(pc)
    }

    override fun toString() = "$at${tried?.keys?.let { " on grounds: $it" } ?: ""}"

    companion object {
        /** How many times a unit is compiled again for checks moved out of loops that did not get to them, before none is. */
        @JvmField val MOST_EARLY: Int = Integer.getInteger("neonjs.jit.t2MostEarly", 4)

        /**
         * How many times a unit is compiled again because its code's grounds moved on, and how many of them are tried at one
         * place: a program that changes its prototypes for good settles after a few, one that never stops is not followed.
         */
        @JvmField val MOST_MOVED: Int = Integer.getInteger("neonjs.jit.t2MostMoved", 8)
    }
}
