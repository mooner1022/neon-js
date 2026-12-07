# NeonWasm: WebAssembly on the Neon execution core

Status (2026-12-07): it has a decoder, a validator and an interpreter for WebAssembly 2.0 without SIMD, and all of the
2.0 core spec tests it can read pass. Functions are compiled to JVM bytecode by the execution core's JIT, as a dialect
of its optimizing tier (§2, "Compiled code"); the core splits the code of a function too large for one JVM method into
several. WASI preview 1 runs over an in-memory file system (§6), and all of the WASI testsuite's preview 1 programs
pass. Module `neonwasm`, package `dev.mooner.neonwasm`. It depends on the execution core (`neon-vm`) only: no
JavaScript.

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
  - **Tiers.** A function is compiled once. Without `tier2` its code is the tier's baseline: the pipeline without
    the passes that speculate. With `tier2` on it is made with those passes, which for wasm means loop-invariant
    code motion (wasm has no types or shapes to speculate on, and its code never leaves for the interpreter), and
    that is the function's only code (`Dialect.speculates`, docs/IR_NEUTRALITY.md). It used to be compiled twice,
    the baseline and then the tier's code over it; `-Dneonjs.jit.t2Once=false` still does, and a running loop then
    moves from the baseline to the tier's code at its header.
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
    compile a method of more than 8,000 bytes, and a method holds 64 KB at most. The core splits a larger one into
    methods under 8,000 bytes (docs/OPTIMIZING_TIER.md, "code the JVM compiles"), so a function of up to 131,072
    ints is compiled (`-Dneonwasm.jit.maxCode`; the core's own limit, JavaScript's, is a quarter of that). The limit
    bounds what compiling a function takes: 0.6 to 1.6 s for one of 90,000 to 105,000 ints, 2.8 s for one of 114,000
    the core then fails to split; in compiled mode that is the caller's time. A loop that fits one of those
    methods runs as it would unsplit. Where the code goes from one method to another, the locals both use pass
    through two arrays the function's activation allocates.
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
`-Pneonwasm.jitFlags=` (`tier2`, `t2Stress`, `t2Verify`, `osrStress`, `t2Stats`, `splitStress=N`: the core's
`-Dneonjs.jit.*`). All of the tests pass interpreted, compiled with the tier on (a function compiled once, §2),
compiled with `t2Stress` (every function's baseline made without the tier's passes, and its tier code installed
over that) and adaptive with `osrStress` (every loop enters compiled code at its first check). In a compiled run
some 8,400 functions are compiled and one is interpreted (`br_table.0.wasm`'s function 15 of the spec tests, which
the core cannot split, §5); 62 methods are split, into 195, and with `t2Stress`, where a function's baseline and
the tier's version of it are a method each, 129 into 720. With `splitStress=200` (every method of more than 200
bytes split into methods of about that size) 2,562 are split into 17,282, and the tests pass the same.

`WasmJitTest` covers what the suites' short functions do not: loops over a local of every type, nested loops with a
value beneath them on the operand stack, a `br_table` as a loop's back edge, a loop moving from the baseline to the
tier's code while it runs, traps leaving compiled code, and a function past the core's size limit (a loop over a
`br_table` of 64 ways, 33,621 ints).

`JitCoverageKt` (test sources) compiles every function of the modules it is given without running them, and prints
how many were compiled by size and why the others were not. With `-Dneonwasm.jit.opLines=true` compiled code has
each instruction's opcode as its line number (and the core's `-Dneonjs.jit.splitLines` numbers what it adds where it
splits a method): a sampling profiler's lines then say which instructions a function's time is in.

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
- Code made with the tier's passes is no faster than code made without here: there is nothing invariant to move
  out of these loops.
- **Coverage.** Of the 37,075 functions of the spec tests' modules, the WASI testsuite's programs and one large
  program (a Linux kernel with an aarch64 emulator, 15,328 functions), all but 3 are compiled, which is 99.2% of the
  code; 384 of their methods are split, into 4,496. The 3: one past the work
  the builder's liveness is given, and two the core cannot split (§5). Before the core
  split large methods 74% of the code was compiled, and the large program was no faster with the JIT: the time goes
  to its emulator's main loop, one function of 31,171 ints, about 125 KB as a JVM method.
- **The large program** (`UnkernelHostKt` in the test sources; adaptive mode; the console's output is the same in
  every run). Its emulator has a JIT of its own, which emits a wasm module for each hot block
  of the guest's aarch64 code (half of them of 4,096 ints or more); the host instantiates them, and they are
  compiled as any function is, once hot.

  Alpine's shell on that kernel, 512 MB (`seq 100000 | sort -r | tail -1` twice, then an `ash` loop counting to
  30,000; on 8 processors; three runs each, in turn, and one each before all of the changes; a run's times differ
  by 5 to 10% from the next):

  | | the sort | the sort again | the loop |
  |---|---|---|---|
  | the emulator's JIT off | 35.5–36.7 s | 34.6–36.0 s | 14.3–14.6 s |
  | the emulator's JIT on (the host's default) | 34.9–36.2 s | 30.1–30.9 s | 27.5–29.0 s |
  | off, before the last two changes below | 40.1–41.1 s | 39.7–40.4 s | 16.1–16.3 s |
  | on, before the last two | 35.9–39.5 s | 32.0–33.6 s | 29.4–30.9 s |
  | off, before all of them | 85.7 s | 85.2 s | 33.5 s |
  | on, before all of them | 48.8 s | 47.9 s | 36.0 s |

  - **What the changes were**, all in how the core splits a large method (docs/OPTIMIZING_TIER.md) but the second:
    a region writes only the locals assigned on the way to the block it leaves from; functions of up to 131,072
    ints are compiled (two of the kernel's are past the core's 32,768, one of them hot: a tenth of the time was the
    interpreter running it); a loop whose switch is too large for a region calls the regions of the switch's ways;
    a jump to a block that is a jump alone goes where that jump goes. With the emulator's JIT off, where all of the
    time is that loop, the run was 2.1 times faster for these; with it on, by a fifth to a third. The last two:
    - The few small blocks every arm of that loop ends in are copied into the arms (204 jumps to them, 10 KB):
      shared, they were a region every turn of the loop passed through. With the emulator's JIT off a tenth to
      an eighth faster; with it on nothing (the loop runs a 28th as often there). Where the copies leave code
      that cannot be cut too large for a region, the method is split without them (17 functions of the test
      programs).
    - A function is compiled once, not twice (§2). With the emulator's JIT on, 6 to 7% faster on the second sort
      and the loop: a run compiled 750 functions twice, 490 of the compilations splits of methods of 40 KB on
      average, 25 s of the JIT's own threads' time where it is 15 s now, and each of them classes for HotSpot to
      warm up again. With it off nothing: the tier's code of the main loop was no faster than its baseline.
  - **Which of the two is faster depends on the guest's work.** The second sort is a seventh faster with the
    emulator's JIT on, the shell loop 1.9 times slower. A run with it on emits about 410 modules, 2.6 MB of wasm,
    half of which the emulator replaces or frees again, and every one of their functions starts in the interpreter
    and is compiled as classes HotSpot has not seen. What was measured of it (before the last two changes):
    - It is not warming up. The loop five times in one boot: 34.8, 29.1, 29.4, 29.9 and 29.2 s with the
      emulator's JIT on, 16.1, 15.5, 15.5, 15.5 and 15.6 s with it off.
    - Of the kernel threads' cycles in that run, 51% are in code of HotSpot's optimizing compiler for generated
      classes, 18% in its first compiler's code for them, 6% in its bytecode interpreter, 6% in compiled code
      that was gone by the end of the run, 15% in NeonWasm's own code (indirect calls 5%, its interpreter 3%, the
      memory helpers 5%). The generated classes' cycles are spread over 733 classes, half of them in 57: the
      emulator's main loop first, with 11% of all cycles.
    - An emitted function loads the guest's registers into locals, then turns a loop with a `br_table` over the
      guest's basic blocks, one arm a block, and stores the registers at its end. That is the shape the splitter
      gives a region to each arm of. In a run their compiled code was called 83 million times, and a call
      entered 9.7 regions and moved 234 locals through the arrays: 25 read on the way into an arm, 19 written on
      the way out. `run` and the first region of the generated classes have 17% of all cycles.
    - An earlier state's run had 203 s of compiler threads' time in 82 s, against 24 s in 110 s with the
      emulator's JIT off.
  - **Tried and not kept**, none with a gain past what one run differs from the next by:
    - The region of the loop's switch taking in the loop's short ways round (the ways of the most frequent
      instructions and what they share), so that those turn without a call. Small, no change; large (26 ways, 7.4 KB),
      12% slower. In that region HotSpot's optimizing compiler left the memory helpers as calls, by its limit on
      what is inlined into one method (the method's own bytes count) and, with that lifted, by its limit on nodes.
      (Both this and the next were first measured while the blocks the arms share were still a region on every
      turn's way, which hid what they do; the times here are from after.)
    - A region going on at once where the region it called comes back to, reading only the locals that one
      assigns: 35.9–36.3 s, 35.4–35.5 s and 14.5–14.8 s against 36.1–36.8 s, 35.6–36.4 s and 14.4–14.6 s without
      (two pairs of runs).
    - The main loop's blocks laid out by how often they run, from counters put in its blocks for a run. Of its
      103 KB, the blocks that ran a million times or more are 25 KB and those that ran 100 million times or more
      5 KB; 2,131 of its 5,339 blocks ran at all. All with the emulator's JIT off, against 35.0–35.2 s, 34.2–34.3 s
      and 13.8–14.5 s with the copies alone, in the same build:
      - The blocks that ran fewer than a million times put at the end of the method before it is split, by the
        counts of the same commands: 27.8–28.3 s, 27.1–27.3 s and 11.2–11.4 s, a fifth faster (the arrays are read
        and written 48 thousand million times in a run where they were 87). By the counts of the boot alone,
        with the same proportion: 29.6–29.8 s, 29.3–33.3 s, 12.2–12.3 s. With every block that ran at all in the
        boot kept: 33.5–35.6 s, 32.9–35.0 s, 13.5–14.1 s. With the emulator's JIT on and counts taken so: 2 to 3%,
        within what runs differ by.
      - The blocks that ran 100 million times or more as one region besides: fewer moves still (33 thousand
        million), and no faster, 41.0 s, 39.7 s and 14.6 s. HotSpot's limit on what it inlines into one method
        again: with `-XX:-ClipInlining -XX:MaxTrivialSize=60 -XX:MaxInlineSize=60` the same code takes 27.8 s,
        26.4 s and 10.9 s. With the emulator's JIT on (and the counts of a run with it off) it was slower than
        without.

      Not built: it needs a first version of the method that counts, a second made from the counts and put in
      its place, and blocks that move without their exception ranges changing (§5).
    - The memory helpers (46 to 48 bytes) inlined at more calls than HotSpot inlines them at by itself. Its
      optimizing compiler inlines them at hot calls only; with `-XX:-ClipInlining -XX:MaxInlineSize=60
      -XX:MaxTrivialSize=60` at every call (its log shows it): no change, with the emulator's JIT on or off. Its first
      compiler never does (they are past its 35 bytes and its 10 slots of stack); with `-XX:C1MaxInlineSize=60
      -XX:C1InlineStackLimit=40` it does at more than half of the calls, and the run with the emulator's JIT on is 30
      to 55% slower (48.5–50.2 s, 42.8–45.2 s, 49.8–50.6 s), which speaks against making the helpers small enough for
      it to inline (the flags let it inline other methods of that size too). Never inlined
      (`-XX:CompileCommand=dontinline`), the run with the emulator's JIT off is 50% slower: 61.1 s, 60.7 s, 23.3 s.
    - Eight compiler threads (`-XX:CICompilerCount=8`), with the emulator's JIT on: the sorts 4 to
      5% faster, the loop the same.
  - Measured at earlier states of the splitter, with a loop of 20,000 and a sort of 20,000 lines:
    - Against the interpreter, with the emulator's JIT off: 7 times faster (a loop and a sort a tenth as long took
      17.7 s and 34.3 s interpreted, 2.4 s and 4.9–5.1 s compiled).
    - Without splitting, the code is slower than with the emulator's JIT off: with `-XX:-DontCompileHugeMethods`,
      where HotSpot compiles large methods whole and only those past 64 KB are split, the loop took 63.5 s and the
      sort 63.8 s (one run), against 28.0–28.6 s and 23.7–27.4 s split.
    - A split function allocates its two arrays at each call: about 29 GB of `long[]` in a run of 60 s with the
      emulator's JIT on, three quarters of all that is allocated (a sampling profile). The collector's pauses come
      to 0.7 s of that run. Reusing the arrays has not been tried; clearing half a gigabyte a second and those
      pauses are a few percent of the run at most.
    - Smaller methods are slower: of about 2,500 bytes (`splitStress=2500`), 32.6 s, 26.4 s and 29.9 s.

## 5. Next

1. **Translation** (done: §2, "Compiled code"). What is left:
   - **Large functions** are split by the core (§2, "Size"). What stays interpreted: a function of more than
     131,072 ints (none of the large program's 15,328), and one whose code has a stretch of more than 8,000 bytes
     with no place to cut it (1 of them: 14 KB of its 14.7 KB; why that stretch has none has not been looked into.
     A spec test's `br_table` of 16,000 ways is another). A split
     function allocates its two arrays at each call, and what reusing them would gain has not been measured (§4).
   - **A large function laid out by what runs.** The blocks of the large program's main loop that run seldom,
     put at its end before it is split, make its run a fifth shorter (§4, measured with counts from an earlier
     run). To have it: a first version of a split method that counts its blocks, a second made from the counts
     and installed in its place, and moving blocks that leaves exception ranges as they were.
   - **Functions that are a loop over a switch of blocks** (what the large program's emulator emits for the
     guest's code, and why that code is slower than the emulator interpreting): an arm that sets the switch's
     value to a constant and goes round could jump to the arm for it, and the arms that follow one another be one
     region. Not tried.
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
