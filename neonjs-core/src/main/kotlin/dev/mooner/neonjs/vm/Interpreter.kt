package dev.mooner.neonjs.vm

import dev.mooner.neonjs.compiler.CallFeedback
import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.compiler.Op
import dev.mooner.neonjs.compiler.ScopeInfo
import dev.mooner.neonjs.compiler.ValueProfile
import dev.mooner.neonjs.runtime.*

/** Return value of a derived constructor frame: the returned value and the final `this` binding. */
class DerivedResult(@JvmField val value: Any?, @JvmField val thisValue: Any?)

/**
 * What a derived constructor returns for the value [v] of its `return` and its `this` [thisV] (DERIVED_RETURN): the
 * object the construction results in (the value where it is an object, else `this` where the value is undefined and
 * super() was called), with nothing allocated; a [DerivedResult] where it throws (Interpreter.constructClosure).
 */
fun derivedReturn(v: Any?, thisV: Any?): Any? =
    if (v is JSObject) v else if (v === Undefined && thisV is JSObject) thisV else DerivedResult(v, thisV)

/** Bytecode interpreter. */
object Interpreter {
    /** Returned by [run] when the frame suspended (yield / await). */
    @JvmField val SUSPENDED = Any()

    /**
     * Returned by [run] / compiled code for a proper tail call: the frame is finished and its caller must call
     * [Agent.tailFn] with [Agent.tailThis] / [Agent.tailArgs] instead (see [callClosure]).
     */
    @JvmField val TAIL = Any()

    /** TAIL_CALL: requests a tail call when the callee is a plain closure, otherwise calls it directly. */
    @JvmStatic
    fun tailCall(f: Frame, fnv: Any?, thisV: Any?, args: Array<Any?>): Any? {
        if (fnv is JSClosure && fnv.code.flags and (CodeBlock.CLASS_CTOR or CodeBlock.GENERATOR or CodeBlock.ASYNC) == 0) {
            val agent = f.realm.agent
            agent.tailFn = fnv
            agent.tailThis = thisV
            agent.tailArgs = args
            return TAIL
        }
        // other callees run in the calling function's realm context (e.g. the TypeError of a revoked proxy)
        if (fnv is JSObject && fnv.special and JSObject.CALLABLE != 0) return fnv.call(thisV, args)
        throw Rt.notCallable(fnv, f.code, f.pc)
    }

    // ------------------------------------------------------------------ calls

    @JvmStatic
    fun callClosure(fn: JSClosure, thisArg: Any?, args: Array<Any?>): Any? {
        // the optimizing tier's code: called as its own calls do, from the frame running (a builtin's caller, say). (Here,
        // not in invokeClosure: the helpers of compiled code's calls, which it is copied into, are slower on ART for every
        // line.)
        val c = fn.code.compiled
        if (c is dev.mooner.neonjs.jit.opt.T2Code && c.direct) {
            val realm = fn.realm
            val top = realm.agent.topFrame
            if (top != null && top.realm === realm && realm.agent.currentRealm === realm) {
                return dev.mooner.neonjs.jit.JitRt.callDirect(c, top, fn, thisArg, args)
            }
        }
        return invokeClosure(fn, thisArg, args)
    }

    /** Makes the tail call [agent]'s last frame ended in ([TAIL]), and those that ends in, one after the other. */
    @JvmStatic
    fun callTail(agent: Agent): Any? {
        val fn = agent.tailFn!!
        val t = agent.tailThis
        val args = agent.tailArgs!!
        agent.tailFn = null
        agent.tailThis = null
        agent.tailArgs = null
        return invokeClosure(fn, t, args)
    }

    /**
     * [callClosure]'s steps, inline: the calls of compiled code (JitRt.call0..call4) include them and [execute]'s, so a
     * call there is one helper call, not three. Ahead-of-time code on ART does not inline across the three, and HotSpot
     * gives up on them as a chain; with the smaller frames (Frame.FrameExt) that made calls 10-35% faster.
     */
    @Suppress("NOTHING_TO_INLINE")
    internal inline fun invokeClosure(fn0: JSClosure, thisArg0: Any?, args0: Array<Any?>): Any? {
        var fn = fn0
        var thisArg = thisArg0
        var args = args0
        // trampoline for proper tail calls: a frame ending in TAIL_CALL is replaced by its callee
        while (true) {
            val code = fn.code
            val flags = code.flags
            if (flags and CodeBlock.CLASS_CTOR != 0) {
                throw fn.realm.typeError("Class constructor ${fn.debugName()} cannot be invoked without 'new'")
            }
            val realm = fn.realm
            val compiled = if (flags and (CodeBlock.GENERATOR or CodeBlock.ASYNC) != 0) null else {
                // installed code, Jit.prepare's first case, without calling it (ahead-of-time code on ART does not
                // inline it: ~7% of a call there)
                val c = code.compiled
                if (c != null && code.childrenQueued) c as dev.mooner.neonjs.jit.CompiledCode else dev.mooner.neonjs.jit.Jit.prepare(code, realm.agent)
            }
            val thisValue = thisFor(fn, flags, realm, thisArg)
            // compiled code's frame from the agent's pool where there is one (Frame.reuse)
            val agent = realm.agent
            if (flags and (CodeBlock.GENERATOR or CodeBlock.ASYNC) != 0) return Generators.call(fn, thisValue, args)
            val frame = if (FRAME_POOLING && compiled != null && agent.framePoolSize > 0) {
                agent.framePool[--agent.framePoolSize]!!.also { it.reuse(fn, code, realm, thisValue, args, Undefined, fn.env) }
            } else Frame(fn, code, realm, thisValue, args, Undefined, fn.env, compiled)
            val r = runFrame(frame, compiled)
            if (r !== TAIL) {
                // back to the pool, unless it has extra state (tail call, deoptimization, inlined calls' stack) or a
                // debugger hook may have kept it
                if (FRAME_POOLING && compiled != null && frame.ext == null && agent.debuggerHook == null && agent.framePoolSize < FRAME_POOL) {
                    val next = frame.next
                    frame.release()
                    agent.framePool[agent.framePoolSize++] = frame
                    if (next != null) dev.mooner.neonjs.jit.JitRt.poolDirect(agent, next)
                }
                return r
            }
            fn = agent.tailFn!!
            thisArg = agent.tailThis
            args = agent.tailArgs!!
            agent.tailFn = null
            agent.tailThis = null
            agent.tailArgs = null
            if (compiled != null) pool(frame, compiled)
        }
    }

    /**
     * The `this` a call of [fn] (code block flags [flags], realm [realm]) runs with for [thisArg] (OrdinaryCallBindThis):
     * one definition for calls and for calls compiled inlined (dev.mooner.neonjs.jit.JitRt.inlineThis).
     */
    @Suppress("NOTHING_TO_INLINE")
    internal inline fun thisFor(fn: JSClosure, flags: Int, realm: Realm, thisArg: Any?): Any? =
        if (flags and CodeBlock.ARROW != 0) fn.lexicalThis
        else if (flags and CodeBlock.STRICT != 0) thisArg
        else if (thisArg === Undefined || thisArg === Null || thisArg == null) realm.globalEnv.thisValue
        else if (thisArg is JSObject) thisArg
        else if (flags and (CodeBlock.USES_THIS or CodeBlock.HAS_EVAL) != 0) Ops.toObject(realm, thisArg)
        else thisArg

    @JvmStatic
    fun constructClosure(fn: JSClosure, args: Array<Any?>, newTarget: JSObject): Any? {
        val code = fn.code
        val realm = fn.realm
        if (code.flags and CodeBlock.DERIVED != 0) {
            if (code.flags and CodeBlock.DEFAULT_CTOR != 0) {
                val parent = fn.getPrototypeOf()
                if (!Ops.isConstructor(parent)) throw JSException.typeError("Super constructor ${Ops.describe(parent)} of anonymous class is not a constructor")
                if (parent is JSClosure) {
                    // (feedback: CodeBlock.superTarget)
                    val seen = code.superTarget
                    if (seen == null) code.superTarget = parent.code else if (seen !== parent.code && !code.superMixed) code.superMixed = true
                }
                val result = (parent as JSObject).construct(args, newTarget)
                Rt.initializeInstanceElements(result as JSObject, fn)
                return result
            }
            val compiled = compiledFor(code, realm)
            val frame = constructFrame(fn, code, realm, Uninitialized, args, newTarget, compiled)
            // (DERIVED_RETURN gives the object the construction results in, or, where there is none, a DerivedResult:
            // checked here, after the callee context is gone, so that the errors come from the caller's realm)
            val r = execute(frame, compiled)
            pool(frame, compiled)
            return derivedResult(r)
        }
        // the prototype of new.target: a closure's own `prototype`, read through its code block's slot (another
        // closure's, a derived class constructing its parent, was looked up by name on every construction)
        val proto = if (newTarget is JSClosure) constructorPrototype(newTarget) else Ops.getPrototypeFromConstructor(newTarget) { it.objectPrototype }
        val obj = JSObject(proto)
        if (code.flags and CodeBlock.CLASS_CTOR != 0) Rt.initializeInstanceElements(obj, fn)
        if (code.flags and CodeBlock.DEFAULT_CTOR != 0) return obj
        val compiled = compiledFor(code, realm)
        val frame = constructFrame(fn, code, realm, obj, args, newTarget, compiled)
        var r = execute(frame, compiled)
        if (r === TAIL) r = callTail(realm.agent)
        else pool(frame, compiled)
        return r as? JSObject ?: obj
    }

    /**
     * What the construction of a derived class results in for [r], what its constructor's frame returned
     * (DERIVED_RETURN's value): the object, or, for a [DerivedResult], the error of a value that is neither an object
     * nor undefined, or of a `this` super() never initialized.
     */
    @JvmStatic
    fun derivedResult(r: Any?): Any? {
        if (r !is DerivedResult) return r
        val v = r.value
        if (v is JSObject) return v
        if (v !== Undefined) throw JSException.typeError("Derived constructors may only return object or undefined")
        if (r.thisValue === Uninitialized) throw tdzError("this")
        return r.thisValue
    }

    /** [code]'s compiled code for a construction: what is installed, else Jit.prepare's (as callClosure's calls). */
    @Suppress("NOTHING_TO_INLINE")
    private inline fun compiledFor(code: CodeBlock, realm: Realm): dev.mooner.neonjs.jit.CompiledCode? {
        val c = code.compiled
        return if (c != null && code.childrenQueued) c as dev.mooner.neonjs.jit.CompiledCode else dev.mooner.neonjs.jit.Jit.prepare(code, realm.agent)
    }

    /**
     * The prototype a construction of [fn] by itself (`new fn`) gives `this` (GetPrototypeFromConstructor): its own
     * `prototype` (a data property every constructor closure has, which cannot be deleted), read through the slot its
     * code block's closures were last seen to hold it at where the shape is that one, else looked up (and noted).
     */
    @JvmStatic
    fun constructorPrototype(fn: JSClosure): JSObject {
        val pm = fn.props
        val at = fn.code.instances
        if (at != null && fn.shape === at.shape) {
            val p = fn.at(at.slot)
            if (p is JSObject) {
                if (at.root != null && p.childShapes !== at.roots) noteInstances(fn, at.slot, p)
                return p
            }
        }
        val p = Ops.getPrototypeFromConstructor(fn) { it.objectPrototype }
        if (pm != null && pm.shape!!.cacheable) {
            val i = pm.find("prototype")
            if (i >= 0 && pm.flags[i] and Attr.ACCESSOR == 0) noteInstances(fn, i, p)
        }
        return p
    }

    /** Notes with the code of [fn] what its constructions make: objects of prototype [p], in slot [slot] of [fn]. */
    private fun noteInstances(fn: JSClosure, slot: Int, p: JSObject) {
        val changes = fn.code.instances.let { if (it == null) 0 else it.changes + 1 }
        val root = if (changes > MAX_INSTANCE_CHANGES || fn.at(slot) !== p) null else Shape.emptyShapeOf(JSObject(p))?.takeIf { it.shared }
        fn.code.instances = InstanceStart(fn.shape!!, slot, root, if (root == null) null else p.childShapes, changes)
    }

    /** The prototypes a constructor's code is seen with before nothing more is noted of them ([noteInstances]). */
    private const val MAX_INSTANCE_CHANGES = 4

    /** A construction's frame: for compiled code, one of the agent's pool where frames are reused (as invokeClosure). */
    private fun constructFrame(fn: JSClosure, code: CodeBlock, realm: Realm, thisValue: Any?, args: Array<Any?>, newTarget: JSObject,
                               compiled: dev.mooner.neonjs.jit.CompiledCode?): Frame {
        val agent = realm.agent
        if (FRAME_POOLING && compiled != null && agent.framePoolSize > 0) {
            return agent.framePool[--agent.framePoolSize]!!.also { it.reuse(fn, code, realm, thisValue, args, newTarget, fn.env) }
        }
        return Frame(fn, code, realm, thisValue, args, newTarget, fn.env, compiled)
    }

    /** [f], whose construction returned, back to the agent's pool (as invokeClosure's frames). */
    private fun pool(f: Frame, compiled: dev.mooner.neonjs.jit.CompiledCode?) {
        val agent = f.realm.agent
        if (FRAME_POOLING && compiled != null && f.ext == null && agent.debuggerHook == null && agent.framePoolSize < FRAME_POOL) {
            val next = f.next
            f.release()
            agent.framePool[agent.framePoolSize++] = f
            if (next != null) dev.mooner.neonjs.jit.JitRt.poolDirect(agent, next)
        }
    }

    /** Runs a frame with realm / depth bookkeeping. */
    @JvmStatic
    fun execute(f: Frame): Any? {
        if (!f.isCompiled) {
            // a generator's or an async function's frame (interpreted, as it suspends) whose code is compiled: it starts
            // or resumes there (docs/IR_NEUTRALITY.md, step 7)
            val cb = f.code
            if (cb.flags and (CodeBlock.GENERATOR or CodeBlock.ASYNC) != 0) {
                // (resuming counts as a call: a loop that waits at every turn is never seen running long, and its function
                // may be called once)
                val c = cb.compiled ?: if (f.pc != 0) dev.mooner.neonjs.jit.Jit.prepare(cb, f.realm.agent) else null
                if (c != null) return executeSuspendable(f, c as dev.mooner.neonjs.jit.CompiledCode)
            }
        }
        val r = execute(f, if (f.isCompiled) f.code.compiled as dev.mooner.neonjs.jit.CompiledCode else null)
        f.next = null // (a suspended frame lives on)
        return r
    }

    /**
     * As [execute] for interpreted frame [f] of code that suspends, with its compiled code [c]: entered where the frame is
     * (its start, or where it suspended), as on-stack replacement enters a loop; where the code has no entry there or
     * deoptimizes, the interpreter goes on with the frame.
     */
    private fun executeSuspendable(f: Frame, c: dev.mooner.neonjs.jit.CompiledCode): Any? {
        val agent = f.realm.agent
        val prevRealm = agent.currentRealm
        val prevTop = agent.topFrame
        // (as runFrame: the depth limit and the interrupt budget of a call)
        // (the calls the caller's code has inlined, whose frame this is called from, count as calls: Frame.inlined)
        val calls = if (prevTop == null) 1 else 1 + prevTop.inlinedDepth
        agent.depth += calls
        if (agent.depth > agent.maxDepth) {
            agent.depth -= calls
            throw JSException.rangeError("Maximum call stack size exceeded")
        }
        if (--agent.callBudget < 0) {
            agent.callBudget = 1024
            try {
                agent.checkInterrupt()
            } catch (t: Throwable) {
                agent.depth -= calls
                throw t
            }
        }
        agent.currentRealm = f.realm
        f.parent = prevTop
        agent.topFrame = f
        try {
            val r = try {
                // (a loop that leaves the code to enter it again)
                c.run(f).let { if (it === dev.mooner.neonjs.jit.VmRt.REENTER) dev.mooner.neonjs.jit.Jit.reenter(c, f) else it }
            } catch (e: Throwable) {
                throw dev.mooner.neonjs.jit.JitRt.leaveCompiled(e, f)
            }
            return if (r === dev.mooner.neonjs.jit.JitRt.NO_OSR || r === dev.mooner.neonjs.jit.JitRt.DEOPTED) run(f) else r
        } finally {
            agent.depth -= calls
            agent.topFrame = prevTop
            agent.currentRealm = prevRealm
            f.next = null
        }
    }

    /** As [execute] with [f]'s compiled code, the code it was made with (null: interpret it). */
    @JvmStatic
    fun execute(f: Frame, c: dev.mooner.neonjs.jit.CompiledCode?): Any? = runFrame(f, c)

    @Suppress("NOTHING_TO_INLINE")
    internal inline fun runFrame(f: Frame, c: dev.mooner.neonjs.jit.CompiledCode?): Any? {
        val agent = f.realm.agent
        val prevRealm = agent.currentRealm
        val prevTop = agent.topFrame
        // (the calls the caller's code has inlined, whose frame this is called from, count as calls: Frame.inlined)
        val calls = if (prevTop == null) 1 else 1 + prevTop.inlinedDepth
        agent.depth += calls
        if (agent.depth > agent.maxDepth) {
            agent.depth -= calls
            throw JSException.rangeError("Maximum call stack size exceeded")
        }
        if (--agent.callBudget < 0) {
            agent.callBudget = 1024
            try {
                agent.checkInterrupt()
            } catch (t: Throwable) {
                agent.depth -= calls
                throw t
            }
        }
        agent.currentRealm = f.realm
        f.parent = prevTop
        agent.topFrame = f
        try {
            if (c == null) return run(f)
            try {
                return c.run(f)
            } catch (e: Throwable) {
                // (a helper: this is copied into every call helper)
                throw dev.mooner.neonjs.jit.JitRt.leaveCompiled(e, f)
            }
        } finally {
            agent.depth -= calls
            agent.topFrame = prevTop
            agent.currentRealm = prevRealm
        }
    }

    // ------------------------------------------------------------------ main loop

    private fun findHandler(code: CodeBlock, pc: Int): Int {
        val h = code.handlers
        var i = 0
        while (i < h.size) {
            if (pc >= h[i] && pc < h[i + 1]) return i
            i += 4
        }
        return -1
    }

    private fun newProfile(cb: CodeBlock): ValueProfile = ValueProfile(cb.code.size, cb.formalCount).also { cb.profile = it }

    /**
     * Notes that the CALL at [pc] in [cb] called the builtin intrinsic [id] (NativeFunction.intrinsic). Returns what is
     * left of [work]: with the optimizing tier on, which builds a builtin that calls a function for each element of an
     * array in [cb] itself, the elements are turns of a loop of [cb]'s (Jit.loop). A function that is little else than
     * such calls was interpreted for seconds before.
     */
    private fun recordIntrinsic(cb: CodeBlock, pc: Int, id: Int, thisV: Any?, args: Array<Any?>, work: Int): Int {
        val all = cb.callFeedback ?: arrayOfNulls<CallFeedback>(cb.code.size).also { cb.callFeedback = it }
        val fb = all[pc] ?: CallFeedback().also { all[pc] = it }
        fb.recordIntrinsic(id)
        if (MathIntrinsic.callsThis(id)) {
            if (id == MathIntrinsic.FN_APPLY && args.size > 1) fb.recordLength(args[1])
            val inner = fb.inner ?: CallFeedback().also { fb.inner = it }
            if (thisV is JSClosure) inner.record(thisV.code)
            else if (thisV is NativeFunction) {
                inner.recordIntrinsic(thisV.intrinsic)
                if (id == MathIntrinsic.FN_CALL && args.size > 1 && MathIntrinsic.takesCallback(thisV.intrinsic)) inner.recordHosted(args[0], args[1])
            }
            return work
        }
        if (!MathIntrinsic.takesCallback(id) || args.isEmpty()) return work
        fb.recordHosted(thisV, args[0])
        if (cb.profile == null || thisV !is JSArray) return work
        val left = work - minOf(thisV.denseLen, HOSTED_MOST) * HOSTED_TURN
        if (left > 0) return left
        // (a function without a loop of its own is compiled at its next call; one with a loop, at its next turn)
        cb.invocationCount += 64
        cb.loopCount += 64
        return 1
    }

    /** The work (Jit.LOOP_WORK) an element handled by a builtin counts as, and the most elements counted of one call. */
    private const val HOSTED_TURN = 32
    private const val HOSTED_MOST = dev.mooner.neonjs.jit.Jit.LOOP_WORK / HOSTED_TURN

    /** GET_ELEM at [pc], noted in [prof]: through a cache where the site has one key ([ValueProfile.keyed]). */
    private fun getElem(prof: ValueProfile, pc: Int, realm: Realm, o: Any?, key: Any?): Any? {
        prof.recordElem(pc, o, key, true)
        if (o is JSObject) prof.keyed(pc, key)?.let { return PropCache.get(o, it.site) }
        return Rt.getElem(realm, o, key)
    }

    /** PUT_ELEM, as [getElem]. */
    private fun putElem(prof: ValueProfile, pc: Int, realm: Realm, o: Any?, key: Any?, v: Any?, strict: Boolean) {
        prof.recordElem(pc, o, key, false)
        val site = if (o is JSObject) prof.keyed(pc, key)?.site else null
        if (site == null) Rt.putElem(realm, o, key, v, strict)
        else if (!PropCache.put(o as JSObject, site, v) && strict) throw Rt.readOnlyError(site.key, o)
    }

    private fun iterator(cb: CodeBlock, pc: Int, realm: Realm, v: Any?): IteratorRecord =
        Iteration.getIterator(realm, v, false).also { cb.profile?.iterated(pc, it) }

    /** Whether [cb] is run with a profile, for the optimizing tier. */
    private fun profiled(cb: CodeBlock) = cb.profile != null && dev.mooner.neonjs.jit.Inlining.ENABLED

    /** Notes what the ARRAY_SPREAD at [pc] in [cb] spread. */
    private fun recordSpread(cb: CodeBlock, pc: Int, v: Any?) {
        if (!profiled(cb)) return
        val fb = cb.callFeedback ?: arrayOfNulls<CallFeedback>(cb.code.size).also { cb.callFeedback = it }
        (fb[pc] ?: CallFeedback().also { fb[pc] = it }).recordLength(v)
    }

    /** Notes how many arguments the SPREAD_ARGS at [pc] in [cb] spread. */
    private fun recordArguments(cb: CodeBlock, pc: Int, args: Array<Any?>): CallFeedback? {
        if (!profiled(cb)) return null
        val all = cb.callFeedback ?: arrayOfNulls<CallFeedback>(cb.code.size).also { cb.callFeedback = it }
        val fb = all[pc] ?: CallFeedback().also { all[pc] = it }
        fb.length = if (fb.length == -1 || fb.length == args.size) args.size else -2
        return fb
    }

    /** Notes the call APPLY_ARGS at [pc] in [cb] makes, as a CALL of Function.prototype.apply does. */
    private fun recordApply(cb: CodeBlock, pc: Int, fn: Any?, target: Any?, args: Array<Any?>) {
        val fb = recordArguments(cb, pc, args) ?: return
        fb.recordIntrinsic(if (fn is NativeFunction && fn.intrinsic == MathIntrinsic.FN_APPLY) MathIntrinsic.FN_APPLY else -1)
        val inner = fb.inner ?: CallFeedback().also { fb.inner = it }
        if (target is JSClosure) inner.record(target.code)
        else if (target is NativeFunction) inner.recordIntrinsic(target.intrinsic)
    }

    /** Notes what the NEW at [pc] in [cb] constructed: a closure, or a builtin the optimizing tier makes the object of. */
    private fun recordNew(cb: CodeBlock, pc: Int, fn: JSObject) {
        if (fn is JSClosure) recordCall(cb, pc, fn.code)
        else if (fn is NativeFunction && fn.intrinsic != 0) recordIntrinsic(cb, pc, fn.intrinsic, Undefined, EMPTY_ARGS, 1)
    }

    /** Notes what the CALL_SPREAD at [pc] in [cb] called, as a CALL does. */
    private fun recordSpreadCall(cb: CodeBlock, pc: Int, fn: Any?, thisV: Any?, args: Array<Any?>) {
        if (!profiled(cb)) return
        if (fn is JSClosure) recordCall(cb, pc, fn.code)
        else recordOther(cb, pc, fn, thisV, args, 1)
    }

    /** Notes the call of [fn], no closure, at [pc] in [cb]; what is left of [work] ([recordIntrinsic]). */
    private fun recordOther(cb: CodeBlock, pc: Int, fn: Any?, thisV: Any?, args: Array<Any?>, work: Int): Int {
        if (fn is NativeFunction) return if (fn.intrinsic != 0) recordIntrinsic(cb, pc, fn.intrinsic, thisV, args, work) else work
        if (fn is BoundFunction) {
            val all = cb.callFeedback ?: arrayOfNulls<CallFeedback>(cb.code.size).also { cb.callFeedback = it }
            (all[pc] ?: CallFeedback().also { all[pc] = it }).recordBound(fn)
        }
        return work
    }

    /** Notes that the CALL, TAIL_CALL or NEW at [pc] in [cb] called a closure of [callee] (feedback for the JIT's inlining). */
    private fun recordCall(cb: CodeBlock, pc: Int, callee: CodeBlock) {
        val fb = cb.callFeedback ?: arrayOfNulls<CallFeedback>(cb.code.size).also { cb.callFeedback = it }
        (fb[pc] ?: CallFeedback().also { fb[pc] = it }).record(callee)
    }

    /** As [recordCall] for the ITER_STEP at [pc], which called the next method of [rec]. */
    private fun recordNext(cb: CodeBlock, pc: Int, rec: IteratorRecord) {
        val fn = rec.nextMethod
        if (fn is JSClosure) recordCall(cb, pc, fn.code)
    }

    @JvmStatic
    fun run(f: Frame): Any? {
        val cb = f.code
        val code = cb.code
        val k = cb.constants
        val s = f.slots
        val realm = f.realm
        // feedback for code that the adaptive mode may compile later, with calls inlined
        val recordCalls = dev.mooner.neonjs.jit.Inlining.ENABLED && realm.agent.config.executionMode == dev.mooner.neonjs.jit.Jit.MODE_ADAPTIVE
        // and the kinds of values, for the optimizing tier's speculation
        val config = realm.agent.config
        val prof = if (config.tier2 && config.executionMode == dev.mooner.neonjs.jit.Jit.MODE_ADAPTIVE) cb.profile ?: newProfile(cb) else null
        val strict = cb.flags and CodeBlock.STRICT != 0
        val base = cb.numRegs
        var sp = f.sp
        var pc = f.pc
        var opStart = pc
        var budget = dev.mooner.neonjs.jit.Jit.LOOP_CHECK
        var work = cb.loopWork
        var pendingThrow: Throwable? = null
        if (prof != null && pc == 0 && f.args !== Frame.ARGS_NOT_KEPT) prof.recordArgs(f.args)
        val ext = f.ext
        if (ext != null) {
            if (ext.resumeMode == Frame.MODE_THROW && ext.suspendKind == Frame.SUSPEND_AWAIT) {
                // resumed from await with a rejection: throw at the await instruction
                ext.resumeMode = Frame.MODE_NEXT
                pendingThrow = JSException(s[--sp])
                opStart = ext.awaitPc
            }
            // a deoptimized frame (dev.mooner.neonjs.jit.Deopt): the call compiled code ran inlined completes first
            if (ext.deoptCall != null) {
                dev.mooner.neonjs.jit.Deopt.finishCall(f)
                sp = f.sp
                pc = f.pc
            }
            val t = ext.pendingThrow
            if (t != null) {
                ext.pendingThrow = null
                pendingThrow = t
                opStart = ext.throwPc
            }
        }
        while (true) {
            try {
                if (pendingThrow != null) {
                    val t = pendingThrow
                    pendingThrow = null
                    throw t
                }
                dispatch@ while (true) {
                    opStart = pc
                    when (code[pc++]) {
                        Op.NOP -> {}
                        Op.PUSH_UNDEF -> s[sp++] = Undefined
                        Op.PUSH_NULL -> s[sp++] = Null
                        Op.PUSH_TRUE -> s[sp++] = true
                        Op.PUSH_FALSE -> s[sp++] = false
                        Op.PUSH_CONST -> s[sp++] = k[code[pc++]]
                        Op.PUSH_INT -> s[sp++] = Ops.num(code[pc++])
                        Op.POP -> s[--sp] = null
                        Op.DUP -> { s[sp] = s[sp - 1]; sp++ }
                        Op.DUP2 -> { s[sp] = s[sp - 2]; s[sp + 1] = s[sp - 1]; sp += 2 }
                        Op.SWAP -> { val t = s[sp - 1]; s[sp - 1] = s[sp - 2]; s[sp - 2] = t }
                        Op.LOAD_REG -> s[sp++] = s[code[pc++]]
                        Op.STORE_REG -> { s[code[pc++]] = s[--sp]; s[sp] = null }
                        Op.LOAD_REG_TDZ -> {
                            val v = s[code[pc++]]
                            val nk = code[pc++]
                            if (v === Uninitialized) throw tdzError(k[nk] as String)
                            s[sp++] = v
                        }
                        Op.CHECK_REG_TDZ -> {
                            val v = s[code[pc++]]
                            val nk = code[pc++]
                            if (v === Uninitialized) throw tdzError(k[nk] as String)
                        }
                        Op.PUSH_SCOPE -> f.env = DeclEnv(f.env, k[code[pc++]] as ScopeInfo)
                        Op.POP_SCOPE -> f.env = f.env!!.parent
                        Op.COPY_SCOPE -> f.env = (f.env as DeclEnv).copy()
                        Op.LOAD_ENV -> {
                            var e = f.env
                            var h = code[pc++]
                            while (h-- > 0) e = e!!.parent
                            s[sp++] = (e as DeclEnv).at(code[pc++])
                            prof?.record(opStart, s[sp - 1])
                        }
                        Op.STORE_ENV -> {
                            var e = f.env
                            var h = code[pc++]
                            while (h-- > 0) e = e!!.parent
                            (e as DeclEnv).vars[code[pc++]] = s[--sp]
                            s[sp] = null
                        }
                        Op.LOAD_IMPORT -> {
                            var e = f.env
                            var h = code[pc++]
                            while (h-- > 0) e = e!!.parent
                            s[sp++] = Modules.deref((e as DeclEnv).at(code[pc++]))
                        }
                        Op.LOAD_ENV_TDZ -> {
                            var e = f.env
                            var h = code[pc++]
                            while (h-- > 0) e = e!!.parent
                            val v = (e as DeclEnv).at(code[pc++])
                            val nk = code[pc++]
                            if (v === Uninitialized) throw tdzError(k[nk] as String)
                            s[sp++] = v
                            prof?.record(opStart, v)
                        }
                        Op.LOAD_GLOBAL -> {
                            s[sp++] = GlobalCache.load(realm, k[code[pc++]] as GlobalSite, false)
                            prof?.record(opStart, s[sp - 1])
                        }
                        Op.LOAD_THIS -> s[sp++] = f.thisValue
                        Op.LOAD_FUNCTION -> s[sp++] = f.fn ?: Undefined
                        Op.LOAD_ARG -> {
                            val i = code[pc++]
                            val a = f.args
                            s[sp++] = if (i < a.size) a[i] else Undefined
                        }
                        Op.THROW -> throw JSException(s[--sp])
                        Op.GET_PROP -> {
                            val o = s[sp - 1]
                            val site = k[code[pc++]] as PropSite
                            s[sp - 1] = when (o) {
                                is JSObject -> PropCache.get(o, site)
                                is CharSequence -> PropCache.getString(realm, o, site)
                                else -> Rt.getPrimitiveProp(realm, o, site)
                            }
                            prof?.record(opStart, s[sp - 1])
                        }
                        Op.PUT_PROP -> {
                            val v = s[--sp]
                            s[sp] = null
                            val o = s[sp - 1]
                            val site = k[code[pc++]] as PropSite
                            if (o is JSObject) {
                                if (!PropCache.put(o, site, v) && (strict || cb.strictAt(opStart))) throw Rt.readOnlyError(site.key, o)
                            } else Rt.putPrimitive(realm, o, site.key, v, strict || cb.strictAt(opStart))
                            s[sp - 1] = v
                        }
                        Op.GET_PRIVATE -> {
                            val pn = s[--sp] as PrivateName
                            s[sp] = null
                            s[sp - 1] = PrivateElements.get(s[sp - 1], pn, k[code[pc++]] as PrivateSite)
                            prof?.record(opStart, s[sp - 1])
                        }
                        Op.PUT_PRIVATE -> {
                            val v = s[--sp]
                            val pn = s[--sp] as PrivateName
                            s[sp] = null; s[sp + 1] = null
                            PrivateElements.set(s[sp - 1], pn, v, k[code[pc++]] as PrivateSite)
                            s[sp - 1] = v
                        }
                        Op.GET_ELEM -> {
                            val key = s[--sp]
                            s[sp] = null
                            val o = s[sp - 1]
                            s[sp - 1] = if (prof == null) Rt.getElem(realm, o, key) else getElem(prof, opStart, realm, o, key)
                            prof?.record(opStart, s[sp - 1])
                        }
                        Op.PUT_ELEM -> {
                            val v = s[--sp]
                            val key = s[--sp]
                            s[sp] = null; s[sp + 1] = null
                            val o = s[sp - 1]
                            if (prof == null) Rt.putElem(realm, o, key, v, strict || cb.strictAt(opStart))
                            else putElem(prof, opStart, realm, o, key, v, strict || cb.strictAt(opStart))
                            s[sp - 1] = v
                        }
                        Op.STORE_GLOBAL -> {
                            GlobalCache.store(realm, k[code[pc++]] as GlobalSite, s[--sp], strict || cb.strictAt(opStart))
                            s[sp] = null
                        }
                        Op.SHL -> { val b = s[--sp]; s[sp] = null; s[sp - 1] = Ops.shl(s[sp - 1], b) }
                        Op.SAR -> { val b = s[--sp]; s[sp] = null; s[sp - 1] = Ops.sar(s[sp - 1], b) }
                        Op.SHR -> { val b = s[--sp]; s[sp] = null; s[sp - 1] = Ops.shr(s[sp - 1], b) }
                        Op.BAND -> { val b = s[--sp]; s[sp] = null; s[sp - 1] = Ops.bitAnd(s[sp - 1], b) }
                        Op.BOR -> { val b = s[--sp]; s[sp] = null; s[sp - 1] = Ops.bitOr(s[sp - 1], b) }
                        Op.BXOR -> { val b = s[--sp]; s[sp] = null; s[sp - 1] = Ops.bitXor(s[sp - 1], b) }
                        Op.ADD -> {
                            val b = s[--sp]
                            s[sp] = null
                            val a = s[sp - 1]
                            s[sp - 1] = if (a is Double && b is Double) a + b else Ops.add(a, b)
                        }
                        Op.SUB -> {
                            val b = s[--sp]
                            s[sp] = null
                            val a = s[sp - 1]
                            s[sp - 1] = if (a is Double && b is Double) a - b else Ops.sub(a, b)
                        }
                        Op.MUL -> {
                            val b = s[--sp]
                            s[sp] = null
                            val a = s[sp - 1]
                            s[sp - 1] = if (a is Double && b is Double) a * b else Ops.mul(a, b)
                        }
                        Op.DIV -> {
                            val b = s[--sp]
                            s[sp] = null
                            val a = s[sp - 1]
                            s[sp - 1] = if (a is Double && b is Double) a / b else Ops.div(a, b)
                        }
                        Op.SEQ -> { val b = s[--sp]; s[sp] = null; s[sp - 1] = Ops.strictEquals(s[sp - 1], b) }
                        Op.SNE -> { val b = s[--sp]; s[sp] = null; s[sp - 1] = !Ops.strictEquals(s[sp - 1], b) }
                        Op.LT -> {
                            val b = s[--sp]
                            s[sp] = null
                            val a = s[sp - 1]
                            s[sp - 1] = if (a is Double && b is Double) a < b else Ops.lt(a, b)
                        }
                        Op.GT -> {
                            val b = s[--sp]
                            s[sp] = null
                            val a = s[sp - 1]
                            s[sp - 1] = if (a is Double && b is Double) a > b else Ops.gt(a, b)
                        }
                        Op.LE -> {
                            val b = s[--sp]
                            s[sp] = null
                            val a = s[sp - 1]
                            s[sp - 1] = if (a is Double && b is Double) a <= b else Ops.le(a, b)
                        }
                        Op.GE -> {
                            val b = s[--sp]
                            s[sp] = null
                            val a = s[sp - 1]
                            s[sp - 1] = if (a is Double && b is Double) a >= b else Ops.ge(a, b)
                        }
                        Op.NOT -> s[sp - 1] = !Ops.toBoolean(s[sp - 1])
                        Op.TO_NUMERIC -> { val v = s[sp - 1]; if (v !is Double) s[sp - 1] = Ops.toNumeric(v) }
                        Op.INC -> { val v = s[sp - 1]; s[sp - 1] = if (v is Double) v + 1.0 else Ops.inc(v) }
                        Op.DEC -> { val v = s[sp - 1]; s[sp - 1] = if (v is Double) v - 1.0 else Ops.dec(v) }
                        Op.JUMP -> {
                            val t = code[pc]
                            if (t < pc) {
                                work -= pc - t
                                if (--budget <= 0 || work <= 0) {
                                    val on = backEdge(f, sp, budget)
                                    if (budget <= 0) budget = dev.mooner.neonjs.jit.Jit.LOOP_CHECK
                                    if (work <= 0) work = dev.mooner.neonjs.jit.Jit.LOOP_WORK
                                    if (on) { pc = t; break@dispatch }
                                }
                            }
                            pc = t
                        }
                        Op.JUMP_IF_TRUE -> {
                            val v = s[--sp]
                            s[sp] = null
                            val yes = if (v is Boolean) v else Ops.toBoolean(v)
                            prof?.way(opStart, yes)
                            if (yes) {
                                val t = code[pc]
                                if (t < pc) {
                                    work -= pc - t
                                    if (--budget <= 0 || work <= 0) {
                                        val on = backEdge(f, sp, budget)
                                        if (budget <= 0) budget = dev.mooner.neonjs.jit.Jit.LOOP_CHECK
                                        if (work <= 0) work = dev.mooner.neonjs.jit.Jit.LOOP_WORK
                                        if (on) { pc = t; break@dispatch }
                                    }
                                }
                                pc = t
                            } else pc++
                        }
                        Op.JUMP_IF_FALSE -> {
                            val v = s[--sp]
                            s[sp] = null
                            val yes = if (v is Boolean) v else Ops.toBoolean(v)
                            prof?.way(opStart, !yes)
                            if (!yes) {
                                val t = code[pc]
                                if (t < pc) {
                                    work -= pc - t
                                    if (--budget <= 0 || work <= 0) {
                                        val on = backEdge(f, sp, budget)
                                        if (budget <= 0) budget = dev.mooner.neonjs.jit.Jit.LOOP_CHECK
                                        if (work <= 0) work = dev.mooner.neonjs.jit.Jit.LOOP_WORK
                                        if (on) { pc = t; break@dispatch }
                                    }
                                }
                                pc = t
                            } else pc++
                        }
                        Op.JUMP_IF_NULLISH -> {
                            val v = s[--sp]
                            s[sp] = null
                            val on = v === Undefined || v === Null
                            prof?.way(opStart, on)
                            pc = if (on) code[pc] else pc + 1
                        }
                        Op.JUMP_IF_NOT_NULLISH -> {
                            val v = s[--sp]
                            s[sp] = null
                            val on = v !== Undefined && v !== Null
                            prof?.way(opStart, on)
                            pc = if (on) code[pc] else pc + 1
                        }
                        Op.JUMP_IF_UNDEFINED -> {
                            val v = s[--sp]
                            s[sp] = null
                            val on = v === Undefined
                            prof?.way(opStart, on)
                            pc = if (on) code[pc] else pc + 1
                        }
                        Op.JUMP_IF_NOT_UNDEFINED -> {
                            val v = s[--sp]
                            s[sp] = null
                            val on = v !== Undefined
                            prof?.way(opStart, on)
                            pc = if (on) code[pc] else pc + 1
                        }
                        Op.JUMP_TABLE -> {
                            val r = code[pc++]
                            val n = code[pc++]
                            val idx = (s[r] as Double).toInt()
                            pc = if (idx in 0 until n) code[pc + idx] else code[pc + n]
                        }
                        Op.RETURN -> {
                            val v = s[--sp]
                            f.sp = sp
                            if (cb.loopWork != work) cb.loopWork = work
                            return v
                        }
                        Op.CALL -> {
                            val argc = code[pc++]
                            val args = if (argc == 0) EMPTY_ARGS else arrayOfNulls<Any?>(argc)
                            for (i in argc - 1 downTo 0) { args[i] = s[--sp]; s[sp] = null }
                            val thisV = s[--sp]
                            s[sp] = null
                            val fnv = s[sp - 1]
                            f.pc = opStart
                            if (recordCalls) {
                                if (fnv is JSClosure) recordCall(cb, opStart, fnv.code)
                                else work = recordOther(cb, opStart, fnv, thisV, args, work)
                            }
                            s[sp - 1] = if (fnv is JSObject && fnv.special and JSObject.CALLABLE != 0) fnv.call(thisV, args)
                            else throw Rt.notCallable(fnv, cb, opStart)
                            prof?.record(opStart, s[sp - 1])
                        }
                        Op.TAIL_CALL -> {
                            val argc = code[pc++]
                            val args = if (argc == 0) EMPTY_ARGS else arrayOfNulls<Any?>(argc)
                            for (i in argc - 1 downTo 0) { args[i] = s[--sp]; s[sp] = null }
                            val thisV = s[--sp]
                            s[sp] = null
                            val fnv = s[sp - 1]
                            f.pc = opStart
                            if (recordCalls) {
                                if (fnv is JSClosure) recordCall(cb, opStart, fnv.code)
                                else work = recordOther(cb, opStart, fnv, thisV, args, work)
                            }
                            val r = tailCall(f, fnv, thisV, args)
                            if (r === TAIL) return r
                            s[sp - 1] = r
                        }
                        Op.NEW -> {
                            val argc = code[pc++]
                            val args = if (argc == 0) EMPTY_ARGS else arrayOfNulls<Any?>(argc)
                            for (i in argc - 1 downTo 0) { args[i] = s[--sp]; s[sp] = null }
                            val fnv = s[sp - 1]
                            f.pc = opStart
                            if (fnv !is JSObject || fnv.special and JSObject.CONSTRUCTOR == 0) throw JSException.typeError("${Rt.calleeText(cb, opStart, fnv)} is not a constructor")
                            if (recordCalls) recordNew(cb, opStart, fnv)
                            s[sp - 1] = fnv.construct(args, fnv)
                        }
                        Op.NEW_OBJECT -> s[sp++] = JSObject(realm.objectPrototype)
                        Op.NEW_OBJECT_LITERAL -> {
                            val site = k[code[pc++]] as ObjectLiteralSite
                            val n = code[pc++]
                            sp -= n
                            val o = site.create(realm.objectPrototype, s, sp)
                            for (i in sp until sp + n) s[i] = null
                            s[sp++] = o
                        }
                        Op.NEW_ARRAY -> s[sp++] = JSArray(realm.arrayPrototype)
                        Op.ARRAY_PUSH -> {
                            val v = s[--sp]
                            s[sp] = null
                            (s[sp - 1] as JSArray).pushInit(v)
                        }
                        Op.DEFINE_FIELD -> {
                            val v = s[--sp]
                            s[sp] = null
                            (s[sp - 1] as JSObject).createDataPropertyOrThrow(k[code[pc++]]!!, v)
                        }
                        Op.MAKE_CLOSURE -> s[sp++] = Rt.makeClosureIn(f, k[code[pc++]] as CodeBlock)
                        Op.ITER_STEP -> {
                            val rec = s[code[pc++]] as IteratorRecord
                            val t = code[pc++]
                            val v = Iteration.stepInLoop(rec)
                            if (v === NotFound) {
                                pc = t
                                if (--budget <= 0) { budget = dev.mooner.neonjs.jit.Jit.LOOP_CHECK; backEdge(f, -1, 0) }
                            } else {
                                s[sp++] = v
                                prof?.record(opStart, v)
                                if (recordCalls) recordNext(cb, opStart, rec)
                            }
                        }
                        Op.HOSTED_ELEM -> {
                            val v = dev.mooner.neonjs.jit.JitRt.hostedElem(s[code[pc]], s[code[pc + 1]])
                            if (v === NotFound) pc = code[pc + 2]
                            else {
                                s[sp++] = v
                                pc += 3
                                prof?.record(opStart, v)
                            }
                        }
                        Op.HOSTED_REST -> return dev.mooner.neonjs.jit.opt.HostedSite.rest(f, code[pc])
                        Op.FOR_IN_NEXT -> {
                            val it = s[code[pc++]] as ForInIterator
                            val t = code[pc++]
                            val key = it.next()
                            if (key == null) pc = t else s[sp++] = key
                            if (--budget <= 0) { budget = dev.mooner.neonjs.jit.Jit.LOOP_CHECK; backEdge(f, -1, 0) }
                        }
                        Op.GENERATOR_INIT -> {
                            f.pc = pc
                            f.sp = sp
                            f.suspendKind = Frame.SUSPEND_INITIAL
                            return SUSPENDED
                        }
                        Op.YIELD -> {
                            f.suspendValue = s[--sp]
                            s[sp] = null
                            f.pc = pc
                            f.sp = sp
                            f.suspendKind = Frame.SUSPEND_YIELD
                            return SUSPENDED
                        }
                        Op.YIELD_RAW -> {
                            f.suspendValue = s[--sp]
                            s[sp] = null
                            f.pc = pc
                            f.sp = sp
                            f.suspendKind = Frame.SUSPEND_YIELD_RAW
                            return SUSPENDED
                        }
                        Op.AWAIT, Op.AWAIT_IGNORE, Op.AWAIT_CATCH -> {
                            val op = code[opStart]
                            if (op == Op.AWAIT_CATCH) pc++
                            val v = s[--sp]
                            s[sp] = null
                            f.pc = opStart
                            val p = if (op == Op.AWAIT_IGNORE) Rt.promiseResolveOrNull(realm, v) else Rt.promiseResolveForAwait(realm, v)
                            f.suspendValue = p
                            f.pc = pc
                            f.sp = sp
                            f.suspendKind = Frame.SUSPEND_AWAIT
                            f.awaitPc = opStart
                            return SUSPENDED
                        }
                        else -> {
                            f.sp = sp
                            f.pc = pc
                            slowOp(f, code[opStart], opStart)
                            if (f.tailPending) return TAIL
                            sp = f.sp
                            pc = f.pc
                        }
                    }
                }
            } catch (t: Throwable) {
                val hi = findHandler(cb, opStart)
                if (hi < 0) {
                    if (t is JSException) Rt.attachStack(t, f, opStart)
                    // (the thread's stack ran out under this call, whose depth is not given back yet: here and not
                    // in runFrame, which is copied into every call helper; with a handler, in Rt.catchValue)
                    else if (t is StackOverflowError) realm.agent.stackRanOut()
                    f.sp = sp
                    throw t
                }
                val v = Rt.catchValue(t, realm, f, opStart)
                val h = cb.handlers
                val depth = h[hi + 3]
                for (i in base + depth until s.size) s[i] = null
                sp = base + depth
                s[sp++] = v
                pc = h[hi + 2]
                continue
            }
            // a loop continues in compiled code (backEdge), outside the exception dispatch above: compiled code has
            // run the handlers of what it throws
            f.pc = pc
            f.sp = sp
            val r = dev.mooner.neonjs.jit.Jit.osr(f)
            if (r === dev.mooner.neonjs.jit.JitRt.DEOPTED) {
                // the compiled code deoptimized (dev.mooner.neonjs.jit.Deopt): the frame continues here, where it left
                // it, with the exception a call it completed threw, if any
                pc = f.pc
                sp = f.sp
                val e = f.ext
                if (e?.pendingThrow != null) {
                    pendingThrow = e.pendingThrow
                    e.pendingThrow = null
                    opStart = e.throwPc
                }
                continue
            }
            if (r !== dev.mooner.neonjs.jit.JitRt.NO_OSR) return r
        }
    }

    /**
     * Every [dev.mooner.neonjs.jit.Jit.LOOP_CHECK] loop iterations of interpreted code ([budget] is 0 then): the agent's
     * limits, which count them; and then as well as every Jit.LOOP_WORK of code run in loops the JIT's tier-up policy
     * (Jit.loop). At a backward jump to a loop header ([sp]: the operand stack there, -1
     * elsewhere), returns whether the loop continues in the block's compiled code (Jit.osr), which takes only an empty
     * operand stack.
     */
    @JvmStatic
    private fun backEdge(f: Frame, sp: Int, budget: Int): Boolean {
        val agent = f.realm.agent
        if (budget <= 0) agent.checkInterrupt()
        val cb = f.code
        return dev.mooner.neonjs.jit.Jit.loop(cb, agent) && sp == cb.numRegs
    }

    /** Less frequent instructions, kept out of [run] so the hot loop stays small enough for the JVM JIT. */
    @JvmStatic
    private fun slowOp(f: Frame, op: Int, opStart: Int) {
        val cb = f.code
        val code = cb.code
        val k = cb.constants
        val s = f.slots
        val realm = f.realm
        val strict = cb.flags and CodeBlock.STRICT != 0 || cb.strictAt(opStart)
        var sp = f.sp
        var pc = opStart + 1
        when (op) {
                Op.DUP3 -> { s[sp] = s[sp - 3]; s[sp + 1] = s[sp - 2]; s[sp + 2] = s[sp - 1]; sp += 3 }
                Op.ROT3 -> { val c = s[sp - 1]; s[sp - 1] = s[sp - 2]; s[sp - 2] = s[sp - 3]; s[sp - 3] = c }
                Op.ROT4 -> { val d = s[sp - 1]; s[sp - 1] = s[sp - 2]; s[sp - 2] = s[sp - 3]; s[sp - 3] = s[sp - 4]; s[sp - 4] = d }
                Op.GET_ENV -> s[sp++] = f.env
                Op.SET_ENV -> { f.env = s[--sp] as Env?; s[sp] = null }
                Op.PUSH_WITH -> { f.env = ObjectEnv(f.env, s[--sp] as JSObject, true); s[sp] = null }
                Op.CHECK_ENV_TDZ -> {
                    var e = f.env
                    var h = code[pc++]
                    while (h-- > 0) e = e!!.parent
                    val v = (e as DeclEnv).at(code[pc++])
                    val nk = code[pc++]
                    if (v === Uninitialized) throw tdzError(k[nk] as String)
                }
                Op.LOAD_NAME -> s[sp++] = Names.load(f.env, k[code[pc++]] as String, strict, false)
                Op.LOAD_NAME_TYPEOF -> s[sp++] = Names.load(f.env, k[code[pc++]] as String, strict, true)
                Op.LOAD_NAME_CALL -> {
                    val (v, t) = Names.loadForCall(f.env, k[code[pc++]] as String, strict)
                    s[sp++] = v
                    s[sp++] = t
                }
                Op.STORE_NAME -> {
                    Names.store(f.env, k[code[pc++]] as String, s[--sp], strict, realm.globalEnv)
                    s[sp] = null
                }
                Op.STORE_NAME_VAR -> {
                    Rt.storeAnnexBVar(f.env, k[code[pc++]] as String, s[--sp], realm)
                    s[sp] = null
                }
                Op.DELETE_NAME -> s[sp++] = Names.delete(f.env, k[code[pc++]] as String)
                Op.INIT_NAME -> {
                    Names.initialize(f.env, k[code[pc++]] as String, s[--sp])
                    s[sp] = null
                }
                Op.LOAD_GLOBAL_TYPEOF -> s[sp++] = GlobalCache.load(realm, k[code[pc++]] as GlobalSite, true)
                Op.INIT_GLOBAL_LEX -> {
                    Rt.initGlobalLexical(realm, k[code[pc++]] as String, s[--sp])
                    s[sp] = null
                }
                Op.LOAD_NEW_TARGET -> s[sp++] = f.newTarget
                Op.LOAD_HOME -> s[sp++] = f.fn?.homeObject ?: f.homeObject ?: Undefined
                Op.CREATE_ARGUMENTS -> {
                    val mapped = code[pc++] == 1
                    s[sp++] = if (mapped) Rt.createMappedArguments(f.fn!!, f.args, f.env as? DeclEnv, cb.mappedSlots!!)
                    else Rt.createUnmappedArguments(realm, f.args)
                }
                Op.CREATE_REST -> {
                    val start = code[pc++]
                    val a = f.args
                    val arr = JSArray(realm.arrayPrototype)
                    for (i in start until a.size) arr.pushInit(a[i])
                    s[sp++] = arr
                }
                Op.INIT_THIS_REG -> {
                    val r = code[pc++]
                    if (s[r] !== Uninitialized) throw JSException.referenceError("Super constructor may only be called once")
                    s[r] = s[--sp]
                    s[sp] = null
                    f.thisValue = s[r]
                }
                Op.INIT_THIS_ENV -> {
                    var e = f.env
                    var h = code[pc++]
                    while (h-- > 0) e = e!!.parent
                    val slot = code[pc++]
                    val de = e as DeclEnv
                    if (de.vars[slot] !== Uninitialized) throw JSException.referenceError("Super constructor may only be called once")
                    de.vars[slot] = s[--sp]
                    s[sp] = null
                }
                Op.INIT_THIS_NAME -> {
                    Rt.initThisDynamic(f.env, s[--sp])
                    s[sp] = null
                }
                Op.THROW_ERROR -> {
                    val kind = code[pc++]
                    val msg = k[code[pc++]] as String
                    throw when (kind) {
                        1 -> JSException.referenceError(msg)
                        2 -> JSException.syntaxError(msg)
                        3 -> JSException.rangeError(msg)
                        else -> JSException.typeError(msg)
                    }
                }
                Op.DELETE_PROP -> {
                    val o = s[sp - 1]
                    s[sp - 1] = Rt.deleteProp(realm, o, k[code[pc++]]!!, strict)
                }
                Op.DELETE_ELEM -> {
                    val key = s[--sp]
                    s[sp] = null
                    val o = s[sp - 1]
                    s[sp - 1] = Rt.deleteProp(realm, o, Ops.toPropertyKey(Rt.keyForBase(o, key)), strict)
                }
                Op.TO_PROPERTY_KEY -> s[sp - 1] = Ops.toPropertyKey(s[sp - 1])
                Op.TO_KEY_FOR_BASE -> s[sp - 1] = Rt.keyForBase(s[sp - 2], s[sp - 1])
                Op.GET_SUPER -> {
                    val baseObj = s[--sp]
                    val key = s[--sp]
                    s[sp] = null; s[sp + 1] = null
                    val thisV = s[sp - 1]
                    s[sp - 1] = Rt.getSuper(realm, thisV, Ops.toPropertyKey(key), baseObj)
                }
                Op.PUT_SUPER -> {
                    val v = s[--sp]
                    val baseObj = s[--sp]
                    val key = s[--sp]
                    s[sp] = null; s[sp + 1] = null; s[sp + 2] = null
                    val thisV = s[sp - 1]
                    Rt.putSuper(realm, thisV, Ops.toPropertyKey(key), baseObj, v, strict)
                    s[sp - 1] = v
                }
                Op.GET_SUPER_BASE -> s[sp - 1] = Rt.superBase(s[sp - 1])
                Op.GET_SUPER_PROP -> {
                    val baseObj = s[--sp]
                    s[sp] = null
                    val thisV = s[sp - 1]
                    s[sp - 1] = Rt.getSuperProp(realm, thisV, baseObj, k[code[pc++]] as PropSite)
                }
                Op.HAS_PRIVATE -> {
                    val o = s[--sp]
                    s[sp] = null
                    s[sp - 1] = PrivateElements.has(s[sp - 1] as PrivateName, o)
                }
                Op.MOD -> { val b = s[--sp]; s[sp] = null; s[sp - 1] = Ops.mod(s[sp - 1], b) }
                Op.EXP -> { val b = s[--sp]; s[sp] = null; s[sp - 1] = Ops.exp(s[sp - 1], b) }
                Op.EQ -> { val b = s[--sp]; s[sp] = null; s[sp - 1] = Ops.looseEquals(s[sp - 1], b) }
                Op.NE -> { val b = s[--sp]; s[sp] = null; s[sp - 1] = !Ops.looseEquals(s[sp - 1], b) }
                Op.INSTANCEOF -> { val b = s[--sp]; s[sp] = null; s[sp - 1] = Ops.instanceOf(s[sp - 1], b, k[code[pc++]] as InstanceOfSite) }
                Op.IN -> { val b = s[--sp]; s[sp] = null; s[sp - 1] = Ops.hasPropertyOp(s[sp - 1], b) }
                Op.NEG -> s[sp - 1] = Ops.neg(s[sp - 1])
                Op.TO_NUMBER -> { val v = s[sp - 1]; if (v !is Double) s[sp - 1] = Ops.toNumber(v) }
                Op.BNOT -> s[sp - 1] = Ops.bitNot(s[sp - 1])
                Op.TYPEOF -> s[sp - 1] = Ops.typeOf(s[sp - 1])
                Op.TO_PART -> { s[sp - 1] = Concat.part(s[sp - 1], code[pc]); pc++ }
                Op.CONCAT -> {
                    val at = sp - code[pc++]
                    s[at] = Concat.concat(s, at, sp - at)
                    while (sp > at + 1) s[--sp] = null
                }
                Op.TO_OBJECT -> s[sp - 1] = Ops.toObject(realm, s[sp - 1])
                Op.PROMISE_OF -> s[sp - 1] = Rt.promiseOf(realm, s[sp - 1], code[pc++])
                Op.REQUIRE_COERCIBLE -> {
                    val v = s[sp - 1]
                    if (v === Undefined || v === Null) throw JSException.typeError("Cannot destructure '${Ops.toDisplayString(v)}' as it is ${Ops.toDisplayString(v)}.")
                }
                Op.CHECK_OBJECT -> {
                    val m = code[pc++]
                    if (s[sp - 1] !is JSObject) throw JSException.typeError(k[m] as String)
                }
                Op.CALL_SPREAD -> {
                    val arr = s[--sp] as JSArray
                    val thisV = s[--sp]
                    s[sp] = null; s[sp + 1] = null
                    val fnv = s[sp - 1]
                    f.pc = opStart
                    val args = Rt.arrayToArgs(arr)
                    recordSpreadCall(cb, opStart, fnv, thisV, args)
                    s[sp - 1] = if (fnv is JSObject && fnv.special and JSObject.CALLABLE != 0) fnv.call(thisV, args)
                    else throw Rt.notCallable(fnv, cb, opStart)
                }
                Op.NEW_SPREAD -> {
                    val arr = s[--sp] as JSArray
                    s[sp] = null
                    val fnv = s[sp - 1]
                    f.pc = opStart
                    if (fnv !is JSObject || fnv.special and JSObject.CONSTRUCTOR == 0) throw JSException.typeError("${Rt.calleeText(cb, opStart, fnv)} is not a constructor")
                    if (fnv is JSClosure && profiled(cb)) recordCall(cb, opStart, fnv.code)
                    s[sp - 1] = fnv.construct(Rt.arrayToArgs(arr), fnv)
                }
                Op.CALL_EVAL -> {
                    val argc = code[pc++]
                    val flags = code[pc++]
                    val args = if (argc == 0) EMPTY_ARGS else arrayOfNulls<Any?>(argc)
                    for (i in argc - 1 downTo 0) { args[i] = s[--sp]; s[sp] = null }
                    val thisV = s[--sp]
                    s[sp] = null
                    val fnv = s[sp - 1]
                    f.pc = opStart
                    if (fnv === realm.evalFunction) s[sp - 1] = Rt.directEval(f, args, flags and 1 != 0)
                    else if (flags and 2 != 0) {
                        // a call through a binding named "eval" that is not %eval%, in tail position
                        val r = tailCall(f, fnv, thisV, args)
                        if (r === TAIL) f.tailPending = true else s[sp - 1] = r
                    } else if (fnv is JSObject && fnv.isCallable) s[sp - 1] = fnv.call(thisV, args)
                    else throw Rt.notCallable(fnv, cb, opStart)
                }
                Op.CALL_EVAL_SPREAD -> {
                    val flags = code[pc++]
                    val arr = s[--sp] as JSArray
                    val thisV = s[--sp]
                    s[sp] = null; s[sp + 1] = null
                    val fnv = s[sp - 1]
                    val args = Rt.arrayToArgs(arr)
                    f.pc = opStart
                    s[sp - 1] = if (fnv === realm.evalFunction) Rt.directEval(f, args, flags and 1 != 0)
                    else if (fnv is JSObject && fnv.isCallable) fnv.call(thisV, args)
                    else throw Rt.notCallable(fnv, cb, opStart)
                }
                Op.SUPER_CALL -> {
                    val argc = code[pc++]
                    val args = if (argc == 0) EMPTY_ARGS else arrayOfNulls<Any?>(argc)
                    for (i in argc - 1 downTo 0) { args[i] = s[--sp]; s[sp] = null }
                    val nt = s[--sp]
                    s[sp] = null
                    val func = s[sp - 1]
                    f.pc = opStart
                    // (the parent constructed there: feedback for the optimizing tier's inlining, as a NEW's)
                    if (func is JSClosure && dev.mooner.neonjs.jit.Inlining.ENABLED && realm.agent.config.executionMode == dev.mooner.neonjs.jit.Jit.MODE_ADAPTIVE) {
                        recordCall(cb, opStart, func.code)
                    }
                    s[sp - 1] = Rt.superCall(func, args, nt)
                }
                Op.SUPER_CALL_SPREAD -> {
                    val arr = s[--sp] as JSArray
                    val nt = s[--sp]
                    s[sp] = null; s[sp + 1] = null
                    val func = s[sp - 1]
                    f.pc = opStart
                    if (func is JSClosure && profiled(cb)) recordCall(cb, opStart, func.code)
                    s[sp - 1] = Rt.superCall(func, Rt.arrayToArgs(arr), nt)
                }
                Op.GET_PROTO_OF -> s[sp - 1] = (s[sp - 1] as JSObject).getPrototypeOf() ?: Null
                Op.INIT_INSTANCE -> {
                    val fnv = s[--sp]
                    s[sp] = null
                    Rt.initializeInstanceElements(s[sp - 1] as JSObject, fnv as JSClosure)
                }
                Op.ARRAY_HOLE -> (s[sp - 1] as JSArray).pushHoleInit()
                Op.HOSTED_COPY -> s[sp - 1] = dev.mooner.neonjs.jit.JitRt.hostedCopy(s[sp - 1], f)
                Op.ARGS_LENGTH -> s[sp++] = Rt.argumentsLength(f)
                Op.ARGS_ELEM -> {
                    val v = Rt.argumentsElem(f, s[sp - 1], code[pc++])
                    s[sp - 1] = v
                    cb.profile?.record(opStart, v)
                }
                Op.APPLY_ARGS -> {
                    val form = code[pc++]
                    val thisArg = s[--sp]
                    val target = s[--sp]
                    s[sp] = null; s[sp + 1] = null
                    f.pc = opStart
                    recordApply(cb, opStart, s[sp - 1], target, f.args)
                    s[sp - 1] = Rt.applyArguments(f, s[sp - 1], target, thisArg, form, cb, opStart)
                    cb.profile?.record(opStart, s[sp - 1])
                }
                Op.SPREAD_ARGS -> {
                    recordArguments(cb, opStart, f.args)
                    Rt.spreadArguments(f, s[sp - 1] as JSArray, code[pc++])
                }
                Op.HOSTED_SORTED -> {
                    val v = s[--sp]
                    s[sp] = null
                    s[sp - 1] = dev.mooner.neonjs.jit.JitRt.hostedSorted(s[sp - 1], v)
                }
                Op.NEW_ARRAY_OF -> s[sp - 1] = dev.mooner.neonjs.jit.JitRt.newArrayOf(s[sp - 1], f)
                Op.ARRAY_SPREAD -> {
                    val v = s[--sp]
                    s[sp] = null
                    recordSpread(cb, opStart, v)
                    Rt.arraySpread(realm, s[sp - 1] as JSArray, v)
                }
                Op.DEFINE_FIELD_ELEM -> {
                    val v = s[--sp]
                    val key = s[--sp]
                    s[sp] = null; s[sp + 1] = null
                    (s[sp - 1] as JSObject).createDataPropertyOrThrow(key!!, v)
                }
                Op.DEFINE_GETTER, Op.DEFINE_SETTER, Op.DEFINE_METHOD -> {
                    val op = code[opStart]
                    val enumerable = code[pc++] == 1
                    val fnv = s[--sp]
                    val key = s[--sp]
                    s[sp] = null; s[sp + 1] = null
                    Rt.defineMethod(s[sp - 1] as JSObject, key!!, fnv as JSFunction, op, enumerable)
                }
                Op.SPREAD_OBJECT -> s[sp - 1] = (k[code[pc++]] as SpreadSite).create(realm.objectPrototype, s[sp - 1])
                Op.COPY_DATA_PROPS -> {
                    val src = s[--sp]
                    s[sp] = null
                    (k[code[pc++]] as SpreadSite).add(s[sp - 1] as JSObject, src)
                }
                Op.COPY_DATA_PROPS_EXCL -> {
                    val n = code[pc++]
                    val excl = arrayOfNulls<Any?>(n)
                    repeat(n) { excl[it] = s[--sp]; s[sp] = null }
                    val src = s[--sp]
                    s[sp] = null
                    Rt.copyDataProperties(s[sp - 1] as JSObject, src, excl)
                }
                else -> {
                    rareOp(f, op, opStart)
                    return
                }
        }
        f.sp = sp
        f.pc = pc
    }

    /** Rarely executed instructions (class definition, generators, modules, disposal, ...). */
    @JvmStatic
    private fun rareOp(f: Frame, op: Int, opStart: Int) {
        val cb = f.code
        val code = cb.code
        val k = cb.constants
        val s = f.slots
        val realm = f.realm
        val strict = cb.flags and CodeBlock.STRICT != 0 || cb.strictAt(opStart)
        var sp = f.sp
        var pc = opStart + 1
        when (op) {
                Op.SET_PROTO -> {
                    val v = s[--sp]
                    s[sp] = null
                    if (v is JSObject || v === Null) (s[sp - 1] as JSObject).setPrototypeOf(v as? JSObject)
                }
                Op.SET_FUNCTION_NAME -> {
                    val pk = code[pc++]
                    Rt.setFunctionName(s[sp - 1] as JSObject, s[sp - 2]!!, if (pk >= 0) k[pk] as String else null)
                }
                Op.MAKE_METHOD -> {
                    val t = k[code[pc++]] as CodeBlock
                    val home = s[code[pc++]] as JSObject
                    s[sp++] = Rt.makeClosure(realm, t, f.env, home)
                }
                Op.MAKE_CLASS -> {
                    val t = k[code[pc++]] as CodeBlock
                    val flags = code[pc++]
                    var name: Any? = null
                    var heritage: Any? = NotFound
                    if (flags and 2 != 0) { name = s[--sp]; s[sp] = null }
                    if (flags and 1 != 0) { heritage = s[--sp]; s[sp] = null }
                    val pair = Rt.makeClass(realm, t, f.env, heritage, name)
                    s[sp++] = pair[0]
                    s[sp++] = pair[1]
                }
                Op.NEW_PRIVATE_NAME -> s[sp++] = PrivateName(k[code[pc++]] as String)
                Op.ADD_FIELD -> {
                    val init = s[--sp]
                    val key = s[--sp]
                    val ctor = s[--sp] as JSClosure
                    s[sp] = null; s[sp + 1] = null; s[sp + 2] = null
                    var fl = ctor.fields
                    if (fl == null) { fl = ArrayList(); ctor.fields = fl }
                    fl.add(FieldRecord(key!!, init))
                    ctor.instancePlan = null
                }
                Op.ADD_PRIVATE_METHOD -> {
                    val kind = code[pc++]
                    val fnv = s[--sp]
                    val pn = s[--sp] as PrivateName
                    val ctor = s[--sp] as JSClosure
                    s[sp] = null; s[sp + 1] = null; s[sp + 2] = null
                    PrivateElements.declare(ctor, pn, fnv, kind)
                }
                Op.STATIC_PRIVATE_METHOD -> {
                    val kind = code[pc++]
                    val fnv = s[--sp]
                    val pn = s[--sp] as PrivateName
                    val ctor = s[--sp] as JSObject
                    s[sp] = null; s[sp + 1] = null; s[sp + 2] = null
                    PrivateElements.define(ctor, pn, fnv, kind)
                }
                Op.RUN_FIELD -> {
                    val fnv = s[--sp]
                    val key = s[--sp]
                    val obj = s[--sp] as JSObject
                    s[sp] = null; s[sp + 1] = null; s[sp + 2] = null
                    f.pc = opStart
                    Rt.defineField(obj, FieldRecord(key!!, fnv))
                }
                Op.GET_ITERATOR -> s[sp - 1] = iterator(cb, opStart, realm, s[sp - 1])
                Op.GET_ASYNC_ITERATOR -> s[sp - 1] = Iteration.getIterator(realm, s[sp - 1], true)
                Op.ITER_STEP_U -> {
                    val rec = s[code[pc++]] as IteratorRecord
                    if (rec.done) s[sp++] = Undefined
                    else {
                        val v = Iteration.stepInLoop(rec)
                        s[sp++] = if (v === NotFound) Undefined else v
                    }
                    cb.profile?.record(opStart, s[sp - 1])
                }
                Op.ITER_REST -> s[sp++] = Iteration.rest(realm, s[code[pc++]] as IteratorRecord)
                Op.ITER_CLOSE -> Iteration.closeNormal(s[code[pc++]] as IteratorRecord)
                Op.ITER_CLOSE_THROW -> Iteration.closeOnThrow(s[code[pc++]] as IteratorRecord)
                Op.ITER_NEXT_CALL -> s[sp++] = Iteration.callNext(s[code[pc++]] as IteratorRecord, Undefined)
                Op.ITER_RESULT_STEP -> {
                    val rec = s[code[pc++]] as IteratorRecord
                    val t = code[pc++]
                    val r = s[--sp]
                    s[sp] = null
                    if (r !is JSObject) {
                        rec.done = true
                        throw JSException.typeError("Iterator result ${Ops.toDisplayString(r)} is not an object")
                    }
                    if (Iteration.complete(rec, r)) {
                        rec.done = true
                        pc = t
                    } else s[sp++] = Iteration.value(rec, r)
                }
                Op.ASYNC_ITER_CLOSE -> {
                    val rec = s[code[pc++]] as IteratorRecord
                    val mode = code[pc++]
                    val t = code[pc++]
                    val r = Iteration.asyncCloseCall(rec, mode == 1)
                    if (r === NotFound) pc = t else s[sp++] = r
                }
                Op.FOR_IN_START -> s[sp - 1] = ForInIterator.of(s[sp - 1], realm)
                Op.RESUME_DISPATCH -> {
                    val t = code[pc++]
                    when (f.resumeMode) {
                        Frame.MODE_THROW -> {
                            f.resumeMode = Frame.MODE_NEXT
                            val v = s[--sp]
                            s[sp] = null
                            throw JSException(v)
                        }
                        Frame.MODE_RETURN -> {
                            f.resumeMode = Frame.MODE_NEXT
                            pc = t
                        }
                    }
                }
                Op.RESUME_MODE -> {
                    s[sp++] = Ops.num(f.resumeMode)
                    f.resumeMode = Frame.MODE_NEXT
                }
                Op.YSTAR -> {
                    val rec = s[code[pc++]] as IteratorRecord
                    val modeReg = code[pc++]
                    val t = code[pc++]
                    val received = s[sp - 1]
                    val mode = (s[modeReg] as Double).toInt()
                    val r = Iteration.yieldStarStep(rec, received, mode)
                    if (r is Iteration.YStarDone) {
                        s[modeReg] = Ops.num(if (r.isReturn) 2 else 0)
                        s[sp - 1] = r.value
                        pc = t
                    } else s[sp - 1] = r
                }
                Op.YSTAR_ASYNC_CALL -> {
                    val rec = s[code[pc++]] as IteratorRecord
                    val modeReg = code[pc++]
                    val t = code[pc++]
                    val received = s[sp - 1]
                    val mode = (s[modeReg] as Double).toInt()
                    val r = Iteration.yieldStarAsyncCall(rec, received, mode)
                    if (r is Iteration.YStarDone) {
                        s[modeReg] = Ops.num(if (r.isReturn) 2 else 3)
                        s[sp - 1] = r.value
                        pc = t
                    } else s[sp - 1] = r
                }
                Op.YSTAR_ASYNC_RESULT -> {
                    val rec = s[code[pc++]] as IteratorRecord
                    val modeReg = code[pc++]
                    val t = code[pc++]
                    val r = s[sp - 1]
                    val mode = (s[modeReg] as Double).toInt()
                    if (r !is JSObject) throw JSException.typeError("Iterator result ${Ops.toDisplayString(r)} is not an object")
                    if (Iteration.complete(rec, r)) {
                        s[sp - 1] = Iteration.value(rec, r)
                        s[modeReg] = Ops.num(if (mode == 2) 2 else 0)
                        pc = t
                    } else s[sp - 1] = Iteration.value(rec, r)
                }
                Op.DEBUGGER -> realm.agent.onDebugger(f)
                Op.TEMPLATE_OBJECT -> s[sp++] = Rt.templateObject(realm, k[code[pc++]] as dev.mooner.neonjs.compiler.TemplateSite)
                Op.NEW_REGEXP -> s[sp++] = Rt.newRegExp(realm, k[code[pc++]] as dev.mooner.neonjs.compiler.RegExpSite)
                Op.IMPORT_META -> s[sp++] = Rt.importMeta(f)
                Op.CLASS_DEF_NEW -> {
                    val p = s[--sp]
                    s[sp] = null
                    s[sp - 1] = Decorators.newClassDef(s[sp - 1], p)
                }
                Op.CLASS_ELEMENT -> {
                    val flags = code[pc++]
                    val fn = s[--sp]
                    val key = s[--sp]
                    val decs = s[--sp]
                    val def = s[--sp]
                    s[sp] = null; s[sp + 1] = null; s[sp + 2] = null; s[sp + 3] = null
                    Decorators.addElement(def, decs, key, fn, flags)
                }
                Op.CLASS_FINISH -> {
                    val def = s[--sp]
                    s[sp] = null
                    Decorators.finish(def)
                }
                Op.CLASS_DECORATE -> {
                    val decs = s[--sp]
                    s[sp] = null
                    s[sp - 1] = Decorators.decorateClass(s[sp - 1], decs)
                }
                Op.CLASS_STATIC_INIT -> {
                    val def = s[--sp]
                    s[sp] = null
                    Decorators.staticInit(def)
                }
                Op.DYNAMIC_IMPORT_PHASE -> {
                    val phase = k[code[pc++]] as String
                    val opts = s[--sp]
                    s[sp] = null
                    s[sp - 1] = Modules.dynamicImport(f, s[sp - 1], opts, phase)
                }
                Op.DYNAMIC_IMPORT -> {
                    val opts = s[--sp]
                    s[sp] = null
                    s[sp - 1] = Rt.dynamicImport(f, s[sp - 1], opts)
                }
                Op.DECLARE_GLOBALS, Op.DECLARE_EVAL -> {
                    val op = code[opStart]
                    val info = k[code[pc++]] as dev.mooner.neonjs.compiler.DeclInfo
                    val n = code[pc++]
                    val fns = arrayOfNulls<Any?>(n)
                    for (i in n - 1 downTo 0) { fns[i] = s[--sp]; s[sp] = null }
                    f.pc = opStart
                    if (op == Op.DECLARE_GLOBALS) Rt.declareGlobals(realm, info, fns)
                    else Rt.declareEval(f, info, fns)
                }
                Op.DERIVED_RETURN -> {
                    val thisV = s[--sp]
                    s[sp] = null
                    s[sp - 1] = derivedReturn(s[sp - 1], thisV)
                }
                Op.RESOLVE_NAME -> {
                    val name = k[code[pc++]] as String
                    s[sp++] = Names.resolve(f.env, name) ?: NameRef(null, name, -1, strict)
                }
                Op.GET_REF -> {
                    val ref = s[sp - 1] as NameRef
                    s[sp - 1] = Names.getValue(if (ref.env == null) null else ref, ref.name, strict, false)
                }
                Op.PUT_REF -> {
                    val v = s[--sp]
                    s[sp] = null
                    val ref = s[sp - 1] as NameRef
                    Names.putValue(if (ref.env == null) null else ref, ref.name, v, strict, realm.globalEnv)
                    s[sp - 1] = v
                }
                Op.ADD_DISPOSABLE -> {
                    val hint = code[pc++]
                    val cap = s[--sp]
                    val v = s[--sp]
                    s[sp] = null; s[sp + 1] = null
                    Disposal.add(realm, cap, v, hint)
                }
                Op.DISPOSE_NEW -> s[sp++] = Disposal.newCapability()
                Op.DISPOSE_SYNC -> {
                    val value = s[--sp]
                    val kind = s[--sp]
                    val cap = s[--sp]
                    s[sp] = null; s[sp + 1] = null; s[sp + 2] = null
                    Disposal.disposeSync(realm, cap, kind, value)
                }
                Op.DISPOSE_BEGIN -> {
                    val value = s[--sp]
                    val kind = s[--sp]
                    s[sp] = null; s[sp + 1] = null
                    s[sp - 1] = Disposal.begin(realm, s[sp - 1], kind, value)
                }
                Op.DISPOSE_STEP -> {
                    val d = s[sp - 1]
                    val more = Disposal.step(d)
                    s[sp - 1] = if (more) Disposal.awaitValue(d) else Undefined
                    s[sp++] = more
                }
                Op.DISPOSE_AWAITED -> {
                    val mode = s[--sp]
                    val d = s[--sp]
                    val result = s[--sp]
                    s[sp] = null; s[sp + 1] = null; s[sp + 2] = null
                    Disposal.awaited(result, d, mode)
                }
                Op.DISPOSE_END -> {
                    val d = s[--sp]
                    s[sp] = null
                    Disposal.end(d)
                }
                else -> throw IllegalStateException("bad opcode $op at $opStart")
        }
        f.sp = sp
        f.pc = pc
    }

    private fun tdzError(name: String) = JSException.referenceError(
        if (name == "this") "Must call super constructor in derived class before accessing 'this' or returning from derived constructor"
        else "Cannot access '$name' before initialization"
    )
}
