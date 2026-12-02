package dev.mooner.neonjs.runtime

enum class ErrorKind(val jsName: String) {
    ERROR("Error"), EVAL("EvalError"), RANGE("RangeError"), REFERENCE("ReferenceError"), SYNTAX("SyntaxError"),
    TYPE("TypeError"), URI("URIError"), AGGREGATE("AggregateError"), SUPPRESSED("SuppressedError"),
}

/** A thrown JS value. Stack traces of the Kotlin exception are disabled for performance. */
class JSException(@JvmField val value: Any?) : RuntimeException(null, null, false, false) {
    /**
     * Where a value that is no error object was thrown (Rt.attachStack, at the first frame it leaves): an error object
     * keeps its own (JSErrorObject.location).
     */
    @JvmField var location: SourceLocation? = null

    override val message: String get() = describe()

    fun describe(): String {
        val v = value
        if (v is JSObject) {
            try {
                val name = v.get("name", v)
                val msg = v.get("message", v)
                val n = if (name === Undefined) "Error" else display(name)
                val m = if (msg === Undefined) "" else display(msg)
                return if (m.isEmpty()) n else if (n.isEmpty()) m else "$n: $m"
            } catch (_: Throwable) {
                return "[object]"
            }
        }
        return try { display(v) } catch (_: Throwable) { "<value>" }
    }

    /** (made outside the evaluation's limits, by the host: a huge BigInt shown by its size, not millions of digits) */
    private fun display(x: Any?): String =
        if (x is java.math.BigInteger && x.bitLength() > 1024) Ops.describeBigInt(x) else Ops.toDisplayString(x)

    /** JS stack trace string if the thrown value is an error object with a captured stack. */
    val jsStack: String?
        get() {
            val v = value
            if (v is JSErrorObject) return v.stackTrace
            return null
        }

    companion object {
        @JvmStatic
        fun create(kind: ErrorKind, message: String): JSException {
            val realm = Agent.currentRealmOrNull() ?: return JSException("${kind.jsName}: $message")
            val e = realm.newError(kind, message)
            realm.agent.topFrame?.let { top ->
                e.capturedAt = java.lang.ref.WeakReference(top)
                e.capturedPc = top.pc
                e.capturedActivation = top.activation
            }
            return JSException(e)
        }

        @JvmStatic fun typeError(message: String) = create(ErrorKind.TYPE, message)
        @JvmStatic fun rangeError(message: String) = create(ErrorKind.RANGE, message)
        @JvmStatic fun referenceError(message: String) = create(ErrorKind.REFERENCE, message)
        @JvmStatic fun syntaxError(message: String) = create(ErrorKind.SYNTAX, message)
        @JvmStatic fun uriError(message: String) = create(ErrorKind.URI, message)
        @JvmStatic fun rangeErrorNoRealm(message: String) = create(ErrorKind.RANGE, message)
    }
}

/** A position in a script: its source name, and 1-based line and column. */
class SourceLocation(@JvmField val sourceName: String?, @JvmField val line: Int, @JvmField val column: Int)

/** Ordinary object with an `[[ErrorData]]` internal slot. */
open class JSErrorObject(proto: JSObject?) : JSObject(proto) {
    override val className: String get() = "Error"
    /**
     * Captured JS stack trace (without the "Name: message" header): made from [pendingStack] when first read. A write
     * replaces both.
     */
    var stackTrace: String? = null
        get() {
            val p = pendingStack
            if (p != null) {
                pendingStack = null
                field = p.format()
            }
            return field
        }
        set(value) {
            pendingStack = null
            field = value
        }
    /** The frames of a stack captured but not yet made text ([stackTrace]). */
    @JvmField var pendingStack: CapturedStack? = null
    /**
     * The host exception a HostError stands for, for the host (NeonException's cause) and the engine. Not a property:
     * under a symbol it was found with Object.getOwnPropertySymbols, and the object behind it, passed through a host
     * collection, came back with the exception's members whatever allowExceptionAccess said.
     */
    @JvmField var hostCause: Throwable? = null
    /** Whether a stack was captured (without making its text). */
    val hasStack: Boolean get() = pendingStack != null || stackTrace != null
    /**
     * For errors raised by the engine itself (not by `new Error`): the JS frame that was on top when the stack was
     * captured (weakly) and its pc then. That pc may lag behind the failing instruction, so the stack is captured again
     * with the exact pc when the exception passes through that frame still at that pc (Rt.attachStack).
     */
    @JvmField var capturedAt: java.lang.ref.WeakReference<Any>? = null
    @JvmField var capturedPc: Int = -1
    /** The frame's activation then (Frame.activation: a frame of a returned call serves another later). */
    @JvmField var capturedActivation: Int = 0
    /**
     * Where the error arose: the first frame of its stack with a position (Agent.captureStack), or for a syntax error,
     * the position in the source parsed (Evaluator.syntaxError). Null when unknown.
     */
    @JvmField var location: SourceLocation? = null
    /** Name and message kept in internal slots (DOMException) rather than in "name" / "message" data properties. */
    open val slotName: String? get() = null
    open val slotMessage: String? get() = null
}

// TerminationException and its subclasses: VmAgent.kt (the core's)

/**
 * The frames of a JS stack, as Agent.captureStack records them: for each, the function (a JSClosure, or the code
 * block's name where the frame has no function) and the code block and pc it was at. Made text by [format].
 */
class CapturedStack {
    private var names = arrayOfNulls<Any>(8)
    private var codes = arrayOfNulls<dev.mooner.neonjs.compiler.CodeBlock>(8)
    private var pcs = IntArray(8)
    private var size = 0

    fun add(name: Any, code: dev.mooner.neonjs.compiler.CodeBlock, pc: Int) {
        if (size == pcs.size) {
            names = names.copyOf(size * 2)
            codes = codes.copyOf(size * 2)
            pcs = pcs.copyOf(size * 2)
        }
        names[size] = name
        codes[size] = code
        pcs[size] = pc
        size++
    }

    /** The position of the first frame that has one (the error's location), or null. */
    fun firstLocation(): SourceLocation? {
        for (i in 0 until size) {
            val code = codes[i]!!
            val src = code.source ?: continue
            val pos = code.positionAt(pcs[i])
            if (pos < 0) continue
            val (l, c) = src.lineCol(pos)
            return SourceLocation(src.name, l, c)
        }
        return null
    }

    fun format(): String {
        val sb = StringBuilder()
        for (i in 0 until size) {
            val n = names[i]
            // (a function's name is any string a script gives it: 50 frames of a long one made a text past every limit)
            val name = (if (n is dev.mooner.neonjs.vm.JSClosure) n.debugName().ifEmpty { "<anonymous>" } else n.toString()).let { if (it.length > 200) it.substring(0, 200) + "…" else it }
            val code = codes[i]!!
            val pos = code.positionAt(pcs[i])
            val src = code.source
            sb.append("    at ").append(name)
            if (src != null && pos >= 0) {
                val (l, c) = src.lineCol(pos)
                sb.append(" (").append(src.name.let { if (it.length > 500) it.substring(0, 500) + "…" else it }).append(':').append(l).append(':').append(c).append(')')
            }
            sb.append('\n')
        }
        return sb.toString().trimEnd()
    }
}
