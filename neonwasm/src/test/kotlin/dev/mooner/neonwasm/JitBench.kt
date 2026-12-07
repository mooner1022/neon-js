package dev.mooner.neonwasm

import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.runtime.VmConfig
import dev.mooner.neonwasm.WasmBytes.I32
import dev.mooner.neonwasm.WasmBytes.body
import dev.mooner.neonwasm.WasmBytes.bytes
import dev.mooner.neonwasm.WasmBytes.code
import dev.mooner.neonwasm.WasmBytes.export
import dev.mooner.neonwasm.WasmBytes.exports
import dev.mooner.neonwasm.WasmBytes.funcType
import dev.mooner.neonwasm.WasmBytes.funcs
import dev.mooner.neonwasm.WasmBytes.memory
import dev.mooner.neonwasm.WasmBytes.module
import dev.mooner.neonwasm.WasmBytes.types

/**
 * The measurements of docs/NEONWASM.md §4, interpreted and compiled: a recursive `fib(30)`, a loop of 3M iterations
 * (`s += i & 7`), and a loop that sums 3M bytes of memory. Medians of 8 runs in one JVM, after 3 to warm up.
 * `JitBenchKt [interpreter|compiled|tier2|adaptive]...` (all four without arguments).
 */
internal object JitBenchModule {
    val bytes: ByteArray = module(
        types(funcType(listOf(I32), listOf(I32))),
        funcs(0, 0, 0),
        memory(64),
        exports(export("fib", ExternKind.FUNC, 0), export("loop", ExternKind.FUNC, 1), export("sum", ExternKind.FUNC, 2)),
        code(
            // fib(n) = n < 2 ? n : fib(n - 1) + fib(n - 2)
            body(listOf(), bytes(
                0x20, 0, 0x41, 2, 0x48, 0x04, 0x7F,
                0x20, 0,
                0x05,
                0x20, 0, 0x41, 1, 0x6B, 0x10, 0, 0x20, 0, 0x41, 2, 0x6B, 0x10, 0, 0x6A,
                0x0B, 0x0B,
            )),
            // s = 0; i = 0; do { s += i & 7; i++ } while (i < n); s
            body(listOf(2 to I32), bytes(
                0x03, 0x40,
                0x20, 1, 0x20, 2, 0x41, 7, 0x71, 0x6A, 0x21, 1,
                0x20, 2, 0x41, 1, 0x6A, 0x22, 2, 0x20, 0, 0x48, 0x0D, 0,
                0x0B,
                0x20, 1, 0x0B,
            )),
            // s = 0; i = 0; do { mem[i] = i; s += mem[i]; i++ } while (i < n); s  (bytes)
            body(listOf(2 to I32), bytes(
                0x03, 0x40,
                0x20, 2, 0x20, 2, 0x3A, 0, 0,
                0x20, 1, 0x20, 2, 0x2D, 0, 0, 0x6A, 0x21, 1,
                0x20, 2, 0x41, 1, 0x6A, 0x22, 2, 0x20, 0, 0x48, 0x0D, 0,
                0x0B,
                0x20, 1, 0x0B,
            )),
        ),
    )
}

fun main(argv: Array<String>) {
    val module = WasmModule.decode(JitBenchModule.bytes)
    val modes = if (argv.isEmpty()) listOf("interpreter", "compiled", "tier2", "adaptive") else argv.toList()
    for (mode in modes) {
        // (a module's functions keep their code: each mode gets its own)
        val m = if (mode == modes[0]) module else WasmModule.decode(JitBenchModule.bytes)
        val config = VmConfig().apply {
            executionMode = when (mode) {
                "interpreter" -> Jit.MODE_INTERPRETER
                "adaptive" -> Jit.MODE_ADAPTIVE
                else -> Jit.MODE_COMPILED
            }
            tier2 = mode == "tier2" || mode == "adaptive"
            maxCallDepth = 10_000
        }
        val inst = WasmContext(config).instantiate(m)
        fun measure(name: String, arg: Int, expect: Int) {
            val f = inst.function(name)!!
            val times = LongArray(11)
            for (k in times.indices) {
                val t = System.nanoTime()
                val r = f.call(arg)[0] as Int
                times[k] = System.nanoTime() - t
                check(r == expect) { "$name($arg) = $r, not $expect ($mode)" }
            }
            val runs = times.copyOfRange(3, times.size).sorted()
            println("%-12s %-5s %8.2f ms (first %.2f ms)".format(mode, name, (runs[3] + runs[4]) / 2e6, times[0] / 1e6))
        }
        measure("fib", 30, 832040)
        measure("loop", 3_000_000, (0 until 3_000_000).sumOf { it and 7 })
        measure("sum", 3_000_000, (0 until 3_000_000).sumOf { it and 0xFF })
    }
    println("baselines=${T2.baselines} failed=${T2.baselinesFailed} ${T2.baselineReasons}; tier compiled=${T2.compiledCount} failed=${T2.failedCount} ${T2.failureReasons}")
    println("osr entered=${Jit.osrEntered} missed=${Jit.osrMissed}")
}
