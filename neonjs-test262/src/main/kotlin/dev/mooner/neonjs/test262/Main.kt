package dev.mooner.neonjs.test262

import dev.mooner.neonjs.parser.JSSyntaxError
import dev.mooner.neonjs.parser.ParseOptions
import dev.mooner.neonjs.parser.Parser
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess

class Result(val path: String, val passed: Boolean, val skipped: Boolean, val message: String?)

fun main(args: Array<String>) {
    var root = File("third_party/test262")
    val filters = ArrayList<String>()
    var parseOnly = false
    var threads = Runtime.getRuntime().availableProcessors()
    var outFile: String? = null
    var verbose = false
    var timeoutMs = 10000L
    var mode = 0
    var known = emptySet<String>()
    // a fixed part of the tests (development checks, docs/TESTING.md): those whose path's CRC-32 is 0 modulo N
    var sample = 1
    var syncJit = false
    // paths (relative to test/) left out, by prefix
    val excludes = ArrayList<String>()
    var i = 0
    while (i < args.size) {
        when (val a = args[i]) {
            "--root" -> root = File(args[++i])
            "--parse-only" -> parseOnly = true
            "--threads" -> threads = args[++i].toInt()
            "--out" -> outFile = args[++i]
            "-v" -> verbose = true
            "--timeout" -> timeoutMs = args[++i].toLong()
            "--mode" -> mode = when (args[++i]) { "compiled" -> 1; "adaptive" -> 2; else -> 0 }
            "--staging" -> includeStaging = true
            "--intl" -> includeIntl = true
            "--known" -> known = File(args[++i]).readLines().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }.toSet()
            "--sample" -> sample = args[++i].toInt()
            // compile on the calling thread: the code generated depends on nothing but the test (class dumps compared)
            "--sync-jit" -> syncJit = true
            "--exclude" -> excludes.add(args[++i].removePrefix("test/"))
            // test paths (relative to test/), one per line, # comments
            "--list" -> File(args[++i]).readLines().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }.forEach { filters.add(it) }
            else -> filters.add(a)
        }
        i++
    }
    val testDir = File(root, "test")
    val files = ArrayList<File>()
    val roots = if (filters.isEmpty()) listOf(testDir) else filters.map { f -> File(testDir, f.removePrefix("test/")) }
    for (r in roots) {
        if (r.isFile) files.add(r) else r.walkTopDown().filter { it.isFile && it.name.endsWith(".js") && !it.name.contains("_FIXTURE") }.forEach { files.add(it) }
    }
    if (sample > 1 || excludes.isNotEmpty()) files.retainAll { f ->
        val rel = f.relativeTo(testDir).path.replace('\\', '/')
        (sample <= 1 || sampled(rel, sample)) && excludes.none { rel.startsWith(it) }
    }
    files.sortBy { it.path }
    System.err.println("Running ${files.size} tests with $threads threads")
    val exec = Exec(root, timeoutMs, mode, syncJit)
    val results = ConcurrentHashMap<String, Result>()
    val done = AtomicInteger()
    val pool = Executors.newFixedThreadPool(threads) { r -> Thread(null, r, "t262", 512L * 1024 * 1024).also { it.isDaemon = true } }
    val start = System.currentTimeMillis()
    for (f in files) {
        pool.submit {
            val rel = f.relativeTo(testDir).path.replace('\\', '/')
            val res = try {
                if (parseOnly) runParseOnly(f, rel) else runExec(exec, f, rel)
            } catch (t: Throwable) {
                Result(rel, passed = false, skipped = false, "runner crash: $t")
            }
            results[rel] = res
            val n = done.incrementAndGet()
            if (n % 5000 == 0) System.err.println("  $n / ${files.size}")
        }
    }
    pool.shutdown()
    pool.awaitTermination(1, TimeUnit.DAYS)
    val elapsed = System.currentTimeMillis() - start
    val failed = report(results.values.toList(), outFile, verbose, elapsed)
    if (mode != 0) {
        System.err.println("JIT compiled=${dev.mooner.neonjs.jit.JvmCompiler.compiledCount} shared=${dev.mooner.neonjs.jit.JvmCompiler.sharedCount} failed=${dev.mooner.neonjs.jit.JvmCompiler.failedCount}" +
            " background batches=${dev.mooner.neonjs.jit.JitQueue.batches} blocks=${dev.mooner.neonjs.jit.JitQueue.batchedBlocks} takenOver=${dev.mooner.neonjs.jit.JitQueue.takenOver}")
        dev.mooner.neonjs.jit.JvmCompiler.failureReasons.entries.sortedByDescending { it.value.get() }.take(15).forEach { System.err.println("  ${it.value} ${it.key}") }
        dev.mooner.neonjs.jit.JvmCompiler.untypedReasons.entries.sortedByDescending { it.value.get() }.take(15).forEach { System.err.println("  ${it.value} compiled without unboxed values: ${it.key}") }
        System.err.println("JIT inlined calls=${dev.mooner.neonjs.jit.JvmCompiler.inlinedCalls}")
        System.err.println("JIT loops entered compiled (OSR)=${dev.mooner.neonjs.jit.Jit.osrEntered} without an entry=${dev.mooner.neonjs.jit.Jit.osrMissed}")
        System.err.println("JIT deoptimizations=${dev.mooner.neonjs.jit.Deopt.count} inside inlined calls=${dev.mooner.neonjs.jit.Deopt.inlinedCount} loops moved to later code=${dev.mooner.neonjs.jit.Deopt.tierUps}")
        val t2 = dev.mooner.neonjs.jit.opt.T2
        if (t2.compiledCount.get() + t2.failedCount.get() > 0) {
            System.err.println("T2 compiled=${t2.compiledCount} not compiled=${t2.failedCount} reverted to the baseline=${t2.reverted} calls inlined=${t2.inlinedCalls}")
            t2.failureReasons.entries.sortedByDescending { it.value.get() }.take(15).forEach { System.err.println("  ${it.value} ${it.key}") }
        }
        // (read reflectively: tools/check.sh builds older engines with this runner, which have no baselines)
        fun t2Field(name: String): Any? = runCatching { t2.javaClass.getField(name).get(t2) }.getOrNull()
        val baselines = t2Field("baselines") as java.util.concurrent.atomic.AtomicLong?
        val baselinesFailed = t2Field("baselinesFailed") as java.util.concurrent.atomic.AtomicLong?
        if (baselines != null && baselinesFailed != null && baselines.get() + baselinesFailed.get() > 0) {
            System.err.println("T2 baselines=$baselines shared=${t2Field("baselinesShared")} by graph=${t2Field("baselinesByGraph")}" +
                " mismatches=${t2Field("baselineMismatches")} not compiled=$baselinesFailed")
            @Suppress("UNCHECKED_CAST")
            (t2Field("baselineReasons") as Map<String, java.util.concurrent.atomic.AtomicLong>?)?.entries
                ?.sortedByDescending { it.value.get() }?.take(15)?.forEach { System.err.println("  ${it.value} ${it.key}") }
        }
        dev.mooner.neonjs.jit.JvmCompiler.notInlinedReasons.entries.sortedByDescending { it.value.get() }.take(15).forEach { System.err.println("  ${it.value} compiled without inlined calls: ${it.key}") }
    }
    // exit status 1 when a test failed that the --known list does not expect
    val unexpected = failed.filter { it !in known }
    if (known.isNotEmpty()) println("known failures: ${failed.size - unexpected.size} of ${known.size} listed; unexpected: ${unexpected.size}")
    for (p in unexpected.take(20)) println("UNEXPECTED $p :: ${results[p]?.message?.replace('\n', ' ')?.take(300)}")
    System.out.flush()
    exitProcess(if (unexpected.isEmpty()) 0 else 1)
}

/** Whether the test at [rel] (relative to test/) is one of the 1 in [n] that `--sample n` runs: the same ones every run. */
fun sampled(rel: String, n: Int): Boolean {
    val crc = java.util.zip.CRC32()
    crc.update(rel.toByteArray())
    return crc.value % n == 0L
}

/** intl402/ (ECMA-402) and staging/ run only on request (--intl, --staging). */
var includeIntl = false
var includeStaging = false

val skippedFeatures = setOf(
    "export-defer",
)

fun runParseOnly(f: File, rel: String): Result {
    val src = f.readText()
    val meta = TestMeta.parse(src)
    meta.features.firstOrNull { it in skippedFeatures }?.let { return Result(rel, passed = false, skipped = true, "feature $it") }
    if ((!includeIntl && rel.startsWith("intl402/")) || (!includeStaging && rel.startsWith("staging/"))) return Result(rel, passed = false, skipped = true, "intl/staging")
    val expectParseError = meta.negativePhase == "parse"
    val modes = when {
        meta.isModule -> listOf("module")
        meta.onlyStrict -> listOf("strict")
        meta.noStrict || meta.isRaw -> listOf("sloppy")
        else -> listOf("sloppy", "strict")
    }
    for (m in modes) {
        val code = if (m == "strict") "\"use strict\";\n$src" else src
        val err: Throwable? = try {
            Parser.parse(code, ParseOptions(isModule = m == "module", sourceName = rel))
            null
        } catch (e: JSSyntaxError) {
            e
        } catch (_: StackOverflowError) {
            RuntimeException("stack overflow")
        } catch (e: Exception) {
            e
        }
        if (expectParseError) {
            if (err == null) return Result(rel, passed = false, skipped = false, "[$m] expected SyntaxError, parsed OK")
            if (err !is JSSyntaxError) return Result(rel, passed = false, skipped = false, "[$m] expected SyntaxError, got $err")
        } else if (err != null) {
            return Result(rel, passed = false, skipped = false, "[$m] ${err.javaClass.simpleName}: ${err.message}")
        }
    }
    return Result(rel, passed = true, skipped = false, null)
}

fun runExec(exec: Exec, f: File, rel: String): Result {
    val src = f.readText()
    val meta = TestMeta.parse(src)
    meta.features.firstOrNull { it in skippedFeatures }?.let { return Result(rel, passed = false, skipped = true, "feature $it") }
    // every agent of this host can block (Atomics.wait), so [[CanBlock]] is true
    if ("CanBlockIsFalse" in meta.flags) return Result(rel, passed = false, skipped = true, "flag CanBlockIsFalse")
    if ((!includeIntl && rel.startsWith("intl402/")) || (!includeStaging && rel.startsWith("staging/"))) return Result(rel, passed = false, skipped = true, "intl/staging")
    val modes = when {
        meta.isModule -> listOf(false)
        meta.onlyStrict -> listOf(true)
        meta.noStrict || meta.isRaw -> listOf(false)
        else -> listOf(false, true)
    }
    for (strict in modes) {
        val o = try {
            exec.run(meta, src, rel, strict)
        } catch (t: Throwable) {
            Exec.Outcome(false, "runner exception: ${Exec.describe(t)}")
        }
        if (!o.ok) return Result(rel, passed = false, skipped = false, "[${if (strict) "strict" else "sloppy"}] ${o.message}")
    }
    return Result(rel, passed = true, skipped = false, null)
}

/** Prints the summary (and writes failures to [outFile]); returns the paths of the failed tests. */
fun report(results: List<Result>, outFile: String?, verbose: Boolean, elapsed: Long): List<String> {
    val byDir = java.util.TreeMap<String, IntArray>()
    for (r in results) {
        val parts = r.path.split('/')
        val key = parts.take(minOf(3, parts.size - 1)).joinToString("/")
        val arr = byDir.getOrPut(key) { IntArray(3) }
        if (r.skipped) arr[2]++ else if (r.passed) arr[0]++ else arr[1]++
    }
    val pass = results.count { it.passed }
    val fail = results.count { !it.passed && !it.skipped }
    val skip = results.count { it.skipped }
    val sb = StringBuilder()
    for ((k, v) in byDir) {
        if (v[1] > 0 || verbose) sb.append(String.format("%-70s pass %6d  fail %6d  skip %6d%n", k, v[0], v[1], v[2]))
    }
    sb.append(String.format("TOTAL pass %d fail %d skip %d  (%.2f%% of run)  in %.1fs%n", pass, fail, skip,
        if (pass + fail == 0) 0.0 else 100.0 * pass / (pass + fail), elapsed / 1000.0))
    print(sb)
    if (outFile != null) {
        File(outFile).printWriter().use { w ->
            for (r in results.sortedBy { it.path }) {
                if (!r.passed && !r.skipped) w.println("FAIL ${r.path} :: ${r.message?.replace('\n', ' ')}")
            }
        }
    }
    return results.filter { !it.passed && !it.skipped }.map { it.path }.sorted()
}
