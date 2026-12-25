package dev.mooner.neonjs.runtime

import dev.mooner.neonjs.compiler.TemplateSite

/** A realm: set of intrinsics, global object and global environment. */
class Realm(@JvmField val agent: Agent) {
    lateinit var objectPrototype: JSObject
    lateinit var functionPrototype: JSObject
    lateinit var arrayPrototype: JSObject
    lateinit var mapPrototype: JSObject
    lateinit var setPrototype: JSObject
    lateinit var datePrototype: JSObject
    /** The shape objects without a prototype start with that are made by Object.create (others have a shape of their own each). */
    private val bareShape: Shape = Shape.newRoot(JSObject::class.java)
    /** A new object without a prototype, as Object.create(null) makes it. */
    fun bareObject(): JSObject = JSObject(null).also { it.startEmpty(bareShape) }
    lateinit var stringPrototype: JSObject
    /**
     * The receiver shape of string primitives in property caches (PropCache.getString): no own named property, this
     * realm's String.prototype their prototype.
     */
    @JvmField val stringShape: Shape = Shape.newRoot(CharSequence::class.java)
    lateinit var numberPrototype: JSObject
    /** As [stringShape], of numbers (PropCache.getNumber): no own property, Number.prototype their prototype. */
    @JvmField val numberShape: Shape = Shape.newRoot(java.lang.Double::class.java)

    /** As [numberShape], of symbols. */
    @JvmField val symbolShape: Shape = Shape.newRoot(JSSymbol::class.java)
    lateinit var booleanPrototype: JSObject
    lateinit var symbolPrototype: JSObject
    lateinit var bigintPrototype: JSObject
    lateinit var errorPrototype: JSObject
    val errorPrototypes = HashMap<ErrorKind, JSObject>()
    val errorConstructors = HashMap<ErrorKind, JSObject>()

    lateinit var iteratorPrototype: JSObject
    internal lateinit var iteratorHelperPrototype: JSObject
    lateinit var asyncIteratorPrototype: JSObject
    lateinit var arrayIteratorPrototype: JSObject
    lateinit var arrayIteratorNext: JSObject
    lateinit var arrayProtoValues: JSObject
    lateinit var generatorFunctionPrototype: JSObject
    lateinit var generatorPrototype: JSObject
    /** %GeneratorPrototype%.next: for-of steps a generator whose next it is without its result objects (Iteration.stepValue). */
    lateinit var generatorNext: JSObject
    lateinit var asyncFunctionPrototype: JSObject
    lateinit var asyncGeneratorFunctionPrototype: JSObject
    lateinit var asyncGeneratorPrototype: JSObject
    lateinit var asyncFromSyncIteratorPrototype: JSObject
    lateinit var promisePrototype: JSObject
    lateinit var promiseConstructor: JSObject
    /** The original Promise.prototype.then and getter of Promise's @@species, and where they were last (vm.Promises.plain). */
    internal lateinit var promiseThen: JSObject
    @JvmField internal var promiseResolve: JSObject? = null
    @JvmField internal var promiseSpeciesGetter: Any? = null
    @JvmField internal var promiseSlots: dev.mooner.neonjs.vm.PromiseSlots? = null

    lateinit var objectConstructor: JSObject
    lateinit var functionConstructor: JSObject
    lateinit var arrayConstructor: JSObject
    /** The shape this realm's arrays start with (JsIr.ARRAY_PROTO). */
    @JvmField var arrayShape: Shape? = null
    /** The shapes closures are made with (Rt.closureSite), by prototype (4) and own properties (8). */
    @JvmField val closureShapes = arrayOfNulls<Shape>(32)
    /** The shapes of arguments objects of 0 to 5 arguments (Rt.argumentsProps): `callee` an accessor, then a value. */
    @JvmField val argumentsShapes = arrayOfNulls<Shape>(12)
    @JvmField internal var nativeSite: NativeSite? = null

    /** The objects of the realm being set up ([PropertyMap.build]); null once it is. */
    private var building: ArrayList<JSObject>? = null

    /** Runs [install], which gives the realm's objects properties they start with. */
    internal fun settingUp(install: () -> Unit) {
        val outer = building
        if (outer == null) building = ArrayList(128)
        try {
            install()
        } finally {
            if (outer == null) settle()
        }
    }

    private fun settle() {
        val all = building
        building = null
        if (all == null) return
        for (o in all) o.settle()
        // (before any code has a shape of theirs: the first loop over an array gave Object.prototype another one, which every
        // speculation on a prototype chain failed for)
        PlainArrays.watch(this)
    }

    /** Whether [o], one of the realm's own, is being set up: its properties are defined without a shape for each from here on. */
    internal fun setUp(o: JSObject): Boolean {
        val all = building ?: return false
        val s = o.shape
        if (s != null && !s.cacheable) return s.layout != null && o.special and (JSObject.SPECIAL_GET or JSObject.SPECIAL_SET or JSObject.SPECIAL_HAS) == 0
        if (o.special and (JSObject.SPECIAL_GET or JSObject.SPECIAL_SET or JSObject.SPECIAL_HAS or JSObject.WATCHED) != 0) return false
        o.build()
        all.add(o)
        return true
    }
    @JvmField internal val codeCache = dev.mooner.neonjs.vm.CodeCache()
    /** The shape of a constructor's `prototype` object: `constructor` alone. */
    @JvmField var prototypeShape: Shape? = null
    /** The getter Array's @@species was made with (ArrayBuiltins.defaultSpecies). */
    @JvmField var arraySpeciesGetter: Any? = null
    /** (what ArrayBuiltins.defaultSpecies found last) */
    @JvmField var speciesSlots: dev.mooner.neonjs.builtins.SpeciesSlots? = null
    /** (what Iteration.isPristineArrayIteration found last) */
    @JvmField var iterationSlots: dev.mooner.neonjs.vm.IterationSlots? = null
    /** Shapes of Array.prototype and Object.prototype without a Symbol.isConcatSpreadable (ArrayBuiltins.concatDense). */
    @JvmField var concatArrayShape: Shape? = null
    @JvmField var concatObjectShape: Shape? = null
    lateinit var throwTypeError: JSObject
    lateinit var evalFunction: JSObject

    lateinit var globalObject: JSObject
    lateinit var globalEnv: GlobalEnv

    /** Additional intrinsics by name (e.g. "%Map.prototype%"). */
    val intrinsics = HashMap<String, JSObject>()

    /** Realm-level host/runtime state (module map, loader, ...). */
    val intrinsicsAny = HashMap<String, Any?>()

    /** Template objects cached per site. */
    val templateMap = java.util.WeakHashMap<TemplateSite, JSArray>()

    /** Host-defined data attached to this realm. */
    @JvmField var hostData: Any? = null

    /**
     * Array iteration without its observable steps (vm.Iteration): Array.prototype.values as installed, and the shapes
     * and slots of the prototypes last seen intact (their @@iterator and next the original functions, no `return` on the
     * array iterators' prototype chain). A shape is a structural fact; the slots' values are compared each time.
     */
    @JvmField var arrayValues: JSObject? = null
    @JvmField var iterApShape: Shape? = null
    @JvmField var iterApSlot = -1
    @JvmField var iterAipShape: Shape? = null
    @JvmField var iterAipSlot = -1
    @JvmField var closeAipShape: Shape? = null

    /** By element type: TypedArrayBuiltins.defaultSpecies. */
    @JvmField internal val typedSpecies = arrayOfNulls<Any>(16)
    /** %TypedArray% and its Symbol.species's intrinsic getter. */
    @JvmField internal var typedArrayConstructor: JSObject? = null
    @JvmField internal var typedSpeciesGetter: JSObject? = null

    /** Where JSON.stringify reads the `toJSON` of the objects it writes, and how long the last text was. */
    @JvmField internal val toJSON = PropSite("toJSON")
    /** Where the `then` of what promises are resolved with is read. */
    @JvmField internal val then = PropSite("then")
    @JvmField internal var jsonLength = 16
    @JvmField var closeIpShape: Shape? = null
    @JvmField var closeOpShape: Shape? = null

    /**
     * What regular expression literals of this realm are made from (RegExpBuiltins.literal): %RegExp.prototype% and
     * the shape of their one property, `lastIndex`, so that each evaluation of a literal makes its object without a
     * lookup or a shape transition.
     */
    @JvmField var regExpLiteralProto: JSObject? = null
    @JvmField var regExpLiteralShape: Shape? = null

    /** The legacy static properties of %RegExp% (RegExpBuiltins.statics). */
    @JvmField internal var regExpStatics: dev.mooner.neonjs.builtins.LegacyRegExpStatics? = null

    /** The shape of iterator results (`value`, `done`), which Iteration.createIterResult makes them with. */
    @JvmField var iterResultShape: Shape? = null
    /** The original `next` of string, Map and Set iterators, whose steps Iteration.stepValue makes without a result object. */
    @JvmField var stringIteratorNext: JSObject? = null
    @JvmField var mapIteratorNext: JSObject? = null
    @JvmField var setIteratorNext: JSObject? = null
    @JvmField internal var stringIteratorPrototype: JSObject? = null
    @JvmField internal var mapIteratorPrototype: JSObject? = null
    @JvmField internal var setIteratorPrototype: JSObject? = null

    fun intrinsic(name: String): JSObject = intrinsics[name] ?: throw IllegalStateException("missing intrinsic $name")

    fun newError(kind: ErrorKind, message: String): JSErrorObject {
        val o = JSErrorObject(errorPrototypes[kind] ?: errorPrototype)
        o.defineOwn("message", message, Attr.WC)
        if (agent.topFrame != null) agent.captureStack(o)
        return o
    }

    fun typeError(message: String) = JSException(newError(ErrorKind.TYPE, message))
    fun rangeError(message: String) = JSException(newError(ErrorKind.RANGE, message))
    fun syntaxError(message: String) = JSException(newError(ErrorKind.SYNTAX, message))

    /** Runs [block] with this realm as the current realm and the agent bound to the thread. */
    inline fun <R> enter(block: () -> R): R = agent.enter {
        val prev = agent.currentRealm
        agent.currentRealm = this
        try {
            block()
        } finally {
            agent.currentRealm = prev
        }
    }
}
