package dev.mooner.neonjs.interop

import dev.mooner.neonjs.HostAccess
import dev.mooner.neonjs.jit.CodeDefiner
import dev.mooner.neonjs.jit.CodeDefiners
import dev.mooner.neonjs.jit.GeneratedClass
import dev.mooner.neonjs.runtime.Null
import dev.mooner.neonjs.runtime.Undefined
import dev.mooner.neonjs.runtime.JSBigInt
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type
import java.lang.reflect.Field
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A generated class calling one host method, or reading one host field, without reflection: what a member called
 * often gets ([HostInvokers]). Reflection costs a call about 110ns on ART, and its conversions go through the general
 * [HostBridge.toHost] and [HostBridge.toJS] for every value.
 *
 * [call] does what [HostBridge.invoke] does for arguments [HostBridge.selectIndex] would accept: it converts the
 * arguments (the common kinds in place: a number for a `double` or an `int`, a string for a `String`, a host object for
 * its class; the others through the bridge), calls the member and converts the result. It returns [NOT_APPLICABLE],
 * having done nothing, where the call is not one of the member (another number of arguments, an argument the parameter
 * does not take, a receiver of another class): the reflective path then decides, and reports.
 *
 * The generated classes name no engine type but this one, which their class loader finds for them
 * ([HostInvokers.BridgeLoader]): the bridge is passed as an `Object`.
 */
abstract class HostInvoker {
    /** The parameter types of the method (none for a field) and their generic types, as the bridge's conversions take them. */
    @JvmField internal var sig: HostBridge.Sig? = null

    /** The member this calls or reads. */
    @JvmField internal var member: Member? = null

    /**
     * Whether a call through this has returned: its code links, so [call] throws nothing but what the member throws
     * (the optimizing tier's code calls it without [HostBridge.direct] around it).
     */
    @JvmField internal var proven = false

    abstract fun call(bridge: Any, target: Any?, args: Array<Any?>): Any?

    /**
     * Thrown out of [call] where the generated code itself does not link (a type of the member its class loader does
     * not see as the member's class does): nothing was called, and the member goes back to reflection for good.
     */
    internal class LinkFailure(cause: Throwable) : RuntimeException(null, cause, false, false)

    companion object {
        /** What [call] returns where the call is not the member's to take. */
        @JvmField val NOT_APPLICABLE: Any = Any()
        @JvmField val UNDEFINED: Any = Undefined
        @JvmField val NULL: Any = Null

        /** Whether parameter [i] of [self] takes [v] ([HostBridge.cost]). */
        @JvmStatic fun applicable(bridge: Any, self: HostInvoker, v: Any?, i: Int): Boolean =
            (bridge as HostBridge).cost(v, self.sig!!.params[i]) != HostBridge.IMPOSSIBLE

        /** [v] as parameter [i] of [self] ([HostBridge.toHost]). */
        @JvmStatic fun convert(bridge: Any, self: HostInvoker, v: Any?, i: Int): Any? {
            val s = self.sig!!
            return (bridge as HostBridge).toHost(v, s.params[i], s.generic(i))
        }

        @JvmStatic fun toJS(bridge: Any, v: Any?): Any? = (bridge as HostBridge).toJS(v)

        /** [v] of a class whose instances are host objects and nothing else ([HostInvokers.alwaysWrapped]): its wrapper. */
        @JvmStatic fun wrap(bridge: Any, v: Any?): Any = if (v == null) Null else (bridge as HostBridge).wrap(v)

        /** A `long` result, as [HostBridge.toJS] gives it. */
        @JvmStatic fun ofLong(v: Long): Any =
            if (v in -HostBridge.MAX_SAFE_LONG..HostBridge.MAX_SAFE_LONG) v.toDouble() else JSBigInt.of(v)

        @JvmStatic fun ofChar(c: Char): Any = c.toString()

        /** The host object [v] wraps, or null. */
        @JvmStatic fun hostTarget(v: Any?): Any? = if (v is HostObject) v.target else null

        /**
         * What [self] throws for [t], thrown by the call of its member: the host's exception as [HostBridge.hostError]
         * maps it, or a [LinkFailure] where the generated code's own reference to the member failed to resolve.
         */
        @JvmStatic fun error(bridge: Any, self: HostInvoker, t: Throwable): Throwable {
            if (t is LinkageError) {
                val top = t.stackTrace.firstOrNull()
                if (top == null || top.className == self.javaClass.name) return LinkFailure(t)
            }
            return (bridge as HostBridge).hostError(t)
        }
    }
}

/** What holds the invoker of a member once it is made: a method's [HostBridge.Sig], a field's [HostMember]. */
internal interface InvokerSlot {
    var invoker: HostInvoker?
}

/**
 * Makes [HostInvoker]s for the members a context calls often: after [threshold] calls of one, on a background thread,
 * a batch at a time (on Android a batch is one dex file and one class loader). A policy's invokers are shared by the
 * contexts using it ([HostAccess.invokers]): the access checks of a member are made when its class is collected
 * ([HostClassInfo]), before any call, and an invoker calls that very member.
 *
 * No invoker is made (the member stays on reflection) for a varargs method, a member with a type the generated class
 * could not name (not public), or a method that looks at its caller (see [looksAtCaller]): its caller would be the
 * generated class rather than the engine.
 *
 * `-Dneonjs.interop.invokers=false` turns them off; `-Dneonjs.interop.invokerThreshold=0` makes each one at the first
 * call, on the calling thread (tests: every call then goes through generated code).
 */
internal object HostInvokers {
    val ENABLED = System.getProperty("neonjs.interop.invokers") != "false"
    /** The calls of a member before its invoker is asked for; 0: at the first call, on the calling thread (tests set it). */
    @JvmField var threshold: Int = Integer.getInteger("neonjs.interop.invokerThreshold", 256)
    private const val MAX_PARAMS = 8
    private const val MAX_BATCH = 32

    private const val PREFIX = "dev.mooner.neonjs.invokers."
    private val counter = AtomicInteger()
    private val BASE = Type.getInternalName(HostInvoker::class.java)
    private const val OBJ = "Ljava/lang/Object;"
    private val FAILED = Any()

    /** Members made and failed so far (all policies), for tests and `-Dneonjs.jit.stats`. */
    @JvmField val made = AtomicInteger()
    @JvmField val refused = AtomicInteger()

    /**
     * Parent of the generated classes' loaders: the member's class's own loader, except for [HostInvoker], which that
     * loader may not see (or may see another copy of).
     */
    private class BridgeLoader(parent: ClassLoader?) : ClassLoader(parent) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (name == HostInvoker::class.java.name) return HostInvoker::class.java
            return super.loadClass(name, resolve)
        }
    }

    private class Request(
        @JvmField val member: Member,
        @JvmField val access: HostAccess,
        @JvmField val definer: CodeDefiner,
        @JvmField val valueClass: Class<*>,
        @JvmField val slot: InvokerSlot,
    )

    private val pending = ConcurrentLinkedQueue<Request>()

    private val worker = ThreadPoolExecutor(
        1, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue(),
        { r -> Thread(r, "neonjs-host").also { it.isDaemon = true; it.priority = Thread.NORM_PRIORITY - 1 } },
    ).also { it.allowCoreThreadTimeOut(true) }

    // two permanent implementations, linked before any generated one: see dev.mooner.neonjs.jit.ArtCha
    private object None : HostInvoker() {
        override fun call(bridge: Any, target: Any?, args: Array<Any?>): Any? = NOT_APPLICABLE
    }

    private object AlsoNone : HostInvoker() {
        override fun call(bridge: Any, target: Any?, args: Array<Any?>): Any? = NOT_APPLICABLE
    }

    private val permanent = arrayOf<HostInvoker>(None, AlsoNone)

    /**
     * Asks for the invoker of [member] (a Method or a Field) for [slot], which gets it once made: at once where the
     * policy has it already, else from the background thread (or from this call, with a [threshold] of 0).
     */
    fun request(bridge: HostBridge, member: Member, slot: InvokerSlot) {
        if (!ENABLED || !bridge.directCalls) return
        // (not even a refusal is noted for an adapter's member: the note would keep its class, see eligible)
        if (Adapters.isAdapter(member.declaringClass)) return
        val access = bridge.access
        val known = access.invokers[member]
        if (known != null) {
            if (known is HostInvoker) slot.invoker = known
            return
        }
        val req = Request(member, access, bridge.realm.agent.config.codeDefiner ?: CodeDefiners.default, bridge.gate.valueClass, slot)
        if (threshold <= 0) {
            make(listOf(req))
            return
        }
        pending.add(req)
        try {
            worker.execute(::drain)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // (never: the queue is unbounded and the executor is not shut down)
        }
    }

    /** [aux] (what a property site's cache holds) where it is a host member, else null. */
    fun memberOf(aux: Any?): Any? = aux as? HostMember

    /** Whether [member] (a HostMember) is a method of one overload: the ones an invoker decides alone. */
    fun singleMethod(member: Any): Boolean = (member as HostMember).methods.let { it != null && it.size == 1 && !it[0].isVarArgs }

    /** Whether [member] (a HostMember) is a field or a bean property: read, not called. */
    fun readMember(member: Any): Boolean = (member as HostMember).methods == null

    /** Runs [task] on the background thread invokers are made on (generated implementations of interfaces: [Implementations]). */
    fun inBackground(task: () -> Unit) {
        try {
            worker.execute {
                try {
                    task()
                } catch (e: Throwable) {
                    if (System.getProperty("neonjs.jit.debug") != null) e.printStackTrace()
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // (never: the queue is unbounded and the executor is not shut down)
        }
    }

    /** [inv] did not link ([HostInvoker.LinkFailure]): its member stays on reflection under [access]. */
    fun failed(access: HostAccess, inv: HostInvoker) {
        inv.member?.let { access.invokers[it] = FAILED }
    }

    private fun drain() {
        val batch = ArrayList<Request>(MAX_BATCH)
        while (true) {
            batch.clear()
            while (batch.size < MAX_BATCH) batch.add(pending.poll() ?: break)
            if (batch.isEmpty()) return
            try {
                make(batch)
            } catch (e: Throwable) {
                if (System.getProperty("neonjs.jit.debug") != null) e.printStackTrace()
            }
        }
    }

    /** Makes the invokers of [batch] that are not made yet, those of one class loader and definer together. */
    private fun make(batch: List<Request>) {
        permanent.size
        val todo = LinkedHashMap<Member, Request>()
        for (r in batch) {
            val known = r.access.invokers[r.member]
            if (known is HostInvoker) r.slot.invoker = known
            else if (known == null && r.member !in todo) {
                if (CodeDefiners.isUsable(r.definer) && eligible(r.member, r.valueClass)) todo[r.member] = r
                else refuse(r)
            }
        }
        val groups = todo.values.groupBy { Triple(it.member.declaringClass.classLoader, it.definer, it.access) }
        for ((key, reqs) in groups) {
            val definer = key.second
            val version = minOf(V21, definer.classFileVersion)
            val classes = reqs.map { r ->
                val name = "${PREFIX}HostInvoker${counter.incrementAndGet()}"
                GeneratedClass(name, emit(name.replace('.', '/'), r.member, r.access, r.valueClass, version))
            }
            val parent = BridgeLoader(key.first ?: HostInvokers::class.java.classLoader)
            val defined: List<Class<*>?> = try {
                definer.defineAll(classes, parent)
            } catch (_: Throwable) {
                // one of the batch may be at fault: each on its own
                classes.map { c ->
                    try {
                        definer.define(c.name, c.bytes, parent)
                    } catch (_: Throwable) {
                        null
                    }
                }
            }
            for ((i, r) in reqs.withIndex()) {
                val inv = try {
                    defined[i]?.getDeclaredConstructor()?.newInstance() as? HostInvoker
                } catch (_: Throwable) {
                    null
                }
                if (inv == null) {
                    refuse(r)
                    continue
                }
                inv.member = r.member
                if (r.member is Method) inv.sig = HostBridge.Sig(r.member)
                r.access.invokers[r.member] = inv
                made.incrementAndGet()
            }
        }
        // (requests of one member from several contexts: the later ones find what the first made)
        for (r in batch) (r.access.invokers[r.member] as? HostInvoker)?.let { r.slot.invoker = it }
    }

    private fun refuse(r: Request) {
        r.access.invokers[r.member] = FAILED
        refused.incrementAndGet()
    }

    // ------------------------------------------------------------------ which members

    private fun eligible(member: Member, valueClass: Class<*>): Boolean {
        // a Java.extend adapter's class lives as long as its context: an invoker, kept by the policy for good
        // (HostAccess.invokers), would keep the class, its loader and itself in the process after it
        if (Adapters.isAdapter(member.declaringClass)) return false
        if (!linkable(member.declaringClass)) return false
        if (member is Field) return linkable(member.type)
        val m = member as Method
        if (m.isVarArgs || m.parameterCount > MAX_PARAMS) return false
        if (!linkable(m.returnType) || m.parameterTypes.any { !linkable(it) }) return false
        return !looksAtCaller(m)
    }

    /** Whether generated code in another class loader and package may name [t]: public all the way out, and exported. */
    fun linkable(t: Class<*>): Boolean {
        var c = t
        while (c.isArray) c = c.componentType
        if (c.isPrimitive) return true
        var x: Class<*>? = c
        while (x != null) {
            if (!Modifier.isPublic(x.modifiers)) return false
            x = x.enclosingClass
        }
        return HostClassInfo.isExported(c)
    }

    /** The platform's classes whose methods act on behalf of their caller (its class loader, its module, its access). */
    private val CALLER_SENSITIVE_CLASSES = setOf(
        "java.lang.Class", "java.lang.ClassLoader", "java.lang.Thread", "java.lang.System", "java.lang.Runtime",
        "java.lang.Module", "java.lang.ModuleLayer", "java.lang.Package", "java.lang.StackWalker", "java.lang.SecurityManager",
        "java.lang.ProcessBuilder", "java.lang.Process", "java.util.ServiceLoader", "java.util.ResourceBundle",
        "java.sql.DriverManager", "java.io.ObjectInputStream", "java.io.ObjectOutputStream", "java.io.ObjectStreamClass",
    )
    private val CALLER_SENSITIVE_PACKAGES = listOf(
        "java.lang.reflect.", "java.lang.invoke.", "java.security.", "java.util.logging.", "java.util.concurrent.atomic.",
        "javax.security.", "sun.", "jdk.internal.", "dalvik.", "libcore.",
    )

    /**
     * Whether [m] may look at its caller: a method the platform marks so (`@CallerSensitive`), or one of the platform's
     * classes whose methods do. Reflection calls such a method on behalf of the engine; generated code would be the
     * caller itself.
     */
    private fun looksAtCaller(m: Method): Boolean {
        val d = m.declaringClass
        // (the classes an application or a library brings act for themselves: their loader is not the platform's)
        val loader = d.classLoader
        if (loader != null && loader !== BOOT_LOADER && loader !== PLATFORM_LOADER) return false
        val n = d.name
        if (n in CALLER_SENSITIVE_CLASSES || CALLER_SENSITIVE_PACKAGES.any { n.startsWith(it) }) return true
        return try {
            m.declaredAnnotations.any { it.annotationClass.java.name.endsWith("CallerSensitive") }
        } catch (_: Throwable) {
            true
        }
    }

    /** The loader of the platform's core classes as they report it: null on a JVM, the boot class loader's object on Android. */
    private val BOOT_LOADER: ClassLoader? = Any::class.java.classLoader

    private val PLATFORM_LOADER: ClassLoader? = try {
        ClassLoader::class.java.getMethod("getPlatformClassLoader").invoke(null) as ClassLoader?
    } catch (_: Throwable) {
        null
    }

    // ------------------------------------------------------------------ the generated class

    private fun emit(internal: String, member: Member, access: HostAccess, valueClass: Class<*>, version: Int): ByteArray {
        val cw = object : ClassWriter(COMPUTE_FRAMES or COMPUTE_MAXS) {
            // the generated code merges no two distinct reference types; no class is loaded here
            override fun getCommonSuperClass(type1: String, type2: String): String = "java/lang/Object"
        }
        cw.visit(version, ACC_PUBLIC or ACC_FINAL or ACC_SUPER or ACC_SYNTHETIC, internal, null, BASE, null)
        val init = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null)
        init.visitCode()
        init.visitVarInsn(ALOAD, 0)
        init.visitMethodInsn(INVOKESPECIAL, BASE, "<init>", "()V", false)
        init.visitInsn(RETURN)
        init.visitMaxs(0, 0)
        init.visitEnd()
        val mv = cw.visitMethod(ACC_PUBLIC or ACC_FINAL, "call", "($OBJ$OBJ[$OBJ)$OBJ", null, null)
        mv.visitCode()
        if (member is Field) emitRead(mv, member, valueClass) else emitCall(mv, member as Method, access, valueClass)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
        cw.visitEnd()
        return cw.toByteArray()
    }

    // locals of call: 0 this, 1 bridge, 2 target, 3 args
    private const val BRIDGE = 1
    private const val TARGET = 2
    private const val ARGS = 3

    private fun notApplicable(mv: MethodVisitor) {
        mv.visitFieldInsn(GETSTATIC, BASE, "NOT_APPLICABLE", OBJ)
        mv.visitInsn(ARETURN)
    }

    /** The receiver of an instance member on the stack as its class, or NOT_APPLICABLE returned. */
    private fun receiver(mv: MethodVisitor, member: Member) {
        if (Modifier.isStatic(member.modifiers)) return
        val owner = Type.getInternalName(member.declaringClass)
        val ok = Label()
        mv.visitVarInsn(ALOAD, TARGET)
        mv.visitTypeInsn(INSTANCEOF, owner)
        mv.visitJumpInsn(IFNE, ok)
        notApplicable(mv)
        mv.visitLabel(ok)
    }

    private fun emitRead(mv: MethodVisitor, f: Field, valueClass: Class<*>) {
        val owner = Type.getInternalName(f.declaringClass)
        val desc = Type.getDescriptor(f.type)
        if (Modifier.isStatic(f.modifiers)) {
            mv.visitFieldInsn(GETSTATIC, owner, f.name, desc)
        } else {
            receiver(mv, f)
            mv.visitVarInsn(ALOAD, TARGET)
            mv.visitTypeInsn(CHECKCAST, owner)
            mv.visitFieldInsn(GETFIELD, owner, f.name, desc)
        }
        result(mv, f.type, valueClass)
        mv.visitInsn(ARETURN)
    }

    private fun emitCall(mv: MethodVisitor, m: Method, access: HostAccess, valueClass: Class<*>) {
        val params = m.parameterTypes
        val n = params.size
        val owner = Type.getInternalName(m.declaringClass)
        // args.length == n
        val arity = Label()
        mv.visitVarInsn(ALOAD, ARGS)
        mv.visitInsn(ARRAYLENGTH)
        pushInt(mv, n)
        mv.visitJumpInsn(IF_ICMPEQ, arity)
        notApplicable(mv)
        mv.visitLabel(arity)
        receiver(mv, m)

        // locals: the mask of arguments converted by the bridge, then each argument and its converted value
        var next = 4
        val slow = next++
        val argAt = IntArray(n)
        val valAt = IntArray(n)
        for (i in 0 until n) {
            argAt[i] = next++
            valAt[i] = next
            next += Type.getType(params[i]).size
        }
        val scratch = next
        next += 2
        val general = BooleanArray(n)
        mv.visitInsn(ICONST_0)
        mv.visitVarInsn(ISTORE, slow)

        // the arguments whose kind the parameter takes as it is; for the others, whether it takes them at all
        for (i in 0 until n) {
            val p = params[i]
            val t = Type.getType(p)
            mv.visitVarInsn(ALOAD, ARGS)
            pushInt(mv, i)
            mv.visitInsn(AALOAD)
            mv.visitVarInsn(ASTORE, argAt[i])
            val mapped = access.mappings.isNotEmpty() && access.mappings[boxed(p) ?: p]?.isNotEmpty() == true
            val done = Label()
            val other = Label()
            val fast = !mapped && p != valueClass && fastKind(mv, p, argAt[i], valAt[i], scratch, other)
            if (fast) mv.visitJumpInsn(GOTO, done)
            mv.visitLabel(other)
            general[i] = true
            // (a default, so that the local has its type on both paths)
            when (t.sort) {
                Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT -> mv.visitInsn(ICONST_0)
                Type.LONG -> mv.visitInsn(LCONST_0)
                Type.FLOAT -> mv.visitInsn(FCONST_0)
                Type.DOUBLE -> mv.visitInsn(DCONST_0)
                else -> {
                    mv.visitInsn(ACONST_NULL)
                    mv.visitTypeInsn(CHECKCAST, t.internalName)
                }
            }
            mv.visitVarInsn(t.getOpcode(ISTORE), valAt[i])
            // an Object parameter takes every value
            if (p != Any::class.java || mapped) {
                val takes = Label()
                mv.visitVarInsn(ALOAD, BRIDGE)
                mv.visitVarInsn(ALOAD, 0)
                mv.visitVarInsn(ALOAD, argAt[i])
                pushInt(mv, i)
                mv.visitMethodInsn(INVOKESTATIC, BASE, "applicable", "($OBJ L$BASE;${OBJ}I)Z".replace(" ", ""), false)
                mv.visitJumpInsn(IFNE, takes)
                notApplicable(mv)
                mv.visitLabel(takes)
            }
            mv.visitVarInsn(ILOAD, slow)
            pushInt(mv, 1 shl i)
            mv.visitInsn(IOR)
            mv.visitVarInsn(ISTORE, slow)
            mv.visitLabel(done)
        }

        // then the bridge's conversions, in order (they may run code: no argument is converted before all are known to be taken)
        for (i in 0 until n) {
            if (!general[i]) continue
            val p = params[i]
            val t = Type.getType(p)
            val skip = Label()
            mv.visitVarInsn(ILOAD, slow)
            pushInt(mv, 1 shl i)
            mv.visitInsn(IAND)
            mv.visitJumpInsn(IFEQ, skip)
            mv.visitVarInsn(ALOAD, BRIDGE)
            mv.visitVarInsn(ALOAD, 0)
            mv.visitVarInsn(ALOAD, argAt[i])
            pushInt(mv, i)
            mv.visitMethodInsn(INVOKESTATIC, BASE, "convert", "(${OBJ}L$BASE;${OBJ}I)$OBJ", false)
            mv.visitVarInsn(ASTORE, scratch)
            val box = boxed(p)
            val right = Label()
            if (box != null) {
                // the boxed value of the parameter's own type, as the bridge converts to a primitive
                val b = Type.getInternalName(box)
                mv.visitVarInsn(ALOAD, scratch)
                mv.visitTypeInsn(INSTANCEOF, b)
                mv.visitJumpInsn(IFNE, right)
                notApplicable(mv)
                mv.visitLabel(right)
                mv.visitVarInsn(ALOAD, scratch)
                mv.visitTypeInsn(CHECKCAST, b)
                mv.visitMethodInsn(INVOKEVIRTUAL, b, "${p.name}Value", "()${t.descriptor}", false)
            } else {
                mv.visitVarInsn(ALOAD, scratch)
                mv.visitJumpInsn(IFNULL, right)
                mv.visitVarInsn(ALOAD, scratch)
                mv.visitTypeInsn(INSTANCEOF, t.internalName)
                mv.visitJumpInsn(IFNE, right)
                notApplicable(mv)
                mv.visitLabel(right)
                mv.visitVarInsn(ALOAD, scratch)
                mv.visitTypeInsn(CHECKCAST, t.internalName)
            }
            mv.visitVarInsn(t.getOpcode(ISTORE), valAt[i])
            mv.visitLabel(skip)
        }

        // the call: what it throws is the host's (or the generated code's own failure to link)
        val static = Modifier.isStatic(m.modifiers)
        if (!static) {
            mv.visitVarInsn(ALOAD, TARGET)
            mv.visitTypeInsn(CHECKCAST, owner)
        }
        for (i in 0 until n) mv.visitVarInsn(Type.getType(params[i]).getOpcode(ILOAD), valAt[i])
        val from = Label()
        val to = Label()
        val handler = Label()
        val after = Label()
        mv.visitTryCatchBlock(from, to, handler, "java/lang/Throwable")
        mv.visitLabel(from)
        val iface = m.declaringClass.isInterface
        mv.visitMethodInsn(if (static) INVOKESTATIC else if (iface) INVOKEINTERFACE else INVOKEVIRTUAL, owner, m.name, Type.getMethodDescriptor(m), iface)
        mv.visitLabel(to)
        mv.visitJumpInsn(GOTO, after)
        mv.visitLabel(handler)
        mv.visitVarInsn(ASTORE, scratch)
        mv.visitVarInsn(ALOAD, BRIDGE)
        mv.visitVarInsn(ALOAD, 0)
        mv.visitVarInsn(ALOAD, scratch)
        mv.visitMethodInsn(INVOKESTATIC, BASE, "error", "(${OBJ}L$BASE;Ljava/lang/Throwable;)Ljava/lang/Throwable;", false)
        mv.visitInsn(ATHROW)
        mv.visitLabel(after)
        result(mv, m.returnType, valueClass)
        mv.visitInsn(ARETURN)
    }

    /**
     * Code storing argument local [arg] in [value] as parameter type [p] where its kind is one [p] takes as it is
     * ([HostBridge.cost] not IMPOSSIBLE, [HostBridge.toHost] the conversion made here), jumping to [other] where it is
     * another kind. False (nothing emitted) for a parameter type without such a kind.
     */
    private fun fastKind(mv: MethodVisitor, p: Class<*>, arg: Int, value: Int, scratch: Int, other: Label): Boolean {
        fun isA(type: String) {
            mv.visitVarInsn(ALOAD, arg)
            mv.visitTypeInsn(INSTANCEOF, type)
            mv.visitJumpInsn(IFEQ, other)
        }
        fun number() {
            isA("java/lang/Double")
            mv.visitVarInsn(ALOAD, arg)
            mv.visitTypeInsn(CHECKCAST, "java/lang/Double")
            mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Double", "doubleValue", "()D", false)
        }
        when (p) {
            java.lang.Double.TYPE -> {
                number()
                mv.visitVarInsn(DSTORE, value)
            }
            java.lang.Double::class.java -> {
                isA("java/lang/Double")
                mv.visitVarInsn(ALOAD, arg)
                mv.visitTypeInsn(CHECKCAST, "java/lang/Double")
                mv.visitVarInsn(ASTORE, value)
            }
            java.lang.Float.TYPE -> {
                number()
                mv.visitInsn(D2F)
                mv.visitVarInsn(FSTORE, value)
            }
            Integer.TYPE, Integer::class.java -> {
                // a whole number in the range of an int
                number()
                mv.visitVarInsn(DSTORE, scratch)
                mv.visitVarInsn(DLOAD, scratch)
                mv.visitInsn(D2I)
                mv.visitInsn(I2D)
                mv.visitVarInsn(DLOAD, scratch)
                mv.visitInsn(DCMPL)
                mv.visitJumpInsn(IFNE, other)
                mv.visitVarInsn(DLOAD, scratch)
                mv.visitInsn(D2I)
                if (p == Integer.TYPE) mv.visitVarInsn(ISTORE, value)
                else {
                    mv.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
                    mv.visitVarInsn(ASTORE, value)
                }
            }
            java.lang.Long.TYPE, java.lang.Long::class.java -> {
                // a whole number a long holds: below 2^63 (which converts to the largest long, as every number above does)
                number()
                mv.visitVarInsn(DSTORE, scratch)
                mv.visitVarInsn(DLOAD, scratch)
                mv.visitInsn(D2L)
                mv.visitInsn(L2D)
                mv.visitVarInsn(DLOAD, scratch)
                mv.visitInsn(DCMPL)
                mv.visitJumpInsn(IFNE, other)
                mv.visitVarInsn(DLOAD, scratch)
                mv.visitInsn(D2L)
                mv.visitLdcInsn(Long.MAX_VALUE)
                mv.visitInsn(LCMP)
                mv.visitJumpInsn(IFEQ, other)
                mv.visitVarInsn(DLOAD, scratch)
                mv.visitInsn(D2L)
                if (p == java.lang.Long.TYPE) mv.visitVarInsn(LSTORE, value)
                else {
                    mv.visitMethodInsn(INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false)
                    mv.visitVarInsn(ASTORE, value)
                }
            }
            java.lang.Boolean.TYPE -> {
                isA("java/lang/Boolean")
                mv.visitVarInsn(ALOAD, arg)
                mv.visitTypeInsn(CHECKCAST, "java/lang/Boolean")
                mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false)
                mv.visitVarInsn(ISTORE, value)
            }
            java.lang.Boolean::class.java -> {
                isA("java/lang/Boolean")
                mv.visitVarInsn(ALOAD, arg)
                mv.visitTypeInsn(CHECKCAST, "java/lang/Boolean")
                mv.visitVarInsn(ASTORE, value)
            }
            String::class.java, CharSequence::class.java -> {
                isA("java/lang/String")
                mv.visitVarInsn(ALOAD, arg)
                mv.visitTypeInsn(CHECKCAST, Type.getInternalName(p))
                mv.visitVarInsn(ASTORE, value)
            }
            Any::class.java -> {
                // a string or a boolean is itself (a number is an Integer, a Long or a Double by its value: the bridge's)
                val yes = Label()
                mv.visitVarInsn(ALOAD, arg)
                mv.visitTypeInsn(INSTANCEOF, "java/lang/String")
                mv.visitJumpInsn(IFNE, yes)
                isA("java/lang/Boolean")
                mv.visitLabel(yes)
                mv.visitVarInsn(ALOAD, arg)
                mv.visitVarInsn(ASTORE, value)
            }
            else -> {
                // a host object of the parameter's type is the object
                if (p.isPrimitive || p.isArray || boxed(p) != null || p == Character::class.java || p == java.lang.Float::class.java ||
                    p == java.lang.Short::class.java || p == java.lang.Byte::class.java) return false
                val type = Type.getInternalName(p)
                mv.visitVarInsn(ALOAD, arg)
                mv.visitMethodInsn(INVOKESTATIC, BASE, "hostTarget", "($OBJ)$OBJ", false)
                mv.visitVarInsn(ASTORE, scratch)
                mv.visitVarInsn(ALOAD, scratch)
                mv.visitTypeInsn(INSTANCEOF, type)
                mv.visitJumpInsn(IFEQ, other)
                mv.visitVarInsn(ALOAD, scratch)
                mv.visitTypeInsn(CHECKCAST, type)
                mv.visitVarInsn(ASTORE, value)
            }
        }
        return true
    }

    /**
     * Whether every value of declared type [t] is a host object to JS ([HostBridge.toJS] ends in [HostBridge.wrap] for
     * it): a final class (so the value's class is [t]) that is none of the types toJS gives another meaning: strings,
     * numbers, booleans, classes, futures, Kotlin's Unit, the engine's own values and views.
     */
    private fun alwaysWrapped(t: Class<*>, valueClass: Class<*>): Boolean =
        Modifier.isFinal(t.modifiers) && !t.isPrimitive && !t.isArray && t != valueClass && t != Class::class.java &&
            !CharSequence::class.java.isAssignableFrom(t) && !Number::class.java.isAssignableFrom(t) &&
            t != java.lang.Boolean::class.java && t != Character::class.java && t.name != "kotlin.Unit" &&
            !java.util.concurrent.CompletionStage::class.java.isAssignableFrom(t) && !java.lang.reflect.Proxy.isProxyClass(t) &&
            !t.name.startsWith("dev.mooner.neonjs.")

    /** The member's value on the stack (of type [t]) as the JS value [HostBridge.toJS] makes of it. */
    private fun result(mv: MethodVisitor, t: Class<*>, valueClass: Class<*>) {
        when (t) {
            Void.TYPE -> mv.visitFieldInsn(GETSTATIC, BASE, "UNDEFINED", OBJ)
            java.lang.Double.TYPE -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false)
            java.lang.Float.TYPE -> {
                mv.visitInsn(F2D)
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false)
            }
            Integer.TYPE, java.lang.Short.TYPE, java.lang.Byte.TYPE -> {
                mv.visitInsn(I2D)
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false)
            }
            java.lang.Long.TYPE -> mv.visitMethodInsn(INVOKESTATIC, BASE, "ofLong", "(J)$OBJ", false)
            java.lang.Boolean.TYPE -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false)
            Character.TYPE -> mv.visitMethodInsn(INVOKESTATIC, BASE, "ofChar", "(C)$OBJ", false)
            String::class.java -> {
                val some = Label()
                mv.visitInsn(DUP)
                mv.visitJumpInsn(IFNONNULL, some)
                mv.visitInsn(POP)
                mv.visitFieldInsn(GETSTATIC, BASE, "NULL", OBJ)
                mv.visitLabel(some)
            }
            else -> {
                // (the bridge under the value)
                mv.visitVarInsn(ALOAD, BRIDGE)
                mv.visitInsn(SWAP)
                mv.visitMethodInsn(INVOKESTATIC, BASE, if (alwaysWrapped(t, valueClass)) "wrap" else "toJS", "($OBJ$OBJ)$OBJ", false)
            }
        }
    }

    private fun boxed(t: Class<*>): Class<*>? = when (t) {
        Integer.TYPE -> Integer::class.java
        java.lang.Long.TYPE -> java.lang.Long::class.java
        java.lang.Double.TYPE -> java.lang.Double::class.java
        java.lang.Boolean.TYPE -> java.lang.Boolean::class.java
        Character.TYPE -> Character::class.java
        java.lang.Float.TYPE -> java.lang.Float::class.java
        java.lang.Short.TYPE -> java.lang.Short::class.java
        java.lang.Byte.TYPE -> java.lang.Byte::class.java
        else -> null
    }

    private fun pushInt(mv: MethodVisitor, v: Int) {
        when (v) {
            in -1..5 -> mv.visitInsn(ICONST_0 + v)
            in Byte.MIN_VALUE..Byte.MAX_VALUE -> mv.visitIntInsn(BIPUSH, v)
            in Short.MIN_VALUE..Short.MAX_VALUE -> mv.visitIntInsn(SIPUSH, v)
            else -> mv.visitLdcInsn(v)
        }
    }
}
