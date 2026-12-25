package dev.mooner.neonjs.builtins

import dev.mooner.neonjs.runtime.Agent
import dev.mooner.neonjs.runtime.JSArray
import dev.mooner.neonjs.runtime.JSObject
import dev.mooner.neonjs.runtime.MathIntrinsic
import dev.mooner.neonjs.runtime.NativeFunction
import dev.mooner.neonjs.runtime.Ops
import dev.mooner.neonjs.runtime.Undefined

/**
 * Arguments given as a list (`f.apply(t, list)`, `f(...list)`). A plain array's elements, or a typed array's, are read at
 * once, for that runs no code; and builtins that take any number of numbers (`String.fromCharCode`, `Math.max` and `min`)
 * read them where they are, without an array of a box for each.
 */
internal object ArgumentLists {
    /** The first [n] elements of [list], as arguments, where reading them runs no code; else null. */
    fun of(list: JSObject, n: Int): Array<Any?>? {
        if (list is JSArray) {
            if (list.sparse || n > list.denseLen || list.holesIn(0, n)) return null
            val out = list.boxes(0, n)
            // (builtins take a string as a java.lang.String)
            for (i in out.indices) out[i].let { if (it is CharSequence && it !is String) out[i] = it.toString() }
            return out
        }
        if (list is JSTypedArray) {
            val there = minOf(n, list.lengthOrOOB())
            val out = arrayOfNulls<Any?>(n)
            for (i in 0 until there) out[i] = list.getIndex(i)
            for (i in maxOf(there, 0) until n) out[i] = Undefined
            return out
        }
        return null
    }

    /** Whether [call] knows [fn]. */
    fun takes(fn: Any?): Boolean = fn is NativeFunction && fn.intrinsic.let { it == Direct.FROM_CHAR_CODE || it == MathIntrinsic.MAX || it == MathIntrinsic.MIN }

    /** What [fn], one of [takes], gives for the first [n] elements of [list], all numbers; null: it is to be called with them. */
    fun call(fn: NativeFunction, list: Any?, n: Long): Any? {
        if (n > MOST) return null
        val count = n.toInt()
        if (list is JSArray) {
            if (list.sparse || count > list.denseLen) return null
        } else if (list !is JSTypedArray || list.type.isBigInt || count > list.lengthOrOOB()) return null
        return when (fn.intrinsic) {
            Direct.FROM_CHAR_CODE -> text(list, count)
            MathIntrinsic.MAX -> extremum(list, count, true)
            else -> extremum(list, count, false)
        }
    }

    private fun text(list: Any?, n: Int): String? {
        Agent.current.get()?.let {
            it.checkStringLength(n.toLong())
            if (n > 8192) it.reserveAllocation(n * 2L)
        }
        val c = CharArray(n)
        if (list is JSArray) {
            val d = list.nums
            if (d != null) for (i in 0 until n) c[i] = Ops.toInt32(d[i]).toChar()
            else {
                val e = list.elems
                for (i in 0 until n) c[i] = Ops.toInt32(e[i] as? Double ?: return null).toChar()
            }
        } else {
            val a = list as JSTypedArray
            val t = a.type
            val bytes = if (t == ElementType.UINT8) a.buffer.bytes else null
            if (bytes != null) for (i in 0 until n) c[i] = (bytes[a.byteOffset + i].toInt() and 0xFF).toChar()
            else for (i in 0 until n) c[i] = BufferOps.loadToInt32(a.buffer, a.byteOffset + (i shl t.shift), t).toChar()
        }
        return String(c)
    }

    /** (Math.max of two numbers is the one of the language, -0 and NaN with it) */
    private fun extremum(list: Any?, n: Int, most: Boolean): Any? {
        if (n > 8192) Agent.current.get()?.work(n.toLong())
        var r = if (most) Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY
        if (list is JSArray) {
            val d = list.nums
            if (d != null) for (i in 0 until n) r = if (most) Math.max(r, d[i]) else Math.min(r, d[i])
            else {
                val e = list.elems
                for (i in 0 until n) {
                    val v: Double = e[i] as? Double ?: return null
                    r = if (most) Math.max(r, v) else Math.min(r, v)
                }
            }
        } else {
            val a = list as JSTypedArray
            val t = a.type
            for (i in 0 until n) {
                val v = BufferOps.loadNumber(a.buffer, a.byteOffset + (i shl t.shift), t)
                r = if (most) Math.max(r, v) else Math.min(r, v)
            }
        }
        return r
    }

    /** As many arguments as a call takes ([Ops.createListFromArrayLike]). */
    const val MOST = 10_000_000L
}
