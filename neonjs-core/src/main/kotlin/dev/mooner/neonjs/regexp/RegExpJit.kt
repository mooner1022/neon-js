package dev.mooner.neonjs.regexp

import dev.mooner.neonjs.interop.HostInvokers
import dev.mooner.neonjs.jit.CodeDefiner
import dev.mooner.neonjs.jit.CodeDefiners
import dev.mooner.neonjs.jit.JitClassWriter
import dev.mooner.neonjs.runtime.VmConfig
import dev.mooner.neonjs.unicode.CharRanges
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*
import java.util.concurrent.atomic.AtomicInteger

/** A program's generated code: what [RegExpMatcher] otherwise interprets. */
interface RegExpCode {
    /**
     * Runs the program on [m]'s captures and stack at [pos] of [input], and where it does not match there at the
     * positions after, up to [last]; whether it matched.
     */
    fun run(m: RegExpMatcher, pos: Int, input: String, last: Int): Boolean
}

/**
 * Compiles the programs matched often into a JVM method each, on a background thread. The method is the interpreter's
 * loop ([RegExpMatcher]) unrolled over the program: an instruction's code after another's, jumps as jumps, and the
 * same stack of choice points and undo records, whose resumption addresses are numbers of a switch. A program it does
 * not compile (too large a method for the platform's JIT) stays interpreted.
 *
 * What is done otherwise, all of it to the same matches:
 * - A greedy loop over one character set, followed by what cannot match a character of that set (`\d+\.`, `[^"]*"`),
 *   leaves no choice points, as each of them would fail at once ([exclusive]); another leaves one for all its lengths.
 * - Where the next character tells which way of a split can match, the other is not kept as a choice point.
 * - While there can be no choice point, a failure is the attempt's: captures are written without undo records.
 * - The search for where a match starts is in the method. A program that starts with a loop of the first kind
 *   (`[a-z]+@`, `\d{4}-`) is tried once in a run of the loop's characters: what follows the loop is the same for each
 *   start in it.
 *
 * `-Dneonjs.regexp.jit=false` turns it off; `-Dneonjs.regexp.jitThreshold=0` compiles every program before its first
 * match, on the calling thread (tests).
 */
internal object RegExpJit {
    val ENABLED = System.getProperty("neonjs.regexp.jit") != "false"
    /** The attempts at matching a program ([RegExpProgram.heat]) before it is compiled; 0: at once (tests set it). */
    @JvmField @Volatile var threshold: Int = Integer.getInteger("neonjs.regexp.jitThreshold", 1000)

    /** Longest program compiled, in ints. */
    private const val MAX_CODE = 4000
    /** Most captures of one SAVE_RESET compiled. */
    private const val MAX_RESET = 8

    private const val PREFIX = "dev.mooner.neonjs.jit.JSRegExp"
    private const val MATCHER = "dev/mooner/neonjs/regexp/RegExpMatcher"
    private const val STRING = "java/lang/String"
    private val counter = AtomicInteger()

    /** Programs compiled, and not, for tests. */
    @JvmField val made = AtomicInteger()
    @JvmField val refused = AtomicInteger()

    // two permanent implementations, linked before any generated one: see dev.mooner.neonjs.jit.ArtCha
    private object None : RegExpCode {
        override fun run(m: RegExpMatcher, pos: Int, input: String, last: Int) = false
    }

    private object AlsoNone : RegExpCode {
        override fun run(m: RegExpMatcher, pos: Int, input: String, last: Int) = false
    }

    private val permanent = arrayOf<RegExpCode>(None, AlsoNone)

    /** The code of [prog], or null while it has none; asks for it when the program is hot. */
    fun codeFor(prog: RegExpProgram, config: VmConfig): RegExpCode? {
        prog.compiled?.let { return it }
        if (prog.heat < threshold || !ENABLED || prog.jitAsked.get() || !prog.jitAsked.compareAndSet(false, true)) return null
        val definer = config.codeDefiner ?: CodeDefiners.default
        if (threshold > 0 && config.backgroundJit) {
            HostInvokers.inBackground { prog.compiled = compile(prog, definer) }
            return null
        }
        return compile(prog, definer).also { prog.compiled = it }
    }

    /** Generates and defines the code of [prog]; null where it stays interpreted. */
    fun compile(prog: RegExpProgram, definer: CodeDefiner): RegExpCode? {
        permanent.size
        val code = try {
            if (prog.code.size > MAX_CODE || !CodeDefiners.isUsable(definer)) null
            else {
                val name = PREFIX + counter.incrementAndGet()
                var bytes: ByteArray? = null
                // (what is done for speed is more code: where it is too much, without)
                for (lean in booleanArrayOf(false, true)) {
                    val gen = Gen(prog, lean)
                    bytes = gen.classFile(name.replace('.', '/'), definer.classFileVersion) ?: break
                    if (definer.compilesMethod(name, bytes, "run", gen.length)) break
                    bytes = null
                }
                if (bytes == null) null
                else definer.define(name, bytes, RegExpJit::class.java.classLoader).getDeclaredConstructor().newInstance() as RegExpCode
            }
        } catch (e: Exception) {
            if (System.getProperty("neonjs.jit.debug") != null) e.printStackTrace()
            null
        } catch (e: LinkageError) {
            if (System.getProperty("neonjs.jit.debug") != null) e.printStackTrace()
            null
        }
        (if (code != null) made else refused).incrementAndGet()
        return code
    }

    /**
     * The characters the instruction at [pc] matches, as an inversion list ([CharRanges]); of a case-insensitive
     * instruction, their canonical forms. Null for an instruction that does not match one character.
     */
    fun charSet(code: IntArray, pc: Int): IntArray? = when (code[pc]) {
        Op.CHAR, Op.CHAR_I -> code[pc + 1].let { if (it < 0) CharRanges.EMPTY else CharRanges.single(it) }
        Op.RANGE, Op.RANGE_I -> {
            // (sorted, and no two adjacent, as RegExpCompiler writes them)
            IntArray(2 * code[pc + 1]) { i -> code[pc + 6 + i] + (i and 1) }
        }
        Op.DOT -> CharRanges.op(CharRanges.ALL, LINE_TERMINATORS, CharRanges.OP_SUB)
        Op.ANY -> CharRanges.ALL
        Op.SPACE -> RegExpCompiler.spaceSet
        Op.NOT_SPACE -> CharRanges.op(CharRanges.ALL, RegExpCompiler.spaceSet, CharRanges.OP_SUB)
        else -> null
    }

    private val LINE_TERMINATORS = intArrayOf(10, 11, 13, 14, 0x2028, 0x202A)

    /**
     * Whether a greedy loop over the character matched at [x], left to [next], needs no choice points: going on at
     * [next] before a character of the loop's fails at once, or going on there never fails.
     */
    internal fun exclusive(code: IntArray, x: Int, next: Int): Boolean = exclusion(code, x, next) != 0

    /**
     * How a loop over the character matched at [x], left to [next], goes on there: [ALWAYS] matching (so that its most
     * characters are what it takes), [APART]: not before a character of the loop's; 0: neither.
     */
    internal fun exclusion(code: IntArray, x: Int, next: Int): Int {
        var pc = next
        // (what is saved on the way is undone where the path fails)
        for (steps in 0 until 16) when (code[pc]) {
            Op.SAVE_START, Op.SAVE_END, Op.SET_I32, Op.SET_CHAR_POS -> pc += Op.size(code, pc)
            Op.GOTO -> pc += 2 + code[pc + 1]
            Op.MATCH, Op.LOOKAHEAD_MATCH, Op.NEGATIVE_LOOKAHEAD_MATCH -> return ALWAYS
            Op.LINE_END -> return APART
            else -> {
                val a = charSet(code, x) ?: return 0
                val b = charSet(code, pc) ?: return 0
                val canonical = code[x] == Op.CHAR_I || code[x] == Op.RANGE_I
                if (canonical != (code[pc] == Op.CHAR_I || code[pc] == Op.RANGE_I)) return 0
                return if (CharRanges.isEmpty(CharRanges.op(a, b, CharRanges.OP_INTER))) APART else 0
            }
        }
        return 0
    }

    private const val ALWAYS = 1
    private const val APART = 2
    private const val INF = Int.MAX_VALUE

    /** A greedy loop over the one-character instruction at [x], [min] to [max] times, left to [after]. */
    private class Loop(@JvmField val x: Int, @JvmField val min: Int, @JvmField val max: Int, @JvmField val after: Int) {
        /** [exclusion]. */
        @JvmField var exclusion = 0
        /** Whether each of its characters is one code unit. */
        @JvmField var single = false
        val fixed get() = min == max
        /** Whether it leaves a choice point. */
        val leaves get() = !fixed && exclusion == 0
    }

    /** What the program starts with where that is a [loop] tried once in a run of its characters. */
    private class Leading(@JvmField val loop: Loop, @JvmField val slots: IntArray, @JvmField val boundary: Boolean)

    private class Gen(private val prog: RegExpProgram, /** Without what is more code. */ private val lean: Boolean) {
        private val code = prog.code
        private val unicode = prog.isUnicode
        private val slots = prog.captureCount * 2
        /** The slot of the matcher's captures and registers nothing reads. */
        private val scratch = slots + prog.registerCount
        private lateinit var mv: MethodVisitor
        /** The generated method's length in bytes. */
        var length = 0

        private val labels = HashMap<Int, Label>()
        /** Where backtracking resumes: the numbers on the stack are indices into it. */
        private val resume = ArrayList<Label>()
        /** Code apart from the program's, after it. */
        private val late = ArrayList<() -> Unit>()
        /** Where a path fails that may have left a choice point, and where one fails that cannot have. */
        private val fail = Label()
        private val nomatch = Label()
        /** How many instructions jump to an instruction. */
        private val jumps = HashMap<Int, Int>()
        private val loops = HashMap<Int, Loop?>()
        private val firsts = HashMap<Int, RegExpProgram.FirstSet?>()
        /** What is known before each instruction: whether it is reached, and with a choice point there may be. */
        private val state = ByteArray(code.size)
        /** The capture slots (of the first 64) written on every path to an instruction, and to a match. */
        private val written = LongArray(code.size)
        private var done = -1L
        private var leading: Leading? = null

        private fun label(pc: Int) = labels.getOrPut(pc) { Label() }
        private fun first(pc: Int) = if (lean) null else firsts.getOrPut(pc) { prog.firstSet(pc) }

        fun classFile(internal: String, version: Int): ByteArray? {
            if (!scan()) return null
            leading = leading()
            flow()
            val cw = JitClassWriter()
            cw.visit(version, ACC_PUBLIC or ACC_FINAL or ACC_SUPER, internal, null, "java/lang/Object", arrayOf("dev/mooner/neonjs/regexp/RegExpCode"))
            val init = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null)
            init.visitCode()
            init.visitVarInsn(ALOAD, 0)
            init.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            init.visitInsn(RETURN)
            init.visitMaxs(0, 0)
            init.visitEnd()
            mv = cw.visitMethod(ACC_PUBLIC or ACC_FINAL, "run", "(L$MATCHER;IL$STRING;I)Z", null, null)
            mv.visitCode()
            emit()
            val end = Label()
            mv.visitLabel(end)
            mv.visitMaxs(0, 0)
            mv.visitEnd()
            cw.visitEnd()
            val bytes = cw.toByteArray()
            length = end.offset
            return bytes
        }

        // ------------------------------------------------------------------ what the program does

        /** Collects the jumps; false for a program this does not compile. */
        private fun scan(): Boolean {
            var pc = 0
            while (pc < code.size) {
                val next = pc + Op.size(code, pc)
                when (code[pc]) {
                    Op.GOTO, Op.SPLIT_GOTO_FIRST, Op.SPLIT_NEXT_FIRST, Op.LOOP, Op.LOOP_SPLIT_GOTO_FIRST, Op.LOOP_SPLIT_NEXT_FIRST,
                    Op.LOOP_CHECK_ADV_SPLIT_GOTO_FIRST, Op.LOOP_CHECK_ADV_SPLIT_NEXT_FIRST, Op.NEGATIVE_LOOKAHEAD -> {
                        val to = next + code[next - 1]
                        jumps[to] = (jumps[to] ?: 0) + 1
                    }
                    // (a lookahead that matched goes on after its LOOKAHEAD_MATCH: emitted as falling through there)
                    Op.LOOKAHEAD -> if (code[next + code[next - 1] - 1] != Op.LOOKAHEAD_MATCH) return false
                    Op.SAVE_RESET -> if (code[pc + 2] - code[pc + 1] >= MAX_RESET) return false
                }
                pc = next
            }
            return true
        }

        private fun jumpsTo(pc: Int) = jumps[pc] ?: 0

        private fun matchesOne(op: Int) = when (op) {
            Op.CHAR, Op.CHAR_I, Op.DOT, Op.ANY, Op.SPACE, Op.NOT_SPACE, Op.RANGE, Op.RANGE_I -> true
            else -> false
        }

        /** Whether the characters matched at [pc] may be pairs: where the set has no surrogate and nothing above, none is. */
        private fun pairs(pc: Int) = unicode && charSet(code, pc)!!.let { it.isNotEmpty() && it[it.size - 1] > 0xD800 }

        /** The loop over one character starting at [pc] that is emitted as one, or null. */
        private fun loopAt(pc: Int): Loop? = loops.getOrPut(pc) {
            val l = findLoop(pc) ?: return@getOrPut null
            l.exclusion = exclusion(code, l.x, l.after)
            l.single = !pairs(l.x)
            if (l.fixed || l.single || l.exclusion != 0 && l.max == INF && l.min <= 1) l else null
        }

        private fun findLoop(pc: Int): Loop? {
            val op = code[pc]
            if (matchesOne(op)) {
                // X; SPLIT_GOTO_FIRST X
                val q = pc + Op.size(code, pc)
                return if (code[q] == Op.SPLIT_GOTO_FIRST && q + 2 + code[q + 1] == pc && jumpsTo(q) == 0) Loop(pc, 1, INF, q + 2) else null
            }
            if (op == Op.SET_I32) return countedLoop(pc)
            if (op != Op.SPLIT_NEXT_FIRST) return null
            val x = pc + 2
            val after = x + code[pc + 1]
            if (code[x] == Op.SET_I32 && jumpsTo(x) == 0) {
                // SPLIT_NEXT_FIRST after; a counted loop; after:
                val l = countedLoop(x) ?: return null
                return if (l.after == after && l.min <= 1) Loop(l.x, 0, l.max, after) else null
            }
            if (!matchesOne(code[x]) || jumpsTo(x) != 0) return null
            val q = x + Op.size(code, x)
            // SPLIT_NEXT_FIRST after; X; after:
            if (q == after) return Loop(x, 0, 1, after)
            // pc: SPLIT_NEXT_FIRST after; X; GOTO pc; after:
            return if (code[q] == Op.GOTO && q + 2 == after && after + code[q + 1] == pc && jumpsTo(q) == 0) Loop(x, 0, INF, after) else null
        }

        /** SET_I32 max; X; LOOP X, or LOOP_SPLIT_GOTO_FIRST (max - min) X. */
        private fun countedLoop(pc: Int): Loop? {
            val max = code[pc + 2]
            val x = pc + 3
            if (!matchesOne(code[x]) || jumpsTo(x) != 1) return null
            val q = x + Op.size(code, x)
            if (jumpsTo(q) != 0 || code[q] != Op.LOOP && code[q] != Op.LOOP_SPLIT_GOTO_FIRST || code[q + 1] != code[pc + 1]) return null
            val next = q + Op.size(code, q)
            if (next + code[next - 1] != x) return null
            // (its character is matched once before the count is looked at)
            return if (code[q] == Op.LOOP) Loop(x, max, max, next) else Loop(x, maxOf(1, max - code[q + 2]), max, next)
        }

        /**
         * The loop a match starts with, if the program is matched once only in a run of its characters: whatever start in
         * it leaves the loop at the run's end, and goes on there the same.
         */
        private fun leading(): Leading? {
            if (lean) return null
            var pc = 0
            while (pc < code.size) {
                if (code[pc] in Op.BACK_REFERENCE..Op.BACKWARD_BACK_REFERENCE_I) return null
                pc += Op.size(code, pc)
            }
            val saved = ArrayList<Int>()
            var boundary = false
            pc = 0
            while (true) {
                if (code[pc] == Op.SAVE_START) saved.add(2 * code[pc + 1])
                else if (code[pc] == Op.WORD_BOUNDARY && !boundary) boundary = true
                else break
                pc += Op.size(code, pc)
            }
            val l = loopAt(pc) ?: return null
            if (!l.single || l.min == 0 || l.exclusion == 0) return null
            if (boundary) {
                // in a run of word characters there is a boundary at its start only
                val f = RegExpProgram.FirstSet()
                prog.addFirstOf(f, l.x)
                if (f.other || f.low and WORD_LOW.inv() != 0L || f.high and WORD_HIGH.inv() != 0L) return null
            }
            return Leading(l, saved.toIntArray(), boundary)
        }

        /** Whether the ways of the split at [pc] are told apart by the next character alone. */
        private fun apart(a: RegExpProgram.FirstSet?, b: RegExpProgram.FirstSet?) =
            a != null && b != null && a.low and b.low == 0L && a.high and b.high == 0L && !(a.other && b.other)

        /** Finds [state] and [written]. */
        private fun flow() {
            val work = ArrayDeque<Int>()
            fun reach(pc: Int, choice: Boolean, w: Long) {
                val old = state[pc].toInt()
                val s = old or (if (choice) REACHED or CHOICE else REACHED)
                val all = if (old == 0) w else written[pc] and w
                if (s == old && all == written[pc]) return
                state[pc] = s.toByte()
                written[pc] = all
                work.add(pc)
            }
            fun slot(i: Int) = if (i < 64) 1L shl i else 0L
            val lead = leading
            if (lead != null) reach(lead.loop.after, false, lead.slots.fold(0L) { w, i -> w or slot(i) })
            else reach(0, false, 0)
            while (work.isNotEmpty()) {
                val pc = work.removeLast()
                val c = choice(pc)
                val w = written[pc]
                val l = loopAt(pc)
                if (l != null) {
                    reach(l.after, c || l.leaves, w)
                    continue
                }
                val next = pc + Op.size(code, pc)
                when (code[pc]) {
                    Op.MATCH -> done = done and w
                    Op.NEGATIVE_LOOKAHEAD_MATCH -> {}
                    Op.GOTO -> reach(next + code[next - 1], c, w)
                    Op.SPLIT_NEXT_FIRST, Op.SPLIT_GOTO_FIRST -> {
                        val to = next + code[next - 1]
                        val a = if (code[pc] == Op.SPLIT_NEXT_FIRST) next else to
                        val b = if (code[pc] == Op.SPLIT_NEXT_FIRST) to else next
                        reach(a, c || !apart(first(a), first(b)), w)
                        reach(b, c, w)
                    }
                    Op.LOOKAHEAD, Op.LOOKAHEAD_MATCH -> reach(next, true, w)
                    Op.NEGATIVE_LOOKAHEAD -> {
                        reach(next, true, w)
                        reach(next + code[next - 1], c, w)
                    }
                    Op.LOOP -> {
                        reach(next + code[next - 1], c, w)
                        reach(next, c, w)
                    }
                    Op.LOOP_SPLIT_GOTO_FIRST, Op.LOOP_CHECK_ADV_SPLIT_GOTO_FIRST -> {
                        reach(next + code[next - 1], true, w)
                        reach(next, c, w)
                    }
                    Op.LOOP_SPLIT_NEXT_FIRST, Op.LOOP_CHECK_ADV_SPLIT_NEXT_FIRST -> {
                        reach(next + code[next - 1], c, w)
                        reach(next, true, w)
                    }
                    Op.SAVE_START, Op.SAVE_END -> reach(next, c, w or slot(2 * code[pc + 1] + (code[pc] - Op.SAVE_START)))
                    Op.SAVE_RESET -> {
                        var r = w
                        for (i in 2 * code[pc + 1]..2 * code[pc + 2] + 1) r = r or slot(i)
                        reach(next, c, r)
                    }
                    Op.BACK_REFERENCE, Op.BACK_REFERENCE_I, Op.BACKWARD_BACK_REFERENCE, Op.BACKWARD_BACK_REFERENCE_I -> {
                        // (reads captures before there is a match)
                        done = 0
                        reach(next, c, w)
                    }
                    else -> reach(next, c, w)
                }
            }
        }

        private fun reached(pc: Int) = state[pc].toInt() != 0
        /** Whether there may be a choice point before the instruction at [pc]. */
        private fun choice(pc: Int) = state[pc].toInt() and CHOICE != 0
        private fun failure(pc: Int) = if (choice(pc)) fail else nomatch

        // ------------------------------------------------------------------ small pieces

        private fun int(v: Int) = when (v) {
            in -1..5 -> mv.visitInsn(ICONST_0 + v)
            in Byte.MIN_VALUE..Byte.MAX_VALUE -> mv.visitIntInsn(BIPUSH, v)
            in Short.MIN_VALUE..Short.MAX_VALUE -> mv.visitIntInsn(SIPUSH, v)
            else -> mv.visitLdcInsn(v)
        }

        private fun load(v: Int) = mv.visitVarInsn(ILOAD, v)
        private fun store(v: Int) = mv.visitVarInsn(ISTORE, v)
        private fun copy(from: Int, to: Int) { load(from); store(to) }
        private fun jump(op: Int, l: Label) = mv.visitJumpInsn(op, l)
        private fun matcher() = mv.visitVarInsn(ALOAD, M)
        private fun call(name: String, desc: String) = mv.visitMethodInsn(INVOKEVIRTUAL, MATCHER, name, desc, false)
        private fun static(name: String, desc: String) = mv.visitMethodInsn(INVOKESTATIC, MATCHER, name, desc, false)

        /** C = the code unit at [at] + [off]. */
        private fun charAt(at: Int, off: Int = 0) {
            mv.visitVarInsn(ALOAD, S); load(at)
            if (off != 0) { int(off); mv.visitInsn(IADD) }
            mv.visitMethodInsn(INVOKEVIRTUAL, STRING, "charAt", "(I)C", false)
            store(C)
        }

        /** st = m.grow(st, sp + n) where the stack has no room for [n] more. */
        private fun ensure(n: Int) {
            val ok = Label()
            load(SP); int(n); mv.visitInsn(IADD)
            mv.visitVarInsn(ALOAD, ST); mv.visitInsn(ARRAYLENGTH)
            jump(IF_ICMPLE, ok)
            matcher(); mv.visitVarInsn(ALOAD, ST); load(SP); int(n); mv.visitInsn(IADD)
            call("grow", "([II)[I")
            mv.visitVarInsn(ASTORE, ST)
            mv.visitLabel(ok)
        }

        /** st[sp + at] = what [value] pushes. */
        private inline fun put(at: Int, value: () -> Unit) {
            mv.visitVarInsn(ALOAD, ST)
            load(SP)
            if (at != 0) { int(at); mv.visitInsn(IADD) }
            value()
            mv.visitInsn(IASTORE)
        }

        private fun cap(idx: Int) { mv.visitVarInsn(ALOAD, CAP); int(idx); mv.visitInsn(IALOAD) }

        private inline fun setCap(idx: Int, value: () -> Unit) {
            mv.visitVarInsn(ALOAD, CAP); int(idx); value(); mv.visitInsn(IASTORE)
        }

        /** Pushes the undo record of capture slot [idx] (room for it is there), at sp + [at]. */
        private fun undo(idx: Int, at: Int = 0) {
            put(at) { int(idx) }
            put(at + 1) { cap(idx) }
        }

        private fun poll(steps: () -> Unit = { mv.visitIincInsn(IC, -1) }) {
            val ok = Label()
            steps()
            load(IC)
            jump(IFGT, ok)
            matcher(); call("check", "()I"); store(IC)
            mv.visitLabel(ok)
        }

        /** [poll] after the characters from [from] to [to] were looked at. */
        private fun pollFor(from: Int, to: Int) = poll { load(IC); load(to); mv.visitInsn(ISUB); load(from); mv.visitInsn(IADD); store(IC) }

        /** Pushes a choice point resuming at [alt] (null: of a lookahead that is only popped). */
        private fun choicePoint(alt: Label?, state: Int) {
            ensure(3)
            put(0) { int(if (alt == null) 0 else resume.indexOf(alt).let { i -> if (i >= 0) i else { resume.add(alt); resume.size - 1 } }) }
            put(1) { load(POS) }
            put(2) { load(BP); int(2); mv.visitInsn(ISHL); if (state != 0) { int(state); mv.visitInsn(IOR) } }
            mv.visitIincInsn(SP, 3)
            copy(SP, BP)
        }

        private fun goto(from: Int, to: Int) {
            if (to <= from) poll()
            jump(GOTO, label(to))
        }

        /** The label a conditional jump from [from] to [to] goes to. */
        private fun way(from: Int, to: Int): Label {
            if (to > from) return label(to)
            val l = Label()
            late.add { mv.visitLabel(l); goto(from, to) }
            return l
        }

        // ------------------------------------------------------------------ one character

        /** Matches the one character of the instruction at [pc] and moves past it, or jumps to [no] (the position kept). */
        private fun one(pc: Int, no: Label) {
            load(POS); load(END); jump(IF_ICMPGE, no)
            charAt(POS)
            val pairs = pairs(pc)
            if (pairs) {
                mv.visitVarInsn(ALOAD, S); load(POS); load(C); static("codePoint", "(L$STRING;II)I"); store(C)
            }
            test(pc, no)
            mv.visitIincInsn(POS, 1)
            if (pairs) {
                val single = Label()
                load(C); int(0xFFFF); jump(IF_ICMPLE, single)
                mv.visitIincInsn(POS, 1)
                mv.visitLabel(single)
            }
        }

        /** To [no] unless the instruction at [pc] matches the character C. */
        private fun test(pc: Int, no: Label) {
            when (code[pc]) {
                Op.CHAR -> { load(C); int(code[pc + 1]); jump(IF_ICMPNE, no) }
                Op.CHAR_I -> charIgnoringCase(code[pc + 1], no)
                Op.RANGE, Op.RANGE_I -> range(pc, no)
                Op.DOT -> {
                    val yes = Label()
                    val high = Label()
                    load(C); int(13); jump(IF_ICMPGT, high)
                    load(C); int(10); jump(IF_ICMPEQ, no)
                    load(C); int(13); jump(IF_ICMPEQ, no)
                    jump(GOTO, yes)
                    mv.visitLabel(high)
                    load(C); int(1.inv()); mv.visitInsn(IAND); int(0x2028); jump(IF_ICMPEQ, no)
                    mv.visitLabel(yes)
                }
                Op.SPACE -> { load(C); static("isSpace", "(I)Z"); jump(IFEQ, no) }
                Op.NOT_SPACE -> { load(C); static("isSpace", "(I)Z"); jump(IFNE, no) }
            }
        }

        /** Canonicalize of an ASCII character, as RegExpMatcher.canon. */
        private fun canonAscii(c: Int): Int =
            if (unicode) (if (c in 'A'.code..'Z'.code) c + 32 else c) else (if (c in 'a'.code..'z'.code) c - 32 else c)

        private fun charIgnoringCase(v: Int, no: Label) {
            val yes = Label()
            val high = Label()
            load(C); int(128); jump(IF_ICMPGE, high)
            val ascii = (0 until 128).filter { canonAscii(it) == v }
            for (c in ascii) { load(C); int(c); jump(IF_ICMPEQ, yes) }
            jump(GOTO, no)
            mv.visitLabel(high)
            matcher(); load(C); call("canon", "(I)I"); int(v); jump(IF_ICMPNE, no)
            mv.visitLabel(yes)
        }

        private fun range(pc: Int, no: Label) {
            val n = code[pc + 1]
            val ic = code[pc] == Op.RANGE_I
            val yes = Label()
            if (!ic && n in 1..2) {
                for (i in 0 until n) {
                    val lo = code[pc + 6 + 2 * i]
                    val hi = code[pc + 7 + 2 * i]
                    if (lo > 0) { load(C); int(lo); jump(IF_ICMPLT, no) }
                    if (hi < 0x10FFFF) { load(C); int(hi); if (i == n - 1) jump(IF_ICMPGT, no) else jump(IF_ICMPLE, yes) }
                    else break
                }
                mv.visitLabel(yes)
                return
            }
            var low = 0L
            var high = 0L
            for (c in 0 until 128) {
                val x = if (ic) canonAscii(c) else c
                if (code[pc + 2 + (x ushr 5)] and (1 shl (x and 31)) == 0) continue
                if (c < 64) low = low or (1L shl c) else high = high or (1L shl (c - 64))
            }
            val other = Label()
            ascii(low, high, no, yes, other)
            mv.visitLabel(other)
            if (!ic && (n == 0 || code[pc + 7 + 2 * (n - 1)] < 128)) jump(GOTO, no)
            else { matcher(); int(pc); load(C); call("inRange", "(II)Z"); jump(IFEQ, no) }
            mv.visitLabel(yes)
        }

        /** To [yes] where C, below 128, is of [low] and [high], else to [no]; to [other] from 128 on. */
        private fun ascii(low: Long, high: Long, no: Label, yes: Label, other: Label) {
            val upper = Label()
            load(C); int(128); jump(IF_ICMPGE, other)
            load(C); int(64); jump(IF_ICMPGE, upper)
            bit(low, no, yes)
            mv.visitLabel(upper)
            bit(high, no, yes)
        }

        /** To [yes] where bit (c mod 64) of [bits] is set, else to [no]. */
        private fun bit(bits: Long, no: Label, yes: Label) {
            if (bits == 0L || bits == -1L) { jump(GOTO, if (bits == 0L) no else yes); return }
            mv.visitLdcInsn(bits); load(C); mv.visitInsn(LUSHR); mv.visitInsn(L2I); int(1); mv.visitInsn(IAND)
            jump(IFEQ, no)
            jump(GOTO, yes)
        }

        /** To [no] unless the character C is of [f]. */
        private fun test(f: RegExpProgram.FirstSet, no: Label) {
            val n = java.lang.Long.bitCount(f.low) + java.lang.Long.bitCount(f.high)
            if (f.other) {
                if (n == 128) return
                if (n == 127) {
                    val c = if (f.low != -1L) java.lang.Long.numberOfTrailingZeros(f.low.inv()) else 64 + java.lang.Long.numberOfTrailingZeros(f.high.inv())
                    load(C); int(c); jump(IF_ICMPEQ, no)
                    return
                }
            } else if (n > 0) {
                val from = if (f.low != 0L) java.lang.Long.numberOfTrailingZeros(f.low) else 64 + java.lang.Long.numberOfTrailingZeros(f.high)
                val to = if (f.high != 0L) 127 - java.lang.Long.numberOfLeadingZeros(f.high) else 63 - java.lang.Long.numberOfLeadingZeros(f.low)
                if (n == 1) { load(C); int(from); jump(IF_ICMPNE, no); return }
                if (to - from + 1 == n) {
                    if (from > 0) { load(C); int(from); jump(IF_ICMPLT, no) }
                    load(C); int(to); jump(IF_ICMPGT, no)
                    return
                }
            }
            val yes = Label()
            ascii(f.low, f.high, no, yes, if (f.other) yes else no)
            mv.visitLabel(yes)
        }

        // ------------------------------------------------------------------ where a match starts

        /** Returns whether there was a match, with what the matcher keeps between matches. */
        private fun leave(matched: Boolean) {
            matcher(); mv.visitVarInsn(ALOAD, ST); mv.visitFieldInsn(PUTFIELD, MATCHER, "stack", "[I")
            matcher(); load(IC); mv.visitFieldInsn(PUTFIELD, MATCHER, "interruptCounter", "I")
            int(if (matched) 1 else 0)
            mv.visitInsn(IRETURN)
        }

        /** What an attempt starts with: captures no path to a match may have left as they were, and an empty stack. */
        private fun clear() {
            val open = (0 until slots).filter { it >= 64 || done ushr it and 1L == 0L }
            if (open.size > 16) {
                mv.visitVarInsn(ALOAD, CAP); int(0); int(slots); int(-1)
                mv.visitMethodInsn(INVOKESTATIC, "java/util/Arrays", "fill", "([IIII)V", false)
            } else for (i in open) setCap(i) { int(-1) }
            int(0); store(SP)
            int(0); store(BP)
        }

        private fun start(none: Label) {
            mv.visitVarInsn(ALOAD, S); mv.visitMethodInsn(INVOKEVIRTUAL, STRING, "length", "()I", false); store(END)
            matcher(); mv.visitFieldInsn(GETFIELD, MATCHER, "cap", "[I"); mv.visitVarInsn(ASTORE, CAP)
            matcher(); mv.visitFieldInsn(GETFIELD, MATCHER, "stack", "[I"); mv.visitVarInsn(ASTORE, ST)
            matcher(); mv.visitFieldInsn(GETFIELD, MATCHER, "interruptCounter", "I"); store(IC)
            for (v in intArrayOf(SP, BP, C, T, E)) { int(0); store(v) }
            copy(P, POS)
            // the positions looked at for a match's first character
            val whole = Label()
            val limit = Label()
            load(LAST); load(END); jump(IF_ICMPGE, whole)
            load(LAST); int(1); mv.visitInsn(IADD); store(LIM)
            jump(GOTO, limit)
            mv.visitLabel(whole)
            copy(END, LIM)
            mv.visitLabel(limit)
        }

        /** P = the first position from P on, before LIM, whose character [test] lets pass; to [none] if there is none. */
        private inline fun seek(none: Label, test: (Label) -> Unit) {
            val loop = Label()
            val miss = Label()
            val found = Label()
            copy(P, T)
            mv.visitLabel(loop)
            load(P); load(LIM); jump(IF_ICMPGE, none)
            charAt(P)
            test(miss)
            jump(GOTO, found)
            mv.visitLabel(miss)
            mv.visitIincInsn(P, 1)
            jump(GOTO, loop)
            mv.visitLabel(found)
            pollFor(T, P)
        }

        /** POS = the end of the run of the characters of [x] it is in, or [max] after P. */
        private fun runOn(x: Int, max: Int) {
            val loop = Label()
            val done = Label()
            copy(POS, T)
            mv.visitLabel(loop)
            if (max != INF) { load(POS); load(P); mv.visitInsn(ISUB); int(max); jump(IF_ICMPGE, done) }
            load(POS); load(END); jump(IF_ICMPGE, done)
            charAt(POS)
            test(x, done)
            mv.visitIincInsn(POS, 1)
            jump(GOTO, loop)
            mv.visitLabel(done)
            pollFor(T, POS)
        }

        /** Finds the runs of [lead]'s characters and goes on after each, from the one start in it there is to try. */
        private fun searchRuns(lead: Leading, none: Label) {
            val l = lead.loop
            val search = Label()
            val begin = Label()
            mv.visitLabel(search)
            seek(none) { test(l.x, it) }
            if (lead.boundary) {
                // not at a boundary: nor is another start in the run
                val inside = Label()
                val start = Label()
                load(P); jump(IFEQ, start)
                charAt(P, -1)
                ascii(WORD_LOW, WORD_HIGH, start, inside, start)
                mv.visitLabel(start)
                late.add {
                    mv.visitLabel(inside)
                    copy(P, POS)
                    runOn(l.x, INF)
                    copy(POS, P)
                    jump(GOTO, search)
                }
            }
            load(P); int(1); mv.visitInsn(IADD); store(POS)
            if (l.max != 1) runOn(l.x, l.max)
            copy(POS, E)
            if (l.min > 1) { load(POS); load(P); mv.visitInsn(ISUB); int(l.min); jump(IF_ICMPLT, nomatch) }
            if (l.max != INF && l.exclusion == APART) {
                // a run longer than the loop: its last characters
                load(POS); load(P); mv.visitInsn(ISUB); int(l.max); jump(IF_ICMPNE, begin)
                load(POS); load(END); jump(IF_ICMPGE, begin)
                charAt(POS)
                test(l.x, begin)
                if (!lead.boundary) { load(P); load(LAST); jump(IF_ICMPGE, none) }
                runOn(l.x, INF)
                copy(POS, E)
                if (lead.boundary) jump(GOTO, nomatch)
                else {
                    load(POS); int(l.max); mv.visitInsn(ISUB); store(P)
                    load(P); load(LAST); jump(IF_ICMPGT, none)
                }
            }
            mv.visitLabel(begin)
            clear()
            for (i in lead.slots) setCap(i) { load(P) }
            jump(GOTO, label(l.after))
            late.add {
                mv.visitLabel(nomatch)
                copy(E, P)
                jump(GOTO, search)
            }
        }

        /** Tries the positions a match can start at one after the other. */
        private fun searchEach(none: Label) {
            val attempt = Label()
            val search = Label()
            val kind = prog.startKind
            val seeks = kind != RegExpProgram.START_ANY && kind != RegExpProgram.START_ANCHOR
            if (seeks) {
                // (one position to try: no search)
                load(P); load(LAST); jump(IF_ICMPEQ, attempt)
                mv.visitLabel(search)
                if (kind == RegExpProgram.START_CHAR && prog.startArg < 0x10000) {
                    mv.visitVarInsn(ALOAD, S); int(prog.startArg); load(P)
                    mv.visitMethodInsn(INVOKEVIRTUAL, STRING, "indexOf", "(II)I", false); store(P)
                    load(P); jump(IFLT, none)
                    load(P); load(LAST); jump(IF_ICMPGT, none)
                } else {
                    var x = 0
                    while (!matchesOne(code[x]) && kind != RegExpProgram.START_SET) x += Op.size(code, x)
                    if (kind == RegExpProgram.START_SET || pairs(x)) {
                        val f = RegExpProgram.FirstSet(prog.startLow, prog.startHigh, prog.startOther)
                        if (kind != RegExpProgram.START_SET) prog.addFirstOf(f, x)
                        seek(none) { test(f, it) }
                    } else seek(none) { test(x, it) }
                }
            }
            mv.visitLabel(attempt)
            copy(P, POS)
            clear()
            late.add {
                mv.visitLabel(nomatch)
                load(P); load(LAST); jump(IF_ICMPGE, none)
                if (unicode) {
                    // (over a pair: P is before the end)
                    val single = Label()
                    charAt(P)
                    mv.visitVarInsn(ALOAD, S); load(P); load(C); static("codePoint", "(L$STRING;II)I"); int(0xFFFF); jump(IF_ICMPLE, single)
                    mv.visitIincInsn(P, 1)
                    mv.visitLabel(single)
                }
                mv.visitIincInsn(P, 1)
                poll()
                jump(GOTO, if (seeks) search else attempt)
            }
        }

        // ------------------------------------------------------------------ the program

        private fun emit() {
            val none = Label()
            start(none)
            val lead = leading
            if (lead != null) searchRuns(lead, none) else searchEach(none)
            var pc = 0
            while (pc < code.size) {
                val l = if (reached(pc)) loopAt(pc) else null
                val next = l?.after ?: (pc + Op.size(code, pc))
                if (reached(pc)) {
                    mv.visitLabel(label(pc))
                    if (l != null) loop(l, pc) else instruction(pc, code[pc], next)
                }
                pc = next
            }
            var i = 0
            while (i < late.size) late[i++]()
            if (resume.isNotEmpty() || state.any { it.toInt() and CHOICE != 0 }) backtrack()
            mv.visitLabel(none)
            leave(false)
        }

        /** The loop [l] at [pc]: as far as it goes, with a choice point for its other lengths where they may match ([Loop.leaves]). */
        private fun loop(l: Loop, pc: Int) {
            val no = failure(pc)
            if (l.fixed) {
                if (l.min <= 3) repeat(l.min) { one(l.x, no) }
                else {
                    val loop = Label()
                    int(l.min); store(T)
                    mv.visitLabel(loop)
                    one(l.x, no)
                    mv.visitIincInsn(T, -1)
                    load(T); jump(IFGT, loop)
                    poll { load(IC); int(l.min); mv.visitInsn(ISUB); store(IC) }
                }
                return
            }
            val done = Label()
            copy(POS, T)
            if (l.max == 1) {
                one(l.x, done)
                mv.visitLabel(done)
            } else {
                val loop = Label()
                mv.visitLabel(loop)
                if (l.max != INF) { load(POS); load(T); mv.visitInsn(ISUB); int(l.max); jump(IF_ICMPGE, done) }
                one(l.x, done)
                jump(GOTO, loop)
                mv.visitLabel(done)
                pollFor(T, POS)
            }
            if (l.min > 0) { load(POS); load(T); mv.visitInsn(ISUB); int(l.min); jump(IF_ICMPLT, no) }
            if (!l.leaves) return
            // T: the least position to go on at
            if (l.min > 0) { load(T); int(l.min); mv.visitInsn(IADD); store(T) }
            val back = Label()
            val last = Label()
            val again = Label()
            mv.visitLabel(back)
            val f = first(l.after)
            if (f != null) {
                // the last one before a character that can follow
                val ok = Label()
                val less = Label()
                load(POS); load(END); jump(IF_ICMPGE, less)
                charAt(POS)
                test(f, less)
                jump(GOTO, ok)
                mv.visitLabel(less)
                load(POS); load(T); jump(IF_ICMPLE, no)
                mv.visitIincInsn(POS, -1)
                jump(GOTO, back)
                mv.visitLabel(ok)
            }
            load(POS); load(T); jump(IF_ICMPLE, last)
            // (as an undo record of the slot nothing reads: what else goes over the stack passes it)
            ensure(2)
            put(0) { int(scratch) }
            put(1) { load(T) }
            mv.visitIincInsn(SP, 2)
            choicePoint(again, RegExpMatcher.STATE_SPLIT)
            mv.visitLabel(last)
            late.add {
                mv.visitLabel(again)
                mv.visitIincInsn(SP, -2)
                mv.visitVarInsn(ALOAD, ST); load(SP); int(1); mv.visitInsn(IADD); mv.visitInsn(IALOAD); store(T)
                mv.visitIincInsn(POS, -1)
                jump(GOTO, back)
            }
        }

        /** Goes on at [a], and at [b] where that fails; only at one of them where the next character tells ([first]). */
        private fun split(pc: Int, a: Int, b: Int) {
            val next = pc + 2
            val fa = first(a)
            val fb = first(b)
            fun toFirst() { if (a != next) goto(pc, a) }
            if (fa == null && fb == null) {
                choicePoint(label(b), RegExpMatcher.STATE_SPLIT)
                toFirst()
                return
            }
            val other = way(pc, b)
            load(POS); load(END); jump(IF_ICMPGE, if (fa == null) label(a).takeIf { a > pc } ?: way(pc, a) else if (fb == null) other else failure(pc))
            charAt(POS)
            if (fa != null) test(fa, other)
            if (!apart(fa, fb)) {
                val only = Label()
                if (fb != null) test(fb, only)
                choicePoint(label(b), RegExpMatcher.STATE_SPLIT)
                mv.visitLabel(only)
            }
            toFirst()
        }

        private fun out(field: String, local: Int) { matcher(); mv.visitFieldInsn(GETFIELD, MATCHER, field, "I"); store(local) }

        private fun instruction(pc: Int, op: Int, next: Int) {
            val no = failure(pc)
            when (op) {
                Op.CHAR, Op.CHAR_I, Op.DOT, Op.ANY, Op.SPACE, Op.NOT_SPACE, Op.RANGE, Op.RANGE_I -> one(pc, no)
                Op.MATCH -> leave(true)
                Op.GOTO -> goto(pc, next + code[pc + 1])
                Op.SPLIT_NEXT_FIRST -> split(pc, next, next + code[pc + 1])
                Op.SPLIT_GOTO_FIRST -> split(pc, next + code[pc + 1], next)
                Op.LOOKAHEAD -> choicePoint(null, RegExpMatcher.STATE_LOOKAHEAD)
                Op.NEGATIVE_LOOKAHEAD -> choicePoint(label(next + code[pc + 1]), RegExpMatcher.STATE_NEGATIVE_LOOKAHEAD)
                Op.LOOKAHEAD_MATCH -> {
                    matcher(); mv.visitVarInsn(ALOAD, ST); load(SP); load(BP); call("lookaheadMatch", "([III)V")
                    out("outSp", SP); out("outBp", BP); out("outPos", POS)
                }
                Op.NEGATIVE_LOOKAHEAD_MATCH -> {
                    matcher(); mv.visitVarInsn(ALOAD, ST); load(SP); load(BP); call("negativeLookaheadMatch", "([III)V")
                    out("outSp", SP); out("outBp", BP)
                    jump(GOTO, fail)
                }
                Op.LINE_START -> { load(POS); jump(IFNE, no) }
                Op.LINE_START_M -> {
                    val yes = Label()
                    load(POS); jump(IFEQ, yes)
                    lineTerminator(-1, no)
                    mv.visitLabel(yes)
                }
                Op.LINE_END -> { load(POS); load(END); jump(IF_ICMPNE, no) }
                Op.LINE_END_M -> {
                    val yes = Label()
                    load(POS); load(END); jump(IF_ICMPEQ, yes)
                    lineTerminator(0, no)
                    mv.visitLabel(yes)
                }
                Op.SAVE_START, Op.SAVE_END -> {
                    val idx = 2 * code[pc + 1] + (op - Op.SAVE_START)
                    if (choice(pc)) {
                        ensure(2)
                        undo(idx)
                        mv.visitIincInsn(SP, 2)
                    }
                    setCap(idx) { load(POS) }
                }
                Op.SAVE_RESET -> {
                    val n = code[pc + 2] - code[pc + 1] + 1
                    val undone = choice(pc)
                    if (n > 0) {
                        if (undone) ensure(4 * n)
                        for (i in 0 until 2 * n) {
                            val idx = 2 * code[pc + 1] + i
                            if (undone) undo(idx, 2 * i)
                            setCap(idx) { int(-1) }
                        }
                        if (undone) mv.visitIincInsn(SP, 4 * n)
                    }
                }
                Op.SET_I32 -> setRegister(pc, slots + code[pc + 1]) { int(code[pc + 2]) }
                Op.SET_CHAR_POS -> setRegister(pc, slots + code[pc + 1]) { load(POS) }
                Op.CHECK_ADVANCE -> { cap(slots + code[pc + 1]); load(POS); jump(IF_ICMPEQ, no) }
                Op.LOOP, Op.LOOP_SPLIT_GOTO_FIRST, Op.LOOP_SPLIT_NEXT_FIRST, Op.LOOP_CHECK_ADV_SPLIT_GOTO_FIRST,
                Op.LOOP_CHECK_ADV_SPLIT_NEXT_FIRST -> counted(pc, op, next)
                Op.WORD_BOUNDARY, Op.NOT_WORD_BOUNDARY -> boundary(op == Op.WORD_BOUNDARY, no)
                Op.WORD_BOUNDARY_I, Op.NOT_WORD_BOUNDARY_I -> {
                    mv.visitVarInsn(ALOAD, S); load(POS); int(1)
                    static("wordBoundary", "(L$STRING;IZ)Z")
                    jump(if (op == Op.WORD_BOUNDARY_I) IFEQ else IFNE, no)
                }
                Op.BACK_REFERENCE, Op.BACK_REFERENCE_I, Op.BACKWARD_BACK_REFERENCE, Op.BACKWARD_BACK_REFERENCE_I -> {
                    matcher(); int(pc); load(POS); call("backReference", "(II)I"); store(T)
                    load(T); jump(IFLT, no)
                    copy(T, POS)
                }
                Op.STRING_SET -> {
                    matcher(); int(code[pc + 1]); load(POS); call("stringGroup", "(II)I"); store(T)
                    load(T); jump(IFLT, no)
                    copy(T, POS)
                }
                Op.PREV -> {
                    load(POS); jump(IFEQ, no)
                    mv.visitIincInsn(POS, -1)
                    if (unicode) {
                        // (onto the first half of a pair)
                        val single = Label()
                        load(POS); jump(IFEQ, single)
                        charAt(POS, -1)
                        mv.visitVarInsn(ALOAD, S); load(POS); int(1); mv.visitInsn(ISUB); load(C)
                        static("codePoint", "(L$STRING;II)I"); int(0xFFFF); jump(IF_ICMPLE, single)
                        mv.visitIincInsn(POS, -1)
                        mv.visitLabel(single)
                    }
                }
                else -> throw IllegalStateException("bad regexp opcode $op")
            }
        }

        /** To [no] unless there is a word boundary at the position, or where it is not [wanted] unless there is none. */
        private fun boundary(wanted: Boolean, no: Label) {
            val yes = Label()
            val both = if (wanted) yes else no
            val same = if (wanted) no else yes
            val after = Label()
            val notAfter = Label()
            load(POS); jump(IFEQ, notAfter)
            charAt(POS, -1)
            ascii(WORD_LOW, WORD_HIGH, notAfter, after, notAfter)
            mv.visitLabel(after)
            load(POS); load(END); jump(IF_ICMPGE, both)
            charAt(POS)
            ascii(WORD_LOW, WORD_HIGH, both, same, both)
            mv.visitLabel(notAfter)
            load(POS); load(END); jump(IF_ICMPGE, same)
            charAt(POS)
            ascii(WORD_LOW, WORD_HIGH, same, both, same)
            mv.visitLabel(yes)
        }

        /** To [no] unless the character at the position + [at] is a line terminator. */
        private fun lineTerminator(at: Int, no: Label) {
            val yes = Label()
            charAt(POS, at)
            load(C); int(10); jump(IF_ICMPEQ, yes)
            load(C); int(13); jump(IF_ICMPEQ, yes)
            load(C); int(1.inv()); mv.visitInsn(IAND); int(0x2028); jump(IF_ICMPNE, no)
            mv.visitLabel(yes)
        }

        /** cap[idx] = [value], its old value saved unless it was since the last choice point, or there is none. */
        private inline fun setRegister(pc: Int, idx: Int, value: () -> Unit) {
            if (choice(pc)) {
                val saved = Label()
                mv.visitVarInsn(ALOAD, ST); load(SP); load(BP); int(idx); static("saved", "([IIII)Z")
                jump(IFNE, saved)
                ensure(2)
                undo(idx)
                mv.visitIincInsn(SP, 2)
                mv.visitLabel(saved)
            }
            setCap(idx, value)
        }

        /** The end of a counted loop's iteration. */
        private fun counted(pc: Int, op: Int, next: Int) {
            val idx = slots + code[pc + 1]
            val to = next + code[next - 1]
            cap(idx); int(1); mv.visitInsn(ISUB); store(T)
            setRegister(pc, idx) { load(T) }
            val done = Label()
            if (op == Op.LOOP) {
                load(T); jump(IFEQ, done)
                poll()
                jump(GOTO, label(to))
                mv.visitLabel(done)
                return
            }
            val limit = code[pc + 2]
            val optional = Label()
            load(T); int(limit); jump(IF_ICMPLE, optional)
            // mandatory iterations
            poll()
            jump(GOTO, label(to))
            mv.visitLabel(optional)
            if (op == Op.LOOP_CHECK_ADV_SPLIT_GOTO_FIRST || op == Op.LOOP_CHECK_ADV_SPLIT_NEXT_FIRST) {
                val advanced = Label()
                cap(idx + 1); load(POS); jump(IF_ICMPNE, advanced)
                load(T); int(limit); jump(IF_ICMPNE, failure(pc))
                mv.visitLabel(advanced)
            }
            load(T); jump(IFEQ, done)
            if (op == Op.LOOP_SPLIT_NEXT_FIRST || op == Op.LOOP_CHECK_ADV_SPLIT_NEXT_FIRST) choicePoint(label(to), RegExpMatcher.STATE_SPLIT)
            else {
                choicePoint(label(next), RegExpMatcher.STATE_SPLIT)
                jump(GOTO, label(to))
            }
            mv.visitLabel(done)
        }

        /** Where a path fails that may have left a choice point: undoes to the last one and resumes there. */
        private fun backtrack() {
            mv.visitLabel(fail)
            load(BP); jump(IFEQ, nomatch)
            val some = Label()
            mv.visitLabel(some)
            val undone = Label()
            load(SP); load(BP); jump(IF_ICMPLE, undone)
            mv.visitVarInsn(ALOAD, CAP)
            mv.visitVarInsn(ALOAD, ST); load(SP); int(2); mv.visitInsn(ISUB); mv.visitInsn(IALOAD)
            mv.visitVarInsn(ALOAD, ST); load(SP); int(1); mv.visitInsn(ISUB); mv.visitInsn(IALOAD)
            mv.visitInsn(IASTORE)
            mv.visitIincInsn(SP, -2)
            jump(GOTO, some)
            mv.visitLabel(undone)
            mv.visitVarInsn(ALOAD, ST); load(SP); int(2); mv.visitInsn(ISUB); mv.visitInsn(IALOAD); store(POS)
            mv.visitVarInsn(ALOAD, ST); load(SP); int(1); mv.visitInsn(ISUB); mv.visitInsn(IALOAD); store(C)
            mv.visitVarInsn(ALOAD, ST); load(SP); int(3); mv.visitInsn(ISUB); mv.visitInsn(IALOAD); store(T)
            load(C); int(2); mv.visitInsn(IUSHR); store(BP)
            mv.visitIincInsn(SP, -3)
            load(C); int(3); mv.visitInsn(IAND); int(RegExpMatcher.STATE_LOOKAHEAD); jump(IF_ICMPEQ, fail)
            poll()
            if (resume.isEmpty()) {
                jump(GOTO, fail)
                return
            }
            load(T)
            val ls = resume.toTypedArray()
            mv.visitTableSwitchInsn(0, ls.size - 1, ls[0], *ls)
        }
    }

    private const val REACHED = 1
    private const val CHOICE = 2

    // locals of run: 0 this, then its arguments
    private const val M = 1
    private const val P = 2
    private const val S = 3
    private const val LAST = 4
    private const val END = 5
    private const val CAP = 6
    private const val ST = 7
    private const val SP = 8
    private const val BP = 9
    private const val IC = 10
    private const val C = 11
    private const val T = 12
    private const val POS = 13
    private const val E = 14
    private const val LIM = 15

    /** `\w` below 128. */
    private const val WORD_LOW = 0x03FF000000000000L
    private const val WORD_HIGH = 0x07FFFFFE87FFFFFEL
}
