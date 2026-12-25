package dev.mooner.neonjs.builtins

import dev.mooner.neonjs.compiler.RegExpSite
import dev.mooner.neonjs.regexp.RegExpEngine
import dev.mooner.neonjs.regexp.RegExpJit
import dev.mooner.neonjs.regexp.RegExpMatcher
import dev.mooner.neonjs.regexp.RegExpProgram
import dev.mooner.neonjs.regexp.RegExpProgram.Companion.FLAG_DOTALL
import dev.mooner.neonjs.regexp.RegExpProgram.Companion.FLAG_GLOBAL
import dev.mooner.neonjs.regexp.RegExpProgram.Companion.FLAG_IGNORECASE
import dev.mooner.neonjs.regexp.RegExpProgram.Companion.FLAG_INDICES
import dev.mooner.neonjs.regexp.RegExpProgram.Companion.FLAG_MULTILINE
import dev.mooner.neonjs.regexp.RegExpProgram.Companion.FLAG_STICKY
import dev.mooner.neonjs.regexp.RegExpProgram.Companion.FLAG_UNICODE
import dev.mooner.neonjs.regexp.RegExpProgram.Companion.FLAG_UNICODE_SETS
import dev.mooner.neonjs.regexp.RegExpStackOverflowError
import dev.mooner.neonjs.regexp.RegExpSyntaxError
import dev.mooner.neonjs.runtime.*
import dev.mooner.neonjs.vm.*

/** RegExp instance: an ordinary object with the `[[OriginalSource]]`, `[[OriginalFlags]]` and `[[RegExpMatcher]]` slots. */
class JSRegExp(proto: JSObject?) : JSObject(proto) {
    @JvmField var originalSource: String = ""
    @JvmField var originalFlags: String = ""
    @JvmField var program: RegExpProgram? = null
    /** `[[Realm]]` (legacy RegExp features): the current realm when the object was allocated. */
    @JvmField var realm: Realm? = null
    /** `[[LegacyFeaturesEnabled]]`: allocated by the realm's own %RegExp% (not a subclass or a cross-realm newTarget). */
    @JvmField var legacyFeatures = false

    override val className: String get() = "RegExp"
}

/**
 * %RegExp.prototype%. It keeps the intrinsic values of the properties a regexp's flags, exec and Symbol methods are read
 * from, so that the builtins can tell when reading them would run no user code (RegExpBuiltins.pristine).
 */
internal class RegExpPrototype(proto: JSObject, @JvmField val realm: Realm) : JSObject(proto) {
    override val home: Realm get() = realm

    /** The intrinsic values of RegExpBuiltins.KEYS: an accessor's getter, a method's function. */
    @JvmField var originals: Array<Any?> = arrayOfNulls(0)
    /** %RegExp%[Symbol.species]'s intrinsic getter. */
    @JvmField var species: Any? = null
    /** The shape [keySlots] were found in (they are found again when this object's shape changes). */
    @JvmField var keyShape: Shape? = null
    @JvmField var keySlots = IntArray(0)
}

/**
 * The legacy static slots of a realm's %RegExp% (proposal-regexp-legacy-features): `[[RegExpInput]]`,
 * `[[RegExpLastMatch]]`, `[[RegExpParen1]]`-`[[RegExpParen9]]`, `[[RegExpLastParen]]`, `[[RegExpLeftContext]]` and
 * `[[RegExpRightContext]]`. The match slots are kept as positions into [subject] and only materialized by the accessors,
 * so a successful exec copies no substrings.
 */
internal class LegacyRegExpStatics {
    /** `[[RegExpInput]]`; null when empty (invalidated). */
    @JvmField var input: String? = ""
    /** Subject of the recorded match; null when the match slots are empty (invalidated). */
    @JvmField var subject: String? = ""
    /**
     * Start / end of the match (0, 1), of the first [captures] captures (2..19, -1 when unmatched) and of the last capture
     * (20, 21).
     */
    @JvmField val pos = IntArray(22).also { it.fill(-1); it[0] = 0; it[1] = 0 }
    /** The captures there are positions of, of the first 9. */
    @JvmField var captures = 0

    /** UpdateLegacyRegExpStaticProperties from the current match of [m] ([captures] = number of capture groups). */
    fun update(s: String, start: Int, end: Int, m: RegExpMatcher, captures: Int) {
        input = s
        subject = s
        pos[0] = start
        pos[1] = end
        val n = minOf(captures, 9)
        for (i in 1..n) {
            pos[2 * i] = m.start(i)
            pos[2 * i + 1] = m.end(i)
        }
        this.captures = n
        pos[20] = if (captures > 0) m.start(captures) else -1
        pos[21] = if (captures > 0) m.end(captures) else -1
    }

    /** UpdateLegacyRegExpStaticProperties for a match of the character at [at], without captures. */
    fun update(s: String, at: Int) {
        input = s
        subject = s
        pos[0] = at
        pos[1] = at + 1
        captures = 0
        pos[20] = -1
        pos[21] = -1
    }

    /** UpdateLegacyRegExpStaticProperties from the positions at [at] of [caps], as RegExpBuiltins.capturePositions leaves them. */
    fun update(s: String, caps: IntArray, at: Int, captures: Int) {
        input = s
        subject = s
        val n = minOf(captures, 9)
        System.arraycopy(caps, at, pos, 0, 2 * n + 2)
        this.captures = n
        pos[20] = if (captures > 0) caps[at + 2 * captures] else -1
        pos[21] = if (captures > 0) caps[at + 2 * captures + 1] else -1
    }

    /** InvalidateLegacyRegExpStaticProperties */
    fun invalidate() {
        input = null
        subject = null
    }

    /** Match slot [k] (0 = lastMatch, 1-9 = $1-$9, 10 = lastParen); "" for unmatched captures, null when empty. */
    fun slot(k: Int): String? {
        val s = subject ?: return null
        if (k in captures + 1..9) return ""
        val i = if (k == 10) 20 else 2 * k
        val a = pos[i]
        val b = pos[i + 1]
        return if (a < 0 || b < 0) "" else s.substring(a, b)
    }

    fun leftContext(): String? = subject?.substring(0, pos[0])
    fun rightContext(): String? = subject?.substring(pos[1])
}

/** %RegExpStringIteratorPrototype% instance (result of `RegExp.prototype[Symbol.matchAll]`). */
class RegExpStringIterator(
    proto: JSObject?,
    @JvmField val matcher: JSObject,
    @JvmField val string: String,
    @JvmField val global: Boolean,
    @JvmField val fullUnicode: Boolean,
) : JSObject(proto) {
    @JvmField var done = false
}

internal object RegExpBuiltins {
    private const val PROTO = "%RegExp.prototype%"
    private const val EXEC = "%RegExp.prototype.exec%"

    /** RegExp.prototype's properties [pristine] checks: the flags accessors (the first [ACCESSORS]), then methods. */
    private val KEYS: Array<Any> = arrayOf(
        "flags", "hasIndices", "global", "ignoreCase", "multiline", "dotAll", "unicode", "unicodeSets", "sticky",
        "exec", JSSymbol.match, JSSymbol.matchAll, JSSymbol.replace, JSSymbol.search, JSSymbol.split, "constructor",
    )
    private const val ACCESSORS = 9
    private const val EXEC_KEY = 9
    private const val CONSTRUCTOR = 15

    fun install(realm: Realm) {
        val proto = RegExpPrototype(realm.objectPrototype, realm)
        realm.intrinsics[PROTO] = proto
        val ctor = makeCtor(realm, "RegExp", 2, proto) { f, _, args, nt -> construct(f, args, nt) }
        realm.intrinsics["%RegExp%"] = ctor
        realm.global("RegExp", ctor)
        ctor.getter(realm, JSSymbol.species) { _, t, _, _ -> t }
        ctor.method(realm, "escape", 1) { f, _, args, _ ->
            val s = args.arg(0) as? CharSequence ?: typeErr("RegExp.escape requires a string argument")
            f.realm.agent.checkedString(escape(s.toString()))
        }

        val exec = proto.function(realm, "exec", 1) { f, t, args, _ ->
            val r = t as? JSRegExp ?: typeErr("RegExp.prototype.exec called on incompatible receiver ${Ops.describe(t)}")
            builtinExec(f.realm, r, Ops.toString(args.arg(0)))
        }
        exec.intrinsic = Direct.EXEC
        realm.intrinsics[EXEC] = exec
        proto.getter(realm, "dotAll") { f, t, _, _ -> flagGetter(f, t, FLAG_DOTALL, "dotAll") }
        proto.getter(realm, "flags") { _, t, _, _ ->
            val r = t as? JSObject ?: typeErr("RegExp.prototype.flags getter called on non-object ${Ops.describe(t)}")
            val sb = StringBuilder()
            if (Ops.toBoolean(r.get("hasIndices", r))) sb.append('d')
            if (Ops.toBoolean(r.get("global", r))) sb.append('g')
            if (Ops.toBoolean(r.get("ignoreCase", r))) sb.append('i')
            if (Ops.toBoolean(r.get("multiline", r))) sb.append('m')
            if (Ops.toBoolean(r.get("dotAll", r))) sb.append('s')
            if (Ops.toBoolean(r.get("unicode", r))) sb.append('u')
            if (Ops.toBoolean(r.get("unicodeSets", r))) sb.append('v')
            if (Ops.toBoolean(r.get("sticky", r))) sb.append('y')
            sb.toString()
        }
        proto.getter(realm, "global") { f, t, _, _ -> flagGetter(f, t, FLAG_GLOBAL, "global") }
        proto.getter(realm, "hasIndices") { f, t, _, _ -> flagGetter(f, t, FLAG_INDICES, "hasIndices") }
        proto.getter(realm, "ignoreCase") { f, t, _, _ -> flagGetter(f, t, FLAG_IGNORECASE, "ignoreCase") }
        proto.method(realm, JSSymbol.match, 1) { f, t, args, _ -> symbolMatch(f.realm, t, args.arg(0)) }
        proto.method(realm, JSSymbol.matchAll, 1) { f, t, args, _ -> symbolMatchAll(f.realm, t, args.arg(0)) }
        proto.getter(realm, "multiline") { f, t, _, _ -> flagGetter(f, t, FLAG_MULTILINE, "multiline") }
        proto.method(realm, JSSymbol.replace, 2) { f, t, args, _ -> symbolReplace(f.realm, t, args.arg(0), args.arg(1)) }
        proto.method(realm, JSSymbol.search, 1) { f, t, args, _ -> symbolSearch(f.realm, t, args.arg(0)) }
        proto.getter(realm, "source") { f, t, _, _ ->
            when {
                t is JSRegExp -> escapePattern(t.originalSource)
                t !is JSObject -> typeErr("RegExp.prototype.source getter called on non-object ${Ops.describe(t)}")
                t === f.realm.intrinsic(PROTO) -> "(?:)"
                else -> typeErr("RegExp.prototype.source getter called on non-RegExp object")
            }
        }
        proto.method(realm, JSSymbol.split, 2) { f, t, args, _ -> symbolSplit(f.realm, t, args.arg(0), args.arg(1)) }
        proto.getter(realm, "sticky") { f, t, _, _ -> flagGetter(f, t, FLAG_STICKY, "sticky") }
        proto.method(realm, "test", 1) { f, t, args, _ ->
            val r = t as? JSObject ?: typeErr("RegExp.prototype.test called on non-object ${Ops.describe(t)}")
            val str = Ops.toString(args.arg(0))
            if (r is JSRegExp && (plainExec(f.realm, r) || r.get("exec", r) === f.realm.intrinsics[EXEC])) builtinExec(f.realm, r, str, false) !== Null
            else regExpExec(f.realm, r, str) !== Null
        }.intrinsic = Direct.TEST
        proto.method(realm, "toString", 0) { _, t, _, _ ->
            val r = t as? JSObject ?: typeErr("RegExp.prototype.toString called on non-object ${Ops.describe(t)}")
            val p = Ops.toString(r.get("source", r))
            val fl = Ops.toString(r.get("flags", r))
            "/$p/$fl"
        }
        proto.getter(realm, "unicode") { f, t, _, _ -> flagGetter(f, t, FLAG_UNICODE, "unicode") }
        proto.getter(realm, "unicodeSets") { f, t, _, _ -> flagGetter(f, t, FLAG_UNICODE_SETS, "unicodeSets") }
        // Annex B
        proto.method(realm, "compile", 2) { f, t, args, _ ->
            val o = t as? JSRegExp ?: typeErr("RegExp.prototype.compile called on incompatible receiver ${Ops.describe(t)}")
            if (o.realm !== f.realm) typeErr("RegExp.prototype.compile called on a RegExp of another realm")
            if (!o.legacyFeatures) typeErr("RegExp.prototype.compile called on a RegExp subclass instance")
            val pattern = args.arg(0)
            val flags = args.arg(1)
            if (pattern is JSRegExp) {
                if (flags !== Undefined) typeErr("Cannot supply flags when constructing one RegExp from another")
                initialize(o, pattern.originalSource, pattern.originalFlags)
            } else {
                initialize(o, pattern, flags)
            }
        }

        // %RegExpStringIteratorPrototype%
        val rsip = BuiltinObject(realm, realm.iteratorPrototype)
        realm.intrinsics["%RegExpStringIteratorPrototype%"] = rsip
        rsip.method(realm, "next", 0) { f, t, _, _ -> iteratorNext(f.realm, t) }
        rsip.value(JSSymbol.toStringTag, "RegExp String Iterator", Attr.CONFIGURABLE)

        installLegacyStatics(realm, ctor)
        realm.agent.regexpFactory = ::literal
        val pm = proto.props!!
        proto.originals = Array(KEYS.size) {
            val v = pm.at(pm.find(KEYS[it]))
            if (it < ACCESSORS) (v as Accessor).getter else v
        }
        val cm = ctor.props!!
        proto.species = (cm.at(cm.find(JSSymbol.species)) as Accessor).getter
    }

    /**
     * True if [o] is a regexp of [realm] whose flags, exec and Symbol methods are the intrinsic ones: it has no own
     * property but lastIndex and RegExp.prototype's flags getters and methods are unchanged. Reading them then runs no
     * user code, so the builtins may take the flags from the program and call each other directly.
     */
    @JvmStatic
    fun pristine(realm: Realm, o: Any?): Boolean {
        if (o !is JSRegExp) return false
        val p = o.proto as? RegExpPrototype ?: return false
        val own = o.props
        if (p.realm !== realm || own == null || own.count != 1) return false
        val pm = p.props ?: return false
        if (pm.shape !== p.keyShape && !locate(p, pm)) return false
        // (redefining a getter changes its Accessor in place, the shape stays: the getters are compared each time)
        val sl = p.keySlots
        val og = p.originals
        for (i in 0 until ACCESSORS) {
            val v = pm.at(sl[i])
            if (v !is Accessor || v.getter !== og[i]) return false
        }
        for (i in ACCESSORS until KEYS.size) if (pm.at(sl[i]) !== og[i]) return false
        return true
    }

    /** True if `exec` of [o] is the intrinsic one, found as [pristine] does: all that `test` reads but [o]'s own lastIndex. */
    private fun plainExec(realm: Realm, o: JSRegExp): Boolean {
        val p = o.proto as? RegExpPrototype ?: return false
        val own = o.props
        if (p.realm !== realm || own == null || own.count != 1) return false
        val pm = p.props ?: return false
        return (pm.shape === p.keyShape || locate(p, pm)) && pm.at(p.keySlots[EXEC_KEY]) === p.originals[EXEC_KEY]
    }

    /** `exec` of [r], or, with [match], `s.match(r)`, for compiled code: the result, or null where `lastIndex`, or for match anything of [r], is not as it is made. */
    internal fun plainMatch(realm: Realm, r: JSRegExp, s: String, match: Boolean): Any? {
        if (!ownsLastIndex(r) || r.flags[0] and Attr.WRITABLE == 0) return null
        val v = r.s0
        if (v !is Double && v !is PropertyMap.NumberCell) return null
        val flags = r.program?.flags ?: return null
        if (match) {
            if (!pristine(realm, r)) return null
            if (flags and FLAG_GLOBAL != 0) return matches(realm, r, s, flagString(flags))
        }
        return builtinExec(realm, r, s)
    }

    /** `test` of [r], for compiled code: 0, 1, or -1 where `exec` or `lastIndex` is not as they are made. */
    internal fun plainTest(realm: Realm, r: JSRegExp, s: String): Int {
        if (!plainExec(realm, r) || !ownsLastIndex(r) || r.flags[0] and Attr.WRITABLE == 0) return -1
        val v = r.s0
        if (v !is Double && v !is PropertyMap.NumberCell) return -1
        val prog = programOf(r)
        if (prog.single && prog.flags and (FLAG_GLOBAL or FLAG_STICKY) == 0 && s.length < MANY) {
            val at = prog.findOne(s)
            if (at >= 0) legacyTarget(realm, r)?.update(s, at)
            if (at > -2) return if (at < 0) 0 else 1
        }
        return if (builtinExec(realm, r, s, false) === Null) 0 else 1
    }

    /**
     * [plainTest] of the literal of [site], neither global nor sticky, that nothing but the call sees, in [realm], whose
     * RegExp.prototype [proto] is to be: without the object.
     */
    internal fun testLiteral(realm: Realm, proto: Any?, site: RegExpSite, s: String): Int {
        val p = proto as? RegExpPrototype ?: return -1
        val pm = p.props ?: return -1
        if (p.realm !== realm || !(pm.shape === p.keyShape || locate(p, pm)) || pm.at(p.keySlots[EXEC_KEY]) !== p.originals[EXEC_KEY]) return -1
        val prog = site.compiled as? RegExpProgram ?: compiled(realm, site)
        if (prog.single && s.length < MANY) {
            val at = prog.findOne(s)
            if (at >= 0) statics(realm).update(s, at)
            if (at > -2) return if (at < 0) 0 else 1
        }
        val m = newMatcher(realm, prog, s)
        val found = guardStack { m.match(0) }
        if (found) statics(realm).update(s, startOf(m, 0), m.end(0), m, prog.captureCount - 1)
        release(realm, m)
        return if (found) 1 else 0
    }

    /** Characters a search makes without a look at the limits. */
    private const val MANY = 256

    /**
     * True if SpeciesConstructor of a [pristine] regexp of [p] is %RegExp%, found by reading intrinsics only (its
     * prototype's constructor is checked by [pristine]).
     */
    private fun speciesIntact(p: RegExpPrototype): Boolean {
        val cm = (p.originals[CONSTRUCTOR] as JSObject).props ?: return false
        val i = cm.find(JSSymbol.species)
        if (i < 0) return false
        val v = cm.at(i)
        return v is Accessor && v.getter === p.species
    }

    /** Finds the slots of [KEYS] in RegExp.prototype's map [pm]; false if one is missing. */
    private fun locate(p: RegExpPrototype, pm: PropertyMap): Boolean {
        val sl = IntArray(KEYS.size)
        for (i in KEYS.indices) {
            sl[i] = pm.find(KEYS[i])
            if (sl[i] < 0) return false
        }
        p.keySlots = sl
        p.keyShape = pm.shape
        return true
    }

    /** The `flags` strings of the flag sets of programs, made once each. */
    private val flagStrings = arrayOfNulls<String>(256)

    /** Regexp [rx]'s `flags` (as RegExp.prototype.flags returns them): from its program when that reads the same. */
    fun flagsOf(realm: Realm, rx: JSObject): String {
        if (!pristine(realm, rx)) return Ops.toString(rx.get("flags", rx))
        return flagString((rx as JSRegExp).program?.flags ?: 0)
    }

    private fun flagString(bits: Int): String {
        flagStrings[bits]?.let { return it }
        val sb = StringBuilder()
        if (bits and FLAG_INDICES != 0) sb.append('d')
        if (bits and FLAG_GLOBAL != 0) sb.append('g')
        if (bits and FLAG_IGNORECASE != 0) sb.append('i')
        if (bits and FLAG_MULTILINE != 0) sb.append('m')
        if (bits and FLAG_DOTALL != 0) sb.append('s')
        if (bits and FLAG_UNICODE != 0) sb.append('u')
        if (bits and FLAG_UNICODE_SETS != 0) sb.append('v')
        if (bits and FLAG_STICKY != 0) sb.append('y')
        return sb.toString().also { flagStrings[bits] = it }
    }

    // ------------------------------------------------------------------ legacy static properties

    private fun statics(realm: Realm): LegacyRegExpStatics =
        realm.regExpStatics ?: LegacyRegExpStatics().also { realm.regExpStatics = it }

    /**
     * The statics to update after a successful match of [r] while [realm] is the current realm, or null: after
     * InvalidateLegacyRegExpStaticProperties for a RegExp of this realm without legacy features; untouched for a
     * RegExp of another realm.
     */
    private fun legacyTarget(realm: Realm, r: JSRegExp): LegacyRegExpStatics? {
        if (r.realm !== realm) return null
        val st = statics(realm)
        if (!r.legacyFeatures) {
            st.invalidate()
            return null
        }
        return st
    }

    /** The receiver check of Get/SetLegacyRegExpStaticProperty: this must be the accessor realm's %RegExp%. */
    private fun staticsFor(f: NativeFunction, t: Any?, name: String): LegacyRegExpStatics {
        if (t !== f.realm.intrinsics["%RegExp%"]) typeErr("RegExp.$name accessor called on incompatible receiver ${Ops.describe(t)}")
        return statics(f.realm)
    }

    private fun emptySlot(name: String): Nothing =
        typeErr("RegExp.$name is unavailable after a match of a RegExp subclass instance")

    /**
     * Getter of a legacy static named by a punctuator ("$&", "$+", "$`", "$'"): such a name is no IdentifierName, so
     * the source text uses a computed property name to remain valid NativeFunction syntax.
     */
    private class PunctuatorGetter(realm: Realm, private val key: String, impl: NativeImpl) :
        NativeFunction(realm, key, 0, impl, namePrefix = "get") {
        override fun sourceText(): String = "function get [\"$key\"]() { [native code] }"
    }

    private fun legacyGetter(realm: Realm, ctor: JSObject, name: String, impl: NativeImpl) {
        val g = if (name.length == 2 && name[0] == '$' && !name[1].isLetterOrDigit()) PunctuatorGetter(realm, name, impl)
        else NativeFunction(realm, name, 0, impl, namePrefix = "get")
        ctor.defineAccessor(name, g, Undefined, Attr.CONFIGURABLE)
    }

    private val INPUT = NativeDefs {
        for (name in listOf("input", $$"$_")) {
            accessor(name, { f, t, _, _ ->
                staticsFor(f, t, name).input ?: emptySlot(name)
            }, { f, t, args, _ ->
                val st = staticsFor(f, t, name)
                st.input = Ops.toString(args.arg(0))
                Undefined
            })
        }
    }

    private val GROUPS = NativeDefs {
        for (k in 1..9) {
            val name = "$" + k
            getter(name) { f, t, _, _ -> staticsFor(f, t, name).slot(k) ?: emptySlot(name) }
        }
    }

    private fun installLegacyStatics(realm: Realm, ctor: JSObject) {
        INPUT.installOn(ctor, realm)
        for ((name, k) in listOf("lastMatch" to 0, "$&" to 0, "lastParen" to 10, "$+" to 10)) {
            legacyGetter(realm, ctor, name) { f, t, _, _ -> staticsFor(f, t, name).slot(k) ?: emptySlot(name) }
        }
        for (name in listOf("leftContext", "$`")) {
            legacyGetter(realm, ctor, name) { f, t, _, _ -> staticsFor(f, t, name).leftContext() ?: emptySlot(name) }
        }
        for (name in listOf("rightContext", "$'")) {
            legacyGetter(realm, ctor, name) { f, t, _, _ -> staticsFor(f, t, name).rightContext() ?: emptySlot(name) }
        }
        GROUPS.installOn(ctor, realm)
    }

    // ------------------------------------------------------------------ construction

    private fun isRegExp(v: Any?): Boolean {
        if (v !is JSObject) return false
        val m = v.get(JSSymbol.match, v)
        if (m !== Undefined) return Ops.toBoolean(m)
        return v is JSRegExp
    }

    private fun construct(f: NativeFunction, args: Array<Any?>, nt: JSObject?): Any? {
        val pattern = args.arg(0)
        val flags = args.arg(1)
        val patternIsRegExp = isRegExp(pattern)
        val newTarget: JSObject
        if (nt == null) {
            newTarget = f
            if (patternIsRegExp && flags === Undefined) {
                val pc = (pattern as JSObject).get("constructor", pattern)
                if (pc === newTarget) return pattern
            }
        } else {
            newTarget = nt
        }
        val p: Any?
        val fl: Any?
        if (pattern is JSRegExp) {
            p = pattern.originalSource
            fl = if (flags === Undefined) pattern.originalFlags else flags
        } else if (patternIsRegExp) {
            pattern as JSObject
            p = pattern.get("source", pattern)
            fl = if (flags === Undefined) pattern.get("flags", pattern) else flags
        } else {
            p = pattern
            fl = flags
        }
        val o = JSRegExp(Ops.getPrototypeFromConstructor(newTarget) { it.intrinsic(PROTO) })
        o.realm = f.realm
        o.legacyFeatures = newTarget === f
        o.defineOwn("lastIndex", Undefined, Attr.WRITABLE)
        return initialize(o, p, fl)
    }

    /** RegExpInitialize */
    private fun initialize(o: JSRegExp, pattern: Any?, flags: Any?): JSRegExp {
        val p = if (pattern === Undefined) "" else Ops.toString(pattern)
        val f = if (flags === Undefined) "" else Ops.toString(flags)
        val mask = RegExpProgram.parseFlags(f)
        if (mask < 0) throw JSException.syntaxError("Invalid flags supplied to RegExp constructor '$f'")
        val prog = try {
            // (the pattern's compiler recurses as deep as its groups nest)
            Agent.current().uncounted { RegExpEngine.compile(p, mask) }
        } catch (e: RegExpSyntaxError) {
            throw JSException.syntaxError("Invalid regular expression: /$p/$f: ${e.message}")
        }
        o.originalSource = p
        o.originalFlags = f
        o.program = prog
        o.setOrThrow("lastIndex", 0.0)
        return o
    }

    private fun compiled(realm: Realm, site: RegExpSite): RegExpProgram {
        val prog = try {
            realm.agent.uncounted { RegExpEngine.compile(site.pattern, site.flags) }
        } catch (e: RegExpSyntaxError) {
            throw JSException.syntaxError("Invalid regular expression: /${site.pattern}/${site.flags}: ${e.message}")
        }
        site.compiled = prog
        return prog
    }

    /** Creates the object for a regular expression literal (the program is compiled once per site). */
    private fun literal(realm: Realm, site: RegExpSite): JSObject {
        val prog = site.compiled as? RegExpProgram ?: compiled(realm, site)
        val proto = realm.regExpLiteralProto ?: realm.intrinsic(PROTO).also { realm.regExpLiteralProto = it }
        val o = JSRegExp(proto)
        o.realm = realm
        o.legacyFeatures = true
        // `lastIndex` with the shape of the realm's literals (the one defineOwn reaches, looked up once)
        val root = Shape.emptyShapeOf(o)
        var s = realm.regExpLiteralShape
        if (s == null || !s.isUnder(root)) {
            s = root?.append("lastIndex", Attr.WRITABLE)
            realm.regExpLiteralShape = s
        }
        if (s != null) {
            o.s0 = 0.0
            o.shape = s
        } else o.defineOwn("lastIndex", 0.0, Attr.WRITABLE)
        o.originalSource = site.pattern
        o.originalFlags = site.flags
        o.program = prog
        return o
    }

    private fun flagGetter(f: NativeFunction, t: Any?, flag: Int, name: String): Any? {
        if (t is JSRegExp) return (t.program?.flags ?: 0) and flag != 0
        if (t !is JSObject) typeErr("RegExp.prototype.$name getter called on non-object ${Ops.describe(t)}")
        if (t === f.realm.intrinsic(PROTO)) return Undefined
        typeErr("RegExp.prototype.$name getter called on non-RegExp object")
    }

    // ------------------------------------------------------------------ exec

    private fun programOf(r: JSRegExp): RegExpProgram = r.program ?: typeErr("RegExp object is not initialized")

    private fun newMatcher(realm: Realm, prog: RegExpProgram, s: String): RegExpMatcher {
        val agent = realm.agent
        // (a search may scan the whole input without reaching the matcher's own checks)
        agent.work(s.length.toLong())
        val config = agent.config
        val compiled = if (config.executionMode == dev.mooner.neonjs.jit.Jit.MODE_INTERPRETER) null else RegExpJit.codeFor(prog, config)
        val i = prog.id and (agent.matchers.size - 1)
        val m = agent.matchers[i]
        if (m == null || m.prog !== prog || m.compiled !== compiled) return prog.matcher(s, agent.interruptCheck, compiled)
        // (whoever matches meanwhile, a replacer say, does not find it)
        agent.matchers[i] = null
        m.reuse(s)
        return m
    }

    /** Gives back [m], a matcher its user is done with, for the next match of its program. */
    private fun release(realm: Realm, m: RegExpMatcher) {
        val ms = realm.agent.matchers
        if (m.rest()) ms[m.prog.id and (ms.size - 1)] = m
    }

    /**
     * Whether [r]'s first property is the `lastIndex` it was made with, as it is for any but one whose properties were
     * moved: not configurable, it is not deleted, and a data property.
     */
    private fun ownsLastIndex(r: JSRegExp): Boolean = r.shape != null && r.used > 0 && r.keys[0] == "lastIndex"

    /** ToLength(Get([r], "lastIndex")) */
    private fun lastIndexOf(r: JSRegExp): Long {
        if (ownsLastIndex(r)) {
            val v = r.s0
            val d = if (v is PropertyMap.NumberCell) v.value else if (v is Double) v else -1.0
            val i = d.toInt()
            if (i >= 0 && i.toDouble() == d) return i.toLong()
        }
        return Ops.toLength(r.get("lastIndex", r))
    }

    /** Set([r], "lastIndex", [i], true) */
    private fun setLastIndex(r: JSRegExp, i: Int) {
        if (ownsLastIndex(r) && r.flags[0] and Attr.WRITABLE != 0) PropertyMap.putNumber0(r, i.toDouble())
        else r.setOrThrow("lastIndex", i.toDouble())
    }

    /**
     * Where the match of [m] looked for from [from] starts, for its result. (In unicode mode one looked for from the
     * middle of a surrogate pair may start before it: at [from] then, unless it ends there.)
     */
    private fun startOf(m: RegExpMatcher, from: Int): Int = maxOf(m.start(0), minOf(from, m.end(0)))

    private inline fun <T> guardStack(block: () -> T): T = try {
        block()
    } catch (_: RegExpStackOverflowError) {
        throw JSException.rangeError("Maximum call stack size exceeded (regular expression too complex)")
    }

    /** RegExpBuiltinExec(R, S); when ![wantResult] returns `true` instead of the match array on success. */
    fun builtinExec(realm: Realm, r: JSRegExp, s: String, wantResult: Boolean = true): Any? {
        val length = s.length
        var lastIndex = lastIndexOf(r)
        val prog = programOf(r)
        val flags = prog.flags
        val global = flags and FLAG_GLOBAL != 0
        val sticky = flags and FLAG_STICKY != 0
        if (!global && !sticky) lastIndex = 0
        if (lastIndex > length) {
            setLastIndex(r, 0) // only global or sticky regexps get here: lastIndex is 0 otherwise
            return Null
        }
        val m = newMatcher(realm, prog, s)
        if (!guardStack { m.match(lastIndex.toInt()) }) {
            release(realm, m)
            if (global || sticky) setLastIndex(r, 0)
            return Null
        }
        val matchStart = startOf(m, lastIndex.toInt())
        val e = m.end(0)
        if (global || sticky) setLastIndex(r, e)
        legacyTarget(realm, r)?.update(s, matchStart, e, m, prog.captureCount - 1)
        val result: Any = if (wantResult) buildResult(realm, prog, s, m, matchStart, e) else true
        release(realm, m)
        return result
    }

    /** True if [o]'s "exec" is the intrinsic %RegExp.prototype.exec% data property (found without side effects). */
    private fun hasBuiltinExec(realm: Realm, o: JSObject): Boolean {
        if (pristine(realm, o)) return true
        val exec = realm.intrinsics[EXEC] ?: return false
        var p: JSObject? = o
        while (p != null) {
            if (p is ProxyObject) return false
            val d = p.getOwnProperty("exec")
            if (d != null) return d.isData && d.value === exec
            p = p.getPrototypeOf()
        }
        return false
    }

    /**
     * Writes the captures of the current match of [m] ([n] with the match itself) to [a] at [at], as code unit positions
     * (start, end pairs; -1 = undefined).
     */
    private fun capturePositions(m: RegExpMatcher, n: Int, matchStart: Int, a: IntArray, at: Int) {
        System.arraycopy(m.cap, 0, a, at, 2 * n)
        a[at] = matchStart
    }

    private fun buildResult(realm: Realm, prog: RegExpProgram, s: String, m: RegExpMatcher, matchStart: Int, matchEnd: Int): JSArray {
        val n = prog.captureCount - 1
        val values = arrayOfNulls<Any?>(n + 1)
        values[0] = s.substring(matchStart, matchEnd)
        for (i in 1..n) {
            val cs = m.start(i)
            val ce = m.end(i)
            values[i] = if (cs < 0 || ce < 0) Undefined else s.substring(cs, ce)
        }
        val a = JSArray.of(realm.arrayPrototype, values)
        val names = prog.groupNames
        var groups: Any? = Undefined
        // groupNames used for the indices array (null = no group property)
        var indexNames: Array<String?>? = null
        if (names != null) {
            val g = JSObject(null)
            groups = g
            indexNames = arrayOfNulls(n + 1)
            var matched: HashSet<String>? = null
            for (i in 1..n) {
                val name = names[i] ?: continue
                if (matched != null && name in matched) continue
                val v = values[i]
                if (v !== Undefined) {
                    if (matched == null) matched = HashSet()
                    matched.add(name)
                }
                g.createDataPropertyOrThrow(PK.fromString(name), v)
                indexNames[i] = name
            }
        }
        resultProps(a, matchStart.toDouble(), s, groups)
        if (prog.flags and FLAG_INDICES != 0) {
            val pairs = arrayOfNulls<Any?>(n + 1)
            pairs[0] = pair(realm, matchStart, matchEnd)
            for (i in 1..n) {
                val cs = m.start(i)
                val ce = m.end(i)
                pairs[i] = if (cs < 0 || ce < 0) Undefined else pair(realm, cs, ce)
            }
            val ia = JSArray.of(realm.arrayPrototype, pairs)
            var igroups: Any? = Undefined
            if (indexNames != null) {
                val g = JSObject(null)
                igroups = g
                for (i in 1..n) {
                    val name = indexNames[i] ?: continue
                    g.createDataPropertyOrThrow(PK.fromString(name), pairs[i])
                }
            }
            ia.defineOwn("groups", igroups, Attr.ALL)
            a.defineOwn("indices", ia, Attr.ALL)
        }
        return a
    }

    private val RESULT_KEYS: Array<Any> = arrayOf("index", "input", "groups")

    /** The shape of exec results; its tree identifies the realm (as ObjectLiteralSite keeps one). */
    private var resultShape: Shape? = null

    /** Gives exec result [a] its `index`, `input` and `groups`, in that order (the groups made before are unobservable). */
    private fun resultProps(a: JSArray, index: Double, input: String, groups: Any?) {
        val root = Shape.emptyShapeOf(a)
        var s = resultShape
        if (s == null || !s.isUnder(root)) {
            s = root?.appendAll(RESULT_KEYS)
            if (s == null) {
                a.defineOwn("index", index, Attr.ALL)
                a.defineOwn("input", input, Attr.ALL)
                a.defineOwn("groups", groups, Attr.ALL)
                return
            }
            resultShape = s
        }
        a.s0 = index
        a.s1 = input
        a.s2 = groups
        a.shape = s
    }

    private fun pair(realm: Realm, a: Int, b: Int): JSArray = JSArray.of(realm.arrayPrototype, arrayOf(a.toDouble(), b.toDouble()))

    /** RegExpExec(R, S) */
    fun regExpExec(realm: Realm, r: JSObject, s: String): Any? {
        if (pristine(realm, r)) return builtinExec(realm, r as JSRegExp, s)
        val exec = r.get("exec", r)
        if (exec === realm.intrinsics[EXEC] && r is JSRegExp) return builtinExec(realm, r, s)
        if (Ops.isCallable(exec)) {
            val result = (exec as JSObject).call(r, arrayOf(s))
            if (result !is JSObject && result !== Null) typeErr("exec result must be an object or null")
            return result
        }
        if (r !is JSRegExp) typeErr("RegExp exec method called on incompatible receiver ${Ops.describe(r)}")
        return builtinExec(realm, r, s)
    }

    /** AdvanceStringIndex(S, index, unicode) */
    private fun advance(s: String, index: Long, unicode: Boolean): Long {
        if (!unicode || index + 1 >= s.length) return index + 1
        val i = index.toInt()
        return if (s[i].isHighSurrogate() && s[i + 1].isLowSurrogate()) index + 2 else index + 1
    }

    private fun thisObject(t: Any?, name: String): JSObject =
        t as? JSObject ?: typeErr("RegExp.prototype[$name] called on non-object ${Ops.describe(t)}")

    private fun hasUnicodeFlag(flags: String) = flags.indexOf('u') >= 0 || flags.indexOf('v') >= 0

    // ------------------------------------------------------------------ Symbol methods

    fun symbolMatch(realm: Realm, t: Any?, string: Any?): Any? {
        val rx = thisObject(t, "Symbol.match")
        val s = Ops.toString(string)
        if (rx is JSRegExp && pristine(realm, rx)) {
            // (each step finds it so again: none runs code)
            val flags = rx.program?.flags ?: 0
            return if (flags and FLAG_GLOBAL == 0) builtinExec(realm, rx, s) else matches(realm, rx, s, flagString(flags))
        }
        val flags = flagsOf(realm, rx)
        if (flags.indexOf('g') < 0) return regExpExec(realm, rx, s)
        return matches(realm, rx, s, flags)
    }

    /** The steps of RegExp.prototype[Symbol.match] with a global [rx], whose `flags` are [flags]. */
    private fun matches(realm: Realm, rx: JSObject, s: String, flags: String): Any? {
        val fullUnicode = hasUnicodeFlag(flags)
        rx.setOrThrow("lastIndex", 0.0)
        val out = ArrayList<Any?>()
        if (rx is JSRegExp && programOf(rx).flags and FLAG_GLOBAL != 0 && hasBuiltinExec(realm, rx)) {
            // no user code can run during the loop: the intermediate lastIndex values are unobservable
            val prog = programOf(rx)
            val m = newMatcher(realm, prog, s)
            var li = 0L
            var legacy: LegacyRegExpStatics? = null
            val agent = realm.agent
            while (li <= s.length && guardStack { m.match(li.toInt()) }) {
                val start = startOf(m, li.toInt())
                val e = m.end(0)
                agent.tick()
                if (out.size and 0xFFFF == 0xFFFF) agent.reserveAllocation(out.size * 64L)
                out.add(s.substring(start, e))
                if (out.size == 1) legacy = legacyTarget(realm, rx)
                legacy?.update(s, start, e, m, prog.captureCount - 1)
                li = if (e == start) advance(s, e.toLong(), fullUnicode) else e.toLong()
            }
            release(realm, m)
            rx.setOrThrow("lastIndex", 0.0)
            return if (out.isEmpty()) Null else Builtins.arrayOf(realm, out)
        }
        var iterations = 0
        while (true) {
            if (++iterations and 1023 == 0) realm.agent.checkInterrupt()
            val result = regExpExec(realm, rx, s)
            if (result === Null) return if (out.isEmpty()) Null else Builtins.arrayOf(realm, out)
            result as JSObject
            val matchStr = Ops.toString(result.get(0, result))
            out.add(matchStr)
            if (matchStr.isEmpty()) {
                val thisIndex = Ops.toLength(rx.get("lastIndex", rx))
                rx.setOrThrow("lastIndex", advance(s, thisIndex, fullUnicode).toDouble())
            }
        }
    }

    fun symbolMatchAll(realm: Realm, t: Any?, string: Any?): Any? {
        val r = thisObject(t, "Symbol.matchAll")
        val s = Ops.toString(string)
        val c = Ops.speciesConstructor(r, realm.intrinsic("%RegExp%"))
        val flags = flagsOf(realm, r)
        val matcher = Ops.construct(c, arrayOf(r, flags)) as JSObject
        val lastIndex = Ops.toLength(r.get("lastIndex", r))
        matcher.setOrThrow("lastIndex", lastIndex.toDouble())
        return RegExpStringIterator(realm.intrinsic("%RegExpStringIteratorPrototype%"), matcher, s,
            flags.indexOf('g') >= 0, hasUnicodeFlag(flags))
    }

    private fun iteratorNext(realm: Realm, t: Any?): Any? {
        val it = t as? RegExpStringIterator ?: typeErr("RegExp String Iterator next called on incompatible receiver ${Ops.describe(t)}")
        if (it.done) return Iteration.createIterResult(realm, Undefined, true)
        val match = regExpExec(realm, it.matcher, it.string)
        if (match === Null) {
            it.done = true
            return Iteration.createIterResult(realm, Undefined, true)
        }
        if (!it.global) {
            it.done = true
            return Iteration.createIterResult(realm, match, false)
        }
        match as JSObject
        val matchStr = Ops.toString(match.get(0, match))
        if (matchStr.isEmpty()) {
            val r = it.matcher
            val thisIndex = Ops.toLength(r.get("lastIndex", r))
            r.setOrThrow("lastIndex", advance(it.string, thisIndex, it.fullUnicode).toDouble())
        }
        return Iteration.createIterResult(realm, match, false)
    }

    fun symbolReplace(realm: Realm, t: Any?, string: Any?, replaceValue: Any?): Any? {
        val rx = thisObject(t, "Symbol.replace")
        val s = Ops.toString(string)
        val lengthS = s.length
        val functionalReplace = Ops.isCallable(replaceValue)
        val replaceStr = if (functionalReplace) "" else Ops.toString(replaceValue)
        val flags = flagsOf(realm, rx)
        val global = flags.indexOf('g') >= 0
        var fullUnicode = false
        if (global) {
            fullUnicode = hasUnicodeFlag(flags)
            rx.setOrThrow("lastIndex", 0.0)
        }
        if (rx is JSRegExp && hasBuiltinExec(realm, rx)) {
            val bits = programOf(rx).flags
            // (once: the program matches from 0 and lastIndex, a number, is read without effects and not written)
            if (if (global) bits and FLAG_GLOBAL != 0 else bits and (FLAG_GLOBAL or FLAG_STICKY) == 0 && rx.get("lastIndex", rx) is Double) {
                return fastReplace(realm, rx, s, global, fullUnicode, if (functionalReplace) replaceValue as JSObject else null, replaceStr)
            }
        }
        val results = ArrayList<JSObject>()
        var iterations = 0
        while (true) {
            if (++iterations and 1023 == 0) realm.agent.checkInterrupt()
            val result = regExpExec(realm, rx, s)
            if (result === Null) break
            result as JSObject
            results.add(result)
            if (!global) break
            val matchStr = Ops.toString(result.get(0, result))
            if (matchStr.isEmpty()) {
                val thisIndex = Ops.toLength(rx.get("lastIndex", rx))
                rx.setOrThrow("lastIndex", advance(s, thisIndex, fullUnicode).toDouble())
            }
        }
        val acc = StringBuilder()
        var nextSourcePosition = 0
        for (result in results) {
            val resultLength = Ops.lengthOfArrayLike(result)
            val nCaptures = maxOf(resultLength - 1, 0L)
            val matched = Ops.toString(result.get(0, result))
            val matchLength = matched.length
            val position = Ops.toIntegerOrInfinity(result.get("index", result)).coerceIn(0.0, lengthS.toDouble()).toInt()
            val captures = ArrayList<Any?>()
            var n = 1L
            while (n <= nCaptures) {
                // the result comes from a user-defined exec, so its length is arbitrary
                if (n and 1023L == 1023L) realm.agent.checkInterrupt()
                var capN = result.get(PK.fromIndex(n), result)
                if (capN !== Undefined) capN = Ops.toString(capN)
                captures.add(capN)
                n++
            }
            var namedCaptures = result.get("groups", result)
            val replacement: String
            if (functionalReplace) {
                val replacerArgs = ArrayList<Any?>(captures.size + 4)
                replacerArgs.add(matched)
                replacerArgs.addAll(captures)
                replacerArgs.add(position.toDouble())
                replacerArgs.add(s)
                if (namedCaptures !== Undefined) replacerArgs.add(namedCaptures)
                replacement = Ops.toString((replaceValue as JSObject).call(Undefined, replacerArgs.toTypedArray()))
            } else {
                if (namedCaptures !== Undefined) namedCaptures = Ops.toObject(namedCaptures)
                replacement = StringBuiltins.getSubstitution(realm, matched, s, position, captures, namedCaptures, replaceStr)
            }
            if (position >= nextSourcePosition) {
                val total = acc.length.toLong() + (position - nextSourcePosition) + replacement.length
                if (total > 65536) realm.agent.checkStringLength(total)
                acc.append(s, nextSourcePosition, position).append(replacement)
                nextSourcePosition = position + matchLength
            }
        }
        if (nextSourcePosition >= lengthS) return acc.toString()
        return acc.append(s, nextSourcePosition, lengthS).toString()
    }

    /**
     * `RegExp.prototype[Symbol.replace]` for a regexp using the builtin exec, of every match if [global], else of the
     * first: same observable behaviour as the generic algorithm, without materializing the intermediate match objects.
     */
    private fun fastReplace(realm: Realm, rx: JSRegExp, s: String, global: Boolean, fullUnicode: Boolean, fn: JSObject?, template: String): String {
        val prog = programOf(rx)
        val n = prog.captureCount
        val m = newMatcher(realm, prog, s)
        val replacement = if (fn == null) ReplacementTemplate(template, n - 1, prog.groupNames) else null
        val agent = realm.agent
        val acc = CharBuffer(agent, s.length)
        var end = 0 // what is replaced ends, in s
        // the positions of each match, kept for [fn]: it runs when all are found (without it, only the last's are)
        var caps = IntArray(2 * n)
        var used = 0
        var li = 0L
        while (li <= s.length && guardStack { m.match(li.toInt()) }) {
            val start = startOf(m, li.toInt())
            val e = m.end(0)
            agent.tick()
            if (fn != null && used != 0) {
                if (used + 2 * n > caps.size) {
                    agent.reserveAllocation(caps.size * 8L)
                    caps = caps.copyOf(caps.size * 2)
                }
            } else used = 0
            capturePositions(m, n, start, caps, used)
            used += 2 * n
            if (replacement != null) {
                acc.append(s, end, start)
                replacement.append(acc, s, caps)
                end = e
            }
            if (!global) break
            li = if (e == start) advance(s, e.toLong(), fullUnicode) else e.toLong()
        }
        release(realm, m)
        if (used > 0) legacyTarget(realm, rx)?.update(s, caps, used - 2 * n, n - 1)
        if (global) setLastIndex(rx, 0)
        if (used == 0) return s
        if (fn != null) for (at in 0 until used step 2 * n) {
            agent.workStep(at / (2 * n))
            acc.append(s, end, caps[at])
            val r = Ops.toString(fn.call(Undefined, replacerArguments(s, prog, caps, at)))
            acc.append(r, 0, r.length)
            end = caps[at + 1]
        }
        acc.append(s, end, s.length)
        return acc.toString()
    }

    /** What a replacer is called with for the match whose positions are at [at] of [caps]. */
    private fun replacerArguments(s: String, prog: RegExpProgram, caps: IntArray, at: Int): Array<Any?> {
        val n = prog.captureCount
        val names = prog.groupNames
        val args = arrayOfNulls<Any?>(n + (if (names != null) 3 else 2))
        for (i in 0 until n) {
            val cs = caps[at + 2 * i]
            val ce = caps[at + 2 * i + 1]
            args[i] = if (cs < 0 || ce < 0) Undefined else s.substring(cs, ce)
        }
        args[n] = Ops.num(caps[at])
        args[n + 1] = s
        if (names != null) {
            val g = JSObject(null)
            var matched: HashSet<String>? = null
            for (i in 1 until n) {
                val name = names[i] ?: continue
                if (matched != null && name in matched) continue
                val v = args[i]
                if (v !== Undefined) {
                    if (matched == null) matched = HashSet()
                    matched.add(name)
                }
                g.createDataPropertyOrThrow(PK.fromString(name), v)
            }
            args[n + 2] = g
        }
        return args
    }

    fun symbolSearch(realm: Realm, t: Any?, string: Any?): Any? {
        val rx = thisObject(t, "Symbol.search")
        val s = Ops.toString(string)
        val previousLastIndex = rx.get("lastIndex", rx)
        if (!Ops.sameValue(previousLastIndex, 0.0)) rx.setOrThrow("lastIndex", 0.0)
        val result = regExpExec(realm, rx, s)
        val currentLastIndex = rx.get("lastIndex", rx)
        if (!Ops.sameValue(currentLastIndex, previousLastIndex)) rx.setOrThrow("lastIndex", previousLastIndex)
        if (result === Null) return -1.0
        result as JSObject
        return result.get("index", result)
    }

    fun symbolSplit(realm: Realm, t: Any?, string: Any?, limit: Any?): Any? {
        val rx = thisObject(t, "Symbol.split")
        val s = Ops.toString(string)
        if (s.isNotEmpty() && (limit === Undefined || limit is Double) && pristine(realm, rx) && speciesIntact(rx.proto as RegExpPrototype)) {
            // the splitter, `new RegExp(rx, flags + 'y')`, would be made by reading intrinsics only and stay unreachable,
            // and the limit is read without effects: rx's program searches as the splitter's (fastSplit ignores sticky)
            val lim = if (limit === Undefined) 4294967295L else Ops.toUint32(limit)
            if (lim == 0L) return Builtins.arrayOf(realm, ArrayList())
            val prog = programOf(rx as JSRegExp)
            return fastSplit(realm, prog, s, lim, prog.isUnicode)
        }
        val c = Ops.speciesConstructor(rx, realm.intrinsic("%RegExp%"))
        val flags = flagsOf(realm, rx)
        val unicodeMatching = hasUnicodeFlag(flags)
        val newFlags = if (flags.indexOf('y') >= 0) flags else flags + "y"
        val splitter = Ops.construct(c, arrayOf(rx, newFlags)) as JSObject
        val out = ArrayList<Any?>()
        val lim = if (limit === Undefined) 4294967295L else Ops.toUint32(limit)
        if (lim == 0L) return Builtins.arrayOf(realm, out)
        val size = s.length
        if (size == 0) {
            val z = regExpExec(realm, splitter, s)
            if (z !== Null) return Builtins.arrayOf(realm, out)
            out.add(s)
            return Builtins.arrayOf(realm, out)
        }
        if (c === realm.intrinsic("%RegExp%") && splitter is JSRegExp && hasBuiltinExec(realm, splitter)) {
            // the splitter is not reachable from user code: search directly instead of trying each position
            return fastSplit(realm, programOf(splitter), s, lim, unicodeMatching)
        }
        var p = 0
        var q = 0L
        var iterations = 0
        while (q < size) {
            if (++iterations and 1023 == 0) realm.agent.checkInterrupt()
            splitter.setOrThrow("lastIndex", q.toDouble())
            val z = regExpExec(realm, splitter, s)
            if (z === Null) {
                q = advance(s, q, unicodeMatching)
                continue
            }
            z as JSObject
            val e = minOf(Ops.toLength(splitter.get("lastIndex", splitter)), size.toLong())
            if (e == p.toLong()) {
                q = advance(s, q, unicodeMatching)
                continue
            }
            out.add(s.substring(p, q.toInt()))
            if (out.size.toLong() == lim) return Builtins.arrayOf(realm, out)
            p = e.toInt()
            val numberOfCaptures = maxOf(Ops.lengthOfArrayLike(z) - 1, 0L)
            var i = 1L
            while (i <= numberOfCaptures) {
                out.add(z.get(PK.fromIndex(i), z))
                if (out.size.toLong() == lim) return Builtins.arrayOf(realm, out)
                i++
            }
            q = p.toLong()
        }
        out.add(s.substring(p, size))
        return Builtins.arrayOf(realm, out)
    }

    /**
     * Splits [s] by the matches of [prog] (a splitter of [realm]'s %RegExp%: its legacy statics follow the matches),
     * searching from each position instead of trying each one.
     */
    private fun fastSplit(realm: Realm, prog: RegExpProgram, s: String, lim: Long, unicodeMatching: Boolean): JSArray {
        val m = newMatcher(realm, prog, s)
        val size = s.length
        val out = ArrayList<Any?>()
        var p = 0
        var q = 0
        var legacy: LegacyRegExpStatics? = null
        var matched = false
        while (q < size) {
            if (!guardStack { m.search(q) }) break
            val qm = startOf(m, q)
            if (qm >= size) break
            if (!matched) {
                matched = true
                legacy = statics(realm)
            }
            legacy?.update(s, qm, m.end(0), m, prog.captureCount - 1)
            val e = minOf(m.end(0), size)
            if (e == p) {
                q = advance(s, qm.toLong(), unicodeMatching).toInt()
                continue
            }
            out.add(s.substring(p, qm))
            if (out.size.toLong() == lim) return Builtins.arrayOf(realm, out)
            p = e
            for (i in 1 until prog.captureCount) {
                val cs = m.start(i)
                val ce = m.end(i)
                out.add(if (cs < 0 || ce < 0) Undefined else s.substring(cs, ce))
                if (out.size.toLong() == lim) return Builtins.arrayOf(realm, out)
            }
            q = p
        }
        release(realm, m)
        out.add(s.substring(p, size))
        return Builtins.arrayOf(realm, out)
    }

    // ------------------------------------------------------------------ source / escape

    /** EscapeRegExpPattern: escapes '/' and line terminators so that `/source/flags` parses as an equivalent literal. */
    fun escapePattern(src: String): String {
        if (src.isEmpty()) return "(?:)"
        var needs = false
        for (c in src) if (c == '/' || c == '\n' || c == '\r' || c == ' ' || c == ' ') { needs = true; break }
        if (!needs) return src
        val sb = StringBuilder(src.length + 8)
        var inClass = false
        var i = 0
        while (i < src.length) {
            val c = src[i]
            if (c == '\\' && i + 1 < src.length) {
                val d = src[i + 1]
                sb.append('\\')
                when (d) {
                    '\n' -> sb.append('n')
                    '\r' -> sb.append('r')
                    ' ' -> sb.append("u2028")
                    ' ' -> sb.append("u2029")
                    else -> sb.append(d)
                }
                i += 2
                continue
            }
            when (c) {
                '/' -> if (inClass) sb.append(c) else sb.append("\\/")
                '[' -> { inClass = true; sb.append(c) }
                ']' -> { inClass = false; sb.append(c) }
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                ' ' -> sb.append("\\u2028")
                ' ' -> sb.append("\\u2029")
                else -> sb.append(c)
            }
            i++
        }
        return sb.toString()
    }

    /** RegExp.escape(S) */
    private fun escape(s: String): String {
        val sb = StringBuilder(s.length * 2)
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val n = Character.charCount(cp)
            if (sb.isEmpty() && (cp in '0'.code..'9'.code || cp in 'a'.code..'z'.code || cp in 'A'.code..'Z'.code)) {
                sb.append("\\x").append(Integer.toHexString(cp))
            } else {
                encodeForEscape(cp, sb)
            }
            i += n
        }
        return sb.toString()
    }

    private const val SYNTAX_CHARS = "^$\\.*+?()[]{}|/"
    private const val OTHER_PUNCTUATORS = ",-=<>#&!%:;@~'`\""

    private fun encodeForEscape(cp: Int, sb: StringBuilder) {
        if (cp < 128 && SYNTAX_CHARS.indexOf(cp.toChar()) >= 0) {
            sb.append('\\').append(cp.toChar())
            return
        }
        when (cp) {
            9 -> { sb.append("\\t"); return }
            10 -> { sb.append("\\n"); return }
            11 -> { sb.append("\\v"); return }
            12 -> { sb.append("\\f"); return }
            13 -> { sb.append("\\r"); return }
        }
        val isWhite = cp == 0xFEFF || cp == 0x2028 || cp == 0x2029 || cp == 0xA0 || cp == 0x20 ||
            (cp > 127 && dev.mooner.neonjs.unicode.UnicodeTables.isSpaceSeparator(cp))
        if ((cp < 128 && OTHER_PUNCTUATORS.indexOf(cp.toChar()) >= 0) || isWhite || cp in 0xD800..0xDFFF) {
            if (cp <= 0xFF) {
                sb.append("\\x")
                if (cp < 16) sb.append('0')
                sb.append(Integer.toHexString(cp))
                return
            }
            for (cu in Character.toChars(cp)) {
                sb.append("\\u")
                val h = Integer.toHexString(cu.code)
                repeat(4 - h.length) { sb.append('0') }
                sb.append(h)
            }
            return
        }
        sb.appendCodePoint(cp)
    }
}
