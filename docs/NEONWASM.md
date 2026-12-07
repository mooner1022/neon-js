# NeonWasm: WebAssembly on the Neon execution core

Status (2026-12-07): it has a decoder, a validator and an interpreter for WebAssembly 2.0 without SIMD, and all of the
2.0 core spec tests it can read pass. Functions are compiled to JVM bytecode by the execution core's JIT, as a dialect
of its optimizing tier (§2, "Compiled code"); functions too large for one JVM method stay interpreted (§5). WASI preview
1 runs over an in-memory file system (§6), and all of the WASI testsuite's preview 1 programs pass. Module `neonwasm`,
package `dev.mooner.neonwasm`. It depends on the execution core (`neon-vm`) only: no JavaScript.

NeonWasm is the wasm runtime of docs/PYTHON_PLATFORM.md §5. C libraries and extensions are compiled ahead of time with
wasi-sdk to `.wasm` and run on NeonWasm, on the JVM and on Android alike. The runtime runs interpreted first, then
translated to JVM bytecode as a dialect of the neutral core (docs/IR_NEUTRALITY.md). The same runtime can later give
NeonJS its `WebAssembly` API.

## 1. The first slice

| file | what |
|---|---|
| `WasmTypes.kt` | value types (their encodings), function types (equal by structure), limits, table/memory/global types; the errors |
| `WasmModule.kt` | a decoded and validated module: `WasmModule.decode(bytes)` |
| `WasmDecoder.kt` | the binary format (§5): LEB128s with their limits, sections in order and of exact sizes, UTF-8 names, constant expressions |
| `WasmValidator.kt` | validation (§3, the algorithm of appendix A.3), compiling each body to the interpreter's code as it goes |
| `Code.kt` | that code: instructions with decoded immediates, blocks gone, branches resolved (`Op`) |
| `Interpreter.kt` | the dispatch loop; the less common numeric instructions (`Numeric`) and the bulk ones (`Bulk`) |
| `WasmRuntime.kt` | memories, tables, globals, functions (a module's or the host's), little-endian access |
| `WasmInstance.kt` | `WasmContext` (where code runs, within the core's limits) and instantiation (§4.5.4) |
| `WasmJit.kt` | the dialect: a function as the JIT's code unit (`WasmUnit`), its frame, the kinds of values, what the passes know of each instruction, what compiled code calls (`WasmRt`) |
| `WasmBuilder.kt` | a function's graph from the interpreter's code |
| `WasmCodegen.kt` | JVM code for the graph's instructions |

Supported: the MVP with multi-value, bulk memory, sign extension, non-trapping float-to-int conversions and reference
types (several tables, `funcref`/`externref`, the `table.*` instructions). This is what wasi-sdk emits by default.

Not yet supported:
- SIMD (a `v128` is malformed here);
- threads;
- WebAssembly 3.0's features (exceptions, tail calls, GC, memory64, multiple memories);
- the text format;
- the JS API.

## 2. How it works

- **Decoding and validation happen at once.** `WasmModule.decode` rejects a malformed module
  (`WasmMalformedException`) or an invalid one (`WasmInvalidException`). A module that decodes can always be
  instantiated, given its imports.
- **Validation compiles each body.** The validator knows the operand stack's height at every instruction. So each
  branch gets the position it jumps to and the height its values move to, and blocks leave nothing at run time:
  - a branch whose values are already in place is a plain jump;
  - `if` is a conditional jump, and `else` a jump to the end;
  - unreachable code is not emitted.
- **Values.** All of a context's frames share one `long[]` holding numbers' bits, with an `Object[]` beside it for
  references. i32 and f32 values sit in the low 32 bits.
  - Reinterpretations and `i32.wrap_i64` are therefore no code at all.
  - Floats keep their exact bits: `neg`, `abs` and `copysign` are bit operations.
  - The roundings (`ceil`, `floor`, `trunc`, `nearest`, `sqrt`) and `min`/`max` quiet a signaling NaN, as wasm
    requires. Java's `Math.floor` and `Math.ceil` return the NaN unchanged, so this is done explicitly.
- **Calls.** Each wasm call is one JVM call of the interpreter. The callee's frame starts at its arguments on the
  shared stack, so nothing is copied. A host function's arguments are read from there, and a call from the host
  starts above the frames in use, so wasm → host → wasm re-entry works.
- **Dispatch size.** The dispatch method is about 4,300 bytes of bytecode, under HotSpot's 8,000-byte limit on methods
  it compiles.
- **Memory.**
  - A memory is a `byte[]` of whole pages, so it can grow to 32,767 pages (a JVM array's limit), not wasm32's 65,536.
    Past that, `memory.grow` gives −1, as wasm allows.
  - Loads and stores use little-endian byte-array VarHandles on the JVM. On ART, values are assembled from bytes,
    because ART's view accesses are slow at unaligned addresses (as for NeonJS's typed arrays: `BufferOps`).
- **Limits** (the execution core's `VmAgent`, from `VmConfig`):
  - Call depth is limited by `maxCallDepth`: past it the call is a trap, "call stack exhausted", and so is a JVM
    `StackOverflowError`.
  - `checkInterrupt()` runs at loop headers every 4,096 iterations and at calls every 1,024. It enforces the time
    limit, the instruction budget, the allocation limit and the host's interrupt. These end the execution with a
    `TerminationException`, which is not a trap.
  - `memory.grow` is charged against the allocation limit beforehand; where the limit refuses, the result is −1.
    So are a module's memories and tables at instantiation (a `ResourceLimitException`; a failed allocation is a
    `WasmException`, never the host's `OutOfMemoryError`) and `table.grow` (−1).
  - The value stack's growth is charged too, and capped at 8M slots: past either, or where it cannot be allocated,
    the call is a trap, "call stack exhausted" (frames of 50,000 locals 3,000 calls deep wanted 150M).
  - A function's declared locals are kept as the binary gives them, in runs of one type, never one entry per
    local: "50,000 i32s" takes a few bytes to write.
- **Compiled code.** WebAssembly is a dialect of the execution core's optimizing tier (docs/IR_NEUTRALITY.md), the
  first with no baseline compiler of its own: the tier's baseline is its first compiled code.
  - **What is compiled.** The interpreter's code (`Code`) is the bytecode the tier reads: locals are its registers,
    and each instruction becomes a graph instruction (`WasmBuilder`) and then JVM code (`WasmCodegen`). A branch is a
    move on the builder's stack, so `local.get`, `local.set`, constants and `drop` make no code. An integer
    comparison before a branch is tested by the branch itself.
  - **When.** The core's policy decides (`Jit.prepare`, by the context's `VmConfig`): `executionMode` interpreter,
    adaptive (compiled after 1,000 calls or about 64,000 loop iterations, on the JIT's worker threads) or compiled
    (at the first call). `WasmContext()` is adaptive with the tier on; a context given a `VmConfig` runs as that says,
    and a `VmConfig` as made is interpreted.
  - **Tiers.** The baseline is the tier's pipeline without speculation. With `tier2` on, the function is compiled
    again with the passes that speculate, which for wasm means loop-invariant code motion: wasm has no types or
    shapes to speculate on, so the two differ little. A running loop moves from the baseline to that code at its
    header.
  - **Values.** A reference is an `Object`, a number an `int` or a `long`. Floats are held as their bits, as in the
    interpreter's slots, and their arithmetic converts at each instruction; the core needed no `float`
    representation. Because `i32.wrap_i64` is no code, an i32 may be held in a `long`: each i32 use takes the low
    half.
  - **Calls** keep the interpreter's convention, so that either kind of code calls the other: arguments and results
    are on the context's value stack at the callee's frame. Between calls, compiled code holds locals and operands
    in JVM locals.
  - **On-stack replacement.** A loop the interpreter is running continues in compiled code once there is some: at
    its interrupt check, every 4,096 iterations, where the operand stack is empty at the loop's header.
  - **Sharing.** The code reads its instance and context from its frame, so a module's instances share it, and
    functions with the same graph share one class.
  - **Size.** A function's JVM method has about 4 bytes for each int of the interpreter's code. HotSpot does not
    compile a method of more than 8,000 bytes, so functions of more than 4,096 ints are not tried
    (`-Dneonwasm.jit.maxCode`), and those whose method comes out larger stay interpreted. Nothing splits a function
    into several methods yet (§5).
  - **Limits** are the interpreter's: the call depth and the interrupt check at each function's entry, and the check
    at loop back edges.
- **The host's API** (not a stable API yet):
  - `WasmContext(config).instantiate(module, imports)`, then `instance.function(name)!!.call(args)`.
  - Values cross as `Int` (i32), `Long` (i64), `Float` (f32), `Double` (f64), and references as they are: a
    `WasmFunction` for funcref, any object for externref, null for none.
  - `HostFunction(type) { args -> results }` is a function a module can import.
  - The spec tests use the raw path (`invokeRaw`), which keeps NaN payloads exact. The typed path goes through
    `Float`/`Double`.

## 3. Testing

**The spec tests.**
- **Source:** the core tests of WebAssembly/spec at its tag `wg-2.0` (fffc6e12, `WASM_SPEC_COMMIT` in ci.yml). These
  are the 90 files of `test/core`; its `simd/` directory is left out.
- **Conversion:** `wasm-tools json-from-wast` (wasm-tools 1.263.0, `WASM_TOOLS_VERSION`) converts them. Locally this is
  `tools/wasm-spec.sh`, which `tools/check.sh` runs; CI downloads wasm-tools' release binary. Without wasm-tools,
  `SpecTest` is skipped.
- **Runner:** `SpecTest` is one JUnit test per file, running its commands in order. It handles named and registered
  modules and the `spectest` host module.
- **Checks:**
  - `assert_return` compares bits, with `nan:canonical` / `nan:arithmetic` where the test says so.
  - Traps are compared by message.
  - `assert_invalid` and `assert_malformed` check that the module is rejected. Their messages are compared too, and
    mismatches are counted, not failed.
- **Known failures:** `neonwasm/spec-known-failures.txt` (file:line). `SpecTest` reports a listed command that passes.

**Execution modes.** The suites run in whichever mode is asked for, whatever a test's own configuration says:
`./gradlew :neonwasm:test -Pneonwasm.executionMode=interpreter|adaptive|compiled`, with the JIT's testing flags in
`-Pneonwasm.jitFlags=` (`tier2`, `t2Stress`, `t2Verify`, `osrStress`, `t2Stats`: the core's `-Dneonjs.jit.*`). All of
the tests pass interpreted, compiled with the tier on, compiled with `t2Stress` (every function's tier code installed
over its baseline) and adaptive with `osrStress` (every loop enters compiled code at its first check). In the compiled
runs 8,338 functions are compiled; the 58 that are not are past the JVM's method size.

`WasmJitTest` covers what the suites' short functions do not: loops over a local of every type, nested loops with a
value beneath them on the operand stack, a `br_table` as a loop's back edge, a loop moving from the baseline to the
tier's code while it runs, and traps leaving compiled code.

`JitCoverageKt` (test sources) compiles every function of the modules it is given without running them, and prints
how many were compiled by size and why the others were not.

Result:
- 27,437 commands pass and none fail.
- 581 are skipped: the `assert_malformed` tests of the text format (NeonWasm reads binaries only).
- 29 rejections give another message than the spec's. For example, "alignment must not be larger than natural" where
  the spec says "malformed memop flags", and "unexpected end" where it says "integer representation too long".
- No known failures.

`WasmRuntimeTest` checks what the spec tests do not:
- the core's limits: time, instruction budget, interrupt from another thread;
- the call-depth trap, and the context going on after it;
- host functions both ways, and host exceptions passing through;
- `memory.grow` at its maximum and at the allocation limit;
- link errors;
- floats through the typed API.

## 4. Speed

A first measurement of the interpreter (HotSpot 25, Ryzen 7 9800X3D, medians of 8 runs in one JVM):
- a recursive `fib(30)`, 2.7M calls: 35 ms;
- a loop of 3M iterations (`s += i & 7`): 135 ms.

For comparison, the same loop is 113–127 ms in NeonPy's interpreter and 66 ms in CPython 3.14
(docs/PYTHON_PLATFORM.md §10.2). Translation is what makes wasm fast; the interpreter is for starting immediately and
for code that is not hot.

Compiled (`JitBenchKt` in the test sources; HotSpot 25, Ryzen 3 PRO 4350G, a slower machine than the one above;
medians of 8 runs in one JVM):

| | interpreted | compiled (baseline) | with the tier | adaptive |
|---|---|---|---|---|
| `fib(30)` | 79 ms | 33 ms | 37 ms | 40 ms |
| the loop of 3M iterations | 117–212 ms | 4.7 ms | 4.7 ms | 7.1 ms |
| a loop storing and loading 3M bytes | 251–271 ms | 4.5 ms | 4.5 ms | 4.4 ms |

- Loops gain 25 to 60 times. Calls gain 2.4 times: a call still writes its arguments to the context's value stack,
  takes a frame object and enters the callee through a virtual call.
- The tier's code is no faster than the baseline here: there is nothing invariant to move out of these loops.
- **Coverage.** Of the 37,075 functions of the spec tests' modules, the WASI testsuite's programs and one large
  program (a Linux kernel with an aarch64 emulator, 15,328 functions), 98.9% are compiled, which is 74% of the code.
  Every function that is not is past the JVM's method size. In the large program those few are where the time goes:
  its emulator's main loop is one function of 31,171 ints, about 125 KB as a JVM method, where a method may have
  64 KB. That program is no faster with the JIT: in adaptive mode its shell loop takes the same time within the
  measurement's spread (15 to 18.5 s, 17 s interpreted), and its boot to the shell's prompt a second longer (6.2 to
  6.6 s against 5.4 s). Why the boot is longer is not established: compiling its 133 hot functions takes 0.8 s, on
  the JIT's worker threads.

## 5. Next

1. **Translation** (done: §2, "Compiled code"). What is left:
   - **Large functions.** A function is one JVM method, so one past 8,000 bytes of JVM code (about 2,000 to 4,000
     ints of the interpreter's code) stays interpreted. The core has no splitting of a function's code into several
     methods; it would serve every dialect (NeonJS's large functions keep their baseline for the same reason). For
     wasm each local and operand already has a slot on the context's value stack, which is where a value would
     live across two methods.
   - **Calls.** Arguments in JVM locals between compiled functions of one module, and a direct call in place of the
     virtual one.
   - **Android.** Classes go through `CodeDefiner`, as NeonJS's do; not run on ART yet.
2. **The JS `WebAssembly` API** in NeonJS, tested by WPT `wasm/jsapi`.
3. **3.0's features as code needs them:** exception handling (C++), tail calls. The spec tests then move to `wg-3.0`.
4. **NeonPy's FFI** onto C libraries compiled to wasm (docs/PYTHON_PLATFORM.md W2).
5. **More of WASI** where programs need it (§6): host directories behind the same boundary, preview 2.

## 6. WASI preview 1

Package `dev.mooner.neonwasm.wasi`:

| file | what |
|---|---|
| `Wasi.kt` | one program's WASI: its descriptors (the standard streams, then the preopened directories); `run` instantiates, calls `_start` and gives the exit code |
| `WasiConfig.kt` | arguments, environment, standard streams, preopens, clocks (`WasiClock`), randomness |
| `WasiFs.kt` | the in-memory file system: inodes for files, directories and symbolic links, hard links, nanosecond times; `fromHost` copies a host directory in |
| `WasiFunctions.kt` | the process, clocks, randomness, streams, `poll_oneoff`; sockets (none) |
| `WasiFiles.kt` | `fd_*` on files and directories, `path_*`, and the one routine that resolves paths |
| `WasiAbi.kt` | error numbers, flags and rights; the guest's memory, bounds-checked |

```
val out = ByteArrayOutputStream()
val wasi = Wasi(WasiConfig.builder().args("prog").env("K", "V").stdout(out).preopen("/", WasiFs().root).build())
val code = wasi.run(WasmContext(VmConfig()), WasmModule.decode(bytes))
```

**The sandbox.**
- A program sees only what its configuration gives it: its arguments and environment (nothing of the host's), its
  streams, and the preopened directories of in-memory file systems.
- No host file is ever opened: `WasiFs.fromHost` copies a directory in.
- **Size.** The files of a `WasiFs` hold at most `maxBytes` together (256 MiB by default); a write or resize past it
  is ENOSPC, and growth is charged to the allocation limit. A removed file no descriptor holds no longer counts.
- There are no sockets (`sock_*` give ENOTSOCK, or EBADF for no descriptor) and no processes (`proc_raise` is
  ENOSYS).
- **Paths.** A path is resolved from the directory descriptor a call is given, and that directory is the boundary.
  An absolute path, or `..` above that directory, is ENOTCAPABLE, through symbolic links too. A symbolic link to an
  absolute path is refused when it is made, and at most 40 links are followed (ELOOP past that).
- **Waits.** `poll_oneoff` waits for a clock on the calling thread, in slices of at most 50 ms. Between them it
  checks the execution core's limits (`checkWaitLimits`), so a time limit or an interrupt ends the wait.
- **Clocks and randomness** are the configuration's; `deterministic(seed, time)` fixes both. NeonJS's
  `SandboxPolicy.deterministic` is separate; the two meet when the JS API comes.
- A guest pointer out of bounds makes the call fail with EFAULT rather than trap.
- **Rights.** Each descriptor reports what applies to its kind, as wasmtime does. Only reading and writing are
  enforced; `fd_fdstat_set_rights` is ENOTSUP, as in wasmtime.

**Testing.**
- **Source:** WebAssembly/wasi-testsuite's `prod/testsuite-base` at 9d84631 (`WASI_TESTSUITE_COMMIT` in ci.yml;
  `tools/wasi-testsuite.sh`). These are its prebuilt preview 1 programs: 14 in C (wasi-sdk), 46 in Rust (wasmtime's
  own tests of WASI) and 12 in AssemblyScript.
- **Runner:** `WasiTestsuiteTest` runs each as its JSON says (arguments, environment, a directory copied into memory
  and preopened as `/`). It compares the exit code, and stdout and stderr where the JSON gives them, as the
  testsuite's own runner does: the output's first bytes against the expected ones.
- **Result:** all 72 pass, and `neonwasm/wasi-known-failures.txt` is empty. Endive, the other JVM runtime the
  testsuite lists, has 6 expected failures that come from Java's file API; an in-memory file system has none of them.
- **`WasiTest`** covers the sandbox's side: a `poll_oneoff` of 10 s ended by a time limit of 300 ms, and `fromHost`
  copying rather than opening.

Not yet supported:
- host directories (behind the same boundary);
- sockets;
- preview 2 (the component model);
- stdin as an interactive stream: `poll_oneoff` reports streams always ready.
