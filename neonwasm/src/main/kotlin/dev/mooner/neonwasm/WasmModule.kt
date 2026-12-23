package dev.mooner.neonwasm

/**
 * A constant expression (§3.3.10): in WebAssembly 2.0 one instruction (`*.const`, `ref.null`, `ref.func`, `global.get`
 * of an imported global). [op] is its opcode, [imm] its immediate (a value's bits, a reference type, an index); a
 * `v128.const`'s bits are [imm], the low 64, and [hi].
 */
class ConstExpr(@JvmField val op: Int, @JvmField val imm: Long, @JvmField val hi: Long = 0L) {
    companion object {
        /** (0xFD 0x0C) */
        const val V128_CONST = 0xFD0C
        const val I32_CONST = 0x41
        const val I64_CONST = 0x42
        const val F32_CONST = 0x43
        const val F64_CONST = 0x44
        const val REF_NULL = 0xD0
        const val REF_FUNC = 0xD2
        const val GLOBAL_GET = 0x23
    }
}

class Import(@JvmField val module: String, @JvmField val name: String, @JvmField val kind: Int,
             /** the function's type index ([ExternKind.FUNC]), else a [TableType], [MemType] or [GlobalType] */
             @JvmField val typeIndex: Int, @JvmField val type: Any?)

class Export(@JvmField val name: String, @JvmField val kind: Int, @JvmField val index: Int)

class Global(@JvmField val type: GlobalType, @JvmField val init: ConstExpr)

/** An element segment (§2.5.7): its mode, and its elements as constant expressions. */
class ElemSegment(@JvmField val mode: Int, @JvmField val elemType: Int, @JvmField val table: Int,
                  @JvmField val offset: ConstExpr?, @JvmField val init: Array<ConstExpr>)

/** A data segment (§2.5.8): its bytes, and where they go if it is active. */
class DataSegment(@JvmField val mode: Int, @JvmField val memory: Int, @JvmField val offset: ConstExpr?,
                  @JvmField val bytes: ByteArray)

/** Segment modes. */
object SegmentMode {
    const val ACTIVE = 0
    const val PASSIVE = 1
    const val DECLARATIVE = 2
}

/**
 * A function body as decoded: its declared locals (after the parameters) as the binary gives them, in runs of
 * [localCounts] locals of type [localKinds], and where its code is. Runs, not a type per local: "50,000 i32s" takes a
 * few bytes to write, and a module of 16 KB made 500 MB of arrays when they were expanded.
 */
class FuncBody(@JvmField val localCounts: IntArray, @JvmField val localKinds: IntArray, @JvmField val codeStart: Int, @JvmField val codeEnd: Int) {
    /** The ends of the runs: run g holds the locals before ends[g]. */
    private val ends = IntArray(localCounts.size).also { e -> var t = 0; for (g in localCounts.indices) { t += localCounts[g]; e[g] = t } }

    /** How many locals are declared. */
    val localCount: Int get() = if (ends.isEmpty()) 0 else ends[ends.size - 1]

    /** The type of declared local [i]. */
    fun localType(i: Int): Int {
        var lo = 0
        var hi = ends.size - 1
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (ends[mid] > i) hi = mid else lo = mid + 1
        }
        return localKinds[lo]
    }

    /** Whether a declared local holds a reference. */
    val hasRefLocals: Boolean get() = localKinds.indices.any { localCounts[it] > 0 && ValType.isRef(localKinds[it]) }

    // A v128 takes two slots of a frame (ValType.slots), so a function with one has its locals at other slots than
    // their indices.

    /** Whether a declared local is a v128. */
    internal val hasV128: Boolean = localKinds.indices.any { localCounts[it] > 0 && localKinds[it] == ValType.V128 }

    /** The slots before the end of each run ([ends] where no local is a v128). */
    private val slotEnds: IntArray = if (!hasV128) ends else IntArray(localCounts.size).also { e ->
        var t = 0
        for (g in localCounts.indices) { t += localCounts[g] * ValType.slots(localKinds[g]); e[g] = t }
    }

    /** The slots the declared locals take. */
    internal val slotCount: Int get() = if (slotEnds.isEmpty()) 0 else slotEnds[slotEnds.size - 1]

    /** The first run of [ends] that ends past [i]. */
    private fun run(ends: IntArray, i: Int): Int {
        var lo = 0
        var hi = ends.size - 1
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (ends[mid] > i) hi = mid else lo = mid + 1
        }
        return lo
    }

    /** The slot, among the declared locals', of declared local [i]: its first, of a v128's two. */
    internal fun slotOf(i: Int): Int {
        if (!hasV128) return i
        val g = run(ends, i)
        return if (g == 0) i * ValType.slots(localKinds[0]) else slotEnds[g - 1] + (i - ends[g - 1]) * ValType.slots(localKinds[g])
    }

    /** The type of the declared locals' slot [s]: its local's, an i64 for either half of a v128. */
    internal fun slotType(s: Int): Int {
        if (!hasV128) return localType(s)
        val t = localKinds[run(slotEnds, s)]
        return if (t == ValType.V128) ValType.I64 else t
    }
}

/**
 * A decoded and validated module (§2.5): [decode] checks the binary format and validates, so that a [WasmModule]
 * can always be instantiated (its imports permitting). Function bodies are compiled to the interpreter's code
 * ([Code]) during validation.
 */
class WasmModule internal constructor(
    @JvmField val bytes: ByteArray,
    @JvmField val types: Array<FuncType>,
    @JvmField val imports: Array<Import>,
    /** the type index of each function, imported ones first */
    @JvmField val funcTypes: IntArray,
    @JvmField val tables: Array<TableType>,
    @JvmField val memories: Array<MemType>,
    @JvmField val globals: Array<Global>,
    @JvmField val exports: Array<Export>,
    @JvmField val start: Int,
    @JvmField val elems: Array<ElemSegment>,
    @JvmField val datas: Array<DataSegment>,
    @JvmField val dataCount: Int,
    @JvmField val bodies: Array<FuncBody>,
) {
    @JvmField val importedFuncs = imports.count { it.kind == ExternKind.FUNC }
    @JvmField val importedTables = imports.count { it.kind == ExternKind.TABLE }
    @JvmField val importedMemories = imports.count { it.kind == ExternKind.MEMORY }
    @JvmField val importedGlobals = imports.count { it.kind == ExternKind.GLOBAL }

    /** Every table's type, imported ones first. */
    @JvmField val allTables: Array<TableType> =
        (imports.filter { it.kind == ExternKind.TABLE }.map { it.type as TableType } + tables).toTypedArray()
    @JvmField val allMemories: Array<MemType> =
        (imports.filter { it.kind == ExternKind.MEMORY }.map { it.type as MemType } + memories).toTypedArray()
    @JvmField val allGlobals: Array<GlobalType> =
        (imports.filter { it.kind == ExternKind.GLOBAL }.map { it.type as GlobalType } + globals.map { it.type }).toTypedArray()

    /** The interpreter's code of each function defined here (not imported), set by validation. */
    internal lateinit var codes: Array<Code>

    /** Where the calls of each function defined here go ([WasmLink]). */
    internal val links: Array<WasmLink> by lazy(LazyThreadSafetyMode.PUBLICATION) { Array(codes.size) { codes[it].unit.link } }

    /** Whether its functions were looked for among those compiled before ([WasmShapes.install]). */
    internal @JvmField @Volatile var shared = false
    /** What the code of its functions depends on besides them ([WasmShapes.signature]). */
    internal val signature: java.nio.ByteBuffer by lazy(LazyThreadSafetyMode.PUBLICATION) { WasmShapes.signature(this) }

    fun funcType(index: Int): FuncType = types[funcTypes[index]]

    companion object {
        /** Decodes and validates a binary module; throws [WasmMalformedException] or [WasmInvalidException]. */
        @JvmStatic
        fun decode(bytes: ByteArray): WasmModule {
            val m = WasmDecoder(bytes).decode()
            WasmValidator(m).validate()
            for ((i, c) in m.codes.withIndex()) c.unit = WasmUnit(m, c, m.bodies[i])
            return m
        }
    }
}
