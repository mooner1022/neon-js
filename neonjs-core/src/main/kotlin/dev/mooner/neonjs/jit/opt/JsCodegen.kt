package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.builtins.Direct
import dev.mooner.neonjs.compiler.ElemForm
import dev.mooner.neonjs.compiler.ValueProfile
import dev.mooner.neonjs.compiler.Op
import dev.mooner.neonjs.jit.*
import dev.mooner.neonjs.runtime.JSArray
import dev.mooner.neonjs.runtime.JSObject
import dev.mooner.neonjs.runtime.MathIntrinsic
import dev.mooner.neonjs.runtime.Null
import dev.mooner.neonjs.runtime.PropertyMap
import dev.mooner.neonjs.runtime.Shape
import dev.mooner.neonjs.runtime.Undefined
import dev.mooner.neonjs.runtime.Uninitialized
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*

private const val GLOBAL_ENV = "dev/mooner/neonjs/runtime/GlobalEnv"
private const val GLOBAL_BINDING = "dev/mooner/neonjs/runtime/GlobalBinding"
private const val NATIVE = "dev/mooner/neonjs/runtime/NativeFunction"
private const val ARRAY = "dev/mooner/neonjs/runtime/JSArray"
private const val ROOM = "dev/mooner/neonjs/runtime/ArrayRoom"
private const val TABLE = "dev/mooner/neonjs/builtins/OrderedTable"
private const val TYPED = "dev/mooner/neonjs/builtins/JSTypedArray"
private const val BUFFER = "dev/mooner/neonjs/builtins/JSArrayBuffer"
private const val HOST_INVOKER = "dev/mooner/neonjs/interop/HostInvoker"
private const val HOST_METHOD_FN = "dev/mooner/neonjs/interop/HostMethodFunction"
private const val HOST_OBJECT = "dev/mooner/neonjs/interop/HostObject"
private const val HOST_BRIDGE = "dev/mooner/neonjs/interop/HostBridge"
private const val JITRT = "dev/mooner/neonjs/jit/JitRt"
private const val HOLE = "dev/mooner/neonjs/runtime/Hole"
private const val NOT_FOUND = "dev/mooner/neonjs/runtime/NotFound"
private const val ITER_RECORD = "dev/mooner/neonjs/vm/IteratorRecord"
private const val CURSOR = "dev/mooner/neonjs/builtins/HeldEntry"
private const val GLOBAL_ENV_D = "L$GLOBAL_ENV;"
private const val ACCESSOR = "dev/mooner/neonjs/runtime/Accessor"
private const val ENV = "dev/mooner/neonjs/runtime/Env"
private const val ENV_D = "L$ENV;"
private const val DECL_ENV = "dev/mooner/neonjs/runtime/DeclEnv"
private const val JSOBJECT = "dev/mooner/neonjs/runtime/JSObject"
private const val PMAP = "dev/mooner/neonjs/runtime/PropertyMap"
private const val SHAPE = "dev/mooner/neonjs/runtime/Shape"
private const val SHAPE_D = "L$SHAPE;"
private const val PMAP_D = "L$PMAP;"
private const val NUMBER_CELL = "$PMAP\$NumberCell"
private const val SUPER = IrCodegen.SUPER

/** How a value is compared with a constant string ([JsCodegen.equalsText]). */
internal object TextComparison {
    /**
     * The longest string compared by its length and characters alone; from 2 on longer ones are so at first. String.equals
     * takes ART ten times as long as a few characters, HotSpot about as long as two (`-Dneonjs.jit.byCharacter=N`).
     */
    @JvmField var BY_CHARACTER: Int = Integer.getInteger("neonjs.jit.byCharacter", if (System.getProperty("java.vm.name") == "Dalvik") 4 else 1)
}

/**
 * JavaScript's code in the optimizing tier ([IrCodegen]): each instruction gets the baseline's code for its kinds (the
 * same JVM operations and `JitRt` helpers, [JsEmit.emitHelper] for those not specialized), so the code does what the
 * baseline does, and the specialized forms the tier's speculations make (shape-guarded slots, int32 arithmetic with
 * exits, builtins computed in place, inlined calls' frames).
 */
internal class JsCodegen(
    g: Graph,
    mv: MethodVisitor,
    kinds: Kinds,
    private val ints: Boolean,
    cw: org.objectweb.asm.ClassWriter,
    className: String,
) : IrCodegen(g, mv, kinds, cw, className), JsEmit {
    private val intKind = if (ints) JT.INT else JT.NUM

    // JavaScript's frame (its code block, realm, function...) and agent, as T1's code holds them
    override val frameClass: String get() = FRAME
    override val agentClass: String get() = AGENT

    override fun entry() {
        mv.visitVarInsn(ALOAD, L_FRAME)
        mv.visitTypeInsn(CHECKCAST, FRAME)
        mv.visitVarInsn(ASTORE, L_FRAME)
        if (g.direct >= 0) directEntry() else for (i in numberCalls) if (i in local) duals[i] = tempD()
        // (not an instruction's: those are used again by the next, IrCodegen.emitBlock)
        if (g.blocks.any { it.catchEntry }) caught = temp()
        if (g.blocks.any { b -> b.insts.any { it.op == Op.ADD && it.c == JsIr.APPENDS } }) {
            // (new for each entry: what an activation that left by an exit owned is nobody's)
            owner = temp()
            mv.visitTypeInsn(NEW, "java/lang/Object")
            mv.visitInsn(DUP)
            mv.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            mv.visitVarInsn(ASTORE, owner)
        }
    }

    override fun loadConstants() {
        frame()
        mv.visitFieldInsn(GETFIELD, FRAME, "code", CODEBLOCK_D)
        mv.visitFieldInsn(GETFIELD, CODEBLOCK, "constants", CONSTS_D)
    }

    override fun loadAgent() {
        frame()
        mv.visitFieldInsn(GETFIELD, FRAME, "realm", REALM_D)
        mv.visitFieldInsn(GETFIELD, "dev/mooner/neonjs/runtime/Realm", "agent", AGENT_D)
    }
    // an inlined body reads its own constants and environment, and its calls record their position in Frame.inlinePc
    override fun consts() = mv.visitVarInsn(ALOAD, curSite?.let { constsLocal[it.code]!! } ?: L_CONSTS)
    // (an inlined body's instructions have theirs as an input)
    override fun inlinedEnv(): Int = if (curSite == null) -1 else throw JitBailout("the frame's environment in an inlined body")
    override val inInlinedBody: Boolean get() = curSite != null

    /** In an exit method: pushes the constants of [cb], the frame's code block's or one in T2Code.data. */
    private fun constantsOf(em: JsEmit, cb: dev.mooner.neonjs.compiler.CodeUnit) {
        if (cb === g.code) {
            em.mv.visitVarInsn(ALOAD, L_FRAME)
            em.mv.visitFieldInsn(GETFIELD, FRAME, "code", CODEBLOCK_D)
            em.mv.visitFieldInsn(GETFIELD, CODEBLOCK, "constants", CONSTS_D)
        } else {
            em.mv.visitVarInsn(ALOAD, 0)
            em.mv.visitFieldInsn(GETFIELD, SUPER, "data", CONSTS_D)
            em.iconst(g.dataIndex(cb.constants))
            em.mv.visitInsn(AALOAD)
            em.mv.visitTypeInsn(CHECKCAST, CONSTS_D)
        }
    }

    /** Pushes constant [c] as the Object the interpreter holds (as [pushConst] does with an Object wanted). */
    override fun constObject(em: Emit, c: Const) {
        em as JsEmit
        val v = c.value
        when {
            v === Undefined -> em.pushUndefined()
            v === Null -> em.getstatic("dev/mooner/neonjs/runtime/Null", "INSTANCE", "Ldev/mooner/neonjs/runtime/Null;")
            v === Uninitialized -> em.getstatic("dev/mooner/neonjs/runtime/Uninitialized", "INSTANCE", "Ldev/mooner/neonjs/runtime/Uninitialized;")
            v == true -> em.getstatic("java/lang/Boolean", "TRUE", "Ljava/lang/Boolean;")
            v == false -> em.getstatic("java/lang/Boolean", "FALSE", "Ljava/lang/Boolean;")
            c.k >= 0 -> {
                constantsOf(em, c.code ?: g.code)
                em.iconst(c.k)
                em.mv.visitInsn(AALOAD)
            }
            JitInput.constKind(v) == JitInput.CONST_INT -> {
                em.iconst((v as Double).toInt())
                em.mv.visitMethodInsn(INVOKESTATIC, "dev/mooner/neonjs/runtime/Ops", "num", "(I)$OBJ", false)
            }
            v is Double || v is dev.mooner.neonjs.runtime.JSBigInt -> {
                em.mv.visitVarInsn(ALOAD, 0)
                em.mv.visitFieldInsn(GETFIELD, SUPER, "data", CONSTS_D)
                em.iconst(g.dataIndex(v))
                em.mv.visitInsn(AALOAD)
            }
            else -> throw JitBailout("constant $v")
        }
    }

    override fun pushConst(c: Const, want: Byte) {
        val v = c.value
        val k = kinds.constKind(v)
        if (want == JT.ANY) {
            when {
                v === Undefined -> pushUndefined()
                v === Null -> getstatic("dev/mooner/neonjs/runtime/Null", "INSTANCE", "Ldev/mooner/neonjs/runtime/Null;")
                v == true -> getstatic("java/lang/Boolean", "TRUE", "Ljava/lang/Boolean;")
                v == false -> getstatic("java/lang/Boolean", "FALSE", "Ljava/lang/Boolean;")
                c.k >= 0 -> {
                    // from the constants of its code block
                    mv.visitVarInsn(ALOAD, c.code?.let { constsLocal[it] } ?: L_CONSTS)
                    iconst(c.k)
                    mv.visitInsn(AALOAD)
                }
                JitInput.constKind(v) == JitInput.CONST_INT -> {
                    // PUSH_INT: an int32, boxed as the baseline boxes it
                    iconst((v as Double).toInt())
                    mv.visitMethodInsn(INVOKESTATIC, "dev/mooner/neonjs/runtime/Ops", "num", "(I)$OBJ", false)
                }
                v is Double || v is dev.mooner.neonjs.runtime.JSBigInt -> {
                    // (a global constant's value: GlobalIC.value)
                    mv.visitVarInsn(ALOAD, dataLocal)
                    iconst(g.dataIndex(v))
                    mv.visitInsn(AALOAD)
                }
                else -> throw JitBailout("constant $v")
            }
            return
        }
        when (want) {
            JT.BOOL -> if (k == JT.BOOL) iconst(if (v == true) 1 else 0) else throw JitBailout("constant $v as a boolean")
            JT.INT -> if (k == JT.INT) iconst((v as Double).toInt()) else throw JitBailout("constant $v as an int")
            JT.NUM -> if (JT.isNum(k)) {
                val d = v as Double
                when {
                    d == 0.0 && 1.0 / d > 0 -> mv.visitInsn(DCONST_0)
                    d == 1.0 -> mv.visitInsn(DCONST_1)
                    else -> mv.visitLdcInsn(d)
                }
            } else throw JitBailout("constant $v as a number")
        }
    }

    /**
     * The receiver of LOAD_SLOT, STORE_SLOT or ADD_SLOT [i] (its first input), a JSObject, in local [o]: checked for the
     * shape its cache saw (else to [exit]) unless that is known there (KnownShapes).
     */
    private fun receiver(i: Inst, o: Int, exit: Label) {
        val known = i.known and KnownShapes.SHAPE != 0
        if (!known && (g.data[i.a] as? Shape)?.ownerClass === JSArray::class.java) return plainArray(i, o, exit)
        load(i.inputs[0], JT.ANY)
        if (!known) {
            mv.visitTypeInsn(INSTANCEOF, "dev/mooner/neonjs/runtime/JSObject")
            mv.visitJumpInsn(IFEQ, exit)
            load(i.inputs[0], JT.ANY)
        }
        mv.visitTypeInsn(CHECKCAST, "dev/mooner/neonjs/runtime/JSObject")
        mv.visitVarInsn(ASTORE, o)
        if (!known) shapeCheck(o, i.a, exit)
    }

    /**
     * [receiver] where the shape is the empty one of the arrays of a prototype, that of nearly every array: no array has a map
     * for it (Shape.emptyShapeOf, looked at here without the calls).
     */
    private fun plainArray(i: Inst, o: Int, exit: Label) {
        val s = temp()
        val p = temp()
        val slow = Label()
        val ok = Label()
        load(i.inputs[0], JT.ANY)
        mv.visitTypeInsn(INSTANCEOF, ARRAY)
        mv.visitJumpInsn(IFEQ, exit)
        load(i.inputs[0], JT.ANY)
        mv.visitTypeInsn(CHECKCAST, JSOBJECT)
        mv.visitVarInsn(ASTORE, o)
        mv.visitVarInsn(ALOAD, dataLocal)
        iconst(i.a)
        mv.visitInsn(AALOAD)
        mv.visitVarInsn(ASTORE, s)
        mv.visitVarInsn(ALOAD, o)
        mv.visitFieldInsn(GETFIELD, PMAP, "shape", "Ldev/mooner/neonjs/runtime/Shape;")
        mv.visitJumpInsn(IFNONNULL, slow)
        mv.visitVarInsn(ALOAD, o)
        mv.visitFieldInsn(GETFIELD, JSOBJECT, "special", "I")
        iconst(JSObject.SPECIAL_GET or JSObject.SPECIAL_SET or JSObject.SPECIAL_HAS)
        mv.visitInsn(IAND)
        mv.visitJumpInsn(IFNE, slow)
        mv.visitVarInsn(ALOAD, o)
        mv.visitFieldInsn(GETFIELD, JSOBJECT, "proto", "L$JSOBJECT;")
        mv.visitVarInsn(ASTORE, p)
        mv.visitVarInsn(ALOAD, p)
        mv.visitJumpInsn(IFNULL, exit)
        mv.visitVarInsn(ALOAD, p)
        mv.visitFieldInsn(GETFIELD, JSOBJECT, "childShapes", OBJ)
        mv.visitVarInsn(ALOAD, s)
        mv.visitJumpInsn(IF_ACMPEQ, ok)
        mv.visitLabel(slow)
        shapeCheckWith(o, s, exit)
        mv.visitLabel(ok)
    }

    /** Jumps to [exit] unless the object in local [obj] has a property map whose shape is the graph's data [shapeIndex]. */
    private fun shapeCheck(obj: Int, shapeIndex: Int, exit: Label) {
        val t = temp()
        mv.visitVarInsn(ALOAD, dataLocal)
        iconst(shapeIndex)
        mv.visitInsn(AALOAD)
        mv.visitVarInsn(ASTORE, t)
        shapeCheckWith(obj, t, exit)
    }

    /**
     * [shapeCheck] with the shape in local [shape]: the shape of the object with a property map, or of an object without
     * one (an empty array, say) the empty shape of its prototype and class, as the caches compare (PropCache.shapeOf).
     */
    private fun shapeCheckWith(obj: Int, shape: Int, exit: Label) {
        shapeOf(obj)
        mv.visitVarInsn(ALOAD, shape)
        mv.visitJumpInsn(IF_ACMPNE, exit)
    }

    /** The shape of the object in local [obj], on the stack: as [shapeCheckWith] says. */
    private fun shapeOf(obj: Int) {
        mv.visitVarInsn(ALOAD, obj)
        mv.visitFieldInsn(GETFIELD, PMAP, "shape", "Ldev/mooner/neonjs/runtime/Shape;")
        mv.visitInsn(DUP)
        val cmp = Label()
        mv.visitJumpInsn(IFNONNULL, cmp)
        mv.visitInsn(POP)
        mv.visitVarInsn(ALOAD, obj)
        mv.visitMethodInsn(INVOKESTATIC, "dev/mooner/neonjs/runtime/PropCache", "shapeOf", "(Ldev/mooner/neonjs/runtime/JSObject;)Ldev/mooner/neonjs/runtime/Shape;", false)
        mv.visitLabel(cmp)
    }

    // ------------------------------------------------------------------ instructions

    override fun inst(i: Inst) {
        val op = i.op
        if (i.virtual) return // allocated by the exits that need it
        if (i in elemsAsNumbers || i in resultsAsNumbers) return // read by the check after it
        if (op in JsIr.ELEM_OBJ..JsIr.TYPED_LENGTH || op == JsIr.DENSE_LEN || op == JsIr.ELEM_NUMS || op == JsIr.ELEM_ABSENT || op == JsIr.ELEM_PRESENT) return elements(i)
        if (op in JsIr.BIG_BITS..JsIr.BIG_NUMBER) return bigWords(i)
        when (op) {
            JsIr.PARAM -> {
                if (g.direct >= 0) {
                    if (i.a < g.direct) mv.visitVarInsn(ALOAD, params[i.a]) else pushUndefined()
                    if (i.a < g.direct && g.numbers shr i.a and 1 != 0) duals[i] = numberParams[i.a]
                    done(i, JT.ANY)
                    return
                }
                // f.args[a], undefined past its end (JitRt.arg, without a call: ART does not inline helpers here)
                val none = Label()
                val end = Label()
                frame()
                mv.visitFieldInsn(GETFIELD, FRAME, "args", CONSTS_D)
                mv.visitInsn(DUP)
                mv.visitInsn(ARRAYLENGTH)
                iconst(i.a)
                mv.visitJumpInsn(IF_ICMPLE, none)
                iconst(i.a)
                mv.visitInsn(AALOAD)
                mv.visitJumpInsn(GOTO, end)
                mv.visitLabel(none)
                mv.visitInsn(POP)
                pushUndefined()
                mv.visitLabel(end)
                done(i, JT.ANY)
                return
            }
            JsIr.CHECK_FUNCTION -> {
                storePc(i)
                load(i.inputs[0], JT.ANY)
                iconst(i.a)
                rt("checkFunction", "(${OBJ}I)V")
                return
            }
            JsIr.CHECK_INTRINSIC -> {
                val l = Label()
                load(i.inputs[0], JT.ANY)
                mv.visitInsn(DUP)
                mv.visitTypeInsn(INSTANCEOF, NATIVE)
                val ok = Label()
                mv.visitJumpInsn(IFNE, ok)
                mv.visitInsn(POP)
                mv.visitJumpInsn(GOTO, l)
                mv.visitLabel(ok)
                mv.visitTypeInsn(CHECKCAST, NATIVE)
                mv.visitFieldInsn(GETFIELD, NATIVE, "intrinsic", "I")
                iconst(i.a)
                mv.visitJumpInsn(IF_ICMPNE, l)
                exits.add(specExit(l, i))
                return
            }
            JsIr.PREDICATE -> {
                predicate(i)
                return
            }
            JsIr.TYPEOF_IS -> {
                typeofIs(i)
                return
            }
            JsIr.ELEM_IN -> return elemIn(i)
            JsIr.ELEM_NEXT -> return nextElement(i)
            JsIr.MATH -> return math(i)
            JsIr.NEW_THIS -> {
                // (a class's field initializers run code: the position first)
                storePc(i)
                for (v in i.inputs) load(v, JT.ANY)
                if (i.inputs.size == 1) rt("newThis", "($OBJ)$OBJ") else rt("newThisFor", "($OBJ$OBJ)$OBJ")
                done(i, JT.ANY)
                return
            }
            JsIr.CHECK_SHAPE, JsIr.CHECK_CHAIN, JsIr.CHECK_ABSENT -> return checkShapes(i)
            JsIr.OBJECT_PROTO -> {
                val l = Label()
                val proto = temp()
                mv.visitVarInsn(ALOAD, L_FRAME)
                mv.visitFieldInsn(GETFIELD, FRAME, "realm", REALM_D)
                mv.visitFieldInsn(GETFIELD, "dev/mooner/neonjs/runtime/Realm", "objectPrototype", "L$JSOBJECT;")
                mv.visitInsn(DUP)
                mv.visitVarInsn(ASTORE, proto)
                mv.visitFieldInsn(GETFIELD, JSOBJECT, "childShapes", OBJ)
                mv.visitVarInsn(ALOAD, dataLocal)
                iconst(i.a)
                mv.visitInsn(AALOAD)
                mv.visitJumpInsn(IF_ACMPNE, l)
                mv.visitVarInsn(ALOAD, proto)
                done(i, JT.ANY)
                exits.add(specExit(l, i))
                return
            }
            JsIr.INSTANCE_OF -> return instanceOf(i)
            JsIr.ONE_OF -> return oneOf(i)
            JsIr.ARRAY_END, JsIr.NEXT_INDEX, JsIr.APPENDABLE -> return arrayStep(i)
            JsIr.ARRAY_PROTO -> return arrayProto(i)
            JsIr.CHECK_BOUND, JsIr.BOUND_PART -> return bound(i)
            JsIr.CHECK_CLASS -> return checkClass(i)
            JsIr.CTOR_PROTO, JsIr.CHECK_PLAN, JsIr.NEW_INSTANCE, JsIr.DATA -> return newInstance(i)
            JsIr.CLOSURE_HOME -> {
                load(i.inputs[0], JT.ANY)
                rt("closureHome", "($OBJ)$OBJ")
                done(i, JT.ANY)
                return
            }
            JsIr.CHECK_WAY -> return checkWay(i)
            JsIr.CHECK_IS -> return checkIs(i)
            JsIr.PRIVATE_METHOD -> {
                load(i.inputs[0], JT.ANY)
                rt("privateMethod", "($OBJ)$OBJ")
                done(i, JT.ANY)
                return
            }
            JsIr.ENV_LOAD -> return envLoad(i)
            JsIr.FRAME_ENV, JsIr.STAND_IN, JsIr.NEW_ENV, JsIr.COPY_ENV, JsIr.ENV_PARENT, Op.STORE_ENV, Op.LOAD_ENV_TDZ, Op.CHECK_ENV_TDZ, Op.LOAD_IMPORT,
            Op.MAKE_CLOSURE, Op.MAKE_METHOD, Op.MAKE_CLASS -> if (environment(i)) return
            JsIr.ACCESSOR -> {
                load(i.inputs[0], JT.ANY)
                mv.visitTypeInsn(CHECKCAST, ACCESSOR)
                mv.visitFieldInsn(GETFIELD, ACCESSOR, if (i.a == 0) "getter" else "setter", OBJ)
                return done(i, JT.ANY)
            }
            JsIr.CHECK_UNINIT -> {
                storePc(i)
                load(i.inputs[0], JT.ANY)
                rt("checkUninit", "($OBJ)V")
                return
            }
            JsIr.DERIVED_RESULT -> {
                storePc(i)
                load(i.inputs[0], JT.ANY)
                rt("derivedResult", "($OBJ)$OBJ")
                done(i, JT.ANY)
                return
            }
            JsIr.CONSTRUCT_RESULT -> {
                val end = Label()
                load(i.inputs[0], JT.ANY)
                mv.visitInsn(DUP)
                mv.visitTypeInsn(INSTANCEOF, "dev/mooner/neonjs/runtime/JSObject")
                mv.visitJumpInsn(IFNE, end)
                mv.visitInsn(POP)
                load(i.inputs[1], JT.ANY)
                mv.visitLabel(end)
                done(i, JT.ANY)
                return
            }
            Ir.IS_CLOSURE -> return isClosure(i)
            Ir.CHECK_CLOSURE -> {
                // a closure of the code block inlined, in the frame's realm (as Gen.emitInlineCall's guard)
                val fn = i.inputs[0]
                val l = Label()
                load(fn, JT.ANY)
                mv.visitTypeInsn(INSTANCEOF, CLOSURE)
                mv.visitJumpInsn(IFEQ, l)
                load(fn, JT.ANY)
                mv.visitTypeInsn(CHECKCAST, CLOSURE)
                mv.visitFieldInsn(GETFIELD, CLOSURE, "code", CODEBLOCK_D)
                mv.visitVarInsn(ALOAD, dataLocal)
                iconst(i.a)
                mv.visitInsn(AALOAD)
                mv.visitJumpInsn(IF_ACMPNE, l)
                load(fn, JT.ANY)
                mv.visitTypeInsn(CHECKCAST, CLOSURE)
                mv.visitFieldInsn(GETFIELD, CLOSURE, "realm", REALM_D)
                frame()
                mv.visitFieldInsn(GETFIELD, FRAME, "realm", REALM_D)
                mv.visitJumpInsn(IF_ACMPNE, l)
                exits.add(specExit(l, i))
                return
            }
            Ir.INLINE_ENTER -> return inlineIn(i)
            Ir.INLINE_EXIT -> return inlineOut(i)
            JsIr.ITER_FUNCTION, JsIr.ITER_OBJECT -> {
                load(i.inputs[0], JT.ANY)
                rt(if (i.op == JsIr.ITER_FUNCTION) "iterFunction" else "iterObject", "($OBJ)$OBJ")
                return done(i, JT.ANY)
            }
            JsIr.CLOSURE_ENV -> {
                load(i.inputs[0], JT.ANY)
                mv.visitTypeInsn(CHECKCAST, CLOSURE)
                mv.visitFieldInsn(GETFIELD, CLOSURE, "env", "Ldev/mooner/neonjs/runtime/Env;")
                done(i, JT.ANY)
                return
            }
            JsIr.INLINE_THIS -> {
                load(i.inputs[0], JT.ANY)
                mv.visitTypeInsn(CHECKCAST, CLOSURE)
                load(i.inputs[1], JT.ANY)
                rt("inlineThis", "($CLOSURE_D$OBJ)$OBJ")
                done(i, JT.ANY)
                return
            }
            JsIr.CHECK_NUMBER, JsIr.CHECK_INT32 -> {
                val v = i.inputs[0]
                if (v in elemsAsNumbers) return elemNumber(v as Inst, i)
                if (v in resultsAsNumbers) return directNumber(v as Inst, i)
                if (v in slotsAsNumbers) return slotNumber(v as Inst, i)
                val l = Label()
                val vk = kindOf(v)
                if (JT.isNum(vk)) {
                    // a number already (a read replaced by the value it reads): only an int32 check is left, if any
                    // (IrBuilder.foldChecks takes the state of the others)
                    if (op == JsIr.CHECK_NUMBER || vk == JT.INT) {
                        load(v, if (op == JsIr.CHECK_NUMBER) JT.NUM else JT.INT)
                        done(i, if (op == JsIr.CHECK_NUMBER) JT.NUM else JT.INT)
                        return
                    }
                    val t = tempD()
                    load(v, JT.NUM)
                    mv.visitVarInsn(DSTORE, t)
                    mv.visitVarInsn(DLOAD, t)
                    rt("isInt32", "(D)Z")
                    mv.visitJumpInsn(IFEQ, l)
                    mv.visitVarInsn(DLOAD, t)
                    mv.visitInsn(D2I)
                    done(i, JT.INT)
                    exits.add(if (v is Inst && v.op == JsIr.ELEM_LOAD && v.pc == i.pc && ElemForm.isArray(v.a)) elemExit(l, i) else specExit(l, i))
                    return
                }
                loadNumber(v, l)
                if (op == JsIr.CHECK_INT32) {
                    val t = tempD()
                    mv.visitVarInsn(DSTORE, t)
                    mv.visitVarInsn(DLOAD, t)
                    rt("isInt32", "(D)Z")
                    mv.visitJumpInsn(IFEQ, l)
                    mv.visitVarInsn(DLOAD, t)
                    mv.visitInsn(D2I)
                    done(i, JT.INT)
                } else done(i, JT.NUM)
                exits.add(specExit(l, i))
                return
            }
            JsIr.ADD_SLOT, JsIr.ADD_SLOTS -> {
                addSlot(i)
                return
            }
            JsIr.LOAD_SLOT, JsIr.STORE_SLOT -> return slot(i)
            JsIr.SLOT_CELL -> return slotCell(i)
            JsIr.NUMBER_STRING -> {
                load(i.inputs[0], JT.NUM)
                iconst(i.a)
                mv.visitMethodInsn(INVOKESTATIC, "dev/mooner/neonjs/runtime/NumberConv", "toStringRadix", "(DI)Ljava/lang/String;", false)
                return done(i, JT.ANY)
            }
            JsIr.DIRECT -> return direct(i)
            JsIr.REGEXP_PROTO -> {
                val l = Label()
                frame()
                mv.visitFieldInsn(GETFIELD, FRAME, "realm", REALM_D)
                mv.visitFieldInsn(GETFIELD, "dev/mooner/neonjs/runtime/Realm", "regExpLiteralProto", "L$JSOBJECT;")
                mv.visitInsn(DUP)
                done(i, JT.ANY)
                mv.visitJumpInsn(IFNULL, l)
                exits.add(specExit(l, i))
                return
            }
            JsIr.CELL_LOAD, JsIr.CELL_STORE -> {
                load(i.inputs[0], JT.ANY)
                mv.visitTypeInsn(CHECKCAST, NUMBER_CELL)
                if (i.op == JsIr.CELL_LOAD) {
                    mv.visitFieldInsn(GETFIELD, NUMBER_CELL, "value", "D")
                    return done(i, JT.NUM)
                }
                load(i.inputs[1], JT.NUM)
                return mv.visitFieldInsn(PUTFIELD, NUMBER_CELL, "value", "D")
            }
            JsIr.GLOBAL_BINDING, JsIr.LOAD_GLOBAL_LEX, JsIr.STORE_GLOBAL_LEX, JsIr.GLOBAL_OBJECT, JsIr.CHECK_EPOCH -> return global(i)
            Ir.CATCH_VALUE -> {
                // a catch entry: the JVM's exception on the stack becomes the JS value caught (and inlined calls end).
                // Kept in a local first: a throw of this code that the handler covers jumps in after that (throwOrJump)
                mv.visitVarInsn(ASTORE, caughtLocal())
                mv.visitLabel(landing(i.block!!))
                mv.visitVarInsn(ALOAD, caughtLocal())
                frame()
                val inside = i.block!!.site.shown()
                if (inside == null) rt("catchValue", "(Ljava/lang/Throwable;$FRAME_D)$OBJ") else {
                    iconst(inside.place(g.code as CodeBlock).id)
                    rt("catchValueIn", "(Ljava/lang/Throwable;${FRAME_D}I)$OBJ")
                }
                done(i, JT.ANY)
                return
            }
            Ir.SET_HOME -> {
                val k = homeKind[i.a]!!
                load(i.inputs[0], k)
                mv.visitVarInsn(when (k) { JT.NUM -> DSTORE; JT.INT, JT.BOOL -> ISTORE; else -> ASTORE }, homeLocal[i.a]!!)
                return
            }
            Ir.LOAD_HOME -> {
                val k = homeKind[i.a] ?: JT.ANY
                val l = homeLocal[i.a]
                if (l == null) pushUndefined() // never set: the register keeps its initial value
                else mv.visitVarInsn(when (k) { JT.NUM -> DLOAD; JT.INT, JT.BOOL -> ILOAD; else -> ALOAD }, l)
                done(i, if (l == null) JT.ANY else k)
                return
            }
            Op.ITER_STEP -> {
                iterStep(i)
                return
            }
            JsIr.HOSTED_ENTER -> {
                val l = Label()
                for (v in i.inputs) load(v, JT.ANY)
                mv.visitVarInsn(ALOAD, dataLocal)
                iconst(i.a)
                mv.visitInsn(AALOAD)
                frame()
                rt("hosted", "($OBJ$OBJ$OBJ$OBJ$FRAME_D)$CLOSURE_D")
                done(i, JT.ANY)
                load(i, JT.ANY)
                mv.visitJumpInsn(IFNULL, l)
                exits.add(specExit(l, i))
                return
            }
            Op.HOSTED_ELEM -> {
                for (v in i.inputs) load(v, JT.ANY)
                rt("hostedElem", "($OBJ$OBJ)$OBJ")
                done(i, JT.ANY)
                return
            }
            Op.ARRAY_PUSH -> if (curSite?.hosted == true) {
                hostedPush(i)
                return
            }
            in JsIr.ARRAY_LITERAL..JsIr.ARRAY_REST, JsIr.ARRAY_OF -> return arrayPattern(i)
            in JsIr.ARGS_ARRAY..JsIr.CHECK_ARGS -> return argsOp(i)
            JsIr.LOAD_SLOTS, JsIr.STORE_SLOTS -> return slotCases(i)
            Op.ITER_STEP_U -> {
                storePc(i)
                load(i.inputs[0], JT.ANY)
                rt("iterStepU", "($OBJ)$OBJ")
                done(i, JT.ANY)
                return
            }
            Op.FOR_IN_NEXT -> {
                storePc(i)
                load(i.inputs[0], JT.ANY)
                rt("forInNext", "($OBJ)$OBJ")
                done(i, JT.ANY)
                return
            }
            Op.ITER_REST -> {
                storePc(i)
                load(i.inputs[0], JT.ANY)
                frame()
                rt("iterRest", "($OBJ$FRAME_D)$OBJ")
                done(i, JT.ANY)
                return
            }
            Op.ITER_CLOSE, Op.ITER_CLOSE_THROW -> {
                storePc(i)
                load(i.inputs[0], JT.ANY)
                if (i.inputs.size == 2) {
                    load(i.inputs[1], JT.INT)
                    frame()
                    rt("iterCloseThrowAt", "(${OBJ}I$FRAME_D)V")
                } else rt(if (op == Op.ITER_CLOSE) "iterClose" else "iterCloseThrow", "($OBJ)V")
                return
            }
            Ir.STRESS_EXIT -> {
                val l = Label()
                mv.visitVarInsn(ALOAD, L_AGENT)
                rt("stressExit", "($AGENT_D)Z")
                mv.visitJumpInsn(IFNE, l)
                exits.add(Exit(l, i.state!!, counted = false))
                return
            }
            Op.ADD, Op.SUB, Op.MUL, Op.DIV, Op.MOD, Op.EXP, Op.BAND, Op.BOR, Op.BXOR, Op.SHL, Op.SAR, Op.SHR,
            Op.LT, Op.GT, Op.LE, Op.GE, Op.EQ, Op.NE, Op.SEQ, Op.SNE -> if (append(i) || binary(i)) return
            JsIr.CLOSE_STRING -> {
                load(i.inputs[0], JT.ANY)
                rt("closeString", "($OBJ)V")
                return
            }
            Op.NEG, Op.BNOT, Op.INC, Op.DEC, Op.TO_NUMERIC -> {
                if (i.kind == JT.INT && JsIr.intArith(op)) return intUnary(i)
                val t = kindOf(i.inputs[0])
                if (JT.isNum(t)) {
                    val result = (kinds.system as JsKinds).unaryResult(op, t)
                    when (op) {
                        Op.NEG -> { load(i.inputs[0], JT.NUM); mv.visitInsn(DNEG) } // -0 for 0
                        Op.BNOT -> if (result == JT.INT) {
                            load(i.inputs[0], t)
                            toInt32(t)
                            mv.visitInsn(ICONST_M1)
                            mv.visitInsn(IXOR)
                        } else {
                            load(i.inputs[0], JT.NUM)
                            rt("bnotD", "(D)D")
                        }
                        Op.INC -> { load(i.inputs[0], JT.NUM); mv.visitInsn(DCONST_1); mv.visitInsn(DADD) }
                        Op.DEC -> { load(i.inputs[0], JT.NUM); mv.visitInsn(DCONST_1); mv.visitInsn(DSUB) }
                        else -> load(i.inputs[0], t) // TO_NUMERIC of a number
                    }
                    done(i, result)
                    return
                }
            }
            Op.TO_NUMBER -> {
                val t = kindOf(i.inputs[0])
                if (t != JT.ANY) {
                    val result = kinds.result(i)
                    load(i.inputs[0], t)
                    if (t == JT.BOOL && result == JT.NUM) mv.visitInsn(I2D)
                    done(i, result)
                } else {
                    storePc(i)
                    load(i.inputs[0], JT.ANY)
                    rt("toNumberD", "($OBJ)D")
                    done(i, JT.NUM)
                }
                return
            }
            Op.TO_PART -> if (JT.isNum(kindOf(i.inputs[0]))) {
                load(i.inputs[0], i.kind)
                return done(i, i.kind)
            }
            Op.CONCAT -> {
                // (one part that is a number goes unboxed: Concat)
                val n = i.inputs.size
                val num = if (n > 4) -1 else i.inputs.indexOfFirst { JT.isNum(kindOf(it)) }
                storePc(i)
                for (k in 0 until n) load(i.inputs[k], if (k == num) JT.NUM else JT.ANY)
                concat(n, num)
                return done(i, JT.ANY)
            }
            Op.NOT -> {
                val t = kindOf(i.inputs[0])
                load(i.inputs[0], t)
                truth(t, normalized = true)
                mv.visitInsn(ICONST_1)
                mv.visitInsn(IXOR)
                done(i, JT.BOOL)
                return
            }
            Op.GET_ELEM -> {
                val key = kindOf(i.inputs[1])
                if (i.inputs.size == 3) {
                    storePc(i)
                    for (x in i.inputs) load(x, JT.ANY)
                    frame()
                    rt("forInValue", "($OBJ$OBJ$OBJ$FRAME_D)$OBJ")
                    done(i, JT.ANY)
                    return
                }
                if (key == JT.INT) {
                    // an array's dense element in place (JSArray.getIndexFast), the helper otherwise
                    storePc(i)
                    val o = temp()
                    val k = temp()
                    load(i.inputs[0], JT.ANY)
                    mv.visitVarInsn(ASTORE, o)
                    load(i.inputs[1], JT.INT)
                    mv.visitVarInsn(ISTORE, k)
                    val slow = Label()
                    val hole = Label()
                    val end = Label()
                    val a = denseIndex(o, k, slow)
                    ifUnboxed(a, slow)
                    mv.visitVarInsn(ALOAD, a)
                    mv.visitFieldInsn(GETFIELD, ARRAY, "elems", CONSTS_D)
                    mv.visitVarInsn(ILOAD, k)
                    mv.visitInsn(AALOAD)
                    mv.visitInsn(DUP)
                    mv.visitFieldInsn(GETSTATIC, HOLE, "INSTANCE", "L$HOLE;")
                    mv.visitJumpInsn(IF_ACMPEQ, hole)
                    mv.visitJumpInsn(GOTO, end)
                    mv.visitLabel(hole)
                    mv.visitInsn(POP)
                    mv.visitLabel(slow)
                    mv.visitVarInsn(ALOAD, o)
                    mv.visitVarInsn(ILOAD, k)
                    frame()
                    rt("getElemI", "(${OBJ}I$FRAME_D)$OBJ")
                    mv.visitLabel(end)
                    done(i, JT.ANY)
                    return
                }
                if (JT.isNum(key)) {
                    storePc(i)
                    load(i.inputs[0], JT.ANY)
                    load(i.inputs[1], key)
                    frame()
                    rt("getElemD", "(${OBJ}D$FRAME_D)$OBJ")
                    done(i, JT.ANY)
                    return
                }
            }
            JsIr.LENGTH -> {
                if (JsIr.isString(i.inputs[0])) {
                    load(i.inputs[0], JT.ANY)
                    mv.visitTypeInsn(CHECKCAST, "java/lang/String")
                    mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "length", "()I", false)
                    if (!ints) mv.visitInsn(I2D)
                    done(i, if (ints) JT.INT else JT.NUM)
                    return
                }
                val l = Label()
                val not = Label()
                val big = Label()
                val end = Label()
                val o = temp()
                load(i.inputs[0], JT.ANY)
                mv.visitVarInsn(ASTORE, o)
                mv.visitVarInsn(ALOAD, o)
                mv.visitTypeInsn(INSTANCEOF, ARRAY)
                mv.visitJumpInsn(IFEQ, not)
                mv.visitVarInsn(ALOAD, o)
                mv.visitTypeInsn(CHECKCAST, ARRAY)
                mv.visitFieldInsn(GETFIELD, ARRAY, "length", "J")
                mv.visitInsn(DUP2)
                mv.visitLdcInsn(Int.MAX_VALUE.toLong())
                mv.visitInsn(LCMP)
                mv.visitJumpInsn(IFGT, big)
                mv.visitInsn(L2I)
                mv.visitJumpInsn(GOTO, end)
                mv.visitLabel(big)
                mv.visitInsn(POP2)
                mv.visitJumpInsn(GOTO, l)
                mv.visitLabel(not)
                // a JS string (a CharSequence): its UTF-16 length (the class first: an interface is searched for on ART)
                val other = Label()
                mv.visitVarInsn(ALOAD, o)
                mv.visitTypeInsn(INSTANCEOF, "java/lang/String")
                mv.visitJumpInsn(IFEQ, other)
                mv.visitVarInsn(ALOAD, o)
                mv.visitTypeInsn(CHECKCAST, "java/lang/String")
                mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "length", "()I", false)
                mv.visitJumpInsn(GOTO, end)
                mv.visitLabel(other)
                mv.visitVarInsn(ALOAD, o)
                mv.visitTypeInsn(INSTANCEOF, "java/lang/CharSequence")
                mv.visitJumpInsn(IFEQ, l)
                mv.visitVarInsn(ALOAD, o)
                mv.visitTypeInsn(CHECKCAST, "java/lang/CharSequence")
                mv.visitMethodInsn(INVOKEINTERFACE, "java/lang/CharSequence", "length", "()I", true)
                mv.visitLabel(end)
                if (ints) done(i, JT.INT) else {
                    mv.visitInsn(I2D)
                    done(i, JT.NUM)
                }
                exits.add(specExit(l, i))
                return
            }
            Op.PUT_ELEM -> {
                val key = kindOf(i.inputs[1])
                val value = kindOf(i.inputs[2])
                val stored = kinds.result(i)
                if (JT.isNum(stored)) return putNumber(i, key, value, stored)
                if (key == JT.INT && value != JT.NUM) {
                    // an array's dense element written in place (JSArray.trySetIndexFast's first case), the helper
                    // otherwise
                    storePc(i)
                    val o = temp()
                    val k = temp()
                    load(i.inputs[0], JT.ANY)
                    mv.visitVarInsn(ASTORE, o)
                    load(i.inputs[1], JT.INT)
                    mv.visitVarInsn(ISTORE, k)
                    val slow = Label()
                    val end = Label()
                    val a = denseIndex(o, k, slow)
                    ifUnboxed(a, slow)
                    mv.visitVarInsn(ALOAD, a)
                    mv.visitFieldInsn(GETFIELD, ARRAY, "elems", CONSTS_D)
                    mv.visitVarInsn(ILOAD, k)
                    mv.visitInsn(AALOAD)
                    mv.visitFieldInsn(GETSTATIC, HOLE, "INSTANCE", "L$HOLE;")
                    mv.visitJumpInsn(IF_ACMPEQ, slow)
                    mv.visitVarInsn(ALOAD, a)
                    mv.visitFieldInsn(GETFIELD, ARRAY, "elems", CONSTS_D)
                    mv.visitVarInsn(ILOAD, k)
                    load(i.inputs[2], JT.ANY)
                    mv.visitInsn(AASTORE)
                    load(i.inputs[2], JT.ANY)
                    mv.visitJumpInsn(GOTO, end)
                    mv.visitLabel(slow)
                    mv.visitVarInsn(ALOAD, o)
                    mv.visitVarInsn(ILOAD, k)
                    load(i.inputs[2], JT.ANY)
                    frame()
                    rt("putElemIA", "(${OBJ}I$OBJ$FRAME_D)$OBJ")
                    mv.visitLabel(end)
                    done(i, JT.ANY)
                    return
                }
                if (JT.isNum(key)) {
                    storePc(i)
                    val vNum = key == JT.NUM && value == JT.NUM
                    load(i.inputs[0], JT.ANY)
                    load(i.inputs[1], key)
                    load(i.inputs[2], if (vNum) JT.NUM else JT.ANY)
                    frame()
                    when {
                        key == JT.INT -> rt("putElemIA", "(${OBJ}I$OBJ$FRAME_D)$OBJ")
                        vNum -> rt("putElemDD", "(${OBJ}DD$FRAME_D)$OBJ")
                        else -> rt("putElemDA", "(${OBJ}D$OBJ$FRAME_D)$OBJ")
                    }
                    done(i, JT.ANY)
                    return
                }
            }
            JsIr.CHECK_TDZ -> {
                storePc(i)
                load(i.inputs[0], JT.ANY)
                iconst(i.a)
                consts()
                rt("tdz", "(${OBJ}I$CONSTS_D)$OBJ")
                if (i.hasResult) done(i, JT.ANY) else mv.visitInsn(POP)
                return
            }
            Op.TO_KEY_FOR_BASE -> {
                storePc(i)
                val key = kinds.result(i)
                load(i.inputs[0], JT.ANY)
                load(i.inputs[1], key)
                when (key) {
                    JT.INT -> rt("keyForBaseI", "(${OBJ}I)I")
                    JT.NUM -> rt("keyForBaseD", "(${OBJ}D)D")
                    else -> rt("keyForBase", "($OBJ$OBJ)$OBJ")
                }
                done(i, key)
                return
            }
            Op.SET_FUNCTION_NAME -> {
                storePc(i)
                load(i.inputs[0], JT.ANY)
                load(i.inputs[1], JT.ANY)
                iconst(i.a)
                consts()
                rt("setFunctionName", "($OBJ${OBJ}I$CONSTS_D)V")
                return
            }
            Op.INIT_THIS_REG -> {
                storePc(i)
                load(i.inputs[0], JT.ANY)
                load(i.inputs[1], JT.ANY)
                frame()
                rt("initThisReg", "($OBJ$OBJ$FRAME_D)$OBJ")
                done(i, JT.ANY)
                return
            }
            in JsIr.CHECK_STRING..JsIr.BUILTIN, JsIr.CHAR_CODE -> return inPlace(i)
            JsIr.AWAIT_VALUE -> {
                storePc(i)
                load(i.inputs[0], JT.ANY)
                iconst(i.a)
                frame()
                rt("awaitValue", "(${OBJ}I$FRAME_D)$OBJ")
                done(i, JT.ANY)
                return
            }
            Op.ITER_NEXT_CALL -> {
                storePc(i)
                load(i.inputs[0], JT.ANY)
                rt("iterNextCall", "($OBJ)$OBJ")
                done(i, JT.ANY)
                return
            }
            Op.ITER_RESULT_STEP -> {
                storePc(i)
                load(i.inputs[0], JT.ANY)
                load(i.inputs[1], JT.ANY)
                rt("iterResultStep", "($OBJ$OBJ)$OBJ")
                done(i, JT.ANY)
                return
            }
            Op.ASYNC_ITER_CLOSE -> {
                storePc(i)
                load(i.inputs[0], JT.ANY)
                iconst(i.b)
                rt("asyncIterClose", "(${OBJ}I)$OBJ")
                done(i, JT.ANY)
                return
            }
            Op.YSTAR, Op.YSTAR_ASYNC_CALL, Op.YSTAR_ASYNC_RESULT -> {
                storePc(i)
                iconst(op)
                for (v in i.inputs) load(v, JT.ANY)
                rt("ystar", "(I$OBJ$OBJ$OBJ)$OBJ")
                done(i, JT.ANY)
                return
            }
            JsIr.YSTAR_DONE -> {
                load(i.inputs[0], JT.ANY)
                rt("ystarDone", "($OBJ)Z")
                done(i, JT.BOOL)
                return
            }
            JsIr.YSTAR_VALUE -> {
                load(i.inputs[0], JT.ANY)
                rt("ystarValue", "($OBJ)$OBJ")
                done(i, JT.ANY)
                return
            }
            JsIr.YSTAR_MODE -> {
                load(i.inputs[0], JT.ANY)
                load(i.inputs[1], JT.ANY)
                iconst(i.a)
                rt("ystarMode", "($OBJ${OBJ}I)$OBJ")
                done(i, JT.ANY)
                return
            }
            JsIr.DISPOSE_MORE -> {
                storePc(i)
                load(i.inputs[0], JT.ANY)
                rt("disposeStep", "($OBJ)Z")
                done(i, JT.BOOL)
                return
            }
            JsIr.DISPOSE_AWAIT_VALUE -> {
                load(i.inputs[0], JT.ANY)
                load(i.inputs[1], JT.BOOL)
                rt("disposeAwaitValue", "(${OBJ}Z)$OBJ")
                done(i, JT.ANY)
                return
            }
            JsIr.AWAIT_RESUMED -> {
                storePc(i)
                frame()
                load(i.inputs[0], JT.ANY)
                rt("awaitResumed", "($FRAME_D$OBJ)V")
                return
            }
            Op.RESUME_DISPATCH -> {
                storePc(i)
                frame()
                load(i.inputs[0], JT.ANY)
                rt("resumeDispatch", "($FRAME_D$OBJ)Z")
                done(i, JT.BOOL)
                return
            }
            JsIr.HOST_METHOD, JsIr.HOST_CALL, JsIr.HOST_GET -> {
                hostInst(i)
                return
            }
            JsIr.PART -> {
                load(i.inputs[0], JT.ANY)
                mv.visitTypeInsn(CHECKCAST, CONSTS_D)
                iconst(i.a)
                mv.visitInsn(AALOAD)
                done(i, JT.ANY)
                return
            }
        }
        // the baseline's code for the instruction, with Object operands
        storePc(i)
        if (op == JsIr.CALL_LIST) return callList(i)
        if (op == Op.CALL && i.a <= DirectCalls.MAX_ARGS && DirectCalls.ENABLED && !g.baselineCode) return directCall(i)
        if (op == Op.TAIL_CALL && i.a <= DirectCalls.MAX_ARGS && frames != null && curSite == null) {
            // the callee's code called in this call's place (after the method's other code: [end])
            val made = Label()
            load(i.inputs[0], JT.ANY)
            frame()
            mv.visitVarInsn(ALOAD, frames!!.caller)
            rt("tailTarget", "($OBJ$FRAME_D$FRAME_D)L$SUPER;")
            mv.visitInsn(DUP)
            mv.visitVarInsn(ASTORE, tailTarget)
            mv.visitJumpInsn(IFNONNULL, made)
            tails.add(made to i)
        }
        for (v in i.inputs) load(v, JT.ANY)
        if (!emitHelper(op, if (op == Op.CALL) calledFrom(i) else i.pc, i.a, i.b, i.c)) throw JitBailout("no code for ${JsIr.name(op)}")
        if (i.hasResult) done(i, JT.ANY)
    }

    /** The position CALL [i] leaves its body at: past a tail call, which takes the body's place (Rt.replaced). */
    private fun calledFrom(i: Inst) = if (i.b and JsIr.CALL_TAIL != 0) i.pc + 2 else i.pc

    // ------------------------------------------------------------------ direct calls

    /** In a method with a direct entry: the locals of its parameters, and what makes the call's frame (no [Graph.body]). */
    private val params = IntArray(maxOf(g.direct, 0))
    /** The locals of the doubles of the parameters that are numbers (Graph.numbers). */
    private val numberParams = IntArray(maxOf(g.direct, 0))
    /** How calls pass numbers, and the calls whose results are held as such (made by T2Code.numberN). */
    private val forms = DirectCalls.Forms(g)
    private val numberCalls: List<Inst> = if (!DirectCalls.ENABLED || g.baselineCode) emptyList()
        else forms.duals().filter { it.op == Op.CALL }

    override fun itself(i: Inst): Value? {
        if (i.op != JsIr.CHECK_CLASS && i.op != JsIr.APPENDABLE && i.op != JsIr.ELEM_OBJ) return null
        // (one of those held as numbers beside their locals has no object there)
        return i.inputs[0].takeIf { it !is Inst || it.op != Op.CALL && (it.op != JsIr.PARAM || g.direct < 0 || it.a >= g.direct || g.numbers shr it.a and 1 == 0) }
    }

    override fun loadDual(v: Value, d: Int, want: Byte) {
        mv.visitVarInsn(DLOAD, d)
        mv.visitVarInsn(ALOAD, local[v]!!)
        rt("either", "(D$OBJ)$OBJ")
        convert(JT.ANY, want)
    }
    private var frames: DirectCalls.Activation? = null
    private val epilogue = Label()
    private val guarded = Label()

    /** CALL with a JS function's arguments as JVM parameters: JitRt.directTarget(fn, f).directN(f, fn, this, args...). */
    private fun directCall(i: Inst) {
        frame()
        iconst(curSite.shownPc(calledFrom(i)))
        mv.visitFieldInsn(PUTFIELD, FRAME, if (curSite.shown() != null) "inlinePc" else "pc", "I")
        load(i.inputs[0], JT.ANY)
        frame()
        rt("directTarget", "($OBJ$FRAME_D)L$SUPER;")
        frame()
        val form = forms.of(i)
        val dual = duals[i]
        val num = dual != null || form.result == true
        load(i.inputs[0], JT.ANY)
        load(i.inputs[1], JT.ANY)
        arguments(i, form.numbers)
        mv.visitMethodInsn(INVOKEVIRTUAL, SUPER, directName(i.a, num), directDesc(i.a, form.numbers, num), false)
        if (dual != null) with(DirectCalls) { takeResult(dual, local[i]!!) { mv.visitVarInsn(ALOAD, L_AGENT) } }
        else if (num) {
            // (a number used as any value)
            val d = tempD()
            val o = temp()
            with(DirectCalls) { takeResult(d, o) { mv.visitVarInsn(ALOAD, L_AGENT) } }
            if (local[i] == null) return
            mv.visitVarInsn(DLOAD, d)
            mv.visitVarInsn(ALOAD, o)
            rt("either", "(D$OBJ)$OBJ")
            done(i, JT.ANY)
        } else if (i.hasResult) done(i, JT.ANY)
    }

    /** CALL_LIST: JitRt.callList, with the position where [directCall] has it. */
    private fun callList(i: Inst) {
        frame()
        iconst(curSite.shownPc(calledFrom(i)))
        mv.visitFieldInsn(PUTFIELD, FRAME, if (curSite.shown() != null) "inlinePc" else "pc", "I")
        load(i.inputs[0], JT.ANY)
        load(i.inputs[1], JT.ANY)
        iconst(if (i.b and JsIr.CALL_THROUGH != 0) -1 else i.a)
        for (k in 0 until 2) if (k < i.a) load(i.inputs[2 + k], JT.ANY) else mv.visitInsn(ACONST_NULL)
        load(i.inputs.last(), JT.ANY)
        frame()
        rt("callList", "($OBJ${OBJ}I$OBJ$OBJ$OBJ$FRAME_D)$OBJ")
        done(i, JT.ANY)
    }

    /** Pushes [v] as a double; where it is no number, goes to [none]. */
    private fun loadNumber(v: Value, none: Label) {
        val dual = duals[v]
        if (dual != null) {
            mv.visitVarInsn(ALOAD, local[v]!!)
            mv.visitJumpInsn(IFNONNULL, none)
            mv.visitVarInsn(DLOAD, dual)
            return
        }
        load(v, JT.ANY)
        mv.visitTypeInsn(INSTANCEOF, "java/lang/Double")
        mv.visitJumpInsn(IFEQ, none)
        load(v, JT.ANY)
        unboxNum()
    }

    /** Pushes call [i]'s arguments, those of [numbers] as doubles and then what is none of them (T2Code: `odd`). */
    private fun arguments(i: Inst, numbers: Int) {
        // what each may be instead of a number: a local, or -1
        val odd = IntArray(DirectCalls.MAX_NUMBERS) { -1 }
        var held = true
        for (k in 0 until i.a) {
            val v = i.inputs[2 + k]
            if (k >= odd.size || numbers shr k and 1 == 0) {
                load(v, JT.ANY)
                continue
            }
            val dual = duals[v]
            if (JT.isNum(kindOf(v))) load(v, JT.NUM)
            else if (dual != null) {
                odd[k] = local[v]!!
                mv.visitVarInsn(DLOAD, dual)
            } else {
                held = false
                odd[k] = temp()
                load(v, JT.ANY)
                mv.visitInsn(DUP)
                mv.visitVarInsn(ASTORE, odd[k])
                rt("numArg", "($OBJ)D")
            }
        }
        if (numbers == 0) return
        if (odd.all { it < 0 }) return mv.visitInsn(ACONST_NULL)
        val some = Label()
        val end = Label()
        if (held) {
            for (l in odd) if (l >= 0) {
                mv.visitVarInsn(ALOAD, l)
                mv.visitJumpInsn(IFNONNULL, some)
            }
            mv.visitInsn(ACONST_NULL)
            mv.visitJumpInsn(GOTO, end)
        }
        mv.visitLabel(some)
        for (l in odd) if (l >= 0) mv.visitVarInsn(ALOAD, l) else mv.visitInsn(ACONST_NULL)
        rt("oddArgs", "($OBJ$OBJ$OBJ)$OBJ")
        mv.visitLabel(end)
    }

    /** The start of a method with a direct entry: its parameters to locals of their own, then the call's frame made. */
    private fun directEntry() {
        for (i in numberCalls) if (i in local) duals[i] = tempD()
        val at = with(DirectCalls) { keepParams(g) }
        for (k in params.indices) {
            if (g.numbers shr k and 1 == 0) {
                params[k] = at[k]
                continue
            }
            // a parameter that is a number: what it is where it is none, else null
            numberParams[k] = at[k]
            params[k] = temp()
            mv.visitInsn(ACONST_NULL)
            mv.visitVarInsn(ASTORE, params[k])
        }
        if (g.numbers != 0) {
            val none = Label()
            mv.visitVarInsn(ALOAD, at.last())
            mv.visitJumpInsn(IFNULL, none)
            for (k in params.indices) if (g.numbers shr k and 1 != 0) {
                mv.visitVarInsn(ALOAD, at.last())
                iconst(k)
                rt("oddArg", "(${OBJ}I)$OBJ")
                mv.visitVarInsn(ASTORE, params[k])
            }
            mv.visitLabel(none)
        }
        if (g.body) return
        frames = DirectCalls.Activation(this, g.code as dev.mooner.neonjs.compiler.CodeBlock, params).also { it.enter(orRun = true) }
        if (g.tailCalls) tailTarget = temp()
        mv.visitLabel(guarded)
    }

    /** The tail calls made here (the label of each), and the local with the code each calls. */
    private val tails = ArrayList<Pair<Label, Inst>>()
    private var tailTarget = -1

    override fun returnResult() = if (frames == null) super.returnResult() else mv.visitJumpInsn(GOTO, epilogue)

    override fun returnTail() = returnValue()

    /** With a direct entry: where every return goes, and what an exception leaves through (after every handler of JS). */
    override fun end() {
        val a = frames ?: return
        val end = Label()
        mv.visitLabel(end)
        mv.visitLabel(epilogue)
        a.leave()
        mv.visitInsn(if (g.numResult) DRETURN else ARETURN)
        a.thrown(guarded, end)
        for ((l, i) in tails) {
            mv.visitLabel(l)
            a.tailCall {
                mv.visitVarInsn(ALOAD, tailTarget)
                mv.visitVarInsn(ALOAD, a.caller)
                val numbers = forms.of(i).numbers
                load(i.inputs[0], JT.ANY)
                load(i.inputs[1], JT.ANY)
                arguments(i, numbers)
                mv.visitMethodInsn(INVOKEVIRTUAL, SUPER, directName(i.a), directDesc(i.a, numbers), false)
            }
        }
    }

    /**
     * ITER_STEP (a for-of's step): the dense element of an array iterated by the original iterator read in place
     * (Iteration.stepInLoop's case: the record's array and index), anything else through the helper. The loop's back edge
     * checks the limits.
     */
    private fun iterStep(i: Inst) {
        storePc(i)
        val rec = temp()
        val arr = temp()
        val at = temp()
        val slow = Label()
        val hole = Label()
        val end = Label()
        load(i.inputs[0], JT.ANY)
        mv.visitTypeInsn(CHECKCAST, ITER_RECORD)
        mv.visitInsn(DUP)
        mv.visitVarInsn(ASTORE, rec)
        mv.visitFieldInsn(GETFIELD, ITER_RECORD, "array", "L$ARRAY;")
        mv.visitInsn(DUP)
        mv.visitVarInsn(ASTORE, arr)
        mv.visitJumpInsn(IFNULL, slow)
        mv.visitVarInsn(ALOAD, rec)
        mv.visitFieldInsn(GETFIELD, ITER_RECORD, "index", "I")
        mv.visitInsn(DUP)
        mv.visitVarInsn(ISTORE, at)
        mv.visitVarInsn(ALOAD, arr)
        mv.visitFieldInsn(GETFIELD, ARRAY, "denseLen", "I")
        mv.visitJumpInsn(IF_ICMPGE, slow)
        ifUnboxed(arr, slow)
        mv.visitVarInsn(ALOAD, arr)
        mv.visitFieldInsn(GETFIELD, ARRAY, "elems", CONSTS_D)
        mv.visitVarInsn(ILOAD, at)
        mv.visitInsn(AALOAD)
        mv.visitInsn(DUP)
        mv.visitFieldInsn(GETSTATIC, HOLE, "INSTANCE", "L$HOLE;")
        mv.visitJumpInsn(IF_ACMPEQ, hole)
        mv.visitVarInsn(ALOAD, rec)
        mv.visitVarInsn(ILOAD, at)
        mv.visitInsn(ICONST_1)
        mv.visitInsn(IADD)
        mv.visitFieldInsn(PUTFIELD, ITER_RECORD, "index", "I")
        mv.visitJumpInsn(GOTO, end)
        mv.visitLabel(hole)
        mv.visitInsn(POP)
        mv.visitLabel(slow)
        mv.visitVarInsn(ALOAD, rec)
        rt(if (i.c == 1) "iterStepEntry" else "iterStep", "($OBJ)$OBJ")
        mv.visitLabel(end)
        done(i, JT.ANY)
    }

    /** JsIr.NEXT_INDEX, ARRAY_END and APPENDABLE. */
    private fun arrayStep(i: Inst) {
        if (i.op == JsIr.NEXT_INDEX) {
            load(i.inputs[0], JT.INT)
            mv.visitInsn(ICONST_1)
            mv.visitInsn(IADD)
            return done(i, JT.INT)
        }
        val exit = Label()
        exits.add(specExit(exit, i))
        if (i.op == JsIr.APPENDABLE) {
            load(i.inputs[0], JT.ANY)
            mv.visitTypeInsn(CHECKCAST, ARRAY)
            mv.visitMethodInsn(INVOKEVIRTUAL, ARRAY, "appendable", "()Z", false)
            mv.visitJumpInsn(IFEQ, exit)
            if (local[i] == local[i.inputs[0]]) return
            load(i.inputs[0], JT.ANY)
            return done(i, JT.ANY)
        }
        load(i.inputs[1], JT.INT)
        mv.visitInsn(I2L)
        load(i.inputs[0], JT.ANY)
        mv.visitTypeInsn(CHECKCAST, ARRAY)
        mv.visitFieldInsn(GETFIELD, ARRAY, "length", "J")
        mv.visitInsn(LCMP)
        mv.visitJumpInsn(IFLT, exit)
    }

    /** Strings and builtins in place (JsIr.CHECK_STRING..BUILTIN, CHAR_CODE). */
    private fun inPlace(i: Inst) {
        when (i.op) {
            JsIr.CHECK_STRING -> {
                val exit = Label()
                load(i.inputs[0], JT.ANY)
                if (!JsIr.isString(i.inputs[0])) {
                    mv.visitTypeInsn(INSTANCEOF, "java/lang/CharSequence")
                    mv.visitJumpInsn(IFEQ, exit)
                    load(i.inputs[0], JT.ANY)
                    mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Object", "toString", "()Ljava/lang/String;", false)
                    exits.add(specExit(exit, i))
                }
                done(i, JT.ANY)
            }
            JsIr.STRING_SLOT -> {
                val exit = Label()
                val proto = temp()
                frame()
                mv.visitFieldInsn(GETFIELD, FRAME, "realm", REALM_D)
                mv.visitFieldInsn(GETFIELD, "dev/mooner/neonjs/runtime/Realm", if (i.c == 1) "numberPrototype" else "stringPrototype", "L$JSOBJECT;")
                mv.visitVarInsn(ASTORE, proto)
                shapeCheck(proto, i.a, exit)
                mv.visitVarInsn(ALOAD, proto)
                getSlot(i.b)
                slotValue(proto, i.b)
                done(i, JT.ANY)
                exits.add(specExit(exit, i))
            }
            JsIr.CHAR_CODE, JsIr.CHAR_AT -> character(i)
            else -> {
                val (name, ret) = when (i.a) {
                    MathIntrinsic.ARRAY_PUSH -> "arrayPush" to "D"
                    MathIntrinsic.MAP_GET -> "mapGet" to OBJ
                    MathIntrinsic.MAP_HAS -> "mapHas" to "Z"
                    MathIntrinsic.SET_HAS -> "setHas" to "Z"
                    MathIntrinsic.MAP_SET -> "mapSet" to OBJ
                    else -> "setAdd" to OBJ
                }
                storePc(i)
                val number = i.a == MathIntrinsic.ARRAY_PUSH && i.inputs[2] !is Const && JT.isNum(kindOf(i.inputs[2]))
                for ((k, v) in i.inputs.withIndex()) load(v, if (number && k == 2) JT.NUM else JT.ANY)
                frame()
                rt(name, if (number) "($OBJ${OBJ}D$FRAME_D)$ret" else "(" + OBJ.repeat(i.inputs.size) + "$FRAME_D)$ret")
                done(i, if (ret == "D") JT.NUM else if (ret == "Z") JT.BOOL else JT.ANY)
            }
        }
    }

    /** The number on the stack to the power [y]: Ops.pow (not Math.pow: 1 ** Infinity is NaN in JS), a square in place. */
    private fun power(y: Value) {
        if (y is Const && y.value == 2.0) {
            mv.visitInsn(DUP2)
            mv.visitInsn(DMUL)
        } else {
            load(y, JT.NUM)
            rt("powDD", "(DD)D")
        }
    }

    /** A function of Math on numbers. */
    private fun math(i: Inst) {
        if (i.a == MathIntrinsic.IMUL) {
            imul(i)
            return
        }
        if (i.a == MathIntrinsic.POW && i.inputs.all { JT.isNum(kindOf(it)) }) {
            load(i.inputs[0], JT.NUM)
            power(i.inputs[1])
            return done(i, JT.NUM)
        }
        // the arguments as numbers (ToNumber may run valueOf: the position first), then the builtin's Java method
        for (v in i.inputs) {
            val k = kindOf(v)
            if (JT.isNum(k)) load(v, JT.NUM)
            else {
                storePc(i)
                load(v, JT.ANY)
                rt("toNumberD", "($OBJ)D")
            }
        }
        when (i.a) {
            MathIntrinsic.POW -> rt("powDD", "(DD)D")
            MathIntrinsic.ATAN2 -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "atan2", "(DD)D", false)
            MathIntrinsic.MIN -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "min", "(DD)D", false)
            MathIntrinsic.MAX -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "max", "(DD)D", false)
            MathIntrinsic.ROUND, MathIntrinsic.TRUNC -> mv.visitMethodInsn(INVOKESTATIC, "dev/mooner/neonjs/builtins/MathExtra",
                if (i.a == MathIntrinsic.ROUND) "round" else "trunc", "(D)D", false)
            else -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", when (i.a) {
                MathIntrinsic.ABS -> "abs"
                MathIntrinsic.SQRT -> "sqrt"
                MathIntrinsic.SIN -> "sin"
                MathIntrinsic.COS -> "cos"
                MathIntrinsic.TAN -> "tan"
                MathIntrinsic.ATAN -> "atan"
                MathIntrinsic.EXP -> "exp"
                MathIntrinsic.LOG -> "log"
                MathIntrinsic.FLOOR -> "floor"
                MathIntrinsic.CEIL -> "ceil"
                else -> throw JitBailout("intrinsic ${i.a}")
            }, "(D)D", false)
        }
        done(i, JT.NUM)
    }

    /** An inlined body begins: what an exit or a stack trace in it needs to know. */
    private fun inlineIn(i: Inst) {
        if (i.callee!!.quiet) return // nothing sees it: no record (QuietInlines)
        val inside = curSite.shown()
        if (i.callee!!.hosted) {
            // (a builtin: no record either; where it is called is where the frame is, as in any call)
            frame()
            iconst(curSite.shownPc(i.a))
            mv.visitFieldInsn(PUTFIELD, FRAME, if (inside != null) "inlinePc" else "pc", "I")
            storedPc = -2
            return
        }
        val place = i.callee!!.place(g.code as CodeBlock)
        frame()
        load(i.inputs[0], JT.ANY)
        mv.visitTypeInsn(CHECKCAST, CLOSURE)
        mv.visitFieldInsn(PUTFIELD, FRAME, "inlineFn${place.depth}", CLOSURE_D)
        frame()
        mv.visitInsn(ICONST_0)
        mv.visitFieldInsn(PUTFIELD, FRAME, "inlinePc", "I")
        inlined(place.id)
    }

    /** And ends. */
    private fun inlineOut(i: Inst) {
        if (i.callee!!.quiet || i.callee!!.hosted) return
        inlined(curSite.shown()?.place(g.code as CodeBlock)?.id ?: 0)
    }

    /** Frame.inlined = [id]: where the code is from here on. */
    private fun inlined(id: Int) {
        frame()
        iconst(id)
        mv.visitFieldInsn(PUTFIELD, FRAME, "inlined", "I")
        storedPc = -2
    }

    /** ARGS_ARRAY and what reads it. */
    private fun argsOp(i: Inst) {
        val l = Label()
        if (i.op == JsIr.ARGS_ARRAY) {
            if (i.a == 1) {
                iconst(i.inputs.size)
                mv.visitTypeInsn(ANEWARRAY, "java/lang/Object")
                for ((k, v) in i.inputs.withIndex()) {
                    mv.visitInsn(DUP)
                    iconst(k)
                    load(v, JT.ANY)
                    mv.visitInsn(AASTORE)
                }
                return done(i, JT.ANY)
            }
            frame()
            rt("argsArray", "($FRAME_D)$OBJ")
            val ok = Label()
            mv.visitInsn(DUP)
            mv.visitJumpInsn(IFNONNULL, ok)
            mv.visitInsn(POP)
            mv.visitJumpInsn(GOTO, l)
            mv.visitLabel(ok)
            done(i, JT.ANY)
            exits.add(specExit(l, i))
            return
        }
        fun array() {
            load(i.inputs[0], JT.ANY)
            mv.visitTypeInsn(CHECKCAST, CONSTS_D)
        }
        if (i.op == JsIr.ARGS_ITEM) {
            val k = elemIndex(i.inputs[1], l)
            val past = Label()
            val end = Label()
            mv.visitVarInsn(ILOAD, k)
            mv.visitJumpInsn(IFLT, l)
            mv.visitVarInsn(ILOAD, k)
            array()
            mv.visitInsn(ARRAYLENGTH)
            mv.visitJumpInsn(IF_ICMPGE, past)
            array()
            mv.visitVarInsn(ILOAD, k)
            mv.visitInsn(AALOAD)
            mv.visitJumpInsn(GOTO, end)
            mv.visitLabel(past)
            mv.visitVarInsn(ILOAD, k)
            frame()
            rt("argsAbsent", "(I$FRAME_D)Z")
            mv.visitJumpInsn(IFEQ, l)
            pushUndefined()
            mv.visitLabel(end)
            done(i, JT.ANY)
            exits.add(specExit(l, i))
            return
        }
        array()
        mv.visitInsn(ARRAYLENGTH)
        if (i.op == JsIr.ARGS_COUNT) return done(i, JT.INT)
        iconst(i.a)
        mv.visitJumpInsn(IF_ICMPNE, l)
        exits.add(specExit(l, i))
    }

    /** An array literal, and an array pattern's reads of an array (ArrayPatterns). */
    private fun arrayPattern(i: Inst) {
        val l = Label()
        when (i.op) {
            JsIr.ARRAY_LITERAL -> {
                iconst(i.inputs.size)
                mv.visitTypeInsn(ANEWARRAY, "java/lang/Object")
                for ((k, v) in i.inputs.withIndex()) {
                    mv.visitInsn(DUP)
                    iconst(k)
                    load(v, JT.ANY)
                    mv.visitInsn(AASTORE)
                }
                frame()
                rt("arrayLiteral", "($CONSTS_D$FRAME_D)$OBJ")
                return done(i, JT.ANY)
            }
            JsIr.PLAIN_ITERATION -> {
                val known = Label()
                frame()
                mv.visitFieldInsn(GETFIELD, FRAME, "realm", REALM_D)
                mv.visitFieldInsn(GETFIELD, "dev/mooner/neonjs/runtime/Realm", "arrayPrototype", "L$JSOBJECT;")
                mv.visitFieldInsn(GETFIELD, PMAP, "special", "I")
                iconst(dev.mooner.neonjs.runtime.JSObject.INTACT)
                mv.visitInsn(IAND)
                mv.visitJumpInsn(IFNE, known)
                frame()
                rt("plainIteration", "($FRAME_D)Z")
                mv.visitJumpInsn(IFEQ, l)
                mv.visitLabel(known)
            }
            JsIr.PLAIN_ITERABLE, JsIr.ARRAY_REST, JsIr.ARRAY_OF -> {
                load(i.inputs[0], JT.ANY)
                if (i.op == JsIr.ARRAY_REST || i.op == JsIr.ARRAY_OF) iconst(i.a)
                if (i.op == JsIr.ARRAY_OF) iconst(i.b)
                frame()
                when (i.op) {
                    JsIr.ARRAY_REST -> rt("arrayRest", "(${OBJ}I$FRAME_D)$OBJ")
                    JsIr.ARRAY_OF -> rt("arrayOf", "(${OBJ}II$FRAME_D)$OBJ")
                    else -> rt(when (maxOf(i.a, i.c)) { 1 -> "plainEntry"; 2 -> "plainArray"; else -> "plainIterable" }, "($OBJ$FRAME_D)$OBJ")
                }
                mv.visitInsn(DUP)
                val ok = Label()
                mv.visitJumpInsn(IFNONNULL, ok)
                mv.visitInsn(POP)
                mv.visitJumpInsn(GOTO, l)
                mv.visitLabel(ok)
                done(i, JT.ANY)
            }
            JsIr.ARRAY_ITEM -> {
                val arr = temp()
                val got = Label()
                if (i.b == 2) {
                    // (past the end of a list of arguments: undefined)
                    val there = Label()
                    load(i.inputs[0], JT.ANY)
                    mv.visitTypeInsn(CHECKCAST, ARRAY)
                    mv.visitFieldInsn(GETFIELD, ARRAY, "denseLen", "I")
                    iconst(i.a)
                    mv.visitJumpInsn(IF_ICMPGT, there)
                    load(Const(dev.mooner.neonjs.runtime.Undefined), JT.ANY)
                    mv.visitJumpInsn(GOTO, got)
                    mv.visitLabel(there)
                }
                if (i.b == 1 && i.a < 2) {
                    val array = Label()
                    load(i.inputs[0], JT.ANY)
                    mv.visitTypeInsn(INSTANCEOF, CURSOR)
                    mv.visitJumpInsn(IFEQ, array)
                    load(i.inputs[0], JT.ANY)
                    mv.visitTypeInsn(CHECKCAST, CURSOR)
                    mv.visitFieldInsn(GETFIELD, CURSOR, if (i.a == 0) "key" else "value", OBJ)
                    mv.visitJumpInsn(GOTO, got)
                    mv.visitLabel(array)
                }
                load(i.inputs[0], JT.ANY)
                if (i.b == 1) {
                    // (past a Map's entry's two)
                    mv.visitTypeInsn(INSTANCEOF, ARRAY)
                    mv.visitJumpInsn(IFEQ, l)
                    load(i.inputs[0], JT.ANY)
                }
                mv.visitTypeInsn(CHECKCAST, ARRAY)
                mv.visitInsn(DUP)
                mv.visitVarInsn(ASTORE, arr)
                mv.visitFieldInsn(GETFIELD, ARRAY, "denseLen", "I")
                iconst(i.a)
                mv.visitJumpInsn(IF_ICMPLE, l)
                mv.visitVarInsn(ALOAD, arr)
                iconst(i.a)
                mv.visitMethodInsn(INVOKEVIRTUAL, ARRAY, "denseAt", "(I)$OBJ", false)
                mv.visitInsn(DUP)
                mv.visitFieldInsn(GETSTATIC, HOLE, "INSTANCE", "L$HOLE;")
                val ok = Label()
                mv.visitJumpInsn(IF_ACMPNE, ok)
                mv.visitInsn(POP)
                mv.visitJumpInsn(GOTO, l)
                mv.visitLabel(ok)
                mv.visitLabel(got)
                done(i, JT.ANY)
            }
        }
        exits.add(specExit(l, i))
    }

    /** Pushes the array of variables of the environment [i] names, and which ([scopeOf]). */
    private fun variable(i: Inst, from: Value?) {
        scopeOf(i, from)
        mv.visitFieldInsn(GETFIELD, DECL_ENV, "vars", CONSTS_D)
        iconst(i.b)
    }

    /** Pushes the environment [i] names, out of [Inst.a] scopes ([from]; null: the frame's). */
    private fun scopeOf(i: Inst, from: Value?) {
        if (from == null) {
            frame()
            mv.visitFieldInsn(GETFIELD, FRAME, "env", ENV_D)
        } else {
            load(from, JT.ANY)
            mv.visitTypeInsn(CHECKCAST, ENV)
        }
        repeat(i.a) { mv.visitFieldInsn(GETFIELD, ENV, "parent", ENV_D) }
        mv.visitTypeInsn(CHECKCAST, DECL_ENV)
    }

    /** What makes, leaves, writes or captures an environment that is a value of the code ([Environments]); false: the frame's. */
    private fun environment(i: Inst): Boolean {
        when (i.op) {
            JsIr.FRAME_ENV -> {
                frame()
                mv.visitFieldInsn(GETFIELD, FRAME, "env", ENV_D)
            }
            JsIr.NEW_ENV -> {
                load(i.inputs[0], JT.ANY)
                consts()
                iconst(i.a)
                rt("newEnv", "($OBJ${CONSTS_D}I)$OBJ")
            }
            JsIr.COPY_ENV -> {
                load(i.inputs[0], JT.ANY)
                rt("copyEnv", "($OBJ)$OBJ")
            }
            JsIr.STAND_IN -> {
                mv.visitVarInsn(ALOAD, dataLocal)
                iconst(i.a)
                mv.visitInsn(AALOAD)
                frame()
                rt("standIn", "($OBJ$FRAME_D)$CLOSURE_D")
            }
            JsIr.ENV_PARENT -> {
                load(i.inputs[0], JT.ANY)
                mv.visitTypeInsn(CHECKCAST, ENV)
                mv.visitFieldInsn(GETFIELD, ENV, "parent", ENV_D)
            }
            Op.STORE_ENV -> {
                val env = i.inputs.getOrNull(1)
                // (the first write of a scope's variable, and the next turn's of a loop's: no cell is there to write)
                val first = i.inputs[0] is Const || env is Inst && (env.op == JsIr.NEW_ENV || env.op == JsIr.COPY_ENV) && env.block === i.block
                if (JT.isNum(kindOf(i.inputs[0])) && !first) {
                    scopeOf(i, env)
                    load(i.inputs[0], JT.NUM)
                    iconst(i.b)
                    mv.visitMethodInsn(INVOKESTATIC, DECL_ENV, "putNumber", "(L$DECL_ENV;DI)V", false)
                    return true
                }
                variable(i, env)
                load(i.inputs[0], JT.ANY)
                mv.visitInsn(AASTORE)
                return true
            }
            Op.MAKE_CLOSURE -> {
                if (i.inputs.isEmpty()) return false
                storePc(i)
                for (v in i.inputs) load(v, JT.ANY)
                frame()
                consts()
                iconst(i.a)
                if (i.inputs.size == 2) rt("makeArrowE", "($OBJ$OBJ$FRAME_D${CONSTS_D}I)$OBJ")
                else rt("makeClosureE", "($OBJ$FRAME_D${CONSTS_D}I)$OBJ")
            }
            Op.MAKE_METHOD -> {
                storePc(i)
                for (v in i.inputs) load(v, JT.ANY)
                frame()
                consts()
                iconst(i.a)
                if (i.inputs.size == 2) rt("makeMethodE", "($OBJ$OBJ$FRAME_D${CONSTS_D}I)$OBJ")
                else rt("makeMethod", "($OBJ$FRAME_D${CONSTS_D}I)$OBJ")
            }
            Op.MAKE_CLASS -> {
                // the baseline's call (JvmEmitter), its pair kept: two Part instructions take the prototype and constructor
                storePc(i)
                var k = 0
                if (i.b and 1 != 0) load(i.inputs[k++], JT.ANY)
                else getstatic("dev/mooner/neonjs/runtime/NotFound", "INSTANCE", "Ldev/mooner/neonjs/runtime/NotFound;")
                if (i.b and 2 != 0) load(i.inputs[k++], JT.ANY) else mv.visitInsn(ACONST_NULL)
                val given = k < i.inputs.size
                if (given) load(i.inputs[k], JT.ANY)
                frame()
                consts()
                iconst(i.a)
                rt(if (given) "makeClassE" else "makeClass", "($OBJ$OBJ${if (given) OBJ else ""}$FRAME_D${CONSTS_D}I)$CONSTS_D")
            }
            else -> {
                // (they throw where the variable is not initialized)
                if (i.inputs.isEmpty()) return false
                storePc(i)
                load(i.inputs[0], JT.ANY)
                iconst(i.a)
                iconst(i.b)
                if (i.op == Op.LOAD_IMPORT) {
                    rt("loadEnvE", "(${OBJ}II)$OBJ")
                    mv.visitMethodInsn(INVOKESTATIC, "dev/mooner/neonjs/vm/Modules", "deref", "($OBJ)$OBJ", false)
                } else {
                    iconst(i.c)
                    consts()
                    rt("loadEnvTdzE", "(${OBJ}III$CONSTS_D)$OBJ")
                    if (i.op == Op.CHECK_ENV_TDZ) {
                        mv.visitInsn(POP)
                        return true
                    }
                }
            }
        }
        done(i, JT.ANY)
        return true
    }

    /** ENV_LOAD: the environment, out of [Inst.a] scopes, and its variable. */
    private fun envLoad(i: Inst) {
        variable(i, i.inputs.getOrNull(0))
        mv.visitInsn(AALOAD)
        // (a variable never written again has no cell; a number check right after takes one as it is: [slotNumber])
        if (i.c and JsIr.ENV_CONSTANT == 0 && i !in slotsAsNumbers) {
            val value = Label()
            mv.visitInsn(DUP)
            mv.visitTypeInsn(INSTANCEOF, NUMBER_CELL)
            mv.visitJumpInsn(IFEQ, value)
            mv.visitInsn(POP)
            scopeOf(i, i.inputs.getOrNull(0))
            iconst(i.b)
            mv.visitMethodInsn(INVOKESTATIC, DECL_ENV, "numberAt", "(L$DECL_ENV;I)$OBJ", false)
            mv.visitLabel(value)
        }
        if (i.c and JsIr.ENV_CHECKED == 0) return done(i, JT.ANY)
        val l = Label()
        val ok = Label()
        mv.visitInsn(DUP)
        mv.visitFieldInsn(GETSTATIC, "dev/mooner/neonjs/runtime/Uninitialized", "INSTANCE", "Ldev/mooner/neonjs/runtime/Uninitialized;")
        mv.visitJumpInsn(IF_ACMPNE, ok)
        mv.visitInsn(POP)
        mv.visitJumpInsn(GOTO, l)
        mv.visitLabel(ok)
        done(i, JT.ANY)
        exits.add(specExit(l, i))
    }

    /** CHECK_BOUND and BOUND_PART. */
    private fun bound(i: Inst) {
        val cls = "dev/mooner/neonjs/runtime/BoundFunction"
        val l = Label()
        load(i.inputs[0], JT.ANY)
        if (i.op == JsIr.CHECK_BOUND) {
            mv.visitTypeInsn(INSTANCEOF, cls)
            mv.visitJumpInsn(IFEQ, l)
            load(i.inputs[0], JT.ANY)
        }
        mv.visitTypeInsn(CHECKCAST, cls)
        if (i.op == JsIr.BOUND_PART && i.a < 0) {
            if (i.a == -1) mv.visitFieldInsn(GETFIELD, cls, "boundThis", OBJ)
            else mv.visitFieldInsn(GETFIELD, cls, "target", "Ldev/mooner/neonjs/runtime/JSObject;")
            return done(i, JT.ANY)
        }
        mv.visitFieldInsn(GETFIELD, cls, "boundArgs", "[$OBJ")
        if (i.op == JsIr.BOUND_PART) {
            iconst(i.a)
            mv.visitInsn(AALOAD)
            return done(i, JT.ANY)
        }
        mv.visitInsn(ARRAYLENGTH)
        iconst(i.a)
        mv.visitJumpInsn(IF_ICMPNE, l)
        load(i.inputs[0], JT.ANY)
        done(i, JT.ANY)
        exits.add(specExit(l, i))
    }

    /** Global variables: the checks GlobalCache makes, against the entry the site's cache held, else an exit. */
    private fun global(i: Inst) {
        val l = Label()
        val uninitialized = "dev/mooner/neonjs/runtime/Uninitialized"
        fun environment() {
            frame()
            mv.visitFieldInsn(GETFIELD, FRAME, "realm", REALM_D)
            mv.visitFieldInsn(GETFIELD, "dev/mooner/neonjs/runtime/Realm", "globalEnv", GLOBAL_ENV_D)
        }
        /** The binding, an input. */
        fun binding() {
            load(i.inputs[0], JT.ANY)
            mv.visitTypeInsn(CHECKCAST, GLOBAL_BINDING)
        }
        /** Leaves where the slot's content on the stack says that the binding is not initialized. */
        fun initialized(keep: Boolean) {
            val ok = Label()
            if (keep) mv.visitInsn(DUP)
            mv.visitFieldInsn(GETSTATIC, uninitialized, "INSTANCE", "L$uninitialized;")
            if (!keep) return mv.visitJumpInsn(IF_ACMPEQ, l)
            mv.visitJumpInsn(IF_ACMPNE, ok)
            mv.visitInsn(POP)
            mv.visitJumpInsn(GOTO, l)
            mv.visitLabel(ok)
        }
        when (i.op) {
            JsIr.CHECK_EPOCH -> {
                environment()
                mv.visitFieldInsn(GETFIELD, GLOBAL_ENV, "lexicalEpoch", "I")
                iconst(i.a)
                mv.visitJumpInsn(IF_ICMPNE, l)
            }
            JsIr.GLOBAL_OBJECT -> {
                environment()
                mv.visitFieldInsn(GETFIELD, GLOBAL_ENV, "global", "Ldev/mooner/neonjs/runtime/JSObject;")
                return done(i, JT.ANY)
            }
            JsIr.GLOBAL_BINDING -> {
                val ge = temp()
                environment()
                mv.visitVarInsn(ASTORE, ge)
                mv.visitVarInsn(ALOAD, ge)
                mv.visitFieldInsn(GETFIELD, GLOBAL_ENV, "token", OBJ)
                mv.visitVarInsn(ALOAD, dataLocal)
                iconst(i.a)
                mv.visitInsn(AALOAD)
                mv.visitJumpInsn(IF_ACMPNE, l)
                mv.visitVarInsn(ALOAD, ge)
                mv.visitFieldInsn(GETFIELD, GLOBAL_ENV, "lexicalSlots", "[L$GLOBAL_BINDING;")
                iconst(i.b)
                mv.visitInsn(AALOAD)
                done(i, JT.ANY)
            }
            JsIr.LOAD_GLOBAL_LEX -> {
                binding()
                mv.visitFieldInsn(GETFIELD, GLOBAL_BINDING, "raw", OBJ)
                // (a constant has no cell; a number check right after takes one as it is: [slotNumber])
                if (i.c == 0 && i !in slotsAsNumbers) {
                    val value = Label()
                    mv.visitInsn(DUP)
                    mv.visitTypeInsn(INSTANCEOF, NUMBER_CELL)
                    mv.visitJumpInsn(IFEQ, value)
                    mv.visitInsn(POP)
                    binding()
                    mv.visitMethodInsn(INVOKESTATIC, GLOBAL_BINDING, "numberOf", "(L$GLOBAL_BINDING;)$OBJ", false)
                    mv.visitLabel(value)
                }
                if (i.state == null) return done(i, JT.ANY)
                initialized(keep = true)
                done(i, JT.ANY)
            }
            else -> {
                if (i.state != null) {
                    binding()
                    mv.visitFieldInsn(GETFIELD, GLOBAL_BINDING, "raw", OBJ)
                    initialized(keep = false)
                }
                binding()
                if (JT.isNum(kindOf(i.inputs[1])) && i.inputs[1] !is Const) {
                    load(i.inputs[1], JT.NUM)
                    mv.visitMethodInsn(INVOKESTATIC, GLOBAL_BINDING, "putNumber", "(L$GLOBAL_BINDING;D)V", false)
                } else {
                    load(i.inputs[1], JT.ANY)
                    mv.visitFieldInsn(PUTFIELD, GLOBAL_BINDING, "raw", OBJ)
                }
                if (i.state == null) return
            }
        }
        exits.add(specExit(l, i))
    }

    /** DIRECT: the builtin's static method. */
    private fun direct(i: Inst) {
        val e = Direct.entries[i.a]
        if (e.heap) storePc(i)
        if (e.id == Direct.ARRAY_PUSH) return push(i, e)
        if (e.id == Direct.ARRAY_POP) {
            pop(i, null)
            return
        }
        if (Direct.keyed(e.id)) return keyed(i, e)
        var n = 0
        for (c in e.params) when (c) {
            'S' -> {
                load(i.inputs[n++], JT.ANY)
                mv.visitTypeInsn(CHECKCAST, "java/lang/String")
            }
            'N' -> load(i.inputs[n++], JT.NUM)
            '*', 'B' -> load(i.inputs[n++], JT.ANY)
            '-' -> {}
            else -> {
                load(i.inputs[n++], JT.ANY)
                mv.visitTypeInsn(CHECKCAST, Direct.className(c))
            }
        }
        if (e.function) {
            load(i.inputs[n], JT.ANY)
            mv.visitTypeInsn(CHECKCAST, Direct.className('F'))
        }
        mv.visitMethodInsn(INVOKESTATIC, "dev/mooner/neonjs/builtins/Direct", e.method, e.descriptor, false)
        result(i, e)
    }

    /** [direct] of a builtin of Map or Set: the method of its table for a key of the kind it has. */
    private fun keyed(i: Inst, e: Direct.Entry) {
        val exit = Label()
        val map = Direct.className('M')
        val m = temp()
        val key = i.inputs[1]
        val k = kindOf(key)
        load(i.inputs[0], JT.ANY)
        mv.visitTypeInsn(CHECKCAST, map)
        mv.visitVarInsn(ASTORE, m)
        mv.visitVarInsn(ALOAD, m)
        mv.visitFieldInsn(GETFIELD, map, "isSet", "Z")
        mv.visitJumpInsn(if (e.id == Direct.SET_HAS || e.id == Direct.SET_ADD) IFEQ else IFNE, exit)
        exits.add(specExit(exit, i))
        mv.visitVarInsn(ALOAD, m)
        mv.visitFieldInsn(GETFIELD, map, "table", "L$TABLE;")
        load(key, if (JT.isNum(k)) k else JT.ANY)
        val type = if (JT.isNum(k)) (if (k == JT.INT) "I" else "D") else if (JsIr.isString(key)) "Ljava/lang/String;" else OBJ
        if (JsIr.isString(key)) mv.visitTypeInsn(CHECKCAST, "java/lang/String")
        when (e.id) {
            Direct.MAP_GET -> {
                mv.visitMethodInsn(INVOKEVIRTUAL, TABLE, e.method, "($type)$OBJ", false)
                done(i, JT.ANY)
            }
            Direct.MAP_HAS, Direct.SET_HAS -> {
                mv.visitMethodInsn(INVOKEVIRTUAL, TABLE, e.method, "($type)Z", false)
                done(i, JT.BOOL)
            }
            else -> {
                if (e.id == Direct.MAP_SET) load(i.inputs[2], JT.ANY) else mv.visitInsn(ACONST_NULL)
                mv.visitMethodInsn(INVOKEVIRTUAL, TABLE, e.method, "($type$OBJ)V", false)
                if (local[i] != null) {
                    mv.visitVarInsn(ALOAD, m)
                    done(i, JT.ANY)
                }
            }
        }
    }

    /**
     * The array [v], an APPENDABLE one, in a new local, and in others where its elements lie (JSArray.nums, or elems) and how many
     * there are; jumps to [slow] where they lie elsewhere, or are fewer than its length says.
     */
    private fun elementsOf(v: Value, numbers: Boolean, slow: Label): IntArray {
        val a = temp()
        val d = temp()
        val n = temp()
        load(v, JT.ANY)
        mv.visitTypeInsn(CHECKCAST, ARRAY)
        mv.visitVarInsn(ASTORE, a)
        mv.visitVarInsn(ALOAD, a)
        mv.visitFieldInsn(GETFIELD, ARRAY, if (numbers) "nums" else "elems", if (numbers) "[D" else CONSTS_D)
        mv.visitVarInsn(ASTORE, d)
        mv.visitVarInsn(ALOAD, a)
        mv.visitFieldInsn(GETFIELD, ARRAY, "denseLen", "I")
        mv.visitVarInsn(ISTORE, n)
        if (numbers) {
            mv.visitVarInsn(ALOAD, d)
            mv.visitJumpInsn(IFNULL, slow)
        }
        mv.visitVarInsn(ALOAD, a)
        mv.visitFieldInsn(GETFIELD, ARRAY, "length", "J")
        mv.visitVarInsn(ILOAD, n)
        mv.visitInsn(I2L)
        mv.visitInsn(LCMP)
        mv.visitJumpInsn(IFNE, slow)
        return intArrayOf(a, d, n)
    }

    /** Array [a] (local) has as many elements as local [n] says. */
    private fun setLength(a: Int, n: Int) {
        mv.visitVarInsn(ALOAD, a)
        mv.visitVarInsn(ILOAD, n)
        mv.visitFieldInsn(PUTFIELD, ARRAY, "denseLen", "I")
        mv.visitVarInsn(ALOAD, a)
        mv.visitVarInsn(ILOAD, n)
        mv.visitInsn(I2L)
        mv.visitFieldInsn(PUTFIELD, ARRAY, "length", "J")
    }

    /** DIRECT Array.prototype.push of one element: in place where there is room, else the method ([Direct.arrayPush]). */
    private fun push(i: Inst, e: Direct.Entry) {
        val value = i.inputs[1]
        val number = JT.isNum(kindOf(value))
        val slow = Label()
        val end = Label()
        if (number && value is Const) {
            // (its box is there: an array of boxes with room takes it so)
            val boxed = Label()
            append(i, value, true, boxed, end)
            mv.visitLabel(boxed)
            append(i, value, false, slow, end)
        } else append(i, value, number, slow, end)
        mv.visitLabel(slow)
        load(i.inputs[0], JT.ANY)
        mv.visitTypeInsn(CHECKCAST, ARRAY)
        load(value, if (number) JT.NUM else JT.ANY)
        val room = if (roomOf(i.inputs[0])) "L$ROOM;" else ""
        mv.visitMethodInsn(INVOKESTATIC, "dev/mooner/neonjs/builtins/Direct", e.method, "(L$ARRAY;" + (if (number) "D" else OBJ) + "$room)D", false)
        result(i, e)
        mv.visitLabel(end)
    }

    /** The [ArrayRoom] of each array made here that is added to: its index in the code's data. */
    private val rooms = HashMap<Value, Int>()

    /** Pushes the [ArrayRoom] of array [v] where this code makes it; false: it is made elsewhere, and nothing is pushed. */
    private fun roomOf(v: Value): Boolean {
        var a = v
        while (a is Inst && (a.op == JsIr.APPENDABLE || a.op == JsIr.CHECK_CLASS || a.op == JsIr.ELEM_OBJ)) a = a.inputs[0]
        if (a !is Inst || a.op != Op.NEW_ARRAY && a.op != JsIr.ARRAY_LITERAL) return false
        mv.visitVarInsn(ALOAD, dataLocal)
        iconst(rooms.getOrPut(a) { g.dataIndex(dev.mooner.neonjs.runtime.ArrayRoom()) })
        mv.visitInsn(AALOAD)
        mv.visitTypeInsn(CHECKCAST, ROOM)
        return true
    }

    /** [push] in place, to elements without boxes ([number]) or with: [end] after it, [slow] where there is no room or they are not so. */
    private fun append(i: Inst, value: Value, number: Boolean, slow: Label, end: Label) {
        val (a, d, n) = elementsOf(i.inputs[0], number, slow)
        mv.visitVarInsn(ILOAD, n)
        mv.visitVarInsn(ALOAD, d)
        mv.visitInsn(ARRAYLENGTH)
        mv.visitJumpInsn(IF_ICMPGE, slow)
        mv.visitVarInsn(ALOAD, d)
        mv.visitVarInsn(ILOAD, n)
        load(value, if (number) JT.NUM else JT.ANY)
        mv.visitInsn(if (number) DASTORE else AASTORE)
        mv.visitIincInsn(n, 1)
        setLength(a, n)
        if (local[i] != null) {
            mv.visitVarInsn(ILOAD, n)
            mv.visitInsn(I2D)
            done(i, JT.NUM)
        }
        mv.visitJumpInsn(GOTO, end)
    }

    /**
     * DIRECT Array.prototype.pop [i], in place where the elements are unboxed: the number it gives, in a new local, where it is
     * wanted without a box ([check], the number check right after it), else as its result.
     */
    private fun pop(i: Inst, check: Inst?): Int {
        val e = Direct.entries[i.a]
        val slow = Label()
        val end = Label()
        val v = if (check != null) tempD() else -1
        val (a, d, n) = elementsOf(i.inputs[0], true, slow)
        mv.visitVarInsn(ILOAD, n)
        mv.visitJumpInsn(IFEQ, slow)
        mv.visitIincInsn(n, -1)
        setLength(a, n)
        if (check != null || local[i] != null) {
            mv.visitVarInsn(ALOAD, d)
            mv.visitVarInsn(ILOAD, n)
            mv.visitInsn(DALOAD)
            if (check != null) mv.visitVarInsn(DSTORE, v)
            else {
                convert(JT.NUM, JT.ANY)
                done(i, JT.ANY)
            }
        }
        mv.visitJumpInsn(GOTO, end)
        mv.visitLabel(slow)
        load(i.inputs[0], JT.ANY)
        mv.visitTypeInsn(CHECKCAST, ARRAY)
        if (check != null) numberOf(i, v)
        else {
            mv.visitMethodInsn(INVOKESTATIC, "dev/mooner/neonjs/builtins/Direct", e.method, e.descriptor, false)
            result(i, e)
        }
        mv.visitLabel(end)
        return v
    }

    /** The number builtin [e], whose operands are on the stack, gives ([Direct.givesNumber]) in local [d]; an exit where it is none. */
    private fun numberOf(e: Inst, d: Int) {
        val exit = Label()
        mv.visitMethodInsn(INVOKESTATIC, "dev/mooner/neonjs/builtins/Direct", Direct.entries[e.a].method + "Number", "(L$ARRAY;" + "D".repeat(e.inputs.size - 1) + ")D", false)
        mv.visitVarInsn(DSTORE, d)
        mv.visitVarInsn(DLOAD, d)
        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "doubleToRawLongBits", "(D)J", false)
        mv.visitLdcInsn(Direct.LEAVE_BITS)
        mv.visitInsn(LCMP)
        mv.visitJumpInsn(IFEQ, exit)
        exits.add(specExit(exit, e))
    }

    /** What builtin [e]'s method left on the stack as [i]'s result, or an exit. */
    private fun result(i: Inst, e: Direct.Entry) {
        val exit = Label()
        if (e.result == 'U') {
            if (e.leaves) {
                mv.visitJumpInsn(IFEQ, exit)
                exits.add(specExit(exit, i))
            } else mv.visitInsn(POP)
            return
        }
        if (e.leaves) {
            val ok = Label()
            if (e.result == 'D') {
                mv.visitInsn(DUP2)
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "doubleToRawLongBits", "(D)J", false)
                mv.visitLdcInsn(Direct.LEAVE_BITS)
                mv.visitInsn(LCMP)
                mv.visitJumpInsn(IFNE, ok)
                mv.visitInsn(POP2)
            } else {
                mv.visitInsn(DUP)
                mv.visitJumpInsn(if (e.result == 'S' || e.result == 'O') IFNONNULL else IFGE, ok)
                mv.visitInsn(POP)
            }
            mv.visitJumpInsn(GOTO, exit)
            mv.visitLabel(ok)
        }
        done(i, when (e.result) { 'D' -> JT.NUM; 'I' -> JT.INT; 'Z' -> JT.BOOL; else -> JT.ANY })
        if (e.leaves) exits.add(specExit(exit, i))
    }

    /** CHAR_CODE and CHAR_AT: of a java.lang.String at a number in place, else the builtin's steps. */
    private fun character(i: Inst) {
        val code = i.op == JsIr.CHAR_CODE
        val index = i.inputs[1]
        val end = Label()
        val past = Label()
        val slow = Label()
        val known = JsIr.isString(i.inputs[0])
        val open = i.a == JsIr.CHAR_OPEN
        val less = code && i.c == JsIr.CHAR_LESS
        val element = i.a == 1 || open
        if (less && !(known && JT.isNum(kindOf(index)))) throw JitBailout("a character at what may be no number")
        if (element || JT.isNum(kindOf(index))) {
            val s = temp()
            load(i.inputs[0], JT.ANY)
            if (!known) {
                mv.visitTypeInsn(INSTANCEOF, "java/lang/CharSequence")
                mv.visitJumpInsn(IFEQ, slow)
                load(i.inputs[0], JT.ANY)
                mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Object", "toString", "()Ljava/lang/String;", false)
            } else mv.visitTypeInsn(CHECKCAST, "java/lang/String")
            mv.visitVarInsn(ASTORE, s)
            val none = if (open) Label() else past
            val k = if (element) elemIndex(index, none) else {
                // (toward zero, as ToIntegerOrInfinity: NaN is 0, what is no int is past the ends)
                temp().also {
                    load(index, kindOf(index))
                    if (kindOf(index) == JT.NUM) mv.visitInsn(D2I)
                    mv.visitVarInsn(ISTORE, it)
                }
            }
            mv.visitVarInsn(ILOAD, k)
            mv.visitJumpInsn(IFLT, past)
            mv.visitVarInsn(ILOAD, k)
            mv.visitVarInsn(ALOAD, s)
            mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "length", "()I", false)
            mv.visitJumpInsn(IF_ICMPGE, past)
            mv.visitVarInsn(ALOAD, s)
            mv.visitVarInsn(ILOAD, k)
            mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "charAt", "(I)C", false)
            val int = code && (i.state != null || less) && ints && !open
            if (!code) mv.visitMethodInsn(INVOKESTATIC, "dev/mooner/neonjs/runtime/Ops", "charString", "(C)Ljava/lang/String;", false)
            else if (!int) mv.visitInsn(I2D)
            if (open) {
                if (!known) throw JitBailout("a character of what may be no string")
                mv.visitJumpInsn(GOTO, end)
                mv.visitLabel(past)
                mv.visitVarInsn(ILOAD, k)
                frame()
                rt("noCharacter", "(I$FRAME_D)Z")
                mv.visitJumpInsn(IFEQ, none)
                if (code) mv.visitLdcInsn(Double.NaN) else load(Const(Undefined), JT.ANY)
                mv.visitLabel(end)
                exits.add(specExit(none, i))
                return done(i, if (code) JT.NUM else JT.ANY)
            }
            if (i.state != null) {
                // (the index of an element that is none, and the code unit there of a site that only gave some)
                exits.add(specExit(past, i))
                if (known) return done(i, if (!code) JT.ANY else if (int) JT.INT else JT.NUM)
                throw JitBailout("a character of what may be no string")
            }
            mv.visitJumpInsn(GOTO, end)
            mv.visitLabel(past)
            if (int) iconst(-1) else mv.visitLdcInsn(if (less) -1.0 else if (code) Double.NaN else "")
            if (less) {
                mv.visitLabel(end)
                return done(i, if (int) JT.INT else JT.NUM)
            }
            mv.visitJumpInsn(GOTO, end)
        }
        mv.visitLabel(slow)
        storePc(i)
        load(i.inputs[0], JT.ANY)
        load(index, JT.ANY)
        mv.visitMethodInsn(INVOKESTATIC, "dev/mooner/neonjs/builtins/StringBuiltins", if (code) "charCodeAt" else "charAt",
            "($OBJ$OBJ)" + (if (code) "D" else OBJ), false)
        mv.visitLabel(end)
        done(i, if (code) JT.NUM else JT.ANY)
    }

    /** Whether [v] is the string [text], a constant: 0 or 1 on the stack. */
    private fun equalsText(v: Value, text: Value) {
        // (a switch's cases: a string that is the constant itself, or another, by String.equals, an intrinsic)
        val yes = Label()
        val slow = Label()
        val end = Label()
        load(v, JT.ANY)
        load(text, JT.ANY)
        mv.visitJumpInsn(IF_ACMPEQ, yes)
        load(v, JT.ANY)
        mv.visitTypeInsn(INSTANCEOF, "java/lang/String")
        mv.visitJumpInsn(IFEQ, slow)
        val no = Label()
        val s = temp()
        val c = (text as Const).value as String
        val most = TextComparison.BY_CHARACTER
        load(v, JT.ANY)
        mv.visitTypeInsn(CHECKCAST, "java/lang/String")
        mv.visitVarInsn(ASTORE, s)
        val looks = c.length <= most || most > 1
        if (looks) {
            mv.visitVarInsn(ALOAD, s)
            mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "length", "()I", false)
            iconst(c.length)
            mv.visitJumpInsn(IF_ICMPNE, no)
        }
        for (k in if (c.length <= most) c.indices.toList() else if (most > 1) listOf(0, c.length - 1) else emptyList()) {
            mv.visitVarInsn(ALOAD, s)
            iconst(k)
            mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "charAt", "(I)C", false)
            iconst(c[k].code)
            mv.visitJumpInsn(IF_ICMPNE, no)
        }
        if (c.length <= most) mv.visitJumpInsn(GOTO, yes)
        else {
            load(text, JT.ANY)
            mv.visitTypeInsn(CHECKCAST, "java/lang/String")
            mv.visitVarInsn(ALOAD, s)
            mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "equals", "($OBJ)Z", false)
            mv.visitJumpInsn(GOTO, end)
        }
        if (looks) {
            mv.visitLabel(no)
            iconst(0)
            mv.visitJumpInsn(GOTO, end)
        }
        mv.visitLabel(yes)
        iconst(1)
        mv.visitJumpInsn(GOTO, end)
        mv.visitLabel(slow)
        load(v, JT.ANY)
        load(text, JT.ANY)
        rt("strictEq", "($OBJ$OBJ)Z")
        mv.visitLabel(end)
    }

    /** JsIr.ONE_OF: the elements one after the other. */
    private fun oneOf(i: Inst) {
        val v = i.inputs[0]
        val end = Label()
        val found = Label()
        for (k in 1 until i.inputs.size) {
            val e = i.inputs[k]
            val c = (e as? Const)?.value
            if (c is String && kindOf(v) == JT.ANY && v !is Const) equalsText(v, e)
            else if (c is Double && JT.isNum(kindOf(v))) {
                load(v, JT.NUM)
                load(e, JT.NUM)
                rt(if (i.a == 0) "sameNumber" else "equalNumbers", "(DD)Z")
            } else {
                load(v, JT.ANY)
                load(e, JT.ANY)
                rt(if (i.a == 0) "sameValueZero" else "strictEq", "($OBJ$OBJ)Z")
            }
            if (i.a == 0) mv.visitJumpInsn(IFNE, found)
            else {
                val next = Label()
                mv.visitJumpInsn(IFEQ, next)
                iconst(k - 1)
                mv.visitJumpInsn(GOTO, end)
                mv.visitLabel(next)
            }
        }
        if (i.a == 0) {
            mv.visitInsn(ICONST_0)
            mv.visitJumpInsn(GOTO, end)
            mv.visitLabel(found)
            mv.visitInsn(ICONST_1)
        } else iconst(-1)
        mv.visitLabel(end)
        if (i.a != 0 && intKind != JT.INT) mv.visitInsn(I2D)
        done(i, if (i.a == 0) JT.BOOL else intKind)
    }

    /** JsIr.ARRAY_PROTO: the realm's, where its arrays start with the shape the property was found with. */
    private fun arrayProto(i: Inst) {
        val l = Label()
        mv.visitVarInsn(ALOAD, L_FRAME)
        mv.visitFieldInsn(GETFIELD, FRAME, "realm", REALM_D)
        mv.visitFieldInsn(GETFIELD, "dev/mooner/neonjs/runtime/Realm", "arrayShape", SHAPE_D)
        mv.visitVarInsn(ALOAD, dataLocal)
        iconst(i.a)
        mv.visitInsn(AALOAD)
        mv.visitJumpInsn(IF_ACMPNE, l)
        mv.visitVarInsn(ALOAD, L_FRAME)
        mv.visitFieldInsn(GETFIELD, FRAME, "realm", REALM_D)
        mv.visitFieldInsn(GETFIELD, "dev/mooner/neonjs/runtime/Realm", "arrayPrototype", "L$JSOBJECT;")
        done(i, JT.ANY)
        exits.add(specExit(l, i))
    }

    /** The character [v] is, a constant string of one; else null. */
    private fun character(v: Value): Char? = ((v as? Const)?.value as? String)?.takeIf { it.length == 1 }?.get(0)

    /** A comparison of values that are not both numbers, nor one a number and the relation's helper its own: a boolean. */
    private fun compareAny(i: Inst) {
        val l = i.inputs[0]
        val r = i.inputs[1]
        val op = i.op
        fun nullish(v: Value) = v is Const && (v.value === Undefined || v.value === Null)
        val negated = op == Op.SNE || op == Op.NE
        val strict = op == Op.SEQ || op == Op.SNE
        if (strict && (nullish(l) || nullish(r))) {
            load(l, JT.ANY)
            load(r, JT.ANY)
            val same = Label()
            val end = Label()
            mv.visitJumpInsn(IF_ACMPEQ, same)
            iconst(if (negated) 1 else 0)
            mv.visitJumpInsn(GOTO, end)
            mv.visitLabel(same)
            iconst(if (negated) 0 else 1)
            mv.visitLabel(end)
            return done(i, JT.BOOL)
        }
        val text = if (!strict) null else if (l is Const && l.value is String) l else if (r is Const && r.value is String) r else null
        if (text != null && !(l is Const && r is Const)) {
            equalsText(if (text === l) r else l, text)
            if (negated) {
                iconst(1)
                mv.visitInsn(IXOR)
            }
            return done(i, JT.BOOL)
        }
        storePc(i)
        if ((op == Op.EQ || op == Op.NE) && (nullish(l) || nullish(r))) {
            load(if (nullish(l)) r else l, JT.ANY)
            rt("looseNull", "($OBJ)Z")
        } else if (JT.isCompare(op) && !strict && op != Op.EQ && op != Op.NE && (character(l) != null) != (character(r) != null)) {
            // (a string and one character: by its first, no call for the order of any two strings)
            val left = character(l)
            load(if (left != null) r else l, JT.ANY)
            iconst((left ?: character(r)!!).code)
            rt(when (op) {
                Op.LT -> if (left == null) "ltCharacter" else "gtCharacter"
                Op.GT -> if (left == null) "gtCharacter" else "ltCharacter"
                Op.LE -> if (left == null) "leCharacter" else "geCharacter"
                else -> if (left == null) "geCharacter" else "leCharacter"
            }, "(${OBJ}I)Z")
        } else {
            load(l, JT.ANY)
            load(r, JT.ANY)
            rt(when (op) {
                Op.SEQ, Op.SNE -> "strictEq"
                Op.EQ, Op.NE -> "eqZ"
                Op.LT -> "ltZ"
                Op.GT -> "gtZ"
                Op.LE -> "leZ"
                else -> "geZ"
            }, "($OBJ$OBJ)Z")
        }
        if (negated) {
            iconst(1)
            mv.visitInsn(IXOR)
        }
        done(i, JT.BOOL)
    }

    /** JsIr.PREDICATE: Array.isArray or Object.is in place. (Methods of their own: [inst] stays under the size the JVM compiles.) */
    private fun predicate(i: Inst) {
        if (i.a == MathIntrinsic.IS_ARRAY) {
            val v = i.inputs[0]
            if (kindOf(v) != JT.ANY) {
                mv.visitInsn(ICONST_0) // a number or a boolean
            } else {
                // an array at once; else Ops.isArray (a proxy's target; it throws for a revoked one: the position first)
                val yes = Label()
                val end = Label()
                storePc(i)
                load(v, JT.ANY)
                mv.visitInsn(DUP)
                mv.visitTypeInsn(INSTANCEOF, ARRAY)
                mv.visitJumpInsn(IFNE, yes)
                rt("isArraySlow", "($OBJ)Z")
                mv.visitJumpInsn(GOTO, end)
                mv.visitLabel(yes)
                mv.visitInsn(POP)
                mv.visitInsn(ICONST_1)
                mv.visitLabel(end)
            }
        } else {
            // Object.is: two ints as ints, two numbers as doubles (NaN is NaN, +0 is not -0), else SameValue
            val l = i.inputs[0]
            val r = i.inputs[1]
            val kl = kindOf(l)
            val kr = kindOf(r)
            if (kl == JT.INT && kr == JT.INT) {
                load(l, JT.INT)
                load(r, JT.INT)
                compareInts(Op.SEQ)
            } else if (JT.isNum(kl) && JT.isNum(kr)) {
                load(l, JT.NUM)
                load(r, JT.NUM)
                rt("sameValueD", "(DD)Z")
            } else {
                load(l, JT.ANY)
                load(r, JT.ANY)
                rt("sameValue", "($OBJ$OBJ)Z")
            }
        }
        done(i, JT.BOOL)
    }

    /** JsIr.TYPEOF_IS. */
    private fun typeofIs(i: Inst) {
        // a value of a known kind: a constant; else the test of its class (JitRt.typeofIs)
        val v = i.inputs[0]
        val k = kindOf(v)
        if (k != JT.ANY) {
            val type = if (k == JT.BOOL) JsIr.T_BOOLEAN else JsIr.T_NUMBER
            iconst(if ((i.a == type) != (i.b == 1)) 1 else 0)
        } else {
            load(v, JT.ANY)
            if (i.a == JsIr.T_NUMBER) mv.visitTypeInsn(INSTANCEOF, "java/lang/Double")
            else if (i.a == JsIr.T_BOOLEAN) mv.visitTypeInsn(INSTANCEOF, "java/lang/Boolean")
            else {
                iconst(i.a)
                rt("typeofIs", "(${OBJ}I)Z")
            }
            if (i.b == 1) {
                mv.visitInsn(ICONST_1)
                mv.visitInsn(IXOR)
            }
        }
        done(i, JT.BOOL)
    }

    /** JsIr.MATH of MathIntrinsic.IMUL. */
    private fun imul(i: Inst) {
        // Math.imul: each argument as an int32 (ToInt32 of an Object may run valueOf: the position first),
        // in order; the product wraps as the JVM's does
        for (v in i.inputs) {
            val k = kindOf(v)
            if (JT.isNum(k)) {
                load(v, k)
                toInt32(k)
            } else {
                storePc(i)
                load(v, JT.ANY)
                rt("toInt32O", "($OBJ)I")
            }
        }
        mv.visitInsn(IMUL)
        if (!ints) mv.visitInsn(I2D)
        done(i, intKind)
    }

    /**
     * A binary operator with at least one number operand, as the baseline compiles it (Gen.emitBinary): bitwise
     * operators on two numbers on ToInt32 ints, comparisons of two ints on ints, the rest on doubles or through the
     * mixed helpers. False when neither operand is a number (the generic code then).
     */
    private fun binary(i: Inst): Boolean {
        val op = i.op
        val l = i.inputs[0]
        val r = i.inputs[1]
        val kl = kindOf(l)
        val kr = kindOf(r)
        val cls = JT.binaryClass(op, kl, kr)
        if (cls == JT.GENERIC) {
            if (!JT.isCompare(op)) return false
            compareAny(i)
            return true
        }
        if (i.kind == JT.INT && (JsIr.intArith(op) || i.wraps)) {
            intBinary(i)
            return true
        }
        val result = JT.binaryResult(op, cls, intKind)
        if (JT.isBitwise(op) && cls == JT.NN && ints) {
            load(l, kl)
            toInt32(kl)
            load(r, kr)
            toInt32(kr)
            // the JVM masks shift counts to 5 bits, as JS does
            when (op) {
                Op.BAND -> mv.visitInsn(IAND)
                Op.BOR -> mv.visitInsn(IOR)
                Op.BXOR -> mv.visitInsn(IXOR)
                Op.SHL -> mv.visitInsn(ISHL)
                Op.SAR -> mv.visitInsn(ISHR)
                else -> {
                    // >>>: the uint32 as a double
                    mv.visitInsn(IUSHR)
                    mv.visitInsn(I2L)
                    mv.visitLdcInsn(0xFFFFFFFFL)
                    mv.visitInsn(LAND)
                    mv.visitInsn(L2D)
                }
            }
            done(i, result)
            return true
        }
        if (JT.isCompare(op) && kl == JT.INT && kr == JT.INT) {
            load(l, JT.INT)
            load(r, JT.INT)
            compareInts(op)
            done(i, JT.BOOL)
            return true
        }
        val base = when (op) {
            Op.ADD -> "add"; Op.SUB -> "sub"; Op.MUL -> "mul"; Op.DIV -> "div"; Op.MOD -> "mod"; Op.EXP -> "exp"
            Op.BAND -> "band"; Op.BOR -> "bor"; Op.BXOR -> "bxor"; Op.SHL -> "shl"; Op.SAR -> "sar"; Op.SHR -> "shr"
            Op.LT -> "lt"; Op.GT -> "gt"; Op.LE -> "le"; Op.GE -> "ge"; Op.EQ -> "eq"; Op.NE -> "ne"
            Op.SEQ -> "seq"; else -> "sne"
        }
        // the helpers of the bitwise operators (but >>>) return the int32
        val intResult = JT.isBitwise(op) && op != Op.SHR
        val ret = when {
            JT.isCompare(op) -> "Z"
            op == Op.ADD && cls != JT.NN -> OBJ
            intResult -> "I"
            else -> "D"
        }
        when (cls) {
            JT.NN -> {
                load(l, JT.NUM)
                if (op != Op.EXP) load(r, JT.NUM)
                when (op) {
                    Op.ADD -> mv.visitInsn(DADD)
                    Op.SUB -> mv.visitInsn(DSUB)
                    Op.MUL -> mv.visitInsn(DMUL)
                    Op.DIV -> mv.visitInsn(DDIV)
                    Op.MOD -> mv.visitInsn(DREM) // fmod: the sign of the dividend, as JS %
                    Op.EXP -> power(r)
                    // bitwise ones without INT
                    else -> if (JT.isCompare(op)) compareDoubles(op) else rt(base + "DD", "(DD)D")
                }
            }
            JT.NA -> {
                storePc(i)
                load(l, JT.NUM)
                load(r, JT.ANY)
                if (JT.isCompare(op)) compareMixed(op, base, numLeft = true) else rt(base + "DA", "(D$OBJ)$ret")
            }
            else -> {
                storePc(i)
                load(l, JT.ANY)
                load(r, JT.NUM)
                if (JT.isCompare(op)) compareMixed(op, base, numLeft = false) else rt(base + "AD", "(${OBJ}D)$ret")
            }
        }
        if (intResult && cls != JT.NN && result == JT.NUM) mv.visitInsn(I2D)
        done(i, result)
        return true
    }

    private fun long(x: Long) = if (x == 0L) mv.visitInsn(LCONST_0) else if (x == 1L) mv.visitInsn(LCONST_1) else mv.visitLdcInsn(x)

    /** The low 64 bits of [v], a BigInt held as an object. */
    private fun bigBits(v: Value) {
        if (v is Const) return long((v.value as dev.mooner.neonjs.runtime.JSBigInt).toLong())
        load(v, JT.ANY)
        mv.visitTypeInsn(CHECKCAST, "dev/mooner/neonjs/runtime/JSBigInt")
        mv.visitMethodInsn(INVOKEVIRTUAL, "dev/mooner/neonjs/runtime/JSBigInt", "toLong", "()J", false)
    }

    /** BigInts of 64 bits ([BigWords]). */
    private fun bigWords(i: Inst) {
        val v = i.inputs[0]
        // (as they are held)
        fun bits(k: Int) = load(i.inputs[k], kindOf(i.inputs[k]).also { if (it != JT.S64 && it != JT.U64) throw JitBailout("no BigInt of 64 bits") })
        when (i.op) {
            JsIr.BIG_BITS -> {
                bigBits(v)
                return done(i, i.kind)
            }
            JsIr.BIG_INT -> {
                if (kindOf(v) != JT.INT) throw JitBailout("no int for a BigInt")
                load(v, JT.INT)
                mv.visitInsn(I2L)
                return done(i, JT.S64)
            }
            JsIr.BIG_BOX -> {
                bits(0)
                box(kindOf(v))
                return done(i, JT.ANY)
            }
            JsIr.BIG_NUMBER -> {
                bits(0)
                if (kindOf(v) == JT.S64) mv.visitInsn(L2D) else rt("unsignedNumber", "(J)D")
                return done(i, JT.NUM)
            }
            JsIr.BIG_COMPARE -> {
                val order = i.b == 1 && i.a != Op.EQ && i.a != Op.NE && i.a != Op.SEQ && i.a != Op.SNE
                for (k in 0..1) {
                    if (k == 1 && i.c == 1) long(0) else bits(k)
                    if (order) {
                        long(Long.MIN_VALUE)
                        mv.visitInsn(LXOR)
                    }
                }
                mv.visitInsn(LCMP)
                val yes = Label()
                val end = Label()
                mv.visitJumpInsn(when (i.a) {
                    Op.LT -> IFLT
                    Op.LE -> IFLE
                    Op.GT -> IFGT
                    Op.GE -> IFGE
                    Op.EQ, Op.SEQ -> IFEQ
                    else -> IFNE
                }, yes)
                iconst(0)
                mv.visitJumpInsn(GOTO, end)
                mv.visitLabel(yes)
                iconst(1)
                mv.visitLabel(end)
                return done(i, JT.BOOL)
            }
        }
        val n = i.c
        when (i.a) {
            Op.SHL, Op.SAR, Op.SHR -> if (n >= 64 && i.a != Op.SAR) long(0) else {
                bits(0)
                iconst(minOf(n, 63))
                mv.visitInsn(if (i.a == Op.SHL) LSHL else if (i.a == Op.SAR) LSHR else LUSHR)
            }
            JsIr.BIG_UNSIGNED -> {
                bits(0)
                if (n < 64) {
                    long((1L shl n) - 1)
                    mv.visitInsn(LAND)
                }
            }
            JsIr.BIG_SIGNED -> {
                bits(0)
                if (n < 64) for (shift in intArrayOf(LSHL, LSHR)) {
                    iconst(64 - n)
                    mv.visitInsn(shift)
                }
            }
            else -> {
                bits(0)
                when (i.a) {
                    JsIr.BIG_COPY -> {}
                    Op.NEG -> mv.visitInsn(LNEG)
                    Op.BNOT -> long(-1)
                    Op.INC, Op.DEC -> long(1)
                    else -> bits(1)
                }
                when (i.a) {
                    JsIr.BIG_COPY, Op.NEG -> {}
                    Op.ADD, Op.INC -> mv.visitInsn(LADD)
                    Op.SUB, Op.DEC -> mv.visitInsn(LSUB)
                    Op.MUL -> mv.visitInsn(LMUL)
                    Op.BAND -> mv.visitInsn(LAND)
                    Op.BOR -> mv.visitInsn(LOR)
                    Op.BXOR, Op.BNOT -> mv.visitInsn(LXOR)
                    Op.DIV, Op.MOD -> if (n == 0) mv.visitInsn(if (i.a == Op.DIV) LDIV else LREM)
                        else rt(if (i.a == Op.DIV) "quotientUnsigned" else "restUnsigned", "(JJ)J")
                    else -> throw JitBailout("no operator of longs: ${i.a}")
                }
            }
        }
        done(i, i.kind)
    }

    /** `new` in place: CTOR_PROTO, CHECK_PLAN and NEW_INSTANCE, and DATA. */
    private fun newInstance(i: Inst) {
        fun data(k: Int) {
            mv.visitVarInsn(ALOAD, dataLocal)
            iconst(k)
            mv.visitInsn(AALOAD)
        }
        if (i.op == JsIr.DATA) {
            data(i.a)
            return done(i, JT.ANY)
        }
        if (i.op == JsIr.NEW_INSTANCE) {
            mv.visitTypeInsn(NEW, JSOBJECT)
            mv.visitInsn(DUP)
            load(i.inputs[0], JT.ANY)
            mv.visitTypeInsn(CHECKCAST, JSOBJECT)
            mv.visitMethodInsn(INVOKESPECIAL, JSOBJECT, "<init>", "(L$JSOBJECT;)V", false)
            return done(i, JT.ANY)
        }
        // (the closure is checked already, not where a check moved before a loop without the other)
        val l = Label()
        val type = if (i.op == JsIr.CHECK_PLAN) "dev/mooner/neonjs/vm/JSClosure" else JSOBJECT
        load(i.inputs[0], JT.ANY)
        mv.visitTypeInsn(INSTANCEOF, type)
        mv.visitJumpInsn(IFEQ, l)
        load(i.inputs[0], JT.ANY)
        mv.visitTypeInsn(CHECKCAST, type)
        if (i.op == JsIr.CHECK_PLAN) {
            mv.visitFieldInsn(GETFIELD, type, "instancePlan", "Ldev/mooner/neonjs/vm/InstancePlan;")
            data(i.a)
            mv.visitJumpInsn(IF_ACMPNE, l)
            exits.add(specExit(l, i))
            return
        }
        val fn = temp()
        val proto = temp()
        mv.visitVarInsn(ASTORE, fn)
        mv.visitVarInsn(ALOAD, fn)
        mv.visitFieldInsn(GETFIELD, PMAP, "shape", SHAPE_D)
        data(i.a)
        mv.visitJumpInsn(IF_ACMPNE, l)
        mv.visitVarInsn(ALOAD, fn)
        getSlot(i.b)
        mv.visitVarInsn(ASTORE, proto)
        // (no object: one not made yet, PropertyMap.LAZY)
        mv.visitVarInsn(ALOAD, proto)
        mv.visitTypeInsn(INSTANCEOF, JSOBJECT)
        mv.visitJumpInsn(IFEQ, l)
        mv.visitVarInsn(ALOAD, proto)
        mv.visitTypeInsn(CHECKCAST, JSOBJECT)
        mv.visitFieldInsn(GETFIELD, JSOBJECT, "childShapes", OBJ)
        data(i.c)
        mv.visitJumpInsn(IF_ACMPNE, l)
        mv.visitVarInsn(ALOAD, proto)
        done(i, JT.ANY)
        exits.add(specExit(l, i))
    }

    /** To [exit] unless the object (or null) in local [h] and its prototypes are of the shapes in data [c]; [h] is changed. */
    private fun chainCheck(h: Int, c: Int, exit: Label) {
        val chain = g.data[c] as Array<*>
        val t = temp()
        for (k in chain.indices) {
            if (k > 0) {
                mv.visitVarInsn(ALOAD, h)
                mv.visitFieldInsn(GETFIELD, JSOBJECT, "proto", "L$JSOBJECT;")
                mv.visitVarInsn(ASTORE, h)
            }
            mv.visitVarInsn(ALOAD, h)
            mv.visitJumpInsn(IFNULL, exit)
            mv.visitVarInsn(ALOAD, dataLocal)
            iconst(c)
            mv.visitInsn(AALOAD)
            mv.visitTypeInsn(CHECKCAST, "[Ljava/lang/Object;")
            iconst(k)
            mv.visitInsn(AALOAD)
            mv.visitVarInsn(ASTORE, t)
            shapeCheckWith(h, t, exit)
        }
    }

    /** INSTANCE_OF: the value's own prototype compared here, those after it by a call. */
    private fun instanceOf(i: Inst) {
        val l = Label()
        val end = Label()
        val no = Label()
        val yes = Label()
        val p = temp()
        load(i.inputs[1], JT.ANY)
        mv.visitVarInsn(ASTORE, p)
        mv.visitVarInsn(ALOAD, p)
        mv.visitTypeInsn(INSTANCEOF, JSOBJECT)
        mv.visitJumpInsn(IFEQ, l)
        val x = temp()
        load(i.inputs[0], JT.ANY)
        mv.visitTypeInsn(INSTANCEOF, JSOBJECT)
        mv.visitJumpInsn(IFEQ, no)
        load(i.inputs[0], JT.ANY)
        mv.visitTypeInsn(CHECKCAST, JSOBJECT)
        mv.visitVarInsn(ASTORE, x)
        mv.visitVarInsn(ALOAD, x)
        if (i.a == 0) mv.visitFieldInsn(GETFIELD, JSOBJECT, "proto", "L$JSOBJECT;")
        mv.visitVarInsn(ALOAD, p)
        mv.visitJumpInsn(IF_ACMPEQ, yes)
        mv.visitVarInsn(ALOAD, x)
        mv.visitVarInsn(ALOAD, p)
        rt("inPrototypes", "(L$JSOBJECT;$OBJ)I")
        val r = temp()
        mv.visitInsn(DUP)
        mv.visitVarInsn(ISTORE, r)
        mv.visitJumpInsn(IFLT, l)
        mv.visitVarInsn(ILOAD, r)
        mv.visitJumpInsn(GOTO, end)
        mv.visitLabel(yes)
        mv.visitInsn(ICONST_1)
        mv.visitJumpInsn(GOTO, end)
        mv.visitLabel(no)
        mv.visitInsn(ICONST_0)
        mv.visitLabel(end)
        done(i, JT.BOOL)
        exits.add(specExit(l, i))
    }

    /** CHECK_SHAPE, CHECK_CHAIN and CHECK_ABSENT. */
    private fun checkShapes(i: Inst) {
        val l = Label()
        val o = temp()
        if (i.op != JsIr.CHECK_CHAIN) {
            receiver(i, o, l)
            if (i.op == JsIr.CHECK_ABSENT && i.c >= 0 && i.known and KnownShapes.CHAIN == 0) {
                mv.visitVarInsn(ALOAD, o)
                mv.visitFieldInsn(GETFIELD, JSOBJECT, "proto", "L$JSOBJECT;")
                mv.visitVarInsn(ASTORE, o)
                chainCheck(o, i.c, l)
            }
        } else {
            load(i.inputs[0], JT.ANY)
            mv.visitTypeInsn(CHECKCAST, JSOBJECT)
            mv.visitVarInsn(ASTORE, o)
            chainCheck(o, i.a, l)
        }
        exits.add(specExit(l, i))
    }

    /** ADD_SLOT, and a run of them as one (ADD_SLOTS). */
    private fun addSlot(i: Inst) {
        val op = i.op
            // the receiver's shape and its prototypes' as the cache saw them, an extensible object (PropCache.put's
            // ADD case), then what PropertyMap.addTransition does: the value, then the shape (a run's: all values, then
            // the last shape)
            val l = Label()
            val o = temp()
            receiver(i, o, l)
            if (i.known and KnownShapes.EXTENSIBLE == 0) {
                mv.visitVarInsn(ALOAD, o)
                mv.visitFieldInsn(GETFIELD, PMAP, "special", "I")
                iconst(JSObject.NOT_EXTENSIBLE)
                mv.visitInsn(IAND)
                mv.visitJumpInsn(IFNE, l)
            }
            if (i.c >= 0 && i.known and KnownShapes.CHAIN == 0) {
                val h = temp()
                mv.visitVarInsn(ALOAD, o)
                mv.visitFieldInsn(GETFIELD, "dev/mooner/neonjs/runtime/JSObject", "proto", "Ldev/mooner/neonjs/runtime/JSObject;")
                mv.visitVarInsn(ASTORE, h)
                chainCheck(h, i.c, l)
            }
            val first = (g.data[i.b] as Shape).size - (i.inputs.size - 1)
            if (op == JsIr.ADD_SLOT && first >= PropertyMap.INLINE) {
                mv.visitVarInsn(ALOAD, o)
                shape(i.b)
                load(i.inputs[1], JT.ANY)
                rt("addSlot", "(Ldev/mooner/neonjs/runtime/JSObject;Ldev/mooner/neonjs/runtime/Shape;$OBJ)V")
            } else {
                // (a run starts from an object without properties: it has no array yet)
                val n = i.inputs.size - 1
                for (k in 0 until minOf(n, PropertyMap.INLINE - first)) {
                    mv.visitVarInsn(ALOAD, o)
                    load(i.inputs[1 + k], JT.ANY)
                    mv.visitFieldInsn(PUTFIELD, PMAP, "s${first + k}", OBJ)
                }
                if (first + n > PropertyMap.INLINE) {
                    mv.visitVarInsn(ALOAD, o)
                    iconst(n - PropertyMap.INLINE)
                    mv.visitTypeInsn(ANEWARRAY, "java/lang/Object")
                    for (k in PropertyMap.INLINE until n) {
                        mv.visitInsn(DUP)
                        iconst(k - PropertyMap.INLINE)
                        load(i.inputs[1 + k], JT.ANY)
                        mv.visitInsn(AASTORE)
                    }
                    mv.visitFieldInsn(PUTFIELD, PMAP, "more", CONSTS_D)
                }
                mv.visitVarInsn(ALOAD, o)
                shape(i.b)
                mv.visitFieldInsn(PUTFIELD, PMAP, "shape", SHAPE_D)
            }
            if (i.state != null) exits.add(specExit(l, i))
    }

    /** A host object's member read or called in place (JsIr.HOST_METHOD, HOST_CALL, HOST_GET). */
    private fun hostInst(i: Inst) {
        when (i.op) {
            JsIr.HOST_CALL -> hostCall(i)
            JsIr.HOST_GET -> hostGet(i)
            else -> {
                // JitRt.hostMethod: the bound method, or null (to the exit) for another receiver
                val l = Label()
                val m = temp()
                load(i.inputs[0], JT.ANY)
                mv.visitVarInsn(ALOAD, dataLocal)
                iconst(i.a)
                mv.visitInsn(AALOAD)
                rt("hostMethod", "($OBJ$OBJ)$OBJ")
                mv.visitVarInsn(ASTORE, m)
                mv.visitVarInsn(ALOAD, m)
                mv.visitJumpInsn(IFNULL, l)
                mv.visitVarInsn(ALOAD, m)
                done(i, JT.ANY)
                exits.add(specExit(l, i))
            }
        }
    }

    /**
     * HOST_CALL: the method's invoker called here (HostInvoker.call, its receiver's class profiled at this very
     * instruction, so the JVM inlines the invoker and the host method into the loop), where the method has one that
     * has run and it takes the arguments; else the call as any other makes it.
     */
    private fun hostCall(i: Inst) {
        val n = i.a
        storePc(i)
        val fn = temp()
        val thisV = temp()
        val inv = temp()
        val r = temp()
        val args = IntArray(n) { temp() }
        load(i.inputs[0], JT.ANY)
        mv.visitVarInsn(ASTORE, fn)
        load(i.inputs[1], JT.ANY)
        mv.visitVarInsn(ASTORE, thisV)
        for (k in 0 until n) {
            load(i.inputs[2 + k], JT.ANY)
            mv.visitVarInsn(ASTORE, args[k])
        }
        val slow = Label()
        val end = Label()
        mv.visitVarInsn(ALOAD, fn)
        frame()
        iconst(i.pc)
        rt(if (inInlinedBody) "ihostInvoker" else "hostInvoker", "($OBJ${FRAME_D}I)$OBJ")
        mv.visitVarInsn(ASTORE, inv)
        mv.visitVarInsn(ALOAD, inv)
        mv.visitJumpInsn(IFNULL, slow)
        mv.visitVarInsn(ALOAD, inv)
        mv.visitTypeInsn(CHECKCAST, HOST_INVOKER)
        // (the function is a HostMethodFunction: hostInvoker gave an invoker)
        mv.visitVarInsn(ALOAD, fn)
        mv.visitTypeInsn(CHECKCAST, HOST_METHOD_FN)
        mv.visitFieldInsn(GETFIELD, HOST_METHOD_FN, "bridge", "L$HOST_BRIDGE;")
        mv.visitVarInsn(ALOAD, fn)
        mv.visitTypeInsn(CHECKCAST, HOST_METHOD_FN)
        mv.visitFieldInsn(GETFIELD, HOST_METHOD_FN, "target", OBJ)
        if (n == 0) mv.visitFieldInsn(GETSTATIC, JITRT, "NO_ARGS", CONSTS_D)
        else {
            iconst(n)
            mv.visitTypeInsn(ANEWARRAY, "java/lang/Object")
            for (k in 0 until n) {
                mv.visitInsn(DUP)
                iconst(k)
                mv.visitVarInsn(ALOAD, args[k])
                mv.visitInsn(AASTORE)
            }
        }
        mv.visitMethodInsn(INVOKEVIRTUAL, HOST_INVOKER, "call", "($OBJ$OBJ$CONSTS_D)$OBJ", false)
        mv.visitVarInsn(ASTORE, r)
        mv.visitVarInsn(ALOAD, r)
        mv.visitFieldInsn(GETSTATIC, HOST_INVOKER, "NOT_APPLICABLE", OBJ)
        mv.visitJumpInsn(IF_ACMPNE, end)
        mv.visitLabel(slow)
        mv.visitVarInsn(ALOAD, fn)
        mv.visitVarInsn(ALOAD, thisV)
        for (k in 0 until n) mv.visitVarInsn(ALOAD, args[k])
        if (!emitHelper(Op.CALL, i.pc, n, 0, 0)) throw JitBailout("no code for a call")
        mv.visitVarInsn(ASTORE, r)
        mv.visitLabel(end)
        mv.visitVarInsn(ALOAD, r)
        done(i, JT.ANY)
    }

    /** HOST_GET: the member's invoker called here, as [hostCall] calls a method's; else the GET_PROP's own read. */
    private fun hostGet(i: Inst) {
        storePc(i)
        val o = temp()
        val inv = temp()
        val r = temp()
        val slow = Label()
        val end = Label()
        load(i.inputs[0], JT.ANY)
        mv.visitVarInsn(ASTORE, o)
        mv.visitVarInsn(ALOAD, o)
        mv.visitVarInsn(ALOAD, dataLocal)
        iconst(i.b)
        mv.visitInsn(AALOAD)
        rt("hostReader", "($OBJ$OBJ)$OBJ")
        mv.visitVarInsn(ASTORE, inv)
        mv.visitVarInsn(ALOAD, inv)
        mv.visitJumpInsn(IFNULL, slow)
        mv.visitVarInsn(ALOAD, inv)
        mv.visitTypeInsn(CHECKCAST, HOST_INVOKER)
        // (the receiver is a HostObject: hostReader gave an invoker)
        mv.visitVarInsn(ALOAD, o)
        mv.visitTypeInsn(CHECKCAST, HOST_OBJECT)
        mv.visitFieldInsn(GETFIELD, HOST_OBJECT, "bridge", "L$HOST_BRIDGE;")
        mv.visitVarInsn(ALOAD, o)
        mv.visitTypeInsn(CHECKCAST, HOST_OBJECT)
        mv.visitFieldInsn(GETFIELD, HOST_OBJECT, "target", OBJ)
        mv.visitFieldInsn(GETSTATIC, JITRT, "NO_ARGS", CONSTS_D)
        mv.visitMethodInsn(INVOKEVIRTUAL, HOST_INVOKER, "call", "($OBJ$OBJ$CONSTS_D)$OBJ", false)
        mv.visitVarInsn(ASTORE, r)
        mv.visitVarInsn(ALOAD, r)
        mv.visitFieldInsn(GETSTATIC, HOST_INVOKER, "NOT_APPLICABLE", OBJ)
        mv.visitJumpInsn(IF_ACMPNE, end)
        mv.visitLabel(slow)
        mv.visitVarInsn(ALOAD, o)
        if (!emitHelper(Op.GET_PROP, i.pc, i.a, 0, 0)) throw JitBailout("no code for a property read")
        mv.visitVarInsn(ASTORE, r)
        mv.visitLabel(end)
        mv.visitVarInsn(ALOAD, r)
        done(i, JT.ANY)
    }

    /**
     * ARRAY_PUSH of a builtin's bytecode ([HostedSite]): its result, an array that only this code has and only pushes
     * to, so its length is that of its elements; in place where there is room.
     */
    private fun hostedPush(i: Inst) {
        val slow = Label()
        val end = Label()
        val arr = temp()
        val data = temp()
        val n = temp()
        load(i.inputs[0], JT.ANY)
        mv.visitTypeInsn(CHECKCAST, ARRAY)
        mv.visitInsn(DUP)
        mv.visitVarInsn(ASTORE, arr)
        val number = JT.isNum(kindOf(i.inputs[1])) && i.inputs[1] !is Const
        mv.visitFieldInsn(GETFIELD, ARRAY, if (number) "nums" else "elems", if (number) "[D" else CONSTS_D)
        mv.visitInsn(DUP)
        mv.visitVarInsn(ASTORE, data)
        if (number) {
            mv.visitJumpInsn(IFNULL, slow)
            mv.visitVarInsn(ALOAD, data)
        }
        mv.visitInsn(ARRAYLENGTH)
        mv.visitVarInsn(ALOAD, arr)
        mv.visitFieldInsn(GETFIELD, ARRAY, "denseLen", "I")
        mv.visitInsn(DUP)
        mv.visitVarInsn(ISTORE, n)
        mv.visitJumpInsn(IF_ICMPLE, slow)
        mv.visitVarInsn(ALOAD, data)
        mv.visitVarInsn(ILOAD, n)
        load(i.inputs[1], if (number) JT.NUM else JT.ANY)
        mv.visitInsn(if (number) DASTORE else AASTORE)
        mv.visitIincInsn(n, 1)
        mv.visitVarInsn(ALOAD, arr)
        mv.visitVarInsn(ILOAD, n)
        mv.visitFieldInsn(PUTFIELD, ARRAY, "denseLen", "I")
        mv.visitVarInsn(ALOAD, arr)
        mv.visitVarInsn(ILOAD, n)
        mv.visitInsn(I2L)
        mv.visitFieldInsn(PUTFIELD, ARRAY, "length", "J")
        mv.visitJumpInsn(GOTO, end)
        mv.visitLabel(slow)
        mv.visitVarInsn(ALOAD, arr)
        load(i.inputs[1], if (number) JT.NUM else JT.ANY)
        if (number) rt("arrayPush", "(${OBJ}D)$OBJ") else rt("arrayPush", "($OBJ$OBJ)$OBJ")
        mv.visitInsn(POP)
        mv.visitLabel(end)
        mv.visitVarInsn(ALOAD, arr)
        done(i, JT.ANY)
    }

    /**
     * The GET_ELEMs with a number key whose only use is the number check right after them (and that check's exit, which
     * leaves with the element on the stack): the check reads the element, unboxed ([elemNumber]).
     */
    private val elemsAsNumbers: Set<Inst> by lazy(LazyThreadSafetyMode.NONE) {
        readByNextOnly { e, c ->
            (c.op == JsIr.CHECK_NUMBER || c.op == JsIr.CHECK_INT32) && c.state != null && e.op == Op.GET_ELEM && JT.isNum(kindOf(e.inputs[1]))
        }
    }

    /** The builtins' calls whose result only the number check right after them takes, which can come without a box ([directNumber]). */
    private val resultsAsNumbers: Set<Inst> by lazy(LazyThreadSafetyMode.NONE) {
        readByNextOnly { e, c ->
            (c.op == JsIr.CHECK_NUMBER || c.op == JsIr.CHECK_INT32) && c.state != null && e.op == JsIr.DIRECT && Direct.givesNumber(Direct.entries[e.a].id)
        }
    }

    /** DIRECT [e] and the number check [c] of its result as one: what gives no number leaves before the call, nothing done. */
    private fun directNumber(e: Inst, c: Inst) {
        val ok = Label()
        val d = if (Direct.entries[e.a].id == Direct.ARRAY_POP) pop(e, c) else tempD().also {
            load(e.inputs[0], JT.ANY)
            mv.visitTypeInsn(CHECKCAST, ARRAY)
            for (k in 1 until e.inputs.size) load(e.inputs[k], JT.NUM)
            numberOf(e, it)
        }
        if (c.op == JsIr.CHECK_NUMBER) {
            mv.visitVarInsn(DLOAD, d)
            return done(c, JT.NUM)
        }
        val other = Label()
        mv.visitVarInsn(DLOAD, d)
        rt("isInt32", "(D)Z")
        mv.visitJumpInsn(IFNE, ok)
        mv.visitVarInsn(DLOAD, d)
        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false)
        done(e, JT.ANY)
        mv.visitJumpInsn(GOTO, other)
        exits.add(specExit(other, c))
        mv.visitLabel(ok)
        mv.visitVarInsn(DLOAD, d)
        mv.visitInsn(D2I)
        done(c, JT.INT)
    }

    /** The instructions that only the one after them reads (its input, and its exit's state), where the two [match]. */
    private inline fun readByNextOnly(match: (Inst, Inst) -> Boolean): Set<Inst> {
        val found = HashMap<Value, Inst>()
        for (b in g.blocks) for (k in 1 until b.insts.size) {
            val c = b.insts[k]
            val e = b.insts[k - 1]
            if (c.inputs.isNotEmpty() && c.inputs[0] === e && match(e, c)) found[e] = c
        }
        if (found.isNotEmpty()) for (b in g.blocks) {
            for (p in b.phis) p.inputs.forEach { found.remove(it) }
            b.entryRegs?.forEach { found.remove(it) }
            b.site?.values()?.forEach { found.remove(it) }
            for (i in b.insts) {
                for (v in i.inputs) if (found[v] !== i) found.remove(v)
                i.state?.let { s ->
                    for (v in s.values) if (found[v] !== i) found.remove(v)
                    s.site?.values()?.forEach { found.remove(it) }
                }
            }
        }
        return found.keys.mapTo(HashSet()) { it as Inst }
    }

    /**
     * GET_ELEM [e] and the number check [c] of its value as one: a number element of a typed array or of an array's
     * dense part is read without a box (JitRt.elemOrMissI and the like); for anything else the [[Get]] as it is, its
     * value then checked: [e]'s local holds it where the check exits, and only there.
     */
    private fun elemNumber(e: Inst, c: Inst) {
        storePc(e)
        val key = kindOf(e.inputs[1])
        val o = temp()
        val k = if (key == JT.INT) temp() else tempD()
        val d = tempD()
        val have = Label()
        val exit = Label()
        load(e.inputs[0], JT.ANY)
        mv.visitVarInsn(ASTORE, o)
        load(e.inputs[1], key)
        mv.visitVarInsn(if (key == JT.INT) ISTORE else DSTORE, k)
        fun operands() {
            mv.visitVarInsn(ALOAD, o)
            mv.visitVarInsn(if (key == JT.INT) ILOAD else DLOAD, k)
        }
        operands()
        rt(if (key == JT.INT) "elemOrMissI" else "elemOrMissD", if (key == JT.INT) "(${OBJ}I)D" else "(${OBJ}D)D")
        mv.visitVarInsn(DSTORE, d)
        mv.visitVarInsn(DLOAD, d)
        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "doubleToRawLongBits", "(D)J", false)
        mv.visitLdcInsn(dev.mooner.neonjs.jit.JitRt.ELEM_MISS)
        mv.visitInsn(LCMP)
        mv.visitJumpInsn(IFNE, have)
        operands()
        frame()
        if (key == JT.INT) rt("getElemI", "(${OBJ}I$FRAME_D)$OBJ") else rt("getElemD", "(${OBJ}D$FRAME_D)$OBJ")
        done(e, JT.ANY)
        load(e, JT.ANY)
        mv.visitTypeInsn(INSTANCEOF, "java/lang/Double")
        mv.visitJumpInsn(IFEQ, exit)
        load(e, JT.ANY)
        unboxNum()
        mv.visitVarInsn(DSTORE, d)
        mv.visitLabel(have)
        if (c.op == JsIr.CHECK_INT32) {
            val int = Label()
            mv.visitVarInsn(DLOAD, d)
            rt("isInt32", "(D)Z")
            mv.visitJumpInsn(IFNE, int)
            mv.visitVarInsn(DLOAD, d)
            mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false)
            done(e, JT.ANY)
            mv.visitJumpInsn(GOTO, exit)
            mv.visitLabel(int)
            mv.visitVarInsn(DLOAD, d)
            mv.visitInsn(D2I)
            done(c, JT.INT)
        } else {
            mv.visitVarInsn(DLOAD, d)
            done(c, JT.NUM)
        }
        exits.add(specExit(exit, c))
    }

    /** What the strings this activation appends to in place belong to ([Appends]). */
    private var owner = -1

    /** An ADD marked by [Appends]. */
    private fun append(i: Inst): Boolean {
        if (i.op != Op.ADD || i.c != JsIr.APPENDS) return false
        storePc(i)
        load(i.inputs[0], JT.ANY)
        load(i.inputs[1], JT.ANY)
        mv.visitVarInsn(ALOAD, owner)
        rt("append", "($OBJ$OBJ$OBJ)$OBJ")
        done(i, JT.ANY)
        return true
    }

    /** PUT_ELEM of a number, its result [stored]: an array's dense element that is there written in place, the helper otherwise. */
    private fun putNumber(i: Inst, key: Byte, value: Byte, stored: Byte) {
        storePc(i)
        val slow = Label()
        val end = Label()
        if (key == JT.INT) {
            val o = temp()
            val k = temp()
            load(i.inputs[0], JT.ANY)
            mv.visitVarInsn(ASTORE, o)
            load(i.inputs[1], JT.INT)
            mv.visitVarInsn(ISTORE, k)
            val a = denseIndex(o, k, slow)
            val d = temp()
            val n = temp()
            val boxed = Label()
            mv.visitVarInsn(ALOAD, a)
            mv.visitFieldInsn(GETFIELD, ARRAY, "nums", "[D")
            mv.visitInsn(DUP)
            mv.visitVarInsn(ASTORE, n)
            mv.visitJumpInsn(IFNULL, boxed)
            mv.visitVarInsn(ALOAD, n)
            mv.visitVarInsn(ILOAD, k)
            load(i.inputs[2], JT.NUM)
            mv.visitInsn(DASTORE)
            load(i.inputs[2], stored)
            mv.visitJumpInsn(GOTO, end)
            mv.visitLabel(boxed)
            mv.visitVarInsn(ALOAD, a)
            mv.visitFieldInsn(GETFIELD, ARRAY, "elems", CONSTS_D)
            mv.visitVarInsn(ASTORE, d)
            mv.visitVarInsn(ALOAD, d)
            mv.visitVarInsn(ILOAD, k)
            mv.visitInsn(AALOAD)
            mv.visitFieldInsn(GETSTATIC, HOLE, "INSTANCE", "L$HOLE;")
            mv.visitJumpInsn(IF_ACMPEQ, slow)
            mv.visitVarInsn(ALOAD, d)
            mv.visitVarInsn(ILOAD, k)
            load(i.inputs[2], JT.ANY)
            mv.visitInsn(AASTORE)
            load(i.inputs[2], stored)
            mv.visitJumpInsn(GOTO, end)
        }
        mv.visitLabel(slow)
        load(i.inputs[0], JT.ANY)
        load(i.inputs[1], key)
        load(i.inputs[2], value)
        frame()
        val k = if (key == JT.INT) "I" else "D"
        val v = if (stored == JT.INT) "I" else "D"
        rt("storeElem$k$v", "($OBJ$k$v$FRAME_D)$v")
        mv.visitLabel(end)
        done(i, stored)
    }

    /** Jumps to [out] where the array in local [a] has its elements unboxed (JSArray.nums). */
    private fun ifUnboxed(a: Int, out: Label) {
        mv.visitVarInsn(ALOAD, a)
        mv.visitFieldInsn(GETFIELD, ARRAY, "nums", "[D")
        mv.visitJumpInsn(IFNONNULL, out)
    }

    /**
     * The array in local [o] (a JSArray) with int [k] (local) within its dense elements (a sparse one has none), in a new
     * local; anything else jumps to [slow].
     */
    private fun denseIndex(o: Int, k: Int, slow: Label): Int {
        mv.visitVarInsn(ALOAD, o)
        mv.visitTypeInsn(INSTANCEOF, ARRAY)
        mv.visitJumpInsn(IFEQ, slow)
        val a = temp()
        mv.visitVarInsn(ALOAD, o)
        mv.visitTypeInsn(CHECKCAST, ARRAY)
        mv.visitVarInsn(ASTORE, a)
        mv.visitVarInsn(ILOAD, k)
        mv.visitJumpInsn(IFLT, slow)
        mv.visitVarInsn(ILOAD, k)
        mv.visitVarInsn(ALOAD, a)
        mv.visitFieldInsn(GETFIELD, ARRAY, "denseLen", "I")
        mv.visitJumpInsn(IF_ICMPGE, slow)
        return a
    }

    // ------------------------------------------------------------------ elements in place (JsIr.ELEM_OBJ...)

    /** The Java array that holds elements of [form], as a type's internal name. */
    private fun dataType(form: Int): String = when {
        form == ElemForm.NUMS -> "[D"
        ElemForm.isArray(form) -> CONSTS_D
        !ElemForm.isNative(form) -> "[B"
        else -> when (ElemForm.code(form)) {
            ElemForm.FLOAT64 -> "[D"
            ElemForm.FLOAT32 -> "[F"
            ElemForm.BIGINT64, ElemForm.BIGUINT64 -> "[J"
            ElemForm.INT32, ElemForm.UINT32 -> "[I"
            else -> "[S"
        }
    }

    private fun elements(i: Inst) {
        val exit = Label()
        val form = i.a
        val typed = !ElemForm.isArray(form)
        when (i.op) {
            JsIr.DENSE_LEN, JsIr.ELEM_NUMS -> {
                load(i.inputs[0], JT.ANY)
                mv.visitTypeInsn(CHECKCAST, ARRAY)
                if (i.op == JsIr.DENSE_LEN) {
                    mv.visitFieldInsn(GETFIELD, ARRAY, "denseLen", "I")
                    return done(i, JT.INT)
                }
                if (i.known == 1) {
                    val have = Label()
                    val a = temp()
                    val n = temp()
                    mv.visitVarInsn(ASTORE, a)
                    mv.visitVarInsn(ALOAD, a)
                    mv.visitFieldInsn(GETFIELD, ARRAY, "nums", "[D")
                    mv.visitVarInsn(ASTORE, n)
                    mv.visitVarInsn(ALOAD, n)
                    mv.visitJumpInsn(IFNONNULL, have)
                    mv.visitVarInsn(ALOAD, a)
                    mv.visitMethodInsn(INVOKEVIRTUAL, ARRAY, "wanted", "()[D", false)
                    mv.visitVarInsn(ASTORE, n)
                    mv.visitLabel(have)
                    mv.visitVarInsn(ALOAD, n)
                } else mv.visitFieldInsn(GETFIELD, ARRAY, "nums", "[D")
                return done(i, JT.ANY)
            }
            JsIr.ELEM_OBJ -> {
                val cls = if (typed) TYPED else ARRAY
                val t = temp()
                load(i.inputs[0], JT.ANY)
                mv.visitVarInsn(ASTORE, t)
                mv.visitVarInsn(ALOAD, t)
                mv.visitTypeInsn(INSTANCEOF, cls)
                mv.visitJumpInsn(IFEQ, exit)
                mv.visitVarInsn(ALOAD, t)
                mv.visitTypeInsn(CHECKCAST, cls)
                if (typed) {
                    val o = temp()
                    mv.visitVarInsn(ASTORE, o)
                    mv.visitVarInsn(ALOAD, o)
                    mv.visitFieldInsn(GETFIELD, TYPED, "elemCode", "I")
                    iconst(form)
                    mv.visitJumpInsn(IF_ICMPNE, exit)
                    mv.visitVarInsn(ALOAD, o)
                }
                done(i, JT.ANY)
            }
            JsIr.ELEM_DATA -> {
                load(i.inputs[0], JT.ANY)
                if (!typed) {
                    // (none where the array is sparse)
                    mv.visitTypeInsn(CHECKCAST, ARRAY)
                    if (form == ElemForm.EITHER) {
                        mv.visitFieldInsn(GETFIELD, ARRAY, "elems", CONSTS_D)
                        return done(i, JT.ANY)
                    }
                    val a = temp()
                    mv.visitVarInsn(ASTORE, a)
                    if (form == ElemForm.ARRAY) {
                        ifUnboxed(a, exit)
                        mv.visitVarInsn(ALOAD, a)
                        mv.visitFieldInsn(GETFIELD, ARRAY, "elems", CONSTS_D)
                    } else {
                        val n = temp()
                        val have = Label()
                        mv.visitVarInsn(ALOAD, a)
                        mv.visitFieldInsn(GETFIELD, ARRAY, "nums", "[D")
                        mv.visitVarInsn(ASTORE, n)
                        mv.visitVarInsn(ALOAD, n)
                        mv.visitJumpInsn(IFNONNULL, have)
                        if (i.b == 1) {
                            mv.visitVarInsn(ALOAD, a)
                            mv.visitMethodInsn(INVOKEVIRTUAL, ARRAY, "unbox", "()[D", false)
                            mv.visitVarInsn(ASTORE, n)
                            mv.visitVarInsn(ALOAD, n)
                            mv.visitJumpInsn(IFNULL, exit)
                        } else mv.visitJumpInsn(GOTO, exit)
                        mv.visitLabel(have)
                        mv.visitVarInsn(ALOAD, n)
                    }
                    done(i, JT.ANY)
                    exits.add(elemExit(exit, i))
                    return
                }
                val o = temp()
                val s = temp()
                val d = temp()
                mv.visitTypeInsn(CHECKCAST, TYPED)
                mv.visitVarInsn(ASTORE, o)
                mv.visitVarInsn(ALOAD, o)
                mv.visitFieldInsn(GETFIELD, TYPED, "buffer", "L$BUFFER;")
                mv.visitFieldInsn(GETFIELD, BUFFER, "store", OBJ)
                mv.visitVarInsn(ASTORE, s)
                mv.visitVarInsn(ALOAD, s)
                mv.visitTypeInsn(INSTANCEOF, dataType(form))
                mv.visitJumpInsn(IFEQ, exit)
                if (ElemForm.isPart(form)) {
                    mv.visitVarInsn(ALOAD, o)
                    mv.visitFieldInsn(GETFIELD, TYPED, "buffer", "L$BUFFER;")
                    mv.visitFieldInsn(GETFIELD, BUFFER, "detached", "Z")
                    mv.visitJumpInsn(IFNE, exit)
                    mv.visitVarInsn(ALOAD, s)
                    mv.visitTypeInsn(CHECKCAST, dataType(form))
                } else {
                    // all of the buffer: the Java array's own bounds are the view's
                    mv.visitVarInsn(ALOAD, s)
                    mv.visitTypeInsn(CHECKCAST, dataType(form))
                    mv.visitVarInsn(ASTORE, d)
                    mv.visitVarInsn(ALOAD, d)
                    mv.visitInsn(ARRAYLENGTH)
                    mv.visitVarInsn(ALOAD, o)
                    mv.visitFieldInsn(GETFIELD, TYPED, "fixedLength", "I")
                    if (!ElemForm.isNative(form) && ElemForm.shift(form) != 0) {
                        iconst(ElemForm.shift(form))
                        mv.visitInsn(ISHL)
                    }
                    mv.visitJumpInsn(IF_ICMPNE, exit)
                    mv.visitVarInsn(ALOAD, d)
                }
                done(i, JT.ANY)
            }
            JsIr.ELEM_LEN -> {
                // (ELEM_DATA leaves where the buffer is detached)
                load(i.inputs[0], JT.ANY)
                mv.visitTypeInsn(CHECKCAST, TYPED)
                mv.visitFieldInsn(GETFIELD, TYPED, "fixedLength", "I")
                done(i, JT.INT)
                return
            }
            JsIr.ELEM_OFF -> {
                load(i.inputs[0], JT.ANY)
                mv.visitTypeInsn(CHECKCAST, TYPED)
                mv.visitFieldInsn(GETFIELD, TYPED, "byteOffset", "I")
                if (ElemForm.isNative(form)) {
                    iconst(ElemForm.shift(form))
                    mv.visitInsn(ISHR)
                }
                done(i, JT.INT)
                return
            }
            JsIr.ELEM_KEY -> {
                val k = kindOf(i.inputs[1])
                if (JT.isNum(k)) {
                    load(i.inputs[1], k)
                    done(i, k)
                    return
                }
                val t = elemIndex(i.inputs[1], exit)
                mv.visitVarInsn(ILOAD, t)
                mv.visitInsn(I2D)
                done(i, JT.NUM)
            }
            JsIr.TYPED_LENGTH -> {
                val n = temp()
                load(i.inputs[0], JT.ANY)
                load(i.inputs[1], JT.ANY)
                iconst(form)
                rt("typedLength", "($OBJ${OBJ}I)I")
                mv.visitVarInsn(ISTORE, n)
                mv.visitVarInsn(ILOAD, n)
                mv.visitJumpInsn(IFLT, exit)
                mv.visitVarInsn(ILOAD, n)
                if (!ints) mv.visitInsn(I2D)
                done(i, intKind)
            }
            JsIr.ELEM_ABSENT, JsIr.ELEM_PRESENT -> absent(i, exit)
            JsIr.ELEM_LOAD -> if (typed) elemLoad(i, exit) else arrayLoad(i, exit)
            JsIr.ELEM_STORE -> if (typed) elemStore(i, exit) else arrayStore(i, exit)
        }
        exits.add(specExit(exit, i))
    }

    /** JsIr.ELEM_NEXT: in place where there is room for the element, or it is there, else [JSArray.putNext]. */
    private fun nextElement(i: Inst) {
        val exit = Label()
        val end = Label()
        val slow = Label()
        val value = i.inputs[2]
        val k = elemIndex(i.inputs[1], exit)
        // (a constant's box is there: no reason to have the elements without)
        val number = JT.isNum(kindOf(value)) && value !is Const
        val a = temp()
        val d = temp()
        load(i.inputs[0], JT.ANY)
        mv.visitTypeInsn(CHECKCAST, ARRAY)
        mv.visitVarInsn(ASTORE, a)
        mv.visitVarInsn(ALOAD, a)
        mv.visitFieldInsn(GETFIELD, ARRAY, if (number) "nums" else "elems", if (number) "[D" else CONSTS_D)
        mv.visitVarInsn(ASTORE, d)
        if (number) {
            mv.visitVarInsn(ALOAD, d)
            mv.visitJumpInsn(IFNULL, slow)
        }
        // (one after the last only: what is there already may be a hole, or a loop's that never gets past the end)
        mv.visitVarInsn(ILOAD, k)
        mv.visitVarInsn(ALOAD, a)
        mv.visitFieldInsn(GETFIELD, ARRAY, "denseLen", "I")
        mv.visitJumpInsn(IF_ICMPNE, slow)
        mv.visitVarInsn(ILOAD, k)
        mv.visitVarInsn(ALOAD, d)
        mv.visitInsn(ARRAYLENGTH)
        mv.visitJumpInsn(IF_ICMPGE, slow)
        mv.visitVarInsn(ALOAD, d)
        mv.visitVarInsn(ILOAD, k)
        load(value, if (number) JT.NUM else JT.ANY)
        mv.visitInsn(if (number) DASTORE else AASTORE)
        mv.visitVarInsn(ALOAD, a)
        mv.visitVarInsn(ILOAD, k)
        mv.visitInsn(ICONST_1)
        mv.visitInsn(IADD)
        mv.visitFieldInsn(PUTFIELD, ARRAY, "denseLen", "I")
        // (`new Array(n)` has its length before its elements)
        mv.visitVarInsn(ALOAD, a)
        mv.visitFieldInsn(GETFIELD, ARRAY, "length", "J")
        mv.visitVarInsn(ILOAD, k)
        mv.visitInsn(I2L)
        mv.visitInsn(LCMP)
        mv.visitJumpInsn(IFGT, end)
        mv.visitVarInsn(ALOAD, a)
        mv.visitVarInsn(ILOAD, k)
        mv.visitInsn(ICONST_1)
        mv.visitInsn(IADD)
        mv.visitInsn(I2L)
        mv.visitFieldInsn(PUTFIELD, ARRAY, "length", "J")
        mv.visitJumpInsn(GOTO, end)
        mv.visitLabel(slow)
        mv.visitVarInsn(ALOAD, a)
        mv.visitVarInsn(ILOAD, k)
        load(value, if (number) JT.NUM else JT.ANY)
        if (!roomOf(i.inputs[0])) mv.visitInsn(ACONST_NULL)
        mv.visitMethodInsn(INVOKEVIRTUAL, ARRAY, "putNext", if (number) "(IDL$ROOM;)Z" else "(I${OBJ}L$ROOM;)Z", false)
        mv.visitJumpInsn(IFEQ, exit)
        mv.visitLabel(end)
        exits.add(specExit(exit, i))
    }

    private fun elemIn(i: Inst) {
        val (key, count) = i.inputs
        val no = Label()
        val end = Label()
        if (kindOf(key) == JT.INT) {
            load(key, JT.INT)
            mv.visitJumpInsn(IFLT, no)
            load(key, JT.INT)
            load(count, JT.INT)
            mv.visitJumpInsn(IF_ICMPGE, no)
        } else {
            load(key, JT.NUM)
            mv.visitInsn(DCONST_0)
            mv.visitInsn(DCMPL)
            mv.visitJumpInsn(IFLT, no)
            load(key, JT.NUM)
            load(count, JT.NUM)
            mv.visitInsn(DCMPG)
            mv.visitJumpInsn(IFGE, no)
        }
        iconst(1)
        mv.visitJumpInsn(GOTO, end)
        mv.visitLabel(no)
        iconst(0)
        mv.visitLabel(end)
        done(i, JT.BOOL)
    }

    /** ELEM_ABSENT and ELEM_PRESENT. */
    private fun absent(i: Inst, exit: Label) {
        val there = Label()
        val n = i.inputs.size
        val v = temp()
        if (i.op == JsIr.ELEM_PRESENT) {
            load(i.inputs[0], JT.ANY)
            mv.visitVarInsn(ASTORE, v)
            mv.visitVarInsn(ALOAD, v)
            mv.visitFieldInsn(GETSTATIC, HOLE, "INSTANCE", "L$HOLE;")
            mv.visitJumpInsn(IF_ACMPNE, there)
        }
        val k = elemIndex(i.inputs[n - 1], exit)
        load(i.inputs[n - 2], JT.ANY)
        mv.visitTypeInsn(CHECKCAST, ARRAY)
        mv.visitVarInsn(ILOAD, k)
        mv.visitMethodInsn(INVOKEVIRTUAL, ARRAY, "absentAt", "(I)Z", false)
        mv.visitJumpInsn(IFEQ, exit)
        if (i.op == JsIr.ELEM_ABSENT) return
        load(Const(Undefined), JT.ANY)
        mv.visitVarInsn(ASTORE, v)
        mv.visitLabel(there)
        mv.visitVarInsn(ALOAD, v)
        done(i, JT.ANY)
    }

    /** Key [v] as an int index in a new local; anything but a number that is an int32 (a -0 is 0) jumps to [exit]. */
    private fun elemIndex(v: Value, exit: Label): Int {
        val t = temp()
        when (kindOf(v)) {
            JT.INT -> {
                load(v, JT.INT)
                mv.visitVarInsn(ISTORE, t)
            }
            JT.NUM -> {
                load(v, JT.NUM)
                mv.visitInsn(D2I)
                mv.visitVarInsn(ISTORE, t)
                mv.visitVarInsn(ILOAD, t)
                mv.visitInsn(I2D)
                load(v, JT.NUM)
                mv.visitInsn(DCMPL)
                mv.visitJumpInsn(IFNE, exit)
            }
            else -> {
                load(v, JT.ANY)
                rt("elemIndex", "($OBJ)I")
                mv.visitVarInsn(ISTORE, t)
                mv.visitVarInsn(ILOAD, t)
                mv.visitLdcInsn(Int.MIN_VALUE)
                mv.visitJumpInsn(IF_ICMPEQ, exit)
            }
        }
        return t
    }

    /** Jumps to [out] unless index [k] (local) is one of the elements of [form] in [data] (or of the view of length [len]). */
    private fun elemBounds(form: Int, k: Int, data: Value, len: Value?, out: Label) {
        mv.visitVarInsn(ILOAD, k)
        mv.visitJumpInsn(IFLT, out)
        mv.visitVarInsn(ILOAD, k)
        if (len != null) load(len, JT.INT)
        else {
            load(data, JT.ANY)
            mv.visitInsn(ARRAYLENGTH)
            if (!ElemForm.isArray(form) && !ElemForm.isNative(form) && ElemForm.shift(form) != 0) {
                iconst(ElemForm.shift(form))
                mv.visitInsn(ISHR)
            }
        }
        mv.visitJumpInsn(IF_ICMPGE, out)
    }

    /** Pushes the Java array [data] and the index in it of element [k] (local) of a view starting at [off]. */
    private fun elemAt(form: Int, k: Int, data: Value, off: Value?) {
        load(data, JT.ANY)
        mv.visitVarInsn(ILOAD, k)
        if (!ElemForm.isArray(form) && !ElemForm.isNative(form) && ElemForm.shift(form) != 0) {
            iconst(ElemForm.shift(form))
            mv.visitInsn(ISHL)
        }
        if (off != null) {
            load(off, JT.INT)
            mv.visitInsn(IADD)
        }
    }

    override fun onGrounds(i: Inst): Boolean = when (i.op) {
        JsIr.LOAD_SLOT, JsIr.STORE_SLOT, JsIr.ADD_SLOT, JsIr.ADD_SLOTS, JsIr.LOAD_SLOTS, JsIr.STORE_SLOTS, JsIr.SLOT_CELL, JsIr.STRING_SLOT,
        JsIr.CHECK_SHAPE, JsIr.CHECK_CHAIN, JsIr.CHECK_ABSENT, JsIr.CTOR_PROTO,
        JsIr.CHECK_EPOCH, JsIr.GLOBAL_BINDING, JsIr.LOAD_GLOBAL_LEX, JsIr.STORE_GLOBAL_LEX -> true
        else -> false
    }

    /** The exit of element access [i], or of the check of what it read, for an array in another form ([ElemForm.noted]). */
    private fun elemExit(l: Label, i: Inst): Exit {
        val code = i.origin ?: i.block!!.site?.code ?: g.code
        if (i.early) return specExit(l, i)
        val at = ElemForm.noted(code, i.pc)
        return Exit(l, i.state!!, counted = true, spec = g.dataIndex(Speculation(code, if (code.t2FailedAt(at)) i.pc else at)))
    }

    /** ELEM_LOAD of an array. */
    private fun arrayLoad(i: Inst, exit: Label) {
        val form = i.a
        val data = i.inputs[0]
        val k = elemIndex(i.inputs[1], exit)
        val end = Label()
        if (form != ElemForm.ARRAY) {
            val nums = if (form == ElemForm.NUMS) data else i.inputs[2]
            val boxed = Label()
            if (form == ElemForm.EITHER) {
                load(nums, JT.ANY)
                mv.visitJumpInsn(IFNULL, boxed)
            }
            if (i.known != JsIr.ELEM_WITHIN) elemBounds(form, k, nums, i.inputs.last(), exit)
            elemAt(form, k, nums, null)
            mv.visitInsn(DALOAD)
            if (i.kind == JT.ANY) convert(JT.NUM, JT.ANY)
            if (form == ElemForm.NUMS) return done(i, JT.NUM)
            mv.visitJumpInsn(GOTO, end)
            mv.visitLabel(boxed)
        }
        val v = temp()
        if (i.known != JsIr.ELEM_WITHIN) elemBounds(form, k, data, null, exit)
        elemAt(form, k, data, null)
        mv.visitInsn(AALOAD)
        mv.visitVarInsn(ASTORE, v)
        // (null past the dense elements, a hole within them)
        fun present() {
            if (i.known != JsIr.ELEM_WITHIN) {
                mv.visitVarInsn(ALOAD, v)
                mv.visitJumpInsn(IFNULL, exit)
            }
            if (i.c == JsIr.ELEM_HOLES) return
            mv.visitVarInsn(ALOAD, v)
            mv.visitFieldInsn(GETSTATIC, HOLE, "INSTANCE", "L$HOLE;")
            mv.visitJumpInsn(IF_ACMPEQ, exit)
        }
        if (i.kind == JT.ANY) {
            present()
            if (i.c == JsIr.ELEM_OBJECT) {
                mv.visitVarInsn(ALOAD, v)
                mv.visitTypeInsn(INSTANCEOF, "java/lang/Double")
                mv.visitJumpInsn(IFNE, exit)
            }
            mv.visitVarInsn(ALOAD, v)
        } else {
            val number = Label()
            val other = Label()
            mv.visitVarInsn(ALOAD, v)
            mv.visitTypeInsn(INSTANCEOF, "java/lang/Double")
            mv.visitJumpInsn(IFNE, number)
            present()
            mv.visitJumpInsn(GOTO, other)
            mv.visitLabel(number)
            mv.visitVarInsn(ALOAD, v)
            unboxNum()
            exits.add(elemExit(other, i))
        }
        mv.visitLabel(end)
        done(i, i.kind)
    }

    /** ELEM_STORE to an array: an element that is there. */
    private fun arrayStore(i: Inst, exit: Label) {
        val form = i.a
        val data = i.inputs[0]
        val value = i.inputs[2]
        val k = elemIndex(i.inputs[1], exit)
        val end = Label()
        if (form != ElemForm.ARRAY) {
            val nums = if (form == ElemForm.NUMS) data else i.inputs[3]
            val boxed = Label()
            if (form == ElemForm.EITHER) {
                load(nums, JT.ANY)
                mv.visitJumpInsn(IFNULL, boxed)
            }
            elemBounds(form, k, nums, i.inputs.last(), exit)
            if (!JT.isNum(kindOf(value))) {
                val other = Label()
                load(value, JT.ANY)
                mv.visitTypeInsn(INSTANCEOF, "java/lang/Double")
                mv.visitJumpInsn(IFEQ, other)
                exits.add(elemExit(other, i))
            }
            elemAt(form, k, nums, null)
            if (JT.isNum(kindOf(value))) load(value, JT.NUM)
            else {
                load(value, JT.ANY)
                unboxNum()
            }
            mv.visitInsn(DASTORE)
            if (form == ElemForm.NUMS) return
            mv.visitJumpInsn(GOTO, end)
            mv.visitLabel(boxed)
        }
        val v = temp()
        elemBounds(form, k, data, null, exit)
        elemAt(form, k, data, null)
        mv.visitInsn(AALOAD)
        mv.visitVarInsn(ASTORE, v)
        mv.visitVarInsn(ALOAD, v)
        mv.visitJumpInsn(IFNULL, exit)
        mv.visitVarInsn(ALOAD, v)
        mv.visitFieldInsn(GETSTATIC, HOLE, "INSTANCE", "L$HOLE;")
        mv.visitJumpInsn(IF_ACMPEQ, exit)
        elemAt(form, k, data, null)
        load(value, JT.ANY)
        mv.visitInsn(AASTORE)
        mv.visitLabel(end)
    }

    /** ELEM_LOAD of a typed array. */
    private fun elemLoad(i: Inst, exit: Label) {
        val form = i.a
        val data = i.inputs[0]
        val k = elemIndex(i.inputs[1], exit)
        val part = i.inputs.size > 2
        elemBounds(form, k, data, if (part) i.inputs[2] else null, exit)
        elemAt(form, k, data, if (part) i.inputs[3] else null)
        val native = ElemForm.isNative(form)
        val code = ElemForm.code(form)
        when (code) {
            ElemForm.INT8 -> mv.visitInsn(BALOAD)
            ElemForm.UINT8, ElemForm.UINT8C -> {
                mv.visitInsn(BALOAD)
                iconst(255)
                mv.visitInsn(IAND)
            }
            ElemForm.INT16, ElemForm.UINT16 -> {
                if (native) mv.visitInsn(SALOAD) else rt("bytesI16", "([BI)I")
                if (code == ElemForm.UINT16) {
                    iconst(0xFFFF)
                    mv.visitInsn(IAND)
                }
            }
            ElemForm.INT32, ElemForm.UINT32 -> if (native) mv.visitInsn(IALOAD) else rt("bytesI32", "([BI)I")
            ElemForm.FLOAT32 -> {
                if (native) mv.visitInsn(FALOAD) else rt("bytesF32", "([BI)F")
                mv.visitInsn(F2D)
            }
            ElemForm.FLOAT64 -> if (native) mv.visitInsn(DALOAD) else rt("bytesF64", "([BI)D")
            ElemForm.BIGINT64, ElemForm.BIGUINT64 -> {
                if (native) mv.visitInsn(LALOAD) else rt("bytesI64", "([BI)J")
                if (i.kind == JT.ANY) box(if (code == ElemForm.BIGINT64) JT.S64 else JT.U64)
            }
        }
        if (code == ElemForm.UINT32) {
            mv.visitInsn(I2L)
            mv.visitLdcInsn(0xFFFFFFFFL)
            mv.visitInsn(LAND)
            mv.visitInsn(L2D)
        } else if (code < ElemForm.UINT32 && !ints) mv.visitInsn(I2D)
        done(i, i.kind)
    }

    /** ELEM_STORE to a typed array. */
    private fun elemStore(i: Inst, exit: Label) {
        val form = i.a
        val data = i.inputs[0]
        val value = i.inputs[2]
        val k = elemIndex(i.inputs[1], exit)
        val part = i.inputs.size > 3
        val off = if (part) i.inputs[4] else null
        // the value as a number (a value of another type is converted first, which may run code: an exit)
        var vk = kindOf(value)
        var box = -1
        if (ElemForm.isBigInt(form)) {
            if (vk != JT.S64 && vk != JT.U64) {
                load(value, JT.ANY)
                mv.visitTypeInsn(INSTANCEOF, "dev/mooner/neonjs/runtime/JSBigInt")
                mv.visitJumpInsn(IFEQ, exit)
            }
        } else if (vk == JT.ANY) {
            box = tempD()
            load(value, JT.ANY)
            mv.visitTypeInsn(INSTANCEOF, "java/lang/Double")
            mv.visitJumpInsn(IFEQ, exit)
            load(value, JT.ANY)
            unboxNum()
            mv.visitVarInsn(DSTORE, box)
            vk = JT.NUM
        }
        val end = Label()
        elemBounds(form, k, data, if (part) i.inputs[3] else null, end)
        elemAt(form, k, data, off)
        val native = ElemForm.isNative(form)
        if (ElemForm.isBigInt(form)) {
            if (vk == JT.S64 || vk == JT.U64) load(value, vk) else bigBits(value)
            if (native) mv.visitInsn(LASTORE) else rt("bytesI64", "([BIJ)V")
            mv.visitLabel(end)
            return
        }
        if (box >= 0) mv.visitVarInsn(DLOAD, box) else load(value, vk)
        when (ElemForm.code(form)) {
            ElemForm.INT8, ElemForm.UINT8 -> {
                toInt32(vk)
                mv.visitInsn(I2B)
                mv.visitInsn(BASTORE)
            }
            ElemForm.UINT8C -> {
                if (vk == JT.NUM) rt("clampD", "(D)I") else rt("clampI", "(I)I")
                mv.visitInsn(I2B)
                mv.visitInsn(BASTORE)
            }
            ElemForm.INT16, ElemForm.UINT16 -> {
                toInt32(vk)
                if (native) {
                    mv.visitInsn(I2S)
                    mv.visitInsn(SASTORE)
                } else rt("bytesI16", "([BII)V")
            }
            ElemForm.INT32, ElemForm.UINT32 -> {
                toInt32(vk)
                if (native) mv.visitInsn(IASTORE) else rt("bytesI32", "([BII)V")
            }
            ElemForm.FLOAT32 -> {
                // (an int32 through a double, as Math.fround rounds it)
                if (vk != JT.NUM) mv.visitInsn(I2D)
                mv.visitInsn(D2F)
                if (native) mv.visitInsn(FASTORE) else rt("bytesF32", "([BIF)V")
            }
            ElemForm.FLOAT64 -> {
                if (vk != JT.NUM) mv.visitInsn(I2D)
                if (native) mv.visitInsn(DASTORE) else rt("bytesF64", "([BID)V")
            }
        }
        mv.visitLabel(end)
    }

    /** [v] (a number) as an int in a new local. */
    private fun intLocal(v: Value): Int {
        val t = temp()
        val k = kindOf(v)
        load(v, k)
        toInt32(k)
        mv.visitVarInsn(ISTORE, t)
        return t
    }

    /**
     * Int32 arithmetic of ints (JsIr.intArith, Kinds): an exit before the instruction where the result is not an int32
     * or is -0, the int otherwise; an ADD, SUB or `>>>` that wraps (Inst.wraps) has no exit.
     */
    private fun intBinary(i: Inst) {
        // (`>>>` takes any numbers' low bits; the others' are its operands' only where those are ints: IrBuilder.unwrap)
        if (i.op != Op.SHR && i.inputs.any { kindOf(it) != JT.INT }) throw JitBailout("int arithmetic of numbers that are not ints")
        val a = intLocal(i.inputs[0])
        val b = intLocal(i.inputs[1])
        val l = Label()
        val r = temp()
        fun ab() {
            mv.visitVarInsn(ILOAD, a)
            mv.visitVarInsn(ILOAD, b)
        }
        when (i.op) {
            Op.SHR -> { ab(); mv.visitInsn(IUSHR) }
            Op.ADD, Op.SUB -> {
                ab()
                mv.visitInsn(if (i.op == Op.ADD) IADD else ISUB)
                if (!i.wraps) {
                    // overflow: for a + b, a and b of one sign and r of the other; for a - b, a and b of different signs
                    // and r of b's
                    mv.visitVarInsn(ISTORE, r)
                    mv.visitVarInsn(ILOAD, a)
                    mv.visitVarInsn(ILOAD, r)
                    mv.visitInsn(IXOR)
                    mv.visitVarInsn(ILOAD, if (i.op == Op.ADD) b else a)
                    if (i.op == Op.ADD) mv.visitVarInsn(ILOAD, r) else mv.visitVarInsn(ILOAD, b)
                    mv.visitInsn(IXOR)
                    mv.visitInsn(IAND)
                    mv.visitJumpInsn(IFLT, l)
                    mv.visitVarInsn(ILOAD, r)
                }
            }
            Op.MUL -> if (i.wraps) { ab(); mv.visitInsn(IMUL) } else {
                // the exact product as a long: an int32 that is not -0 (0 of a negative operand)
                val p = tempD()
                mv.visitVarInsn(ILOAD, a)
                mv.visitInsn(I2L)
                mv.visitVarInsn(ILOAD, b)
                mv.visitInsn(I2L)
                mv.visitInsn(LMUL)
                mv.visitVarInsn(LSTORE, p)
                mv.visitVarInsn(LLOAD, p)
                mv.visitInsn(L2I)
                mv.visitVarInsn(ISTORE, r)
                mv.visitVarInsn(ILOAD, r)
                mv.visitInsn(I2L)
                mv.visitVarInsn(LLOAD, p)
                mv.visitInsn(LCMP)
                mv.visitJumpInsn(IFNE, l)
                val ok = Label()
                mv.visitVarInsn(ILOAD, r)
                mv.visitJumpInsn(IFNE, ok)
                ab()
                mv.visitInsn(IOR)
                mv.visitJumpInsn(IFLT, l)
                mv.visitLabel(ok)
                mv.visitVarInsn(ILOAD, r)
            }
            else -> {
                // MOD: NaN for a divisor 0, -0 for a remainder 0 of a negative dividend (MIN_VALUE % -1 included)
                mv.visitVarInsn(ILOAD, b)
                mv.visitJumpInsn(IFEQ, l)
                ab()
                mv.visitInsn(IREM)
                mv.visitVarInsn(ISTORE, r)
                val ok = Label()
                mv.visitVarInsn(ILOAD, r)
                mv.visitJumpInsn(IFNE, ok)
                mv.visitVarInsn(ILOAD, a)
                mv.visitJumpInsn(IFLT, l)
                mv.visitLabel(ok)
                mv.visitVarInsn(ILOAD, r)
            }
        }
        done(i, JT.INT)
        if (i.state != null) exits.add(specExit(l, i))
        else if (!i.wraps) throw JitBailout("int arithmetic without its exit")
    }

    /** INC, DEC and NEG of an int (JsIr.intArith): an exit before the instruction where the result leaves the int32 range or is -0. */
    private fun intUnary(i: Inst) {
        if (kindOf(i.inputs[0]) != JT.INT) throw JitBailout("int arithmetic of numbers that are not ints")
        val a = intLocal(i.inputs[0])
        val l = Label()
        // (without a state: a step that cannot leave the range, IrBuilder.boundedSteps)
        if (i.state != null) {
            mv.visitVarInsn(ILOAD, a)
            when (i.op) {
                Op.INC -> { mv.visitLdcInsn(Int.MAX_VALUE); mv.visitJumpInsn(IF_ICMPEQ, l) }
                Op.DEC -> { mv.visitLdcInsn(Int.MIN_VALUE); mv.visitJumpInsn(IF_ICMPEQ, l) }
                // -0 and -MIN_VALUE: 0 and MIN_VALUE are those with no bit but the sign's
                else -> { mv.visitLdcInsn(Int.MAX_VALUE); mv.visitInsn(IAND); mv.visitJumpInsn(IFEQ, l) }
            }
        } else if (i.op == Op.NEG) throw JitBailout("int negation without its exit")
        mv.visitVarInsn(ILOAD, a)
        when (i.op) {
            Op.INC -> { mv.visitInsn(ICONST_1); mv.visitInsn(IADD) }
            Op.DEC -> { mv.visitInsn(ICONST_1); mv.visitInsn(ISUB) }
            else -> mv.visitInsn(INEG)
        }
        done(i, JT.INT)
        if (i.state != null) exits.add(specExit(l, i))
    }


    private fun isClosure(i: Inst) {
        // CHECK_CLOSURE's test, as a boolean
        val fn = i.inputs[0]
        val no = Label()
        val end = Label()
        load(fn, JT.ANY)
        mv.visitTypeInsn(INSTANCEOF, CLOSURE)
        mv.visitJumpInsn(IFEQ, no)
        load(fn, JT.ANY)
        mv.visitTypeInsn(CHECKCAST, CLOSURE)
        mv.visitFieldInsn(GETFIELD, CLOSURE, "code", CODEBLOCK_D)
        mv.visitVarInsn(ALOAD, dataLocal)
        iconst(i.a)
        mv.visitInsn(AALOAD)
        mv.visitJumpInsn(IF_ACMPNE, no)
        load(fn, JT.ANY)
        mv.visitTypeInsn(CHECKCAST, CLOSURE)
        mv.visitFieldInsn(GETFIELD, CLOSURE, "realm", REALM_D)
        frame()
        mv.visitFieldInsn(GETFIELD, FRAME, "realm", REALM_D)
        mv.visitJumpInsn(IF_ACMPNE, no)
        mv.visitInsn(ICONST_1)
        mv.visitJumpInsn(GOTO, end)
        mv.visitLabel(no)
        mv.visitInsn(ICONST_0)
        mv.visitLabel(end)
        done(i, JT.BOOL)
    }

    private fun checkClass(i: Inst) {
        val l = Label()
        load(i.inputs[0], JT.ANY)
        mv.visitTypeInsn(INSTANCEOF, Direct.className(i.a.toChar()))
        mv.visitJumpInsn(IFEQ, l)
        load(i.inputs[0], JT.ANY)
        done(i, JT.ANY)
        exits.add(specExit(l, i))
    }

    private fun checkIs(i: Inst) {
        val l = Label()
        load(i.inputs[0], JT.ANY)
        mv.visitVarInsn(ALOAD, dataLocal)
        iconst(i.a)
        mv.visitInsn(AALOAD)
        mv.visitJumpInsn(IF_ACMPNE, l)
        exits.add(specExit(l, i))
    }

    /** The jump that is made where [jump], one of a pair of tests, is not. */
    private fun opposite(jump: Int) = if (jump >= IFNULL) jump xor 1 else (jump + 1 xor 1) - 1

    private fun checkWay(i: Inst) {
        val l = Label()
        val taken = branch(i)
        mv.visitJumpInsn(if (i.b == ValueProfile.WAY_NOT) taken else opposite(taken), l)
        exits.add(specExit(l, i, cold = true))
    }

    /** 1 or 0 on the stack: [tests] jump to either in place (a call for each would cost more than the test on ART), what is left is [slow]'s, or 0. */
    private fun choice(slow: ((Label) -> Unit)?, tests: (Label, Label) -> Unit) {
        val yes = Label()
        val no = Label()
        val end = Label()
        tests(yes, no)
        slow?.invoke(end)
        if (slow == null) mv.visitJumpInsn(GOTO, no)
        mv.visitLabel(yes)
        mv.visitInsn(ICONST_1)
        mv.visitJumpInsn(GOTO, end)
        mv.visitLabel(no)
        mv.visitInsn(ICONST_0)
        mv.visitLabel(end)
    }

    /** [truth] of a value of any kind: `true`, `false`, numbers and objects in place, the rest by JitRt.truthy. */
    private fun truthOf(v: Value) {
        val t = temp()
        load(v, JT.ANY)
        mv.visitVarInsn(ASTORE, t)
        choice({ end ->
            mv.visitVarInsn(ALOAD, t)
            rt("truthy", "($OBJ)Z")
            mv.visitJumpInsn(GOTO, end)
        }) { yes, no ->
            val other = Label()
            for ((name, to) in arrayOf("TRUE" to yes, "FALSE" to no)) {
                mv.visitVarInsn(ALOAD, t)
                mv.visitFieldInsn(GETSTATIC, "java/lang/Boolean", name, "Ljava/lang/Boolean;")
                mv.visitJumpInsn(IF_ACMPEQ, to)
            }
            // (a number before an object: one class compared, where the other goes through those above a value's own)
            val object_ = Label()
            mv.visitVarInsn(ALOAD, t)
            mv.visitTypeInsn(INSTANCEOF, "java/lang/Double")
            mv.visitJumpInsn(IFEQ, object_)
            mv.visitVarInsn(ALOAD, t)
            unboxNum()
            truth(JT.NUM)
            mv.visitJumpInsn(IFNE, yes)
            mv.visitJumpInsn(GOTO, no)
            mv.visitLabel(object_)
            mv.visitVarInsn(ALOAD, t)
            mv.visitTypeInsn(INSTANCEOF, JSOBJECT)
            mv.visitJumpInsn(IFEQ, other)
            mv.visitVarInsn(ALOAD, t)
            mv.visitTypeInsn(CHECKCAST, JSOBJECT)
            mv.visitFieldInsn(GETFIELD, JSOBJECT, "special", "I")
            iconst(JSObject.HTMLDDA)
            mv.visitInsn(IAND)
            mv.visitJumpInsn(IFEQ, yes)
            mv.visitLabel(other)
        }
    }

    /** Whether [v] is undefined or null, as an int. */
    private fun nullishOf(v: Value) {
        val t = temp()
        load(v, JT.ANY)
        mv.visitVarInsn(ASTORE, t)
        choice(null) { yes, _ ->
            mv.visitVarInsn(ALOAD, t)
            pushUndefined()
            mv.visitJumpInsn(IF_ACMPEQ, yes)
            mv.visitVarInsn(ALOAD, t)
            mv.visitFieldInsn(GETSTATIC, "dev/mooner/neonjs/runtime/Null", "INSTANCE", "Ldev/mooner/neonjs/runtime/Null;")
            mv.visitJumpInsn(IF_ACMPEQ, yes)
        }
    }

    override fun branch(i: Inst): Int {
        val cond = i.inputs[0]
        return when (i.a) {
            // the next value of an iteration: NotFound or null when it is done
            Op.ITER_STEP -> {
                load(cond, JT.ANY)
                mv.visitFieldInsn(GETSTATIC, NOT_FOUND, "INSTANCE", "L$NOT_FOUND;")
                IF_ACMPEQ
            }
            Op.FOR_IN_NEXT -> {
                load(cond, JT.ANY)
                IFNULL
            }
            Op.JUMP_IF_TRUE, Op.JUMP_IF_FALSE -> {
                val k = kindOf(cond)
                if (k == JT.ANY) truthOf(cond) else {
                    load(cond, k)
                    truth(k)
                }
                if (i.a == Op.JUMP_IF_TRUE) IFNE else IFEQ
            }
            Op.JUMP_IF_NULLISH, Op.JUMP_IF_NOT_NULLISH -> {
                nullishOf(cond)
                if (i.a == Op.JUMP_IF_NULLISH) IFNE else IFEQ
            }
            else -> {
                load(cond, JT.ANY)
                pushUndefined()
                if (i.a == Op.JUMP_IF_UNDEFINED) IF_ACMPEQ else IF_ACMPNE
            }
        }
    }

    override fun switchIndex(i: Inst) {
        // the finally dispatch's register: an int as a number
        val v = i.inputs[0]
        if (v.kind == JT.INT) return load(v, JT.INT)
        load(v, JT.ANY)
        rt("toIntIndex", "($OBJ)I")
    }

    /**
     * Throws the Throwable on the stack, or, where a handler of this code covers the throw, jumps into that handler with
     * it: HotSpot's compiled code took ~0.5 µs to find a handler in its own method for an `athrow`, so a loop throwing
     * and catching ran 4x slower than the baseline's. The jump lands past the handler's first instruction, with the
     * Throwable in a local and the stack empty: a JVM exception handler that normal control flow also reaches is
     * code HotSpot's C1 refuses to compile, and a loop entered there (on-stack replacement) has a value on the stack,
     * which C2 refuses; the method then ran in the JVM's interpreter.
     */
    private fun throwOrJump(i: Inst) {
        val h = i.block?.handler
        if (h != null && h.catchEntry) {
            mv.visitVarInsn(ASTORE, caughtLocal())
            mv.visitJumpInsn(GOTO, landing(h))
        } else mv.visitInsn(ATHROW)
    }

    /** Where a throw this code's handler [h] covers lands in it (see [throwOrJump]), and the local the Throwable is in. */
    private val landings = HashMap<Block, Label>()
    private fun landing(h: Block): Label = landings.getOrPut(h) { Label() }
    private var caught = -1
    private fun caughtLocal(): Int = caught

    /**
     * The values arrays (PropertyMap.more) of the block's objects that a later slot access of the block reads again:
     * the local that holds it, while nothing can give the object another array ([afterInst]).
     */
    private val slotArrays = HashMap<Value, Int>()

    override fun beginBlock(b: Block) = slotArrays.clear()

    /** An instruction that may add properties or run code ends what [slotArrays] knows. */
    override fun afterInst(i: Inst) {
        if (slotArrays.isNotEmpty() && i.op != JsIr.STORE_SLOT && i.op != JsIr.CELL_STORE && !g.ops.keepsObjects(i, kinds)) slotArrays.clear()
    }

    /** Whether a slot access of [i]'s object after [i] in its block, its shape still known, finds the same array. */
    private fun slotsReadAgain(i: Inst): Boolean {
        val insts = i.block!!.insts
        val obj = i.inputs[0]
        for (k in insts.indexOf(i) + 1 until insts.size) {
            val n = insts[k]
            if ((n.op == JsIr.LOAD_SLOT || n.op == JsIr.STORE_SLOT) && n.c < 0 && n.b >= PropertyMap.INLINE && n.inputs[0] === obj) return n.known and KnownShapes.SHAPE != 0
            if (n.op != JsIr.STORE_SLOT && n.op != JsIr.CELL_STORE && !g.ops.keepsObjects(n, kinds)) return false
        }
        return false
    }

    /** The graph's data [k], a shape. */
    private fun shape(k: Int) {
        mv.visitVarInsn(ALOAD, dataLocal)
        iconst(k)
        mv.visitInsn(AALOAD)
        mv.visitTypeInsn(CHECKCAST, SHAPE)
    }

    /** Writes [v] into slot [n], an own property's, of the object on the stack. */
    private fun putSlot(n: Int, v: Value) {
        if (kindOf(v) == JT.NUM || kindOf(v) == JT.INT) {
            load(v, JT.NUM)
            if (n < PropertyMap.INLINE) return mv.visitMethodInsn(INVOKESTATIC, PMAP, "putNumber$n", "(L$PMAP;D)V", false)
            iconst(n)
            return mv.visitMethodInsn(INVOKESTATIC, PMAP, "putNumberAt", "(L$PMAP;DI)V", false)
        }
        if (n < PropertyMap.INLINE) {
            load(v, JT.ANY)
            return mv.visitFieldInsn(PUTFIELD, PMAP, "s$n", OBJ)
        }
        mv.visitFieldInsn(GETFIELD, PMAP, "more", CONSTS_D)
        iconst(n - PropertyMap.INLINE)
        load(v, JT.ANY)
        mv.visitInsn(AASTORE)
    }

    /** What slot [n] of the object on the stack holds: a value or a cell. */
    private fun getSlot(n: Int) {
        if (n < PropertyMap.INLINE) mv.visitFieldInsn(GETFIELD, PMAP, "s$n", OBJ)
        else {
            mv.visitFieldInsn(GETFIELD, PMAP, "more", CONSTS_D)
            iconst(n - PropertyMap.INLINE)
            mv.visitInsn(AALOAD)
        }
    }

    /** LOAD_SLOT and STORE_SLOT: a property's slot, read or written once the shapes its cache saw are checked. */
    private fun slot(i: Inst) {
        // the receiver's property map has the shape the cache saw (then the prototypes' do), else an exit
        val l = Label()
        val own = i.c < 0
        val load = i.op == JsIr.LOAD_SLOT
        // (where a cell of the slot is held, every number is written into it: KnownShapes.NUMBER)
        val number = !load && (i.known and KnownShapes.NUMBER != 0 || kindOf(i.inputs[1]) == JT.NUM)
        // (what a number check right after takes, a cell or a box, needs no object)
        val value = load && i !in slotsAsNumbers
        if (i.b >= PropertyMap.INLINE && !number) return slotInArray(i, l, value)
        if (own) ownMap(i, l)
        else {
            val holder = temp()
            receiver(i, holder, l)
            holderOf(i, holder, l)
            mv.visitVarInsn(ALOAD, holder)
        }
        if (load) {
            val map = if (value) temp() else -1
            if (value) {
                mv.visitInsn(DUP)
                mv.visitVarInsn(ASTORE, map)
            }
            getSlot(i.b)
            if (value) slotValue(map, i.b)
            done(i, JT.ANY)
        } else if (number) {
            load(i.inputs[1], JT.NUM)
            if (i.b < PropertyMap.INLINE) mv.visitMethodInsn(INVOKESTATIC, PMAP, "putNumber${i.b}", "(L$PMAP;D)V", false)
            else {
                iconst(i.b)
                mv.visitMethodInsn(INVOKESTATIC, PMAP, "putNumberAt", "(L$PMAP;DI)V", false)
            }
        } else {
            load(i.inputs[1], JT.ANY)
            mv.visitFieldInsn(PUTFIELD, PMAP, "s${i.b}", OBJ)
        }
        if (i.state != null) exits.add(specExit(l, i))
    }

    /** LOAD_SLOTS and STORE_SLOTS: by the receiver's shape, one after the other, own properties in the same slot by one access. */
    private fun slotCases(i: Inst) {
        val store = i.op == JsIr.STORE_SLOTS
        val any = i.b == 1
        val cases = g.data[i.a] as JsIr.SlotCases
        val n = cases.shapes.size
        if (any) storePc(i)
        val miss = Label()
        val end = Label()
        val o = temp()
        val shape = temp()
        val r = temp()
        load(i.inputs[0], JT.ANY)
        mv.visitTypeInsn(INSTANCEOF, "dev/mooner/neonjs/runtime/JSObject")
        mv.visitJumpInsn(IFEQ, miss)
        load(i.inputs[0], JT.ANY)
        mv.visitTypeInsn(CHECKCAST, "dev/mooner/neonjs/runtime/JSObject")
        mv.visitVarInsn(ASTORE, o)
        shapeOf(o)
        mv.visitVarInsn(ASTORE, shape)
        val own = (0 until n).filter { cases.chains[it] < 0 }.groupBy { cases.slots[it] }.mapValues { Label() }
        for (k in 0 until n) {
            mv.visitVarInsn(ALOAD, shape)
            mv.visitVarInsn(ALOAD, dataLocal)
            iconst(cases.shapes[k])
            mv.visitInsn(AALOAD)
            if (cases.chains[k] < 0) {
                mv.visitJumpInsn(IF_ACMPEQ, own[cases.slots[k]]!!)
                continue
            }
            val next = Label()
            mv.visitJumpInsn(IF_ACMPNE, next)
            // (another prototype, or one changed: the shapes are all different, no other case is this one)
            val holder = temp()
            mv.visitVarInsn(ALOAD, o)
            mv.visitVarInsn(ASTORE, holder)
            holderOf(cases.chains[k], holder, true, miss)
            mv.visitVarInsn(ALOAD, holder)
            getSlot(cases.slots[k])
            slotValue(holder, cases.slots[k])
            mv.visitVarInsn(ASTORE, r)
            mv.visitJumpInsn(GOTO, end)
            mv.visitLabel(next)
        }
        mv.visitJumpInsn(GOTO, miss)
        for ((slot, l) in own) {
            mv.visitLabel(l)
            mv.visitVarInsn(ALOAD, o)
            if (store) putSlot(slot, i.inputs[1])
            else {
                getSlot(slot)
                slotValue(o, slot)
                mv.visitVarInsn(ASTORE, r)
            }
            mv.visitJumpInsn(GOTO, end)
        }
        if (any) {
            mv.visitLabel(miss)
            for (v in i.inputs) load(v, JT.ANY)
            if (!emitHelper(if (store) Op.PUT_PROP else Op.GET_PROP, i.pc, cases.site, 0, 0)) throw JitBailout("no code for a property's access")
            if (store) mv.visitInsn(POP) else mv.visitVarInsn(ASTORE, r)
        }
        mv.visitLabel(end)
        if (!store) {
            mv.visitVarInsn(ALOAD, r)
            done(i, JT.ANY)
        }
        if (!any) exits.add(specExit(miss, i))
    }

    /** The slots whose cells this code holds (SLOT_CELL): it leaves them there ([slotValue]). */
    private val cellSlots: Set<Int> by lazy(LazyThreadSafetyMode.NONE) {
        val found = HashSet<Int>()
        for (b in g.blocks) for (i in b.insts) if (i.op == JsIr.SLOT_CELL) found.add(i.b)
        found
    }

    private fun slotCell(i: Inst) {
        val l = Label()
        val none = Label()
        val have = Label()
        val map = temp()
        val t = temp()
        ownMap(i, l)
        mv.visitVarInsn(ASTORE, map)
        mv.visitVarInsn(ALOAD, map)
        getSlot(i.b)
        mv.visitVarInsn(ASTORE, t)
        mv.visitVarInsn(ALOAD, t)
        mv.visitTypeInsn(INSTANCEOF, NUMBER_CELL)
        mv.visitJumpInsn(IFNE, have)
        mv.visitVarInsn(ALOAD, map)
        iconst(i.b)
        mv.visitMethodInsn(INVOKESTATIC, PMAP, "makeCell", "(L$PMAP;I)$OBJ", false)
        mv.visitVarInsn(ASTORE, t)
        mv.visitVarInsn(ALOAD, t)
        mv.visitJumpInsn(IFNULL, none)
        mv.visitLabel(have)
        mv.visitVarInsn(ALOAD, t)
        done(i, JT.ANY)
        if (i.known and KnownShapes.SHAPE == 0) exits.add(specExit(l, i))
        // (no number there: noted where the number check was)
        val check = Inst(JsIr.CHECK_NUMBER, arrayOf(), 0, 0, 0, i.c, i.stmt)
        check.block = i.block
        check.origin = i.origin
        exits.add(specExit(none, check, i.state!!))
    }

    /** [slot] for one of the values array: the array is read once for the block's accesses of the object that follow. */
    private fun slotInArray(i: Inst, l: Label, value: Boolean) {
        val own = i.c < 0
        val held = if (own && i.known and KnownShapes.SHAPE != 0) slotArrays[i.inputs[0]] else null
        val again = own && held == null && slotsReadAgain(i)
        val slots = held ?: if (again) keptTemp() else temp()
        val map = if (value) temp() else -1
        if (held == null) {
            if (own) ownMap(i, l)
            else {
                val holder = temp()
                receiver(i, holder, l)
                holderOf(i, holder, l)
                mv.visitVarInsn(ALOAD, holder)
            }
            if (value) {
                mv.visitInsn(DUP)
                mv.visitVarInsn(ASTORE, map)
            }
            mv.visitFieldInsn(GETFIELD, PMAP, "more", CONSTS_D)
            mv.visitVarInsn(ASTORE, slots)
            if (again) slotArrays[i.inputs[0]] = slots
        } else if (value) {
            load(i.inputs[0], JT.ANY)
            mv.visitTypeInsn(CHECKCAST, PMAP)
            mv.visitVarInsn(ASTORE, map)
        }
        mv.visitVarInsn(ALOAD, slots)
        iconst(i.b - PropertyMap.INLINE)
        if (i.op == JsIr.LOAD_SLOT) {
            mv.visitInsn(AALOAD)
            if (value) slotValue(map, i.b)
            done(i, JT.ANY)
        } else {
            load(i.inputs[1], JT.ANY)
            mv.visitInsn(AASTORE)
        }
        if (i.state != null) exits.add(specExit(l, i))
    }

    /**
     * The receiver of [i], an own property's access, on the stack: of the shape the cache saw (where not known already),
     * else to [exit]. (An object without a map has no property: never that shape.)
     */
    private fun ownMap(i: Inst, exit: Label) {
        val known = i.known and KnownShapes.SHAPE != 0
        load(i.inputs[0], JT.ANY)
        if (!known) {
            mv.visitTypeInsn(INSTANCEOF, "dev/mooner/neonjs/runtime/JSObject")
            mv.visitJumpInsn(IFEQ, exit)
            load(i.inputs[0], JT.ANY)
        }
        mv.visitTypeInsn(CHECKCAST, "dev/mooner/neonjs/runtime/JSObject")
        if (known) return
        val map = temp()
        mv.visitVarInsn(ASTORE, map)
        mv.visitVarInsn(ALOAD, map)
        mv.visitFieldInsn(GETFIELD, PMAP, "shape", "Ldev/mooner/neonjs/runtime/Shape;")
        mv.visitVarInsn(ALOAD, dataLocal)
        iconst(i.a)
        mv.visitInsn(AALOAD)
        mv.visitJumpInsn(IF_ACMPNE, exit)
        mv.visitVarInsn(ALOAD, map)
    }

    /**
     * What slot [n] of the object in local [map] holds, on the stack, as a value: a cell's number (PropertyMap.NumberCell)
     * for the cell. Whether the object has cells at all is tested first. The slot gets the box, for the next read, unless
     * this code holds cells of that slot.
     */
    private fun slotValue(map: Int, n: Int) {
        val value = Label()
        mv.visitVarInsn(ALOAD, map)
        mv.visitFieldInsn(GETFIELD, PMAP, "special", "I")
        iconst(JSObject.CELLS)
        mv.visitInsn(IAND)
        mv.visitJumpInsn(IFEQ, value)
        mv.visitInsn(DUP)
        mv.visitTypeInsn(INSTANCEOF, NUMBER_CELL)
        mv.visitJumpInsn(IFEQ, value)
        mv.visitInsn(POP)
        mv.visitVarInsn(ALOAD, map)
        iconst(n)
        mv.visitMethodInsn(INVOKESTATIC, PMAP, if (n in cellSlots) "cellValueAt" else "cellAt", "(L$PMAP;I)$OBJ", false)
        mv.visitLabel(value)
    }

    /** From the receiver of LOAD_SLOT [i] in local [holder] to the prototype that holds the property, each with the shape the cache saw (where not known already). */
    private fun holderOf(i: Inst, holder: Int, l: Label) = holderOf(i.c, holder, i.known and KnownShapes.CHAIN == 0, l)

    private fun holderOf(shapes: Int, holder: Int, check: Boolean, l: Label) {
        val chain = g.data[shapes] as Array<*>
        for (k in chain.indices) {
            mv.visitVarInsn(ALOAD, holder)
            mv.visitFieldInsn(GETFIELD, "dev/mooner/neonjs/runtime/JSObject", "proto", "Ldev/mooner/neonjs/runtime/JSObject;")
            if (!check) {
                mv.visitVarInsn(ASTORE, holder)
                continue
            }
            mv.visitInsn(DUP)
            mv.visitVarInsn(ASTORE, holder)
            mv.visitJumpInsn(IFNULL, l)
            mv.visitVarInsn(ALOAD, dataLocal)
            iconst(shapes)
            mv.visitInsn(AALOAD)
            mv.visitTypeInsn(CHECKCAST, "[Ljava/lang/Object;")
            iconst(k)
            mv.visitInsn(AALOAD)
            val t = temp()
            mv.visitVarInsn(ASTORE, t)
            shapeCheckWith(holder, t, l)
        }
    }

    /**
     * The LOAD_SLOTs, ENV_LOADs and LOAD_GLOBAL_LEXs whose only use is the CHECK_NUMBER or CHECK_INT32 right after them
     * (and its exit): their local holds what the slot
     * does, a cell or a box, and the check takes either ([slotNumber]). A cell changes with the next write of the slot,
     * so no other instruction may see it.
     */
    private val slotsAsNumbers: Set<Inst> by lazy(LazyThreadSafetyMode.NONE) {
        readByNextOnly { e, c ->
            c.state != null && (c.op == JsIr.CHECK_NUMBER || c.op == JsIr.CHECK_INT32) &&
                (e.op == JsIr.LOAD_SLOT && !JsIr.lazySlot(g, e) || e.op == JsIr.ENV_LOAD && e.c and JsIr.ENV_CONSTANT == 0 || e.op == JsIr.LOAD_GLOBAL_LEX && e.c == 0)
        }
    }

    /** CHECK_NUMBER or CHECK_INT32 [c] of LOAD_SLOT or ENV_LOAD [e], one of [slotsAsNumbers]. */
    private fun slotNumber(e: Inst, c: Inst) {
        val l = Label()
        val box = Label()
        val have = Label()
        load(e, JT.ANY)
        mv.visitTypeInsn(INSTANCEOF, NUMBER_CELL)
        mv.visitJumpInsn(IFEQ, box)
        load(e, JT.ANY)
        mv.visitTypeInsn(CHECKCAST, NUMBER_CELL)
        mv.visitFieldInsn(GETFIELD, NUMBER_CELL, "value", "D")
        mv.visitJumpInsn(GOTO, have)
        mv.visitLabel(box)
        load(e, JT.ANY)
        mv.visitTypeInsn(INSTANCEOF, "java/lang/Double")
        mv.visitJumpInsn(IFEQ, l)
        load(e, JT.ANY)
        unboxNum()
        mv.visitLabel(have)
        if (c.op == JsIr.CHECK_INT32) {
            val d = tempD()
            val int = Label()
            mv.visitVarInsn(DSTORE, d)
            mv.visitVarInsn(DLOAD, d)
            rt("isInt32", "(D)Z")
            mv.visitJumpInsn(IFNE, int)
            // (the check's exit takes the value, not the cell)
            mv.visitVarInsn(DLOAD, d)
            mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false)
            done(e, JT.ANY)
            mv.visitJumpInsn(GOTO, l)
            mv.visitLabel(int)
            mv.visitVarInsn(DLOAD, d)
            mv.visitInsn(D2I)
            done(c, JT.INT)
        } else done(c, JT.NUM)
        // (where the read may exit, to its state before it: the interpreter reads the slot again, and the two exits
        // share their code)
        exits.add(specExit(l, c, e.state ?: c.state!!))
    }

    override fun otherTerminator(i: Inst): Boolean {
        when (i.op) {
            Ir.THROW -> {
                storePc(i)
                load(i.inputs[0], JT.ANY)
                rt("throwValue", "($OBJ)Ljava/lang/Throwable;")
                throwOrJump(i)
            }
            Ir.THROW_ERROR -> {
                storePc(i)
                iconst(i.a)
                iconst(i.b)
                consts()
                rt("throwError", "(II$CONSTS_D)Ljava/lang/Throwable;")
                throwOrJump(i)
            }
            else -> return false
        }
        return true
    }

    private fun dataOf(em: JsEmit, k: Int) {
        em.mv.visitVarInsn(ALOAD, 0)
        em.mv.visitFieldInsn(GETFIELD, SUPER, "data", CONSTS_D)
        em.iconst(k)
        em.mv.visitInsn(AALOAD)
    }

    /** An environment, made with its parent, then given its variables: one may be a function over it. */
    override fun holdsItself(v: Inst) = v.op == JsIr.HELD_ENV

    override fun allocateEmpty(em: Emit, v: Inst) {
        em as JsEmit
        dataOf(em, v.a)
        em.rt("heldEnv", "($OBJ$OBJ)$OBJ")
    }

    override fun fillVirtual(em: Emit, v: Inst) = (em as JsEmit).rt("heldVariable", "(${OBJ}I$OBJ)V")

    override fun allocateVirtual(em: Emit, v: Inst) {
        em as JsEmit
        if (v.op == JsIr.HELD_CHAR) return em.rt(if (v.a == JsIr.CHAR_OPEN) "heldElement" else "heldChar", "($CONSTS_D)$OBJ")
        if (v.op == JsIr.HELD_NUMBER) {
            em.iconst(v.a)
            return em.rt("heldNumber", "(${CONSTS_D}I)$OBJ")
        }
        if (v.op == JsIr.HELD_BIG) {
            em.iconst(v.a)
            em.iconst(v.c)
            return em.rt("heldBig", "(${CONSTS_D}II)$OBJ")
        }
        if (v.op == JsIr.ARRAY_LITERAL) {
            em.mv.visitVarInsn(ALOAD, L_FRAME)
            return em.rt("arrayLiteral", "($CONSTS_D$FRAME_D)$OBJ")
        }
        if (v.op == JsIr.HELD_OBJECT) {
            em.mv.visitVarInsn(ALOAD, 0)
            em.mv.visitFieldInsn(GETFIELD, SUPER, "data", CONSTS_D)
            em.iconst(v.a)
            em.mv.visitInsn(AALOAD)
            return em.rt("heldObject", "($CONSTS_D$OBJ)$OBJ")
        }
        if (v.op == JsIr.HELD_CLOSURE) {
            dataOf(em, v.a)
            em.mv.visitVarInsn(ALOAD, L_FRAME)
            return em.rt("heldClosure", "($CONSTS_D$OBJ$FRAME_D)$OBJ")
        }
        if (v.op == JsIr.HELD_REGEXP) {
            dataOf(em, v.a)
            em.mv.visitVarInsn(ALOAD, L_FRAME)
            return em.rt("heldRegExp", "($CONSTS_D$OBJ$FRAME_D)$OBJ")
        }
        if (v.op == JsIr.HELD_ENTRY) {
            em.iconst(0)
            em.mv.visitInsn(AALOAD)
            em.mv.visitVarInsn(ALOAD, L_FRAME)
            return em.rt("heldEntry", "($OBJ$FRAME_D)$OBJ")
        }
        if (v.op == JsIr.HELD_ITERATOR) {
            em.iconst(v.a)
            em.iconst(v.b)
            em.mv.visitVarInsn(ALOAD, L_FRAME)
            return em.rt("heldIterator", "(${CONSTS_D}II$FRAME_D)$OBJ")
        }
        // an object literal (NEW_OBJECT_LITERAL): its site, from the constants of its code
        constantsOf(em, ScalarReplacement.codeOf(g, v))
        em.iconst(v.a)
        em.mv.visitInsn(AALOAD)
        em.mv.visitVarInsn(ALOAD, L_FRAME)
        em.rt("newObjectLiteral", "([$OBJ$OBJ$FRAME_D)$OBJ")
    }

    override fun inlinedRecord(em: Emit, site: InlineSite, state: FrameState, inner: Int, value: (Value) -> Unit, array: (Array<Value>) -> Unit) {
        // Deopt.Inlined: the closure, `this`, the arguments, the environment, then where the body is
        value(site.fn)
        value(site.thisValue)
        array(site.args)
        // (where the body has another by now, that)
        value((if (site.hidden > 0) hiddenOf(state, 0) else null) ?: site.env)
        em.iconst(state.pc)
        array(slotsOf(state))
        em.mv.visitVarInsn(ALOAD, inner)
        em.rt(if (site.flags and SITE_TAIL != 0) "inlinedTail" else "inlined", "($OBJ$OBJ$CONSTS_D${OBJ}I$CONSTS_D$OBJ)$OBJ")
    }

    override fun suspendCall(em: Emit, i: Inst, value: (Value) -> Unit) {
        // JitRt.suspend(frame, pc, sp, value, kind, its pc)
        if (i.inputs.isEmpty()) em.mv.visitInsn(ACONST_NULL) else value(i.inputs[0])
        em.iconst(i.a)
        em.iconst(i.pc)
        em.rt("suspend", "(${FRAME_D}II${OBJ}II)$OBJ")
    }

    override fun leaveHidden(em: Emit, k: Int, value: () -> Unit) {
        em.mv.visitVarInsn(ALOAD, L_FRAME)
        em.mv.visitTypeInsn(CHECKCAST, FRAME)
        value()
        em.mv.visitTypeInsn(CHECKCAST, ENV)
        em.mv.visitFieldInsn(PUTFIELD, FRAME, "env", ENV_D)
    }

    /** The environment of an activation that has one throughout (code with scopes of its own has it as a register). */
    override fun fromFrame(v: Value): Boolean = v is Inst && v.op == JsIr.FRAME_ENV && g.hidden == 0

    override fun loadHidden(k: Int) {
        frame()
        mv.visitFieldInsn(GETFIELD, FRAME, "env", ENV_D)
    }

    override fun stressExit(em: Emit) = em.rt("deoptChain", "(${FRAME_D}I$CONSTS_D$OBJ)$OBJ")

    override fun newEmitter(m: MethodVisitor, first: Int): Emit = object : JvmEmitter(m), JsEmit {
        var top = first
        override fun alloc(n: Int): Int = top.also { top += n }
    }

    override val deadValue: Any? get() = Undefined

    override fun backEdgeTargets(): IntArray = JvmCompiler.backEdgeTargets(g.code.code)
}
