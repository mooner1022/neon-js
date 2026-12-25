# NeonWasm: WebAssembly on the Neon execution core

Status (2026-12-08): it has a decoder, a validator and an interpreter for WebAssembly 2.0, its vector instructions
(SIMD) included, and for tail calls, and all of the 2.0 core spec tests it can read pass, with the tail call
proposal's. Functions are compiled to JVM bytecode by the execution core's JIT, as a dialect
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
| `Simd.kt` | the vector instructions: what each is (`Simd`), the interpreter's dispatch of them, and their arithmetic a 64-bit word at a time (`SimdOps`) |
| `WasmRuntime.kt` | memories, tables, globals, functions (a module's or the host's), little-endian access |
| `WasmInstance.kt` | `WasmContext` (where code runs, within the core's limits) and instantiation (§4.5.4) |
| `WasmJit.kt` | the dialect: a function as the JIT's code unit (`WasmUnit`), its frame, the kinds of values, what the passes know of each instruction, what compiled code calls (`WasmRt`) |
| `WasmBuilder.kt` | a function's graph from the interpreter's code |
| `WasmCodegen.kt` | JVM code for the graph's instructions |
| `AccessInPlace.kt` | a function's calls of the memory helpers changed to accesses in the code itself, where its hot blocks are one method (§2, "Memory in compiled code") |

Supported: the MVP with multi-value, bulk memory, sign extension, non-trapping float-to-int conversions, reference
types (several tables, `funcref`/`externref`, the `table.*` instructions) and the fixed-width vector instructions
(`v128`, the 236 instructions of the SIMD proposal): all of WebAssembly 2.0, which is more than wasi-sdk emits by
default. Of 3.0, tail calls (`return_call`, `return_call_indirect`).

Not yet supported:
- relaxed SIMD (the instructions whose results differ by platform, fused multiply-add among them);
- threads;
- the rest of WebAssembly 3.0's features (exceptions, GC, memory64, multiple memories);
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
  references. i32 and f32 values sit in the low 32 bits. A v128 is two slots, its low 64 bits and above them its
  high 64 ("Vectors", below).
  - Reinterpretations and `i32.wrap_i64` are therefore no code at all.
  - Floats keep their exact bits: `neg`, `abs` and `copysign` are bit operations.
  - The roundings (`ceil`, `floor`, `trunc`, `nearest`, `sqrt`) and `min`/`max` quiet a signaling NaN, as wasm
    requires. Java's `Math.floor` and `Math.ceil` return the NaN unchanged, so this is done explicitly.
- **Calls.** Each wasm call is one JVM call of the interpreter. The callee's frame starts at its arguments on the
  shared stack, so nothing is copied. A host function's arguments are read from there, and a call from the host
  starts above the frames in use, so wasm → host → wasm re-entry works.
- **Tail calls.** `return_call` moves the arguments to the start of the frame, where a call has them, and the
  interpreter's `run` returns the function called in place of running it: its caller (`Interpreter.enter`) calls
  that one next, at the same place, so a chain of tail calls takes no JVM stack and no call depth. Compiled code
  does the same (its `run` returns the function), and a tail call of a host function is a call of it.
- **Vectors.** A v128 is two slots of the value stack, and two `long`s in compiled code: lane 0 is the lowest bits
  of the low word. Nothing here is the JVM's vector API (`jdk.incubator.vector`), which ART has not and HotSpot
  has only as an incubator module.
  - **Moves are of slots.** Validation counts heights and places locals in slots, so what moves a v128 is what
    moves two numbers: `local.get` of one is two `LOCAL_GET`s, a branch moves so many slots, a call's arguments
    are so many slots. Only the vector instructions know the two as one value; a function without a v128 is
    compiled exactly as before.
  - **An instruction is computed a word at a time** (`Simd.KIND`): `i8x16.add` is one function of two words
    applied twice, an extension of half a vector is a function of 32 bits applied to each half of a word, a
    narrowing a function of one operand's two words. The functions (`SimdOps`) loop over a word's lanes in a
    `long`; floats follow the scalar instructions' rules for NaNs, and `pmin`/`pmax` are the comparison alone.
  - **Interpreted:** `Op.SIMD` + the opcode, dispatched by kind (`Simd.exec`), outside the interpreter's own
    method.
  - **Compiled:** a vector instruction is the graph instructions that compute its result's words
    (`WasmBuilder.simd`). Where a word is what an i64 instruction computes (the bitwise instructions,
    `bitselect`, the i64x2 and f64x2 arithmetic, shifts and conversions of 64-bit lanes, `any_true`), it is that
    instruction, and JVM code in place; `v128.load` and `v128.store` are two i64 accesses (the store's high word
    first, so that a trap has written nothing), a lane's load or store the access of its width; the rest are
    calls of `SimdOps`'s functions, small static methods. Constants and lane moves make no call.
  - **To the host** a v128 is a `V128(lo, hi)`: an argument or a result of `call`, a global's `value`.
  - What it costs: an instruction on 8-, 16- or 32-bit lanes is a loop over the lanes of two words, not one
    machine instruction; this is the vector instructions' meaning for code that has them, not their speed.
- **Dispatch size.** The dispatch method is about 4,700 bytes of bytecode, under HotSpot's 8,000-byte limit on methods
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
  - **Values.** A reference is an `Object`, a number an `int` or a `long`. A float that an instruction made is a
    `float` or a `double`; one from memory, a global, a parameter or a call is its bits, as in the interpreter's slots,
    so that code that only moves it converts nothing, and where the two meet it is held as a float (`WasmKinds.join`).
    The conversions between them keep every bit. Every numeric instruction is JVM instructions, a `Math` function
    or one of `Numeric`'s small functions. Because `i32.wrap_i64` is no code, an i32 may be held in a `long`: each i32 use takes the low
    half.
  - **Calls** (`WasmCalls.kt`) between compiled functions are JVM calls with the arguments as parameters: a
    function's code is its class's method `callN(environment, fp, long...)`, N the number of parameters, each a `long`
    as in the interpreter's slots, so that one method per number serves every type and a `call_indirect` needs no
    adapter. A call goes to its function's *link*, whose entry is the function's code or, while it has none, a stub
    that puts the arguments on the value stack and calls as the interpreter does (host functions are such stubs for
    good). Nothing is written to the value stack and no frame is made; the call depth is counted by functions that
    call others, the interrupt check by those and by functions with loops. A function that calls itself calls its
    own class's method, which the JVM can put in place.
    The interpreter's convention (arguments and results on the context's value stack at the callee's frame) is still
    that of functions with references or more than 8 slots of parameters or more than one of results, of functions
    with tail calls, of code split into methods, and of the interpreter itself: either kind calls the other.
    `-Dneonwasm.jit.directCalls=false` makes it every function's.
  - **Memory.** Where the JVM has view handles, an access is a call of a function (`WasmRt.load32`) with the check of
    the address and a little-endian access of the memory's bytes. A function of up to 1,200 ints calls another form of it
    (`load32InLoop`), whose index the JVM checks once, in the form its compiler takes out of loops
    (`Objects.checkIndex`): the failed check is the trap. In larger ones it takes nothing out and costs more code: in
    every function, the code of HotSpot's first compiler for the large program of §4 with its emulator's JIT on was
    93 MB for 53, and the run a quarter to a third slower. On 64-bit Android it is an access in the code by
    `sun.misc.Unsafe`, right after the code's own check against the length of the bytes (`RawMemory`, which has the
    reasons and the rules; `-Dneonwasm.rawMemory=false` turns it off, and `true` turns it on elsewhere, for tests:
    `-Pneonwasm.rawMemory=true`). On 32-bit Android a function puts the bytes together.
  - **On-stack replacement.** A loop the interpreter is running continues in compiled code once there is some: at
    its interrupt check, every 4,096 iterations, where the operand stack is empty at the loop's header.
  - **Sharing.** The code reads its instance and context from its environment (`WasmEnv`), so a module's instances share it, and
    functions with the same graph share one class.
  - **Sharing between functions that differ in constants** (`WasmShapes`). An emulator with a JIT of its own makes a
    module for each hot block of its guest's code, and makes it again for every process of the guest that runs that
    code: the same function, with other addresses in it. Each was a class of its own, built, generated and defined, and
    run by the JVM's interpreter and its first compiler until it had been hot for long enough.
    - A function's *shape* is a hash of all its code depends on but the values of its constants and its accesses'
      offsets: its instructions, its locals, its index, and the types of its module.
    - The first function of a shape is compiled as any other, constants and all. When another module has one of that
      shape, the constants that differ become fields of its class (one for all that had one value in each function),
      set when an instance is made. The next that differs in no others is an instance of that class: it has its code as
      soon as its module is instantiated, code the JVM has compiled already. One that differs in more is compiled with
      those as fields too, six times at most.
    - A constant that never differed stays one, so what the JVM makes of it (a shift, a mask, an address) is as before.
    - Functions of one module never share so: the index is part of the shape.
    - What is kept of a definer's functions is bounded (half a million constants, and classes of 2 million ints of
      code, the least lately used going first). `-Dneonwasm.jit.shapes=false` turns it off.
  - **Size.** A function's JVM method has about 4 bytes for each int of the interpreter's code. HotSpot does not
    compile a method of more than 8,000 bytes, and a method holds 64 KB at most. The core splits a larger one into
    methods under 8,000 bytes (docs/OPTIMIZING_TIER.md, "code the JVM compiles"), so a function of up to 131,072
    ints is compiled (`-Dneonwasm.jit.maxCode`; the core's own limit, JavaScript's, is a quarter of that). The limit
    bounds what compiling a function takes: 0.6 to 1.6 s for one of 90,000 to 105,000 ints, 2.8 s for one of 114,000
    the core then fails to split; in compiled mode that is the caller's time. A loop that fits one of those
    methods runs as it would unsplit. Where the code goes from one method to another, the locals both use pass
    through two arrays the function's activation allocates.
  - **Memory in compiled code.** A load or a store is a call of a small helper (`WasmRt.load32` and the like):
    the bounds check and a little-endian access of the memory's bytes. HotSpot inlines it, but not into a method
    that with what was inlined has reached 8,000 bytes, and the methods a large function is split into are nearly
    that: there the helpers stay calls. The JVM's own handles are not held to that limit, so the access can be
    written in the code itself: the byte-array view's `VarHandle` on the memory's bytes, with the address as the
    index (negative, so out of every array's bounds, where the address or the offset is past 2^31), and the
    handle's check of the index is wasm's check of the address; what fails it is an
    `IndexOutOfBoundsException`, which the code's caller makes the trap. That form is not every access's: until
    HotSpot has compiled the code a handle's call costs many times a plain call, and code that runs a short
    while was slower with it everywhere. It is the form of the accesses of a function's hot blocks where those
    are made one method by an earlier run's counts (`AccessInPlace`, the core's `IrCodegen.hotCode`; §4, and
    docs/OPTIMIZING_TIER.md, "the blocks that run most"). On ART, where the views are slow, every access of a
    function past that size is in the code, by `RawMemory` (above): ART inlines no helper, and the large program's
    shell loop is 2.2 times faster for it (§4, "On ART").
    `-Dneonwasm.jit.siteAccess` makes it the form of every access (testing).
  - **Limits** are the interpreter's: the call depth and the interrupt check at each function's entry, and the check
    at loop back edges.
- **The host's API** (not a stable API yet):
  - `WasmContext(config).instantiate(module, imports)`, then `instance.function(name)!!.call(args)`.
  - Values cross as `Int` (i32), `Long` (i64), `Float` (f32), `Double` (f64), `V128` (v128), and references as
    they are: a `WasmFunction` for funcref, any object for externref, null for none.
  - `HostFunction(type) { args -> results }` is a function a module can import.
  - The spec tests use the raw path (`invokeRaw`), which keeps NaN payloads exact. The typed path goes through
    `Float`/`Double`.

## 3. Testing

**The spec tests.**
- **Source:** the core tests of WebAssembly/spec at its tag `wg-2.0` (fffc6e12, `WASM_SPEC_COMMIT` in ci.yml): the
  files of `test/core` and the 59 of its `simd/` directory. With them, the two files of the tail call proposal that
  are its own (`return_call.wast`, `return_call_indirect.wast` of WebAssembly/tail-call, `WASM_TAIL_CALL_COMMIT`).
- **Conversion:** `wasm-tools json-from-wast` (wasm-tools 1.263.0, `WASM_TOOLS_VERSION`) converts them. Locally this is
  `tools/wasm-spec.sh`, which `tools/check.sh` runs; CI downloads wasm-tools' release binary. Without wasm-tools,
  `SpecTest` is skipped.
- **Runner:** `SpecTest` is one JUnit test per file, running its commands in order. It handles named and registered
  modules and the `spectest` host module.
- **Checks:**
  - `assert_return` compares bits, with `nan:canonical` / `nan:arithmetic` where the test says so; a v128 lane by
    lane, as the test writes its lanes.
  - Traps are compared by message.
  - `assert_invalid` and `assert_malformed` check that the module is rejected. Their messages are compared too, and
    mismatches are counted, not failed.
- **Known failures:** `neonwasm/spec-known-failures.txt` (file:line). `SpecTest` reports a listed command that passes.

**Execution modes.** The suites run in whichever mode is asked for, whatever a test's own configuration says:
`./gradlew :neonwasm:test -Pneonwasm.executionMode=interpreter|adaptive|compiled`, with the JIT's testing flags in
`-Pneonwasm.jitFlags=` (`tier2`, `t2Stress`, `t2Verify`, `osrStress`, `reenterStress=N`, `t2Stats`, `splitStress=N`,
`splitColdStress=N`, `splitCoreStress`: the core's `-Dneonjs.jit.*`). All of the tests pass interpreted,
compiled with the tier on (a function compiled once, §2),
compiled with `t2Stress` (every function's baseline made without the tier's passes, and its tier code installed
over that) and adaptive with `osrStress` (every loop enters compiled code at its first check). In a compiled run
some 8,400 functions are compiled and one is interpreted (`br_table.0.wasm`'s function 15 of the spec tests, which
the core cannot split, §5); 62 methods are split, into 195, and with `t2Stress`, where a function's baseline and
the tier's version of it are a method each, 129 into 720. With `splitStress=200` (every method of more than 200
bytes split into methods of about that size) 2,562 are split into 17,282, and the tests pass the same; so they do
with `splitColdStress=2` or `3` besides, where half or two thirds of the blocks of each of those methods are moved
to its end first, as the blocks that ran seldom are with an earlier run's counts (§4); and with `splitCoreStress`
besides, where some of the others are made the one region that calls the rest, as the blocks that ran most are
with those counts, and their memory accesses are changed to accesses in place (2,300 such regions in a run, 30,000
accesses changed).

`WasmJitTest` covers what the suites' short functions do not: loops over a local of every type, nested loops with a
value beneath them on the operand stack, a `br_table` as a loop's back edge, a loop moving from the baseline to the
tier's code while it runs, traps leaving compiled code, a function past the core's size limit (a loop over a
`br_table` of 64 ways, 33,621 ints), and such a function counting its blocks in one instance and split with the
counts in the next, most of its ways put apart; and tail calls: a million deep, between two functions through a
table, with more arguments than the caller has, of the host's function, and at a loop's end.

`WasmShapesTest` covers functions of different modules that differ in constants and offsets (§2): what they give, traps
at every offset included, is what the interpreter gives, and the classes made are as many as there should be: one more
where a constant differs for the first time, where two that were equal so far differ, and past the most fields a class
may have.

`SimdTest` covers what the spec's vector tests do not: that the function compiled code calls for an instruction is
the one the interpreter's dispatch calls, and a v128 as two slots among other values (parameters, locals, a branch's
value, a call of the host, a global) in every mode. `AccessInPlaceTest` runs each memory helper's call and the access
it is changed to (§2) on the same memory, for offsets and addresses up to and past the memory's end and 2^31: the
same values, the same bytes written, the same failures.

`JitCoverageKt` (test sources) compiles every function of the modules it is given without running them, and prints
how many were compiled by size and why the others were not. With `-Dneonwasm.jit.opLines=true` compiled code has
each instruction's opcode as its line number (and the core's `-Dneonjs.jit.splitLines` numbers what it adds where it
splits a method): a sampling profiler's lines then say which instructions a function's time is in.

Result:
- 53,023 commands pass and none fail (25,478 of them the vector instructions').
- 1,102 are skipped: the `assert_malformed` tests of the text format (NeonWasm reads binaries only).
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

- Loops gain 25 to 60 times. Calls gained 2.4 times here, before they had JVM parameters ("Calls" below).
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
  | off, with the counts of an earlier run with it off (below; seven runs) | 30.8–33.5 s | 28.9–33.0 s | 11.8–13.5 s |
  | off, with those counts and the blocks that ran most as one region (below; seven runs, against 35.9–39.1 s, 35.0–38.6 s and 14.6–15.6 s without counts in the same builds, six runs) | 24.8–28.6 s | 23.7–25.9 s | 9.9–10.8 s |
  | off, before the last two changes below | 40.1–41.1 s | 39.7–40.4 s | 16.1–16.3 s |
  | on, before the last two | 35.9–39.5 s | 32.0–33.6 s | 29.4–30.9 s |
  | off, before all of them | 85.7 s | 85.2 s | 33.5 s |
  | on, before all of them | 48.8 s | 47.9 s | 36.0 s |

  - **Since** (2026-12-23): functions that differ in constants share a class, a loop's values share locals, and the
    passes take a third less time (§2; docs/OPTIMIZING_TIER.md). Smaller runs (`seq 30000`, a loop of 10,000), before
    and after:

    | | the sort | the sort again | the loop |
    |---|---|---|---|
    | the emulator's JIT on | 20.2 → 18.6 s | 13.2 → 11.6 s | 11.1 → 9.6 s |
    | the emulator's JIT off | 10.7 → 10.5 s | 10.2 → 10.0 s | 5.0 → 5.0 s |

    - Once warm, with it on, a loop of 3,000 is 2.0–2.6 s where it was 4.1–4.4. The sort eight times in one boot:
      23.0, 15.3, 11.8, 9.9, 8.8, 7.5, 7.3 and 7.1 s with it on, 12.5 falling to 10.0 s with it off: on is the faster
      from the fifth.
    - What is left is HotSpot's, as far as could be found. 47% of the samples of the main loop's hottest method are
      its compiler's moves of registers to the stack and back; going from region to region is about 28% of the time
      with the emulator's JIT on. Methods compiled whole (`-XX:-DontCompileHugeMethods`) are 3 to 4 times slower,
      regions of 12,000 and 16,000 bytes no faster, nor eight compiler threads or lower thresholds. A run that counts
      its blocks and is then split again by the counts would pay for itself after about 40 s; a recorded file gives
      the same at once.
  - **On ART** (redroid API 30, x86-64, two processors, a heap of 256 MB, 64 MB for the guest; a loop of 3,000):
    - With the emulator's JIT off, 5.3 s before and 2.4 s now (HotSpot: 1.5 s, by the loop of 10,000 above); a sort of 3,000 lines 3.5 and 1.8 s.
      90% of the time is in the compiled code of the guest's emulator.
    - With it on the loop is 3.5–5 s after three minutes: the emulator goes on emitting modules, and translating them
      to dex is 72% of the JIT's threads' time. **Off is the faster there.** A loop took up to 72 s, and two runs of
      four ended for want of memory, before a batch of the JIT's was bounded by its code (`JitQueue`).
    - Regions of 4,000 to 16,000 bytes make no difference to the speed. They are of 6,250 at most (3,846 with more
      than 256 locals and stack slots) for dx's sake: docs/DEX_BACKEND.md.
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
  - **With the counts of an earlier run** (`--record-profile FILE` in one run of the host, `--profile FILE` in
    the next; `SplitProfile` in the core, docs/OPTIMIZING_TIER.md). The blocks of a function that is split that
    ran under a 4,096th as often as its most-run block are put at its end before it is split, so that the
    regions of what runs are not cut where what does not run happens to lie.
    - With the emulator's JIT off and a file recorded with it off: 30.8–33.5 s, 28.9–33.0 s and 11.8–13.5 s,
      against 35.6–37.9 s, 34.9–37.6 s and 14.4–15.6 s without the file (seven runs each, in turn): a seventh
      to a sixth faster by the medians. Of the main loop's 4,966 blocks 2,033 ran at all and 455 stay where
      they were; it is split into 174 regions where it was 141. The run that counts is about twice as slow
      (71–82 s a sort).
    - The part: with a 512th, 33.0–33.9 s, 32.2–33.2 s and 13.1–13.4 s; with a 64th, slower than with no file
      (37.5–38.6 s, 37.1–38.3 s, 15.0–15.4 s); with a 32,768th, 35.3–35.4 s, 34.2–34.4 s and 13.5–14.0 s; with
      a 262,144th, 36.2–36.4 s, 34.4–35.9 s and 14.2–15.6 s (three runs each of the first two, two each of
      the others). Nearer, in another two rounds where a 4,096th gave 30.4–33.1 s, 29.8–32.9 s and
      12.1–12.8 s: a 2,048th 32.7–33.3 s, 32.4–35.7 s and 13.3–14.8 s, an 8,192th 32.4–35.0 s, 31.5–34.7 s
      and 12.5–13.9 s.
    - **A file is of one kind of run.** With the emulator's JIT on the main loop has other work, the
      instructions the emitted code leaves to it: by a recording with it on, 1,049 of its blocks stay. Of the
      times a block of the loop ran with it on, 59% are of blocks the file recorded with it off puts apart
      (600 blocks); the other way round 2.9% (6 blocks). A file of both recordings, each block with the larger
      of its two parts (1,055 blocks stay), gains nothing with the emulator's JIT off: 38.1–38.3 s,
      37.1–37.5 s and 14.7–14.9 s (two runs).
    - With the emulator's JIT on no gain was measured. With the file of both: 35.3–39.9 s, 30.0–31.9 s and
      27.3–29.3 s, against 35.0–37.5 s, 29.6–31.4 s and 27.8–28.3 s without (four runs each, in turn). A
      recording with it on has 232 to 261 methods where one with it off has 13: the others are the emitted
      modules' functions, which are not the next run's, and whose blocks nearly all run (below).
    - With a file, the emulator's JIT off is as fast or faster on all three commands: about 31 s, 30 s and
      12 s, against 36 s, 30 s and 28 s with it on. The host's default is as it was.
    - Before it was built, with counters put in the main loop's blocks after the copies (5,339 blocks, of
      which 2,131 ran; of its 103 KB, the blocks that ran a million times or more are 25 KB and those that
      ran 100 million times or more 5 KB) and the blocks that ran fewer than a million times moved, the gain
      was a fifth: 27.8–28.3 s, 27.1–27.3 s and 11.2–11.4 s against 35.0–35.2 s, 34.2–34.3 s and 13.8–14.5 s
      in the same build (the arrays read and written 48 thousand million times in a run where they were 87).
      Why that was more than what is built gains has not been looked into; what is built moves the blocks
      before the copies are made, since those are the same blocks in every run. By the counts of the boot
      alone, with the same proportion: 29.6–29.8 s, 29.3–33.3 s, 12.2–12.3 s. With every block that ran at
      all in the boot kept: 33.5–35.6 s, 32.9–35.0 s, 13.5–14.1 s.
  - **The blocks that ran most as one region, with their memory accesses in the code itself** (the core:
    docs/OPTIMIZING_TIER.md, "the blocks that run most"; §2, "Memory in compiled code"), by the same counts,
    which is what a run with `--profile FILE` now does.
    - With the emulator's JIT off: 24.8–28.6 s, 23.7–25.9 s and 9.9–10.8 s (seven runs), against
      35.9–39.1 s, 35.0–38.6 s and 14.6–15.6 s without a file in the same builds (six runs): by the medians
      (26.2 s, 24.9 s and 10.4 s against 37.0 s, 36.4 s and 14.9 s) three tenths faster. With the file and no
      core (`-Dneonjs.jit.splitCore=0`), 31.4 s, 30.7 s and 12.3 s (one run): the core is half of what a file
      gains, the other half is the blocks that ran seldom being out of the way. 13 of the kernel's functions
      get a core, the emulator's main loop among them (373 of its accesses changed), six of them at a second
      or third try (the first core came to a region of 8,000 to 10,500 bytes).
    - The core's size (`-Dneonjs.jit.splitCore`, hundredths of the most bytes a region may have) is 80, with
      which those are the times. With 62, where all but one of the 13 have their first core fit: 27.3–31.2 s,
      25.6–27.9 s and 10.7–12.0 s (ten runs; medians 29.9 s, 26.5 s and 11.0 s), and in each of five pairs of
      runs in turn 2.5 to 3.5 s slower on the first sort and 0.9 to 2.0 s on the second. With 100, 29.1–29.5 s,
      26.2–27.8 s and 10.8–11.9 s (two runs), as 62; with 45, 25.9–28.6 s, 25.5–26.4 s and 10.2–10.7 s (three
      runs), between the two. A core that is made again because it came out too large ends nearer the most that
      fits than one whose first size is safe, and that is what 80 gains; it is of one program's 13 functions.
    - Each half alone is a loss; both everywhere gain nothing more. The accesses in the code in every block and
      a core (`-Dneonwasm.jit.siteAccess=true`, cores of 62): 27.5–30.2 s, 26.2–27.3 s and 11.0–11.2 s (two
      runs), as with the helpers' calls outside the core. The accesses in the code everywhere, without counts:
      37.5–39.1 s, 36.7–38.3 s and 14.6–15.3 s with the emulator's JIT off, a twentieth slower, and with it on
      40.1–42.2 s, 36.2–36.7 s and 50.3 s, the loop 1.8 times slower (the emitted functions run in the JVM's
      interpreter and its first compiler's code for much of their lives, where a handle's call is slow). A
      core whose accesses are the helpers' calls: 39.6–40.0 s, 38.9–39.7 s and 14.1–14.9 s, slower than no
      core, as when it was first tried (below, "tried and not kept"): HotSpot inlines nothing into a method
      that size, and the accesses in the code are what it does not have to.
    - With the emulator's JIT on and a file recorded with it on: 38.3–39.0 s, 30.1–30.7 s and 26.1–26.7 s
      (two runs), against 33.3–35.6 s, 29.8–30.6 s and 27.6–28.2 s without (three runs, in turn): the first
      sort 4 s slower (31 cores are made, 12 of them twice, while it runs), the second the same, the loop 1.5 s
      faster; no gain, as with the counts alone. (With cores of 62: 37.6–38.5 s, 28.4–29.3 s and 27.8–28.0 s.)
      With the file recorded with it off: 43.0 s, 34.7 s and 30.7 s, slower throughout (a file is of one kind
      of run, above).
    - So the fastest way to run this program now is its emulator's JIT off and a file of such a run: 26 s, 25 s
      and 10 s, against 34 s, 30 s and 28 s as the host runs it by default.
  - **What the emulator's JIT may emit** (the capabilities the host tells it of; `-Dunkernel.jitCaps`, one run
    each unless said). NeonWasm has tail calls and the vector instructions now (§2):
    - Tail calls between its blocks, modules that enter one another by them, and its second module format:
      34.2 s, 30.9 s and 27.8 s with none; 36.2 s, 32.5 s and 29.2 s with `tail`; 34.2 s, 29.5 s and 27.6 s with
      `tail,chain`; 33.6 s, 30.3 s and 34.2 s with `tail,chain,v2`; 36.1 s, 32.6 s and 31.5 s with `v2`. Nothing
      past what one run differs from the next by, and the second format's loop slower: they stay off.
    - The vector instructions: 35.0–35.1 s, 30.4–31.7 s and 28.7–32.2 s with, 34.4–35.1 s, 29.8–31.1 s and
      29.0–32.0 s without (two runs each, in turn). The emulator uses them: 107 to 110 of a run's 405 modules
      have some, 1,400 instructions in all, and the console's output is the same. No faster or slower for this
      work, which is the shell's. They are on (`nosimd` takes them out), as they are under the JS host where
      the engine has them.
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
    - With the blocks that ran seldom at the end (above, as it was before it was built), the blocks of the
      main loop that ran 100 million times or more as one region besides: fewer moves still (33 thousand
      million against 48), and no faster, 41.0 s, 39.7 s and 14.6 s. HotSpot's limit on what it inlines into
      one method again: with `-XX:-ClipInlining -XX:MaxTrivialSize=60 -XX:MaxInlineSize=60` the same code
      takes 27.8 s, 26.4 s and 10.9 s. With the emulator's JIT on (and the counts of a run with it off) it was
      slower than without. (Kept since, with the memory accesses in the code so that nothing in it waits on
      that limit: above.)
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
  - **Measured, and not built for what it showed** (a build that counts each region's entries and the locals
    it reads and writes, and gives the splitter's own sets again; the console's output as in every run):
    - What moves. With the emulator's JIT off the main loop's regions are entered 10.9 thousand million times
      in a run and move 92.8 thousand million locals through the arrays (6.1 read at an entry; the loop split
      without the copies in that build); with it on
      the emitted functions are called 81 to 89 million times, enter 9.3 to 10 regions a call and move 226 to
      243 locals a call (13.3 read at an entry), 20 thousand million in all, and the main loop 13 more. From
      the run where moving blocks took the moves from 87.5 to 48.0 thousand million and the time from 83.3 s
      to 66.2 s, a move is about 0.43 ns: with the emulator's JIT on, all that is moved is about 14 s of 95,
      a seventh, and what the emitted functions move a tenth.
    - A home on the heap for the locals that cross regions, read and written where the code does and not
      moved at a region's edges. Not built. In the main loop it would read and write 72% of what is moved now
      if a local once read or written in a block is in a register to the block's end, 89% if to the next call
      only; with each local where it is cheaper, there or as now, 60%, but 97% of what is left once the blocks
      that ran seldom are moved. In the emitted functions it would be more than now, 139% (187%), and 91% with
      each local where it is cheaper: an arm uses 89% of what it is given (80% of what is read, all of what is
      written) and runs 10.6 blocks a visit.
    - The emitted functions' blocks by counts. Not built: with the blocks that did not run at all moved, 97%
      of their moves are left, and with those that ran under a million times, 96%.
    - Regions made of the blocks that follow one another in the run, not in the code. Not built: by the
      order of a run, regions of 3,000, 5,000 and 7,000 bytes would leave 48%, 38% and 31% of the main loop's
      crossings and 77%, 67% and 59% of the emitted functions', and the one such region tried (in the list
      above) was no faster for its fewer moves.
    - HotSpot's code leaving for the interpreter. A run with the emulator's JIT on has about 1,300 such
      leavings, a hundred every 10 s to its end, all for a branch taken that had not been. With HotSpot told
      not to compile on that assumption (`-XX:PerMethodTrapLimit=0 -XX:PerBytecodeTrapLimit=0`) the run is 15
      to 20% slower: 41.6–43.5 s, 36.4–37.7 s and 34.1–34.7 s against 36.3–36.8 s, 30.8–30.9 s and
      28.8–29.1 s. The assumption is a gain; the leavings are not where the time goes.
    - The emitted modules keep coming: 371 in a run of 102 s, 115 of them in its last 30 s, while the shell
      loop turns (about 3 a second). 370 of the 371 differ in their bytes, and 27 are nearly another: there is
      nothing to keep from one to the next.
    - What the host tells the emulator a compilation cost (`-Dunkernel.jitCost=0|1|2` of the host, in place
      of what it measures; two runs each). With 2, slow, the emulator emits fewer modules (376–384 where it
      emits 407–417) and the shell loop is 8% faster, the sorts the same: 35.8 s, 30.3–31.0 s and
      25.7–26.0 s, against 35.2–37.8 s, 30.5–31.7 s and 28.2–29.3 s measured. With 1: 35.5–36.5 s,
      30.9–32.0 s, 27.5–28.6 s; with 0: 33.3–34.6 s, 30.6–30.7 s, 27.5 s. The host measures, as it did.
    - The emulator can emit tail calls between its blocks if the host says it has them (NeonWasm had not then;
      with them, above, the times are the same).
      The modules it emits then are no smaller (median 5,852 bytes, a tenth of them over 20,189, the largest
      32,175, against 3,705, 16,928 and 32,170): the functions are not large for want of tail calls.
    - Calls between compiled functions (then with arguments written to the value stack, a frame, a virtual call).
      A run with the emulator's JIT off makes 23.8 million of them in 93 s, one with it on 102 million in
      105 s, 96 million of those indirect calls of emitted functions. A call costs 12 ns and an indirect one
      14 ns (a loop of 20 million calls of a small function; 1.7 ns a turn without the call), which is 0.4%
      and 1.4% of the runs; by the cycles above, 5% at most with it on. What a call of a large function costs
      besides is entering a split method (its two arrays, its first region), which other arguments would not
      change: nearly all of the 96 million are such, and 8.9 million of the 23.8.
    - Processors. The kernel has one, and its tasks are host threads of which one runs at a time (about
      7,300 changes of task in a run, 80 a second). Those threads have 91% of the run's time on a processor
      (86 s of 95 with the emulator's JIT off, 95 s of 105 with it on). The whole process uses 1.4
      processors with it off and 3.1 with it on, where HotSpot's compiler threads have 178 s of the 105.
    - The kernel for several processors. The bundle carries it as a patch of 2.1 MB onto this one (a custom
      section; the JS host's way of applying it, written again as a script, gives a module with the hash the
      patch names): 16,507 functions where this one has 15,328, the same instructions but for 14,046 of the
      threads proposal's (40 kinds: loads, stores and every read-modify-write of 8 to 64 bits, 8
      `memory.atomic.wait32` and 2 `notify`), an imported memory that is shared, 4 more imports (the
      processors' count, starting one, a task's stack dropped, the flag of the memory's data) and 3 more
      exports (a later processor's entry). Its host runs each processor as an instance of the module on a
      thread of its own, all on the one memory and each with its own table and its own emulator's JIT; a
      later processor's instance has the clock, the console, the task switch and the emulator's JIT of the
      host and none of its devices, and the timer is a thread that sets a bit in each processor's word and
      wakes it. NeonWasm has none of the threads proposal (§5).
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

### Against the same in Java

Small kernels in Rust, compiled to wasm, and the same in Java: the best of 12 runs in one JVM (HotSpot 24) and of 8 in
one process (ART, redroid API 30, x86-64, a smaller problem), in ms. "Before" is before calls with JVM parameters,
RawMemory and floats held as floats (§2).

| | HotSpot: Java | before | now | node 24 | ART: Java | before | now |
|---|---|---|---|---|---|---|---|
| `fib`, an i32 | 11.0 | 44.0 | 10.0 | 7.7 | 1.16 | 28.2 | 4.9 |
| `fib`, an f64 | 4.0 | 33.7 | 8.2 | 5.3 | 0.56 | 22.2 | 2.7 |
| 10M calls of a small function | 17.6 | 151 | 19.7 | 20.6 | 2.2 | 46.8 | 7.7 |
| 10M `call_indirect`s, four functions | 31.4 | 160 | 20.6 | 28.6 | 3.7 | 53.5 | 10.6 |
| matrix product (f64) | 4.9 | 11.7 | 9.1 | 4.8 | 0.63 | 19.8 | 1.33 |
| `a[i] = a[i] * x + b[i] * y` (f32) | 0.44 | 8.4 | 3.5 | 2.7 | 0.52 | 14.5 | 1.41 |
| Mandelbrot (f64) | 9.4 | 9.8 | 9.6 | 9.4 | 0.15 | 0.55 | 0.17 |
| sieve (bytes) | 13.3 | 38.8 | 19.9 | 13.6 | 1.8 | 8.8 | 4.7 |
| quicksort (i32) | 23.9 | 42.2 | 34.2 | 21.3 | 2.2 | 10.5 | 4.4 |
| FNV hash (bytes) | 6.5 | 6.6 | 6.7 | 6.5 | 0.89 | 3.2 | 0.87 |
| an interpreter's loop | 18.7 | 27.2 | 27.4 | 27 | 3.8 | 12.3 | 5.5 |
| n-body (f64) | 17.6 | 36.3 | 15.4 | 13.4 | 2.3 | 6.1 | 2.0 |

What is left of the difference of calls is the call depth and the interrupt check, which every call counts that can lead
to another; the `f32` row's Java loop is one HotSpot's compiler vectorizes.

A loop's interrupt check is a counter; where it has not run out, the back edge now goes to the loop's header itself, and
the call that resets it is an outer loop's to HotSpot's compiler. With both paths meeting before the header, that call was
in every loop: the counter was kept in memory, and the memory's bytes and their length were read again each time round
(the sieve 38 ms, with nothing else changed 19).

### One call that runs on

A program's main loop is one call. ART compiles such a method for the loop it is in, and that code keeps a loop's values
in memory and moves nothing out of it: the call stayed in it to its end, up to three times slower than the calls of the
table above, which run what ART makes of the method whole. A loop now leaves its code now and then and the function is
called anew at the loop's header (docs/OPTIMIZING_TIER.md, "Loops that run on"; `WasmRt.reenter`). The locals go into an
array, the bits of each, and on into the entry an interpreted loop is continued by.

The later part of one call of three seconds on ART (as above), and the best of calls with little work each, us per unit of
work (means of two runs):

| | one call, as it was | entering again | repeated, as it was | entering again |
|---|---|---|---|---|
| Mandelbrot (f64) | 0.186 | 0.062 | 0.062 | 0.062 |
| an interpreter's loop | 0.102 | 0.049 | 0.039 | 0.042 |
| 64-bit mixing | 0.0024 | 0.0017 | 0.0017 | 0.0017 |
| n-body (f64) | 0.119 | 0.088 | 0.079 | 0.079 |
| sieve (bytes) | 3,260 | 2,509 | 2,331 | 2,411 |
| `a[i] = a[i] * x + b[i] * y` (f32) | 82 | 63 | 70 | 71 |
| matrix product (f64) | 1,585 | 1,549 | 1,324 | 1,498 |
| hash (bytes) | 66 | 66 | 88 | 88 |
| calls in a loop | 0.0072 | 0.0069 | 0.0061 | 0.0061 |
| quicksort | 2,270 | 2,441 | 2,126 | 2,265 |

So a kernel called again and again pays for it: 3% on average here, the matrix product 13%, 1.5% on average in the kernels
of the table above (where the matrix product is as it was, quicksort 4% slower). The first call of each of those, in which
the code is made, takes a third less. Passed as arguments of a call instead of through an array, the locals took registers
from ART's code for the loop, which cost more. The large program's shell loop with the emulator's JIT off takes what it
took (2.8 s a time, the median of 30, either way): its loop is split into methods that are called.

## 5. Next

1. **Translation** (done: §2, "Compiled code"). What is left:
   - **Large functions** are split by the core (§2, "Size"). What stays interpreted: a function of more than
     131,072 ints (none of the large program's 15,328), and one whose code has more than 8,000 bytes with no place to
     cut it (a spec test's `br_table` of 16,000 ways; a stretch without a jump is cut now). A split
     function allocates its two arrays at each call, and what reusing them would gain has not been measured (§4).
   - **A large function laid out by what runs.** Done with the counts of an earlier run (§4): the large
     program three tenths faster with its emulator's JIT off, the blocks that ran seldom at the end and
     those that ran most one region with their memory accesses in the code. What is left: counting in the run itself (a first
     version of a split method that counts its blocks, and a second made from the counts and put in its place,
     which compiles such a method twice, where compiling it once was 6 to 7% of a run), and methods with
     exception ranges, whose blocks are not moved.
   - **Functions that are a loop over a switch of blocks** (what the large program's emulator emits for the
     guest's code, and why that code is slower than the emulator interpreting): an arm that sets the switch's
     value to a constant and goes round could jump to the arm for it, and the arms that follow one another be one
     region. Not tried.
   - **Several processors for the large program** (§4). What it takes:
     - the threads proposal: a shared memory (one that does not move when it grows), the atomic instructions
       decoded, validated, interpreted and compiled (the 16-bit ones by the word they are in: the JVM has no
       compare-and-set of a short in a byte array), `memory.atomic.wait` and `notify`, and its spec tests;
     - plain loads of a shared memory that HotSpot may not move out of a loop (a volatile read of the kernel's
       C is a plain load in wasm, and a loop that waits on one for another processor's write would not end if
       it were moved): to be looked at first, as it is a second way of compiling every load, with a cost;
     - instances of one module on several threads at once: the JIT's counters, its queue and the classes
       instances share have had one thread running at a time so far;
     - the host: the patch applied, a later processor's instance and its imports, the timer, the words the
       processors wait on.

     It would use the processors a run leaves idle, for work the guest does in several tasks at once (unkernel's
     README gives about 3 times on four under Node); one task is no faster, and with the emulator's JIT
     on HotSpot's compilers have those processors already.
   - **Android.** Measured on ART (§4) on x86-64 only: not on an ARM64 device, nor on 32-bit Android, whose accesses
     are put together from bytes. With an emulator's JIT in the guest, the time goes to dx: a direct dex backend
     (docs/DEX_BACKEND.md) is what would change that.
2. **The JS `WebAssembly` API** in NeonJS, tested by WPT `wasm/jsapi`.
3. **3.0's features as code needs them:** exception handling (C++); tail calls are in (§2). The spec tests then move
   to `wg-3.0`. Relaxed SIMD, if code compiled for it turns up.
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
