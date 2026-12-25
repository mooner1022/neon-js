# NeonJS

[![CI](https://github.com/mooner1022/neon-js/actions/workflows/ci.yml/badge.svg)](https://github.com/mooner1022/neon-js/actions/workflows/ci.yml)
[![Android](https://github.com/mooner1022/neon-js/actions/workflows/android.yml/badge.svg)](https://github.com/mooner1022/neon-js/actions/workflows/android.yml)
[![Release](https://github.com/mooner1022/neon-js/actions/workflows/release.yml/badge.svg)](https://github.com/mooner1022/neon-js/actions/workflows/release.yml)
[![Maven Central](https://img.shields.io/maven-central/v/dev.mooner.neonjs/neonjs-core?label=Maven%20Central)](https://central.sonatype.com/artifact/dev.mooner.neonjs/neonjs-core)
[![GitHub Pages](https://img.shields.io/maven-metadata/v?metadataUrl=https%3A%2F%2Fmooner1022.github.io%2Fneon-js%2Fmaven%2Fdev%2Fmooner%2Fneonjs%2Fneonjs-core%2Fmaven-metadata.xml&label=GitHub%20Pages)](https://mooner1022.github.io/neon-js/maven/dev/mooner/neonjs/neonjs-core/maven-metadata.xml)

NeonJS is a JavaScript engine for the JVM, written in Kotlin. It is built for embedding untrusted or semi-trusted
scripts in Java/Kotlin applications:

- **Standards**: ECMAScript 2025, the ES2026 additions (explicit resource management, `Array.fromAsync`,
  `Error.isError`, Iterator sequencing, Uint8Array base64…) and the Stage 3 proposals tracked by Test262 (Temporal,
  decorators, ShadowRealm, source-phase and deferred imports, import text/bytes, immutable ArrayBuffers…),
  validated against Test262. ECMA-402 (`Intl`) comes from the optional `neonjs-intl` module (ICU4J); put it on
  the class path to get it, or turn it off per engine with `NeonEngine.builder().intl(false)`.
- **Security sandbox**: time, instruction, call-depth, string-length and memory limits; deny-by-default host access;
  deterministic mode; no way for scripts to intercept termination.
- **Java/Kotlin interop** in the style of Rhino and GraalJS: expose objects, classes, functions and values; receive
  events through JS callbacks; call JS from the host; implement or extend Java types in JS.
- **Two execution tiers**: a bytecode interpreter and a JIT that compiles hot functions to JVM bytecode, selectable
  per engine (interpreter-only, compile-everything, or adaptive).

## Status

| | |
|---|---|
| Test262 `test/` without `intl402/` and `staging/` | **48,747 / 48,747 pass** in interpreter, compiled and adaptive modes |
| Test262 `staging/` | 1,467 / 1,483 — the rest are SpiderMonkey extensions left out on purpose (`f.caller`/`f.arguments`, 12), two Annex B tests that contradict the main suite, and two engine-specific Date parsing heuristics |
| Test262 `intl402/` (with `neonjs-intl`) | **3,363 / 3,365** in all modes — the two failures are ICU 78 data limits: one Chinese-calendar month boundary (2030) where ICU's astronomy differs from the official table Temporal uses, and islamic-civil eras that ICU does not distinguish |
| Skipped Test262 features | `export-defer` (no stable semantics yet) |
| web-platform-tests (web globals) | `encoding/`: 3,642 subtests pass, the rest need other encodings than UTF-8, streams or WebAssembly; `dom/events`, `dom/abort`, `hr-time`, `WebCryptoAPI` (getRandomValues, randomUUID) and their IDL tests: 370 / 373, the 3 are deliberate; `FileAPI`: 367 subtests pass (Blob, File), the rest need streams, FileReader, blob URLs or a server; `xhr/formdata`: 40 / 40; `fetch/api/headers`: 192 / 232, the rest fetch from WPT's server or check the guards of responses and no-cors requests; `url` (with the UTS #46 tests of `IdnaTestV2`): 4,912 / 4,919, the rest need Unicode data newer than 17.0 (`neonjs-test262/wpt-known-failures.txt`) |
| Node.js's own tests (`neonjs-node`) | 393 of the 624 `test/parallel` tests of Node v26.11.1 in `neonjs-test262/node-tests.txt` (assert, buffer, events, path, stream, url, util, timers, zlib…) pass; most of the rest need modules not there (`vm`, `child_process`, `fs`, servers, web streams, Brotli, Zstandard, ZIP archives) or Node's legacy timers API (`neonjs-test262/node-known-failures.txt`) |
| JVM | Java 21+ (built with a JDK 25 toolchain, `jvmTarget` 21) |

Implemented highlights: full ES2025 syntax and semantics (classes with private members, generators, async
iteration, modules with top-level await and import attributes, destructuring, optional chaining…), `using` /
`await using`, proper tail calls, a from-scratch RegExp engine (Unicode 17 tables, `v` flag, lookbehind, named
groups, modifiers, legacy `RegExp.$1`…), TypedArrays/SharedArrayBuffer/Atomics with real multi-agent
`wait`/`notify` and `waitAsync`, immutable ArrayBuffers, Iterator helpers, Set methods, DisposableStack,
Array.fromAsync, `Promise.allKeyed`, Float16, base64/hex on `Uint8Array`, Date with a full parser, Temporal (IANA
time zones from the JDK's tz data; the non-ISO calendars and `toLocaleString` with `neonjs-intl`),
decorators (including `accessor` fields and `Symbol.metadata`), ShadowRealm, `import defer` / `import source` /
`import.defer()`, and `with { type: "json" | "text" | "bytes" }` imports.

Known differences: `f.caller` / `f.arguments` (non-standard) are not supported, so a function never exposes its
callers; Temporal computes offsets with the JDK's tz data while `Intl.DateTimeFormat` formats with ICU's, which can
disagree for a few zones' history when the two databases are different releases; `Date.parse` of strings outside
the specified formats follows the engine's own heuristics, which differ from SpiderMonkey's in places.

Two known Annex B differences in block-level functions of sloppy code:
- **A function with a `"use strict"` of its own gets no var outside its block.** In
  `{ function g() { "use strict"; } }`, `g` stays block-scoped, so outside the block `typeof g` is `"undefined"`,
  where the language gives a var holding the function, as it does for one without the directive. The scope analysis
  checks the function's own strictness, where only the enclosing code's matters.
- **A direct `eval` throws where it should skip.** Suppose it declares a block function whose name a `let`, `const` or
  `class` already binds, in the calling function or at the global level. For example,
  `function f() { let g = 1; eval("{ function g() {} }"); }`. Then it throws a SyntaxError, where the language
  skips the var and leaves the `let` alone.

Test262 has no test of either.

## Installation

Releases are published as `dev.mooner.neonjs:<module>` to a Maven repository on GitHub Pages, and some of them to
Maven Central as well ([docs/RELEASING.md](docs/RELEASING.md) describes the release process). Every version is on
GitHub Pages, so add that repository to get the latest one; Maven Central alone is enough for the versions published
there.

```kotlin
// settings.gradle.kts (or repositories { } in build.gradle.kts)
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        maven("https://mooner1022.github.io/neon-js/maven") {
            content { includeGroup("dev.mooner.neonjs") }   // only NeonJS is looked up there
        }
    }
}
```

```kotlin
dependencies {
    implementation("dev.mooner.neonjs:neonjs-core:…")
    implementation("dev.mooner.neonjs:neonjs-intl:…")   // optional: Intl and the non-ISO Temporal calendars (ICU4J)
    implementation("dev.mooner.neonjs:neonjs-net:…")    // optional: fetch and WebSocket (OkHttp), within a network policy
    implementation("dev.mooner.neonjs:neonjs-node:…")   // optional: Node.js APIs (node: modules, require, Buffer)
    implementation("dev.mooner.neonjs:neonjs-lint:…")   // optional: a linter (syntax errors, mistakes that are valid code)
}
```

The jars are Java 21 class files. For Android, see [Android](#android). The API docs of the latest release are at
[mooner1022.github.io/neon-js/api](https://mooner1022.github.io/neon-js/api/neonjs-core/).

## Building

```bash
./gradlew build                      # core library, CLI, Test262 runner, unit tests
./gradlew :neonjs-cli:installDist    # CLI in neonjs-cli/build/install/neonjs/bin/
./gradlew :neonjs-cli:fatJar         # single executable jar: neonjs-cli/build/libs/neonjs-cli-<version>-all.jar
```

### CLI

```
neonjs [--interpreter | --compiled | --adaptive] [--jit-threshold N] [--sync-jit] [--module] [--dis]
       [--node] [--env NAME[=VALUE] ...] [--env-file FILE ...] [--env-file-if-exists FILE ...]
       [--allow-host PATTERNS ...] [--allow-all-hosts] [--allow-address CIDRS ...] [--allow-insecure]
       [-e CODE] [-f FILE ...] [file.js | file.mjs ...] [-- ARGS...]
```

Local files run in the order given, either as plain arguments or with `-f FILE` / `--file FILE` / `--file=FILE`
(use `-f` for a file name that starts with `-`); `-e` code runs first. A missing or unreadable file is reported and
the remaining files still run (exit status 1); a bad option exits with status 2. Without files or `-e` it starts a
REPL. The executable jar runs the same way: `java -jar neonjs-cli-<version>-all.jar [options] [files]` (it
includes `neonjs-intl`, `neonjs-net` and `neonjs-node`, and needs no `-Xss` flag). `print(...)` and `console.*` write
to stdout/stderr, in the terminal's encoding on a terminal (on Windows the console's code page: Hangul shows with
code page 949, and characters outside the code page, such as emoji, need `chcp 65001`) and in UTF-8 to files and
pipes; `.mjs` files (or `--module`) are run as ES modules with relative imports resolved from the file
system. `--jit-threshold N` (adaptive mode: compile a function on its Nth call) and `--sync-jit` (compile on the
calling thread) make compiled code run at a fixed point, for tests and comparisons.

The CLI runs scripts the way a host with `neonjs-net` and `neonjs-node` does, which is enough for a bundled
application (see [Libraries from npm](#libraries-from-npm-bundled)):

- `--node` gives scripts the Node.js APIs (`require` and the `node:` modules, `Buffer`, Node's timers and console).
  `process.env` holds only what `--env NAME=VALUE`, `--env NAME` (the host's value of `NAME`, which keeps it out of
  the command line) and `.env` files give it. `--env-file FILE` (or `--env-file=FILE`) and `--env-file-if-exists FILE`
  read them as Node does, with Node's own parser: a later file's variables replace an earlier one's and `--env` wins
  over all of them; a missing `--env-file` ends the run with status 9, a missing `--env-file-if-exists` is reported
  and skipped. The arguments after `--` are the script's (`process.argv` is `neonjs`, the first file's path, then
  those).
- `fetch` and `WebSocket` reach nothing unless allowed: `--allow-host` takes host patterns (`example.com`,
  `*.example.com` for its subdomains, `example.com:8443`; comma-separated or repeated), `--allow-all-hosts` any host.
  Loopback and private addresses also need their range (`--allow-address 127.0.0.0/8,::1/128`), and `http:` / `ws:`
  need `--allow-insecure`.
- The process ends when nothing is pending (open sockets, timers, fetches; `unref()`'d timers do not count), with
  `process.exit(code)`, or with Ctrl+C. Its exit status is that code, `process.exitCode` (after the `'exit'`
  listeners), or 1 when something was left uncaught: an exception, or a promise rejected without a handler, both
  reported on stderr after `process.on('uncaughtException' / 'unhandledRejection')` listeners had their turn.

```bash
java -jar neonjs-cli-<version>-all.jar --node --allow-host api.example.com --env API_TOKEN app.bundle.js -- --verbose
```

## Embedding

```kotlin
import dev.mooner.neonjs.*

val engine = NeonEngine.builder()
    .executionMode(ExecutionMode.ADAPTIVE)      // or INTERPRETER / COMPILED, or .optimizationLevel(-1..9)
    .sandbox(SandboxPolicy.STRICT)               // 5 s per evaluation, depth 1000, no eval
    .hostAccess(HostAccess.builder(HostAccess.Level.EXPLICIT)   // only @HostExport members are visible,
        .allowMapAccess(true).build())                          // and Map entries as properties
    .build()

engine.newContext().use { ctx ->
    ctx["config"] = mapOf("retries" to 3)                       // host values become JS values / host objects
    ctx.setFunction("log") { args -> println(args.joinToString(" ")); null }
    val result = ctx.eval("log('starting'); config.retries * 2")
    println(result.asInt())                                      // 6
}
```

A `NeonEngine` holds configuration and is thread-safe; it creates isolated `NeonContext`s (each with its own
realm, globals and job queue). A context is single-threaded but may be entered from any thread: calls are
serialized by an internal lock, so host callbacks invoked on other threads are safe. A thread waits for the lock at
most the sandbox time limit (`NeonTimeoutException` after that), and a closed context throws `IllegalStateException`.
Compiled scripts (`engine.compile(source)`) can be evaluated in any context of the same engine.

### Execution modes

- `INTERPRETER`: bytecode interpreter only.
- `ADAPTIVE` (default): functions start interpreted; after `jitThreshold` calls (or long-running loops) they are
  compiled to JVM bytecode by background threads, and keep running interpreted until their code is ready. Functions
  that become hot together are compiled together. A long-running loop continues in the compiled code as soon as it is
  ready (on-stack replacement), in a function as in a script's top-level code.
- `COMPILED`: every function is compiled before its first call; the calling thread waits for its own function only,
  while the functions a script defines are compiled in parallel by the background threads.

In both modes every compiled function is compiled again, on a thread of its own, by the optimizing tier
([docs/OPTIMIZING_TIER.md](docs/OPTIMIZING_TIER.md)): it inlines calls several levels deep and speculates on the types and
object shapes the interpreter saw, leaving to the interpreter when a speculation fails. The ten programs of
`bench/compare.js` run 2.8x as fast with it on HotSpot and 3.9x on ART (geometric means,
[docs/PERFORMANCE.md](docs/PERFORMANCE.md)). `optimizingTier(false)`, or `-Dneonjs.jit.tier2=false`, turns it off.

Compiled code is shared: functions whose bytecode is the same (they may differ in constants or position) and the same
code run in many contexts get one class. `backgroundCompilation(false)` compiles on the calling thread instead. The
background threads are shared by all engines and their work is not charged to a context's sandbox limits; system
properties: `neonjs.jit.threads` (default 1–2 by core count, 0 = none), `neonjs.jit.batch` (32), `neonjs.jit.batchCode` (8192
instructions a batch),
`neonjs.jit.maxPending` (4096, beyond which callers compile themselves), `neonjs.jit.maxPendingPerContext` (512, the
same for one context's blocks), `neonjs.jit.maxCodeSize` (32768: larger blocks stay interpreted), `neonjs.jit.debugInfo` (JVM line numbers in
generated classes, for profilers), `neonjs.jit.typed` (`false` keeps numbers boxed in generated code),
`neonjs.jit.int32` (`false` keeps int32 values as doubles in generated code), `neonjs.jit.elem` (`false` boxes the
numbers generated code stores into typed arrays and reads from arrays), `neonjs.jit.inline` (`false` compiles calls
without inlining the callee), `neonjs.jit.inlineMinCount` (16: calls a site must have made to one function, while its
caller ran interpreted, before that function is inlined there), `neonjs.jit.osrStress` (tests: every loop continues
in compiled code after its first iteration), `neonjs.jit.dump` (a directory to write the generated classes to),
`neonjs.jit.lineNumbers` (`false` leaves the script's line numbers out of the optimizing tier's code; profilers attribute
samples by them), `neonjs.jit.visibleClasses` (generated code as ordinary classes, which JFR shows in stack traces;
they are never unloaded).

A host method or field a script uses often (256 calls) gets a small generated class that calls it directly, in every
execution mode: reflection costs a call about 110ns on ART. The classes are made on a background thread with the
engine's `codeDefiner` and shared by the engines of one `HostAccess`; members are called by reflection until theirs is
ready, and for good where no class can be made (varargs methods, members with non-public types, the platform's methods
that act for their caller). The same goes the other way: an interface JS functions are given to host code as (a
`Consumer`, a `Comparator`, a listener) gets a generated class implementing it once its `java.lang.reflect.Proxy`
implementations have run 256 calls, and implementations made from then on are instances of that class (a non-public
interface keeps its proxies). `directHostCalls(false)` keeps an engine on reflection; system properties:
`neonjs.interop.invokers` (`false` for every engine), `neonjs.interop.invokerThreshold` (256; 0 makes each class at the
first call, on the calling thread).

A regular expression matched often (a thousand attempts) is compiled the same way, except in the interpreter's execution
mode: `neonjs.regexp.jit` (`false`: none is), `neonjs.regexp.jitThreshold` (1000; 0 compiles each before its first match).

### Performance

On a desktop JVM, over ten workloads ([`bench/compare.js`](bench/compare.js); geometric mean of the times):
- The default adaptive mode is even with Rhino 1.9.1's compiled mode. It is faster on strings, regular expressions,
  collections and JSON, and slower on typed-array loops.
- The interpreter takes 30% less time than Rhino's.
- Both compiled engines take about 5x the time of V8 (Node 25). The gap is widest in numeric code and narrowest in
  built-ins.
- On Android (ART, in the emulator), the default mode takes 0.56x the time of compiled Rhino 1.7, the newest Rhino
  that compiles on Android. The interpreter takes 0.56x the time of Rhino 1.9.1's. On a phone, whose clock was not
  steady, they take 0.40x and 0.60x by each engine's lowest times.

[docs/PERFORMANCE.md](docs/PERFORMANCE.md) has the setup, the per-workload numbers and their caveats.

### Values

`NeonValue` wraps a JS value: `asInt/asLong/asDouble/asString/asBoolean/asBigInteger`, `as(Class)` / `to<T>()` for
conversions (collections, functional interfaces, host objects), `getMember/putMember/memberKeys`,
`getElement/arraySize`, `call/callMember/newInstance`, and `await()` for promises.

JS → host conversions follow the declared parameter types of the called method (numbers, strings, enums, arrays,
`List`/`Map` live views, functional interfaces from JS functions, any interface from a JS object, and `java.time`
types or `java.util.Date` from a JS `Date` or `Temporal.Instant` — local types in the context's time zone;
`NeonValue.asInstant()` does the same). Host → JS:
numbers, `String`s and `Character`s become primitives, `BigInteger`s become BigInts, `null` becomes `null`, everything
else becomes a host object. `new Date(x)` of a host `Instant`, `ZonedDateTime`, `OffsetDateTime`, `LocalDateTime`
(context time zone), `LocalDate` (UTC midnight, as GraalJS) or `java.util.Date` takes its instant: under `ALL` and
`EXPLICIT` (as in GraalJS), not of an object a policy shows nothing of (`NONE`).
That includes the other `CharSequence`s (`StringBuilder`, `CharBuffer`, Android's `Spanned` and `Editable`), which
may be mutable or carry more than text: JS reads their text with `String(x)` or `'' + x`, a `String` parameter
receives their text, and `NeonValue.asString()` returns the text of a JS string or of a host `CharSequence`.

**64-bit integers.** A `long` is a number while the number is exact (up to 2^53 - 1, `Number.MAX_SAFE_INTEGER`, in
magnitude) and a BigInt beyond that, so 64-bit IDs and timestamps keep their value (`System.nanoTime()` too, which can
exceed 2^53 on a long-running host). JS code receiving such values should expect both types: compare them with BigInt
literals (`id === 1234567890123456789n`) or as strings (`String(id)`), not with number literals; `JSON.stringify`
throws on a BigInt, and mixing a BigInt with numbers in arithmetic is a TypeError. In the other direction a BigInt
converts exactly to a `long`/`Long` parameter or field when it fits in 64 bits (beyond, a `long` overload does not
apply and a field assignment is a TypeError), and to an `Object` parameter (`Map.put`, `List.add`) as a `Long` when
it fits in 64 bits, else as a `BigInteger`; a number goes there as an `Integer` or `Long` while it is an exact integer,
else as a `Double`. A `long`/`Long` parameter or field also takes any whole number below 2^63 in magnitude, as in
GraalJS (`2 ** 60`, `-(2 ** 63)`), though beyond 2^53 - 1 the number may have been rounded in JS already.
`NeonValue.asLong()` accepts both a number and a BigInt that is exactly a long.

**Asynchronous host APIs.** A `CompletionStage` / `CompletableFuture` handed to JS becomes a promise, and a promise
(or thenable) passed where a `CompletableFuture`, `CompletionStage` or `Future` is expected becomes a future:

```kotlin
class Http { fun get(url: String): CompletableFuture<String> = client.sendAsync(...).thenApply { it.body() } }
ctx["http"] = Http()
val result = ctx.eval("(async () => (await http.get('https://example.com')).length)()")
println(result.await().asInt())          // runs jobs and waits for the future, within the sandbox time limit
ctx.runEventLoop()                       // or: run jobs until no promise awaits a host future
```

Futures may complete on any thread: the completion is queued and the promise is settled on the context's thread
the next time it runs jobs (`runJobs`, `runEventLoop`, `NeonValue.await`, or any evaluation). Futures made from JS
promises complete inside those job runs, on the context's thread — chain on them (`thenAccept`…) rather than
blocking that thread with `get()`.

### Host objects, classes and callbacks

```kotlin
class Point(@JvmField var x: Int, @JvmField var y: Int) {
    fun length() = Math.sqrt((x * x + y * y).toDouble())
}

ctx.exposeClass("Point", Point::class.java)         // new Point(3, 4), static members, instanceof
ctx["bus"] = eventBus                                 // bus.on(e => ...) — JS functions become Java callbacks
ctx.defineModule("host:db", mapOf("query" to queryFunction, "version" to 2))   // import { query } from 'host:db'
```

- Java fields, methods (with overload resolution), Kotlin properties (`getX/isX/setX`), Kotlin companion
  members, enums and nested classes are visible according to the `HostAccess` policy. Members are what Java code
  outside the class's package can call: methods inherited from non-public classes (`StringBuilder.length()`), the
  methods of objects whose class is not public through its public supertypes (`listOf(…).size()`,
  `Map.of(…).get(k)`), and the Java names of Kotlin implementations of Java types (`size()`, `length()`, `charAt()`,
  which win over the Kotlin property of the same name). A member whose signature names a class missing at run time
  (an Android API of a later level) is left out: on ART that member only, on HotSpot the members its class declares.
- A host object is the same JS object each time it reaches JS while JS holds it (`a === b` for the same object, never
  for an equal one), and a class is one JS object per context (`Java.type('X') === Java.type('X')`).
- A field takes what a parameter of its type would take; anything else is a TypeError (`obj.count = 'abc'` with an
  `int` field). Java array elements convert as typed array elements do (`ints[0] = 1.9` stores 1).
- Overloads: the cheapest conversion of the arguments wins; ties go to the most specific parameter types, as in Java
  (`String` before `Object`, `int` before `long`), then to a fixed order, the same on every JVM and on ART. A
  signature names one overload, as in Rhino, Nashorn and GraalJS: `sb['append(java.lang.String)'](null)`,
  `Math['max(int,int)'](1, 2)` (binary, canonical or simple type names).
- Host objects that are functions can be called: lambdas, method references and anonymous classes (through the one
  single-method interface they implement), and objects whose only role is a `@FunctionalInterface` interface or a
  Kotlin function type. Other objects are not functions even with a single-method interface (an `ArrayList` is
  `Iterable`, a `LocalDate` a `TemporalAdjuster`): call their methods. A function has `Function.prototype` behind it,
  as in GraalJS: `f.call(…)`, `f.bind(…)` and `f instanceof Function` work, while `f.apply` stays Java's
  `Function.apply`.
- A host date-time that names an instant is a JS Date to scripts, as in GraalJS. That covers an `Instant`, a
  `ZonedDateTime`, an `OffsetDateTime` and a `java.util.Date`.
  - `Date.prototype`'s getters read its instant: `d.getTime()`, `d.toISOString()`, `JSON.stringify(d)`, `+d`,
    comparisons and `d instanceof Date`.
  - `Date.prototype`'s setters are a TypeError on it.
  - Java's members come first. `String(instant)` is `Instant.toString()`, and a `java.util.Date`'s own `setTime` is
    Java's and changes it.
  - A `ZonedDateTime`'s `getMonth()` and `getYear()` are Java's (`JANUARY`, 2026), while `getHours()` is
    `Date.prototype`'s, in the context's time zone rather than the object's.
  - `toLocale*String` (with neonjs-intl) and `toTemporalInstant` read it too.
  - A `LocalDateTime` or `LocalDate` names no instant and is not a Date (as in GraalJS).
  - This holds under `ALL` and `EXPLICIT`, not under `NONE`.
- Under `HostAccess.ALL`, Java arrays and `List`s are JS arrays to scripts, as GraalJS's foreign arrays are, so an
  array a method returns needs no `Array.from`:
  - It is the same host object, a live view rather than a copy, with `Array.prototype` behind it: `h.ints().map(x =>
    x * 2)`, `filter`, `join`, `includes`, spread and `for…of` work on it, and the methods that make arrays make JS
    arrays.
  - `Array.isArray` is true of it. `JSON.stringify` writes it as an array, `concat` and `flat` spread it, and
    `String(a)` joins its elements.
  - `a.toString()` joins the elements too, where GraalJS calls Java's (`[I@1b6d3586`).
  - Methods that change elements change the host's array: `a.sort()` sorts the Java array.
  - A `List`'s Java members come first: `list.indexOf`, `list.forEach` and `list.sort(cmp)` are Java's.
  - A `List` grows and shrinks with `push`, `pop`, `shift`, `unshift`, `splice`, a write just past its end and
    `length`.
  - A Java array's length is fixed, and so is that of `List.of(…)` or `Arrays.asList(…)`. Those methods throw a
    TypeError on them before changing anything.
- Under `HostAccess.ALL`, `Iterable`s and `Iterator`s work with `for…of` and spread.
- A Java `Map` is a JS Map to scripts, as GraalJS's foreign hash maps are:
  - `Map.prototype` is behind it, so `for (const [k, v] of m)`, `[...m]`, `new Map(m)`, `Object.fromEntries(m)`,
    `m.has(k)`, `m.keys()`, `m.set(k, v)` and `m instanceof Map` work, and they change the host's Map.
  - Its entries are readable and writable as properties (`m.key`), with string keys.
  - Java's members come first: `m.size()` and `m.forEach((k, v) => …)` are Java's, and an entry named like a Map
    method shadows it.
  - Changing the Map during a `for…of` never throws: a removed key is skipped and an added one is not visited.
- Under `EXPLICIT` and `NONE`, these views are off unless the policy allows them (`allowArrayAccess`,
  `allowListAccess`, `allowMapAccess`, `allowIterableAccess`), as in GraalVM. They never apply to a class denied by
  name.
- A JS array or object passed as a `List` or `Map` is a live view at every level, changes through its entries
  included, and comes back to its context as the same array or object.
- A JS `Map` passed as a `Map` is a live view of its entries in the same way, and so is a JS `Set` passed as a `Set`,
  `Collection` or `Iterable`.
- Where Java takes an `Object`, a JS object arrives as a `NeonValue`: a parameter or field of type Object, or an
  element put in a Java collection. With `HostAccess.Builder.allowObjectViews(true)` it arrives as plain Java instead,
  as in GraalJS:
  - a JS array as a live `List`;
  - a JS `Map` or `Set` as a live `Map` or `Set`;
  - a function as a `java.util.function.Function`;
  - a `Date` as an `Instant`;
  - any other object as a live `Map` of its properties.
- Binary data crosses as in GraalJS (`HostAccess.Builder.allowBufferAccess`, on under `ALL`):
  - A `ByteBuffer` is what a typed array or DataView can be made over: `new Uint8Array(bb)` covers bytes 0 until
    its limit.
  - A writable heap buffer (`ByteBuffer.wrap`, `allocate`) shares its bytes, so writes on either side show on the
    other.
  - A direct buffer, a read-only one or a slice into a larger array is copied, and a read-only copy cannot be
    written. JS writes to a copy of a direct buffer stay in JS, where GraalJS shares the buffer.
  - To write JS bytes into a direct buffer, `db.position(0); db.put(u8)` copies them in one call (`put(byte[])`).
    A new `new Uint8Array(db)` reads what the host has written since.
  - In the other direction, an ArrayBuffer, typed array or DataView given as a `ByteBuffer` shares its bytes
    (little-endian, as typed arrays store values).
  - A typed array given as a Java array is copied: a `Uint8Array` as a `byte[]` byte for byte.
- `HostAccess.Builder.targetTypeMapping(sourceType, targetType, accepts, converter[, precedence])` adds conversions
  of JS values to host types, as in GraalJS:
  ```kotlin
  .targetTypeMapping(String::class.java, UUID::class.java, { it.length == 36 }, { UUID.fromString(it) })
  .targetTypeMapping(NeonValue::class.java, Point::class.java, { it.hasMember("x") }, { Point(it.getMember("x").asInt(), it.getMember("y").asInt()) })
  ```
  - A mapping applies wherever its target type is wanted: parameters, fields, elements of `List` and `Map` views,
    and `NeonValue.as`.
  - Its `TargetMappingPrecedence` ranks it among NeonJS's own conversions:
    - `HIGHEST` comes before all of them.
    - `HIGH`, the default, comes before all but an exact match. GraalJS calls that tie ambiguous.
    - `LOW` applies only where a lossy conversion or none would.
    - `LOWEST` applies only where none would.
- JS functions convert to any functional interface (`Runnable`, `Consumer`, Kotlin `fun interface`s, …) and JS
  objects to any interface. The proxies re-enter the context safely from any thread, and come back to the context
  that made them as the original JS function or object.
- Host exceptions surface in JS as catchable Errors named after their Java class, as in GraalJS:
  - `e.name` is `java.io.IOException`, so `String(e)` is `java.io.IOException: …`. Where the policy shows nothing of
    the host (`NONE`), the name is `HostError`.
  - `e instanceof Java.type('java.io.IOException')` and its superclasses are true.
  - Only the message and the class name reach JS unless `HostAccess.Builder.allowExceptionAccess(true)`. With it, the
    error also has the exception's methods (`e.getMessage()`, `e.getCause()`, `e.getStackTrace()`), as the policy
    shows them for its class.
- A host function (`setFunction`, `createFunction`) that throws, a checked exception included, throws such an
  Error too. JS treats it as any exception: in a promise's executor or reaction it rejects the promise (so
  `eval("new Promise(() => hostFunction())")` returns the rejected promise), and the exception is the `cause` of
  what `await()` throws.
- Uncaught JS errors surface in the host as `NeonException` with `guestValue`, the JS stack trace (`jsStack`) and where the error arose: `sourceName`, `line`
  and `column`. That is the parser's position for a syntax error (`NeonSyntaxException`), the innermost frame where
  an error object was created, and the `throw` for any other value. `line` is 0 when no JS code was running (a sandbox
  limit).

With `SandboxPolicy.builder().exposeJavaGlobal(true)` and a `HostAccess` that allows class lookup, scripts get a
`Java` object: `Java.type("java.util.ArrayList")`, `Java.type("int[]")`, `Java.from(javaCollection)`,
`Java.to(jsArray, "long[]")`, and `Java.extend(AbstractType, Interface…, { method() {…} })` /
`Java.super(instance)` to subclass Java classes in JS (adapters are generated with ASM). Under
`HostAccess.EXPLICIT`, an adapter's overrides are visible exactly when the method they override is exported.

`SandboxPolicy.builder().exposeJavaPackages(true)` adds `Packages` and the package globals `java`, `javax`, `com`,
`org` and `edu`, as GraalJS has them, and `android` for Android hosts: `new java.util.ArrayList()`,
`android.widget.Toast`. `Java.typeName(cls)` gives a class's name (`int[]`), undefined for anything else.
`SandboxPolicy.builder().exposePrint(true)` adds GraalJS's `print(…)` and `printErr(…)`: the arguments as strings
(`String(x)`), joined by spaces, to the console's log and error levels.
- A name resolves to a class only where the `HostAccess` would let `Java.type` load it, through its lookup filter and
  class checks. Any other name is a package, so a class JS may not load (`java.lang.Runtime` under the default deny
  list) is only a name.
- Packages have no keys, take no writes and convert to `[JavaPackage java.util]`.

### Sandboxing

```kotlin
val policy = SandboxPolicy.builder()
    .maxExecutionTime(2_000)            // ms per top-level evaluation (also covers promise jobs)
    .maxStatements(50_000_000)          // instruction budget
    .maxCallDepth(1_000)
    .maxStringLength(16 * 1024 * 1024)
    .maxAllocatedBytes(256L * 1024 * 1024)   // per evaluation: HotSpot's thread allocation counter, heap growth on ART
    .allowEval(false)                   // eval / Function constructor / ShadowRealm.prototype.evaluate
    .deterministic(seed = 42, fixedTime = 0) // Math.random and Date.now become reproducible (UTC, en-US)
    .timeZone("Asia/Seoul")             // local time zone of Date / Temporal.Now, instead of the host's
    .defaultLocale("ko-KR")             // default locale of Intl, instead of the host's
    .build()
```

Limits are enforced at loop back-edges, calls, job dispatch, inside long-running built-ins (RegExp matching,
`join`, `repeat`, buffer and array allocation…) and in compiled code alike. Exceeding one throws a
`NeonTerminatedException` subclass (`NeonTimeoutException`, `NeonResourceLimitException`,
`NeonInterruptedException`); JS `catch`/`finally` blocks and promise handlers cannot intercept it.
`ctx.interrupt()` stops a running evaluation, and an event loop waiting in the context, from another thread. With
`limitsPerTask(true)` the time, instruction and allocation limits apply to each task of the event loop rather than
to the whole `runEventLoop` call (see [Web globals](#web-globals)).

Recursion past `maxCallDepth` is a `RangeError` the script can catch, provided the thread's stack holds that many
calls: `engine.newThread(name, runnable)` and `engine.threadFactory(namePrefix)` make threads with a stack sized for
the policy's depth. On a thread with less, the stack runs out first, which ends the evaluation with a
`NeonResourceLimitException`; the scripts that thread runs next are held to a depth its stack holds (see
[docs/SECURITY.md](docs/SECURITY.md), Thread stack size).

`ShadowRealm`s created by a script get fresh built-ins only — no host globals, no `Java` object, no console, no
host-defined modules — and run under the same limits as their creator.

`HostAccess.NONE` makes host objects opaque, `EXPLICIT` exposes only `@HostExport` members, and `ALL` exposes all
public members and the contents of arrays and collections (the builder's `allow*Access` options turn those views on
for the other levels). Every level applies a deny list (reflection, `Class`, class loaders, `System`, `Runtime`,
processes, threads, `Unsafe`, serialization streams, engine internals…) and hides `getClass`, `wait`, `notify`
and `finalize`. Embedders that trust their scripts with some of these lift entries of the built-in list explicitly:

```kotlin
HostAccess.builder(HostAccess.Level.ALL)
    .allowClass("java.lang.System")                  // one class, also inside a denied package
    .filterMembers { it.name != "exit" }             // and narrow its members if needed
    .allowPackage("java.lang.management")            // a package and its subpackages
    // .defaultDenyList(false)                       // or no built-in list at all (fully trusted scripts)
    .build()
```

Classes denied with `denyClass` / `denyPackage` stay denied. See [docs/SECURITY.md](docs/SECURITY.md) for the
threat model.

### Console

Contexts get a `console` object (`log`, `info`, `warn`, `error`, `debug`, `trace`, `dir`, `table`, `group`,
`count`, `time`, `assert`, format specifiers) writing to a `NeonConsole` sink — stdout/stderr by default,
`NeonEngine.builder().console(sink)` to redirect, `console(null)` to omit it. Formatting never runs guest code
(getters, proxies and `toString` overrides are not invoked) — unless `neonjs-node` is installed with
`NodeOptions.consoleInspect` (below).

### Web globals

`NeonEngine.builder().webGlobals(true)` adds what scripts written for browsers and Node commonly expect:
`queueMicrotask`, `setTimeout` / `setInterval` / `clearTimeout` / `clearInterval`, `structuredClone` (with
`transfer`), `DOMException`, `atob` / `btoa`, UTF-8 `TextEncoder` / `TextDecoder` (with `encodeInto`, `fatal`,
`ignoreBOM` and streaming), `Event` / `CustomEvent` / `EventTarget`, `AbortController` / `AbortSignal` (with
`AbortSignal.any` and `AbortSignal.timeout`, whose timer, like Node's, does not keep the event loop waiting),
`performance` (`now()` in steps of 5 µs, `timeOrigin`), `crypto.getRandomValues` / `crypto.randomUUID` (no
`crypto.subtle`), `QuotaExceededError`, and `Blob` / `File` (`slice`, `text()`, `arrayBuffer()`, `bytes()`; no
`stream()` yet), which `structuredClone` copies, `FormData` (without form elements), `Headers`, `Request` /
`Response` (whole bodies read by `text()`, `json()`, `arrayBuffer()`, `bytes()`, `blob()`, `formData()`, multipart
included; no `body` stream yet), `MessageEvent` / `CloseEvent` / `ErrorEvent`, and `URL` /
`URLSearchParams` (the WHATWG URL Standard, with UTS #46 for international domain names; no blob URLs yet).
`fetch` and `WebSocket` come with [`neonjs-net`](#network-neonjs-net). They follow WebIDL (enumerable members, argument conversions, `new`
required). The global object is no `EventTarget`, as in Node. Under `SandboxPolicy.deterministic`, `performance.now()`
is 0 and the random values come from the seeded source. Timers fire on the context's thread while the host runs its event loop:

```kotlin
ctx.eval("setTimeout(() => console.log('later'), 100)")
ctx.runEventLoop()            // returns once no timer, promise job or host future is pending
```

Each task (a timer callback, a host future's completion) runs with the microtasks it queues before the next task,
as in browsers and Node. By default `runEventLoop` is one evaluation as far as the limits are concerned, so give
long-running loops (an endless `setInterval`) a generous limit or stop them with `interrupt()`. For scripts serving
events for a long time, `SandboxPolicy.limitsPerTask(true)` gives each task the whole time, instruction and
allocation budget instead and counts nothing while the loop waits; the loop is then bounded by its timeout or
`interrupt()`:

```kotlin
val engine = NeonEngine.builder().webGlobals(true)
    .sandbox(SandboxPolicy.builder().maxExecutionTime(2_000).limitsPerTask(true).build())
    .build()
val ctx = engine.newContext()
ctx.setUncaughtErrorHandler { error, rejection -> log.warn(if (rejection) "unhandled rejection" else "uncaught", error) }
thread { ctx.runEventLoop() }   // other threads can evaluate code and call into ctx while the loop waits
```

The handler receives the exceptions tasks and microtasks throw (that job ends, the loop goes on) and, at the end of
each microtask checkpoint, the promises still rejected without a handler. Without one, such an exception ends
`runEventLoop` with the remaining jobs queued for the next call, and rejections go unreported. Tasks run on
whichever thread runs jobs (any evaluation does). Timer callbacks must be functions (no string evaluation), and
`SandboxPolicy.maxTimers` caps pending timers per context (10,000 by default). `TextDecoder` supports only UTF-8
(other labels are a `RangeError`). The CLI enables these globals and runs the event loop after each script.

A host with an executor of its own needs no thread waiting in the loop: `setExternalJobListener` is told, on the posting
thread, of each timer, fetch, socket event or future completion, and can schedule `runEventLoop(0)`, which runs what is
ready and returns.

```kotlin
ctx.setExternalJobListener { executor.execute { ctx.runEventLoop(0) } }
```

### Network (`neonjs-net`)

The optional `neonjs-net` module gives scripts `fetch` and `WebSocket` over [OkHttp](https://square.github.io/okhttp/)
(JVM and Android), within a network policy. Nothing is reachable by default: the host names what its scripts need.

```kotlin
val engine = NeonEngine.builder().webGlobals(true)
    .extension(NetExtension(NetOptions.builder()
        .allowHosts("api.example.com", "*.example.net")   // *.x: the subdomains of x
        .build()))
    .build()
```

Whatever the hosts, a connection to a loopback, private, carrier-grade NAT, link-local, multicast or reserved address
(IPv4 and IPv6, and IPv4 inside IPv6) is refused before it is made, however the name resolved, unless its range is
allowed (`allowAddresses("127.0.0.1/32")` for a local test server); `http:` and `ws:` need `allowInsecure(true)`.
Limits per context: fetches in flight (`maxConcurrentRequests`, 16) and open sockets (`maxWebSockets`, 8); per
response or message: `maxResponseBytes` and `maxMessageBytes` (32 MiB each); timeouts for connecting, reading and
writing (an open WebSocket has no read timeout) and optionally for whole fetches. `NetOptions.client(okHttpClient)`
shares the host's connection pool, DNS and TLS settings; the policy applies to a client derived from it.

`fetch` follows redirects itself (up to 20, each hop checked against the policy; credentials are not carried to
another origin), sends no cookies and keeps no cache, decodes gzip, and rejects with `TypeError: fetch failed` and the
reason as `cause`, as Node's does. Request headers that the transport decides (`Host`, `Content-Length`,
`Connection`, `Transfer-Encoding`, `Accept-Encoding`, `Proxy-*`, `Sec-WebSocket-*`…) are left out; scripts may set
`Cookie`, `Origin`, `User-Agent` as in Node and Deno. A header value's code units from U+0080 to U+00FF go out as their
UTF-8 bytes (`\u0085` as `C2 85`), not as the single byte Fetch's ByteStrings make them: OkHttp writes headers as
UTF-8 only. `WebSocket` offers no extensions (no permessage-deflate), fires
an `ErrorEvent` on failure as Node and Deno do, and an open one keeps the event loop waiting. Scripts also get the
modules `undici` (its web classes are the globals; dispatchers change nothing; `request` is unavailable) and `ws`
(`WebSocket` is the global one, constructed by ws' name; no server), so libraries written for them load.

### Node.js APIs (`neonjs-node`)

The optional `neonjs-node` module gives scripts the `node:` built-in modules of Node.js 26 that make sense in a
sandbox, so that libraries written for Node (bundled, see below) run unchanged:

```kotlin
val engine = NeonEngine.builder().webGlobals(true)   // required: several node: modules are the web globals
    .extension(NodeExtension(NodeOptions.builder().env(mapOf("TOKEN" to token)).argv(listOf("bot.js")).build()))
    .build()
```

Scripts then have `require` (built-in and host-defined modules only; no file system), `import` of the same
modules, `global`, `Buffer` (loaded on first use), Node's `setTimeout` family (Timeout objects with `ref`, `unref`,
`refresh`) and V8's `Error.captureStackTrace` / `Error.stackTraceLimit`. There is **no `process` global**:
`import process from 'node:process'` gives it, so libraries that tell Node from browsers by `globalThis.process`
take their web paths (fetch and WebSocket, from `neonjs-net`).

| Module | What it is |
|---|---|
| `assert`, `assert/strict`, `events`, `path` (`posix`, `win32`), `querystring`, `stream` (`promises`, `consumers`), `string_decoder`, `url`, `util` (`inspect`, `format`, `types`, `promisify`, `deprecate`, `parseArgs`, `parseEnv`, `MIMEType`, `diff`, `getCallSites`…) | Node 26.11's own JavaScript, ported with few changes (`tools/port_node.py`); what V8 or C++ gives Node comes from the engine (`util.types`, promise and proxy details, call sites, IDNA, the string decoder, the `.env` parser) |
| `buffer` | Node 26's API and errors over the engine's typed arrays (`allocUnsafe` is zeroed) |
| `process` | `env`, `argv`, `cwd`, `platform` from `NodeOptions` (nothing of the host's environment otherwise; `DotEnv.parse(text)` reads a `.env` file's text as Node does, for `NodeOptions.builder().env(...)`, since `process.loadEnvFile` has no file system to read); `nextTick`; `exit` ends the evaluation (`NodeOptions.onExit`), never the host; `'uncaughtException'` / `'unhandledRejection'` / `'warning'` listeners and the exception capture callbacks; `getBuiltinModule`, `finalization`, `ref` / `unref`; `stdout` / `stderr` to the console sink |
| `timers`, `timers/promises` | over the web globals' timers (`maxTimers` applies) |
| `crypto` | hashes and HMACs (`createHash`, `createHmac`, `hash`; also as Transform streams), `randomBytes` / `randomInt` / `randomUUID`, `timingSafeEqual`, `webcrypto`; ciphers, signatures and keys are not there |
| `zlib` | Node's own `lib/zlib.js` over java.util.zip: the streams (`createGzip`, `createInflate`…), the one-shot functions (`inflateSync`, `gunzip`…) and constants; output bounded by `maxOutputLength` and the allocation limit; no Brotli, Zstandard or ZIP archives |
| `os` | the platform and architecture, `process.env`'s `HOME` / `TMPDIR`, the engine's memory; neutral values for the rest (never the host's) |
| `http`, `https` | `STATUS_CODES`, `METHODS`, header checks; requests and servers load but are not available (fetch is the network) |
| `fs`, `fs/promises`, `child_process`, `net` (`isIP`), `tls`, `dns`, `worker_threads` | load, so that a library importing them still loads; their functions say `ERR_UNAVAILABLE` when used (`fs.existsSync` finds nothing, `isMainThread` is true) |
| `async_hooks` | `AsyncResource` (and `events`' `EventEmitterAsyncResource`) as with no hook enabled; no asynchronous resources are tracked, so `AsyncLocalStorage`, `createHook` and the current ids say `ERR_UNAVAILABLE` |
| `module` | `builtinModules`, `isBuiltin`, `createRequire` |

`NodeOptions.platform` is the host's (`android`, `win32`, `darwin`, `linux`) unless the host names one, and gives
`path`, `url` and `os` their POSIX or Windows rules, as Node's does; `cwd` defaults to that platform's root (`C:\` or
`/`), never the host's working directory. Not there: `vm`, Brotli, Zstandard, ZIP archives, the web's streams (`stream/web`, `Readable.toWeb`), `AsyncLocalStorage` and async hooks, source maps,
`node:test`, `Error.prepareStackTrace`, `path.matchesGlob` (Node's minimatch), and unref'd `setImmediate` timing
exactly as Node's. `util.inspect` runs guest code as Node does (`[util.inspect.custom]`, getters with `getters: true`),
and so does `console` by default, formatting with `util.format` and `util.inspect` as Node's console does;
`NodeOptions.builder().consoleInspect(false)` keeps the core's formatting, which runs no guest code. The module ports parts of Node's lib sources under
Node's MIT license (see `NOTICE`).

#### Libraries from npm (bundled)

NeonJS reads no `node_modules`: a script and the packages it uses are bundled into one file first, for instance with
[esbuild](https://esbuild.github.io/) (`node build.mjs app.js app.bundle.js`):

```js
import { build } from 'esbuild';
import { builtinModules } from 'node:module';

const [entry, outfile] = process.argv.slice(2);
await build({
  entryPoints: [entry],
  outfile,
  bundle: true,
  // packages resolve to their "default" exports: where they have one, their build for web runtimes (fetch, WebSocket)
  platform: 'neutral',
  mainFields: ['main', 'module'],
  // a script, which has require but no module or exports
  format: 'iife',
  // given by neonjs-node and neonjs-net
  external: [...builtinModules, ...builtinModules.map((m) => `node:${m}`), 'undici', 'ws'],
});
```

Native add-ons that a package loads only if present (in a `try`, or with a fallback) go in `external` too; they are
never there, and the package does without them. The host evaluates the bundle, then runs its event loop:

```kotlin
val engine = NeonEngine.builder().webGlobals(true)
    .sandbox(SandboxPolicy.builder().maxExecutionTime(10_000).limitsPerTask(true).build())   // per task: it runs on
    .extension(NetExtension(NetOptions.builder().allowHosts("api.example.com").build()))
    .extension(NodeExtension(NodeOptions.builder().env(mapOf("API_TOKEN" to token)).build()))
    .build()
engine.newContext().use { ctx ->
    ctx.setUncaughtErrorHandler { error, rejection -> log.warn("script", error) }
    ctx.eval(bundle, "app.js")
    ctx.runEventLoop()   // until nothing is pending (open sockets, timers, fetches), or interrupt()
}
```

Without a host of one's own, the CLI runs a bundle the same way (see [CLI](#cli)).

## Android

NeonJS is a JVM engine that also runs on Android: the jars (core, intl, Kotlin stdlib, ASM) are converted to dex by
the app build like any library, and the engine keeps to APIs available from **API level 26**. Only code generated at
run time needs platform support, so it goes through one interface, `dev.mooner.neonjs.jit.CodeDefiner`:

| Platform | Definer | Compiled / adaptive mode | `Java.extend` |
|---|---|---|---|
| Standard JVM | built in (`JvmCodeDefiner`: hidden classes) | JVM bytecode | yes |
| Android with `neonjs-android` | `DexCodeDefiner`, found through `ServiceLoader` | each JIT class translated to dex (dx, or D8 with `neonjs-android-d8`), loaded by `InMemoryDexClassLoader` | yes |
| Android without it | none usable: detected once, before any code generation | interpreter only | no (TypeError) |

```kotlin
// app/build.gradle.kts
dependencies {
    implementation("dev.mooner.neonjs:neonjs-core:…")
    implementation("dev.mooner.neonjs:neonjs-android:…")   // JIT on Android
    // implementation("dev.mooner.neonjs:neonjs-android-d8:…")  // optional: D8 instead of dx (see below)
    implementation("dev.mooner.neonjs:neonjs-intl:…")      // optional: Intl, Temporal calendars (bundles ICU4J)
    implementation("dev.mooner.neonjs:neonjs-net:…")       // optional: fetch and WebSocket (OkHttp's Android artifact)
}
```

The repositories are the ones in [Installation](#installation). `neonjs-android-d8` gets its r8 dependency from
Google's Maven repository (`google()`), which Android builds already use. The jars are Java 21 class files, so the app's build tools (D8) must accept that class file version.

The engine needs API 26+ (`java.time`, `java.lang.invoke`, `InMemoryDexClassLoader`). Adding `neonjs-android` is
enough; to also keep converted code across launches, pass a cache directory:
`NeonEngine.builder().codeDefiner(DexCodeDefiner(context.codeCacheDir))` (dex files are stored read-only, as Android 14+
requires for dynamically loaded code; the optimizing tier's code, made for what one run saw, is not kept). The jars
carry their R8/ProGuard rules (the engine is kept as is, because generated code calls it by name). Loading code
generated at run time is dynamic code loading in Google Play's sense: check the policies that apply to how your app
obtains its scripts.

Measured on a Galaxy Z Fold7 (Android 17, API 37) with the CLI dexed by d8, AOT-compiled with dex2oat (as an
installed app is) and run through `app_process` with the screen on:
- Test262 (`language/`, `built-ins/`, `annexB/`) passes on ART in the interpreter (48,631 / 48,631) and with the dex
  JIT, where every compiled function is translated by dx on the device. ART's own JIT then compiles the loaded code
  to machine code like any other.
- A simple numeric loop runs about 5× faster with the dex JIT than in the interpreter (≈38 vs ≈180 ns per iteration).
- Compiling a small function costs about 0.3 ms with dx (about 0.06 ms with hidden classes on a desktop JVM) and about
  16 KB of memory when it gets a dex file and class loader of its own. Background compilation puts the functions
  compiled together in one dex file and class loader, and identical code is compiled once. Keep the default
  `ExecutionMode.ADAPTIVE`, which compiles hot functions only; `COMPILED` pays this for every function that runs.

The translation step is pluggable as well (`dev.mooner.neonjs.android.DexConverter`). The default is dx, the dexer of
the Android SDK before D8: no longer maintained, but it only ever reads the engine's own generated code, and every class
Test262 generates translates. A class goes through dx's optimizer, which takes two to four times as long, when one of
its methods is otherwise past 10,000 code units, above which ART never compiles a method.
`neonjs-android-d8` replaces it with D8 from Google's r8 library (`com.android.tools:r8`), which is maintained and has
no Java 8 class file ceiling. Adding the module selects it; `DexCodeDefiner(converter = …)`
or `-Dneonjs.dexConverter=dx|d8` choose explicitly. D8 is made for whole-program builds, though: each conversion costs
far more on a phone (5,000 small functions converted one at a time, measured back to back: ≈44 s against ≈2.2 s with
dx), which the batches of background compilation spread over many functions, and the library adds ≈7.7 MB of dex.
Test262 passes with it (on a JVM, every generated class translated; on the device, the statements and Array parts in
compiled mode, 191,685 functions translated by D8). It has run on API 37 only; it refers to some APIs newer than level
26, and where a conversion fails the code stays in the interpreter (`Java.extend` throws a TypeError). Emitting dex
directly, without class files, is reviewed in [docs/DEX_BACKEND.md](docs/DEX_BACKEND.md).

Without a device, `-Dneonjs.codeDefiner=dev.mooner.neonjs.android.DexCheckingDefiner` runs any test suite on a JVM with
every generated class translated by dx first (the whole Test262 main suite passes this way, also with D8:
`neonjs-android-d8` on the class path and `-Dneonjs.dexConverter=d8`); `-Dneonjs.codeDefiner=isolated` reproduces the
class loading conditions only. On Android, `maxAllocatedBytes` is the heap's growth during an evaluation, coarser than
HotSpot's per-thread count (docs/SECURITY.md, "Allocation budget").

Android 8.0 and 8.1 (API 26–27): class hierarchy analysis in their ART keeps a pointer to the only implementation of an
interface method after the implementing class has been unloaded, and reads it when the next implementing class is
linked; during a garbage collection that aborts the runtime (`Check failed: self == thread_running_gc_`) or corrupts
the heap (fixed in Android 9). Generated classes are unloaded with their class loaders, so the engine never lets one be
the only implementation there: the JIT's `CompiledCode` has two built-in implementations, and `Java.extend` adapters
that implement interfaces stay loaded for the life of the process on those versions (elsewhere they are unloaded with
their context).

## Project layout

| Module / package | Contents |
|---|---|
| `neon-vm` (working name) | the execution core JavaScript and other languages run on: the JIT's policy and queue, the `CodeDefiner` SPI, the optimizing tier's language-neutral core (`…jit.opt`: IR, passes, code generation) and what it reads of code units, frames and agents; no JavaScript on its class path (docs/IR_NEUTRALITY.md §10) |
| `neonjs-core` `dev.mooner.neonjs` | public API: `NeonEngine`, `NeonContext`, `NeonValue`, `SandboxPolicy`, `HostAccess`, module loaders |
| `…parser` | lexer and parser (ESTree-like AST, early errors, Unicode 17 identifiers) |
| `…compiler` | scope analysis and bytecode emitter |
| `…vm` | interpreter, environments, generators/async, promises jobs, modules, eval |
| `…jit` | JVM bytecode compiler (ASM, T1), JavaScript's runtime helpers and dialect of the optimizing tier (`…jit.opt`: its builder, ops, kinds, code generator) |
| `…runtime` | object model (shapes, property maps, inline caches), values, abstract operations, agent/realm |
| `…builtins`, `…regexp`, `…unicode` | standard library, RegExp engine, Unicode tables |
| `…interop` | host object bridge, overload selection, interface proxies, `Java.extend` adapters |
| `neonjs-intl` | ECMA-402 (`Intl`, locale-sensitive methods) on ICU4J, found through `ServiceLoader` when on the class path |
| `neonjs-android` | `CodeDefiner` translating generated classes to dex (dx) for the JIT and `Java.extend` on Android |
| `neonjs-android-d8` | optional `DexConverter` using D8 (r8 library) instead of dx |
| `neonjs-net` | `fetch` and `WebSocket` over OkHttp: `NetExtension`, `NetOptions` (the policy), the `undici` and `ws` modules |
| `neonjs-node` | Node.js APIs: `NodeExtension`, the `node:` modules (`lib/`: Node's own sources and NeonJS's), their Kotlin side |
| `neonjs-lint` | linter: `NeonLint.lint` (the parser's recovery mode, the scope analysis, rules), `EngineGlobals`; see docs/LINT.md |
| `neonjs-cli` | command-line runner and REPL |
| `neonjs-test262` | Test262, web-platform-tests and Node.js test runners |
| `neonwasm` `dev.mooner.neonwasm` | WebAssembly 2.0 without SIMD on `neon-vm` alone (experimental, not published): `WasmModule.decode`, the validator, the interpreter, instances; WASI preview 1 over an in-memory file system (`…wasi`); see docs/NEONWASM.md |

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the internals, and [docs/OPTIMIZING_TIER.md](docs/OPTIMIZING_TIER.md) for
the optimizing compiler tier being built (off, and mostly not there yet).

## Testing

```bash
./gradlew :neonjs-core:test                       # unit tests (API, interop, sandbox, inline caches, …)
git clone https://github.com/tc39/test262 third_party/test262
./gradlew :neonjs-test262:installDist
neonjs-test262/build/install/neonjs-test262/bin/neonjs-test262 --root third_party/test262 [--mode compiled|adaptive] [--staging] [--intl] [path filters]
```

`--staging` and `--intl` add `test/staging/` and `test/intl402/` to the default selection.

A mutation fuzzer over the same corpus runs each mutated test in the interpreter and in compiled mode under tight
limits, and reports engine-internal exceptions, runs that ignore the time limit, and results that differ between
the two tiers:

```bash
java -Xss64m -cp "neonjs-test262/build/install/neonjs-test262/lib/*" dev.mooner.neonjs.test262.FuzzKt --root third_party/test262 --iterations 100000 --threads 6 --seed 1 --out fuzz-out
```

With `--mode adaptive` it compares the interpreter with adaptive mode instead; add `-Dneonjs.jit.osrStress` so that
every loop continues in compiled code after its first iteration. The Test262 runner takes the same property, and
`-Dneonjs.jit.deoptStress=N`, which gives compiled code exits to the interpreter (at its start, its loops, inside and
after the calls it inlines) and takes one in N of them, so that programs run through deoptimization, and
`-Dneonjs.jit.t2Stress`, which runs every function the optimizing tier can compile in its code
([docs/OPTIMIZING_TIER.md](docs/OPTIMIZING_TIER.md)).

The runner executes each test in strict and sloppy mode as required, supports `$262` (including
`createRealm`, `evalScript`, `detachArrayBuffer` and multi-agent `$262.agent`), modules and async tests, and
writes failures to `--out`. Note: Test262 must be checked out with LF line endings (`core.autocrlf=false`); a few
tests check source text exactly.

The runner exits with status 1 when a test fails that `--known FILE` does not list (`neonjs-test262/known-failures.txt`
holds the two ICU-data failures of `intl402/`).

The web globals are tested with the `.any.js` tests of [web-platform-tests](https://github.com/web-platform-tests/wpt),
run as WPT's server runs them in a worker (testharness.js, `META: script` and `variant` included; fixtures are read
by a `fetch` of local files that only the runner defines). The directories it needs are listed in
`neonjs-test262/wpt-paths.txt`:

```bash
git init third_party/wpt && cd third_party/wpt
git sparse-checkout set --no-cone --stdin < ../../neonjs-test262/wpt-paths.txt
git fetch --depth 1 --filter=blob:none https://github.com/web-platform-tests/wpt.git <commit>   # WPT_COMMIT in ci.yml
git checkout FETCH_HEAD && cd ../..
java -Xss16m -cp "neonjs-test262/build/install/neonjs-test262/lib/*" dev.mooner.neonjs.test262.WptKt --root third_party/wpt     --known neonjs-test262/wpt-known-failures.txt encoding
```

Results are per subtest; `--write-known FILE` writes the current failures in the format of the known list. Tests meant
only for windows (`META: global=window`) are skipped unless named with `--include-window`, and to idlharness.js the global object looks like a dedicated
worker's: the web globals are what workers (and Node) have, which WebIDL exposes to windows and workers.

`neonjs-node` is tested with Node.js's own tests (`test/parallel` of the release it follows, the files
`neonjs-test262/node-tests.txt` names), each run as a CommonJS module with `process` in scope and NeonJS's own
`test/common` and `node:test`; a test passes when nothing is left uncaught and its exit code is 0:

```bash
git init third_party/node && cd third_party/node
git sparse-checkout set lib test/common test/parallel
git fetch --depth 1 --filter=blob:none https://github.com/nodejs/node.git <commit>   # NODE_COMMIT in ci.yml
git checkout FETCH_HEAD && cd ../..
java -Xss16m -cp "neonjs-test262/build/install/neonjs-test262/lib/*" dev.mooner.neonjs.test262.NodeTestsKt --root third_party/node --known neonjs-test262/node-known-failures.txt --retries 1
```

### On Android devices and emulators

`tools/android` runs the Test262 runner and Android-specific checks on a device or emulator through adb and
`app_process` (no APK):

```bash
./gradlew :neonjs-test262:installDist :neonjs-test262:d8Libs
python3 tools/android/bundle.py --out build/android/neonjs-test262.jar neonjs-test262/build/install/neonjs-test262/lib
python3 tools/android/device.py install build/android/neonjs-test262.jar          # push, compile ahead of time
python3 tools/android/device.py run neonjs-test262 dev.mooner.neonjs.test262.AndroidCheck
python3 tools/android/device.py push-test262 third_party/test262 language/statements built-ins/Array
python3 tools/android/device.py test262 neonjs-test262 --mode compiled --timeout 60000 language/statements built-ins/Array
```

`bundle.py` dexes jars with the SDK's D8 and keeps their resources; adding `neonjs-test262/build/d8-libs` makes a
bundle that uses D8 at run time. `AndroidCheck` covers what Test262 does not: the dex definer, background batches,
`Java.extend`, default methods of JS-implemented interfaces, host objects on ART's class library and d8-desugared
lambdas, and the cache directory. `InteropBench` (`device.py run neonjs-test262 dev.mooner.neonjs.test262.InteropBench
-n 50000`, or `java -cp "neonjs-test262/build/install/neonjs-test262/lib/*"` on the JVM) times host calls, overload
choice, wrapping and callbacks. `tools/android/ci-emulator.sh` runs these with dx and with D8 (pick the device
with `ANDROID_SERIAL`); the Android workflow runs it on API 26 and API 34 emulators. An emulator without Android
Studio (on Windows it uses the Windows Hypervisor Platform; in `cmd`, quote the package names, which contain `;`):

```bash
sdkmanager "system-images;android-26;default;x86_64"
avdmanager create avd -n neonjs-api26 -k "system-images;android-26;default;x86_64" -d pixel
emulator -avd neonjs-api26 -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect -no-snapshot
```

When the runtime aborts, `device.py` prints the abort message and the native backtrace of the crashing thread from the
device's crash log.

## License

NeonJS is licensed under the [Apache License 2.0](LICENSE). It includes data derived from the Unicode Character
Database, under the Unicode License V3 (see [NOTICE](NOTICE)).
