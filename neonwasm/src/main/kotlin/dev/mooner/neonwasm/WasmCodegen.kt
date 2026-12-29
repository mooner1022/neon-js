package dev.mooner.neonwasm

import dev.mooner.neonjs.jit.Emit
import dev.mooner.neonjs.jit.JitBailout
import dev.mooner.neonjs.jit.JvmEmitter
import dev.mooner.neonjs.jit.L_AGENT
import dev.mooner.neonjs.jit.L_FRAME
import dev.mooner.neonjs.jit.VM_AGENT
import dev.mooner.neonjs.jit.VM_AGENT_D
import dev.mooner.neonjs.jit.opt.ANY_KIND
import dev.mooner.neonjs.jit.opt.Block
import dev.mooner.neonjs.jit.opt.Const
import dev.mooner.neonjs.jit.opt.FrameState
import dev.mooner.neonjs.jit.opt.Graph
import dev.mooner.neonjs.jit.opt.InlineSite
import dev.mooner.neonjs.jit.opt.Inst
import dev.mooner.neonjs.jit.opt.Ir
import dev.mooner.neonjs.jit.opt.IrCodegen
import dev.mooner.neonjs.jit.opt.Kinds
import dev.mooner.neonjs.jit.opt.Value
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*

/**
 * The JVM code of a wasm function's graph. Its values are JVM locals of their kinds (an `int`, a `long`, an Object);
 * the common integer instructions are the JVM's own, the floats' arithmetic is the JVM's on their bits converted, and
 * the rest are calls: the accesses of memory and the calls ([WasmRt]), the instructions that trap or round ([Numeric],
 * the interpreter's own functions). (An access of memory is not a call everywhere: the comment above [bytes].)
 *
 * Besides the core's locals the code keeps its environment ([WasmEnv]), where the frame starts on the value stack, and,
 * where the function uses them, the value stack's array (read again after each call, which may have grown it), the
 * memory and the globals.
 *
 * The code is `run`, called with a frame, or a method called with the function's arguments ([Graph.method], [WasmCode]).
 */
internal class WasmCodegen(g: Graph, mv: MethodVisitor, kinds: Kinds, cw: ClassWriter, className: String) :
    IrCodegen(g, mv, kinds, cw, className) {
    /**
     * Every instruction of wasm does. On ART only for large functions, for their size: small loops are a fifth slower
     * there with their values in shared locals (§4 of docs/NEONWASM.md), and as fast on HotSpot.
     */
    override val storesLast: Boolean get() = LE.USE_VAR_HANDLES || g.code.code.size > LOOP_CODE

    private var lEnv = -1
    private var lFp = -1
    /** Of code called with JVM parameters: each parameter used, the result, the call depth with this call in it. */
    private val lParams = HashMap<Int, Int>()
    private var lResult = -1
    private var lDepth = -1
    /** At the exits that enter the code again ([reenter]). */
    private var lBits = -1
    private var lBitRefs = -1
    private val direct = g.method != null
    private val loops = WasmDialect.hasLoops(g)
    /** Whether the code calls anything. */
    private val calls = g.blocks.any { b -> b.insts.any { isCall(it.op) } }
    /** Whether the code uses the frame's slots on the value stack. */
    private val slots = !direct || g.blocks.any { b -> b.insts.any { it.op == Op.CALL || it.op == Op.CALL_INDIRECT } }
    private var lStack = -1
    private var lMem = -1
    /** Where accesses are [RAW]: the memory's bytes (read again after what may grow it), and what reads them. */
    private var lBytes = -1
    private var lRaw = -1
    private var lAddress = -1
    private val raw: Set<Inst> = rawAccesses()
    /**
     * Whether the accesses are calls of WasmRt's functions for loops (`load32InLoop`): in a small function, whose loops,
     * or those of the function it is inlined into, the JVM's compiler takes the checks of the accesses out of.
     */
    private val forLoops = LE.USE_VAR_HANDLES && g.code.code.size <= LOOP_CODE
    private var lOutOfBounds: Label? = null
    /** The links of functions called in loops ([linksInLoops]). */
    private val lLinks = HashMap<Int, Int>()
    private var lGlobals = -1

    override val frameClass: String get() = FRAME

    private fun isCall(op: Int) = when (op) {
        WasmIr.CALL, WasmIr.CALL_IMPORT, WasmIr.CALL_ELEMENT, Op.CALL, Op.CALL_INDIRECT, Op.RETURN_CALL, Op.RETURN_CALL_INDIRECT -> true
        else -> false
    }

    override fun entry() {
        opLine(59999)
        lEnv = temp()
        lFp = temp()
        if (direct) {
            // the parameters out of the first locals, which the code keeps its own in
            mv.visitVarInsn(ALOAD, 1)
            mv.visitVarInsn(ASTORE, lEnv)
            mv.visitVarInsn(ILOAD, 2)
            mv.visitVarInsn(ISTORE, lFp)
            for (b in g.blocks) for (i in b.insts) if (i.op == WasmIr.PARAM) {
                lParams.getOrPut(i.a) {
                    mv.visitVarInsn(LLOAD, 3 + 2 * i.a)
                    alloc(2).also { mv.visitVarInsn(LSTORE, it) }
                }
            }
            if (loops) {
                env()
                mv.visitFieldInsn(GETFIELD, ENV, "resumed", FRAME_D)
            } else mv.visitInsn(ACONST_NULL)
            mv.visitVarInsn(ASTORE, L_FRAME)
            lResult = alloc(2)
            mv.visitInsn(LCONST_0)
            mv.visitVarInsn(LSTORE, lResult)
            if (calls) {
                lDepth = temp()
                loadAgent()
                mv.visitFieldInsn(GETFIELD, VM_AGENT, "depth", "I")
                mv.visitVarInsn(ISTORE, lDepth)
            }
        } else {
            mv.visitVarInsn(ALOAD, L_FRAME)
            mv.visitTypeInsn(CHECKCAST, FRAME)
            mv.visitVarInsn(ASTORE, L_FRAME)
            frame()
            mv.visitFieldInsn(GETFIELD, FRAME, "env", ENV_D)
            mv.visitVarInsn(ASTORE, lEnv)
            frame()
            mv.visitFieldInsn(GETFIELD, FRAME, "fp", "I")
            mv.visitVarInsn(ISTORE, lFp)
        }
        if (slots) {
            lStack = temp()
            loadStack()
        }
        var memory = false
        var globals = false
        for (b in g.blocks) for (i in b.insts) when (i.op) {
            in Op.I32_LOAD..Op.MEMORY_GROW, Op.MEMORY_COPY, Op.MEMORY_FILL -> memory = true
            Op.GLOBAL_GET, Op.GLOBAL_SET, Op.GLOBAL_GET_REF, Op.GLOBAL_SET_REF, Op.GLOBAL_GET_HI, Op.GLOBAL_SET_HI -> globals = true
        }
        if (memory) {
            lMem = temp()
            env()
            mv.visitFieldInsn(GETFIELD, ENV, "memory", MEM_D)
            mv.visitVarInsn(ASTORE, lMem)
        }
        if (raw.isNotEmpty()) {
            lRaw = temp()
            env()
            mv.visitFieldInsn(GETFIELD, ENV, "raw", OBJECT_D)
            mv.visitTypeInsn(CHECKCAST, RawMemory.CLASS)
            mv.visitVarInsn(ASTORE, lRaw)
            lAddress = alloc(2)
            lBytes = temp()
            loadBytes()
        }
        for (k in linksInLoops()) {
            env()
            mv.visitFieldInsn(GETFIELD, ENV, "links", "[$LINK_D")
            iconst(k)
            mv.visitInsn(AALOAD)
            lLinks[k] = temp().also { mv.visitVarInsn(ASTORE, it) }
        }
        if (globals) {
            lGlobals = temp()
            env()
            mv.visitFieldInsn(GETFIELD, ENV, "globals", "[$GLOBAL_D")
            mv.visitVarInsn(ASTORE, lGlobals)
        }
    }

    /** Pushes the code's environment. */
    private fun env() = mv.visitVarInsn(ALOAD, lEnv)

    // (code called with JVM parameters has a frame only where an interpreted loop is continued in it)
    override fun beforeOsr(normal: Label) {
        if (!direct) return
        frame()
        mv.visitJumpInsn(IFNULL, normal)
        env()
        mv.visitInsn(ACONST_NULL)
        mv.visitFieldInsn(PUTFIELD, ENV, "resumed", FRAME_D)
    }

    override fun osrDeclined() {
        if (!direct) return super.osrDeclined()
        frame()
        mv.visitInsn(ICONST_1)
        mv.visitFieldInsn(PUTFIELD, FRAME, "declined", "Z")
        mv.visitInsn(LCONST_0)
        mv.visitInsn(LRETURN)
    }

    /**
     * A loop leaves the code to enter it again (T2.REENTER): the locals' bits in an array, a store each (as arguments of a
     * call they took registers from the loop in ART's code), and references in another. An activation that started from its
     * parameters gets a frame then, as one has that goes on from an interpreted loop ([WasmRt.reenter]).
     */
    override fun reenter(s: FrameState): Boolean {
        if (lBits < 0) {
            lBits = temp()
            lBitRefs = temp()
        }
        val bits = lBits
        iconst(s.values.size)
        mv.visitIntInsn(NEWARRAY, T_LONG)
        mv.visitVarInsn(ASTORE, bits)
        val refs = lBitRefs
        val held = s.values.any { it !is Const && it.kind == ANY_KIND }
        if (held) {
            iconst(s.values.size)
            mv.visitTypeInsn(ANEWARRAY, "java/lang/Object")
        } else mv.visitInsn(ACONST_NULL)
        mv.visitVarInsn(ASTORE, refs)
        for ((r, v) in s.values.withIndex()) {
            if (v is Const) continue
            val ref = v.kind == ANY_KIND
            mv.visitVarInsn(ALOAD, if (ref) refs else bits)
            iconst(r)
            load(v, if (ref) ANY_KIND else I64)
            mv.visitInsn(if (ref) AASTORE else LASTORE)
        }
        frame()
        mv.visitVarInsn(ALOAD, 0)
        env()
        mv.visitVarInsn(ILOAD, lFp)
        iconst(s.pc)
        mv.visitVarInsn(ALOAD, bits)
        mv.visitVarInsn(ALOAD, refs)
        rt("reenter", "(${FRAME_D}Ljava/lang/Object;${ENV_D}II[J[$OBJECT_D)$OBJECT_D")
        if (direct) {
            rt("reentered", "($OBJECT_D)J")
            mv.visitInsn(LRETURN)
        } else mv.visitInsn(ARETURN)
        return true
    }

    override fun returnResult() {
        if (!direct) return super.returnResult()
        mv.visitInsn(POP)
        mv.visitVarInsn(LLOAD, lResult)
        mv.visitInsn(LRETURN)
    }

    /**
     * The start of a function called with JVM parameters: the call depth and the interrupt check of calls, as the
     * interpreter's. A function that calls nothing cannot recurse, and one without loops either ends soon: the depth
     * is counted for the calls under it, and the calls for code that goes on by them.
     */
    private fun start() {
        if (calls || loops) {
            val out = Label()
            val ok = Label()
            if (calls) {
                mv.visitIincInsn(lDepth, 1)
                mv.visitVarInsn(ILOAD, lDepth)
                mv.visitVarInsn(ALOAD, L_AGENT)
                mv.visitFieldInsn(GETFIELD, VM_AGENT, "maxDepth", "I")
                mv.visitJumpInsn(IF_ICMPGT, out)
                mv.visitVarInsn(ALOAD, L_AGENT)
                mv.visitVarInsn(ILOAD, lDepth)
                mv.visitFieldInsn(PUTFIELD, VM_AGENT, "depth", "I")
            }
            mv.visitVarInsn(ALOAD, L_AGENT)
            mv.visitInsn(DUP)
            mv.visitFieldInsn(GETFIELD, VM_AGENT, "callBudget", "I")
            mv.visitInsn(ICONST_1)
            mv.visitInsn(ISUB)
            mv.visitInsn(DUP_X1)
            mv.visitFieldInsn(PUTFIELD, VM_AGENT, "callBudget", "I")
            mv.visitJumpInsn(IFGE, ok)
            mv.visitLabel(out)
            mv.visitVarInsn(ALOAD, L_AGENT)
            if (calls) mv.visitVarInsn(ILOAD, lDepth) else mv.visitInsn(ICONST_0)
            rt("limits", "(${VM_AGENT_D}I)V")
            mv.visitLabel(ok)
        }
        if (slots) {
            env()
            slot((g.code as WasmUnit).wasm.frameSize)
            rt("room", "(${ENV_D}I)V")
            loadStack()
        }
    }

    /** The value stack's array into its local: at the start, and after whatever may have grown it. */
    private fun loadStack() {
        env()
        mv.visitFieldInsn(GETFIELD, ENV, "ctx", CTX_D)
        mv.visitFieldInsn(GETFIELD, CTX, "stack", "[J")
        mv.visitVarInsn(ASTORE, lStack)
    }

    override fun loadConstants() = mv.visitInsn(ACONST_NULL)

    override fun loadAgent() {
        env()
        mv.visitFieldInsn(GETFIELD, ENV, "agent", VM_AGENT_D)
    }

    /** Pushes the index on the value stack of the frame's slot at [height]. */
    private fun slot(height: Int) {
        mv.visitVarInsn(ILOAD, lFp)
        if (height != 0) {
            iconst(height)
            mv.visitInsn(IADD)
        }
    }

    /** Writes [v] to the frame's slot at [height]: a number's bits on the value stack, a reference beside it. */
    private fun toSlot(v: Value, height: Int) {
        if (kindOf(v) == ANY_KIND) {
            env()
            mv.visitMethodInsn(INVOKESTATIC, RT, "refs", "($ENV_D)[$OBJECT_D", false)
            slot(height)
            load(v, ANY_KIND)
            mv.visitInsn(AASTORE)
        } else {
            mv.visitVarInsn(ALOAD, lStack)
            slot(height)
            load(v, I64)
            mv.visitInsn(LASTORE)
        }
    }

    /** Reads the frame's slot at [height] as a value of [type], the result of [i]. */
    private fun fromSlot(i: Inst, height: Int, type: Int) {
        if (ValType.isRef(type)) {
            env()
            mv.visitMethodInsn(INVOKESTATIC, RT, "refs", "($ENV_D)[$OBJECT_D", false)
            slot(height)
            mv.visitInsn(AALOAD)
            done(i, ANY_KIND)
        } else {
            mv.visitVarInsn(ALOAD, lStack)
            slot(height)
            mv.visitInsn(LALOAD)
            val k = WasmKinds.of(type)
            if (k == I32) mv.visitInsn(L2I)
            done(i, k)
        }
    }

    private fun rt(name: String, desc: String) = mv.visitMethodInsn(INVOKESTATIC, RT, name, desc, false)

    /** The call depth, one less: the activation is left. */
    private fun leaveDepth() {
        if (direct) {
            if (!calls) return
            mv.visitVarInsn(ALOAD, L_AGENT)
            mv.visitVarInsn(ILOAD, lDepth)
            mv.visitInsn(ICONST_1)
            mv.visitInsn(ISUB)
            mv.visitFieldInsn(PUTFIELD, VM_AGENT, "depth", "I")
            return
        }
        mv.visitVarInsn(ALOAD, L_AGENT)
        mv.visitInsn(DUP)
        mv.visitFieldInsn(GETFIELD, VM_AGENT, "depth", "I")
        mv.visitInsn(ICONST_1)
        mv.visitInsn(ISUB)
        mv.visitFieldInsn(PUTFIELD, VM_AGENT, "depth", "I")
    }

    /** Pushes 1 where the jump [jump] of the operands on the JVM stack is taken, 0 where it is not. */
    private fun bool(jump: Int) {
        val yes = Label()
        val end = Label()
        mv.visitJumpInsn(jump, yes)
        mv.visitInsn(ICONST_0)
        mv.visitJumpInsn(GOTO, end)
        mv.visitLabel(yes)
        mv.visitInsn(ICONST_1)
        mv.visitLabel(end)
    }

    private fun mem() = mv.visitVarInsn(ALOAD, lMem)

    /**
     * A call with JVM parameters ([WasmCode]): the function's link, whose entry is called with the environment, where
     * its frame starts, and the arguments, and gives the result.
     */
    private fun call(i: Inst) {
        val n = i.inputs.size - (if (i.op == WasmIr.CALL_ELEMENT) 1 else 0)
        when (i.op) {
            WasmIr.CALL -> if (direct && i.a == WasmDialect.selfLink(g)) {
                // (itself: this code, which nothing replaces)
                mv.visitVarInsn(ALOAD, 0)
                env()
                slot(i.c)
                for (k in 0 until n) load(i.inputs[k], I64)
                mv.visitMethodInsn(INVOKEVIRTUAL, className, "call$n", callDesc(n), false)
                return called(i)
            } else {
                val link = lLinks[i.a]
                if (link != null) mv.visitVarInsn(ALOAD, link) else {
                    env()
                    mv.visitFieldInsn(GETFIELD, ENV, "links", "[$LINK_D")
                    iconst(i.a)
                    mv.visitInsn(AALOAD)
                }
                mv.visitFieldInsn(GETFIELD, LINK, "entry", CODE_D)
                env()
            }
            else -> {
                // a function's own environment: this code's, but for another instance's (or a host's)
                val fn = temp()
                env()
                if (i.op == WasmIr.CALL_IMPORT) {
                    mv.visitFieldInsn(GETFIELD, ENV, "funcs", "[$FUNCTION_D")
                    iconst(i.a)
                    mv.visitInsn(AALOAD)
                } else {
                    load(i.inputs[n], I32)
                    iconst(i.a)
                    iconst(i.b ushr 8)
                    rt("element", "(${ENV_D}III)$FUNCTION_D")
                }
                mv.visitVarInsn(ASTORE, fn)
                mv.visitVarInsn(ALOAD, fn)
                mv.visitFieldInsn(GETFIELD, FUNCTION, "link", LINK_D)
                mv.visitFieldInsn(GETFIELD, LINK, "entry", CODE_D)
                val same = Label()
                env()
                env()
                mv.visitVarInsn(ALOAD, fn)
                mv.visitFieldInsn(GETFIELD, FUNCTION, "env", ENV_D)
                mv.visitJumpInsn(IF_ACMPEQ, same)
                mv.visitVarInsn(ALOAD, fn)
                rt("calleeEnv", "($ENV_D$FUNCTION_D)$ENV_D")
                val go = Label()
                mv.visitJumpInsn(GOTO, go)
                mv.visitLabel(same)
                mv.visitInsn(POP)
                env()
                mv.visitLabel(go)
            }
        }
        slot(i.c)
        for (k in 0 until n) load(i.inputs[k], I64)
        mv.visitMethodInsn(INVOKEVIRTUAL, CODE, "call$n", callDesc(n), false)
        called(i)
    }

    /** After a call with JVM parameters: its result on the stack, a long. */
    private fun called(i: Inst) {
        if (!i.hasResult) mv.visitInsn(POP2)
        else fromLong(i, WasmKinds.of(i.b and 0xFF))
        if (slots) loadStack()
    }

    /** The long on the stack is the result of [i], of kind [k]. */
    private fun fromLong(i: Inst, k: Byte) {
        if (k == I32) mv.visitInsn(L2I)
        done(i, k)
    }

    /**
     * With `-Dneonwasm.jit.opLines`, an instruction's code has its opcode (and one more) as its line number, and the
     * function's entry 60000: a profiler's samples of the code then say which instructions the time is in.
     */
    private fun opLine(op: Int) {
        if (!OP_LINES) return
        val l = Label()
        mv.visitLabel(l)
        mv.visitLineNumber(minOf(op + 1, 65535), l)
    }

    override fun inst(i: Inst) {
        code(i)
        // (what a call may have grown)
        if (lBytes >= 0 && (isCall(i.op) || i.op == Op.MEMORY_GROW)) loadBytes()
    }

    private fun code(i: Inst) {
        opLine(i.op)
        val a = i.inputs
        when (val op = i.op) {
            WasmIr.ENTER -> if (direct) start() else {
                frame()
                rt("enter", "($FRAME_D)V")
                loadStack()
            }
            WasmIr.PARAM -> if (direct) {
                mv.visitVarInsn(LLOAD, lParams[i.a]!!)
                fromLong(i, WasmKinds.of(i.c))
            } else fromSlot(i, i.a, i.c)
            WasmIr.VARYING -> {
                field(i.a)
                fromLong(i, WasmKinds.of(i.c))
            }
            WasmIr.CALL, WasmIr.CALL_IMPORT, WasmIr.CALL_ELEMENT -> call(i)
            WasmIr.RESULT -> fromSlot(i, i.a, i.c)
            WasmIr.LEAVE -> {
                if (direct) {
                    if (a.isNotEmpty()) {
                        load(a[0], I64)
                        mv.visitVarInsn(LSTORE, lResult)
                    }
                } else for ((k, v) in a.withIndex()) toSlot(v, k)
                leaveDepth()
            }
            // a tail call: the arguments where a call has them, at the frame's start; the function is the result
            Op.RETURN_CALL -> {
                for ((k, v) in a.withIndex()) toSlot(v, k)
                leaveDepth()
                env()
                iconst(i.a)
                rt("tailCallee", "(${ENV_D}I)$FUNCTION_D")
                done(i, ANY_KIND)
            }
            Op.RETURN_CALL_INDIRECT -> {
                val n = a.size - 1
                for (k in 0 until n) toSlot(a[k], k)
                env()
                load(a[n], I32)
                iconst(i.a)
                iconst(i.b)
                rt("tailCalleeIndirect", "(${ENV_D}III)$FUNCTION_D")
                leaveDepth()
                done(i, ANY_KIND)
            }
            Op.CALL -> {
                for ((k, v) in a.withIndex()) toSlot(v, i.c + k)
                env()
                iconst(i.a)
                slot(i.c)
                rt("call", "(${ENV_D}II)V")
                loadStack()
            }
            Op.CALL_INDIRECT -> {
                val n = a.size - 1
                for (k in 0 until n) toSlot(a[k], i.c + k)
                env()
                load(a[n], I32)
                slot(i.c)
                iconst(i.a)
                iconst(i.b)
                rt("callIndirect", "(${ENV_D}IIII)V")
                loadStack()
            }
            Op.SELECT, Op.SELECT_REF -> {
                val other = Label()
                val end = Label()
                load(a[2], I32)
                mv.visitJumpInsn(IFEQ, other)
                load(a[0], i.kind)
                mv.visitJumpInsn(GOTO, end)
                mv.visitLabel(other)
                load(a[1], i.kind)
                mv.visitLabel(end)
                done(i, i.kind)
            }
            Op.GLOBAL_GET, Op.GLOBAL_GET_REF -> {
                mv.visitVarInsn(ALOAD, lGlobals)
                iconst(i.a)
                mv.visitInsn(AALOAD)
                if (op == Op.GLOBAL_GET_REF) {
                    mv.visitFieldInsn(GETFIELD, GLOBAL, "ref", OBJECT_D)
                    done(i, ANY_KIND)
                } else {
                    mv.visitFieldInsn(GETFIELD, GLOBAL, "bits", "J")
                    val k = WasmKinds.of(i.c)
                    if (k == I32) mv.visitInsn(L2I)
                    done(i, k)
                }
            }
            Op.GLOBAL_SET -> {
                mv.visitVarInsn(ALOAD, lGlobals)
                iconst(i.a)
                mv.visitInsn(AALOAD)
                load(a[0], I64)
                mv.visitFieldInsn(PUTFIELD, GLOBAL, "bits", "J")
            }
            // the high word of a global's v128
            Op.GLOBAL_GET_HI -> {
                mv.visitVarInsn(ALOAD, lGlobals)
                iconst(i.a)
                mv.visitInsn(AALOAD)
                mv.visitFieldInsn(GETFIELD, GLOBAL, "hi", "J")
                done(i, I64)
            }
            Op.GLOBAL_SET_HI -> {
                mv.visitVarInsn(ALOAD, lGlobals)
                iconst(i.a)
                mv.visitInsn(AALOAD)
                load(a[0], I64)
                mv.visitFieldInsn(PUTFIELD, GLOBAL, "hi", "J")
            }
            Op.GLOBAL_SET_REF -> {
                mv.visitVarInsn(ALOAD, lGlobals)
                iconst(i.a)
                mv.visitInsn(AALOAD)
                load(a[0], ANY_KIND)
                mv.visitFieldInsn(PUTFIELD, GLOBAL, "ref", OBJECT_D)
            }
            Op.TABLE_GET -> {
                env()
                load(a[0], I32)
                iconst(i.a)
                rt("tableGet", "(${ENV_D}II)$OBJECT_D")
                done(i, ANY_KIND)
            }
            Op.TABLE_SET -> {
                env()
                load(a[0], I32)
                load(a[1], ANY_KIND)
                iconst(i.a)
                rt("tableSet", "(${ENV_D}I${OBJECT_D}I)V")
            }
            in Op.I32_LOAD..Op.I64_LOAD32_U -> memoryLoad(i, op)
            in Op.I32_STORE..Op.I64_STORE32 -> if (i in raw) rawStore(i, op) else if (SITE_ACCESS && i.b == 0) siteStore(i, op) else {
                mem()
                load(a[0], I32)
                when (op) {
                    Op.I64_STORE, Op.F64_STORE -> {
                        load(a[1], I64)
                        offset(i)
                        rt(accessor("store64", i), "(${MEM_D}IJI)V")
                    }
                    else -> {
                        load(a[1], I32)
                        offset(i)
                        rt(accessor(when (op) {
                            Op.I32_STORE8, Op.I64_STORE8 -> "store8"
                            Op.I32_STORE16, Op.I64_STORE16 -> "store16"
                            else -> "store32"
                        }, i), "(${MEM_D}III)V")
                    }
                }
            }
            Op.MEMORY_SIZE -> {
                mem()
                rt("memorySize", "($MEM_D)I")
                done(i, I32)
            }
            Op.MEMORY_GROW -> {
                env()
                mem()
                load(a[0], I32)
                rt("memoryGrow", "($ENV_D${MEM_D}I)I")
                done(i, I32)
            }
            Op.REF_IS_NULL -> {
                load(a[0], ANY_KIND)
                bool(IFNULL)
                done(i, I32)
            }
            Op.REF_FUNC -> {
                env()
                iconst(i.a)
                rt("refFunc", "(${ENV_D}I)$OBJECT_D")
                done(i, ANY_KIND)
            }
            Op.MEMORY_INIT -> {
                env()
                for (v in a) load(v, I32)
                iconst(i.a)
                rt("memoryInit", "(${ENV_D}IIII)V")
            }
            Op.DATA_DROP -> {
                env()
                iconst(i.a)
                rt("dataDrop", "(${ENV_D}I)V")
            }
            Op.MEMORY_COPY, Op.MEMORY_FILL -> {
                mem()
                for (v in a) load(v, I32)
                rt(if (op == Op.MEMORY_COPY) "memoryCopy" else "memoryFill", "(${MEM_D}III)V")
            }
            Op.TABLE_INIT -> {
                env()
                for (v in a) load(v, I32)
                iconst(i.a)
                iconst(i.b)
                rt("tableInit", "(${ENV_D}IIIII)V")
            }
            Op.ELEM_DROP -> {
                env()
                iconst(i.a)
                rt("elemDrop", "(${ENV_D}I)V")
            }
            Op.TABLE_COPY -> {
                env()
                for (v in a) load(v, I32)
                iconst(i.a)
                iconst(i.b)
                rt("tableCopy", "(${ENV_D}IIIII)V")
            }
            Op.TABLE_GROW -> {
                env()
                load(a[0], ANY_KIND)
                load(a[1], I32)
                iconst(i.a)
                rt("tableGrow", "($ENV_D${OBJECT_D}II)I")
                done(i, I32)
            }
            Op.TABLE_SIZE -> {
                env()
                iconst(i.a)
                rt("tableSize", "(${ENV_D}I)I")
                done(i, I32)
            }
            Op.TABLE_FILL -> {
                env()
                load(a[0], I32)
                load(a[1], ANY_KIND)
                load(a[2], I32)
                iconst(i.a)
                rt("tableFill", "(${ENV_D}I${OBJECT_D}II)V")
            }
            in 0x45..0xC4, in Op.TRUNC_SAT_BASE..Op.TRUNC_SAT_BASE + 7 -> numeric(i, op)
            // a word of a vector instruction's result: the function of SimdOps that computes it, of the inputs
            in Op.SIMD..Op.SIMD + 0xFF -> {
                val sub = op - Op.SIMD
                val d = Simd.descriptor(Simd.KIND[sub].toInt())
                for (k in a.indices) load(a[k], if (d[1 + k] == 'I') I32 else I64)
                mv.visitMethodInsn(INVOKESTATIC, SIMD_OPS, Simd.NAME[sub]!!, d, false)
                done(i, if (d.endsWith(")I")) I32 else I64)
            }
            else -> throw JitBailout("wasm: no code for ${g.ops.info(op).name}")
        }
    }

    /** Pushes the offset of access [i]: a constant, or the class's field of it. */
    private fun offset(i: Inst) {
        if (i.b == 0) return iconst(i.a)
        field(i.b - 1)
        mv.visitInsn(L2I)
    }

    /** Pushes field [k] of the code's instance ([WasmShapes]). */
    private fun field(k: Int) {
        mv.visitVarInsn(ALOAD, 0)
        mv.visitFieldInsn(GETFIELD, className, "v$k", "J")
    }

    /** Which of [WasmRt]'s two functions of [name] access [i] is. */
    private fun accessor(name: String, i: Inst) = if (forLoops && i.a >= 0 && i.b == 0) name + "InLoop" else name

    private fun memoryLoad(i: Inst, op: Int) {
        if (i in raw) return rawLoad(i, op)
        if (SITE_ACCESS && i.b == 0) return siteLoad(i, op)
        mem()
        load(i.inputs[0], I32)
        offset(i)
        val name = when (op) {
            Op.I32_LOAD, Op.F32_LOAD, Op.I64_LOAD32_S, Op.I64_LOAD32_U -> "load32"
            Op.I64_LOAD, Op.F64_LOAD -> "load64"
            Op.I32_LOAD8_S, Op.I64_LOAD8_S -> "load8S"
            Op.I32_LOAD8_U, Op.I64_LOAD8_U -> "load8U"
            Op.I32_LOAD16_S, Op.I64_LOAD16_S -> "load16S"
            else -> "load16U"
        }
        if (name == "load64") {
            rt(accessor(name, i), "(${MEM_D}II)J")
            return done(i, I64)
        }
        rt(accessor(name, i), "(${MEM_D}II)I")
        widened(i, op)
    }

    // ------------------------------------------------------------------ memory, accessed where the instruction is
    //
    // HotSpot inlines a method's callees until the method and what was inlined into it reach 8,000 bytes
    // (DesiredMethodLimit), and a function's code is cut into methods of nearly that (MethodSplitter): in those, a
    // call of WasmRt.load32 stayed a call, 14 to 24% of the accesses of a large program by their counts. The JVM's
    // own handles are not held to that limit (a VarHandle's code is inlined wherever its call is), so an access is
    // the handle's call, on the memory's bytes and the address as an index of them, and the handle's check of the
    // index is wasm's check of the address. An access of a byte is the array's own.
    //
    // That form is not the code's own everywhere: until the JVM has compiled the code, a handle's call is many times
    // a plain call's cost, and code that runs a short while (a program that makes functions as it runs has much of
    // it) ran slower with it; and in a function cut by size alone it gained nothing measurable. It pays where a
    // function's blocks that ran most are one method (MethodSplitter's core, from an earlier run's counts): there
    // the calls of WasmRt's loads and stores are changed to it ([AccessInPlace]). `-Dneonwasm.jit.siteAccess` makes
    // it the form of every access, for testing.
    //
    // The index ([index]) is the address where the address is in an array's range and negative where it is not, so
    // whatever is out of the memory's bounds fails the check: an IndexOutOfBoundsException, which the code's caller
    // makes the trap (WasmRt.run, WasmRt.osr).

    // (with the accesses in the code itself, a function's hot blocks gain by being one method: IrCodegen.hotCode)
    override val hotCode: HotCode? get() = if (LE.USE_VAR_HANDLES) AccessInPlace else null

    private fun bytes() {
        mem()
        mv.visitFieldInsn(GETFIELD, MEM, "bytes", "[B")
    }

    /**
     * Pushes the index in the memory's bytes of an access of [n] bytes at [base] + [off] (both unsigned, the sum of
     * 33 bits): the address where it and the access's last byte are below 2^31, a negative number or one past every
     * array's last index otherwise.
     */
    private fun index(base: Value, off: Int, n: Int) {
        val offset = off.toLong() and 0xFFFFFFFFL
        if (base is Const) {
            // (a constant without a value is a number's zero: pushConst)
            val known = when (val c = base.value) {
                null -> 0L
                is Int -> c.toLong()
                is Long -> c
                else -> throw JitBailout("wasm: an address of ${c.javaClass.name}")
            }
            val ea = (known and 0xFFFFFFFFL) + offset
            return iconst(if (ea + n > Int.MAX_VALUE) -1 else ea.toInt())
        }
        if (offset + n > Int.MAX_VALUE) return iconst(-1)
        load(base, I32)
        if (off == 0) return
        // base + off as ints is the address where base is not negative (a sum past 2^31 is negative: out of bounds,
        // as the address is); a negative base, 2^31 or more unsigned, makes the index negative whatever the sum is
        iconst(off)
        mv.visitInsn(IADD)
        load(base, I32)
        iconst(31)
        mv.visitInsn(ISHR)
        mv.visitInsn(IOR)
    }

    private fun view(name: String) = mv.visitFieldInsn(GETSTATIC, VIEWS, name, VAR_HANDLE_D)
    private fun viewGet(desc: String) = mv.visitMethodInsn(INVOKEVIRTUAL, VAR_HANDLE, "get", desc, false)
    private fun viewSet(desc: String) = mv.visitMethodInsn(INVOKEVIRTUAL, VAR_HANDLE, "set", desc, false)

    private fun siteLoad(i: Inst, op: Int) {
        val base = i.inputs[0]
        when (op) {
            Op.I64_LOAD, Op.F64_LOAD -> {
                view("I64")
                bytes()
                index(base, i.a, 8)
                viewGet("([BI)J")
                return done(i, I64)
            }
            Op.I32_LOAD, Op.F32_LOAD, Op.I64_LOAD32_S, Op.I64_LOAD32_U -> {
                view("I32")
                bytes()
                index(base, i.a, 4)
                viewGet("([BI)I")
            }
            Op.I32_LOAD16_S, Op.I32_LOAD16_U, Op.I64_LOAD16_S, Op.I64_LOAD16_U -> {
                view("I16")
                bytes()
                index(base, i.a, 2)
                viewGet("([BI)S")
                if (op == Op.I32_LOAD16_U || op == Op.I64_LOAD16_U) {
                    mv.visitLdcInsn(0xFFFF)
                    mv.visitInsn(IAND)
                }
            }
            else -> {
                bytes()
                index(base, i.a, 1)
                mv.visitInsn(BALOAD)
                if (op == Op.I32_LOAD8_U || op == Op.I64_LOAD8_U) {
                    iconst(0xFF)
                    mv.visitInsn(IAND)
                }
            }
        }
        widened(i, op)
    }

    private fun siteStore(i: Inst, op: Int) {
        val base = i.inputs[0]
        val v = i.inputs[1]
        when (op) {
            Op.I64_STORE, Op.F64_STORE -> {
                view("I64")
                bytes()
                index(base, i.a, 8)
                load(v, I64)
                viewSet("([BIJ)V")
            }
            Op.I32_STORE, Op.F32_STORE, Op.I64_STORE32 -> {
                view("I32")
                bytes()
                index(base, i.a, 4)
                load(v, I32)
                viewSet("([BII)V")
            }
            Op.I32_STORE16, Op.I64_STORE16 -> {
                view("I16")
                bytes()
                index(base, i.a, 2)
                load(v, I32)
                mv.visitInsn(I2S)
                viewSet("([BIS)V")
            }
            else -> {
                bytes()
                index(base, i.a, 1)
                load(v, I32)
                mv.visitInsn(BASTORE)
            }
        }
    }

    // ------------------------------------------------------------------ memory, accessed by its address (RawMemory)
    //
    // The accesses of 32 and 64 bits, where there is such a thing: the address of the bytes in their array, checked
    // against the array's length, then the access. Those of 16 are of two bytes at the index so checked, which the
    // JVM checks once more, and those of 8 are the array's own (index).

    /**
     * The accesses made so: all, unless they would make one method's code more than the JVM compiles; then those in the
     * most loops, as many as fit. (All of a function that is split in any case: a helper's call costs ART about three
     * times what the access in place does, and more code is more parts.)
     */
    private fun rawAccesses(): Set<Inst> {
        if (RawMemory.base < 0) return emptySet()
        val all = ArrayList<Pair<Inst, Block>>()
        for (b in g.blocks) for (i in b.insts) if (i.op in Op.I32_LOAD..Op.I64_STORE32) all.add(i to b)
        val size = 4 * g.code.code.size
        val room = (RAW_CODE - size) / RAW_BYTES
        if (size > RAW_CODE || all.size <= room) return all.mapTo(HashSet()) { it.first }
        val depth = loopDepths()
        return all.sortedByDescending { depth[it.second] ?: 0 }.take(room).mapTo(HashSet()) { it.first }
    }

    /** How many loops each block is in, for those in one. */
    private fun loopDepths(): Map<Block, Int> {
        val order = HashMap<Block, Int>()
        for ((k, b) in g.blocks.withIndex()) order[b] = k
        val depth = HashMap<Block, Int>()
        for (h in g.blocks) if (h.loopHeader) {
            val body = hashSetOf(h)
            val work = ArrayDeque(h.preds.filter { order[it]!! >= order[h]!! })
            while (work.isNotEmpty()) work.removeLast().let { if (body.add(it)) work.addAll(it.preds) }
            for (b in body) depth.merge(b, 1, Int::plus)
        }
        return depth
    }

    /** The functions of the module that loops call, but for this one: their links are read once, a few of them. */
    private fun linksInLoops(): List<Int> {
        if (!loops || !calls) return emptyList()
        val self = if (direct) WasmDialect.selfLink(g) else -1
        if (g.blocks.none { b -> b.insts.any { it.op == WasmIr.CALL && it.a != self } }) return emptyList()
        val depth = loopDepths()
        val out = LinkedHashMap<Int, Int>()
        for (b in g.blocks) depth[b]?.let { d -> for (i in b.insts) if (i.op == WasmIr.CALL && i.a != self) out.merge(i.a, d, ::maxOf) }
        return out.entries.sortedByDescending { it.value }.take(MAX_LINKS).map { it.key }
    }

    private fun loadBytes() {
        mem()
        mv.visitFieldInsn(GETFIELD, MEM, "bytes", "[B")
        mv.visitVarInsn(ASTORE, lBytes)
    }

    /**
     * Leaves in [lAddress] the address in the bytes' array ([lBytes]) of access [i], of [n] bytes at [base] + its offset
     * (both unsigned; a constant, or the class's field of it), having gone to the trap unless all of them are the array's. As `long`s: the address is under 2^34, and
     * an array shorter than [n] leaves the limit under every address. The one place where an access that nothing else
     * checks is allowed: [rawLoad] and [rawStore] make it right after this, of [lBytes] at [lAddress].
     */
    private fun rawAddress(base: Value, i: Inst, n: Int) {
        val out = lOutOfBounds ?: Label().also { lOutOfBounds = it }
        load(base, I32)
        mv.visitInsn(I2L)
        mv.visitLdcInsn(0xFFFFFFFFL)
        mv.visitInsn(LAND)
        if (i.b == 0) mv.visitLdcInsn((i.a.toLong() and 0xFFFFFFFFL) + RawMemory.base)
        else {
            field(i.b - 1)
            mv.visitLdcInsn(0xFFFFFFFFL)
            mv.visitInsn(LAND)
            mv.visitInsn(LADD)
            mv.visitLdcInsn(RawMemory.base.toLong())
        }
        mv.visitInsn(LADD)
        mv.visitInsn(DUP2)
        mv.visitVarInsn(LSTORE, lAddress)
        mv.visitVarInsn(ALOAD, lBytes)
        mv.visitInsn(ARRAYLENGTH)
        mv.visitInsn(I2L)
        mv.visitLdcInsn((RawMemory.base - n).toLong())
        mv.visitInsn(LADD)
        mv.visitInsn(LCMP)
        mv.visitJumpInsn(IFGT, out)
    }

    /** Pushes the bytes and the index in them of the access [rawAddress] checked, [plus] further. */
    private fun rawIndex(plus: Int) {
        mv.visitVarInsn(ALOAD, lBytes)
        mv.visitVarInsn(LLOAD, lAddress)
        mv.visitInsn(L2I)
        iconst(plus - RawMemory.base)
        mv.visitInsn(IADD)
    }

    /** Pushes the bytes and the index in them of access [i] of one byte: the array's own check is the access's, but where the offset is a field. */
    private fun rawByte(base: Value, i: Inst) {
        if (i.b != 0) {
            rawAddress(base, i, 1)
            return rawIndex(0)
        }
        mv.visitVarInsn(ALOAD, lBytes)
        index(base, i.a, 1)
    }

    private fun rawAccess(name: String, desc: String) = mv.visitMethodInsn(INVOKEVIRTUAL, RawMemory.CLASS, name, desc, false)

    private fun rawLoad(i: Inst, op: Int) {
        val base = i.inputs[0]
        val n = accessSize(op)
        if (n >= 4) {
            rawAddress(base, i, n)
            mv.visitVarInsn(ALOAD, lRaw)
            mv.visitVarInsn(ALOAD, lBytes)
            mv.visitVarInsn(LLOAD, lAddress)
            rawAccess(if (n == 8) "getLong" else "getInt", if (n == 8) "(${OBJECT_D}J)J" else "(${OBJECT_D}J)I")
            if (n == 8) return done(i, I64)
        } else if (n == 2) {
            val signed = op == Op.I32_LOAD16_S || op == Op.I64_LOAD16_S
            rawAddress(base, i, 2)
            rawIndex(0)
            mv.visitInsn(BALOAD)
            iconst(0xFF)
            mv.visitInsn(IAND)
            rawIndex(1)
            mv.visitInsn(BALOAD)
            if (!signed) {
                iconst(0xFF)
                mv.visitInsn(IAND)
            }
            iconst(8)
            mv.visitInsn(ISHL)
            mv.visitInsn(IOR)
        } else {
            rawByte(base, i)
            mv.visitInsn(BALOAD)
            if (op == Op.I32_LOAD8_U || op == Op.I64_LOAD8_U) {
                iconst(0xFF)
                mv.visitInsn(IAND)
            }
        }
        widened(i, op)
    }

    private fun rawStore(i: Inst, op: Int) {
        val base = i.inputs[0]
        val v = i.inputs[1]
        val n = accessSize(op)
        if (n >= 4) {
            rawAddress(base, i, n)
            mv.visitVarInsn(ALOAD, lRaw)
            mv.visitVarInsn(ALOAD, lBytes)
            mv.visitVarInsn(LLOAD, lAddress)
            load(v, if (n == 8) I64 else I32)
            rawAccess(if (n == 8) "putLong" else "putInt", if (n == 8) "(${OBJECT_D}JJ)V" else "(${OBJECT_D}JI)V")
        } else if (n == 2) {
            rawAddress(base, i, 2)
            rawIndex(0)
            load(v, I32)
            mv.visitInsn(BASTORE)
            rawIndex(1)
            load(v, I32)
            iconst(8)
            mv.visitInsn(ISHR)
            mv.visitInsn(BASTORE)
        } else {
            rawByte(base, i)
            load(v, I32)
            mv.visitInsn(BASTORE)
        }
    }

    /** The bytes that load or store [op] accesses. */
    private fun accessSize(op: Int): Int = when (op) {
        Op.I64_LOAD, Op.F64_LOAD, Op.I64_STORE, Op.F64_STORE -> 8
        Op.I32_LOAD, Op.F32_LOAD, Op.I64_LOAD32_S, Op.I64_LOAD32_U, Op.I32_STORE, Op.F32_STORE, Op.I64_STORE32 -> 4
        Op.I32_LOAD16_S, Op.I32_LOAD16_U, Op.I64_LOAD16_S, Op.I64_LOAD16_U, Op.I32_STORE16, Op.I64_STORE16 -> 2
        else -> 1
    }

    /** The int on the stack, what load [op] read, as its result. */
    private fun widened(i: Inst, op: Int) {
        if (op < Op.I64_LOAD8_S) return done(i, I32)
        mv.visitInsn(I2L)
        if (op == Op.I64_LOAD32_U) {
            mv.visitLdcInsn(0xFFFFFFFFL)
            mv.visitInsn(LAND)
        }
        done(i, I64)
    }

    override fun end() {
        val out = lOutOfBounds ?: return
        mv.visitLabel(out)
        rt("oob", "()Ldev/mooner/neonwasm/WasmTrap;")
        mv.visitInsn(ATHROW)
    }

    // ------------------------------------------------------------------ the numeric instructions

    private fun jdk(owner: String, name: String, desc: String) = mv.visitMethodInsn(INVOKESTATIC, owner, name, desc, false)

    /** Pushes the i32 [v] as the unsigned number it is, a long. */
    private fun unsigned(v: Value) {
        load(v, I32)
        mv.visitInsn(I2L)
        mv.visitLdcInsn(0xFFFFFFFFL)
        mv.visitInsn(LAND)
    }

    /**
     * The jump that tests integer comparison [op] (0x45 to 0x5A) of its operands [a], taken where it holds (where it
     * does not, [negate]): the operands are pushed, with what the jump needs between them and it.
     */
    private fun compare(op: Int, a: Array<Value>, negate: Boolean): Int {
        val jump = when (op) {
            0x45 -> {
                load(a[0], I32)
                IFEQ
            }
            0x50 -> {
                load(a[0], I64)
                mv.visitInsn(LCONST_0)
                mv.visitInsn(LCMP)
                IFEQ
            }
            in 0x46..0x4F -> {
                load(a[0], I32)
                load(a[1], I32)
                when (op) {
                    0x46 -> IF_ICMPEQ
                    0x47 -> IF_ICMPNE
                    0x48 -> IF_ICMPLT
                    0x4A -> IF_ICMPGT
                    0x4C -> IF_ICMPLE
                    0x4E -> IF_ICMPGE
                    else -> {
                        jdk("java/lang/Integer", "compareUnsigned", "(II)I")
                        when (op) {
                            0x49 -> IFLT
                            0x4B -> IFGT
                            0x4D -> IFLE
                            else -> IFGE
                        }
                    }
                }
            }
            else -> {
                load(a[0], I64)
                load(a[1], I64)
                if (op == 0x54 || op == 0x56 || op == 0x58 || op == 0x5A) jdk("java/lang/Long", "compareUnsigned", "(JJ)I")
                else mv.visitInsn(LCMP)
                when (op) {
                    0x51 -> IFEQ
                    0x52 -> IFNE
                    0x53, 0x54 -> IFLT
                    0x55, 0x56 -> IFGT
                    0x57, 0x58 -> IFLE
                    else -> IFGE
                }
            }
        }
        return if (negate) negated(jump) else jump
    }

    private fun negated(jump: Int): Int = when (jump) {
        IFEQ -> IFNE
        IFNE -> IFEQ
        IFLT -> IFGE
        IFGE -> IFLT
        IFGT -> IFLE
        IFLE -> IFGT
        IF_ICMPEQ -> IF_ICMPNE
        IF_ICMPNE -> IF_ICMPEQ
        IF_ICMPLT -> IF_ICMPGE
        IF_ICMPGE -> IF_ICMPLT
        IF_ICMPGT -> IF_ICMPLE
        IF_ICMPLE -> IF_ICMPGT
        else -> throw JitBailout("wasm: jump $jump")
    }

    private fun numeric(i: Inst, op: Int) {
        val a = i.inputs
        val k = WasmKinds.numeric(op)
        /** Both operands as [kind], then JVM instruction [insn]. */
        fun binary(kind: Byte, insn: Int) {
            load(a[0], kind)
            load(a[1], kind)
            mv.visitInsn(insn)
        }
        /** An i64 shift: the count as an int. */
        fun shift(insn: Int) {
            load(a[0], I64)
            load(a[1], I32)
            mv.visitInsn(insn)
        }
        fun f32(insn: Int) = binary(F32, insn)
        fun f64(insn: Int) = binary(F64, insn)
        /** The interpreter's function [name] of the operands as [kind], for what the JVM has no instruction for. */
        fun call(name: String, kind: Byte, desc: String) {
            for (v in a) load(v, kind)
            mv.visitMethodInsn(INVOKESTATIC, NUMERIC, name, desc, false)
        }
        /** An f32 as the double it is, [body], and the double it leaves as an f32. */
        fun asDouble(body: () -> Unit) {
            load(a[0], F32)
            mv.visitInsn(F2D)
            body()
            mv.visitInsn(D2F)
        }
        /** A truncation, by function [name] of a double. */
        fun trunc(from: Byte, name: String, desc: String) {
            load(a[0], from)
            if (from == F32) mv.visitInsn(F2D)
            mv.visitMethodInsn(INVOKESTATIC, NUMERIC, name, desc, false)
        }
        fun rounding(name: String) = mv.visitMethodInsn(INVOKESTATIC, NUMERIC, name, "(D)D", false)
        when (op) {
            in 0x45..0x5A -> bool(compare(op, a, negate = false))
            // the floats' comparisons: false where an operand is a NaN, but `ne`
            0x5B -> { f32(FCMPL); bool(IFEQ) }
            0x5C -> { f32(FCMPL); bool(IFNE) }
            0x5D -> { f32(FCMPG); bool(IFLT) }
            0x5E -> { f32(FCMPL); bool(IFGT) }
            0x5F -> { f32(FCMPG); bool(IFLE) }
            0x60 -> { f32(FCMPL); bool(IFGE) }
            0x61 -> { f64(DCMPL); bool(IFEQ) }
            0x62 -> { f64(DCMPL); bool(IFNE) }
            0x63 -> { f64(DCMPG); bool(IFLT) }
            0x64 -> { f64(DCMPL); bool(IFGT) }
            0x65 -> { f64(DCMPG); bool(IFLE) }
            0x66 -> { f64(DCMPL); bool(IFGE) }
            0x67 -> { load(a[0], I32); jdk("java/lang/Integer", "numberOfLeadingZeros", "(I)I") }
            0x68 -> { load(a[0], I32); jdk("java/lang/Integer", "numberOfTrailingZeros", "(I)I") }
            0x69 -> { load(a[0], I32); jdk("java/lang/Integer", "bitCount", "(I)I") }
            0x6A -> binary(I32, IADD)
            0x6B -> binary(I32, ISUB)
            0x6C -> binary(I32, IMUL)
            0x6D, 0x6E, 0x6F, 0x70 -> {
                load(a[0], I32)
                load(a[1], I32)
                mv.visitMethodInsn(INVOKESTATIC, NUMERIC, DIVISIONS[op - 0x6D], "(II)I", false)
            }
            0x71 -> binary(I32, IAND)
            0x72 -> binary(I32, IOR)
            0x73 -> binary(I32, IXOR)
            0x74 -> binary(I32, ISHL)
            0x75 -> binary(I32, ISHR)
            0x76 -> binary(I32, IUSHR)
            0x77 -> { load(a[0], I32); load(a[1], I32); jdk("java/lang/Integer", "rotateLeft", "(II)I") }
            0x78 -> { load(a[0], I32); load(a[1], I32); jdk("java/lang/Integer", "rotateRight", "(II)I") }
            0x79 -> { load(a[0], I64); jdk("java/lang/Long", "numberOfLeadingZeros", "(J)I"); mv.visitInsn(I2L) }
            0x7A -> { load(a[0], I64); jdk("java/lang/Long", "numberOfTrailingZeros", "(J)I"); mv.visitInsn(I2L) }
            0x7B -> { load(a[0], I64); jdk("java/lang/Long", "bitCount", "(J)I"); mv.visitInsn(I2L) }
            0x7C -> binary(I64, LADD)
            0x7D -> binary(I64, LSUB)
            0x7E -> binary(I64, LMUL)
            0x7F, 0x80, 0x81, 0x82 -> {
                load(a[0], I64)
                load(a[1], I64)
                mv.visitMethodInsn(INVOKESTATIC, NUMERIC, DIVISIONS[op - 0x7F], "(JJ)J", false)
            }
            0x83 -> binary(I64, LAND)
            0x84 -> binary(I64, LOR)
            0x85 -> binary(I64, LXOR)
            0x86 -> shift(LSHL)
            0x87 -> shift(LSHR)
            0x88 -> shift(LUSHR)
            0x89 -> { load(a[0], I64); load(a[1], I32); jdk("java/lang/Long", "rotateLeft", "(JI)J") }
            0x8A -> { load(a[0], I64); load(a[1], I32); jdk("java/lang/Long", "rotateRight", "(JI)J") }
            0x8B -> { load(a[0], F32); jdk("java/lang/Math", "abs", "(F)F") }
            0x8C -> { load(a[0], I32); mv.visitLdcInsn(Int.MIN_VALUE); mv.visitInsn(IXOR) }
            0x8D -> asDouble { rounding("ceil") }
            0x8E -> asDouble { rounding("floor") }
            0x8F -> asDouble { rounding("trunc") }
            0x90 -> asDouble { rounding("nearest") }
            0x91 -> asDouble { jdk("java/lang/Math", "sqrt", "(D)D") }
            0x92 -> f32(FADD)
            0x93 -> f32(FSUB)
            0x94 -> f32(FMUL)
            0x95 -> f32(FDIV)
            0x96 -> call("min", F32, "(FF)F")
            0x97 -> call("max", F32, "(FF)F")
            0x98 -> {
                load(a[0], I32); mv.visitLdcInsn(Int.MAX_VALUE); mv.visitInsn(IAND)
                load(a[1], I32); mv.visitLdcInsn(Int.MIN_VALUE); mv.visitInsn(IAND)
                mv.visitInsn(IOR)
            }
            0x99 -> { load(a[0], F64); jdk("java/lang/Math", "abs", "(D)D") }
            0x9A -> { load(a[0], I64); mv.visitLdcInsn(Long.MIN_VALUE); mv.visitInsn(LXOR) }
            0x9B -> call("ceil", F64, "(D)D")
            0x9C -> call("floor", F64, "(D)D")
            0x9D -> call("trunc", F64, "(D)D")
            0x9E -> call("nearest", F64, "(D)D")
            0x9F -> { load(a[0], F64); jdk("java/lang/Math", "sqrt", "(D)D") }
            0xA0 -> f64(DADD)
            0xA1 -> f64(DSUB)
            0xA2 -> f64(DMUL)
            0xA3 -> f64(DDIV)
            0xA4 -> call("min", F64, "(DD)D")
            0xA5 -> call("max", F64, "(DD)D")
            0xA6 -> {
                load(a[0], I64); mv.visitLdcInsn(Long.MAX_VALUE); mv.visitInsn(LAND)
                load(a[1], I64); mv.visitLdcInsn(Long.MIN_VALUE); mv.visitInsn(LAND)
                mv.visitInsn(LOR)
            }
            0xA8, 0xAA -> trunc(if (op == 0xA8) F32 else F64, "truncS32", "(D)I")
            0xA9, 0xAB -> trunc(if (op == 0xA9) F32 else F64, "truncU32", "(D)I")
            0xAC -> { load(a[0], I32); mv.visitInsn(I2L) }
            0xAD -> unsigned(a[0])
            0xAE, 0xB0 -> trunc(if (op == 0xAE) F32 else F64, "truncS64", "(D)J")
            0xAF, 0xB1 -> trunc(if (op == 0xAF) F32 else F64, "truncU64", "(D)J")
            0xB2 -> { load(a[0], I32); mv.visitInsn(I2F) }
            0xB3 -> { unsigned(a[0]); mv.visitInsn(L2F) }
            0xB4 -> { load(a[0], I64); mv.visitInsn(L2F) }
            0xB5 -> call("unsignedToF32", I64, "(J)F")
            0xB6 -> { load(a[0], F64); mv.visitInsn(D2F) }
            0xB7 -> { load(a[0], I32); mv.visitInsn(I2D) }
            0xB8 -> { unsigned(a[0]); mv.visitInsn(L2D) }
            0xB9 -> { load(a[0], I64); mv.visitInsn(L2D) }
            0xBA -> call("unsignedToF64", I64, "(J)D")
            0xBB -> { load(a[0], F32); mv.visitInsn(F2D) }
            0xC0 -> { load(a[0], I32); mv.visitInsn(I2B) }
            0xC1 -> { load(a[0], I32); mv.visitInsn(I2S) }
            0xC2 -> { load(a[0], I32); mv.visitInsn(I2B); mv.visitInsn(I2L) }
            0xC3 -> { load(a[0], I32); mv.visitInsn(I2S); mv.visitInsn(I2L) }
            0xC4 -> { load(a[0], I32); mv.visitInsn(I2L) }
            Op.TRUNC_SAT_BASE -> { load(a[0], F32); mv.visitInsn(F2I) }
            Op.TRUNC_SAT_BASE + 1 -> trunc(F32, "satU32", "(D)I")
            Op.TRUNC_SAT_BASE + 2 -> { load(a[0], F64); mv.visitInsn(D2I) }
            Op.TRUNC_SAT_BASE + 3 -> trunc(F64, "satU32", "(D)I")
            Op.TRUNC_SAT_BASE + 4 -> { load(a[0], F32); mv.visitInsn(F2L) }
            Op.TRUNC_SAT_BASE + 5 -> trunc(F32, "satU64", "(D)J")
            Op.TRUNC_SAT_BASE + 6 -> { load(a[0], F64); mv.visitInsn(D2L) }
            Op.TRUNC_SAT_BASE + 7 -> trunc(F64, "satU64", "(D)J")
            else -> throw JitBailout("wasm: no code for ${g.ops.info(op).name}")
        }
        done(i, k)
    }

    // ------------------------------------------------------------------ control

    /** A branch tests the comparison it was built from ([Inst.a]) or its input against zero; [Inst.b] 1 negates it. */
    override fun branch(i: Inst): Int {
        opLine(if (i.a != 0) 3000 + i.a else Ir.BRANCH)
        if (i.a != 0) return compare(i.a, i.inputs, negate = i.b == 1)
        load(i.inputs[0], I32)
        return if (i.b == 1) IFEQ else IFNE
    }

    override fun switchIndex(i: Inst) {
        opLine(Ir.SWITCH)
        load(i.inputs[0], I32)
    }

    override fun otherTerminator(i: Inst): Boolean {
        if (i.op != Ir.THROW_ERROR) return false
        rt("unreachable", "()Ldev/mooner/neonwasm/WasmTrap;")
        mv.visitInsn(ATHROW)
        return true
    }

    override fun pushConst(c: Const, want: Byte) {
        when (val v = c.value) {
            null -> if (want == ANY_KIND) mv.visitInsn(ACONST_NULL) else WasmKinds.rep(want).zero(mv)
            is Int -> when (want) {
                I64 -> long(v.toLong())
                F32 if !Float.fromBits(v).isNaN() -> mv.visitLdcInsn(Float.fromBits(v))
                else -> {
                    iconst(v)
                    WasmKinds.convert(this, I32, want)
                }
            }
            // (a NaN from its bits: the class file's constants need not keep them)
            is Long -> when (want) {
                I32 -> iconst(v.toInt())
                F64 if !Double.fromBits(v).isNaN() -> mv.visitLdcInsn(Double.fromBits(v))
                else -> {
                    long(v)
                    WasmKinds.convert(this, I64, want)
                }
            }
            else -> throw JitBailout("wasm: a constant of ${v.javaClass.name}")
        }
    }

    private fun long(v: Long) {
        when (v) {
            0L -> mv.visitInsn(LCONST_0)
            1L -> mv.visitInsn(LCONST_1)
            else -> mv.visitLdcInsn(v)
        }
    }

    // A loop that moves to a later version of the code passes its locals boxed (the core's exit methods): a constant
    // as its box. Wasm's code has no other exits: no speculation, no call compiled inlined, no suspension.

    override fun constObject(em: Emit, c: Const) {
        when (val v = c.value) {
            null -> em.mv.visitInsn(ACONST_NULL)
            is Int -> {
                em.iconst(v)
                WasmKinds.convert(em, I32, ANY_KIND)
            }
            is Long -> {
                em.mv.visitLdcInsn(v)
                WasmKinds.convert(em, I64, ANY_KIND)
            }
            else -> throw JitBailout("wasm: a constant of ${v.javaClass.name}")
        }
    }

    override fun allocateVirtual(em: Emit, v: Inst) = throw JitBailout("wasm: no virtual objects")
    override fun inlinedRecord(em: Emit, site: InlineSite, state: FrameState, inner: Int, value: (Value) -> Unit, array: (Array<Value>) -> Unit) =
        throw JitBailout("wasm: no inlining")
    override fun stressExit(em: Emit) = throw JitBailout("wasm: no exits")
    override fun suspendCall(em: Emit, i: Inst, value: (Value) -> Unit) = throw JitBailout("wasm: no suspensions")
    override fun newEmitter(m: MethodVisitor, first: Int): Emit = object : JvmEmitter(m) {
        var top = first
        override fun alloc(n: Int): Int = top.also { top += n }
    }

    override val deadValue: Any? get() = null

    /** The loops' headers: where a backward branch goes (a LOOP, which the interpreter counts its iterations at). */
    override fun backEdgeTargets(): IntArray = loopHeaders(g.code.code)

    companion object {
        const val RT = "dev/mooner/neonwasm/WasmRt"
        private const val NUMERIC = "dev/mooner/neonwasm/Numeric"
        private const val SIMD_OPS = "dev/mooner/neonwasm/SimdOps"
        const val FRAME = "dev/mooner/neonwasm/WasmFrame"
        const val FRAME_D = "L$FRAME;"
        const val ENV = "dev/mooner/neonwasm/WasmEnv"
        const val ENV_D = "L$ENV;"
        private const val CODE = "dev/mooner/neonwasm/WasmCode"
        private const val CODE_D = "L$CODE;"
        private const val LINK = "dev/mooner/neonwasm/WasmLink"
        private const val LINK_D = "L$LINK;"
        private const val CTX = "dev/mooner/neonwasm/WasmContext"
        private const val CTX_D = "L$CTX;"
        private const val MEM = "dev/mooner/neonwasm/WasmMemory"
        private const val MEM_D = "L$MEM;"
        private const val VIEWS = "dev/mooner/neonwasm/LEViews"
        private const val VAR_HANDLE = "java/lang/invoke/VarHandle"
        private const val VAR_HANDLE_D = "L$VAR_HANDLE;"
        private const val GLOBAL = "dev/mooner/neonwasm/WasmGlobal"
        private const val GLOBAL_D = "L$GLOBAL;"
        private const val OBJECT_D = "Ljava/lang/Object;"
        private const val FUNCTION = "dev/mooner/neonwasm/WasmFunction"
        private const val FUNCTION_D = "L$FUNCTION;"

        /** The descriptor of [WasmCode]'s method for [n] slots of parameters. */
        fun callDesc(n: Int) = "(${ENV_D}I" + "J".repeat(n) + ")J"

        private const val I32 = WasmKinds.I32
        private const val I64 = WasmKinds.I64
        private const val F32 = WasmKinds.F32
        private const val F64 = WasmKinds.F64
        /**
         * The largest function whose accesses are of the form for loops, in ints of its code. The large program of
         * docs/NEONWASM.md §4 runs as fast with 1,200 as with 0, and a quarter to a third slower with that form in
         * every function.
         */
        private const val LOOP_CODE = 1200
        /** The bytes a function's code and its accesses in place are kept under ([rawAccesses]), and about what one takes. */
        private const val RAW_CODE = 7000
        private const val RAW_BYTES = 40
        /** The most links read ahead of the loops that call by them ([linksInLoops]). */
        private const val MAX_LINKS = 4
        private val DIVISIONS = arrayOf("divS", "divU", "remS", "remU")
        private val OP_LINES = java.lang.Boolean.getBoolean("neonwasm.jit.opLines")

        /**
         * Whether every access of memory is code where the instruction is (the comment above [bytes]) and not a call
         * of [WasmRt]'s: `-Dneonwasm.jit.siteAccess`, where [LE] reads through view handles (not on ART). Code made
         * the one way and code made the other run together.
         */
        @JvmField val SITE_ACCESS: Boolean = LE.USE_VAR_HANDLES && java.lang.Boolean.getBoolean("neonwasm.jit.siteAccess")

        /** The positions of the LOOPs of [code], sorted: every backward branch goes to one. */
        fun loopHeaders(code: IntArray): IntArray {
            val out = ArrayList<Int>()
            var pc = 0
            while (pc < code.size) {
                if (code[pc] == Op.LOOP) out.add(pc)
                pc += Op.length(code, pc)
            }
            return out.toIntArray()
        }
    }
}
