package dev.mooner.neonjs

import dev.mooner.neonjs.runtime.Attr
import dev.mooner.neonjs.runtime.JSObject
import dev.mooner.neonjs.runtime.Shape
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Code compiled while a loop runs: what it takes for granted of the registers there, and of what comes after. */
class LoopEntryTest {
    /** An activation enters a loop's code with registers that hold what the code was not compiled for. */
    @Test
    fun registers() = Programs.assertAsTheInterpreter("loop-entry.js", 55, 6, 100, 300)

    /** One slot of two layouts: a value read as one property is not another's (KnownShapes). */
    @Test
    fun slots() = Programs.assertAsTheInterpreter("slots-of-layouts.js", 60, 100, 1000)

    /** The compiler asks which shapes objects took, and makes none: it runs beside the script. */
    @Test
    fun shapesAppended() {
        val root = Shape.emptyShapeOf(JSObject(JSObject(null)))!!
        assertNull(root.appended("a", Attr.ALL))
        val a = root.append("a", Attr.ALL)!!
        assertSame(a, root.appended("a", Attr.ALL))
        assertNull(root.appended("b", Attr.ALL))
        val b = root.append("b", Attr.ALL)!!
        assertSame(a, root.appended("a", Attr.ALL))
        assertSame(b, root.appended("b", Attr.ALL))
        assertNull(root.appended("a", 0))
        assertNull(a.appended("b", Attr.ALL))
    }
}
