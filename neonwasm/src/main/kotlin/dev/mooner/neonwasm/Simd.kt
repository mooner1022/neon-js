package dev.mooner.neonwasm

/**
 * The vector instructions (the SIMD proposal, WebAssembly 2.0's 0xFD prefix) as the interpreter and compiled code
 * have them. A v128 is two slots of the value stack, its low 64 bits and its high 64 (lane 0 the lowest bits of the
 * low word), and two `long`s in compiled code: every move of values (locals, branches, calls) is of slots, as for the
 * other types. Nothing here is of the JVM's vector API, which ART has not: an instruction's result is computed a
 * 64-bit word at a time, by the functions of [SimdOps].
 *
 * The interpreter's instruction is [Op.SIMD] + the 0xFD opcode, its immediates after it ([IMMS]): a memory
 * instruction's offset, a lane's index, a constant's or a shuffle's 16 bytes as four ints. [KIND] says how an
 * instruction's result words come of its operands' words, which is what [exec] does and what compiled code is built
 * of (WasmBuilder.simd, and WasmCodegen's code for [Op.SIMD]); [NAME] is the function of [SimdOps] it does it with.
 *
 * The tables are by 0xFD opcode, sixteen to a row. SimdTest checks that they agree with each other and that the
 * function [NAME] names is the one the dispatchers of [SimdOps] call for the opcode.
 */
internal object Simd {
    /** [addr] -> v128: 16 bytes */
    const val LOAD = 1
    /** [addr] -> v128: 8 bytes, each half of them extended to a word by [NAME] (Int) -> Long */
    const val LOAD_EXT = 2
    /** [addr] -> v128: a lane's bytes, in every lane ([NAME] (Int) -> Long; a 64-bit lane is the word) */
    const val LOAD_SPLAT = 3
    /** [addr, v128] -> [] */
    const val STORE = 4
    /** [] -> v128: the immediates */
    const val CONST = 5
    /** [v128, v128] -> v128: a word by `shuffle`(a.lo, a.hi, b.lo, b.hi, its eight indices) */
    const val SHUFFLE = 6
    /** [v128, v128] -> v128: a word by `swizzle`(a.lo, a.hi, the indices' word) */
    const val SWIZZLE = 7
    /** [scalar] -> v128: both words [NAME] (Int) -> Long of it (a 64-bit lane: the scalar) */
    const val SPLAT = 8
    /** [v128] -> scalar: lane (immediate) */
    const val EXTRACT = 9
    /** [v128, scalar] -> v128: lane (immediate) */
    const val REPLACE = 10
    /** [v128] -> v128: each word [NAME] (Long) -> Long of the operand's */
    const val W1 = 11
    /** [v128, v128] -> v128: each word [NAME] (Long, Long) -> Long of the operands' */
    const val W2 = 12
    /** [v128, v128, v128] -> v128: the first's bits where the third's are set, the second's elsewhere */
    const val BITSELECT = 13
    /** [v128] -> i32: [NAME] (lo, hi) -> Int */
    const val TEST = 14
    /** [addr, v128] -> v128: a lane (immediate) read from memory */
    const val LOAD_LANE = 15
    /** [addr, v128] -> []: a lane (immediate) written to memory */
    const val STORE_LANE = 16
    /** [addr] -> v128: the low 32 or 64 bits, the rest zero */
    const val LOAD_ZERO = 17
    /** [v128] -> v128: the low word [NAME] (lo, hi) -> Long, the high word zero */
    const val ZERO2 = 18
    /** [v128] -> v128: the words [NAME] (Int) -> Long of the two halves of the operand's low word */
    const val LOW = 19
    /** as [LOW], of the operand's high word */
    const val HIGH = 20
    /** [v128, v128] -> v128: the low word [NAME] (a.lo, a.hi), the high word [NAME] (b.lo, b.hi) */
    const val NARROW = 21
    /** [v128, i32] -> v128: each word [NAME] (Long, Int) -> Long */
    const val SHIFT = 22
    /** [v128, v128] -> v128: the words [NAME] (Int, Int) -> Long of the halves of the operands' low words */
    const val MUL_LOW = 23
    /** as [MUL_LOW], of the operands' high words */
    const val MUL_HIGH = 24

    /** By 0xFD opcode: what kind of instruction it is (0: none). */
    @JvmField val KIND = byteArrayOf(
         1,  2,  2,  2,  2,  2,  2,  3,  3,  3,  3,  4,  5,  6,  7,  8,
         8,  8,  8,  8,  8,  9,  9, 10,  9,  9, 10,  9, 10,  9, 10,  9,
        10,  9, 10, 12, 12, 12, 12, 12, 12, 12, 12, 12, 12, 12, 12, 12,
        12, 12, 12, 12, 12, 12, 12, 12, 12, 12, 12, 12, 12, 12, 12, 12,
        12, 12, 12, 12, 12, 12, 12, 12, 12, 12, 12, 12, 12, 11, 12, 12,
        12, 12, 13, 14, 15, 15, 15, 15, 16, 16, 16, 16, 17, 17, 18, 19,
        11, 11, 11, 14, 14, 21, 21, 11, 11, 11, 11, 22, 22, 22, 12, 12,
        12, 12, 12, 12, 11, 11, 12, 12, 12, 12, 11, 12, 11, 11, 11, 11,
        11, 11, 12, 14, 14, 21, 21, 19, 20, 19, 20, 22, 22, 22, 12, 12,
        12, 12, 12, 12, 11, 12, 12, 12, 12, 12,  0, 12, 23, 24, 23, 24,
        11, 11,  0, 14, 14,  0,  0, 19, 20, 19, 20, 22, 22, 22, 12,  0,
         0, 12,  0,  0,  0, 12, 12, 12, 12, 12, 12,  0, 23, 24, 23, 24,
        11, 11,  0, 14, 14,  0,  0, 19, 20, 19, 20, 22, 22, 22, 12,  0,
         0, 12,  0,  0,  0, 12, 12, 12, 12, 12, 12, 12, 23, 24, 23, 24,
        11, 11,  0, 11, 12, 12, 12, 12, 12, 12, 12, 12, 11, 11,  0, 11,
        12, 12, 12, 12, 12, 12, 12, 12, 11, 11, 11, 11, 18, 18, 19, 19,
    )

    /** By 0xFD opcode: the bits of a lane, for the instructions of one lane (splats, lanes read and written, the loads of part of a vector). */
    @JvmField val LANE = byteArrayOf(
         0,  0,  0,  0,  0,  0,  0,  8, 16, 32, 64,  0,  0,  0,  0,  8,
        16, 32, 64, 32, 64,  8,  8,  8, 16, 16, 16, 32, 32, 64, 64, 32,
        32, 64, 64,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  8, 16, 32, 64,  8, 16, 32, 64, 32, 64,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
    )

    /** By 0xFD opcode: the bytes a memory instruction accesses at most aligned (its natural alignment). */
    @JvmField val NATURAL = byteArrayOf(
        16,  8,  8,  8,  8,  8,  8,  1,  2,  4,  8, 16,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  1,  2,  4,  8,  1,  2,  4,  8,  4,  8,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
         0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,  0,
    )

    /** By 0xFD opcode: the ints after the interpreter's instruction. */
    @JvmField val IMMS = byteArrayOf(
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 4, 4, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        1, 1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
    )

    /** By 0xFD opcode: the scalar's value type, for a splat or a lane read or replaced. */
    @JvmField val SCALAR = intArrayOf(
           0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0, 0x7F,
        0x7F, 0x7F, 0x7E, 0x7D, 0x7C, 0x7F, 0x7F, 0x7F, 0x7F, 0x7F, 0x7F, 0x7F, 0x7F, 0x7E, 0x7E, 0x7D,
        0x7D, 0x7C, 0x7C,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,
           0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,
           0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,
           0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,
           0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,
           0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,
           0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,
           0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,
           0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,
           0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,
           0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,
           0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,
           0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,
           0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,    0,
    )

    /** By 0xFD opcode: the function of [SimdOps] that computes a word of its result (null: none, or code in place). */
    @JvmField val NAME = arrayOfNulls<String>(256).also { n ->
        n[0x01] = "i16ExtendI8S"
        n[0x02] = "i16ExtendI8U"
        n[0x03] = "i32ExtendI16S"
        n[0x04] = "i32ExtendI16U"
        n[0x05] = "i64ExtendI32S"
        n[0x06] = "i64ExtendI32U"
        n[0x07] = "i8Splat"
        n[0x08] = "i16Splat"
        n[0x09] = "i32Splat"
        n[0x0D] = "shuffle"
        n[0x0E] = "swizzle"
        n[0x0F] = "i8Splat"
        n[0x10] = "i16Splat"
        n[0x11] = "i32Splat"
        n[0x13] = "i32Splat"
        n[0x23] = "i8Eq"
        n[0x24] = "i8Ne"
        n[0x25] = "i8LtS"
        n[0x26] = "i8LtU"
        n[0x27] = "i8GtS"
        n[0x28] = "i8GtU"
        n[0x29] = "i8LeS"
        n[0x2A] = "i8LeU"
        n[0x2B] = "i8GeS"
        n[0x2C] = "i8GeU"
        n[0x2D] = "i16Eq"
        n[0x2E] = "i16Ne"
        n[0x2F] = "i16LtS"
        n[0x30] = "i16LtU"
        n[0x31] = "i16GtS"
        n[0x32] = "i16GtU"
        n[0x33] = "i16LeS"
        n[0x34] = "i16LeU"
        n[0x35] = "i16GeS"
        n[0x36] = "i16GeU"
        n[0x37] = "i32Eq"
        n[0x38] = "i32Ne"
        n[0x39] = "i32LtS"
        n[0x3A] = "i32LtU"
        n[0x3B] = "i32GtS"
        n[0x3C] = "i32GtU"
        n[0x3D] = "i32LeS"
        n[0x3E] = "i32LeU"
        n[0x3F] = "i32GeS"
        n[0x40] = "i32GeU"
        n[0x41] = "f32Eq"
        n[0x42] = "f32Ne"
        n[0x43] = "f32Lt"
        n[0x44] = "f32Gt"
        n[0x45] = "f32Le"
        n[0x46] = "f32Ge"
        n[0x47] = "f64Eq"
        n[0x48] = "f64Ne"
        n[0x49] = "f64Lt"
        n[0x4A] = "f64Gt"
        n[0x4B] = "f64Le"
        n[0x4C] = "f64Ge"
        n[0x4D] = "not"
        n[0x4E] = "and"
        n[0x4F] = "andnot"
        n[0x50] = "or"
        n[0x51] = "xor"
        n[0x53] = "anyTrue"
        n[0x5E] = "f32DemoteF64"
        n[0x5F] = "f64PromoteF32"
        n[0x60] = "i8Abs"
        n[0x61] = "i8Neg"
        n[0x62] = "i8Popcnt"
        n[0x63] = "i8AllTrue"
        n[0x64] = "i8Bitmask"
        n[0x65] = "i8NarrowI16S"
        n[0x66] = "i8NarrowI16U"
        n[0x67] = "f32Ceil"
        n[0x68] = "f32Floor"
        n[0x69] = "f32Trunc"
        n[0x6A] = "f32Nearest"
        n[0x6B] = "i8Shl"
        n[0x6C] = "i8ShrS"
        n[0x6D] = "i8ShrU"
        n[0x6E] = "i8Add"
        n[0x6F] = "i8AddSatS"
        n[0x70] = "i8AddSatU"
        n[0x71] = "i8Sub"
        n[0x72] = "i8SubSatS"
        n[0x73] = "i8SubSatU"
        n[0x74] = "f64Ceil"
        n[0x75] = "f64Floor"
        n[0x76] = "i8MinS"
        n[0x77] = "i8MinU"
        n[0x78] = "i8MaxS"
        n[0x79] = "i8MaxU"
        n[0x7A] = "f64Trunc"
        n[0x7B] = "i8AvgrU"
        n[0x7C] = "i16ExtaddI8S"
        n[0x7D] = "i16ExtaddI8U"
        n[0x7E] = "i32ExtaddI16S"
        n[0x7F] = "i32ExtaddI16U"
        n[0x80] = "i16Abs"
        n[0x81] = "i16Neg"
        n[0x82] = "i16Q15mulrSatS"
        n[0x83] = "i16AllTrue"
        n[0x84] = "i16Bitmask"
        n[0x85] = "i16NarrowI32S"
        n[0x86] = "i16NarrowI32U"
        n[0x87] = "i16ExtendI8S"
        n[0x88] = "i16ExtendI8S"
        n[0x89] = "i16ExtendI8U"
        n[0x8A] = "i16ExtendI8U"
        n[0x8B] = "i16Shl"
        n[0x8C] = "i16ShrS"
        n[0x8D] = "i16ShrU"
        n[0x8E] = "i16Add"
        n[0x8F] = "i16AddSatS"
        n[0x90] = "i16AddSatU"
        n[0x91] = "i16Sub"
        n[0x92] = "i16SubSatS"
        n[0x93] = "i16SubSatU"
        n[0x94] = "f64Nearest"
        n[0x95] = "i16Mul"
        n[0x96] = "i16MinS"
        n[0x97] = "i16MinU"
        n[0x98] = "i16MaxS"
        n[0x99] = "i16MaxU"
        n[0x9B] = "i16AvgrU"
        n[0x9C] = "i16ExtmulI8S"
        n[0x9D] = "i16ExtmulI8S"
        n[0x9E] = "i16ExtmulI8U"
        n[0x9F] = "i16ExtmulI8U"
        n[0xA0] = "i32Abs"
        n[0xA1] = "i32Neg"
        n[0xA3] = "i32AllTrue"
        n[0xA4] = "i32Bitmask"
        n[0xA7] = "i32ExtendI16S"
        n[0xA8] = "i32ExtendI16S"
        n[0xA9] = "i32ExtendI16U"
        n[0xAA] = "i32ExtendI16U"
        n[0xAB] = "i32Shl"
        n[0xAC] = "i32ShrS"
        n[0xAD] = "i32ShrU"
        n[0xAE] = "i32Add"
        n[0xB1] = "i32Sub"
        n[0xB5] = "i32Mul"
        n[0xB6] = "i32MinS"
        n[0xB7] = "i32MinU"
        n[0xB8] = "i32MaxS"
        n[0xB9] = "i32MaxU"
        n[0xBA] = "i32DotI16S"
        n[0xBC] = "i32ExtmulI16S"
        n[0xBD] = "i32ExtmulI16S"
        n[0xBE] = "i32ExtmulI16U"
        n[0xBF] = "i32ExtmulI16U"
        n[0xC0] = "i64Abs"
        n[0xC1] = "i64Neg"
        n[0xC3] = "i64AllTrue"
        n[0xC4] = "i64Bitmask"
        n[0xC7] = "i64ExtendI32S"
        n[0xC8] = "i64ExtendI32S"
        n[0xC9] = "i64ExtendI32U"
        n[0xCA] = "i64ExtendI32U"
        n[0xCB] = "i64Shl"
        n[0xCC] = "i64ShrS"
        n[0xCD] = "i64ShrU"
        n[0xCE] = "i64Add"
        n[0xD1] = "i64Sub"
        n[0xD5] = "i64Mul"
        n[0xD6] = "i64Eq"
        n[0xD7] = "i64Ne"
        n[0xD8] = "i64LtS"
        n[0xD9] = "i64GtS"
        n[0xDA] = "i64LeS"
        n[0xDB] = "i64GeS"
        n[0xDC] = "i64ExtmulI32S"
        n[0xDD] = "i64ExtmulI32S"
        n[0xDE] = "i64ExtmulI32U"
        n[0xDF] = "i64ExtmulI32U"
        n[0xE0] = "f32Abs"
        n[0xE1] = "f32Neg"
        n[0xE3] = "f32Sqrt"
        n[0xE4] = "f32Add"
        n[0xE5] = "f32Sub"
        n[0xE6] = "f32Mul"
        n[0xE7] = "f32Div"
        n[0xE8] = "f32Min"
        n[0xE9] = "f32Max"
        n[0xEA] = "f32Pmin"
        n[0xEB] = "f32Pmax"
        n[0xEC] = "f64Abs"
        n[0xED] = "f64Neg"
        n[0xEF] = "f64Sqrt"
        n[0xF0] = "f64Add"
        n[0xF1] = "f64Sub"
        n[0xF2] = "f64Mul"
        n[0xF3] = "f64Div"
        n[0xF4] = "f64Min"
        n[0xF5] = "f64Max"
        n[0xF6] = "f64Pmin"
        n[0xF7] = "f64Pmax"
        n[0xF8] = "i32TruncSatF32S"
        n[0xF9] = "i32TruncSatF32U"
        n[0xFA] = "f32ConvertI32S"
        n[0xFB] = "f32ConvertI32U"
        n[0xFC] = "i32TruncSatF64S"
        n[0xFD] = "i32TruncSatF64U"
        n[0xFE] = "f64ConvertI32S"
        n[0xFF] = "f64ConvertI32U"
    }

    /** The descriptor of [NAME]'s function for an instruction of [kind]. */
    @JvmStatic
    fun descriptor(kind: Int): String = when (kind) {
        W1 -> "(J)J"
        W2, ZERO2, NARROW -> "(JJ)J"
        TEST -> "(JJ)I"
        SHIFT -> "(JI)J"
        LOAD_EXT, LOAD_SPLAT, SPLAT, LOW, HIGH -> "(I)J"
        MUL_LOW, MUL_HIGH -> "(II)J"
        SWIZZLE -> "(JJJ)J"
        SHUFFLE -> "(JJJJJ)J"
        else -> throw IllegalArgumentException("kind $kind")
    }

    private const val M32 = 0xFFFFFFFFL

    private fun word(low: Int, high: Int): Long = (low.toLong() and M32) or (high.toLong() shl 32)

    /** A lane of [bits] bits of [v] in place of the one at bit [at] of [word]. */
    @JvmStatic
    fun replaced(word: Long, at: Int, bits: Int, v: Long): Long {
        val mask = (1L shl bits) - 1
        return (word and (mask shl at).inv()) or ((v and mask) shl at)
    }

    /**
     * The interpreter's instruction [op], its immediates at [pc] of [c], on the stack [s] whose top is [sp]: the new
     * top. A v128 is two slots, the low word below the high.
     */
    @JvmStatic
    fun exec(op: Int, c: IntArray, pc: Int, s: LongArray, sp: Int, mem: WasmMemory?): Int {
        val sub = op - Op.SIMD
        when (KIND[sub].toInt()) {
            W1 -> {
                s[sp - 2] = SimdOps.w1(sub, s[sp - 2])
                s[sp - 1] = SimdOps.w1(sub, s[sp - 1])
                return sp
            }
            W2 -> {
                s[sp - 4] = SimdOps.w2(sub, s[sp - 4], s[sp - 2])
                s[sp - 3] = SimdOps.w2(sub, s[sp - 3], s[sp - 1])
                return sp - 2
            }
            BITSELECT -> {
                val lo = s[sp - 2]
                val hi = s[sp - 1]
                s[sp - 6] = (s[sp - 6] and lo) or (s[sp - 4] and lo.inv())
                s[sp - 5] = (s[sp - 5] and hi) or (s[sp - 3] and hi.inv())
                return sp - 4
            }
            TEST -> {
                s[sp - 2] = SimdOps.test(sub, s[sp - 2], s[sp - 1]).toLong()
                return sp - 1
            }
            SHIFT -> {
                val n = s[sp - 1].toInt()
                s[sp - 3] = SimdOps.shift(sub, s[sp - 3], n)
                s[sp - 2] = SimdOps.shift(sub, s[sp - 2], n)
                return sp - 1
            }
            SPLAT -> {
                val w = if (LANE[sub].toInt() == 64) s[sp - 1] else SimdOps.half(sub, s[sp - 1].toInt())
                s[sp - 1] = w
                s[sp] = w
                return sp + 1
            }
            CONST -> {
                s[sp] = word(c[pc], c[pc + 1])
                s[sp + 1] = word(c[pc + 2], c[pc + 3])
                return sp + 2
            }
            EXTRACT -> {
                val at = c[pc] * LANE[sub]
                val w = s[sp - 2 + (at ushr 6)] ushr (at and 63)
                s[sp - 2] = when (sub) {
                    0x15 -> w.toByte().toLong()
                    0x16 -> w and 0xFF
                    0x18 -> w.toShort().toLong()
                    0x19 -> w and 0xFFFF
                    0x1B, 0x1F -> w.toInt().toLong()
                    else -> w
                }
                return sp - 1
            }
            REPLACE -> {
                val bits = LANE[sub].toInt()
                val at = c[pc] * bits
                val i = sp - 3 + (at ushr 6)
                s[i] = if (bits == 64) s[sp - 1] else replaced(s[i], at and 63, bits, s[sp - 1])
                return sp - 1
            }
            LOW, HIGH -> {
                val a = s[if (KIND[sub].toInt() == LOW) sp - 2 else sp - 1]
                s[sp - 2] = SimdOps.half(sub, a.toInt())
                s[sp - 1] = SimdOps.half(sub, (a ushr 32).toInt())
                return sp
            }
            ZERO2 -> {
                s[sp - 2] = SimdOps.pair(sub, s[sp - 2], s[sp - 1])
                s[sp - 1] = 0L
                return sp
            }
            NARROW -> {
                val lo = SimdOps.pair(sub, s[sp - 4], s[sp - 3])
                val hi = SimdOps.pair(sub, s[sp - 2], s[sp - 1])
                s[sp - 4] = lo
                s[sp - 3] = hi
                return sp - 2
            }
            MUL_LOW, MUL_HIGH -> {
                val k = if (KIND[sub].toInt() == MUL_LOW) 0 else 1
                val a = s[sp - 4 + k]
                val b = s[sp - 2 + k]
                s[sp - 4] = SimdOps.mul(sub, a.toInt(), b.toInt())
                s[sp - 3] = SimdOps.mul(sub, (a ushr 32).toInt(), (b ushr 32).toInt())
                return sp - 2
            }
            SWIZZLE -> {
                val lo = s[sp - 4]
                val hi = s[sp - 3]
                s[sp - 4] = SimdOps.swizzle(lo, hi, s[sp - 2])
                s[sp - 3] = SimdOps.swizzle(lo, hi, s[sp - 1])
                return sp - 2
            }
            SHUFFLE -> {
                val alo = s[sp - 4]
                val ahi = s[sp - 3]
                val blo = s[sp - 2]
                val bhi = s[sp - 1]
                s[sp - 4] = SimdOps.shuffle(alo, ahi, blo, bhi, word(c[pc], c[pc + 1]))
                s[sp - 3] = SimdOps.shuffle(alo, ahi, blo, bhi, word(c[pc + 2], c[pc + 3]))
                return sp - 2
            }
            else -> return memory(sub, c, pc, s, sp, mem ?: throw WasmTrap("out of bounds memory access"))
        }
    }

    /** The effective address of an access of [size] bytes, or the trap. */
    private fun addr(mem: WasmMemory, base: Long, offset: Int, size: Int): Int {
        val ea = (base and M32) + (offset.toLong() and M32)
        if (ea + size > mem.bytes.size) throw WasmTrap("out of bounds memory access")
        return ea.toInt()
    }

    /** The [bits] bits at [ea] of [b], unsigned. */
    private fun read(b: ByteArray, ea: Int, bits: Int): Long = when (bits) {
        8 -> b[ea].toLong() and 0xFF
        16 -> LE.i16(b, ea).toLong() and 0xFFFF
        32 -> LE.i32(b, ea).toLong() and M32
        else -> LE.i64(b, ea)
    }

    private fun memory(sub: Int, c: IntArray, pc: Int, s: LongArray, sp: Int, mem: WasmMemory): Int {
        val bits = LANE[sub].toInt()
        when (KIND[sub].toInt()) {
            LOAD -> {
                val ea = addr(mem, s[sp - 1], c[pc], 16)
                s[sp - 1] = LE.i64(mem.bytes, ea)
                s[sp] = LE.i64(mem.bytes, ea + 8)
                return sp + 1
            }
            LOAD_EXT -> {
                val v = LE.i64(mem.bytes, addr(mem, s[sp - 1], c[pc], 8))
                s[sp - 1] = SimdOps.half(sub, v.toInt())
                s[sp] = SimdOps.half(sub, (v ushr 32).toInt())
                return sp + 1
            }
            LOAD_SPLAT -> {
                val v = read(mem.bytes, addr(mem, s[sp - 1], c[pc], bits / 8), bits)
                val w = if (bits == 64) v else SimdOps.half(sub, v.toInt())
                s[sp - 1] = w
                s[sp] = w
                return sp + 1
            }
            LOAD_ZERO -> {
                s[sp - 1] = read(mem.bytes, addr(mem, s[sp - 1], c[pc], bits / 8), bits)
                s[sp] = 0L
                return sp + 1
            }
            STORE -> {
                val ea = addr(mem, s[sp - 3], c[pc], 16)
                LE.set64(mem.bytes, ea, s[sp - 2])
                LE.set64(mem.bytes, ea + 8, s[sp - 1])
                return sp - 3
            }
            LOAD_LANE -> {
                val v = read(mem.bytes, addr(mem, s[sp - 3], c[pc], bits / 8), bits)
                val at = c[pc + 1] * bits
                var lo = s[sp - 2]
                var hi = s[sp - 1]
                if (at < 64) lo = if (bits == 64) v else replaced(lo, at, bits, v)
                else hi = if (bits == 64) v else replaced(hi, at - 64, bits, v)
                s[sp - 3] = lo
                s[sp - 2] = hi
                return sp - 1
            }
            STORE_LANE -> {
                val ea = addr(mem, s[sp - 3], c[pc], bits / 8)
                val at = c[pc + 1] * bits
                val v = s[sp - 2 + (at ushr 6)] ushr (at and 63)
                when (bits) {
                    8 -> mem.bytes[ea] = v.toByte()
                    16 -> LE.set16(mem.bytes, ea, v.toInt())
                    32 -> LE.set32(mem.bytes, ea, v.toInt())
                    else -> LE.set64(mem.bytes, ea, v)
                }
                return sp - 3
            }
            else -> throw IllegalStateException("simd opcode $sub")
        }
    }
}

/**
 * The vector instructions' arithmetic, a 64-bit word of a v128 at a time (the lanes of the word, lane 0 its lowest
 * bits): what [Simd.NAME] names for compiled code to call, and the dispatchers by 0xFD opcode the interpreter calls
 * ([w1], [w2], [test], [pair], [half], [shift], [mul]). Floats are bits, as everywhere here, and follow [Numeric]'s
 * rules for NaNs.
 */
internal object SimdOps {
    private const val M32 = 0xFFFFFFFFL

    // ------------------------------------------------------------------ the lanes of a word

    /** Each 8-bit lane of [a], sign-extended, through [f]. */
    private inline fun map8(a: Long, f: (Int) -> Int): Long {
        var r = 0L
        var i = 0
        while (i < 64) {
            r = r or ((f((a shr i).toByte().toInt()).toLong() and 0xFF) shl i)
            i += 8
        }
        return r
    }

    private inline fun map8u(a: Long, f: (Int) -> Int): Long {
        var r = 0L
        var i = 0
        while (i < 64) {
            r = r or ((f((a ushr i).toInt() and 0xFF).toLong() and 0xFF) shl i)
            i += 8
        }
        return r
    }

    private inline fun zip8(a: Long, b: Long, f: (Int, Int) -> Int): Long {
        var r = 0L
        var i = 0
        while (i < 64) {
            r = r or ((f((a shr i).toByte().toInt(), (b shr i).toByte().toInt()).toLong() and 0xFF) shl i)
            i += 8
        }
        return r
    }

    private inline fun zip8u(a: Long, b: Long, f: (Int, Int) -> Int): Long {
        var r = 0L
        var i = 0
        while (i < 64) {
            r = r or ((f((a ushr i).toInt() and 0xFF, (b ushr i).toInt() and 0xFF).toLong() and 0xFF) shl i)
            i += 8
        }
        return r
    }

    private inline fun map16(a: Long, f: (Int) -> Int): Long {
        var r = 0L
        var i = 0
        while (i < 64) {
            r = r or ((f((a shr i).toShort().toInt()).toLong() and 0xFFFF) shl i)
            i += 16
        }
        return r
    }

    private inline fun map16u(a: Long, f: (Int) -> Int): Long {
        var r = 0L
        var i = 0
        while (i < 64) {
            r = r or ((f((a ushr i).toInt() and 0xFFFF).toLong() and 0xFFFF) shl i)
            i += 16
        }
        return r
    }

    private inline fun zip16(a: Long, b: Long, f: (Int, Int) -> Int): Long {
        var r = 0L
        var i = 0
        while (i < 64) {
            r = r or ((f((a shr i).toShort().toInt(), (b shr i).toShort().toInt()).toLong() and 0xFFFF) shl i)
            i += 16
        }
        return r
    }

    private inline fun zip16u(a: Long, b: Long, f: (Int, Int) -> Int): Long {
        var r = 0L
        var i = 0
        while (i < 64) {
            r = r or ((f((a ushr i).toInt() and 0xFFFF, (b ushr i).toInt() and 0xFFFF).toLong() and 0xFFFF) shl i)
            i += 16
        }
        return r
    }

    private inline fun map32(a: Long, f: (Int) -> Int): Long =
        (f(a.toInt()).toLong() and M32) or (f((a ushr 32).toInt()).toLong() shl 32)

    private inline fun zip32(a: Long, b: Long, f: (Int, Int) -> Int): Long =
        (f(a.toInt(), b.toInt()).toLong() and M32) or (f((a ushr 32).toInt(), (b ushr 32).toInt()).toLong() shl 32)

    /** A lane of a comparison: all ones where it holds. */
    private fun m(v: Boolean): Int = if (v) -1 else 0
    private fun ml(v: Boolean): Long = if (v) -1L else 0L
    private fun f(bits: Int): Float = java.lang.Float.intBitsToFloat(bits)
    private fun fb(v: Float): Int = java.lang.Float.floatToRawIntBits(v)
    private fun d(bits: Long): Double = java.lang.Double.longBitsToDouble(bits)
    private fun db(v: Double): Long = java.lang.Double.doubleToRawLongBits(v)
    /** A scalar instruction of [Numeric]'s on a 32-bit lane. */
    private fun num(op: Int, bits: Int): Int = Numeric.un(op, bits.toLong()).toInt()

    // ------------------------------------------------------------------ bits

    @JvmStatic fun not(a: Long): Long = a.inv()
    @JvmStatic fun and(a: Long, b: Long): Long = a and b
    @JvmStatic fun andnot(a: Long, b: Long): Long = a and b.inv()
    @JvmStatic fun or(a: Long, b: Long): Long = a or b
    @JvmStatic fun xor(a: Long, b: Long): Long = a xor b

    // ------------------------------------------------------------------ i8x16

    @JvmStatic fun i8Eq(a: Long, b: Long): Long = zip8(a, b) { x, y -> m(x == y) }
    @JvmStatic fun i8Ne(a: Long, b: Long): Long = zip8(a, b) { x, y -> m(x != y) }
    @JvmStatic fun i8LtS(a: Long, b: Long): Long = zip8(a, b) { x, y -> m(x < y) }
    @JvmStatic fun i8LtU(a: Long, b: Long): Long = zip8u(a, b) { x, y -> m(x < y) }
    @JvmStatic fun i8GtS(a: Long, b: Long): Long = zip8(a, b) { x, y -> m(x > y) }
    @JvmStatic fun i8GtU(a: Long, b: Long): Long = zip8u(a, b) { x, y -> m(x > y) }
    @JvmStatic fun i8LeS(a: Long, b: Long): Long = zip8(a, b) { x, y -> m(x <= y) }
    @JvmStatic fun i8LeU(a: Long, b: Long): Long = zip8u(a, b) { x, y -> m(x <= y) }
    @JvmStatic fun i8GeS(a: Long, b: Long): Long = zip8(a, b) { x, y -> m(x >= y) }
    @JvmStatic fun i8GeU(a: Long, b: Long): Long = zip8u(a, b) { x, y -> m(x >= y) }
    @JvmStatic fun i8Abs(a: Long): Long = map8(a) { if (it < 0) -it else it }
    @JvmStatic fun i8Neg(a: Long): Long = map8(a) { -it }
    @JvmStatic fun i8Popcnt(a: Long): Long = map8u(a) { Integer.bitCount(it) }
    @JvmStatic fun i8Shl(a: Long, n: Int): Long = map8u(a) { it shl (n and 7) }
    @JvmStatic fun i8ShrS(a: Long, n: Int): Long = map8(a) { it shr (n and 7) }
    @JvmStatic fun i8ShrU(a: Long, n: Int): Long = map8u(a) { it ushr (n and 7) }
    @JvmStatic fun i8Add(a: Long, b: Long): Long = zip8(a, b) { x, y -> x + y }
    @JvmStatic fun i8AddSatS(a: Long, b: Long): Long = zip8(a, b) { x, y -> (x + y).coerceIn(-128, 127) }
    @JvmStatic fun i8AddSatU(a: Long, b: Long): Long = zip8u(a, b) { x, y -> minOf(x + y, 255) }
    @JvmStatic fun i8Sub(a: Long, b: Long): Long = zip8(a, b) { x, y -> x - y }
    @JvmStatic fun i8SubSatS(a: Long, b: Long): Long = zip8(a, b) { x, y -> (x - y).coerceIn(-128, 127) }
    @JvmStatic fun i8SubSatU(a: Long, b: Long): Long = zip8u(a, b) { x, y -> maxOf(x - y, 0) }
    @JvmStatic fun i8MinS(a: Long, b: Long): Long = zip8(a, b) { x, y -> minOf(x, y) }
    @JvmStatic fun i8MinU(a: Long, b: Long): Long = zip8u(a, b) { x, y -> minOf(x, y) }
    @JvmStatic fun i8MaxS(a: Long, b: Long): Long = zip8(a, b) { x, y -> maxOf(x, y) }
    @JvmStatic fun i8MaxU(a: Long, b: Long): Long = zip8u(a, b) { x, y -> maxOf(x, y) }
    @JvmStatic fun i8AvgrU(a: Long, b: Long): Long = zip8u(a, b) { x, y -> (x + y + 1) shr 1 }
    @JvmStatic fun i8Splat(v: Int): Long = (v.toLong() and 0xFF) * 0x0101010101010101L

    /** The 16-bit lanes of a word's bytes saturated, signed: the bytes of [lo]'s four lanes, then of [hi]'s. */
    @JvmStatic fun i8NarrowI16S(lo: Long, hi: Long): Long = narrow16(lo, hi, -128, 127)
    @JvmStatic fun i8NarrowI16U(lo: Long, hi: Long): Long = narrow16(lo, hi, 0, 255)

    private fun narrow16(lo: Long, hi: Long, min: Int, max: Int): Long {
        var r = 0L
        for (k in 0 until 4) {
            r = r or ((((lo shr (16 * k)).toShort().toInt().coerceIn(min, max)).toLong() and 0xFF) shl (8 * k))
            r = r or ((((hi shr (16 * k)).toShort().toInt().coerceIn(min, max)).toLong() and 0xFF) shl (32 + 8 * k))
        }
        return r
    }

    // ------------------------------------------------------------------ i16x8

    @JvmStatic fun i16Eq(a: Long, b: Long): Long = zip16(a, b) { x, y -> m(x == y) }
    @JvmStatic fun i16Ne(a: Long, b: Long): Long = zip16(a, b) { x, y -> m(x != y) }
    @JvmStatic fun i16LtS(a: Long, b: Long): Long = zip16(a, b) { x, y -> m(x < y) }
    @JvmStatic fun i16LtU(a: Long, b: Long): Long = zip16u(a, b) { x, y -> m(x < y) }
    @JvmStatic fun i16GtS(a: Long, b: Long): Long = zip16(a, b) { x, y -> m(x > y) }
    @JvmStatic fun i16GtU(a: Long, b: Long): Long = zip16u(a, b) { x, y -> m(x > y) }
    @JvmStatic fun i16LeS(a: Long, b: Long): Long = zip16(a, b) { x, y -> m(x <= y) }
    @JvmStatic fun i16LeU(a: Long, b: Long): Long = zip16u(a, b) { x, y -> m(x <= y) }
    @JvmStatic fun i16GeS(a: Long, b: Long): Long = zip16(a, b) { x, y -> m(x >= y) }
    @JvmStatic fun i16GeU(a: Long, b: Long): Long = zip16u(a, b) { x, y -> m(x >= y) }
    @JvmStatic fun i16Abs(a: Long): Long = map16(a) { if (it < 0) -it else it }
    @JvmStatic fun i16Neg(a: Long): Long = map16(a) { -it }
    @JvmStatic fun i16Shl(a: Long, n: Int): Long = map16u(a) { it shl (n and 15) }
    @JvmStatic fun i16ShrS(a: Long, n: Int): Long = map16(a) { it shr (n and 15) }
    @JvmStatic fun i16ShrU(a: Long, n: Int): Long = map16u(a) { it ushr (n and 15) }
    @JvmStatic fun i16Add(a: Long, b: Long): Long = zip16(a, b) { x, y -> x + y }
    @JvmStatic fun i16AddSatS(a: Long, b: Long): Long = zip16(a, b) { x, y -> (x + y).coerceIn(-32768, 32767) }
    @JvmStatic fun i16AddSatU(a: Long, b: Long): Long = zip16u(a, b) { x, y -> minOf(x + y, 65535) }
    @JvmStatic fun i16Sub(a: Long, b: Long): Long = zip16(a, b) { x, y -> x - y }
    @JvmStatic fun i16SubSatS(a: Long, b: Long): Long = zip16(a, b) { x, y -> (x - y).coerceIn(-32768, 32767) }
    @JvmStatic fun i16SubSatU(a: Long, b: Long): Long = zip16u(a, b) { x, y -> maxOf(x - y, 0) }
    @JvmStatic fun i16Mul(a: Long, b: Long): Long = zip16(a, b) { x, y -> x * y }
    @JvmStatic fun i16MinS(a: Long, b: Long): Long = zip16(a, b) { x, y -> minOf(x, y) }
    @JvmStatic fun i16MinU(a: Long, b: Long): Long = zip16u(a, b) { x, y -> minOf(x, y) }
    @JvmStatic fun i16MaxS(a: Long, b: Long): Long = zip16(a, b) { x, y -> maxOf(x, y) }
    @JvmStatic fun i16MaxU(a: Long, b: Long): Long = zip16u(a, b) { x, y -> maxOf(x, y) }
    @JvmStatic fun i16AvgrU(a: Long, b: Long): Long = zip16u(a, b) { x, y -> (x + y + 1) shr 1 }
    @JvmStatic fun i16Q15mulrSatS(a: Long, b: Long): Long = zip16(a, b) { x, y -> ((x * y + 0x4000) shr 15).coerceIn(-32768, 32767) }
    @JvmStatic fun i16Splat(v: Int): Long = (v.toLong() and 0xFFFF) * 0x0001000100010001L
    /** The sums of a word's bytes two by two, as its 16-bit lanes. */
    @JvmStatic fun i16ExtaddI8S(a: Long): Long = map16(a) { it.toByte() + (it shr 8) }
    @JvmStatic fun i16ExtaddI8U(a: Long): Long = map16u(a) { (it and 0xFF) + (it ushr 8) }

    /** Four bytes (the lanes of [h]) as the 16-bit lanes of a word. */
    @JvmStatic fun i16ExtendI8S(h: Int): Long {
        var r = 0L
        for (k in 0 until 4) r = r or (((h shr (8 * k)).toByte().toLong() and 0xFFFF) shl (16 * k))
        return r
    }

    @JvmStatic fun i16ExtendI8U(h: Int): Long {
        var r = 0L
        for (k in 0 until 4) r = r or (((h ushr (8 * k)) and 0xFF).toLong() shl (16 * k))
        return r
    }

    /** The products of the bytes of [a] and [b], as the 16-bit lanes of a word. */
    @JvmStatic fun i16ExtmulI8S(a: Int, b: Int): Long {
        var r = 0L
        for (k in 0 until 4) r = r or ((((a shr (8 * k)).toByte() * (b shr (8 * k)).toByte()).toLong() and 0xFFFF) shl (16 * k))
        return r
    }

    @JvmStatic fun i16ExtmulI8U(a: Int, b: Int): Long {
        var r = 0L
        for (k in 0 until 4) r = r or (((((a ushr (8 * k)) and 0xFF) * ((b ushr (8 * k)) and 0xFF)).toLong() and 0xFFFF) shl (16 * k))
        return r
    }

    @JvmStatic fun i16NarrowI32S(lo: Long, hi: Long): Long = narrow32(lo, hi, -32768, 32767)
    @JvmStatic fun i16NarrowI32U(lo: Long, hi: Long): Long = narrow32(lo, hi, 0, 65535)

    private fun narrow32(lo: Long, hi: Long, min: Int, max: Int): Long =
        (lo.toInt().coerceIn(min, max).toLong() and 0xFFFF) or
            (((lo shr 32).toInt().coerceIn(min, max).toLong() and 0xFFFF) shl 16) or
            ((hi.toInt().coerceIn(min, max).toLong() and 0xFFFF) shl 32) or
            (((hi shr 32).toInt().coerceIn(min, max).toLong() and 0xFFFF) shl 48)

    // ------------------------------------------------------------------ i32x4

    @JvmStatic fun i32Eq(a: Long, b: Long): Long = zip32(a, b) { x, y -> m(x == y) }
    @JvmStatic fun i32Ne(a: Long, b: Long): Long = zip32(a, b) { x, y -> m(x != y) }
    @JvmStatic fun i32LtS(a: Long, b: Long): Long = zip32(a, b) { x, y -> m(x < y) }
    @JvmStatic fun i32LtU(a: Long, b: Long): Long = zip32(a, b) { x, y -> m(Integer.compareUnsigned(x, y) < 0) }
    @JvmStatic fun i32GtS(a: Long, b: Long): Long = zip32(a, b) { x, y -> m(x > y) }
    @JvmStatic fun i32GtU(a: Long, b: Long): Long = zip32(a, b) { x, y -> m(Integer.compareUnsigned(x, y) > 0) }
    @JvmStatic fun i32LeS(a: Long, b: Long): Long = zip32(a, b) { x, y -> m(x <= y) }
    @JvmStatic fun i32LeU(a: Long, b: Long): Long = zip32(a, b) { x, y -> m(Integer.compareUnsigned(x, y) <= 0) }
    @JvmStatic fun i32GeS(a: Long, b: Long): Long = zip32(a, b) { x, y -> m(x >= y) }
    @JvmStatic fun i32GeU(a: Long, b: Long): Long = zip32(a, b) { x, y -> m(Integer.compareUnsigned(x, y) >= 0) }
    @JvmStatic fun i32Abs(a: Long): Long = map32(a) { if (it < 0) -it else it }
    @JvmStatic fun i32Neg(a: Long): Long = map32(a) { -it }
    @JvmStatic fun i32Shl(a: Long, n: Int): Long = map32(a) { it shl n }
    @JvmStatic fun i32ShrS(a: Long, n: Int): Long = map32(a) { it shr n }
    @JvmStatic fun i32ShrU(a: Long, n: Int): Long = map32(a) { it ushr n }
    @JvmStatic fun i32Add(a: Long, b: Long): Long = zip32(a, b) { x, y -> x + y }
    @JvmStatic fun i32Sub(a: Long, b: Long): Long = zip32(a, b) { x, y -> x - y }
    @JvmStatic fun i32Mul(a: Long, b: Long): Long = zip32(a, b) { x, y -> x * y }
    @JvmStatic fun i32MinS(a: Long, b: Long): Long = zip32(a, b) { x, y -> minOf(x, y) }
    @JvmStatic fun i32MinU(a: Long, b: Long): Long = zip32(a, b) { x, y -> if (Integer.compareUnsigned(x, y) <= 0) x else y }
    @JvmStatic fun i32MaxS(a: Long, b: Long): Long = zip32(a, b) { x, y -> maxOf(x, y) }
    @JvmStatic fun i32MaxU(a: Long, b: Long): Long = zip32(a, b) { x, y -> if (Integer.compareUnsigned(x, y) >= 0) x else y }
    /** A 32-bit lane: the sum of the products of its two 16-bit lanes in [a] and [b]. */
    @JvmStatic fun i32DotI16S(a: Long, b: Long): Long = zip32(a, b) { x, y -> x.toShort() * y.toShort() + (x shr 16) * (y shr 16) }
    @JvmStatic fun i32Splat(v: Int): Long = (v.toLong() and M32) * 0x0000000100000001L
    @JvmStatic fun i32ExtaddI16S(a: Long): Long = map32(a) { it.toShort() + (it shr 16) }
    @JvmStatic fun i32ExtaddI16U(a: Long): Long = map32(a) { (it and 0xFFFF) + (it ushr 16) }
    @JvmStatic fun i32ExtendI16S(h: Int): Long = (h.toShort().toLong() and M32) or ((h shr 16).toLong() shl 32)
    @JvmStatic fun i32ExtendI16U(h: Int): Long = (h and 0xFFFF).toLong() or ((h ushr 16).toLong() shl 32)
    @JvmStatic fun i32ExtmulI16S(a: Int, b: Int): Long =
        ((a.toShort() * b.toShort()).toLong() and M32) or (((a shr 16) * (b shr 16)).toLong() shl 32)
    @JvmStatic fun i32ExtmulI16U(a: Int, b: Int): Long =
        (((a and 0xFFFF) * (b and 0xFFFF)).toLong() and M32) or (((a ushr 16) * (b ushr 16)).toLong() shl 32)
    @JvmStatic fun i32TruncSatF32S(a: Long): Long = map32(a) { num(Op.TRUNC_SAT_BASE, it) }
    @JvmStatic fun i32TruncSatF32U(a: Long): Long = map32(a) { num(Op.TRUNC_SAT_BASE + 1, it) }
    /** Two f64s as the 32-bit lanes of a word. */
    @JvmStatic fun i32TruncSatF64S(lo: Long, hi: Long): Long =
        (Numeric.un(Op.TRUNC_SAT_BASE + 2, lo) and M32) or (Numeric.un(Op.TRUNC_SAT_BASE + 2, hi) shl 32)
    @JvmStatic fun i32TruncSatF64U(lo: Long, hi: Long): Long =
        (Numeric.un(Op.TRUNC_SAT_BASE + 3, lo) and M32) or (Numeric.un(Op.TRUNC_SAT_BASE + 3, hi) shl 32)

    // ------------------------------------------------------------------ i64x2

    @JvmStatic fun i64Eq(a: Long, b: Long): Long = ml(a == b)
    @JvmStatic fun i64Ne(a: Long, b: Long): Long = ml(a != b)
    @JvmStatic fun i64LtS(a: Long, b: Long): Long = ml(a < b)
    @JvmStatic fun i64GtS(a: Long, b: Long): Long = ml(a > b)
    @JvmStatic fun i64LeS(a: Long, b: Long): Long = ml(a <= b)
    @JvmStatic fun i64GeS(a: Long, b: Long): Long = ml(a >= b)
    @JvmStatic fun i64Abs(a: Long): Long = if (a < 0) -a else a
    @JvmStatic fun i64Neg(a: Long): Long = -a
    @JvmStatic fun i64Shl(a: Long, n: Int): Long = a shl n
    @JvmStatic fun i64ShrS(a: Long, n: Int): Long = a shr n
    @JvmStatic fun i64ShrU(a: Long, n: Int): Long = a ushr n
    @JvmStatic fun i64Add(a: Long, b: Long): Long = a + b
    @JvmStatic fun i64Sub(a: Long, b: Long): Long = a - b
    @JvmStatic fun i64Mul(a: Long, b: Long): Long = a * b
    @JvmStatic fun i64ExtendI32S(h: Int): Long = h.toLong()
    @JvmStatic fun i64ExtendI32U(h: Int): Long = h.toLong() and M32
    @JvmStatic fun i64ExtmulI32S(a: Int, b: Int): Long = a.toLong() * b.toLong()
    @JvmStatic fun i64ExtmulI32U(a: Int, b: Int): Long = (a.toLong() and M32) * (b.toLong() and M32)

    // ------------------------------------------------------------------ f32x4

    @JvmStatic fun f32Eq(a: Long, b: Long): Long = zip32(a, b) { x, y -> m(f(x) == f(y)) }
    @JvmStatic fun f32Ne(a: Long, b: Long): Long = zip32(a, b) { x, y -> m(f(x) != f(y)) }
    @JvmStatic fun f32Lt(a: Long, b: Long): Long = zip32(a, b) { x, y -> m(f(x) < f(y)) }
    @JvmStatic fun f32Gt(a: Long, b: Long): Long = zip32(a, b) { x, y -> m(f(x) > f(y)) }
    @JvmStatic fun f32Le(a: Long, b: Long): Long = zip32(a, b) { x, y -> m(f(x) <= f(y)) }
    @JvmStatic fun f32Ge(a: Long, b: Long): Long = zip32(a, b) { x, y -> m(f(x) >= f(y)) }
    @JvmStatic fun f32Abs(a: Long): Long = a and 0x7FFFFFFF7FFFFFFFL
    @JvmStatic fun f32Neg(a: Long): Long = a xor (0x80000000L or (0x80000000L shl 32))
    @JvmStatic fun f32Sqrt(a: Long): Long = map32(a) { num(0x91, it) }
    @JvmStatic fun f32Ceil(a: Long): Long = map32(a) { num(0x8D, it) }
    @JvmStatic fun f32Floor(a: Long): Long = map32(a) { num(0x8E, it) }
    @JvmStatic fun f32Trunc(a: Long): Long = map32(a) { num(0x8F, it) }
    @JvmStatic fun f32Nearest(a: Long): Long = map32(a) { num(0x90, it) }
    @JvmStatic fun f32Add(a: Long, b: Long): Long = zip32(a, b) { x, y -> fb(f(x) + f(y)) }
    @JvmStatic fun f32Sub(a: Long, b: Long): Long = zip32(a, b) { x, y -> fb(f(x) - f(y)) }
    @JvmStatic fun f32Mul(a: Long, b: Long): Long = zip32(a, b) { x, y -> fb(f(x) * f(y)) }
    @JvmStatic fun f32Div(a: Long, b: Long): Long = zip32(a, b) { x, y -> fb(f(x) / f(y)) }
    @JvmStatic fun f32Min(a: Long, b: Long): Long = zip32(a, b) { x, y -> Numeric.bin(0x96, x.toLong(), y.toLong()).toInt() }
    @JvmStatic fun f32Max(a: Long, b: Long): Long = zip32(a, b) { x, y -> Numeric.bin(0x97, x.toLong(), y.toLong()).toInt() }
    /** (the second operand where it is the less, the first otherwise: whichever it is, as it is) */
    @JvmStatic fun f32Pmin(a: Long, b: Long): Long = zip32(a, b) { x, y -> if (f(y) < f(x)) y else x }
    @JvmStatic fun f32Pmax(a: Long, b: Long): Long = zip32(a, b) { x, y -> if (f(x) < f(y)) y else x }
    @JvmStatic fun f32ConvertI32S(a: Long): Long = map32(a) { num(0xB2, it) }
    @JvmStatic fun f32ConvertI32U(a: Long): Long = map32(a) { num(0xB3, it) }
    /** Two f64s as the f32 lanes of a word. */
    @JvmStatic fun f32DemoteF64(lo: Long, hi: Long): Long = (Numeric.un(0xB6, lo) and M32) or (Numeric.un(0xB6, hi) shl 32)

    // ------------------------------------------------------------------ f64x2

    @JvmStatic fun f64Eq(a: Long, b: Long): Long = ml(d(a) == d(b))
    @JvmStatic fun f64Ne(a: Long, b: Long): Long = ml(d(a) != d(b))
    @JvmStatic fun f64Lt(a: Long, b: Long): Long = ml(d(a) < d(b))
    @JvmStatic fun f64Gt(a: Long, b: Long): Long = ml(d(a) > d(b))
    @JvmStatic fun f64Le(a: Long, b: Long): Long = ml(d(a) <= d(b))
    @JvmStatic fun f64Ge(a: Long, b: Long): Long = ml(d(a) >= d(b))
    @JvmStatic fun f64Abs(a: Long): Long = a and Long.MAX_VALUE
    @JvmStatic fun f64Neg(a: Long): Long = a xor Long.MIN_VALUE
    @JvmStatic fun f64Sqrt(a: Long): Long = Numeric.un(0x9F, a)
    @JvmStatic fun f64Ceil(a: Long): Long = Numeric.un(0x9B, a)
    @JvmStatic fun f64Floor(a: Long): Long = Numeric.un(0x9C, a)
    @JvmStatic fun f64Trunc(a: Long): Long = Numeric.un(0x9D, a)
    @JvmStatic fun f64Nearest(a: Long): Long = Numeric.un(0x9E, a)
    @JvmStatic fun f64Add(a: Long, b: Long): Long = db(d(a) + d(b))
    @JvmStatic fun f64Sub(a: Long, b: Long): Long = db(d(a) - d(b))
    @JvmStatic fun f64Mul(a: Long, b: Long): Long = db(d(a) * d(b))
    @JvmStatic fun f64Div(a: Long, b: Long): Long = db(d(a) / d(b))
    @JvmStatic fun f64Min(a: Long, b: Long): Long = Numeric.bin(0xA4, a, b)
    @JvmStatic fun f64Max(a: Long, b: Long): Long = Numeric.bin(0xA5, a, b)
    @JvmStatic fun f64Pmin(a: Long, b: Long): Long = if (d(b) < d(a)) b else a
    @JvmStatic fun f64Pmax(a: Long, b: Long): Long = if (d(a) < d(b)) b else a
    @JvmStatic fun f64PromoteF32(h: Int): Long = Numeric.un(0xBB, h.toLong())
    @JvmStatic fun f64ConvertI32S(h: Int): Long = Numeric.un(0xB7, h.toLong())
    @JvmStatic fun f64ConvertI32U(h: Int): Long = Numeric.un(0xB8, h.toLong())

    // ------------------------------------------------------------------ the tests of a whole vector

    @JvmStatic fun anyTrue(lo: Long, hi: Long): Int = if ((lo or hi) != 0L) 1 else 0

    /** Whether no lane of [bits] bits of [w] is zero. */
    private fun full(w: Long, bits: Int): Boolean {
        val mask = (1L shl bits) - 1
        var i = 0
        while (i < 64) {
            if ((w ushr i) and mask == 0L) return false
            i += bits
        }
        return true
    }

    /** The top bits of the lanes of [bits] bits of [w], lane 0's the lowest. */
    private fun tops(w: Long, bits: Int): Int {
        var r = 0
        var k = 0
        var i = bits - 1
        while (i < 64) {
            r = r or (((w ushr i).toInt() and 1) shl k++)
            i += bits
        }
        return r
    }

    @JvmStatic fun i8AllTrue(lo: Long, hi: Long): Int = if (full(lo, 8) && full(hi, 8)) 1 else 0
    @JvmStatic fun i16AllTrue(lo: Long, hi: Long): Int = if (full(lo, 16) && full(hi, 16)) 1 else 0
    @JvmStatic fun i32AllTrue(lo: Long, hi: Long): Int = if (full(lo, 32) && full(hi, 32)) 1 else 0
    @JvmStatic fun i64AllTrue(lo: Long, hi: Long): Int = if (lo != 0L && hi != 0L) 1 else 0

    /**
     * (a byte's top bit at the bottom of its lane, and a product that sums each to its place in the top byte: bit
     * 8k times 2^(56 - 7k) is bit 56 + k, and no two products of other pairs meet)
     */
    private fun tops8(w: Long): Int = ((((w ushr 7) and 0x0101010101010101L) * 0x0102040810204080L) ushr 56).toInt()

    @JvmStatic fun i8Bitmask(lo: Long, hi: Long): Int = tops8(lo) or (tops8(hi) shl 8)
    @JvmStatic fun i16Bitmask(lo: Long, hi: Long): Int = tops(lo, 16) or (tops(hi, 16) shl 4)
    @JvmStatic fun i32Bitmask(lo: Long, hi: Long): Int = tops(lo, 32) or (tops(hi, 32) shl 2)
    @JvmStatic fun i64Bitmask(lo: Long, hi: Long): Int = (lo ushr 63).toInt() or ((hi ushr 63).toInt() shl 1)

    // ------------------------------------------------------------------ bytes picked by indices

    private fun byteOf(w: Long, i: Int): Long = (w ushr ((i and 7) shl 3)) and 0xFF

    /** A word of `i8x16.swizzle`: the bytes of the vector [lo], [hi] the eight indices of [s] name, zero for one past 15. */
    @JvmStatic fun swizzle(lo: Long, hi: Long, s: Long): Long {
        var r = 0L
        var k = 0
        while (k < 64) {
            val i = (s ushr k).toInt() and 0xFF
            if (i < 16) r = r or (byteOf(if (i < 8) lo else hi, i) shl k)
            k += 8
        }
        return r
    }

    /** A word of `i8x16.shuffle`: the bytes of the two vectors, one after the other, that the eight indices of [idx] name. */
    @JvmStatic fun shuffle(alo: Long, ahi: Long, blo: Long, bhi: Long, idx: Long): Long {
        var r = 0L
        var k = 0
        while (k < 64) {
            val i = (idx ushr k).toInt() and 0x1F
            val w = when (i shr 3) {
                0 -> alo
                1 -> ahi
                2 -> blo
                else -> bhi
            }
            r = r or (byteOf(w, i) shl k)
            k += 8
        }
        return r
    }

    // ------------------------------------------------------------------ by 0xFD opcode, for the interpreter

    private fun none(sub: Int): Nothing = throw IllegalStateException("simd opcode $sub")

    /** A word of [Simd.W1]'s result. */
    @JvmStatic fun w1(sub: Int, a: Long): Long = when (sub) {
        0x4D -> not(a)
        0x60 -> i8Abs(a)
        0x61 -> i8Neg(a)
        0x62 -> i8Popcnt(a)
        0x67 -> f32Ceil(a)
        0x68 -> f32Floor(a)
        0x69 -> f32Trunc(a)
        0x6A -> f32Nearest(a)
        0x74 -> f64Ceil(a)
        0x75 -> f64Floor(a)
        0x7A -> f64Trunc(a)
        0x7C -> i16ExtaddI8S(a)
        0x7D -> i16ExtaddI8U(a)
        0x7E -> i32ExtaddI16S(a)
        0x7F -> i32ExtaddI16U(a)
        0x80 -> i16Abs(a)
        0x81 -> i16Neg(a)
        0x94 -> f64Nearest(a)
        0xA0 -> i32Abs(a)
        0xA1 -> i32Neg(a)
        0xC0 -> i64Abs(a)
        0xC1 -> i64Neg(a)
        0xE0 -> f32Abs(a)
        0xE1 -> f32Neg(a)
        0xE3 -> f32Sqrt(a)
        0xEC -> f64Abs(a)
        0xED -> f64Neg(a)
        0xEF -> f64Sqrt(a)
        0xF8 -> i32TruncSatF32S(a)
        0xF9 -> i32TruncSatF32U(a)
        0xFA -> f32ConvertI32S(a)
        0xFB -> f32ConvertI32U(a)
        else -> none(sub)
    }

    /** A word of [Simd.W2]'s result. */
    @JvmStatic fun w2(sub: Int, a: Long, b: Long): Long = when (sub) {
        0x23 -> i8Eq(a, b)
        0x24 -> i8Ne(a, b)
        0x25 -> i8LtS(a, b)
        0x26 -> i8LtU(a, b)
        0x27 -> i8GtS(a, b)
        0x28 -> i8GtU(a, b)
        0x29 -> i8LeS(a, b)
        0x2A -> i8LeU(a, b)
        0x2B -> i8GeS(a, b)
        0x2C -> i8GeU(a, b)
        0x2D -> i16Eq(a, b)
        0x2E -> i16Ne(a, b)
        0x2F -> i16LtS(a, b)
        0x30 -> i16LtU(a, b)
        0x31 -> i16GtS(a, b)
        0x32 -> i16GtU(a, b)
        0x33 -> i16LeS(a, b)
        0x34 -> i16LeU(a, b)
        0x35 -> i16GeS(a, b)
        0x36 -> i16GeU(a, b)
        0x37 -> i32Eq(a, b)
        0x38 -> i32Ne(a, b)
        0x39 -> i32LtS(a, b)
        0x3A -> i32LtU(a, b)
        0x3B -> i32GtS(a, b)
        0x3C -> i32GtU(a, b)
        0x3D -> i32LeS(a, b)
        0x3E -> i32LeU(a, b)
        0x3F -> i32GeS(a, b)
        0x40 -> i32GeU(a, b)
        0x41 -> f32Eq(a, b)
        0x42 -> f32Ne(a, b)
        0x43 -> f32Lt(a, b)
        0x44 -> f32Gt(a, b)
        0x45 -> f32Le(a, b)
        0x46 -> f32Ge(a, b)
        0x47 -> f64Eq(a, b)
        0x48 -> f64Ne(a, b)
        0x49 -> f64Lt(a, b)
        0x4A -> f64Gt(a, b)
        0x4B -> f64Le(a, b)
        0x4C -> f64Ge(a, b)
        0x4E -> and(a, b)
        0x4F -> andnot(a, b)
        0x50 -> or(a, b)
        0x51 -> xor(a, b)
        0x6E -> i8Add(a, b)
        0x6F -> i8AddSatS(a, b)
        0x70 -> i8AddSatU(a, b)
        0x71 -> i8Sub(a, b)
        0x72 -> i8SubSatS(a, b)
        0x73 -> i8SubSatU(a, b)
        0x76 -> i8MinS(a, b)
        0x77 -> i8MinU(a, b)
        0x78 -> i8MaxS(a, b)
        0x79 -> i8MaxU(a, b)
        0x7B -> i8AvgrU(a, b)
        0x82 -> i16Q15mulrSatS(a, b)
        0x8E -> i16Add(a, b)
        0x8F -> i16AddSatS(a, b)
        0x90 -> i16AddSatU(a, b)
        0x91 -> i16Sub(a, b)
        0x92 -> i16SubSatS(a, b)
        0x93 -> i16SubSatU(a, b)
        0x95 -> i16Mul(a, b)
        0x96 -> i16MinS(a, b)
        0x97 -> i16MinU(a, b)
        0x98 -> i16MaxS(a, b)
        0x99 -> i16MaxU(a, b)
        0x9B -> i16AvgrU(a, b)
        0xAE -> i32Add(a, b)
        0xB1 -> i32Sub(a, b)
        0xB5 -> i32Mul(a, b)
        0xB6 -> i32MinS(a, b)
        0xB7 -> i32MinU(a, b)
        0xB8 -> i32MaxS(a, b)
        0xB9 -> i32MaxU(a, b)
        0xBA -> i32DotI16S(a, b)
        0xCE -> i64Add(a, b)
        0xD1 -> i64Sub(a, b)
        0xD5 -> i64Mul(a, b)
        0xD6 -> i64Eq(a, b)
        0xD7 -> i64Ne(a, b)
        0xD8 -> i64LtS(a, b)
        0xD9 -> i64GtS(a, b)
        0xDA -> i64LeS(a, b)
        0xDB -> i64GeS(a, b)
        0xE4 -> f32Add(a, b)
        0xE5 -> f32Sub(a, b)
        0xE6 -> f32Mul(a, b)
        0xE7 -> f32Div(a, b)
        0xE8 -> f32Min(a, b)
        0xE9 -> f32Max(a, b)
        0xEA -> f32Pmin(a, b)
        0xEB -> f32Pmax(a, b)
        0xF0 -> f64Add(a, b)
        0xF1 -> f64Sub(a, b)
        0xF2 -> f64Mul(a, b)
        0xF3 -> f64Div(a, b)
        0xF4 -> f64Min(a, b)
        0xF5 -> f64Max(a, b)
        0xF6 -> f64Pmin(a, b)
        0xF7 -> f64Pmax(a, b)
        else -> none(sub)
    }

    /** [Simd.TEST]'s result. */
    @JvmStatic fun test(sub: Int, lo: Long, hi: Long): Int = when (sub) {
        0x53 -> anyTrue(lo, hi)
        0x63 -> i8AllTrue(lo, hi)
        0x64 -> i8Bitmask(lo, hi)
        0x83 -> i16AllTrue(lo, hi)
        0x84 -> i16Bitmask(lo, hi)
        0xA3 -> i32AllTrue(lo, hi)
        0xA4 -> i32Bitmask(lo, hi)
        0xC3 -> i64AllTrue(lo, hi)
        0xC4 -> i64Bitmask(lo, hi)
        else -> none(sub)
    }

    /** A word of two words: [Simd.ZERO2]'s low word, a word of [Simd.NARROW]'s. */
    @JvmStatic fun pair(sub: Int, lo: Long, hi: Long): Long = when (sub) {
        0x5E -> f32DemoteF64(lo, hi)
        0x65 -> i8NarrowI16S(lo, hi)
        0x66 -> i8NarrowI16U(lo, hi)
        0x85 -> i16NarrowI32S(lo, hi)
        0x86 -> i16NarrowI32U(lo, hi)
        0xFC -> i32TruncSatF64S(lo, hi)
        0xFD -> i32TruncSatF64U(lo, hi)
        else -> none(sub)
    }

    /** A word of 32 bits: of [Simd.LOW], [Simd.HIGH], [Simd.LOAD_EXT], and of a splat. */
    @JvmStatic fun half(sub: Int, h: Int): Long = when (sub) {
        0x01, 0x87, 0x88 -> i16ExtendI8S(h)
        0x02, 0x89, 0x8A -> i16ExtendI8U(h)
        0x03, 0xA7, 0xA8 -> i32ExtendI16S(h)
        0x04, 0xA9, 0xAA -> i32ExtendI16U(h)
        0x05, 0xC7, 0xC8 -> i64ExtendI32S(h)
        0x06, 0xC9, 0xCA -> i64ExtendI32U(h)
        0x07, 0x0F -> i8Splat(h)
        0x08, 0x10 -> i16Splat(h)
        0x09, 0x11, 0x13 -> i32Splat(h)
        0x5F -> f64PromoteF32(h)
        0xFE -> f64ConvertI32S(h)
        0xFF -> f64ConvertI32U(h)
        else -> none(sub)
    }

    /** A word of [Simd.SHIFT]'s result. */
    @JvmStatic fun shift(sub: Int, a: Long, n: Int): Long = when (sub) {
        0x6B -> i8Shl(a, n)
        0x6C -> i8ShrS(a, n)
        0x6D -> i8ShrU(a, n)
        0x8B -> i16Shl(a, n)
        0x8C -> i16ShrS(a, n)
        0x8D -> i16ShrU(a, n)
        0xAB -> i32Shl(a, n)
        0xAC -> i32ShrS(a, n)
        0xAD -> i32ShrU(a, n)
        0xCB -> i64Shl(a, n)
        0xCC -> i64ShrS(a, n)
        0xCD -> i64ShrU(a, n)
        else -> none(sub)
    }

    /** A word of [Simd.MUL_LOW]'s or [Simd.MUL_HIGH]'s result. */
    @JvmStatic fun mul(sub: Int, a: Int, b: Int): Long = when (sub) {
        0x9C, 0x9D -> i16ExtmulI8S(a, b)
        0x9E, 0x9F -> i16ExtmulI8U(a, b)
        0xBC, 0xBD -> i32ExtmulI16S(a, b)
        0xBE, 0xBF -> i32ExtmulI16U(a, b)
        0xDC, 0xDD -> i64ExtmulI32S(a, b)
        0xDE, 0xDF -> i64ExtmulI32U(a, b)
        else -> none(sub)
    }
}
