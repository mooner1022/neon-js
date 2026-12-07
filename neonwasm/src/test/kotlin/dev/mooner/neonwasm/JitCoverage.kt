package dev.mooner.neonwasm

import dev.mooner.neonjs.jit.CodeDefiners
import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.opt.T2
import java.io.File

/**
 * What the JIT compiles of modules, without running them: `JitCoverageKt [--tierUp] [--tier] FILE|DIR...` compiles the baseline
 * of every function of every module given (a directory: its `.wasm` files, those that validate) and prints, by the
 * size of the functions' code, how many were compiled, and why the others were not. `--tier` compiles the tier's
 * version of each as well, `--tierUp` makes the baselines those of a context with the tier on (made with the tier's
 * passes, the only code of their functions). The sizes are those of `-Dneonwasm.jit.maxCode` and the core's own limits.
 */
fun main(argv: Array<String>) {
    val tier = "--tier" in argv
    val tierUp = "--tierUp" in argv
    val failed = ArrayList<String>()
    val files = argv.filter { !it.startsWith("--") }.flatMap { a ->
        val f = File(a)
        if (f.isDirectory) f.walkTopDown().filter { it.isFile && it.extension == "wasm" }.sorted().toList() else listOf(f)
    }
    val bounds = intArrayOf(64, 256, 1024, 2048, 4096, 6000, 8192, 16384, 32768, Int.MAX_VALUE)
    val all = LongArray(bounds.size)
    val done = LongArray(bounds.size)
    val allInts = LongArray(bounds.size)
    val doneInts = LongArray(bounds.size)
    var modules = 0
    var tiered = 0L
    val definer = CodeDefiners.default
    val t0 = System.nanoTime()
    for (file in files) {
        val module = try {
            WasmModule.decode(file.readBytes())
        } catch (e: WasmException) {
            continue
        }
        modules++
        for (c in module.codes) {
            val k = bounds.indexOfFirst { c.code.size < it }
            all[k]++
            allInts[k] += c.code.size
            val unit = c.unit
            if (!Jit.canCompile(unit)) continue
            val code = T2.compileBaselines(listOf(unit), definer, tierUp)[0]
            if (code == null) {
                if (failed.size < 12) failed.add("${file.name}:${unit.name} (${c.code.size} ints)")
                continue
            }
            done[k]++
            doneInts[k] += c.code.size
            if (tier) {
                unit.baseline = code
                if (T2.compile(unit, definer) != null) tiered++
            }
        }
    }
    val ms = (System.nanoTime() - t0) / 1_000_000
    println("$modules modules, ${all.sum()} functions, ${allInts.sum()} ints of code; compiled in $ms ms")
    println("%-14s %9s %9s %12s %12s".format("code ints", "functions", "compiled", "ints", "compiled"))
    var from = 0
    for (k in bounds.indices) {
        if (all[k] > 0) {
            val range = if (bounds[k] == Int.MAX_VALUE) "$from+" else "$from-${bounds[k] - 1}"
            println("%-14s %9d %9d %12d %12d".format(range, all[k], done[k], allInts[k], doneInts[k]))
        }
        from = bounds[k]
    }
    println("%-14s %9d %9d %12d %12d  (%.1f%% of functions, %.1f%% of code)".format(
        "all", all.sum(), done.sum(), allInts.sum(), doneInts.sum(),
        100.0 * done.sum() / maxOf(1, all.sum()), 100.0 * doneInts.sum() / maxOf(1, allInts.sum()),
    ))
    println("baselines not compiled: ${T2.baselinesFailed} ${T2.baselineReasons}")
    if (failed.isNotEmpty()) println("  the first: $failed")
    if (tier) println("tier: compiled $tiered, not ${T2.failedCount} ${T2.failureReasons}")
    println("classes shared: ${T2.baselinesShared} of ${T2.baselines} baselines")
}
