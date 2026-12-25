package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.builtins.ArrayBuiltins
import dev.mooner.neonjs.builtins.MergeSort
import dev.mooner.neonjs.compiler.CallFeedback
import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.compiler.ElemForm
import dev.mooner.neonjs.compiler.Op
import dev.mooner.neonjs.compiler.ValueProfile
import dev.mooner.neonjs.jit.Inlining
import dev.mooner.neonjs.parser.FunctionKind
import dev.mooner.neonjs.runtime.JSArray
import dev.mooner.neonjs.runtime.JSObject
import dev.mooner.neonjs.runtime.MathIntrinsic
import dev.mooner.neonjs.runtime.PropSite
import dev.mooner.neonjs.runtime.Realm
import dev.mooner.neonjs.vm.Frame
import dev.mooner.neonjs.vm.JSClosure

/**
 * A builtin that calls a function for each element of an array (`forEach`, `map`, `reduce`, `sort`...), as bytecode:
 * what the optimizing tier builds in place of a call of one, as it builds a call of a JavaScript function, with the
 * function called for each element built in place in turn (docs/OPTIMIZING_TIER.md, "Builtins with callbacks").
 *
 * An exit in there, in the callback or in the loop, gives the builtin a frame of its own ([block]'s). The interpreter
 * goes on with it, but no further than its loop's next turn: HOSTED_REST there has the builtin itself (ArrayBuiltins)
 * do what is left ([rest]). So the rest of the elements are handled wherever the exit was taken, whatever the callback
 * did to the array, and at the builtin's speed.
 *
 * Only code that was speculated on runs so: a call made by the interpreter or the baseline is the builtin's. The two
 * do the same steps; [block]'s are entered for a plain array of dense elements whose result is a plain array too
 * (JitRt.hosted), after which only the callback can change anything.
 *
 * One of these belongs to one call in the code: what is known of the elements and of the callback, and which
 * speculations failed, is the call's.
 */
internal class HostedSite(@JvmField val id: Int, @JvmField val argc: Int) {
    /** The builtin's code. Nothing shows it: no stack trace has its frames (Agent.walkStack), as none has a builtin's. */
    @JvmField val block: CodeBlock = HostedCode(id, argc).block
    private var closure: JSClosure? = null

    /** What the elements were where the interpreter made the call ([ValueProfile] bits of a few of them). */
    @JvmField var elements = 0
    /** Whether it is `reduce` or `reduceRight`. */
    @JvmField val reduces = id == MathIntrinsic.REDUCE || id == MathIntrinsic.REDUCE_RIGHT
    /** Which arguments of the callback are elements: the first of them, and how many. */
    @JvmField val firstElement = if (reduces) 1 else 0
    @JvmField val elementArgs = if (id == MathIntrinsic.SORT || id == MathIntrinsic.TO_SORTED) 2 else 1

    /** The function whose frames run [block], in [realm]. */
    fun closureIn(realm: Realm): JSClosure {
        val c = closure
        if (c != null && c.realm === realm) return c
        return JSClosure(realm, block, null, realm.functionPrototype).also { closure = it }
    }

    /** What the interpreter saw at the call: the callback's code, and [elements]. */
    fun learn(callback: CallFeedback?, elements: Int) {
        val bound = callback != null && callback.count < Inlining.MIN_COUNT && callback.intrinsic == MathIntrinsic.BOUND
        val target = (if (bound) callback!!.inner else callback)?.target
        if (target != null) {
            for (pc in callPcs) block.callFeedback!![pc] = CallFeedback().also {
                val made = if (bound) CallFeedback() else it
                made.target = target
                made.count = Inlining.MIN_COUNT
                if (bound) {
                    it.intrinsic = MathIntrinsic.BOUND
                    it.length = callback!!.length
                    it.inner = made
                }
            }
            target.calledAtSites = true
        }
        this.elements = this.elements or elements
    }

    /** Where the code calls the callback. */
    private val callPcs: List<Int>

    init {
        val code = block.code
        val pcs = generateSequence(0) { it + Op.length(code, it) }.takeWhile { it < code.size }.toList()
        callPcs = pcs.filter { code[it] == Op.CALL }
        block.dialectData = this
        block.callFeedback = arrayOfNulls(code.size)
        block.profile = ValueProfile(code.size, 0).also { p ->
            val elems = ByteArray(code.size)
            for (pc in pcs) when (code[pc]) {
                Op.GET_PROP -> p.values[pc] = ValueProfile.INT.toByte()
                Op.GET_ELEM, Op.PUT_ELEM, Op.HOSTED_ELEM -> elems[pc] = ElemForm.ARRAY.toByte()
            }
            p.elems = elems
        }
    }

    companion object {
        /** `-Dneonjs.jit.hosted=true|false`. */
        @JvmField val ENABLED = System.getProperty("neonjs.jit.hosted")?.toBoolean() ?: true

        /** Whether calls of builtin [id] with [argc] arguments are built so. */
        fun covers(id: Int, argc: Int) = ENABLED && MathIntrinsic.takesCallback(id) &&
            (argc == 1 || argc == 2 && id != MathIntrinsic.SORT && id != MathIntrinsic.TO_SORTED)

        /** The builtin of Array.prototype named [name], or 0: for the stress mode, which has seen no call. */
        fun named(name: Any?): Int = when (name) {
            "forEach" -> MathIntrinsic.FOR_EACH
            "map" -> MathIntrinsic.MAP
            "filter" -> MathIntrinsic.FILTER
            "some" -> MathIntrinsic.SOME
            "every" -> MathIntrinsic.EVERY
            "find" -> MathIntrinsic.FIND
            "findIndex" -> MathIntrinsic.FIND_INDEX
            "findLast" -> MathIntrinsic.FIND_LAST
            "findLastIndex" -> MathIntrinsic.FIND_LAST_INDEX
            "reduce" -> MathIntrinsic.REDUCE
            "reduceRight" -> MathIntrinsic.REDUCE_RIGHT
            "sort" -> MathIntrinsic.SORT
            "toSorted" -> MathIntrinsic.TO_SORTED
            else -> 0
        }

        /**
         * HOSTED_REST [phase] of [f], a frame of a [block]: the builtin's result, all that is left to do done. Reads the
         * registers the bytecode after it reads, and no others: an exit leaves the rest undefined (GraphBuilder.dead).
         */
        fun rest(f: Frame, phase: Int): Any? {
            val s = f.slots
            fun int(r: Int) = (s[r] as Double).toInt()
            val id = (f.code.dialectData as HostedSite).id
            // (the loops from the end read the length at their start only)
            val n = if (fromEnd(id)) 0L else (s[N] as Double).toLong()
            val cb = s[CB] as JSObject
            if (id == MathIntrinsic.SORT || id == MathIntrinsic.TO_SORTED) {
                val src = s[SRC] as JSArray
                val m = MergeSort(src.dense, (s[DST] as JSArray).dense, cb)
                val sorted = if (phase == SORT_RUNS) m.runsFrom(int(LO)) else m.mergeFrom(int(WIDTH), int(MID), int(HI), int(A), int(B), int(OUT))
                if (id == MathIntrinsic.SORT) return ArrayBuiltins.putSorted(s[O] as JSObject, n, sorted)
                return if (sorted === src.dense) src else s[DST]
            }
            val o = s[O] as JSObject
            val k = (s[K] as Double).toLong()
            val arg = s[ARG]
            return when (id) {
                MathIntrinsic.FOR_EACH -> ArrayBuiltins.forEachFrom(o, n, cb, arg, k)
                // (the builtin's result has its length from the start, the bytecode's as many elements as are done)
                MathIntrinsic.MAP -> ArrayBuiltins.mapFrom(o, n, cb, arg, k, (s[R] as JSArray).also { it.length = n })
                MathIntrinsic.FILTER -> (s[R] as JSArray).let { ArrayBuiltins.filterFrom(o, n, cb, arg, k, it, it.length) }
                MathIntrinsic.SOME -> ArrayBuiltins.someFrom(o, n, cb, arg, k)
                MathIntrinsic.EVERY -> ArrayBuiltins.everyFrom(o, n, cb, arg, k)
                MathIntrinsic.FIND, MathIntrinsic.FIND_INDEX ->
                    ArrayBuiltins.findFrom(o, n, cb, arg, k, fromEnd = false, wantIndex = id == MathIntrinsic.FIND_INDEX)
                MathIntrinsic.FIND_LAST, MathIntrinsic.FIND_LAST_INDEX ->
                    ArrayBuiltins.findFrom(o, n, cb, arg, k, fromEnd = true, wantIndex = id == MathIntrinsic.FIND_LAST_INDEX)
                else -> ArrayBuiltins.reduceFrom(o, n, cb, s[R], k, right = id == MathIntrinsic.REDUCE_RIGHT)
            }
        }

        /** Whether builtin [id] goes from the last element to the first. */
        fun fromEnd(id: Int) = id == MathIntrinsic.FIND_LAST || id == MathIntrinsic.FIND_LAST_INDEX || id == MathIntrinsic.REDUCE_RIGHT

        // The registers: the callback, the argument after it, `this`, its length; then those of a loop over the
        // elements: the index, the element, the result; or those of the sort.
        const val CB = 0
        const val ARG = 1
        const val O = 2
        const val N = 3
        const val K = 4
        const val V = 5
        const val R = 6

        /** The items, and as much room; where the run or the merge is that is made, and how wide the runs are. */
        const val SRC = 4
        const val DST = 5
        const val LO = 6
        const val WIDTH = 7
        const val MID = 8
        const val HI = 9
        const val A = 10
        const val B = 11
        const val OUT = 12
        const val X = 13
        const val Y = 14
        const val REGS = 15

        /** HOSTED_REST's phases of the sort: at a run to insert the items of, and inside a merge. */
        const val SORT_RUNS = 0
        const val SORT_MERGE = 1
    }
}

/** The bytecode of builtin [id] called with [argc] arguments ([HostedSite.block]). */
private class HostedCode(private val id: Int, private val argc: Int) {
    private val code = ArrayList<Int>()
    private val jumps = ArrayList<Pair<Int, Label>>()

    private class Label {
        var pc = -1
    }

    private fun op(op: Int, vararg operands: Int) {
        code.add(op)
        for (x in operands) code.add(x)
    }

    private fun jump(op: Int, to: Label, vararg before: Int) {
        op(op, *before, 0)
        jumps.add(code.size - 1 to to)
    }

    private fun mark(l: Label) {
        l.pc = code.size
    }

    private fun load(vararg rs: Int) {
        for (r in rs) op(Op.LOAD_REG, r)
    }

    private fun store(r: Int) = op(Op.STORE_REG, r)

    private fun move(from: Int, to: Int) {
        load(from)
        store(to)
    }

    /** r += by. */
    private fun step(r: Int, by: Int = 1) {
        load(r)
        if (by == 1) op(Op.INC) else { op(Op.PUSH_INT, by); op(Op.ADD) }
        store(r)
    }

    /** The length less [by] to the stack. */
    private fun lengthLess(by: Int) {
        load(HostedSite.N)
        op(Op.PUSH_INT, by)
        op(Op.SUB)
    }

    /** To [no] unless [x] < [y]. */
    private fun unlessLess(x: Int, y: Int, no: Label) {
        load(x, y)
        op(Op.LT)
        jump(Op.JUMP_IF_FALSE, no)
    }

    /** a[i] to the stack. */
    private fun elem(a: Int, i: Int) {
        load(a, i)
        op(Op.GET_ELEM)
    }

    /** a[i] = v. */
    private fun put(a: Int, i: Int, v: Int) {
        load(a, i, v)
        op(Op.PUT_ELEM)
        op(Op.POP)
    }

    val block = CodeBlock("", FunctionKind.NORMAL)

    init {
        op(Op.LOAD_THIS)
        store(HostedSite.O)
        load(HostedSite.O)
        op(Op.GET_PROP, 0)
        store(HostedSite.N)
        if (id == MathIntrinsic.SORT || id == MathIntrinsic.TO_SORTED) sort() else loop()
        for ((at, l) in jumps) code[at] = l.pc
        block.code = code.toIntArray()
        block.constants = arrayOf(PropSite("length"))
        block.flags = CodeBlock.STRICT or CodeBlock.NO_JIT or CodeBlock.HOSTED
        block.numRegs = HostedSite.REGS
        block.maxStack = 8
        block.formalCount = 2
        block.paramRegs = intArrayOf(HostedSite.CB, HostedSite.ARG)
    }

    private fun loop() = with(HostedSite) {
        val reduce = id == MathIntrinsic.REDUCE || id == MathIntrinsic.REDUCE_RIGHT
        val fromEnd = fromEnd(id)
        val find = id == MathIntrinsic.FIND || id == MathIntrinsic.FIND_INDEX || fromEnd && !reduce
        val step = Label()
        val end = Label()
        val loop = Label()
        // the result, or what reduce has so far (its first element, which is there, where it is given no other)
        when (id) {
            MathIntrinsic.MAP -> { load(N); op(Op.NEW_ARRAY_OF); store(R) }
            MathIntrinsic.FILTER -> { op(Op.NEW_ARRAY); store(R) }
            MathIntrinsic.REDUCE, MathIntrinsic.REDUCE_RIGHT -> {
                if (argc == 1) { load(O); if (fromEnd) lengthLess(1) else op(Op.PUSH_INT, 0); op(Op.GET_ELEM) } else load(ARG)
                store(R)
            }
        }
        val first = if (reduce && argc == 1) 1 else 0
        if (fromEnd) lengthLess(first + 1) else op(Op.PUSH_INT, first)
        store(K)
        mark(loop)
        op(Op.HOSTED_REST, 0)
        if (fromEnd) {
            load(K)
            op(Op.PUSH_INT, 0)
            op(Op.GE)
            jump(Op.JUMP_IF_FALSE, end)
        } else unlessLess(K, N, end)
        val absent = if (id == MathIntrinsic.MAP) Label() else step
        // (find reads elements that are not there too, as undefined)
        if (find) elem(O, K) else jump(Op.HOSTED_ELEM, absent, O, K)
        store(V)
        if (id == MathIntrinsic.MAP) load(R)
        load(CB)
        if (reduce) { op(Op.PUSH_UNDEF); load(R) } else load(ARG)
        load(V, K, O)
        op(Op.CALL, if (reduce) 4 else 3)
        when (id) {
            MathIntrinsic.FOR_EACH -> op(Op.POP)
            MathIntrinsic.MAP -> { op(Op.ARRAY_PUSH); op(Op.POP) }
            MathIntrinsic.FILTER -> { jump(Op.JUMP_IF_FALSE, step); load(R, V); op(Op.ARRAY_PUSH); op(Op.POP) }
            MathIntrinsic.REDUCE, MathIntrinsic.REDUCE_RIGHT -> store(R)
            MathIntrinsic.SOME -> { jump(Op.JUMP_IF_FALSE, step); op(Op.PUSH_TRUE); op(Op.RETURN) }
            MathIntrinsic.EVERY -> { jump(Op.JUMP_IF_TRUE, step); op(Op.PUSH_FALSE); op(Op.RETURN) }
            MathIntrinsic.FIND, MathIntrinsic.FIND_LAST -> { jump(Op.JUMP_IF_FALSE, step); load(V); op(Op.RETURN) }
            MathIntrinsic.FIND_INDEX, MathIntrinsic.FIND_LAST_INDEX -> { jump(Op.JUMP_IF_FALSE, step); load(K); op(Op.RETURN) }
        }
        mark(step)
        if (fromEnd) { load(K); op(Op.DEC); store(K) } else step(K)
        jump(Op.JUMP, loop)
        if (id == MathIntrinsic.MAP) {
            mark(absent)
            load(R)
            op(Op.ARRAY_HOLE)
            op(Op.POP)
            jump(Op.JUMP, step)
        }
        mark(end)
        when (id) {
            MathIntrinsic.MAP, MathIntrinsic.FILTER, MathIntrinsic.REDUCE, MathIntrinsic.REDUCE_RIGHT -> load(R)
            MathIntrinsic.SOME -> op(Op.PUSH_FALSE)
            MathIntrinsic.EVERY -> op(Op.PUSH_TRUE)
            MathIntrinsic.FIND_INDEX, MathIntrinsic.FIND_LAST_INDEX -> op(Op.PUSH_INT, -1)
            else -> op(Op.PUSH_UNDEF)
        }
        op(Op.RETURN)
    }

    /** To [no] unless the comparator says that the item in register [x] goes before ([op] LT) or after (GT) that in [y]. */
    private fun compare(x: Int, y: Int, op: Int, no: Label) {
        load(HostedSite.CB)
        op(Op.PUSH_UNDEF)
        load(x, y)
        op(Op.CALL, 2)
        op(Op.TO_NUMBER)
        op(Op.PUSH_INT, 0)
        op(op)
        jump(Op.JUMP_IF_FALSE, no)
    }

    /** MergeSort's steps, one by one: runs sorted by insertion, then merged. */
    private fun sort() = with(HostedSite) {
        for (r in intArrayOf(SRC, DST)) { load(O); op(Op.HOSTED_COPY); store(r) }
        // the runs: from LO to HI, the item at A inserted, MID the place before the gap
        val runs = Label()
        val merges = Label()
        op(Op.PUSH_INT, 0)
        store(LO)
        mark(runs)
        op(Op.HOSTED_REST, SORT_RUNS)
        unlessLess(LO, N, merges)
        least(LO, null, HI)
        move(LO, A)
        step(A)
        val inserts = Label()
        val runEnd = Label()
        mark(inserts)
        unlessLess(A, HI, runEnd)
        elem(SRC, A)
        store(X)
        load(A)
        op(Op.DEC)
        store(MID)
        val moves = Label()
        val place = Label()
        mark(moves)
        load(MID, LO)
        op(Op.GE)
        jump(Op.JUMP_IF_FALSE, place)
        elem(SRC, MID)
        store(Y)
        compare(Y, X, Op.GT, place)
        load(SRC, MID)
        op(Op.INC)
        load(Y)
        op(Op.PUT_ELEM)
        op(Op.POP)
        load(MID)
        op(Op.DEC)
        store(MID)
        jump(Op.JUMP, moves)
        mark(place)
        load(SRC, MID)
        op(Op.INC)
        load(X)
        op(Op.PUT_ELEM)
        op(Op.POP)
        step(A)
        jump(Op.JUMP, inserts)
        mark(runEnd)
        move(HI, LO)
        jump(Op.JUMP, runs)

        // the merges, of runs of WIDTH: from LO to MID with those to HI, at A and B, to DST at OUT
        mark(merges)
        val widths = Label()
        val pairs = Label()
        val merge = Label()
        val done = Label()
        val swap = Label()
        op(Op.PUSH_INT, MergeSort.RUN)
        store(WIDTH)
        mark(widths)
        unlessLess(WIDTH, N, done)
        op(Op.PUSH_INT, 0)
        store(LO)
        mark(pairs)
        unlessLess(LO, N, swap)
        least(LO, WIDTH, MID)
        least(MID, WIDTH, HI)
        move(LO, A)
        move(MID, B)
        move(LO, OUT)
        mark(merge)
        op(Op.HOSTED_REST, SORT_MERGE)
        val restA = Label()
        val restB = Label()
        val pairEnd = Label()
        val left = Label()
        unlessLess(A, MID, restB)
        unlessLess(B, HI, restA)
        elem(SRC, B)
        store(X)
        elem(SRC, A)
        store(Y)
        compare(X, Y, Op.LT, left)
        put(DST, OUT, X)
        step(B)
        step(OUT)
        jump(Op.JUMP, merge)
        mark(left)
        put(DST, OUT, Y)
        step(A)
        step(OUT)
        jump(Op.JUMP, merge)
        for ((at, from, to) in listOf(Triple(restA, A, MID), Triple(restB, B, HI))) {
            mark(at)
            unlessLess(from, to, pairEnd)
            elem(SRC, from)
            store(X)
            put(DST, OUT, X)
            step(from)
            step(OUT)
            jump(Op.JUMP, at)
        }
        mark(pairEnd)
        move(HI, LO)
        jump(Op.JUMP, pairs)
        mark(swap)
        load(SRC, DST)
        store(SRC)
        store(DST)
        load(WIDTH, WIDTH)
        op(Op.ADD)
        store(WIDTH)
        jump(Op.JUMP, widths)
        mark(done)
        if (id == MathIntrinsic.SORT) { load(O, SRC); op(Op.HOSTED_SORTED) } else load(SRC)
        op(Op.RETURN)
    }

    /** to = min(from + width, N); a run's width without [width]. */
    private fun least(from: Int, width: Int?, to: Int) {
        val all = Label()
        load(from)
        if (width == null) op(Op.PUSH_INT, MergeSort.RUN) else load(width)
        op(Op.ADD)
        store(to)
        unlessLess(HostedSite.N, to, all)
        move(HostedSite.N, to)
        mark(all)
    }
}
