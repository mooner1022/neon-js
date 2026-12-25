package dev.mooner.neonjs.runtime

/** Base class for function objects that carry a `[[Realm]]`. */
abstract class JSFunction(@JvmField val realm: Realm, proto: JSObject?) : JSObject(proto) {
    init {
        special = special or CALLABLE
    }

    override val className: String get() = "Function"

    /** Best-effort name for messages and stack traces (does not invoke getters). */
    open fun debugName(): String {
        val p = props ?: return ""
        val i = p.find("name")
        if (i < 0 || p.flags[i] and Attr.ACCESSOR != 0) return ""
        val v = p.at(i)
        return if (v is CharSequence) v.toString() else ""
    }

    /** SetFunctionName */
    fun setFunctionName(key: Any, prefix: String? = null) {
        var name = PK.functionName(key)
        if (prefix != null) name = if (name.isEmpty()) "$prefix " else "$prefix $name"
        defineOwn("name", name, Attr.CONFIGURABLE)
    }

    /** Source text for Function.prototype.toString. */
    open fun sourceText(): String = "function ${debugName()}() { [native code] }"
}

fun interface NativeImpl {
    fun invoke(f: NativeFunction, thisArg: Any?, args: Array<Any?>, newTarget: JSObject?): Any?
}

/**
 * The Math functions the optimizing tier computes in place (jit/opt: JsIr.MATH): ids of [NativeFunction.intrinsic], each
 * computed with the Java method its builtin calls.
 */
object MathIntrinsic {
    const val ABS = 1
    const val SQRT = 2
    const val SIN = 3
    const val COS = 4
    const val TAN = 5
    const val ATAN = 6
    const val EXP = 7
    const val LOG = 8
    const val FLOOR = 9
    const val CEIL = 10
    const val ATAN2 = 11
    const val POW = 12
    /** String.prototype.charCodeAt (JsIr.CHAR_CODE: a string's code unit in place, the builtin's steps otherwise). */
    const val CHAR_CODE_AT = 13
    const val ROUND = 14
    const val TRUNC = 15
    /** Math.min and Math.max of two arguments (calls with other counts are not the intrinsic). */
    const val MIN = 16
    const val MAX = 17

    /** Math.imul: the int32 product of its arguments as int32s (an int where the tier has ints). */
    const val IMUL = 18
    /** Array.isArray and Object.is (JsIr.PREDICATE: a boolean computed in place, no call). */
    const val IS_ARRAY = 19
    const val OBJECT_IS = 20

    /** The getter of a typed array's `length` (JsIr.TYPED_LENGTH), never called as a function in place. */
    const val TYPED_LENGTH = 21

    /** String.prototype.charAt (JsIr.CHAR_AT). */
    const val CHAR_AT = 22
    /** Builtins called in place without an argument array (JsIr.BUILTIN), as JitRt has them for the usual receiver. */
    const val ARRAY_PUSH = 23
    const val MAP_GET = 24
    const val MAP_HAS = 25
    const val MAP_SET = 26
    const val SET_ADD = 27
    const val SET_HAS = 28
    fun isInPlace(id: Int) = id in ARRAY_PUSH..SET_HAS

    /** Builtins of Array.prototype that call a function for each element (jit/opt: HostedSite). */
    const val FOR_EACH = 29
    const val MAP = 30
    const val FILTER = 31
    const val SOME = 32
    const val EVERY = 33
    const val FIND = 34
    const val FIND_INDEX = 35
    const val REDUCE = 36
    const val SORT = 37
    const val TO_SORTED = 38
    const val FIND_LAST = 39
    const val FIND_LAST_INDEX = 40
    const val REDUCE_RIGHT = 41
    fun takesCallback(id: Int) = id in FOR_EACH..REDUCE_RIGHT

    /** Number.prototype.toString, of none or one argument (JsIr.NUMBER_STRING). */
    const val NUMBER_TO_STRING = 42

    /** Function.prototype.call and apply: the call they make is made in their place (CallFeedback.inner). */
    const val FN_CALL = 43
    const val FN_APPLY = 44
    /** (feedback only) A bound function: the call of its target, with what it is bound to, is made in its place too. */
    const val BOUND = 45
    fun callsThis(id: Int) = id in FN_CALL..BOUND

    /** The number of arguments of intrinsic [id] (-1: no call is made in place). */
    fun arity(id: Int) = if (id == TYPED_LENGTH || takesCallback(id) || callsThis(id)) -1 else if (id == ATAN2 || id == POW || id == MIN || id == MAX || id == IMUL || id == OBJECT_IS || id == MAP_SET) 2 else 1

    /** Whether intrinsic [id] gives a boolean ([IS_ARRAY], [OBJECT_IS]). */
    fun isPredicate(id: Int) = id == IS_ARRAY || id == OBJECT_IS
}

/** What the builtin functions of a realm start with: the shape of `length` and `name`, for those of a prototype that has [roots] (JSObject.childShapes). */
internal class NativeSite(@JvmField val roots: Any?, @JvmField val shape: Shape)

/** Builtin function implemented in Kotlin. */
open class NativeFunction(
    realm: Realm,
    name: Any,
    length: Int,
    @JvmField val impl: NativeImpl,
    isConstructor: Boolean = false,
    proto: JSObject? = realm.functionPrototype,
    namePrefix: String? = null,
) : JSFunction(realm, proto) {
    /** Optional internal slots for builtins that need state (e.g. promise resolving functions). */
    @JvmField var slot0: Any? = null
    /**
     * For a builtin the optimizing tier computes in place where the feedback names it ([MathIntrinsic]; 0: none). The
     * same in every realm: the function's Kotlin, not the object.
     */
    @JvmField var intrinsic = 0
    /** A builtin constructor's `prototype`, a property of it that never changes (builtins.makeCtor), else null. */
    @JvmField internal var instances: JSObject? = null

    init {
        if (isConstructor) special = special or CONSTRUCTOR
        val site = if (name is String && namePrefix == null && javaClass === NativeFunction::class.java) site(realm) else null
        if (site != null) {
            shape = site.shape
            s0 = Ops.num(length)
            s1 = name
        } else {
            defineOwn("length", Ops.num(length), Attr.CONFIGURABLE)
            setFunctionName(name, namePrefix)
        }
    }

    override val home: Realm get() = realm

    /** The realm's [NativeSite] where this function, still without properties, starts so; else null. */
    private fun site(realm: Realm): NativeSite? {
        val p = proto ?: return null
        val site = realm.nativeSite
        if (site != null && site.roots === p.childShapes) return site
        // (Function.prototype, the first function there is, is one of these itself; Object.prototype is its prototype)
        if (p !is NativeFunction || p !== realm.functionPrototype) return null
        val shape = Shape.emptyShapeOf(this)?.takeIf { it.shared }?.appendAll(arrayOf("length", "name"), Attr.CONFIGURABLE) ?: return null
        return NativeSite(p.childShapes, shape).also { realm.nativeSite = it }
    }

    override fun call(thisArg: Any?, args: Array<Any?>): Any? {
        val ag = realm.agent
        // a call like any other for the limits: natives calling natives (a bound join as a toString, a native as a
        // callback of forEach) otherwise never reached a check
        ag.tick()
        val prev = ag.currentRealm
        if (prev === realm) return impl.invoke(this, thisArg, args, null)
        ag.currentRealm = realm
        try {
            return impl.invoke(this, thisArg, args, null)
        } finally {
            ag.currentRealm = prev
        }
    }

    override fun construct(args: Array<Any?>, newTarget: JSObject): Any? {
        val ag = realm.agent
        ag.tick()
        val prev = ag.currentRealm
        if (prev === realm) return impl.invoke(this, Undefined, args, newTarget)
        ag.currentRealm = realm
        try {
            return impl.invoke(this, Undefined, args, newTarget)
        } finally {
            ag.currentRealm = prev
        }
    }

    override fun sourceText(): String = "function ${debugName()}() { [native code] }"
}

/** Bound function exotic object. */
class BoundFunction(
    @JvmField val target: JSObject,
    @JvmField val boundThis: Any?,
    @JvmField val boundArgs: Array<Any?>,
    proto: JSObject?,
) : JSObject(proto) {
    init {
        special = special or CALLABLE
        if (target.isConstructor) special = special or CONSTRUCTOR
    }

    override val className: String get() = "Function"

    private fun allArgs(args: Array<Any?>): Array<Any?> {
        if (boundArgs.isEmpty()) return args
        if (args.isEmpty()) return boundArgs.copyOf()
        // (as Function.prototype.apply's limit: a chain of bound functions otherwise multiplies its arguments unchecked)
        if (boundArgs.size.toLong() + args.size > 10_000_000) throw JSException.rangeError("Too many arguments")
        val a = arrayOfNulls<Any?>(boundArgs.size + args.size)
        System.arraycopy(boundArgs, 0, a, 0, boundArgs.size)
        System.arraycopy(args, 0, a, boundArgs.size, args.size)
        return a
    }

    // (the target of a bound function may be a bound function, as many times over as bind was called: a level of
    // the call depth each, Agent.nested)
    override fun call(thisArg: Any?, args: Array<Any?>): Any? {
        if (target !is BoundFunction) return target.call(boundThis, allArgs(args))
        val agent = Agent.current.get() ?: return target.call(boundThis, allArgs(args))
        return agent.nested { target.call(boundThis, allArgs(args)) }
    }

    override fun construct(args: Array<Any?>, newTarget: JSObject): Any? {
        val nt = if (newTarget === this) target else newTarget
        if (target !is BoundFunction) return target.construct(allArgs(args), nt)
        val agent = Agent.current.get() ?: return target.construct(allArgs(args), nt)
        return agent.nested { target.construct(allArgs(args), nt) }
    }
}

/** Wrapper objects for Boolean, Number, Symbol and BigInt primitives. */
open class JSPrimitiveWrapper(proto: JSObject?, @JvmField val primitive: Any) : JSObject(proto) {
    override val className: String
        get() = when (primitive) {
            is Boolean -> "Boolean"
            is Double -> "Number"
            else -> "Object"
        }
}
