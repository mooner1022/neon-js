package dev.mooner.neonwasm.unkernel

import dev.mooner.neonwasm.WasmModule
import java.io.File

/** Function names of a module's name section (subsection 1), by function index. */
internal fun functionNames(bytes: ByteArray): Map<Int, String> {
    val names = HashMap<Int, String>()
    var p = 8
    fun leb(): Int {
        var r = 0
        var shift = 0
        while (true) {
            val b = bytes[p++].toInt()
            r = r or ((b and 0x7F) shl shift)
            if (b and 0x80 == 0) return r
            shift += 7
        }
    }
    while (p < bytes.size) {
        val id = bytes[p++].toInt()
        val size = leb()
        val end = p + size
        if (id == 0) {
            val n = leb()
            val name = String(bytes, p, n, Charsets.UTF_8)
            p += n
            if (name == "name") {
                while (p < end) {
                    val sub = bytes[p++].toInt()
                    val subSize = leb()
                    val subEnd = p + subSize
                    if (sub == 1) {
                        val count = leb()
                        repeat(count) {
                            val idx = leb()
                            val len = leb()
                            names[idx] = String(bytes, p, len, Charsets.UTF_8)
                            p += len
                        }
                    }
                    p = subEnd
                }
            }
        }
        p = end
    }
    return names
}

/** Prints how large a module's functions are as the interpreter's code: `SizesKt <module.wasm> [name...]`. */
fun main(argv: Array<String>) {
    val bytes = File(argv[0]).readBytes()
    val m = WasmModule.decode(bytes)
    val names = functionNames(bytes)
    val codes = m.codes
    println("functions: ${codes.size}, code ints in all: ${codes.sumOf { it.code.size.toLong() }}")
    val limits = intArrayOf(64, 256, 1024, 4096, 8192, 16384, 32768, Int.MAX_VALUE)
    var lo = 0
    for (hi in limits) {
        val of = codes.filter { it.code.size in lo until hi }
        println("  code size [$lo, ${if (hi == Int.MAX_VALUE) "..." else hi.toString()}): ${of.size} functions, ${of.sumOf { it.code.size.toLong() }} ints")
        lo = hi
    }
    println("largest:")
    for (c in codes.sortedByDescending { it.code.size }.take(15)) {
        println("  ${names[c.index] ?: "func ${c.index}"}: code ${c.code.size}, locals ${c.nLocals}, frame ${c.frameSize}")
    }
    println("most locals:")
    for (c in codes.sortedByDescending { it.nLocals }.take(8)) {
        println("  ${names[c.index] ?: "func ${c.index}"}: code ${c.code.size}, locals ${c.nLocals}")
    }
    for (want in argv.drop(1)) {
        for (c in codes) if (names[c.index] == want) println("$want: code ${c.code.size}, locals ${c.nLocals}, frame ${c.frameSize}, index ${c.index}")
    }
}
