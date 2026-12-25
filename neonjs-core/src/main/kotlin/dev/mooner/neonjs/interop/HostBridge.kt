package dev.mooner.neonjs.interop

import dev.mooner.neonjs.HostAccess
import dev.mooner.neonjs.NeonEngineFaultException
import dev.mooner.neonjs.runtime.*
import dev.mooner.neonjs.vm.HostException
import dev.mooner.neonjs.vm.JSPromise
import dev.mooner.neonjs.vm.Promises
import dev.mooner.neonjs.vm.Rt
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.concurrent.Future
import java.lang.reflect.*
import java.math.BigDecimal
import java.math.BigInteger
import kotlin.math.abs
import kotlin.math.round

/** Re-entry point used by host-side callbacks (interface proxies) to run JS code. */
interface ContextGate {
    fun <R> enter(block: () -> R): R
    /** Wraps a JS value for host code (e.g. dev.mooner.neonjs.NeonValue). */
    fun wrapValue(v: Any?): Any
    /** Unwraps a host-side value wrapper (NeonValue) into a JS value, or returns NotFound. */
    fun unwrapValue(v: Any?): Any?
    /** The host wrapper class (NeonValue) used as a conversion target. */
    val valueClass: Class<*>
    /** The host exception completing a future with the JS rejection [reason]. */
    fun rejectionToHost(reason: Any?): Throwable = JSException(reason)
}

/**
 * Converts values between JS and the host, selects overloads and creates host wrappers. One bridge per context.
 */
class HostBridge @JvmOverloads constructor(
    val realm: Realm,
    val access: HostAccess,
    val gate: ContextGate,
    /** Whether members called often get generated direct calls ([HostInvokers]) in place of reflection. */
    internal val directCalls: Boolean = true,
) {
    private val wrappers = WrapperCache()

    private val classObjects = HashMap<Class<*>, HostClassObject>()

    /** The JS object of host class [c]: one per class in a context, as a JS constructor is one object. */
    fun classObject(c: Class<*>): HostClassObject = classObjects.getOrPut(c) { HostClassObject(this, c) }

    /** Views of the `Java.extend` adapter classes of this context: kept here, so they go with the context. */
    private val adapterInfos = HashMap<Class<*>, HostClassInfo>()

    fun classInfo(c: Class<*>): HostClassInfo =
        if (Adapters.isAdapter(c)) adapterInfos.getOrPut(c) { HostClassInfo.uncached(c, access) } else HostClassInfo.of(c, access)

    /**
     * What calls need of a method or constructor, computed once per context: reflection copies the parameter types on
     * every call, and ART parses generic signatures again each time.
     */
    internal class Sig(private val e: Executable) : InvokerSlot {
        /** The generated direct call of the method once it has been called often ([HostInvokers]). */
        @Volatile override var invoker: HostInvoker? = null
        /** The calls counted until an invoker is asked for; -1 from then on. */
        @JvmField var calls = 0

        @JvmField val params: Array<Class<*>> = e.parameterTypes
        @JvmField val varArgs: Boolean = e.isVarArgs
        @JvmField val returnType: Class<*> = (e as? Method)?.returnType ?: Void.TYPE
        private var generics: Array<Type>? = null
        private var genericReturn: Type? = null

        /** The generic type of parameter [i] where conversions use it (element types of collections and futures). */
        fun generic(i: Int): Type? {
            if (!needsGeneric(params[i])) return null
            val g = generics ?: (resolved { e.genericParameterTypes } ?: Array<Type>(params.size) { params[it] }).also { generics = it }
            // a constructor of an inner class may leave the outer instance out of its generic signature
            return if (g.size == params.size) g[i] else null
        }

        fun genericReturn(): Type? {
            if (!needsGeneric(returnType)) return null
            return genericReturn ?: (resolved { (e as Method).genericReturnType } ?: returnType).also { genericReturn = it }
        }

        /** [get], or null where a generic signature names a type missing at run time (then the raw types serve). */
        private inline fun <T> resolved(get: () -> T): T? = try {
            get()
        } catch (_: TypeNotPresentException) {
            null
        } catch (_: java.lang.reflect.MalformedParameterizedTypeException) {
            null
        } catch (_: LinkageError) {
            null
        }

        /** The fixed order of overloads that tie (see [mostSpecific]): array parameters last, then by type names. */
        @JvmField val arrays: Int = params.count { it.isArray }
        val names: String by lazy(LazyThreadSafetyMode.NONE) { params.joinToString(",") { it.name } }

        fun comesBefore(o: Sig): Boolean = if (arrays != o.arrays) arrays < o.arrays else names < o.names
    }

    /**
     * Sigs of the members calls choose from (the methods and constructors of [HostClassInfo]s and adapters), by
     * identity: the overloads of a method have the same hash code, and comparing Methods is slow on ART.
     */
    private val sigs = java.util.IdentityHashMap<Executable, Sig>()

    /** Sigs of the interface methods proxies run, by equality: on ART a proxy is handed a new Method for every call. */
    private val proxySigs = HashMap<Method, Sig>()

    internal fun sig(e: Executable): Sig = sigs[e] ?: Sig(e).also { sigs[e] = it }

    // ------------------------------------------------------------------ host -> JS

    fun toJS(v: Any?): Any? = when (v) {
        null -> Null
        is JSObject -> v
        is String -> v
        is Boolean -> v
        is Double -> v
        is Int -> v.toDouble()
        // a long is a number while the number is exact (|v| <= 2^53 - 1), and a BigInt beyond that: a 64-bit ID or
        // timestamp keeps its value instead of rounding to a nearby number
        is Long -> if (v in -MAX_SAFE_LONG..MAX_SAFE_LONG) v.toDouble() else JSBigInt.of(v)
        is Float -> v.toDouble()
        is Short -> v.toDouble()
        is Byte -> v.toDouble()
        is Char -> v.toString()
        // the engine's own strings; any other CharSequence (StringBuilder, CharBuffer, Android's Spanned) is mutable
        // or carries more than its text, so it stays a host object rather than a copy of the text
        is Rope -> v
        is BigInteger -> JSBigInt.of(v)
        is JSBigInt -> v
        is BigDecimal -> v.toDouble()
        is Undefined -> Undefined
        is Null -> Null
        is JSSymbol -> v
        is Unit -> Undefined
        is Class<*> -> if (access.isClassAccessible(v)) classObject(v) else opaque(v)
        is CompletionStage<*> -> promiseOf(v)
        else -> {
            val un = gate.unwrapValue(v)
            if (un !== NotFound) un else implementedBy(v) ?: viewedBy(v) ?: wrap(v)
        }
    }

    /** The JS array or object behind [v] if [v] is a `List` or `Map` view this bridge made, else null. */
    /** The host exception behind HostError [o], or null if [o] is no HostError. */
    fun hostCauseOf(o: JSObject): Throwable? {
        return (o as? JSErrorObject)?.hostCause
    }

    /**
     * HostError [err] given the methods of its exception [cause], bound to it, as the policy shows them for its class
     * ([HostAccess.allowExceptionAccess]); what the error has itself (`message`, `name`, `toString`...) stays.
     */
    internal fun exposeExceptionMembers(err: JSObject, cause: Throwable) {
        val ho = toJS(cause) as? HostObject ?: return
        for (name in ho.info.instanceMethods.keys) {
            if (err.hasProperty(name)) continue
            err.defineOwn(name, ho.get(name, ho), Attr.WC)
        }
    }

    private fun viewedBy(v: Any): JSObject? = when (v) {
        is JSListView -> if (v.bridge === this) v.arr else null
        is JSMapView -> if (v.bridge === this) v.obj else null
        is JSMapEntriesView -> if (v.bridge === this) v.map else null
        is JSSetView -> if (v.bridge === this) v.set else null
        else -> null
    }

    /** The JS object behind [v] if [v] is an interface implementation this bridge made ([implement]), else null. */
    private fun implementedBy(v: Any): JSObject? {
        if (v is JSImplemented) {
            val d = v.neonDelegate()
            return if (d is JSCallbackDelegate && d.bridge === this) d.target else null
        }
        if (!Proxy.isProxyClass(v.javaClass)) return null
        val h = Proxy.getInvocationHandler(v)
        return if (h is JSImplementation && h.bridge === this) h.target else null
    }

    /**
     * A promise settled with the outcome of [stage]. The completion (on whatever thread completes the stage) only
     * posts an external job; the promise is settled by that job on the context's thread. Until then the stage counts
     * as pending external work (see NeonContext.runEventLoop).
     */
    private fun promiseOf(stage: CompletionStage<*>): JSPromise {
        val agent = realm.agent
        val p = Promises.newPromise(realm)
        // nothing to withdraw on close: a completion arriving afterwards is dropped by postExternalJob. (An object
        // expression, not a lambda: a non-capturing lambda would be one shared instance in the agent's source set.)
        val source = object : Agent.ExternalSource {
            override fun cancel() {}
        }
        if (!agent.addExternalSource(source)) return p
        stage.whenComplete { value, error ->
            agent.postExternalJob {
                agent.removeExternalSource(source)
                if (error != null) {
                    val cause = if (error is CompletionException && error.cause != null) error.cause!! else error
                    Promises.rejectPromise(realm, p, agent.hostExceptionToJS(HostException(cause), realm))
                } else {
                    Promises.resolvePromise(realm, p, toJS(value))
                }
            }
        }
        return p
    }

    /**
     * A future completed when the JS value [v] settles (a promise or thenable; other values complete it at once), its
     * value converted to [elementType]. Completion happens in a job on the context's thread, so host code waiting for
     * it on that thread must keep running jobs (NeonValue.await, NeonContext.runEventLoop) rather than block.
     */
    private fun futureOf(v: Any?, elementType: Class<*>): CompletableFuture<Any?> {
        val f = CompletableFuture<Any?>()
        fun complete(x: Any?) {
            try {
                f.complete(toHost(x, elementType))
            } catch (t: Throwable) {
                f.completeExceptionally(gate.rejectionToHost(Rt.thrownValue(t, realm)))
            }
        }
        val p: JSPromise = when (v) {
            is JSPromise -> v
            is JSObject if Ops.isCallable(v.get("then", v)) -> Promises.promiseResolve(realm, realm.promiseConstructor, v) as JSPromise
            else -> {
                complete(v)
                return f
            }
        }
        Promises.thenHost(realm, p, { x -> complete(x); Undefined }, { r -> f.completeExceptionally(gate.rejectionToHost(r)); Undefined })
        return f
    }

    private fun opaque(v: Any): HostObject = HostObject(this, v, HostClassInfo.of(Any::class.java, HostAccess.NONE))

    /** Wraps a host object: the same wrapper for the same object while JS holds the wrapper. */
    fun wrap(v: Any): HostObject {
        wrappers[v]?.let { return it }
        val info = classInfo(v.javaClass)
        val w = if (info.instancesVisible || info.functionalMethod != null || info.arrayLike || info.mapLike || info.iterable) HostObject(this, v, info) else opaque(v)
        wrappers[v] = w
        return w
    }

    /**
     * Host objects to their wrappers, by identity and weakly. Never by equality: an equal object (another list with
     * the same elements) is another object, and the host's equals and hashCode may be slow (a large collection),
     * recursive (a list containing itself) or throw.
     */
    private class WrapperCache {
        private class Key(o: Any, queue: java.lang.ref.ReferenceQueue<Any>) : java.lang.ref.WeakReference<Any>(o, queue) {
            private val hash = System.identityHashCode(o)
            override fun hashCode() = hash
            override fun equals(other: Any?) = other === this || other is Key && get().let { it != null && it === other.get() }
        }

        /** Looks up the [Key] of [o] without making one. */
        private class Probe(private val o: Any) {
            override fun hashCode() = System.identityHashCode(o)
            override fun equals(other: Any?) = other is Key && other.get() === o
        }

        private val queue = java.lang.ref.ReferenceQueue<Any>()
        private val map = HashMap<Any, java.lang.ref.WeakReference<HostObject>>()

        /**
         * The wrappers looked up last, by their objects' identity hashes (the map's own weak references): an object a
         * script reads again and again (`msg.room`, an API object's property) is found without a probe and a lookup.
         */
        private val recent = arrayOfNulls<java.lang.ref.WeakReference<HostObject>>(RECENT)

        operator fun get(o: Any): HostObject? {
            val h = System.identityHashCode(o)
            val i = (h xor (h ushr 7)) and (RECENT - 1)
            val r = recent[i]?.get()
            if (r != null && r.target === o) return r
            val ref = map[Probe(o)] ?: return null
            val w = ref.get() ?: return null
            recent[i] = ref
            return w
        }

        operator fun set(o: Any, w: HostObject) {
            while (true) map.remove(queue.poll() ?: break)
            val ref = java.lang.ref.WeakReference(w)
            map[Key(o, queue)] = ref
            val h = System.identityHashCode(o)
            recent[(h xor (h ushr 7)) and (RECENT - 1)] = ref
        }

        private companion object {
            const val RECENT = 128
        }
    }

    // ------------------------------------------------------------------ JS -> host

    /**
     * Calls of interface default methods on proxies. `InvocationHandler.invokeDefault` (JDK 16+) is absent on Android;
     * there a method handle with private access to the interface invokes the default implementation, as Retrofit does:
     * the lookup comes from `MethodHandles.privateLookupIn` (Android 13+) or from `Lookup`'s (Class, int) constructor.
     */
    private object DefaultMethods {
        val HAS_INVOKE_DEFAULT = try {
            InvocationHandler::class.java.getMethod("invokeDefault", Any::class.java, Method::class.java, Array<Any>::class.java)
            true
        } catch (_: Throwable) {
            false
        }
        private val PRIVATE_LOOKUP_IN: Method? = try {
            java.lang.invoke.MethodHandles::class.java.getMethod("privateLookupIn", Class::class.java, java.lang.invoke.MethodHandles.Lookup::class.java)
        } catch (_: Throwable) {
            null
        }
        private val LOOKUP_CONSTRUCTOR: Constructor<java.lang.invoke.MethodHandles.Lookup>? by lazy {
            try {
                java.lang.invoke.MethodHandles.Lookup::class.java.getDeclaredConstructor(Class::class.java, Int::class.javaPrimitiveType).also { it.isAccessible = true }
            } catch (_: Throwable) {
                null
            }
        }
        private val handles = java.util.concurrent.ConcurrentHashMap<Method, java.lang.invoke.MethodHandle>()

        /** A handle invoking [method]'s default implementation (not dispatching to the proxy) on its receiver. */
        fun special(method: Method): java.lang.invoke.MethodHandle = handles.getOrPut(method) {
            val iface = method.declaringClass
            var failure: Throwable? = null
            for (make in listOf(
                { PRIVATE_LOOKUP_IN?.invoke(null, iface, java.lang.invoke.MethodHandles.lookup()) as java.lang.invoke.MethodHandles.Lookup? },
                { LOOKUP_CONSTRUCTOR?.newInstance(iface, ALL_MODES) },
            )) {
                try {
                    val lookup = make() ?: continue
                    return@getOrPut lookup.unreflectSpecial(method, iface)
                } catch (e: Throwable) {
                    failure = (e as? InvocationTargetException)?.targetException ?: e
                }
            }
            throw failure ?: UnsupportedOperationException("no private method handle lookup")
        }

        /** PUBLIC | PRIVATE | PROTECTED | PACKAGE. */
        private const val ALL_MODES = 15
    }

    companion object {
        /**
         * The JS function or object [o] runs, where [o] is an implementation of an interface some bridge made
         * ([implement]: a generated class's instance or a proxy); else null.
         */
        internal fun implementationTarget(o: Any?): JSObject? {
            if (o is JSImplemented) return (o.neonDelegate() as? JSCallbackDelegate)?.target
            if (o == null || !Proxy.isProxyClass(o.javaClass)) return null
            return (Proxy.getInvocationHandler(o) as? JSImplementation)?.target
        }

        const val IMPOSSIBLE = Int.MAX_VALUE
        /** Largest Java array created from JS (elements); larger requests are a RangeError. */
        const val MAX_ARRAY_LENGTH = 1 shl 26
        /** Number.MAX_SAFE_INTEGER: longs up to this magnitude are exact as numbers. */
        const val MAX_SAFE_LONG = 9007199254740991L
        /** Combinations of argument kinds an [Overloads] remembers. */
        private const val MEMO_SIZE = 8

        /** Whether converting to [t] uses its generic type: collection interfaces and futures (see [elementType]). */
        private fun needsGeneric(t: Class<*>) = t.isInterface || t == CompletableFuture::class.java

        /** Widening primitive conversions (JLS 5.1.2): the types each primitive type converts to. */
        private val PRIMITIVE_WIDENING: Map<Class<*>, Set<Class<*>>> = run {
            val b = java.lang.Byte.TYPE; val s = java.lang.Short.TYPE; val c = Character.TYPE; val i = Integer.TYPE
            val l = java.lang.Long.TYPE; val f = java.lang.Float.TYPE; val d = java.lang.Double.TYPE
            mapOf(b to setOf(s, i, l, f, d), s to setOf(i, l, f, d), c to setOf(i, l, f, d), i to setOf(l, f, d), l to setOf(f, d), f to setOf(d))
        }

        /**
         * [name] as [classForName] reads it: without blanks around the name and its `[]`s. What a lookup filter is
         * given, so that it judges the name that is loaded (` x.Y` passed a filter refusing names that start `x.`).
         */
        fun lookupName(name: String): String {
            var n = name.trim()
            var dims = 0
            while (n.endsWith("[]")) {
                dims++
                n = n.substring(0, n.length - 2).trim()
            }
            return n + "[]".repeat(dims)
        }

        /**
         * Resolves `int`, `java.lang.String[]`, `int[][]`... to a class (array syntax and primitive names). The class is
         * not initialized: its static initializer runs at its first use, once the policy has allowed it, not for a
         * class the policy then refuses.
         */
        fun classForName(name: String, loader: ClassLoader?): Class<*> {
            var n = name.trim()
            var dims = 0
            while (n.endsWith("[]")) {
                dims++
                n = n.substring(0, n.length - 2).trim()
            }
            var c: Class<*> = when (n) {
                "boolean" -> java.lang.Boolean.TYPE
                "byte" -> java.lang.Byte.TYPE
                "char" -> Character.TYPE
                "short" -> java.lang.Short.TYPE
                "int" -> Integer.TYPE
                "long" -> java.lang.Long.TYPE
                "float" -> java.lang.Float.TYPE
                "double" -> java.lang.Double.TYPE
                else -> Class.forName(n, false, loader)
            }
            if (dims == 0 && c.isPrimitive) throw ClassNotFoundException("$name is a primitive type")
            repeat(dims) { c = java.lang.reflect.Array.newInstance(c, 0).javaClass }
            return c
        }
    }

    /** Cost of converting JS value [v] to [t]; lower is better, IMPOSSIBLE if not convertible. */
    /**
     * The cost of converting JS [v] to host type [t] (IMPOSSIBLE if it cannot be), with the policy's
     * [TargetMapping]s ranked among NeonJS's own conversions by their precedence: HIGHEST before everything (-1, so it
     * wins even over an exact match), HIGH before all but an exact match, LOW where only a lossy conversion (above 2)
     * or none applies, LOWEST where none applies.
     */
    fun cost(v: Any?, t: Class<*>): Int {
        if (!mapping) return defaultCost(v, t)
        val ms = mappingsFor(t)
        if (ms.isEmpty()) return defaultCost(v, t)
        val d = defaultCost(v, t)
        val m = applicableMapping(v, ms) ?: return d
        return when (m.first.precedence) {
            dev.mooner.neonjs.TargetMappingPrecedence.HIGHEST -> -1
            dev.mooner.neonjs.TargetMappingPrecedence.HIGH -> minOf(d, 1)
            dev.mooner.neonjs.TargetMappingPrecedence.LOW -> if (d <= 2) d else 3
            dev.mooner.neonjs.TargetMappingPrecedence.LOWEST -> if (d != IMPOSSIBLE) d else 7
        }
    }

    /** Whether the policy has any [dev.mooner.neonjs.TargetMapping] (most have none: every call skips them). */
    private val mapping = access.mappings.isNotEmpty()

    /** The policy's mappings to [t] (to its boxed type for a primitive one), in precedence order. */
    private fun mappingsFor(t: Class<*>): List<dev.mooner.neonjs.TargetMapping> =
        if (access.mappings.isEmpty()) emptyList() else access.mappings[boxed(t) ?: t] ?: emptyList()

    /** The first of [ms] that applies to [v], with [v] converted to its source type; null if none does. */
    private fun applicableMapping(v: Any?, ms: List<dev.mooner.neonjs.TargetMapping>): Pair<dev.mooner.neonjs.TargetMapping, Any?>? {
        for (m in ms) {
            if (defaultCost(v, m.sourceType) == IMPOSSIBLE) continue
            val s = convert(v, m.sourceType, null)
            val ok = try {
                m.accepts?.test(s) ?: true
            } catch (e: RuntimeException) {
                throw hostError(e)
            }
            if (ok) return m to s
        }
        return null
    }

    /** What a mapping to [t] makes of [v] where it applies ahead of NeonJS's own conversion, else [NotFound]. */
    private fun mapped(v: Any?, t: Class<*>): Any? {
        val ms = mappingsFor(t)
        if (ms.isEmpty()) return NotFound
        val (m, s) = applicableMapping(v, ms) ?: return NotFound
        val use = when (m.precedence) {
            dev.mooner.neonjs.TargetMappingPrecedence.HIGHEST, dev.mooner.neonjs.TargetMappingPrecedence.HIGH -> true
            dev.mooner.neonjs.TargetMappingPrecedence.LOW -> defaultCost(v, t) > 2
            dev.mooner.neonjs.TargetMappingPrecedence.LOWEST -> defaultCost(v, t) == IMPOSSIBLE
        }
        if (!use) return NotFound
        return try {
            m.converter.apply(s)
        } catch (e: ClassCastException) {
            throw JSException.typeError("Cannot convert ${Ops.describe(v)} to ${t.name}: ${e.message}")
        } catch (e: RuntimeException) {
            throw hostError(e)
        }
    }

    /** [cost] by NeonJS's own conversions alone. */
    private fun defaultCost(v: Any?, t: Class<*>): Int {
        if (t == gate.valueClass) return 1
        if (v !is HostObject && isFutureType(t)) return when (v) {
            Undefined, Null, null -> 1
            is JSObject -> 2
            else -> 8
        }
        when (v) {
            Undefined, Null, null -> return if (t.isPrimitive) IMPOSSIBLE else 1
            is Boolean -> return when (t) {
                java.lang.Boolean.TYPE, java.lang.Boolean::class.java -> 0
                Any::class.java -> 2
                else -> IMPOSSIBLE
            }
            is Double -> {
                val integral = v == round(v) && !v.isInfinite()
                return when (t) {
                    java.lang.Double.TYPE, java.lang.Double::class.java -> if (integral) 2 else 1
                    java.lang.Float.TYPE, java.lang.Float::class.java -> 3
                    // any whole number a long holds, as in GraalJS: 2 ** 60 too, though past 2^53 - 1 the number may already
                    // have been rounded in JS
                    java.lang.Long.TYPE, java.lang.Long::class.java -> if (integral && v >= -9.223372036854775808E18 && v < 9.223372036854775808E18) 1 else IMPOSSIBLE
                    java.lang.Integer.TYPE, java.lang.Integer::class.java -> if (integral && v >= Int.MIN_VALUE && v <= Int.MAX_VALUE) 1 else IMPOSSIBLE
                    java.lang.Short.TYPE, java.lang.Short::class.java -> if (integral && v >= Short.MIN_VALUE && v <= Short.MAX_VALUE) 2 else IMPOSSIBLE
                    java.lang.Byte.TYPE, java.lang.Byte::class.java -> if (integral && v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) 2 else IMPOSSIBLE
                    java.lang.Number::class.java, Any::class.java -> 3
                    BigInteger::class.java -> if (integral) 4 else IMPOSSIBLE
                    BigDecimal::class.java -> 4
                    else -> IMPOSSIBLE
                }
            }
            is CharSequence -> return when {
                t == String::class.java || t == CharSequence::class.java -> 0
                t == Character.TYPE || t == Character::class.java -> if (v.length == 1) 1 else IMPOSSIBLE
                t == Any::class.java -> 2
                t.isPrimitive || t.isArray -> IMPOSSIBLE
                t.isEnum -> if (t.enumConstants.any { (it as Enum<*>).name == v.toString() }) 2 else IMPOSSIBLE
                else -> IMPOSSIBLE
            }
            is JSBigInt -> return when (t) {
                BigInteger::class.java -> 0
                java.lang.Long.TYPE, java.lang.Long::class.java -> if (v.isLong()) 1 else IMPOSSIBLE
                java.lang.Number::class.java, Any::class.java -> 3
                else -> IMPOSSIBLE
            }
            is HostObject -> {
                val x = v.target
                if (t.isInstance(x)) return distance(x.javaClass, t)
                val boxed = boxed(t)
                if (boxed != null && boxed.isInstance(x)) return 1
                // a StringBuilder where a String is expected: its text (after any overload taking the object itself)
                if (t == String::class.java && x is CharSequence) return 8
                return IMPOSSIBLE
            }
            is HostClassObject -> return if (t == Any::class.java) 5 else IMPOSSIBLE
            is JSObject -> {
                if ((v is dev.mooner.neonjs.builtins.JSDate || v is dev.mooner.neonjs.builtins.temporal.JSTemporalInstant) && isDateTimeType(t)) return 1
                if (v.isCallable && t.isInterface && HostClassInfo.samOf(t) != null && access.allowImplementations) return 1
                // a JS Map as a Map, a JS Set as a Set: views of their entries (before what any object converts to)
                if (v is dev.mooner.neonjs.builtins.JSMapObject) {
                    if (!v.isSet && t == Map::class.java) return 2
                    if (v.isSet && (t == Set::class.java || t == Collection::class.java || t == Iterable::class.java)) return 2
                }
                // a JS buffer as a ByteBuffer sharing its bytes (HostAccess.allowBufferAccess); a typed array as a Java
                // array, element by element as a JS array
                if (t == java.nio.ByteBuffer::class.java && access.allowBufferAccess && byteRange(v) != null) return 2
                // (the Java array of its own element type first: a Uint8Array is a byte[] before an int[] or a
                // ByteBuffer, an Int32Array an int[])
                if (v is dev.mooner.neonjs.builtins.JSTypedArray && t.isArray) return if (ownElementType(v.type) == t.componentType) 1 else 3
                if (Ops.isArray(v)) {
                    if (t.isArray) return 2
                    if (t == List::class.java || t == Collection::class.java || t == Iterable::class.java) return 2
                }
                // (a view of the JS object: not what the policy shows of host Maps, as in GraalVM)
                if (t == Map::class.java) return 3
                if (t.isInterface && access.allowImplementations && t != Map::class.java && t != List::class.java) return 6
                if (t == Any::class.java) return 5
                return IMPOSSIBLE
            }
            is JSSymbol -> return if (t == Any::class.java) 5 else IMPOSSIBLE
            else -> return if (t.isInstance(v)) 0 else IMPOSSIBLE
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

    private fun distance(from: Class<*>, to: Class<*>): Int {
        if (from == to) return 0
        var d = 0
        var c: Class<*>? = from
        while (c != null) {
            if (c == to) return d
            d++
            c = c.superclass
        }
        return if (to.isInterface) 2 else 3
    }

    /** Converts JS value [v] to host type [t] (generic type [gt] used for collections/functions). */
    fun toHost(v: Any?, t: Class<*>, gt: Type? = null): Any? {
        if (mapping) {
            val m = mapped(v, t)
            if (m !== NotFound) return m
        }
        return convert(v, t, gt)
    }

    /** [toHost] by NeonJS's own conversions alone. */
    private fun convert(v: Any?, t: Class<*>, gt: Type?): Any? {
        if (t == gate.valueClass) return gate.wrapValue(v)
        when (v) {
            Undefined, Null, null -> {
                if (t.isPrimitive) throw JSException.typeError("Cannot convert ${Ops.toDisplayString(v)} to ${t.name}")
                return null
            }
            is HostObject -> {
                val x = v.target
                if (t.isInstance(x) || boxed(t)?.isInstance(x) == true) return x
                if (t == String::class.java && x is CharSequence) return x.toString()
            }
            is HostClassObject -> if (t == Any::class.java) return v.cls
        }
        when (t) {
            Any::class.java -> return toObject(v)
            String::class.java, CharSequence::class.java -> return if (v is CharSequence) v.toString() else Ops.toString(v)
            java.lang.Boolean.TYPE, java.lang.Boolean::class.java -> return Ops.toBoolean(v)
            java.lang.Double.TYPE, java.lang.Double::class.java -> return Ops.toNumber(v)
            java.lang.Float.TYPE, java.lang.Float::class.java -> return Ops.toNumber(v).toFloat()
            java.lang.Long.TYPE, java.lang.Long::class.java -> return if (v !is JSBigInt) Ops.toNumber(v).toLong()
                else if (v.isLong()) v.toLong() else throw JSException.rangeError("BigInt $v does not fit in a long")
            Integer.TYPE, Integer::class.java -> return Ops.toNumber(v).toInt()
            java.lang.Short.TYPE, java.lang.Short::class.java -> return Ops.toNumber(v).toInt().toShort()
            java.lang.Byte.TYPE, java.lang.Byte::class.java -> return Ops.toNumber(v).toInt().toByte()
            Character.TYPE, Character::class.java -> {
                if (v is CharSequence && v.length == 1) return v[0]
                return Ops.toNumber(v).toInt().toChar()
            }
            java.lang.Number::class.java -> return toObject(v) as? Number ?: Ops.toNumber(v)
            BigInteger::class.java -> return (v as? JSBigInt)?.toBigInteger() ?: BigDecimal(Ops.toNumber(v)).toBigIntegerExact()
            BigDecimal::class.java -> return if (v is JSBigInt) BigDecimal(v.toBigInteger()) else BigDecimal(Ops.toNumber(v))
        }
        if (isFutureType(t)) return futureOf(v, elementType(gt, 0))
        if (v is JSObject) dateTimeOf(v, t)?.let { return it }
        if (t.isEnum && v is CharSequence) {
            val n = v.toString()
            return t.enumConstants.firstOrNull { (it as Enum<*>).name == n } ?: throw JSException.typeError("No enum constant ${t.name}.$n")
        }
        if (v is JSObject) {
            if (t == java.nio.ByteBuffer::class.java && access.allowBufferAccess) byteBufferOf(v)?.let { return it }
            if (t.isArray && v is dev.mooner.neonjs.builtins.JSTypedArray) return javaArrayOf(v, t.componentType)
            if (v is dev.mooner.neonjs.builtins.JSMapObject) {
                if (!v.isSet && t == Map::class.java) return JSMapEntriesView(this, v, elementType(gt, 0), elementType(gt, 1))
                if (v.isSet && (t == Set::class.java || t == Collection::class.java || t == Iterable::class.java)) return JSSetView(this, v, elementType(gt, 0))
            }
            if (t.isArray && Ops.isArray(v)) return javaArrayOf(v, t.componentType)
            if ((t == List::class.java || t == Collection::class.java || t == Iterable::class.java) && Ops.isArray(v)) {
                return JSListView(this, v, elementType(gt, 0))
            }
            if (t == Map::class.java) return JSMapView(this, v, elementType(gt, 1))
            if (t.isInterface && access.allowImplementations) return implement(v, t)
        }
        if (t.isInstance(v)) return v
        throw JSException.typeError("Cannot convert ${Ops.describe(v)} to ${t.name}")
    }

    /**
     * [value] converted for field [f]: a field takes what a parameter of its type would take (a TypeError otherwise,
     * rather than `'abc'` becoming 0 or 1.9 becoming 1).
     */
    fun toField(value: Any?, f: java.lang.reflect.Field): Any? {
        val t = f.type
        if (cost(value, t) == IMPOSSIBLE) throw JSException.typeError("Cannot convert ${Ops.describe(value)} to ${t.name} for field ${f.name}")
        return toHost(value, t, if (needsGeneric(t)) f.genericType else null)
    }

    /** Date-time types a JS `Date` or `Temporal.Instant` converts to (see [dateTimeOf]). */
    private fun isDateTimeType(t: Class<*>) = t == java.time.Instant::class.java || t == java.util.Date::class.java ||
        t == java.time.ZonedDateTime::class.java || t == java.time.OffsetDateTime::class.java ||
        t == java.time.LocalDateTime::class.java || t == java.time.LocalDate::class.java || t == java.time.LocalTime::class.java

    /**
     * A JS `Date` or `Temporal.Instant` as an instance of the date-time type [t] (local types in the context's time
     * zone); null when [v] is neither or [t] is not a date-time type.
     */
    private fun dateTimeOf(v: JSObject, t: Class<*>): Any? {
        if (!isDateTimeType(t)) return null
        val instant = when (v) {
            is dev.mooner.neonjs.builtins.JSDate -> {
                if (v.timeValue.isNaN()) throw JSException.rangeError("Invalid Date cannot be converted to ${t.simpleName}")
                java.time.Instant.ofEpochMilli(v.timeValue.toLong())
            }
            is dev.mooner.neonjs.builtins.temporal.JSTemporalInstant -> {
                val qr = v.epochNs.divideAndRemainder(BigInteger.valueOf(1_000_000_000L))
                java.time.Instant.ofEpochSecond(qr[0].toLong(), qr[1].toLong())
            }
            else -> return null
        }
        val zone = dev.mooner.neonjs.builtins.DateTime.zone
        return when (t) {
            java.time.Instant::class.java -> instant
            java.util.Date::class.java -> java.util.Date.from(instant)
            java.time.ZonedDateTime::class.java -> instant.atZone(zone)
            java.time.OffsetDateTime::class.java -> instant.atZone(zone).toOffsetDateTime()
            java.time.LocalDateTime::class.java -> java.time.LocalDateTime.ofInstant(instant, zone)
            java.time.LocalDate::class.java -> instant.atZone(zone).toLocalDate()
            else -> instant.atZone(zone).toLocalTime()
        }
    }

    /** Future types a JS value converts to (see [futureOf]). */
    private fun isFutureType(t: Class<*>) = t == CompletableFuture::class.java || t == CompletionStage::class.java || t == Future::class.java

    private fun elementType(gt: Type?, index: Int): Class<*> {
        if (gt is ParameterizedType) {
            val a = gt.actualTypeArguments.getOrNull(index)
            if (a is Class<*>) return a
            if (a is ParameterizedType) return a.rawType as Class<*>
        }
        return Any::class.java
    }

    /** Conversion for Object-typed targets: JS primitives become boxed Java values, objects become NeonValues. */
    fun toObject(v: Any?): Any? = when (v) {
        Undefined, Null, null -> null
        is Boolean -> v
        // an exact integer is an Integer or a Long; beyond 2^53 - 1 a number may have been rounded and stays a Double,
        // as in GraalJS (a long parameter takes it as the whole number it is)
        is Double -> if (v == round(v) && !v.isInfinite() && !(v == 0.0 && 1.0 / v < 0)) {
            if (v >= Int.MIN_VALUE && v <= Int.MAX_VALUE) v.toInt() else if (abs(v) <= MAX_SAFE_LONG) v.toLong() else v
        } else v
        is CharSequence -> v.toString()
        // a BigInt that fits in 64 bits is a Long (the type a long becomes on the way back), others stay BigIntegers
        is JSBigInt -> if (v.isLong()) v.toLong() else v.toBigInteger()
        is HostObject -> v.target
        is HostClassObject -> v.cls
        is JSObject -> if (access.allowObjectViews) objectView(v) else gate.wrapValue(v)
        else -> gate.wrapValue(v)
    }

    /** The Java element type a typed array of [t] holds as it is: byte for 8-bit ones, int for Int32... */
    private fun ownElementType(t: dev.mooner.neonjs.builtins.ElementType): Class<*> = when (t) {
        dev.mooner.neonjs.builtins.ElementType.INT8, dev.mooner.neonjs.builtins.ElementType.UINT8, dev.mooner.neonjs.builtins.ElementType.UINT8C -> java.lang.Byte.TYPE
        dev.mooner.neonjs.builtins.ElementType.INT16 -> java.lang.Short.TYPE
        dev.mooner.neonjs.builtins.ElementType.UINT16 -> Character.TYPE
        dev.mooner.neonjs.builtins.ElementType.INT32 -> Integer.TYPE
        dev.mooner.neonjs.builtins.ElementType.FLOAT16, dev.mooner.neonjs.builtins.ElementType.FLOAT32 -> java.lang.Float.TYPE
        dev.mooner.neonjs.builtins.ElementType.FLOAT64 -> java.lang.Double.TYPE
        dev.mooner.neonjs.builtins.ElementType.UINT32, dev.mooner.neonjs.builtins.ElementType.BIGINT64, dev.mooner.neonjs.builtins.ElementType.BIGUINT64 -> java.lang.Long.TYPE
    }

    /** The bytes an ArrayBuffer, TypedArray or DataView [v] covers: its buffer, offset and length; null for anything else. */
    private fun byteRange(v: Any?): Triple<dev.mooner.neonjs.builtins.JSArrayBuffer, Int, Int>? = when (v) {
        is dev.mooner.neonjs.builtins.JSArrayBuffer -> Triple(v, 0, v.byteLength())
        is dev.mooner.neonjs.builtins.JSTypedArray -> Triple(v.buffer, v.byteOffset, v.byteLengthOrZero())
        is dev.mooner.neonjs.builtins.JSDataView -> Triple(v.buffer, v.byteOffset, maxOf(v.byteLengthOrOOB(), 0))
        else -> null
    }

    /**
     * A ByteBuffer sharing the bytes of JS buffer or view [v] ([HostAccess.allowBufferAccess]), little-endian as typed
     * arrays store values, read-only for an immutable ArrayBuffer; null if [v] is none. A detached buffer is a TypeError.
     * Growing a resizable buffer later gives it new bytes this ByteBuffer does not see.
     */
    private fun byteBufferOf(v: Any?): java.nio.ByteBuffer? {
        val (buf, offset, length) = byteRange(v) ?: return null
        if (buf.detached) throw JSException.typeError("Cannot convert a detached ArrayBuffer to a ByteBuffer")
        val bb = java.nio.ByteBuffer.wrap(buf.data, offset, length).slice().order(java.nio.ByteOrder.LITTLE_ENDIAN)
        return if (buf.immutable) bb.asReadOnlyBuffer().order(java.nio.ByteOrder.LITTLE_ENDIAN) else bb
    }

    /** A Java array of [ct] holding typed array [ta]'s elements (a byte[] of an 8-bit one: its bytes as they are). */
    private fun javaArrayOf(ta: dev.mooner.neonjs.builtins.JSTypedArray, ct: Class<*>): Any {
        val n = ta.typedLength().toInt()
        if (ct == java.lang.Byte.TYPE && ta.type.size == 1) {
            val out = ByteArray(n)
            if (n > 0) System.arraycopy(ta.buffer.data, ta.byteOffset, out, 0, n)
            return out
        }
        val arr = javaArray(ct, n.toLong())
        for (i in 0 until n) {
            java.lang.reflect.Array.set(arr, i, toHost(ta.getIndex(i), ct))
            if (i and 1023 == 1023) realm.agent.checkInterrupt()
        }
        return arr
    }

    /**
     * A Java array of [ct] holding the elements of array-like [v] (a JS array given for an array parameter, or to
     * Java.to). A sparse array's length costs nothing to set, so the array is capped and charged like [newArray]'s,
     * and its filling checks the limits.
     */
    private fun javaArrayOf(v: JSObject, ct: Class<*>): Any {
        val n = Ops.lengthOfArrayLike(v)
        val arr = javaArray(ct, n)
        for (i in 0 until n.toInt()) {
            java.lang.reflect.Array.set(arr, i, toHost(v.get(PK.fromIndex(i.toLong()), v), ct))
            if (i and 1023 == 1023) realm.agent.checkInterrupt()
        }
        return arr
    }

    /** A zero-initialized Java array of [ct] and length [n]: capped, charged before it is made, a RangeError if it fails. */
    private fun javaArray(ct: Class<*>, n: Long): Any {
        if (n < 0 || n > MAX_ARRAY_LENGTH) throw JSException.rangeError("Invalid Java array length: $n")
        realm.agent.reserveAllocation(n * (if (ct.isPrimitive) 8 else 4))
        return try {
            java.lang.reflect.Array.newInstance(ct, n.toInt())
        } catch (_: OutOfMemoryError) {
            throw JSException.rangeError("Java array allocation failed: length $n")
        }
    }

    /**
     * A JS object as plain Java, for a host `Object` ([HostAccess.allowObjectViews]): a List, Map or Set view, a
     * Function, an Instant, else a Map of its properties. Views come back to this context as [o] itself.
     */
    private fun objectView(o: JSObject): Any = when {
        o is dev.mooner.neonjs.builtins.JSMapObject ->
            if (o.isSet) JSSetView(this, o, Any::class.java, jsText = true) else JSMapEntriesView(this, o, Any::class.java, Any::class.java, jsText = true)
        o is dev.mooner.neonjs.builtins.JSDate ->
            if (o.timeValue.isNaN()) gate.wrapValue(o) else java.time.Instant.ofEpochMilli(o.timeValue.toLong())
        // a typed array is a List of its elements too (GraalJS: array elements)
        Ops.isArray(o) || o is dev.mooner.neonjs.builtins.JSTypedArray -> JSListView(this, o, Any::class.java, jsText = true)
        o.isCallable -> implement(o, java.util.function.Function::class.java)
        else -> JSMapView(this, o, Any::class.java, jsText = true)
    }

    /** Creates a host implementation of interface [iface] backed by a JS function or object. */
    fun implement(v: JSObject, iface: Class<*>): Any {
        // an instance of the interface's generated class where it has one, else a proxy
        val impl = Implementations.of(this, iface)
        if (impl != null) return impl.prototype.neonNew(JSCallbackDelegate(this, v, impl))
        return Proxy.newProxyInstance(iface.classLoader ?: javaClass.classLoader, arrayOf(iface), JSImplementation(v, iface))
    }

    /**
     * The handler of the proxies [implement] makes: calls run [target], the JS function or object. Handed back to
     * this context, such a proxy is [target] again (see [toJS]), so a JS function stays callable and keeps its
     * identity through host code whatever interface it was given as.
     */
    internal inner class JSImplementation(val target: JSObject, private val iface: Class<*>) : InvocationHandler {
        val bridge: HostBridge get() = this@HostBridge

        /**
         * The Sig of the method last called, by name and arity where the interface has one method of that name and
         * arity (a functional interface's): a proxy on ART is handed a new Method for every call, which [proxySigs]
         * hashes and compares (copying parameter type arrays) each time.
         */
        private var lastName: String? = null
        private var lastArity = -1
        private var lastSig: Sig? = null

        /** The calls the interface's proxies have run under the policy, while its generated class is not asked for. */
        private var uses: java.util.concurrent.atomic.AtomicInteger? = Implementations.uses(this@HostBridge, iface)

        private fun sigOf(method: Method): Sig {
            val name = method.name
            val arity = method.parameterCount
            if (name == lastName && arity == lastArity) return lastSig!!
            val s = proxySigs[method] ?: Sig(method).also { proxySigs[method] = it }
            if (iface.methods.count { it.name == name && it.parameterCount == arity } == 1) {
                lastName = name
                lastArity = arity
                lastSig = s
            }
            return s
        }

        override fun invoke(proxy: Any, method: Method, args: Array<Any?>?): Any? = when {
            method.declaringClass == Any::class.java -> when (method.name) {
                "toString" -> "JSProxy[${iface.simpleName}]"
                // two proxies of one JS function or object are equal, as GraalJS's wrappers of one value are
                "hashCode" -> System.identityHashCode(target)
                "equals" -> args?.get(0).let { o -> o === proxy || implementationTarget(o) === target }
                else -> null
            }
            else -> gate.enter {
                // enough calls of the interface's proxies: its generated class is made (Implementations)
                val u = uses
                if (u != null && u.incrementAndGet() > HostInvokers.threshold) {
                    uses = null
                    Implementations.request(this@HostBridge, iface, u)
                }
                val jsArgs = arrayOfNulls<Any?>(args?.size ?: 0)
                if (args != null) for (i in args.indices) jsArgs[i] = toJS(args[i])
                val v = target
                val r = if (v.isCallable) v.call(Undefined, jsArgs)
                else {
                    val fn = v.get(method.name, v)
                    if (!Ops.isCallable(fn)) {
                        if (method.isDefault) return@enter invokeDefault(proxy, method, args)
                        throw JSException.typeError("${method.name} is not implemented")
                    }
                    (fn as JSObject).call(v, jsArgs)
                }
                val s = sigOf(method)
                if (s.returnType == Void.TYPE) null else toHost(r, s.returnType, s.genericReturn())
            }
        }
    }

    /** Runs the default implementation of an interface method the JS object does not provide. */
    private fun invokeDefault(proxy: Any, method: Method, args: Array<Any?>?): Any? {
        val a = args ?: emptyArray()
        if (DefaultMethods.HAS_INVOKE_DEFAULT) return InvocationHandler.invokeDefault(proxy, method, *a)
        val handle = try {
            DefaultMethods.special(method)
        } catch (e: Throwable) {
            throw JSException.typeError("${method.name} is not implemented (the platform cannot call default methods: $e)")
        }
        return handle.bindTo(proxy).invokeWithArguments(*a)
    }

    // ------------------------------------------------------------------ invocation

    /** Selects the best overload for [args]; returns null if none applies. */
    fun <E : Executable> select(cands: List<E>, args: Array<Any?>): E? = select(cands, sigs(cands), args)

    internal fun sigs(cands: List<Executable>): Array<Sig> = Array(cands.size) { sig(cands[it]) }

    /**
     * The overloads of a method (or the constructors of a class) as calls choose among them: their Sigs, and the
     * choices made so far, by the kinds of the arguments ([kindOf]).
     */
    internal class Overloads(@JvmField val sigs: Array<Sig>, mapped: Boolean = false) {
        /**
         * Whether choices depend on the kinds of the arguments alone: not where a string may name an enum constant (an
         * enum parameter, or the enum elements of a varargs parameter), nor where a target type mapping's `accepts`
         * decides by the value ([mapped]).
         */
        @JvmField val memoizable: Boolean = !mapped && sigs.size > 1 && sigs.none { s -> s.params.any { it.isEnum || it.isArray && it.componentType.isEnum } }
        @JvmField val keys = LongArray(MEMO_SIZE)
        @JvmField val choices = IntArray(MEMO_SIZE)
        @JvmField var size = 0
    }

    private val overloadsByList = java.util.IdentityHashMap<List<Executable>, Overloads>()

    /** The [Overloads] of [cands], a list as long-lived as the [HostClassInfo] holding it. */
    internal fun overloads(cands: List<Executable>): Overloads =
        if (cands.size == 1) Overloads(arrayOf(sig(cands[0])))
        else overloadsByList[cands] ?: sigs(cands).let { s ->
            Overloads(s, access.mappings.isNotEmpty() && s.any { sig -> sig.params.any { mappingsFor(it).isNotEmpty() || it.isArray && mappingsFor(it.componentType).isNotEmpty() } })
        }.also { overloadsByList[cands] = it }

    /** [select] among [cands], a list as long-lived as the [HostClassInfo] holding it, remembering choices. */
    internal fun <E : Executable> choose(cands: List<E>, args: Array<Any?>): E? {
        val i = selectIndex(overloads(cands), args)
        return if (i < 0) null else cands[i]
    }

    /** [selectIndex] remembering the choice for arguments of the same kinds (up to [MEMO_SIZE] combinations). */
    internal fun selectIndex(o: Overloads, args: Array<Any?>): Int {
        if (!o.memoizable || args.size > 15) return selectIndex(o.sigs, args)
        var key = args.size.toLong()
        for (a in args) {
            val k = kindOf(a)
            if (k < 0) return selectIndex(o.sigs, args)
            key = key shl 4 or k.toLong()
        }
        for (i in 0 until o.size) if (o.keys[i] == key) return o.choices[i]
        val chosen = selectIndex(o.sigs, args)
        if (o.size < MEMO_SIZE) {
            o.keys[o.size] = key
            o.choices[o.size] = chosen
            o.size++
        }
        return chosen
    }

    /**
     * What [cost] looks at in [v], as a code from 0 to 15: the same code means the same cost for every parameter type
     * (enum types aside). -1 where cost looks at more: the class of a host object, a proxy.
     */
    private fun kindOf(v: Any?): Int = when (v) {
        Undefined, Null, null -> 0
        is Boolean -> 1
        is Double -> when {
            v != round(v) || v.isInfinite() -> 2
            v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE -> 3
            v >= Short.MIN_VALUE && v <= Short.MAX_VALUE -> 4
            v >= Int.MIN_VALUE && v <= Int.MAX_VALUE -> 5
            abs(v) <= MAX_SAFE_LONG -> 6
            // beyond 2^53 - 1 a long takes it or not by its value (below 2^63 or not): no choice is remembered
            else -> -1
        }
        is CharSequence -> if (v.length == 1) 8 else 9
        is JSBigInt -> if (v.isLong()) 10 else 11
        is HostObject, is HostClassObject, is ProxyObject -> -1
        // a JS Map or Set converts where a plain object does not (cost: a Map or Set view), so a choice remembered for
        // objects must not decide for them
        is dev.mooner.neonjs.builtins.JSMapObject -> -1
        // buffers and typed arrays convert where a plain object does not (a ByteBuffer, a Java array) as well
        is dev.mooner.neonjs.builtins.JSArrayBuffer, is dev.mooner.neonjs.builtins.JSTypedArray, is dev.mooner.neonjs.builtins.JSDataView -> -1
        is JSObject -> when {
            v is dev.mooner.neonjs.builtins.JSDate || v is dev.mooner.neonjs.builtins.temporal.JSTemporalInstant -> 12
            v.isCallable -> 13
            Ops.isArray(v) -> 14
            else -> 15
        }
        else -> -1
    }

    /** [select] with the [sigs] of [cands] at hand. */
    internal fun <E : Executable> select(cands: List<E>, sigs: Array<Sig>, args: Array<Any?>): E? {
        val i = selectIndex(sigs, args)
        return if (i < 0) null else cands[i]
    }

    /** The index in [sigs] of the overload [select] chooses, or -1. */
    internal fun selectIndex(sigs: Array<Sig>, args: Array<Any?>): Int {
        var bestCost = IMPOSSIBLE
        var bestIndex = -1
        // indices of the candidates tied at bestCost (when tiedCount > 0)
        var tied: IntArray? = null
        var tiedCount = 0
        for (index in sigs.indices) {
            val s = sigs[index]
            val pts = s.params
            var total = 0
            if (s.varArgs) {
                if (args.size < pts.size - 1) continue
                for (i in 0 until pts.size - 1) {
                    val k = cost(args[i], pts[i])
                    if (k == IMPOSSIBLE) { total = IMPOSSIBLE; break }
                    total += k
                }
                if (total == IMPOSSIBLE) continue
                val ct = pts.last().componentType
                if (args.size == pts.size && cost(args.last(), pts.last()) != IMPOSSIBLE) total += cost(args.last(), pts.last())
                else for (i in pts.size - 1 until args.size) {
                    val k = cost(args[i], ct)
                    if (k == IMPOSSIBLE) { total = IMPOSSIBLE; break }
                    total += k
                }
                if (total == IMPOSSIBLE) continue
                total += 10
            } else {
                if (pts.size != args.size) continue
                for (i in pts.indices) {
                    val k = cost(args[i], pts[i])
                    if (k == IMPOSSIBLE) { total = IMPOSSIBLE; break }
                    total += k
                }
                if (total == IMPOSSIBLE) continue
            }
            if (total < bestCost) {
                bestIndex = index
                bestCost = total
                tiedCount = 0
            } else if (total == bestCost) {
                val t = tied ?: IntArray(sigs.size).also { tied = it }
                if (tiedCount == 0) t[tiedCount++] = bestIndex
                t[tiedCount++] = index
            }
        }
        return if (tiedCount > 0) mostSpecific(sigs, tied!!, tiedCount) else bestIndex
    }

    /**
     * The overload to call among [tied] ones of equal cost: one whose parameter types are each at least as specific
     * as every other's (Java's rule: `String` over `CharSequence` over `Object`, `int` over `long`), else the first
     * of the maximally specific ones in a fixed order (array parameters last, then by parameter type names). Never
     * the order reflection lists methods in, which differs between JVMs (HotSpot, ART) and so would make a call like
     * `sb.append(null)` mean different things on different platforms. The first [n] elements of [tied] are indices
     * into [sigs]; so is the result.
     */
    private fun mostSpecific(sigs: Array<Sig>, tied: IntArray, n: Int): Int {
        maximum@ for (i in 0 until n) {
            val a = sigs[tied[i]]
            for (j in 0 until n) if (!asSpecific(a, sigs[tied[j]])) continue@maximum
            return tied[i]
        }
        var first = -1
        maximal@ for (i in 0 until n) {
            val a = sigs[tied[i]]
            for (j in 0 until n) {
                val b = sigs[tied[j]]
                if (asSpecific(b, a) && !asSpecific(a, b)) continue@maximal
            }
            if (first < 0 || a.comesBefore(sigs[first])) first = tied[i]
        }
        return first
    }

    /** Whether each parameter type of [a] converts to the matching one of [b] (as specific or more). */
    private fun asSpecific(a: Sig, b: Sig): Boolean {
        val pa = a.params
        val pb = b.params
        if (pa.size != pb.size) return a === b
        for (i in pa.indices) if (!subtype(pa[i], pb[i])) return false
        return true
    }

    private fun subtype(s: Class<*>, t: Class<*>): Boolean = when {
        s == t -> true
        s.isPrimitive && t.isPrimitive -> PRIMITIVE_WIDENING[s]?.contains(t) == true
        s.isPrimitive -> t.isAssignableFrom(boxed(s)!!)
        else -> !t.isPrimitive && t.isAssignableFrom(s)
    }

    fun convertArgs(e: Executable, args: Array<Any?>): Array<Any?> = convertArgs(sig(e), args)

    private fun convertArgs(s: Sig, args: Array<Any?>): Array<Any?> {
        val pts = s.params
        if (!s.varArgs) return Array(pts.size) { i -> toHost(args[i], pts[i], s.generic(i)) }
        val fixed = pts.size - 1
        val out = arrayOfNulls<Any?>(pts.size)
        for (i in 0 until fixed) out[i] = toHost(args[i], pts[i], s.generic(i))
        if (args.size == pts.size && cost(args.last(), pts.last()) != IMPOSSIBLE) {
            out[fixed] = toHost(args.last(), pts.last(), s.generic(fixed))
        } else {
            val ct = pts.last().componentType
            val arr = java.lang.reflect.Array.newInstance(ct, args.size - fixed)
            for (i in fixed until args.size) java.lang.reflect.Array.set(arr, i - fixed, toHost(args[i], ct))
            out[fixed] = arr
        }
        return out
    }

    /** Invokes a host method/constructor, mapping exceptions. */
    fun invoke(m: Method, target: Any?, args: Array<Any?>): Any? = invoke(m, sig(m), target, args)

    /** [invoke] with the [Sig] of [m] at hand. */
    internal fun invoke(m: Method, s: Sig, target: Any?, args: Array<Any?>): Any? {
        var inv = s.invoker
        if (inv == null && s.calls >= 0 && ++s.calls > HostInvokers.threshold) {
            s.calls = -1
            HostInvokers.request(this, m, s)
            inv = s.invoker
        }
        if (inv != null) {
            val r = direct(inv, s, target, args)
            if (r !== HostInvoker.NOT_APPLICABLE) return r
        }
        val conv = convertArgs(s, args)
        val r = try {
            m.invoke(target, *conv)
        } catch (e: InvocationTargetException) {
            throw hostError(e.targetException)
        } catch (e: IllegalAccessException) {
            throw JSException.typeError("Cannot access ${m.name}: ${e.message}")
        } catch (e: IllegalArgumentException) {
            // a receiver or an argument reflection does not accept: the call's fault, not the method's
            throw JSException.typeError("Cannot call ${m.name}: ${e.message}")
        }
        if (s.returnType == Void.TYPE) return Undefined
        return toJS(r)
    }

    /**
     * The call (or read) [inv] makes, or [HostInvoker.NOT_APPLICABLE] where it is not its member's to take: reflection
     * then decides. An invoker that does not link is dropped from [slot] and from the policy.
     */
    internal fun direct(inv: HostInvoker, slot: InvokerSlot, target: Any?, args: Array<Any?>): Any? = try {
        val r = inv.call(this, target, args)
        if (!inv.proven && r !== HostInvoker.NOT_APPLICABLE) inv.proven = true
        r
    } catch (_: HostInvoker.LinkFailure) {
        slot.invoker = null
        HostInvokers.failed(access, inv)
        HostInvoker.NOT_APPLICABLE
    }

    fun construct(c: Constructor<*>, args: Array<Any?>): Any? {
        val conv = convertArgs(c, args)
        val r = try {
            c.newInstance(*conv)
        } catch (e: InvocationTargetException) {
            throw hostError(e.targetException)
        } catch (e: IllegalAccessException) {
            throw JSException.typeError("Cannot access constructor: ${e.message}")
        } catch (e: IllegalArgumentException) {
            throw JSException.typeError("Cannot call constructor: ${e.message}")
        }
        return toJS(r)
    }

    /** `new (Java.type('int[]'))(n)`: a zero-initialized Java array; [len] is capped to protect the host heap. */
    fun newArray(component: Class<*>, len: Any?): Any? {
        val d = Ops.toIntegerOrInfinity(len)
        if (d < 0 || d > MAX_ARRAY_LENGTH) throw JSException.rangeError("Invalid Java array length: ${Ops.toDisplayString(len)}")
        return toJS(javaArray(component, d.toLong()))
    }

    /** Converts a JS array-like (or iterable host collection) to a Java array / List of the given type. */
    fun convertTo(v: Any?, t: Class<*>): Any? {
        if (t.isArray && v is JSObject && v !is HostObject) return javaArrayOf(v, t.componentType)
        if ((t == List::class.java || t == java.util.ArrayList::class.java || t == Collection::class.java) && v is JSObject && v !is HostObject) {
            val n = Ops.lengthOfArrayLike(v)
            if (n > MAX_ARRAY_LENGTH) throw JSException.rangeError("Invalid Java list length: $n")
            realm.agent.reserveAllocation(n * 4)
            val out = java.util.ArrayList<Any?>(n.toInt())
            for (i in 0 until n.toInt()) {
                out.add(toObject(v.get(PK.fromIndex(i.toLong()), v)))
                if (i and 1023 == 1023) realm.agent.checkInterrupt()
            }
            return out
        }
        return toHost(v, t)
    }

    fun hostError(t: Throwable): Throwable = when (t) {
        // (a HostException: thrown under a call the host's member made into JS, and by the host's code there)
        is JSException, is HostException, is TerminationException -> t
        // a fault under a call the host's member made into a context (a nested eval): still a fault here, not a host
        // exception the script catches
        is NeonEngineFaultException -> EngineFaultException(t.cause ?: t)
        is StackOverflowError -> {
            // (in the host's own code, unless a call it made into JS noted its depth first)
            Agent.current.get()?.stackRanOutUncounted()
            t
        }
        is OutOfMemoryError -> t
        else -> HostException(t)
    }
}

/** Live java.util.List view of a JS array. */
class JSListView(internal val bridge: HostBridge, internal val arr: JSObject, private val et: Class<*>, private val jsText: Boolean = false) : java.util.AbstractList<Any?>() {
    /** As JS shows the array, for an object view ([HostAccess.allowObjectViews]); else List's own text. */
    override fun toString(): String = if (jsText) bridge.gate.enter { dev.mooner.neonjs.ext.Inspector.inspect(arr) } else super.toString()

    override val size: Int get() = bridge.gate.enter { Ops.lengthOfArrayLike(arr).toInt() }
    override fun get(index: Int): Any? = bridge.gate.enter {
        if (index < 0 || index >= Ops.lengthOfArrayLike(arr)) throw IndexOutOfBoundsException("$index")
        bridge.toHost(arr.get(index, arr), et)
    }
    override fun set(index: Int, element: Any?): Any? = bridge.gate.enter {
        val old = arr.get(index, arr)
        arr.setOrThrow(index, bridge.toJS(element))
        bridge.toHost(old, et)
    }
    override fun add(index: Int, element: Any?) {
        bridge.gate.enter { Ops.invoke(arr, "splice", arrayOf(index.toDouble(), 0.0, bridge.toJS(element))) }
    }
    override fun removeAt(index: Int): Any? = bridge.gate.enter {
        val r = Ops.invoke(arr, "splice", arrayOf(index.toDouble(), 1.0)) as JSObject
        bridge.toHost(r.get(0, r), et)
    }
}

/** Live java.util.Map view of a JS object's own enumerable string-keyed properties. */
class JSMapView(internal val bridge: HostBridge, internal val obj: JSObject, private val vt: Class<*>, private val jsText: Boolean = false) : java.util.AbstractMap<String, Any?>() {
    /** As JS shows the object (an Error its message and stack), for an object view; else Map's own text. */
    override fun toString(): String = if (jsText) bridge.gate.enter { dev.mooner.neonjs.ext.Inspector.inspect(obj) } else super.toString()

    /**
     * The entries as they are when asked for; an entry's setValue and the iterator's remove change the JS object, as
     * they change a map.
     */
    override val entries: MutableSet<MutableMap.MutableEntry<String, Any?>>
        get() {
            val snapshot = bridge.gate.enter {
                val list = ArrayList<Entry>()
                for (k in obj.ownPropertyKeys()) {
                    if (k is JSSymbol) continue
                    val d = obj.getOwnProperty(k) ?: continue
                    if (!d.enumerable) continue
                    list.add(Entry(PK.toStringKey(k), bridge.toHost(obj.get(k, obj), vt)))
                }
                list
            }
            return object : java.util.AbstractSet<MutableMap.MutableEntry<String, Any?>>() {
                override val size: Int get() = snapshot.size

                override fun iterator(): MutableIterator<MutableMap.MutableEntry<String, Any?>> = object : MutableIterator<MutableMap.MutableEntry<String, Any?>> {
                    private var next = 0
                    override fun hasNext() = next < snapshot.size
                    override fun next(): MutableMap.MutableEntry<String, Any?> {
                        if (next >= snapshot.size) throw NoSuchElementException()
                        return snapshot[next++]
                    }
                    override fun remove() {
                        check(next > 0) { "next() not called" }
                        this@JSMapView.remove(snapshot[next - 1].key)
                    }
                }
            }
        }

    private inner class Entry(key: String, value: Any?) : java.util.AbstractMap.SimpleEntry<String, Any?>(key, value) {
        override fun setValue(value: Any?): Any? {
            put(key, value)
            return super.setValue(value)
        }
    }

    override fun get(key: String): Any? = bridge.gate.enter { bridge.toHost(obj.get(PK.fromString(key), obj), vt) }
    override fun containsKey(key: String): Boolean = bridge.gate.enter { obj.hasProperty(PK.fromString(key)) }
    override fun put(key: String, value: Any?): Any? = bridge.gate.enter {
        val k = PK.fromString(key)
        val old = obj.get(k, obj)
        obj.setOrThrow(k, bridge.toJS(value))
        bridge.toHost(old, vt)
    }
    override fun remove(key: String): Any? = bridge.gate.enter {
        val k = PK.fromString(key)
        val old = obj.get(k, obj)
        obj.delete(k)
        bridge.toHost(old, vt)
    }
}

/** The live entries of a JS Map's table, as JS values: each key and value with its cursor (a snapshot of the order). */
private fun tableEntries(map: dev.mooner.neonjs.builtins.JSMapObject): List<Pair<Any?, Any?>> {
    val out = ArrayList<Pair<Any?, Any?>>()
    val c = map.table.cursor()
    while (map.table.advance(c)) out.add(c.key to c.value)
    return out
}

/**
 * Live java.util.Map view of a JS `Map`'s entries (keys and values converted as parameters are, [kt] and [vt]), as
 * GraalJS gives one; it comes back to its context as the same Map. Keys are looked up as the JS values they convert
 * to (a Java `Integer` 1 finds the key `1`).
 */
class JSMapEntriesView(
    internal val bridge: HostBridge,
    internal val map: dev.mooner.neonjs.builtins.JSMapObject,
    private val kt: Class<*>,
    private val vt: Class<*>,
    private val jsText: Boolean = false,
) : java.util.AbstractMap<Any?, Any?>() {
    override fun toString(): String = if (jsText) bridge.gate.enter { dev.mooner.neonjs.ext.Inspector.inspect(map) } else super.toString()

    override val size: Int get() = bridge.gate.enter { map.table.size }

    override fun containsKey(key: Any?): Boolean = bridge.gate.enter { map.table.has(bridge.toJS(key)) }

    override fun get(key: Any?): Any? = bridge.gate.enter {
        val v = map.table.get(bridge.toJS(key))
        if (v === Undefined) null else bridge.toHost(v, vt)
    }

    override fun put(key: Any?, value: Any?): Any? = bridge.gate.enter {
        val k = bridge.toJS(key)
        val old = map.table.get(k)
        map.table.set(k, bridge.toJS(value))
        if (old === Undefined) null else bridge.toHost(old, vt)
    }

    override fun remove(key: Any?): Any? = bridge.gate.enter {
        val k = bridge.toJS(key)
        val old = map.table.get(k)
        map.table.delete(k)
        if (old === Undefined) null else bridge.toHost(old, vt)
    }

    override fun clear() = bridge.gate.enter { map.table.clear() }

    /** The entries as they are when asked for; an entry's setValue and the iterator's remove change the Map. */
    override val entries: MutableSet<MutableMap.MutableEntry<Any?, Any?>>
        get() {
            val snapshot = bridge.gate.enter { tableEntries(map).map { (k, v) -> Entry(bridge.toHost(k, kt), bridge.toHost(v, vt), k) } }
            return object : java.util.AbstractSet<MutableMap.MutableEntry<Any?, Any?>>() {
                override val size: Int get() = snapshot.size

                override fun iterator(): MutableIterator<MutableMap.MutableEntry<Any?, Any?>> = object : MutableIterator<MutableMap.MutableEntry<Any?, Any?>> {
                    private var next = 0
                    override fun hasNext() = next < snapshot.size
                    override fun next(): MutableMap.MutableEntry<Any?, Any?> {
                        if (next >= snapshot.size) throw NoSuchElementException()
                        return snapshot[next++]
                    }
                    override fun remove() {
                        check(next > 0) { "next() not called" }
                        bridge.gate.enter { map.table.delete(snapshot[next - 1].jsKey) }
                    }
                }
            }
        }

    private inner class Entry(key: Any?, value: Any?, val jsKey: Any?) : java.util.AbstractMap.SimpleEntry<Any?, Any?>(key, value) {
        override fun setValue(value: Any?): Any? {
            bridge.gate.enter { map.table.set(jsKey, bridge.toJS(value)) }
            return super.setValue(value)
        }
    }
}

/** Live java.util.Set view of a JS `Set`'s values (converted as parameters are, [et]); it comes back as the same Set. */
class JSSetView(
    internal val bridge: HostBridge,
    internal val set: dev.mooner.neonjs.builtins.JSMapObject,
    private val et: Class<*>,
    private val jsText: Boolean = false,
) : java.util.AbstractSet<Any?>() {
    override fun toString(): String = if (jsText) bridge.gate.enter { dev.mooner.neonjs.ext.Inspector.inspect(set) } else super.toString()

    override val size: Int get() = bridge.gate.enter { set.table.size }

    override fun contains(element: Any?): Boolean = bridge.gate.enter { set.table.has(bridge.toJS(element)) }

    override fun add(element: Any?): Boolean = bridge.gate.enter {
        val v = bridge.toJS(element)
        if (set.table.has(v)) false else {
            set.table.set(v, v)
            true
        }
    }

    override fun remove(element: Any?): Boolean = bridge.gate.enter { set.table.delete(bridge.toJS(element)) }

    override fun clear() = bridge.gate.enter { set.table.clear() }

    /** The values as they are when asked for; the iterator's remove changes the Set. */
    override fun iterator(): MutableIterator<Any?> {
        val snapshot = bridge.gate.enter { tableEntries(set).map { it.first } }
        return object : MutableIterator<Any?> {
            private var next = 0
            override fun hasNext() = next < snapshot.size
            override fun next(): Any? {
                if (next >= snapshot.size) throw NoSuchElementException()
                return bridge.gate.enter { bridge.toHost(snapshot[next++], et) }
            }
            override fun remove() {
                check(next > 0) { "next() not called" }
                bridge.gate.enter { set.table.delete(snapshot[next - 1]) }
            }
        }
    }
}
