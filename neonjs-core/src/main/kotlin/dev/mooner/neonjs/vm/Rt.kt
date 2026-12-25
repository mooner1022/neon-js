package dev.mooner.neonjs.vm

import dev.mooner.neonjs.compiler.*
import dev.mooner.neonjs.parser.FunctionKind
import dev.mooner.neonjs.runtime.*
import dev.mooner.neonjs.builtins.Builtins
import dev.mooner.neonjs.builtins.JSTypedArray

/** Runtime support routines shared by the interpreter and compiled code. */
object Rt {

    // ------------------------------------------------------------------ globals

    @JvmStatic
    fun loadGlobal(realm: Realm, name: String, forTypeof: Boolean): Any? {
        val ge = realm.globalEnv
        val b = ge.lexical[name]
        if (b != null) {
            if (b.value === Uninitialized) throw JSException.referenceError("Cannot access '$name' before initialization")
            return b.value
        }
        val g = ge.global
        val pm = g.props
        if (pm != null) {
            val i = pm.find(name)
            if (i >= 0 && pm.flags[i] and Attr.ACCESSOR == 0) return pm.at(i)
        }
        val v = g.getOwnValue(name, g)
        if (v !== NotFound) return v
        if (!g.hasProperty(name)) {
            if (forTypeof) return Undefined
            throw JSException.referenceError("$name is not defined")
        }
        return g.get(name, g)
    }

    @JvmStatic
    fun storeGlobal(realm: Realm, name: String, value: Any?, strict: Boolean) {
        val ge = realm.globalEnv
        val b = ge.lexical[name]
        if (b != null) {
            if (b.value === Uninitialized) throw JSException.referenceError("Cannot access '$name' before initialization")
            if (!b.mutable) throw JSException.typeError("Assignment to constant variable.")
            b.value = value
            return
        }
        val g = ge.global
        val pm = g.props
        if (pm != null) {
            val i = pm.find(name)
            if (i >= 0 && pm.flags[i] and (Attr.ACCESSOR or Attr.WRITABLE) == Attr.WRITABLE) {
                pm.put(i, value)
                return
            }
        }
        if (strict && !g.hasProperty(name)) throw JSException.referenceError("$name is not defined")
        if (!g.set(name, value, g) && strict) throw JSException.typeError("Cannot assign to read only property '$name' of object '#<Object>'")
    }

    @JvmStatic
    fun initGlobalLexical(realm: Realm, name: String, value: Any?) {
        val b = realm.globalEnv.lexical[name] ?: throw IllegalStateException("global lexical $name not declared")
        b.value = value
    }

    /** Annex B: assigns the var binding of a block-level function in global / eval var scopes. */
    @JvmStatic
    fun storeAnnexBVar(env: Env?, name: String, value: Any?, realm: Realm) {
        var e = env
        while (e != null) {
            if (e is DeclEnv && e.info.evalVarTarget) {
                val ext = e.extension
                if (ext != null && ext.containsKey(name)) {
                    ext[name] = value
                    return
                }
                val i = e.info.lookup(name)
                if (i >= 0) {
                    e.vars[i] = value
                    return
                }
            }
            if (e is GlobalEnv) {
                val g = e.global
                g.set(name, value, g)
                return
            }
            e = e.parent
        }
        val g = realm.globalEnv.global
        g.set(name, value, g)
    }

    @JvmStatic
    fun initThisDynamic(env: Env?, value: Any?) {
        var e = env
        while (e != null) {
            if (e is DeclEnv) {
                val i = e.info.lookup("this")
                if (i >= 0) {
                    if (e.vars[i] !== Uninitialized) throw JSException.referenceError("Super constructor may only be called once")
                    e.vars[i] = value
                    return
                }
            }
            e = e.parent
        }
        throw JSException.syntaxError("'super' keyword unexpected here")
    }

    /** Op.PROMISE_OF. */
    @JvmStatic
    fun promiseOf(realm: Realm, v: Any?, k: Int): Any? {
        val p = Promises.newPromise(realm)
        if (k == 0) Promises.resolvePromise(realm, p, v) else Promises.rejectPromise(realm, p, v)
        return p
    }

    // ------------------------------------------------------------------ properties

    @JvmStatic
    fun getPrimitiveProp(realm: Realm, o: Any?, site: PropSite): Any? =
        if (o is Double) PropCache.getNumber(realm, o, site) else if (o is JSSymbol) PropCache.getSymbol(realm, o, site) else Ops.getV(realm, o, site.key)

    @JvmStatic
    fun readOnlyError(key: Any, o: Any?): JSException =
        JSException.typeError("Cannot assign to read only property '${Ops.describeKey(key)}' of ${Ops.describe(o)}")

    @JvmStatic
    fun putPrimitive(realm: Realm, o: Any?, key: Any, v: Any?, strict: Boolean) {
        if (o === Undefined || o === Null) throw JSException.typeError("Cannot set properties of ${Ops.toDisplayString(o)} (setting '${Ops.describeKey(key)}')")
        if (!Ops.putV(realm, o, key, v) && strict) {
            // (a string shown in part: the whole of a long one was copied into every such error, uncharged)
            val text = Ops.toDisplayString(o).let { if (it.length > 40) it.substring(0, 40) + "..." else it }
            throw JSException.typeError("Cannot create property '${Ops.describeKey(key)}' on ${Ops.typeOf(o)} '$text'")
        }
    }

    @JvmStatic
    fun keyForBase(o: Any?, key: Any?): Any {
        if (o === Undefined || o === Null) {
            throw JSException.typeError("Cannot read properties of ${Ops.toDisplayString(o)} (reading '${if (key is JSSymbol) key.toString() else Ops.toDisplayString(key)}')")
        }
        // ToPropertyKey of a number has no side effects: keep it a Double so the element fast paths apply (an
        // Int key would be boxed again on every `a[i] += x`)
        if (key is Double) return key
        return Ops.toPropertyKey(key)
    }

    // Compiled code's loops call this for `a[i] += x` and for keys of unknown type, and HotSpot inlines a hot method
    // of up to 325 bytes of bytecode only (-XX:FreqInlineSize): what is not an array's or a typed array's own read
    // is in getElemOfObject and getElemOfPrimitive, to keep this one under that
    // (MethodSizeTest.elementReadsAndWritesStayInlinable).
    @JvmStatic
    fun getElem(realm: Realm, o: Any?, key: Any?): Any? {
        // compound assignments (`a[i] += x`) pass the key already converted by TO_KEY_FOR_BASE: an Int index
        if (key is Int && key >= 0) {
            if (o is JSArray) return o.getIndexFast(key)
            if (o is JSTypedArray) return o.getIndex(key)
        }
        if (o is JSArray && key is Double) {
            val i = key.toInt()
            if (i >= 0 && i.toDouble() == key) return o.getIndexFast(i)
        }
        if (o is JSTypedArray && key is Double) {
            val i = key.toInt()
            if (i >= 0 && i.toDouble() == key) return o.getIndex(i)
        }
        return if (o is JSObject) getElemOfObject(o, key) else getElemOfPrimitive(realm, o, key)
    }

    /** [getElem] of an object by a key that is no index of its dense elements. */
    private fun getElemOfObject(o: JSObject, key: Any?): Any? {
        if (o.special and JSObject.FOREIGN_ARRAY != 0 && key is Double) return getForeignElem(o, key)
        val pk = if (key is String) PK.fromString(key) else Ops.toPropertyKey(key)
        // an own data property of an ordinary object (one used as a dictionary), without the general steps' calls
        if (o.shape != null && o.special and (JSObject.EXOTIC_OWN or JSObject.SPECIAL_GET) == 0) {
            val i = o.find(pk)
            if (i >= 0 && o.flags[i] and Attr.ACCESSOR == 0) return o.at(i)
        }
        return o.get(pk, o)
    }

    /** [getElem] of a host List or array's element, without the property key and `length` lookups. */
    private fun getForeignElem(o: JSObject, key: Double): Any? {
        val i = key.toInt()
        if (i.toDouble() == key) {
            val v = foreignElementOrNotFound(o, i)
            if (v !== NotFound) return v
        }
        return o.get(Ops.toPropertyKey(key), o)
    }

    /** [getElem] of a value that is no object. */
    private fun getElemOfPrimitive(realm: Realm, o: Any?, key: Any?): Any? {
        if (o === Undefined || o === Null) {
            throw JSException.typeError("Cannot read properties of ${Ops.toDisplayString(o)} (reading '${if (key is JSSymbol) key.toString() else Ops.toDisplayString(key)}')")
        }
        if (o is CharSequence && key is Double) {
            val i = key.toInt()
            if (i >= 0 && i.toDouble() == key && i < o.length) return Ops.charString(o[i])
        }
        return Ops.getV(realm, o, Ops.toPropertyKey(key))
    }

    /**
     * The entry of the own data property [key] (an array index) of [o], an ordinary object: one used as a dictionary of
     * numbers. -1 where it has none, or [o] is any other value: the general steps' then.
     */
    @JvmStatic
    fun entryToRead(o: Any?, key: Int): Int {
        if (o !is JSObject || o.shape == null || o.special and (JSObject.EXOTIC_OWN or JSObject.SPECIAL_GET or JSObject.FOREIGN_ARRAY) != 0) return -1
        val i = o.findIndex(key)
        return if (i >= 0 && o.flags[i] and Attr.ACCESSOR == 0) i else -1
    }

    /** [entryToRead], of a property an assignment to [o] writes (ordinarySet's first case). */
    @JvmStatic
    fun entryToWrite(o: Any?, key: Int): Int {
        if (o !is JSObject || o.shape == null || o.special and (JSObject.EXOTIC_OWN or JSObject.SPECIAL_SET or JSObject.FOREIGN_ARRAY) != 0) return -1
        val i = o.findIndex(key)
        return if (i >= 0 && o.flags[i] and (Attr.ACCESSOR or Attr.WRITABLE) == Attr.WRITABLE) i else -1
    }

    @JvmStatic
    fun putElem(realm: Realm, o: Any?, key: Any?, v: Any?, strict: Boolean) {
        if (key is Int && key >= 0) {
            if (o is JSArray && o.trySetIndexFast(key, v)) return
            if (o is JSTypedArray && !o.buffer.immutable) {
                o.setIndex(key, v)
                return
            }
        }
        if (o is JSArray && key is Double) {
            val i = key.toInt()
            if (i >= 0 && i.toDouble() == key && o.trySetIndexFast(i, v)) return
        }
        if (o is JSTypedArray && key is Double && !o.buffer.immutable) {
            val i = key.toInt()
            if (i >= 0 && i.toDouble() == key) {
                o.setIndex(i, v)
                return
            }
        }
        if (o is JSObject) {
            val pk = Ops.toPropertyKey(key)
            if (!o.set(pk, v, o) && strict) throw readOnlyError(pk, o)
            return
        }
        if (o === Undefined || o === Null) {
            throw JSException.typeError("Cannot set properties of ${Ops.toDisplayString(o)} (setting '${if (key is JSSymbol) key.toString() else Ops.toDisplayString(key)}')")
        }
        putPrimitive(realm, o, Ops.toPropertyKey(key), v, strict)
    }

    @JvmStatic
    fun deleteProp(realm: Realm, o: Any?, key: Any, strict: Boolean): Boolean {
        val obj = o as? JSObject ?: Ops.toObject(realm, o)
        val ok = obj.delete(key)
        if (!ok && strict) throw JSException.typeError("Cannot delete property '${Ops.describeKey(key)}' of ${Ops.describe(o)}")
        return ok
    }

    // ------------------------------------------------------------------ super

    @JvmStatic
    fun superBase(home: Any?): Any? {
        if (home !is JSObject) return Undefined
        return home.getPrototypeOf() ?: Null
    }

    @JvmStatic
    fun getSuper(realm: Realm, thisV: Any?, key: Any, base: Any?): Any? {
        if (base === Undefined || base === Null) throw JSException.typeError("Cannot read properties of ${Ops.toDisplayString(base)} (reading '${Ops.describeKey(key)}')")
        val b = Ops.toObject(realm, base)
        return b.get(key, thisV)
    }

    /** GET_SUPER_PROP: [getSuper] of [site]'s key, through the site's cache where [base] is an object. */
    @JvmStatic
    fun getSuperProp(realm: Realm, thisV: Any?, base: Any?, site: PropSite): Any? =
        if (base is JSObject) PropCache.getSuper(base, site, thisV) else getSuper(realm, thisV, site.key, base)

    @JvmStatic
    fun putSuper(realm: Realm, thisV: Any?, key: Any, base: Any?, v: Any?, strict: Boolean) {
        if (base === Undefined || base === Null) throw JSException.typeError("Cannot set properties of ${Ops.toDisplayString(base)} (setting '${Ops.describeKey(key)}')")
        val b = Ops.toObject(realm, base)
        if (!b.set(key, v, thisV) && strict) throw JSException.typeError("Cannot assign to read only property '${Ops.describeKey(key)}' of object")
    }

    // ------------------------------------------------------------------ class instances

    /**
     * InitializeInstanceElements of [o] for class [ctor]: its private methods, what its decorators added, its fields. What
     * needs no code to run, up to the first that does, is added at once ([InstancePlan]).
     */
    @JvmStatic
    fun initializeInstanceElements(o: JSObject, ctor: JSClosure) {
        val pm = ctor.privateMethods
        val extra = ctor.extraInitializers
        val fields = ctor.fields
        if (pm == null && extra == null && fields == null) return
        var plan = ctor.instancePlan
        if (plan == null || plan.methods != (pm?.size ?: 0) || plan.fields != (fields?.size ?: 0)) {
            plan = instancePlan(pm, if (extra != null) null else fields, fields?.size ?: 0)
            ctor.instancePlan = plan
            val code = ctor.code
            code.instancePlan = if (code.instancePlan == null && extra == null && plan.planned == plan.fields) plan else CodeBlock.NO_PLAN
        }
        val at = plan.stepFrom(o)
        if (at != null) o.addAll(at.after, plan.values)
        else if (pm != null) for (e in pm) PrivateElements.addMethod(o, e)
        if (extra != null) for (init in extra) init.call(o, EMPTY_ARGS)
        if (fields != null) for (i in (if (at != null) plan.planned else 0) until fields.size) defineField(o, fields[i])
    }

    /** The [InstancePlan] of private methods [pm] and of the constant fields of distinct keys [fields] starts with, [total] in all. */
    private fun instancePlan(pm: List<PrivateElement>?, fields: List<FieldRecord>?, total: Int): InstancePlan {
        val keys = ArrayList<Any>()
        val values = ArrayList<Any?>()
        val attrs = ArrayList<Int>()
        if (pm != null) for (e in pm) {
            keys.add(e.key)
            values.add(e)
            attrs.add(PrivateElements.ELEMENT)
        }
        var n = 0
        if (fields != null) for (fr in fields) {
            val key = fr.key
            if (n == ObjectLiteralSite.MAX_KEYS || fr.decoratorInitializers != null || fr.extraInitializers != null) break
            if (fieldMode(fr) != FieldRecord.CONST || keys.contains(key)) break
            n++
            keys.add(key)
            values.add(fr.constant)
            attrs.add(if (key is PrivateName) PrivateElements.FIELD else Attr.ALL)
        }
        return InstancePlan(keys.toTypedArray(), attrs.toIntArray(), values.toTypedArray(), n, pm?.size ?: 0, total)
    }

    /**
     * [FieldRecord.mode] of [fr], looked at once: an initializer that is a literal (one push and a return) is not
     * called, and only one whose code reads its argument is given the key. A field without an initializer is undefined.
     */
    private fun fieldMode(fr: FieldRecord): Int {
        val m = fr.mode
        if (m != 0) return m
        val init = fr.initializer
        var mode = FieldRecord.CALL_KEY
        if (init !is JSObject) {
            fr.constant = Undefined
            mode = FieldRecord.CONST
        } else if (init is JSClosure && init.code.kind == FunctionKind.CLASS_FIELD_INIT) {
            val cb = init.code
            val code = cb.code
            val n = code.size
            val c: Any? = when {
                n == 2 && code[1] == Op.RETURN -> when (code[0]) {
                    Op.PUSH_UNDEF -> Undefined
                    Op.PUSH_NULL -> Null
                    Op.PUSH_TRUE -> true
                    Op.PUSH_FALSE -> false
                    else -> NotFound
                }
                n == 3 && code[2] == Op.RETURN && code[0] == Op.PUSH_INT -> Ops.num(code[1])
                n == 3 && code[2] == Op.RETURN && code[0] == Op.PUSH_CONST -> cb.constants[code[1]].let { if (it is String || it is Double) it else NotFound }
                else -> NotFound
            }
            if (c !== NotFound) {
                fr.constant = c
                mode = FieldRecord.CONST
            } else {
                mode = FieldRecord.CALL
                var pc = 0
                while (pc < n) {
                    if (code[pc] == Op.LOAD_ARG || code[pc] == Op.CREATE_ARGUMENTS || code[pc] == Op.CREATE_REST || code[pc] in Op.ARGS_LENGTH..Op.SPREAD_ARGS) { mode = FieldRecord.CALL_KEY; break }
                    pc += Op.length(code, pc)
                }
                if (cb.flags and CodeBlock.HAS_EVAL != 0) mode = FieldRecord.CALL_KEY
            }
        }
        fr.mode = mode
        return mode
    }

    @JvmStatic
    fun defineField(o: JSObject, fr: FieldRecord) {
        val key = fr.key
        var v = when (fieldMode(fr)) {
            FieldRecord.CONST -> fr.constant
            FieldRecord.CALL -> (fr.initializer as JSObject).call(o, EMPTY_ARGS)
            else -> (fr.initializer as JSObject).call(o, arrayOf(if (key is PrivateName) key.description else PK.toValue(key)))
        }
        fr.decoratorInitializers?.let { inits -> for (i in inits) v = i.call(o, arrayOf(v)) }
        defineFieldValue(o, fr, key, v)
        fr.extraInitializers?.let { inits -> for (i in inits) i.call(o, EMPTY_ARGS) }
    }

    /**
     * CreateDataPropertyOrThrow of a field (of a private one, PrivateFieldAdd): where the object has the shape the field's last definition started from
     * ([FieldRecord.step]), the property is added through that transition (no lookup of the key, none of the
     * transition); else as any definition, the transition noted where it added the key to a shared shape.
     */
    private fun defineFieldValue(o: JSObject, fr: FieldRecord, key: Any, v: Any?) {
        if (o.special and JSObject.SPECIAL_ALL == 0 && o.extensible) {
            val pm = o.props
            val cur = if (pm != null) pm.shape else Shape.emptyShapeOf(o)
            if (cur != null && cur.shared) {
                val step = fr.step
                if (step != null && step.before === cur) {
                    o.ensureProps().addTransition(step.after, v)
                    return
                }
                if (pm == null || pm.find(key) < 0) {
                    val m = o.ensureProps()
                    m.add(key, v, if (key is PrivateName) PrivateElements.FIELD else Attr.ALL)
                    val next = m.shape!!
                    if (next.shared) fr.step = FieldStep(cur, next)
                    return
                }
            }
        }
        if (key is PrivateName) PrivateElements.addField(o, key, v)
        else o.createDataPropertyOrThrow(key, v)
    }

    @JvmStatic
    fun superCall(func: Any?, args: Array<Any?>, newTarget: Any?): Any? {
        // a class or a function of the language: constructed directly
        if (func is JSClosure && func.special and JSObject.CONSTRUCTOR != 0 && newTarget is JSObject) return Interpreter.constructClosure(func, args, newTarget)
        if (!Ops.isConstructor(func)) throw JSException.typeError("Super constructor ${Ops.describe(func)} is not a constructor")
        return func.cast<JSObject>().construct(args, newTarget.cast<JSObject>())
    }

    // ------------------------------------------------------------------ functions & classes

    /** MAKE_CLOSURE: a closure over [f]'s environment (arrows also capture [f]'s `this`). */
    @JvmStatic
    fun makeClosureIn(f: Frame, code: CodeBlock): JSClosure {
        val c = makeClosure(f.realm, code, f.env, null)
        if (code.flags and CodeBlock.ARROW != 0) c.lexicalThis = f.thisValue
        return c
    }

    @JvmStatic
    fun makeClosure(realm: Realm, code: CodeBlock, env: Env?, home: JSObject?): JSClosure {
        val proto = when {
            !code.isGenerator && !code.isAsync -> realm.functionPrototype
            code.isGenerator && code.isAsync -> realm.asyncGeneratorFunctionPrototype
            code.isGenerator -> realm.generatorFunctionPrototype
            else -> realm.asyncFunctionPrototype
        }
        val fn = JSClosure(realm, code, env, proto)
        fn.homeObject = home
        var site = code.closureSite as ClosureSite?
        if (site == null || site.roots !== proto.childShapes) site = closureSite(realm, fn, code)
        if (site != null) {
            fn.shape = site.shape
            fn.s0 = site.length
            fn.s1 = site.name
            when (site.prototype) {
                2 -> fn.s2 = PropertyMap.LAZY
                PropertyMap.INLINE -> {
                    fn.s2 = Undefined
                    fn.s3 = Undefined
                    fn.more = PropertyMap.LAZY_MORE
                }
                else -> return fn
            }
            fn.special = fn.special or JSObject.CELLS
            return fn
        }
        fn.defineOwn("length", code.length.toDouble(), Attr.CONFIGURABLE)
        closureName(code)?.let { fn.defineOwn("name", it, Attr.CONFIGURABLE) }
        if (isSloppy(code)) {
            fn.defineOwn("arguments", Undefined, Attr.NONE)
            fn.defineOwn("caller", Undefined, Attr.NONE)
        }
        if (hasPrototype(code)) fn.defineOwn("prototype", closurePrototype(fn), Attr.WRITABLE)
        return fn
    }

    /** The `name` a closure of [code] starts with; null: none. */
    private fun closureName(code: CodeBlock): String? = when (code.kind) {
        FunctionKind.CLASS_FIELD_INIT, FunctionKind.STATIC_BLOCK -> null
        FunctionKind.GETTER -> "get " + code.name
        FunctionKind.SETTER -> "set " + code.name
        else -> code.name
    }

    /**
     * Whether closures of [code] have own `arguments` and `caller`, as a sloppy function has in other engines, so that
     * reading them does not hit the %ThrowTypeError% accessors. Always undefined: callers and their arguments are never
     * exposed.
     */
    private fun isSloppy(code: CodeBlock) =
        code.kind == FunctionKind.NORMAL && !code.isGenerator && !code.isAsync && code.flags and (CodeBlock.STRICT or CodeBlock.ARROW) == 0

    /** Whether closures of [code] start with a `prototype` (a class's is defined with the class). */
    private fun hasPrototype(code: CodeBlock) =
        code.isGenerator || code.flags and CodeBlock.CONSTRUCTOR != 0 && code.flags and CodeBlock.CLASS_CTOR == 0

    /** The object a new closure's `prototype` is: a generator's to be the prototype of its generators, a constructor's to be its instances'. */
    fun closurePrototype(fn: JSClosure): JSObject {
        val realm = fn.realm
        if (fn.code.isGenerator) return JSObject(if (fn.code.isAsync) realm.asyncGeneratorPrototype else realm.generatorPrototype)
        val p = JSObject(realm.objectPrototype)
        val root = Shape.emptyShapeOf(p)
        var ps = realm.prototypeShape
        if (ps == null || !ps.isUnder(root)) {
            ps = root?.append("constructor", Attr.WC)
            realm.prototypeShape = ps
        }
        if (ps != null) {
            p.s0 = fn
            p.shape = ps
        } else p.defineOwn("constructor", fn, Attr.WC)
        return p
    }

    private val CLOSURE_KEYS = arrayOf<Any>("length", "name", "arguments", "caller", "prototype")
    private val CLOSURE_ATTRS = intArrayOf(Attr.CONFIGURABLE, Attr.CONFIGURABLE, Attr.NONE, Attr.NONE, Attr.WRITABLE)

    /**
     * What the closures of [code] start with ([makeClosure]'s: `length`, `name`, a sloppy function's `arguments` and
     * `caller`, a constructor's or generator's `prototype`), of a shape the realm keeps per kind; [fn] is one, still
     * without properties. Null where there is no shared shape (the caller defines them).
     */
    private fun closureSite(realm: Realm, fn: JSClosure, code: CodeBlock): ClosureSite? {
        val name = closureName(code)
        val sloppy = isSloppy(code)
        val withProto = hasPrototype(code)
        val pi = (if (code.isGenerator) 1 else 0) or (if (code.isAsync) 2 else 0)
        val variant = (if (name != null) 1 else 0) or (if (sloppy) 2 else 0) or (if (withProto) 4 else 0)
        val root = Shape.emptyShapeOf(fn) ?: return null
        val idx = pi * 8 + variant
        var s = realm.closureShapes[idx]
        if (s == null || !s.isUnder(root)) {
            val on = booleanArrayOf(true, name != null, sloppy, sloppy, withProto)
            val at = (0 until 5).filter { on[it] }
            s = root.appendAll(Array(at.size) { CLOSURE_KEYS[at[it]] }, IntArray(at.size) { CLOSURE_ATTRS[at[it]] }) ?: return null
            realm.closureShapes[idx] = s
        }
        val lazy = if (withProto) s.size - 1 else 0
        // (a prototype after two names or after four: put as makeClosure puts it)
        if (withProto && lazy != 2 && lazy != PropertyMap.INLINE || sloppy && !withProto || name == null && s.size > 1) return null
        return ClosureSite(fn.proto!!.childShapes, s, Ops.num(code.length), name, lazy).also { code.closureSite = it }
    }

    @JvmStatic
    fun setFunctionName(fn: JSObject, key: Any, prefix: String?) {
        if (fn !is JSFunction) return
        // class constructors with a static "name" member keep it
        val pm = fn.props
        if (pm != null) {
            val i = pm.find("name")
            if (i >= 0 && fn is JSClosure && fn.code.isClassConstructor) return
        }
        fn.setFunctionName(key, prefix)
    }

    @JvmStatic
    fun defineMethod(obj: JSObject, key: Any, fn: JSFunction, op: Int, enumerable: Boolean) {
        val e = if (enumerable) Attr.ENUMERABLE else 0
        when (op) {
            Op.DEFINE_GETTER -> {
                fn.setFunctionName(key, "get")
                val d = PropertyDescriptor().getter(fn).enumerable(enumerable).configurable(true)
                obj.definePropertyOrThrow(key, d)
            }
            Op.DEFINE_SETTER -> {
                fn.setFunctionName(key, "set")
                val d = PropertyDescriptor().setter(fn).enumerable(enumerable).configurable(true)
                obj.definePropertyOrThrow(key, d)
            }
            else -> {
                fn.setFunctionName(key, null)
                obj.definePropertyOrThrow(key, PropertyDescriptor.data(fn, Attr.WRITABLE or Attr.CONFIGURABLE or e))
            }
        }
    }

    /** ClassDefinitionEvaluation part: creates prototype and constructor. Returns [proto, ctor]. */
    @JvmStatic
    fun makeClass(realm: Realm, ctorCode: CodeBlock, env: Env?, heritage: Any?, name: Any?): Array<Any?> {
        val protoParent: JSObject?
        val ctorParent: JSObject
        if (heritage === NotFound) {
            protoParent = realm.objectPrototype
            ctorParent = realm.functionPrototype
        } else if (heritage === Null) {
            protoParent = null
            ctorParent = realm.functionPrototype
        } else {
            if (!Ops.isConstructor(heritage)) throw JSException.typeError("Class extends value ${Ops.describe(heritage)} is not a constructor or null")
            val h = heritage.cast<JSObject>()
            if (h is JSClosure && h.code.isGenerator) throw JSException.typeError("Class extends value is a generator")
            val pp = h.get("prototype", h)
            protoParent = when (pp) {
                is JSObject -> pp
                Null -> null
                else -> throw JSException.typeError("Class extends value does not have valid prototype property ${Ops.toDisplayString(pp)}")
            }
            ctorParent = h
        }
        val proto = JSObject(protoParent)
        val ctor = JSClosure(realm, ctorCode, env, ctorParent)
        ctor.homeObject = proto
        ctor.defineOwn("length", ctorCode.length.toDouble(), Attr.CONFIGURABLE)
        val nm = if (name != null) PK.functionName(name) else ctorCode.name
        ctor.defineOwn("name", nm, Attr.CONFIGURABLE)
        ctor.defineOwn("prototype", proto, Attr.NONE)
        proto.defineOwn("constructor", ctor, Attr.WC)
        return arrayOf(proto, ctor)
    }

    // ------------------------------------------------------------------ objects

    /**
     * CopyDataProperties: [src]'s enumerable own properties defined on [target], but for the keys [excluded] (an object
     * rest pattern's: property keys).
     */
    @JvmStatic
    fun copyDataProperties(target: JSObject, src: Any?, excluded: Array<Any?>?) {
        if (src === Undefined || src === Null) return
        val ex = if (excluded != null && excluded.size > 8) Excluded(null, HashSet<Any?>(excluded.asList())) else if (excluded != null) Excluded(excluded, null) else null
        if (src is JSObject && copyPlain(target, src, excluded, ex)) return
        val from = Ops.toObject(src)
        val keys = from.ownPropertyKeys()
        val agent = if (keys.size >= 64) Agent.current.get() else null
        for (k in keys) {
            agent?.tick()
            if (ex != null && ex.has(k)) continue
            val d = from.getOwnProperty(k)
            if (d != null && d.enumerable) {
                target.createDataPropertyOrThrow(k, from.get(k, from))
            }
        }
    }

    /** The keys a rest pattern leaves out: the few as they are, many in a set. */
    private class Excluded(private val few: Array<Any?>?, private val many: HashSet<Any?>?) {
        fun has(k: Any): Boolean {
            if (many != null) return many.contains(k)
            for (x in few!!) if (x === k || x == k) return true
            return false
        }
    }

    /**
     * CopyDataProperties from an ordinary object whose own keys are all enumerable string-keyed data properties
     * (EnumCache: nothing runs code, so the values are read from their slots, with no list of keys and no descriptors):
     * into a new object of the same prototype and class as a copy of its map, otherwise defined one by one. False where
     * the general steps are needed. `{...o}` took 160-200 ns for three properties.
     */
    private fun copyPlain(target: JSObject, from: JSObject, excluded: Array<Any?>?, ex: Excluded?): Boolean {
        val e = EnumCache.of(from) ?: return false
        if (!e.complete || e.hasAccessor || target.special and JSObject.SPECIAL_ALL != 0) return false
        val keys = e.keys
        val n = keys.size
        if (n == 0) return true
        if (n >= 64) Agent.current.get()?.work(n.toLong() * 64)
        val p = from.props!!
        if (excluded == null && e.plain && target.props == null && target.extensible && target.proto === from.proto &&
            target.javaClass === from.javaClass) {
            if (target.startAs(p)) return true
        }
        val slots = e.slots
        for (i in 0 until n) {
            val k = keys[i]!!
            if (ex != null && ex.has(k)) continue
            target.createDataPropertyOrThrow(k, p.at(slots[i]))
        }
        return true
    }

    @JvmStatic
    fun arraySpread(realm: Realm, arr: JSArray, v: Any?) {
        if (Iteration.appendArray(realm, v, arr)) return
        if (v is JSArray && v.special and JSObject.SPECIAL_ALL == JSObject.EXOTIC_OWN && !v.sparse && Iteration.isPristineArrayIteration(realm, v)) {
            // charged up front for the instruction budget as before; holes read through the prototype chain, element by
            // element, so the clock is also read as the copy goes
            val n = v.intLength()
            val agent = realm.agent
            agent.work(n.toLong())
            for (i in 0 until n) {
                agent.workStep(i)
                arr.pushInit(v.get(i, v))
            }
            return
        }
        val rec = Iteration.getIterator(realm, v, false)
        if (Iteration.appendRest(rec, arr)) return
        while (true) {
            val x = Iteration.stepValue(rec)
            if (x === NotFound) break
            arr.pushInit(x)
        }
    }

    @JvmStatic
    fun arrayToArgs(arr: JSArray): Array<Any?> {
        val n = arr.length.toInt()
        if (n == 0) return EMPTY_ARGS
        if (!arr.sparse && n <= arr.denseLen && !arr.holesIn(0, n)) return arr.boxes(0, n)
        val out = arrayOfNulls<Any?>(n)
        for (i in 0 until n) out[i] = arr.get(i, arr)
        return out
    }

    // ------------------------------------------------------------------ arguments objects

    /**
     * The properties of arguments object [o] of up to 5 arguments, made at once in a shape the realm keeps per
     * count (`length`, the indices, @@iterator, `callee`: [callee], or the accessors that throw where it is null), as
     * [makeClosureProps] does a closure's: defined one by one they took 250 ns. False where it does not apply.
     */
    private fun argumentsProps(realm: Realm, o: JSArgumentsObject, args: Array<Any?>, callee: JSObject?): Boolean {
        val n = args.size
        if (n > 5) return false
        val root = Shape.emptyShapeOf(o) ?: return false
        val idx = (if (callee == null) 0 else 6) + n
        var s = realm.argumentsShapes[idx]
        if (s == null || !s.isUnder(root)) {
            val keys = arrayOfNulls<Any>(n + 3)
            val attrs = IntArray(n + 3)
            keys[0] = "length"; attrs[0] = Attr.WC
            for (i in 0 until n) { keys[i + 1] = i; attrs[i + 1] = Attr.ALL }
            keys[n + 1] = JSSymbol.iterator; attrs[n + 1] = Attr.WC
            keys[n + 2] = "callee"; attrs[n + 2] = if (callee == null) Attr.NONE or Attr.ACCESSOR else Attr.WC
            @Suppress("UNCHECKED_CAST")
            s = root.appendAll(keys as Array<Any>, attrs) ?: return false
            realm.argumentsShapes[idx] = s
        }
        val last = callee ?: Accessor(realm.throwTypeError, realm.throwTypeError)
        o.startUnset(s)
        o.s0 = Ops.num(n)
        for (i in 0 until n) o.put(i + 1, args[i])
        o.put(n + 1, realm.arrayProtoValues)
        o.put(n + 2, last)
        return true
    }

    @JvmStatic
    fun createUnmappedArguments(realm: Realm, args: Array<Any?>): JSObject {
        if (args.size >= 4096) realm.agent.reserveAllocation(args.size * 64L)
        val o = JSArgumentsObject(realm.objectPrototype)
        if (argumentsProps(realm, o, args, null)) return o
        o.defineOwn("length", args.size.toDouble(), Attr.WC)
        for (i in args.indices) o.defineOwn(i, args[i], Attr.ALL)
        o.defineOwn(JSSymbol.iterator, realm.arrayProtoValues, Attr.WC)
        o.defineAccessor("callee", realm.throwTypeError, realm.throwTypeError, Attr.NONE)
        return o
    }

    @JvmStatic
    fun createMappedArguments(fn: JSClosure, args: Array<Any?>, env: DeclEnv?, slots: IntArray): JSObject {
        val realm = fn.realm
        if (env == null || slots.isEmpty()) {
            // no parameters: nothing to map, but callee is the function
            if (args.size >= 4096) realm.agent.reserveAllocation(args.size * 64L)
            val o = JSArgumentsObject(realm.objectPrototype)
            if (argumentsProps(realm, o, args, fn)) return o
            o.defineOwn("length", args.size.toDouble(), Attr.WC)
            for (i in args.indices) o.defineOwn(i, args[i], Attr.ALL)
            o.defineOwn(JSSymbol.iterator, realm.arrayProtoValues, Attr.WC)
            o.defineOwn("callee", fn, Attr.WC)
            return o
        }
        if (args.size >= 4096) realm.agent.reserveAllocation(args.size * 64L)
        val o = JSMappedArguments(realm.objectPrototype, env)
        o.defineOwn("length", args.size.toDouble(), Attr.WC)
        for (i in args.indices) o.defineOwn(i, args[i], Attr.ALL)
        // map parameters (later duplicates win)
        val mappedNames = HashSet<String>()
        for (i in slots.indices.reversed()) {
            val slot = slots[i]
            val name = env.info.names[slot]
            if (mappedNames.add(name) && i < args.size) o.map(i, slot)
        }
        o.defineOwn(JSSymbol.iterator, realm.arrayProtoValues, Attr.WC)
        o.defineOwn("callee", fn, Attr.WC)
        return o
    }

    // `arguments` of which no object is made (FnInfo.plainArguments), unless something asks for more than there is without:
    // a property that is no argument, an `apply` or an iteration that is not the engine's own. One then, and the same one
    // from there on, as what has it may have changed it.

    /** The arguments object of [f]; [form] 1: with the function as its `callee`. */
    @JvmStatic
    fun argumentsObject(f: Frame, form: Int): JSObject {
        val e = f.ext ?: Frame.FrameExt().also { f.ext = it }
        return e.argumentsObject ?: (if (form == 1) createMappedArguments(f.fn!!, f.args, null, IntArray(0)) else createUnmappedArguments(f.realm, f.args))
            .also { e.argumentsObject = it }
    }

    @JvmStatic
    fun argumentsLength(f: Frame): Any? {
        val o = f.ext?.argumentsObject ?: return Ops.num(f.args.size)
        return o.get("length", o)
    }

    @JvmStatic
    fun argumentsElem(f: Frame, key: Any?, form: Int): Any? {
        if (key is Double && f.ext?.argumentsObject == null) {
            val i = key.toInt()
            if (i.toDouble() == key && i >= 0) {
                val a = f.args
                if (i < a.size) return a[i]
                if (!f.realm.objectPrototype.hasProperty(i)) return Undefined
            }
        }
        val o = argumentsObject(f, form)
        return o.get(Ops.toPropertyKey(key), o)
    }

    /** f.apply(thisArg, arguments), [fnv] being `f.apply` and [target] f. */
    @JvmStatic
    fun applyArguments(f: Frame, fnv: Any?, target: Any?, thisArg: Any?, form: Int, code: CodeBlock, pc: Int): Any? {
        if (fnv is NativeFunction && fnv.intrinsic == MathIntrinsic.FN_APPLY && fnv.realm === f.realm && f.ext?.argumentsObject == null &&
            target is JSObject && target.isCallable) {
            f.realm.agent.tick()
            return target.call(thisArg, if (f.args.isEmpty()) EMPTY_ARGS else f.args.copyOf())
        }
        if (fnv !is JSObject || !fnv.isCallable) throw notCallable(fnv, code, pc)
        return fnv.call(target, arrayOf(thisArg, argumentsObject(f, form)))
    }

    @JvmStatic
    fun spreadArguments(f: Frame, arr: JSArray, form: Int) {
        if (f.ext?.argumentsObject == null && Iteration.plainIteration(f.realm)) for (v in f.args) arr.pushInit(v)
        else arraySpread(f.realm, arr, argumentsObject(f, form))
    }

    // ------------------------------------------------------------------ errors

    /**
     * How an error message names the callee of the call or `new` instruction at [pc]: its source text with the
     * arguments of inner calls shown as `(...)`, as V8 does (`o.f(...).g is not a function`), else a description of
     * the value [v].
     */
    @JvmStatic
    fun calleeText(cb: CodeBlock, pc: Int, v: Any?): String {
        val src = cb.source
        val sites = cb.callSites
        var lo = 0
        var hi = sites.size / 3 - 1
        while (src != null && lo <= hi) {
            val mid = (lo + hi) ushr 1
            val at = sites[3 * mid]
            if (at < pc) lo = mid + 1
            else if (at > pc) hi = mid - 1
            else {
                val start = sites[3 * mid + 1]
                val end = sites[3 * mid + 2]
                if (start in 0..<end && end <= src.text.length) {
                    val t = compactCallee(src.text, start, end)
                    if (t.isNotEmpty() && t.length <= 120) return t
                }
                return Ops.describe(v)
            }
        }
        // a call without a recorded callee: the text from its position up to the first '(' (best effort)
        val pos = cb.positionAt(pc)
        if (src != null && pos >= 0 && pos < src.text.length) {
            // take the callee expression text up to the '(' (best effort)
            val text = src.text
            var end = pos
            var depth = 0
            while (end < text.length) {
                val c = text[end]
                if (c == '(' && depth == 0) break
                if (c == '[' || c == '{') depth++
                if (c == ']' || c == '}') depth--
                if (c == '\n' || c == ';') break
                end++
            }
            val t = text.substring(pos, end).trim()
            if (t.isNotEmpty() && t.length < 80 && !t.startsWith("new ")) return t
            if (t.startsWith("new ")) return t.substring(4).trim()
        }
        return Ops.describe(v)
    }

    /**
     * The callee source [text] from [start] to [end] on one line, with the argument lists of calls in it shortened to
     * `(...)`: `a.b(x, y).c` becomes `a.b(...).c`. String and template literals are kept as they are.
     */
    private fun compactCallee(text: String, start: Int, end: Int): String {
        val sb = StringBuilder()
        var i = start
        fun copyLiteral() {
            // a quoted literal from text[i], copied up to its closing quote
            val q = text[i]
            sb.append(q)
            i++
            while (i < end) {
                val c = text[i]
                sb.append(c)
                i++
                if (c == '\\' && i < end) {
                    sb.append(text[i])
                    i++
                } else if (c == q) return
            }
        }
        while (i < end) {
            val c = text[i]
            when {
                c == '"' || c == '\'' || c == '`' -> copyLiteral()
                c.isWhitespace() -> {
                    // runs of white space become one space, none around '.'
                    while (i < end && text[i].isWhitespace()) i++
                    val prev = sb.lastOrNull()
                    if (prev != null && prev != '.' && i < end && text[i] != '.' && text[i] != '?') sb.append(' ')
                }
                c == '(' && sb.isNotEmpty() && (sb.last().isLetterOrDigit() || sb.last() in "_$)]`") -> {
                    // the arguments of a call: skip to the matching ')'
                    var depth = 0
                    while (i < end) {
                        val d = text[i]
                        if (d == '"' || d == '\'' || d == '`') {
                            val mark = sb.length
                            copyLiteral()
                            sb.setLength(mark)
                            continue
                        }
                        i++
                        if (d == '(') depth++ else if (d == ')' && --depth == 0) break
                    }
                    sb.append("(...)")
                }
                else -> {
                    sb.append(c)
                    i++
                }
            }
        }
        return sb.toString().trim()
    }

    @JvmStatic
    fun notCallable(v: Any?, cb: CodeBlock, pc: Int): JSException = JSException.typeError("${calleeText(cb, pc, v)} is not a function")

    /**
     * What a StackOverflowError becomes: the end of the evaluation, as the limits' exceptions are, not a RangeError a
     * script could catch. The thread's stack ran out somewhere in native code, maybe halfway through updating the
     * engine's state, and on ART building the error alone takes up to a second; a script catching it and recursing
     * again ran on in that state, a second each time. (Running out of maxCallDepth, which JS frames count, is still
     * a RangeError: nothing native was cut short.)
     */
    @JvmStatic
    fun stackOverflow(): ResourceLimitException = ResourceLimitException("Maximum call stack size exceeded")

    /** Converts a caught Throwable into the JS value seen by catch clauses. */
    @JvmStatic
    fun catchValue(t: Throwable, realm: Realm, f: Frame?, pc: Int): Any? {
        when (t) {
            is JSException -> {
                if (f != null) attachStack(t, f, pc)
                return t.value
            }
            is TerminationException -> throw t
            is StackOverflowError -> {
                // (thrown in this call's own native code, with no call under it to note it)
                realm.agent.stackRanOut()
                throw stackOverflow()
            }
            is OutOfMemoryError -> throw ResourceLimitException("Out of memory")
            is dev.mooner.neonjs.parser.JSSyntaxError -> return Evaluator.syntaxErrorObject(realm, t)
            is HostException -> return realm.agent.hostExceptionToJS(t, realm)
            is InterruptedException -> throw InterruptedExecutionException("interrupted")
            else -> {
                if (realm.agent.config.propagateInternalErrors) throw t
                // a bug of the engine: the end of the evaluation, not an error the script catches and goes on after
                // (its message showed the engine's class names to the script, too)
                throw EngineFaultException(t)
            }
        }
    }

    /**
     * The value of the throw completion [t] is to native code that goes on after it as the specifications say (a promise
     * rejected, an iterator closed): the script's exceptions and the host's alike. What no script catches (a limit, a
     * fault of the engine) is thrown on.
     */
    @JvmStatic
    fun thrownValue(t: Throwable, realm: Realm): Any? = if (t is JSException) t.value else catchValue(t, realm, null, 0)

    /**
     * Gives an error thrown in frame [f] at [pc] its stack trace: errors without one get it now; errors the engine
     * raised in the current step of [f] (see JSErrorObject.capturedAt) get it again with the exact pc. An error that
     * was created earlier, caught by native code and rethrown later (a rejected promise awaited) keeps its stack.
     */
    @JvmStatic
    fun attachStack(t: JSException, f: Frame, pc: Int) {
        val v = t.value as? JSErrorObject
        if (v == null) {
            // a value that is no error object (`throw "x"`): where it was thrown, the first frame it leaves
            if (t.location == null) t.location = locationAt(f, pc)
            return
        }
        val sameStep = v.capturedAt?.get() === f && v.capturedPc == f.pc && v.capturedActivation == f.activation
        if (!v.hasStack || sameStep) {
            f.pc = pc
            f.realm.agent.captureStack(v)
        }
        v.capturedAt = null
    }

    /**
     * Where compiled code left the position of a body built in place, or of its own frame, when it called what replaces it:
     * after its TAIL_CALL, at an instruction that calls nothing. A trace of the stack has no such frame, as there is none in
     * the interpreter ([replaced]).
     */
    private fun afterTailCall(code: CodeBlock, pc: Int): Boolean {
        val c = code.code
        return pc >= 2 && pc < c.size && (c[pc] == Op.RETURN || c[pc] == Op.JUMP) && c[pc - 2] == Op.TAIL_CALL
    }

    /** The TAIL_CALL's own position where [pc] is after it ([afterTailCall]), of a callee that does not replace the caller. */
    @JvmStatic fun calledAt(code: CodeBlock, pc: Int): Int = if (afterTailCall(code, pc)) pc - 2 else pc

    /** Whether the call of [code] at [pc] was replaced by its call of [callee]. */
    fun replaced(code: CodeBlock, pc: Int, callee: CodeBlock?): Boolean =
        callee != null && afterTailCall(code, pc) && callee.flags and (CodeBlock.CLASS_CTOR or CodeBlock.GENERATOR or CodeBlock.ASYNC or CodeBlock.HOSTED) == 0

    /** The position of [f] at [pc] (of the body inlined there, if any) in its source, or null without one. */
    @JvmStatic
    fun locationAt(f: Frame, pc: Int): SourceLocation? {
        val code = f.body
        val src = code.source ?: return null
        val pos = code.positionAt(if (f.inlined != 0) f.inlinePc else pc)
        if (pos < 0) return null
        val (l, c) = src.lineCol(pos)
        return SourceLocation(src.name, l, c)
    }

    // ------------------------------------------------------------------ misc

    @JvmStatic
    fun templateObject(realm: Realm, site: TemplateSite): JSArray {
        val cached = realm.templateMap[site]
        if (cached != null) return cached
        val n = site.raw.size
        val rawArr = JSArray(realm.arrayPrototype)
        val arr = JSArray(realm.arrayPrototype)
        for (i in 0 until n) {
            arr.pushInit(site.cooked[i] ?: Undefined)
            rawArr.pushInit(site.raw[i])
        }
        Builtins.freeze(rawArr)
        arr.defineOwn("raw", rawArr, Attr.NONE)
        Builtins.freeze(arr)
        realm.templateMap[site] = arr
        return arr
    }

    @JvmStatic
    fun newRegExp(realm: Realm, site: RegExpSite): JSObject = realm.agent.regexpFactory(realm, site)

    @JvmStatic
    fun importMeta(f: Frame): JSObject = realm(f).agent.moduleLoader.importMeta(f)

    private fun realm(f: Frame) = f.realm

    @JvmStatic
    fun dynamicImport(f: Frame, spec: Any?, opts: Any?): Any? = f.realm.agent.moduleLoader.dynamicImport(f, spec, opts)

    @JvmStatic
    fun promiseResolveForAwait(realm: Realm, v: Any?): Any? = Promises.awaited(realm, v)

    @JvmStatic
    fun promiseResolveOrNull(realm: Realm, v: Any?): Any? = try {
        Promises.awaited(realm, v)
    } catch (t: Throwable) {
        Promises.rejected(realm, thrownValue(t, realm))
    }

    @JvmStatic
    fun directEval(f: Frame, args: Array<Any?>, strictCaller: Boolean): Any? = Evaluator.directEval(f, args, strictCaller)

    @JvmStatic
    fun declareGlobals(realm: Realm, info: DeclInfo, fns: Array<Any?>) = Evaluator.globalDeclarationInstantiation(realm, info, fns)

    @JvmStatic
    fun declareEval(f: Frame, info: DeclInfo, fns: Array<Any?>) = Evaluator.evalDeclarationInstantiation(f, info, fns)
}

/** Unmapped arguments exotic (ordinary object with `[[ParameterMap]]` undefined, tagged for toString). */
open class JSArgumentsObject(proto: JSObject?) : JSObject(proto) {
    override val className: String get() = "Arguments"
}

/** Mapped arguments exotic object: indices alias parameter bindings in [env]. */
class JSMappedArguments(proto: JSObject?, @JvmField val env: DeclEnv) : JSArgumentsObject(proto) {
    private var mapped: HashMap<Int, Int>? = null

    init {
        special = special or EXOTIC_OWN or SPECIAL_GET or SPECIAL_SET
    }

    fun map(index: Int, slot: Int) {
        var m = mapped
        if (m == null) {
            m = HashMap()
            mapped = m
        }
        m[index] = slot
    }

    private fun slotOf(key: Any): Int {
        val m = mapped ?: return -1
        if (key !is Int) return -1
        return m[key] ?: -1
    }

    override fun getOwnProperty(key: Any): PropertyDescriptor? {
        val d = ordinaryGetOwnProperty(key) ?: return null
        val s = slotOf(key)
        if (s >= 0) d.value = env.at(s)
        return d
    }

    override fun getOwnValue(key: Any, receiver: Any?): Any? {
        val s = slotOf(key)
        if (s >= 0) return env.at(s)
        return super.getOwnValue(key, receiver)
    }

    override fun get(key: Any, receiver: Any?): Any? {
        val s = slotOf(key)
        if (s >= 0) return env.at(s)
        return super.get(key, receiver)
    }

    override fun set(key: Any, value: Any?, receiver: Any?): Boolean {
        val s = slotOf(key)
        if (s >= 0 && receiver === this) {
            // OrdinarySet on own data property, then map
            val ok = ordinarySet(key, value, receiver)
            if (ok) env.vars[s] = value
            return ok
        }
        return ordinarySet(key, value, receiver)
    }

    override fun defineOwnProperty(key: Any, desc: PropertyDescriptor): Boolean {
        val s = slotOf(key)
        var newDesc = desc
        if (s >= 0 && desc.isData && !desc.hasValue && desc.hasWritable && !desc.writable) {
            newDesc = PropertyDescriptor()
            newDesc.present = desc.present
            newDesc.writable = desc.writable; newDesc.enumerable = desc.enumerable; newDesc.configurable = desc.configurable
            newDesc.value(env.at(s))
        }
        if (!ordinaryDefineOwnProperty(key, newDesc)) return false
        if (s >= 0) {
            if (desc.isAccessor) mapped!!.remove(key as Int)
            else {
                if (desc.hasValue) env.vars[s] = desc.value
                if (desc.hasWritable && !desc.writable) mapped!!.remove(key as Int)
            }
        }
        return true
    }

    override fun delete(key: Any): Boolean {
        val ok = super.delete(key)
        if (ok && slotOf(key) >= 0) mapped!!.remove(key as Int)
        return ok
    }
}

/** Thrown by host (interop) code; converted to a JS error when caught by JS. */
class HostException(val hostCause: Throwable) : RuntimeException(hostCause.toString(), hostCause)

/**
 * An [Error] (not a [VirtualMachineError]) thrown by a host function, such as a failed assertion in a callback. It is
 * the host's, not a fault of the engine: it ends the evaluation, and the context's guard rethrows [error] itself.
 */
class HostError(val error: Error) : TerminationException(error.toString(), error)
