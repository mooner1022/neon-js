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
    /** Runs the program at [pos] of [input] on [m]'s captures and stack; whether it matched. */
    fun run(m: RegExpMatcher, pos: Int, input: String): Boolean
}

/**
 * Compiles the programs matched often into a JVM method each, on a background thread. The method is the interpreter's
 * loop ([RegExpMatcher]) unrolled over the program: an instruction's code after another's, jumps as jumps, and the
 * same stack of choice points and undo records, whose resumption addresses are numbers of a switch. A program it does
 * not compile (too large a method for the platform's JIT) stays interpreted.
 *
 * One thing is done otherwise: a greedy loop over one character set, followed by what cannot match a character of that
 * set (`\d+\.`, `[^"]*"`), leaves no choice points, as each of them would fail at once ([exclusive]).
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
        override fun run(m: RegExpMatcher, pos: Int, input: String) = false
    }

    private object AlsoNone : RegExpCode {
        override fun run(m: RegExpMatcher, pos: Int, input: String) = false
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
                val gen = Gen(prog)
                val bytes = gen.classFile(name.replace('.', '/'), definer.classFileVersion)
                if (bytes == null || !definer.compilesMethod(name, bytes, "run", gen.length)) null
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
    internal fun exclusive(code: IntArray, x: Int, next: Int): Boolean {
        var pc = next
        // (what is saved on the way is undone where the path fails)
        for (steps in 0 until 16) when (code[pc]) {
            Op.SAVE_START, Op.SAVE_END, Op.SET_I32, Op.SET_CHAR_POS -> pc += Op.size(code, pc)
            Op.GOTO -> pc += 2 + code[pc + 1]
            Op.MATCH, Op.LOOKAHEAD_MATCH, Op.NEGATIVE_LOOKAHEAD_MATCH, Op.LINE_END -> return true
            else -> {
                val a = charSet(code, x) ?: return false
                val b = charSet(code, pc) ?: return false
                val canonical = code[x] == Op.CHAR_I || code[x] == Op.RANGE_I
                if (canonical != (code[pc] == Op.CHAR_I || code[pc] == Op.RANGE_I)) return false
                return CharRanges.isEmpty(CharRanges.op(a, b, CharRanges.OP_INTER))
            }
        }
        return false
    }

    private class Gen(private val prog: RegExpProgram) {
        private val code = prog.code
        private val unicode = prog.isUnicode
        private val regBase = prog.captureCount * 2
        private lateinit var mv: MethodVisitor
        /** The generated method's length in bytes. */
        var length = 0

        private val labels = HashMap<Int, Label>()
        /** Where backtracking resumes: the numbers on the stack are indices into it. */
        private val resume = ArrayList<Int>()
        private val fail = Label()
        /** Instructions some instruction jumps to. */
        private val targets = HashSet<Int>()

        private fun label(pc: Int) = labels.getOrPut(pc) { Label() }

        fun classFile(internal: String, version: Int): ByteArray? {
            if (!scan()) return null
            val cw = JitClassWriter()
            cw.visit(version, ACC_PUBLIC or ACC_FINAL or ACC_SUPER, internal, null, "java/lang/Object", arrayOf("dev/mooner/neonjs/regexp/RegExpCode"))
            val init = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null)
            init.visitCode()
            init.visitVarInsn(ALOAD, 0)
            init.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            init.visitInsn(RETURN)
            init.visitMaxs(0, 0)
            init.visitEnd()
            mv = cw.visitMethod(ACC_PUBLIC or ACC_FINAL, "run", "(L$MATCHER;IL$STRING;)Z", null, null)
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

        /** Collects the jump targets; false for a program this does not compile. */
        private fun scan(): Boolean {
            var pc = 0
            while (pc < code.size) {
                val next = pc + Op.size(code, pc)
                when (code[pc]) {
                    Op.GOTO, Op.SPLIT_GOTO_FIRST, Op.SPLIT_NEXT_FIRST, Op.LOOP, Op.LOOP_SPLIT_GOTO_FIRST, Op.LOOP_SPLIT_NEXT_FIRST,
                    Op.LOOP_CHECK_ADV_SPLIT_GOTO_FIRST, Op.LOOP_CHECK_ADV_SPLIT_NEXT_FIRST, Op.NEGATIVE_LOOKAHEAD -> targets.add(next + code[next - 1])
                    // (a lookahead that matched goes on after its LOOKAHEAD_MATCH: emitted as falling through there)
                    Op.LOOKAHEAD -> if (code[next + code[next - 1] - 1] != Op.LOOKAHEAD_MATCH) return false
                    Op.SAVE_RESET -> if (code[pc + 2] - code[pc + 1] >= MAX_RESET) return false
                }
                pc = next
            }
            return true
        }

        // ------------------------------------------------------------------ small pieces

        private fun int(v: Int) = when (v) {
            in -1..5 -> mv.visitInsn(ICONST_0 + v)
            in Byte.MIN_VALUE..Byte.MAX_VALUE -> mv.visitIntInsn(BIPUSH, v)
            in Short.MIN_VALUE..Short.MAX_VALUE -> mv.visitIntInsn(SIPUSH, v)
            else -> mv.visitLdcInsn(v)
        }

        private fun load(v: Int) = mv.visitVarInsn(ILOAD, v)
        private fun store(v: Int) = mv.visitVarInsn(ISTORE, v)
        private fun jump(op: Int, l: Label) = mv.visitJumpInsn(op, l)
        private fun matcher() = mv.visitVarInsn(ALOAD, M)
        private fun call(name: String, desc: String) = mv.visitMethodInsn(INVOKEVIRTUAL, MATCHER, name, desc, false)
        private fun static(name: String, desc: String) = mv.visitMethodInsn(INVOKESTATIC, MATCHER, name, desc, false)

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

        /** Pushes a choice point resuming at [alt] (of a lookahead that is only popped: -1). */
        private fun choice(alt: Int, state: Int) {
            ensure(3)
            put(0) { int(if (alt < 0) 0 else resume.indexOf(alt).let { i -> if (i >= 0) i else { resume.add(alt); resume.size - 1 } }) }
            put(1) { load(POS) }
            put(2) { load(BP); int(2); mv.visitInsn(ISHL); if (state != 0) { int(state); mv.visitInsn(IOR) } }
            mv.visitIincInsn(SP, 3)
            load(SP); store(BP)
        }

        private fun goto(from: Int, to: Int) {
            if (to <= from) poll()
            jump(GOTO, label(to))
        }

        // ------------------------------------------------------------------ one character

        private fun matchesOne(op: Int) = when (op) {
            Op.CHAR, Op.CHAR_I, Op.DOT, Op.ANY, Op.SPACE, Op.NOT_SPACE, Op.RANGE, Op.RANGE_I -> true
            else -> false
        }

        /** Matches the one character of the instruction at [pc] and moves past it, or jumps to [no] (the position kept). */
        private fun one(pc: Int, no: Label) {
            load(POS); load(END); jump(IF_ICMPGE, no)
            mv.visitVarInsn(ALOAD, S); load(POS); mv.visitMethodInsn(INVOKEVIRTUAL, STRING, "charAt", "(I)C", false); store(C)
            // a pair is one character in unicode mode: where the set has no surrogate and nothing above, its first
            // half does not match as the pair does not
            val pairs = unicode && charSet(code, pc)!!.let { it.isNotEmpty() && it[it.size - 1] > 0xD800 }
            if (pairs) {
                mv.visitVarInsn(ALOAD, S); load(POS); load(C); static("codePoint", "(L$STRING;II)I"); store(C)
            }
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
            mv.visitIincInsn(POS, 1)
            if (pairs) {
                val single = Label()
                load(C); int(0xFFFF); jump(IF_ICMPLE, single)
                mv.visitIincInsn(POS, 1)
                mv.visitLabel(single)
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
            val upper = Label()
            load(C); int(128); jump(IF_ICMPGE, other)
            load(C); int(64); jump(IF_ICMPGE, upper)
            bit(low, no, yes)
            mv.visitLabel(upper)
            bit(high, no, yes)
            mv.visitLabel(other)
            if (!ic && (n == 0 || code[pc + 7 + 2 * (n - 1)] < 128)) jump(GOTO, no)
            else { matcher(); int(pc); load(C); call("inRange", "(II)Z"); jump(IFEQ, no) }
            mv.visitLabel(yes)
        }

        /** To [yes] where bit (c mod 64) of [bits] is set, else to [no]. */
        private fun bit(bits: Long, no: Label, yes: Label) {
            if (bits == 0L || bits == -1L) { jump(GOTO, if (bits == 0L) no else yes); return }
            mv.visitLdcInsn(bits); load(C); mv.visitInsn(LUSHR); mv.visitInsn(L2I); int(1); mv.visitInsn(IAND)
            jump(IFEQ, no)
            jump(GOTO, yes)
        }

        // ------------------------------------------------------------------ the program

        /** The loop over the one character at [x] as far as it goes, without choice points ([exclusive]). */
        private fun scanLoop(x: Int) {
            val loop = Label()
            val done = Label()
            load(POS); store(T)
            mv.visitLabel(loop)
            one(x, done)
            jump(GOTO, loop)
            mv.visitLabel(done)
            poll { load(IC); load(POS); mv.visitInsn(ISUB); load(T); mv.visitInsn(IADD); store(IC) }
        }

        private fun emit() {
            mv.visitVarInsn(ALOAD, S); mv.visitMethodInsn(INVOKEVIRTUAL, STRING, "length", "()I", false); store(END)
            matcher(); mv.visitFieldInsn(GETFIELD, MATCHER, "cap", "[I"); mv.visitVarInsn(ASTORE, CAP)
            matcher(); mv.visitFieldInsn(GETFIELD, MATCHER, "stack", "[I"); mv.visitVarInsn(ASTORE, ST)
            matcher(); mv.visitFieldInsn(GETFIELD, MATCHER, "interruptCounter", "I"); store(IC)
            for (v in intArrayOf(SP, BP, C, T)) { int(0); store(v) }

            // where the last single-character instruction starts (the loop body a SPLIT_GOTO_FIRST may go back to)
            var before = -1
            var pc = 0
            while (pc < code.size) {
                val op = code[pc]
                val next = pc + Op.size(code, pc)
                mv.visitLabel(label(pc))
                if (op == Op.SPLIT_NEXT_FIRST) {
                    // pc: SPLIT_NEXT_FIRST after; X; GOTO pc; after:
                    val x = next
                    val after = next + code[next - 1]
                    if (matchesOne(code[x])) {
                        val back = x + Op.size(code, x)
                        if (code[back] == Op.GOTO && back + 2 == after && after + code[back + 1] == pc &&
                            x !in targets && back !in targets && exclusive(code, x, after)) {
                            scanLoop(x)
                            before = -1
                            pc = after
                            continue
                        }
                    }
                }
                if (op == Op.SPLIT_GOTO_FIRST && before >= 0 && next + code[next - 1] == before && exclusive(code, before, next)) scanLoop(before)
                else instruction(pc, op, next)
                before = if (matchesOne(op)) pc else -1
                pc = next
            }
            backtrack()
        }

        private fun leave(matched: Boolean) {
            matcher(); mv.visitVarInsn(ALOAD, ST); mv.visitFieldInsn(PUTFIELD, MATCHER, "stack", "[I")
            matcher(); load(IC); mv.visitFieldInsn(PUTFIELD, MATCHER, "interruptCounter", "I")
            int(if (matched) 1 else 0)
            mv.visitInsn(IRETURN)
        }

        private fun out(field: String, local: Int) { matcher(); mv.visitFieldInsn(GETFIELD, MATCHER, field, "I"); store(local) }

        private fun instruction(pc: Int, op: Int, next: Int) {
            when (op) {
                Op.CHAR, Op.CHAR_I, Op.DOT, Op.ANY, Op.SPACE, Op.NOT_SPACE, Op.RANGE, Op.RANGE_I -> one(pc, fail)
                Op.MATCH -> leave(true)
                Op.GOTO -> goto(pc, next + code[pc + 1])
                Op.SPLIT_NEXT_FIRST -> choice(next + code[pc + 1], RegExpMatcher.STATE_SPLIT)
                Op.SPLIT_GOTO_FIRST -> {
                    choice(next, RegExpMatcher.STATE_SPLIT)
                    goto(pc, next + code[pc + 1])
                }
                Op.LOOKAHEAD -> choice(-1, RegExpMatcher.STATE_LOOKAHEAD)
                Op.NEGATIVE_LOOKAHEAD -> choice(next + code[pc + 1], RegExpMatcher.STATE_NEGATIVE_LOOKAHEAD)
                Op.LOOKAHEAD_MATCH -> {
                    matcher(); mv.visitVarInsn(ALOAD, ST); load(SP); load(BP); call("lookaheadMatch", "([III)V")
                    out("outSp", SP); out("outBp", BP); out("outPos", POS)
                }
                Op.NEGATIVE_LOOKAHEAD_MATCH -> {
                    matcher(); mv.visitVarInsn(ALOAD, ST); load(SP); load(BP); call("negativeLookaheadMatch", "([III)V")
                    out("outSp", SP); out("outBp", BP)
                    jump(GOTO, fail)
                }
                Op.LINE_START -> { load(POS); jump(IFNE, fail) }
                Op.LINE_START_M -> {
                    val yes = Label()
                    load(POS); jump(IFEQ, yes)
                    lineTerminator(-1)
                    mv.visitLabel(yes)
                }
                Op.LINE_END -> { load(POS); load(END); jump(IF_ICMPNE, fail) }
                Op.LINE_END_M -> {
                    val yes = Label()
                    load(POS); load(END); jump(IF_ICMPEQ, yes)
                    lineTerminator(0)
                    mv.visitLabel(yes)
                }
                Op.SAVE_START, Op.SAVE_END -> {
                    val idx = 2 * code[pc + 1] + (op - Op.SAVE_START)
                    ensure(2)
                    undo(idx)
                    mv.visitIincInsn(SP, 2)
                    setCap(idx) { load(POS) }
                }
                Op.SAVE_RESET -> {
                    val n = code[pc + 2] - code[pc + 1] + 1
                    if (n > 0) {
                        ensure(4 * n)
                        for (i in 0 until 2 * n) {
                            val idx = 2 * code[pc + 1] + i
                            undo(idx, 2 * i)
                            setCap(idx) { int(-1) }
                        }
                        mv.visitIincInsn(SP, 4 * n)
                    }
                }
                Op.SET_I32 -> setRegister(regBase + code[pc + 1]) { int(code[pc + 2]) }
                Op.SET_CHAR_POS -> setRegister(regBase + code[pc + 1]) { load(POS) }
                Op.CHECK_ADVANCE -> { cap(regBase + code[pc + 1]); load(POS); jump(IF_ICMPEQ, fail) }
                Op.LOOP, Op.LOOP_SPLIT_GOTO_FIRST, Op.LOOP_SPLIT_NEXT_FIRST, Op.LOOP_CHECK_ADV_SPLIT_GOTO_FIRST,
                Op.LOOP_CHECK_ADV_SPLIT_NEXT_FIRST -> counted(pc, op, next)
                Op.WORD_BOUNDARY, Op.WORD_BOUNDARY_I, Op.NOT_WORD_BOUNDARY, Op.NOT_WORD_BOUNDARY_I -> {
                    mv.visitVarInsn(ALOAD, S); load(POS)
                    int(if (op == Op.WORD_BOUNDARY_I || op == Op.NOT_WORD_BOUNDARY_I) 1 else 0)
                    static("wordBoundary", "(L$STRING;IZ)Z")
                    jump(if (op == Op.WORD_BOUNDARY || op == Op.WORD_BOUNDARY_I) IFEQ else IFNE, fail)
                }
                Op.BACK_REFERENCE, Op.BACK_REFERENCE_I, Op.BACKWARD_BACK_REFERENCE, Op.BACKWARD_BACK_REFERENCE_I -> {
                    matcher(); int(pc); load(POS); call("backReference", "(II)I"); store(POS)
                    load(POS); jump(IFLT, fail)
                }
                Op.STRING_SET -> {
                    matcher(); int(code[pc + 1]); load(POS); call("stringGroup", "(II)I"); store(POS)
                    load(POS); jump(IFLT, fail)
                }
                Op.PREV -> {
                    load(POS); jump(IFEQ, fail)
                    mv.visitIincInsn(POS, -1)
                    if (unicode) {
                        // (onto the first half of a pair)
                        val single = Label()
                        load(POS); jump(IFEQ, single)
                        mv.visitVarInsn(ALOAD, S); load(POS); int(1); mv.visitInsn(ISUB)
                        mv.visitVarInsn(ALOAD, S); load(POS); int(1); mv.visitInsn(ISUB)
                        mv.visitMethodInsn(INVOKEVIRTUAL, STRING, "charAt", "(I)C", false)
                        static("codePoint", "(L$STRING;II)I"); int(0xFFFF); jump(IF_ICMPLE, single)
                        mv.visitIincInsn(POS, -1)
                        mv.visitLabel(single)
                    }
                }
                else -> throw IllegalStateException("bad regexp opcode $op")
            }
        }

        /** Fails unless the character at the position + [at] is a line terminator. */
        private fun lineTerminator(at: Int) {
            val yes = Label()
            mv.visitVarInsn(ALOAD, S); load(POS)
            if (at != 0) { int(at); mv.visitInsn(IADD) }
            mv.visitMethodInsn(INVOKEVIRTUAL, STRING, "charAt", "(I)C", false); store(C)
            load(C); int(10); jump(IF_ICMPEQ, yes)
            load(C); int(13); jump(IF_ICMPEQ, yes)
            load(C); int(1.inv()); mv.visitInsn(IAND); int(0x2028); jump(IF_ICMPNE, fail)
            mv.visitLabel(yes)
        }

        /** cap[idx] = [value], its old value saved unless it was since the last choice point. */
        private inline fun setRegister(idx: Int, value: () -> Unit) {
            val saved = Label()
            mv.visitVarInsn(ALOAD, ST); load(SP); load(BP); int(idx); static("saved", "([IIII)Z")
            jump(IFNE, saved)
            ensure(2)
            undo(idx)
            mv.visitIincInsn(SP, 2)
            mv.visitLabel(saved)
            setCap(idx, value)
        }

        /** The end of a counted loop's iteration. */
        private fun counted(pc: Int, op: Int, next: Int) {
            val idx = regBase + code[pc + 1]
            val to = next + code[next - 1]
            cap(idx); int(1); mv.visitInsn(ISUB); store(T)
            setRegister(idx) { load(T) }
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
                load(T); int(limit); jump(IF_ICMPNE, fail)
                mv.visitLabel(advanced)
            }
            load(T); jump(IFEQ, done)
            if (op == Op.LOOP_SPLIT_NEXT_FIRST || op == Op.LOOP_CHECK_ADV_SPLIT_NEXT_FIRST) choice(to, RegExpMatcher.STATE_SPLIT)
            else {
                choice(next, RegExpMatcher.STATE_SPLIT)
                jump(GOTO, label(to))
            }
            mv.visitLabel(done)
        }

        /** Where a path fails: undoes to the last choice point and resumes there. */
        private fun backtrack() {
            mv.visitLabel(fail)
            val some = Label()
            load(BP); jump(IFNE, some)
            leave(false)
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
            val ls = resume.map { label(it) }.toTypedArray()
            mv.visitTableSwitchInsn(0, ls.size - 1, ls[0], *ls)
        }
    }

    // locals of run: 0 this, then its arguments
    private const val M = 1
    private const val POS = 2
    private const val S = 3
    private const val END = 4
    private const val CAP = 5
    private const val ST = 6
    private const val SP = 7
    private const val BP = 8
    private const val IC = 9
    private const val C = 10
    private const val T = 11
}
