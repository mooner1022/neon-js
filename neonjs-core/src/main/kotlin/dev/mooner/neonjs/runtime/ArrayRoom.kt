package dev.mooner.neonjs.runtime

/**
 * How much room the arrays made at one place of the program come to need, for the first element they are given
 * (docs/OPTIMIZING_TIER.md, "Room for elements"). An array grows by moving to a larger one: one of a thousand elements was
 * in eleven before, three times the memory of the last, which is most of what `push` in a loop costs on ART.
 *
 * Of every [USED] + [SEEN] arrays [SEEN] start small and are watched as they grow. The others start with the room that all of
 * those but one went on to need: a place whose arrays are small, or of any size, has them start as any array does.
 */
class ArrayRoom {
    private var first = JSArray.FIRST_ROOM
    /** Arrays until the next that are watched, or are no longer: [watching]. */
    private var left = SEEN
    private var watching = true
    /** How many of those watched outgrew each of [SIZES]. */
    private val outgrown = IntArray(SIZES.size)

    /** The room for an array of this place that is given its first element. */
    fun first(): Int {
        if (--left < 0) {
            if (watching) {
                var k = SIZES.size - 1
                while (k >= 0 && outgrown[k] < SEEN - 1) k--
                first = if (k < 0) JSArray.FIRST_ROOM else JSArray.roomAfter(SIZES[k])
                // (more room for nothing is more of a waste)
                left = (if (first > 128) USED / 4 else USED) - 1
                watching = false
            } else {
                outgrown.fill(0)
                left = SEEN - 1
                watching = true
            }
        }
        return if (watching) JSArray.FIRST_ROOM else first
    }

    /** An array of this place is full with [size] elements, and is given another. */
    fun outgrew(size: Int) {
        if (!watching || size > SIZES.last()) return
        for (k in SIZES.indices) if (SIZES[k] == size) outgrown[k]++
    }

    private companion object {
        const val SEEN = 8
        const val USED = 64
        /** What an array that starts with [JSArray.FIRST_ROOM] has room for, one size after the other. */
        val SIZES: IntArray = generateSequence(JSArray.FIRST_ROOM) { JSArray.roomAfter(it) }.takeWhile { it < 1024 }.toList().toIntArray()
    }
}
