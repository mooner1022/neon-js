package dev.mooner.neonjs.parser

/** Binding kinds used for early-error redeclaration checks. */
internal enum class Bind { NONE, VAR, LEXICAL, FUNCTION, SIMPLE_CATCH, OUTSIDE }

internal const val MAX_SCOPE_DEPTH = 1500
internal const val SCOPE_TOP = 1
internal const val SCOPE_FUNCTION = 2
internal const val SCOPE_ASYNC = 4
internal const val SCOPE_GENERATOR = 8
internal const val SCOPE_ARROW = 16
internal const val SCOPE_SIMPLE_CATCH = 32
internal const val SCOPE_SUPER = 64
internal const val SCOPE_DIRECT_SUPER = 128
internal const val SCOPE_CLASS_STATIC_BLOCK = 256
internal const val SCOPE_CLASS_FIELD_INIT = 512
internal const val SCOPE_VAR = SCOPE_TOP or SCOPE_FUNCTION or SCOPE_CLASS_STATIC_BLOCK

internal class PScope(val flags: Int) {
    val vars = HashSet<String>()
    /** Names declared lexically, as counts: the recovery mode undoes one declaration at a time (a name may be declared twice there). */
    val lexical = NameCounts()
    val functions = HashSet<String>()
    /** First name declared via simple catch param (for Annex B var redeclaration). */
    var catchParam: String? = null
    var inClassFieldInit = false
}

/** A multiset of names, with constant-time lookups (a list's made a scope of n declarations quadratic to parse). */
internal class NameCounts {
    private val counts = HashMap<String, Int>()

    fun contains(name: String) = counts.containsKey(name)

    fun add(name: String) {
        counts.merge(name, 1, Int::plus)
    }

    /** Removes one declaration of [name]. */
    fun removeOne(name: String) {
        val n = counts[name] ?: return
        if (n == 1) counts.remove(name) else counts[name] = n - 1
    }
}

/**
 * The labels around a statement. Consecutive labels of one statement (`a: b: for …`) share their [Target], which the
 * next label of the chain updates once. [loopBelow] and [breakableBelow] say whether an unlabelled loop (or switch) is
 * here or below, so that an unlabelled break or continue looks only at the top.
 */
internal class Label(val name: String?, val target: Target, val loopBelow: Boolean, val breakableBelow: Boolean) {
    class Target(var kind: Int /* 0 = other, 1 = loop, 2 = switch */, var statementStart: Int)

    val kind get() = target.kind
}

/** The label stack of a function body, with its named labels in a map (a scan of the stack made nested labels quadratic). */
internal class LabelStack {
    private val list = ArrayList<Label>()
    private val named = HashMap<String, Label>()

    val size get() = list.size

    fun top(): Label? = list.lastOrNull()

    fun named(name: String): Label? = named[name]

    fun push(name: String?, target: Label.Target) {
        val top = list.lastOrNull()
        val unlabelled = name == null
        val loop = (top?.loopBelow ?: false) || (unlabelled && target.kind == 1)
        val breakable = (top?.breakableBelow ?: false) || (unlabelled && (target.kind == 1 || target.kind == 2))
        val l = Label(name, target, loop, breakable)
        list.add(l)
        if (name != null) named[name] = l
    }

    fun pop() {
        val l = list.removeAt(list.size - 1)
        if (l.name != null) named.remove(l.name)
    }
}

internal class PrivateNameScope(val parent: PrivateNameScope?) {
    /** name -> kind string: "field", "method", "get", "set", "accessor"; with static prefix "s" */
    val declared = HashMap<String, String>()
    val used = ArrayList<PrivateIdentifier>()
}

/** Destructuring error tracking for cover grammars. Positions are -1 when unset. */
internal class DestructuringErrors {
    var shorthandAssign = -1
    var trailingComma = -1
    var doubleProto = -1
}

/** Options for parsing. */
class ParseOptions(
    val isModule: Boolean = false,
    val strict: Boolean = false,
    /** Parsing code for a direct/indirect eval or Function constructor; enables context-dependent constructs. */
    val allowReturnOutsideFunction: Boolean = false,
    val allowNewTarget: Boolean = false,
    val allowSuperProperty: Boolean = false,
    val allowSuperCall: Boolean = false,
    val allowArguments: Boolean = true,
    /** In a class field initializer context (eval inside field initializer). */
    val inClassFieldInit: Boolean = false,
    /** Private names visible from the enclosing class(es) (direct eval inside class bodies). */
    val privateNames: Set<String> = emptySet(),
    val sourceName: String? = null,
    /** Allow top-level await in scripts (REPL convenience). */
    val topLevelAwait: Boolean = false,
    /** Allow html-like comments (Annex B). */
    val annexB: Boolean = true,
)

internal abstract class ParserBase(val src: String, val options: ParseOptions) {
    val lex = Lexer(src, options.sourceName, options.isModule)
    val inModule = options.isModule
    var strict = options.strict || options.isModule

    val scopeStack = ArrayList<PScope>()
    var labels = LabelStack()
    var privateNames: PrivateNameScope? = null

    /** Positions of yield/await expressions and 'await' identifiers (for arrow param validation). */
    var yieldPos = -1
    var awaitPos = -1
    var awaitIdentPos = -1

    /** Set when a direct eval call is parsed inside the current function. */
    val functionStack = ArrayList<FunctionInfo>()

    class FunctionInfo(val node: Node?) {
        var hasDirectEval = false
        var usesArguments = false
        var usesThis = false
        var usesSuperProperty = false
        var usesSuperCall = false
        var usesNewTarget = false
        var containsEval = false
    }

    val type: T get() = lex.type
    val value: Any? get() = lex.value

    fun next() {
        lex.next()
    }

    /**
     * An early error: a rule broken where the syntax around it is intact (a name declared twice, an invalid assignment
     * target, a reserved word). The engine throws it here; nothing after the call runs. The linter's recovery mode
     * records it and goes on, so the code after a call must leave the parser in a state it can go on from.
     */
    open fun raise(pos: Int, msg: String) {
        lex.error(msg, pos)
    }

    /**
     * A syntax error the parse cannot go on from where it is (a token missing or out of place): thrown in every mode
     * (the recovery mode records it first, and goes on from the statement's end).
     */
    open fun fail(pos: Int, msg: String): Nothing = lex.error(msg, pos)

    fun unexpected(pos: Int = lex.start): Nothing = fail(pos, unexpectedMessage(pos))

    /** What [unexpected] says of the current token at [pos]. */
    fun unexpectedMessage(pos: Int = lex.start): String {
        if (lex.type == T.EOF && pos == lex.start) return "Unexpected end of input"
        val tokText = when (lex.type) {
            T.NAME -> "identifier '${lex.value}'"
            T.STRING -> "string"
            T.NUM -> "number"
            T.EOF -> "end of input"
            else -> "token '${lex.type.text}'"
        }
        return "Unexpected $tokText"
    }

    fun eat(t: T): Boolean {
        if (lex.type == t) { next(); return true }
        return false
    }

    fun expect(t: T) {
        if (!eat(t)) expectFailed(t)
    }

    /**
     * [t] is not the current token. The engine throws; the recovery mode may record that and go on as if it were there,
     * where the current token can follow it.
     */
    open fun expectFailed(t: T) {
        if (lex.type == T.EOF) fail(lex.start, "Unexpected end of input")
        fail(lex.start, "Expected '${t.text}' but found ${describeToken()}")
    }

    fun describeToken(): String = when (lex.type) {
        T.NAME -> "'${lex.value}'"
        T.EOF -> "end of input"
        T.STRING -> "string"
        T.NUM -> "number"
        else -> "'${lex.type.text}'"
    }

    /** Is the current token the (unescaped) contextual keyword [name]? */
    fun isContextual(name: String): Boolean = lex.type == T.NAME && lex.value == name && !lex.escaped

    fun eatContextual(name: String): Boolean {
        if (isContextual(name)) { next(); return true }
        return false
    }

    fun expectContextual(name: String) {
        if (!eatContextual(name)) unexpected()
    }

    /** Current token is a keyword [kw] (identifiers with escapes are never keywords). */
    fun isKw(kw: String): Boolean = lex.type == T.NAME && lex.value == kw && !lex.escaped

    fun eatKw(kw: String): Boolean {
        if (isKw(kw)) {
            next(); return true
        }
        return false
    }

    fun expectKw(kw: String) {
        if (!eatKw(kw)) fail(lex.start, "Expected '$kw' but found ${describeToken()}")
    }

    fun canInsertSemicolon(): Boolean = lex.type == T.EOF || lex.type == T.RBRACE || lex.nlBefore

    fun semicolon() {
        if (!eat(T.SEMI) && !canInsertSemicolon()) semicolonFailed()
    }

    /**
     * A statement ends with no `;` and none can be inserted. The engine throws; the recovery mode may record that and go
     * on as if there were one, where the current token can begin a statement.
     */
    open fun semicolonFailed() {
        unexpected()
    }

    fun isLineTerminatorBefore(): Boolean = lex.nlBefore

    /** Peek at the next token type and value without consuming. */
    inline fun <R> lookahead(f: () -> R): R {
        val s = lex.save()
        try {
            next()
            return f()
        } finally {
            lex.restore(s)
        }
    }

    fun <N : Node> finish(node: N, start: Int, line: Int, col: Int): N {
        node.start = start
        node.end = lex.prevEnd
        node.line = line
        node.col = col
        return node
    }

    fun <N : Node> finishAt(node: N, startNode: Node): N {
        node.start = startNode.start
        node.end = lex.prevEnd
        node.line = startNode.line
        node.col = startNode.col
        return node
    }

    // ------------------------------------------------------------ scopes

    fun enterScope(flags: Int) {
        // A bound on nesting: declaring a `var` and resolving a name walk the scopes around them, so source nested
        // n deep with m names costs n * m steps before any limit of the sandbox applies (20,000 blocks around 900,000
        // references, 2 MB of source, did not end in two minutes).
        if (scopeStack.size >= MAX_SCOPE_DEPTH) lex.error("Scopes nested too deeply", lex.pos)
        scopeStack.add(PScope(flags))
    }

    fun exitScope() {
        scopeStack.removeAt(scopeStack.size - 1)
    }

    val currentScope: PScope get() = scopeStack[scopeStack.size - 1]

    fun currentVarScope(): PScope {
        for (i in scopeStack.indices.reversed()) {
            val s = scopeStack[i]
            if (s.flags and SCOPE_VAR != 0) return s
        }
        throw IllegalStateException()
    }

    /** Nearest scope that provides `this` (non-arrow function, class field init, static block or top). */
    fun currentThisScope(): PScope {
        for (i in scopeStack.indices.reversed()) {
            val s = scopeStack[i]
            if (s.flags and SCOPE_VAR != 0 && s.flags and SCOPE_ARROW == 0) return s
        }
        throw IllegalStateException()
    }

    val inFunction: Boolean get() = currentVarScope().flags and SCOPE_FUNCTION != 0 || (scopeStack.size > 0 && functionStack.size > 1)

    val inGenerator: Boolean
        get() {
            val s = currentVarScope()
            return s.flags and SCOPE_GENERATOR != 0 && !s.inClassFieldInit
        }

    val inAsync: Boolean
        get() {
            val s = currentVarScope()
            if (s.inClassFieldInit) return false
            if (s.flags and SCOPE_TOP != 0) return (inModule || options.topLevelAwait)
            return s.flags and SCOPE_ASYNC != 0
        }

    /**
     * True when `await` is reserved here as an identifier (async function, module, static block). A class field
     * initializer is parsed with [~Await] whatever its context, so `await` is an identifier there in scripts.
     */
    val awaitReserved: Boolean
        get() {
            if (inModule) return true
            for (i in scopeStack.indices.reversed()) {
                val s = scopeStack[i]
                if (s.flags and SCOPE_CLASS_STATIC_BLOCK != 0) return true
                if (s.flags and SCOPE_VAR != 0) {
                    if (s.inClassFieldInit) return false
                    if (s.flags and SCOPE_ASYNC != 0) return true
                    if (s.flags and SCOPE_TOP != 0) return options.topLevelAwait
                    return false
                }
            }
            return false
        }

    val inStaticBlock: Boolean
        get() {
            for (i in scopeStack.indices.reversed()) {
                val s = scopeStack[i]
                if (s.flags and SCOPE_CLASS_STATIC_BLOCK != 0) return true
                if (s.flags and SCOPE_VAR != 0) return false
            }
            return false
        }

    val inClassFieldInit: Boolean
        get() {
            for (i in scopeStack.indices.reversed()) {
                val s = scopeStack[i]
                if (s.inClassFieldInit) return true
                if (s.flags and SCOPE_VAR != 0 && s.flags and SCOPE_ARROW == 0) return false
            }
            return false
        }

    val allowSuperProperty: Boolean
        get() {
            val s = currentThisScope()
            if (s.inClassFieldInit) return true
            if (s.flags and SCOPE_TOP != 0) return options.allowSuperProperty
            return s.flags and SCOPE_SUPER != 0 || s.flags and SCOPE_CLASS_STATIC_BLOCK != 0
        }

    val allowSuperCall: Boolean
        get() {
            val s = currentThisScope()
            if (s.inClassFieldInit) return false
            if (s.flags and SCOPE_TOP != 0) return options.allowSuperCall
            return s.flags and SCOPE_DIRECT_SUPER != 0
        }

    val allowNewTarget: Boolean
        get() {
            val s = currentThisScope()
            if (s.flags and SCOPE_TOP != 0) return options.allowNewTarget
            return true
        }

    val allowArguments: Boolean
        get() {
            for (i in scopeStack.indices.reversed()) {
                val s = scopeStack[i]
                if (s.inClassFieldInit) return false
                if (s.flags and SCOPE_CLASS_STATIC_BLOCK != 0) return false
                if (s.flags and SCOPE_VAR != 0 && s.flags and SCOPE_ARROW == 0) {
                    if (s.flags and SCOPE_TOP != 0) return options.allowArguments && !options.inClassFieldInit
                    return true
                }
            }
            return true
        }

    fun treatFunctionsAsVarInScope(s: PScope): Boolean =
        s.flags and SCOPE_FUNCTION != 0 || (!inModule && s.flags and SCOPE_TOP != 0) || s.flags and SCOPE_CLASS_STATIC_BLOCK != 0

    /** (Open for the recovery mode, which keeps what each statement declared, to undo it when the statement fails.) */
    open fun declareName(name: String, bind: Bind, pos: Int, fromForOf: Boolean = false) {
        var redeclared = false
        when (bind) {
            Bind.LEXICAL -> {
                val s = currentScope
                redeclared = s.lexical.contains(name) || s.functions.contains(name) || s.vars.contains(name)
                s.lexical.add(name)
            }
            Bind.SIMPLE_CATCH -> {
                val s = currentScope
                s.lexical.add(name)
                s.catchParam = name
            }
            Bind.FUNCTION -> {
                val s = currentScope
                redeclared = if (treatFunctionsAsVarInScope(s)) s.lexical.contains(name)
                else s.lexical.contains(name) || s.vars.contains(name)
                s.functions.add(name)
            }
            Bind.VAR -> {
                for (i in scopeStack.indices.reversed()) {
                    val s = scopeStack[i]
                    if ((s.lexical.contains(name) && !(s.flags and SCOPE_SIMPLE_CATCH != 0 && s.catchParam == name)) ||
                        (!treatFunctionsAsVarInScope(s) && s.functions.contains(name))
                    ) {
                        redeclared = true
                        break
                    }
                    s.vars.add(name)
                    if (s.flags and SCOPE_VAR != 0) break
                }
            }
            else -> {}
        }
        if (redeclared) raise(pos, "Identifier '$name' has already been declared")
    }

    // ------------------------------------------------------------ reserved words

    companion object {
        val keywords = hashSetOf(
            "break", "case", "catch", "class", "const", "continue", "debugger", "default", "delete", "do", "else",
            "enum", "export", "extends", "false", "finally", "for", "function", "if", "import", "in", "instanceof",
            "new", "null", "return", "super", "switch", "this", "throw", "true", "try", "typeof", "var", "void",
            "while", "with",
        )
        val strictReserved = hashSetOf(
            "implements", "interface", "let", "package", "private", "protected", "public", "static", "yield",
        )
    }

    fun isReservedWord(name: String): Boolean = keywords.contains(name)

    /** Validates an identifier used as IdentifierReference / BindingIdentifier / LabelIdentifier. */
    fun checkUnreserved(name: String, pos: Int, isBinding: Boolean = false) {
        if (inGenerator && name == "yield") raise(pos, "Cannot use 'yield' as identifier inside a generator")
        if (name == "await") {
            if (inAsync || awaitReserved) raise(pos, "Cannot use 'await' as identifier inside an async function or module")
        }
        if (name == "arguments" && !isBinding) {
            if (!allowArguments) raise(pos, "'arguments' is not allowed in class field initializer or static initialization block")
        }
        // (the names first: inStaticBlock walks the scopes, which for every identifier made deep nesting quadratic)
        if ((name == "arguments" || name == "await") && inStaticBlock) raise(pos, "Cannot use '$name' in class static initialization block")
        if (keywords.contains(name)) raise(pos, "Unexpected reserved word '$name'")
        if (strict && strictReserved.contains(name)) raise(pos, "Unexpected strict mode reserved word '$name'")
    }

    // ------------------------------------------------------------ labels

    fun withFreshLabels(): LabelStack {
        val old = labels
        labels = LabelStack()
        return old
    }

    // ------------------------------------------------------------ function info

    val currentFunctionInfo: FunctionInfo get() = functionStack[functionStack.size - 1]

    /** The nearest non-arrow function info (where `this`/`arguments` usage is recorded). */
    fun thisFunctionInfo(): FunctionInfo = functionStack[functionStack.size - 1]
}
