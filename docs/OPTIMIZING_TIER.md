# Optimizing tier (T2): design and plan

Status (2026-12-25): on by default (`NeonEngine.Builder.optimizingTier`, `RuntimeConfig.tier2`, `-Dneonjs.jit.tier2=false`
to turn it off), in adaptive and in compiled mode. Test262 passes in every mode with `-Dneonjs.jit.t2Stress`, with and
without `-Dneonjs.jit.deoptStress`. The sections up to "Direct calls" are the plan as it was written in October, when the
tier was off by default.

What it costs, measured when it was turned on (Ryzen 3 PRO 4350G; HotSpot, JDK 24, and ART, redroid API 30):

- **Warming up.** The tier's code replaces the baseline's while the platform's JIT has not compiled it yet, so programs of
  much code get less done at first. Runs of five programs after 1 s with the tier and without it, and when it is ahead:

  | program   | HotSpot, 1 s | ahead after | ART, 1 s     | ahead after |
  |-----------|--------------|-------------|--------------|-------------|
  | raytrace  | 175 / 110    | 0.2 s (1)   | 144 / 93     | 0.2 s       |
  | parser    | 390 / 707    | 2.2 s       | 329 / 548    | 2.2 s       |
  | deltablue | 340 / 604    | 1.4 s       | 649 / 495    | 1.0 s       |
  | csv       | 12064 / 8566 | 0.8 s       | 4675 / 2097  | 0.2 s       |
  | template  | 6087 / 6913  | 2.6 s       | 2998 / 2781  | 0.8 s       |

  (1) and level with it around 2 s, while the code of its largest function is compiled.
- **Loading** an 874 KB library: the same within the noise on HotSpot, 0.65 s for 0.61 on ART.
- **Compiling in the background**: 0.7 s of CPU more on HotSpot for a script of 10 lines, 2 s for the library, and 2 to
  3 MB of metaspace.
- **Contexts**: the tier's code belongs to a context, so an engine that runs a script in one new context after another
  compiles it for each: 100 contexts took 1.85 s for 1.62 (medians of four), and twice the CPU time (9.9 s for 4.9).

This document is the plan for a second compiler tier that speculates on profiled types, inlines deeply, removes
allocations and hoists loads, and deoptimizes to the interpreter when a speculation fails. It complements
`docs/ARCHITECTURE.md`, whose JIT section describes the tier that exists today (T1) and the contracts every tier
follows.

## Why

The present compiler (T1, `JvmCompiler`) translates bytecode one instruction at a time and never speculates: a value
is unboxed only when the instructions that produce it make it a number, and a guarded call is inlined one level deep
with the ordinary call compiled next to it. HotSpot's C2 then optimizes the generated class, and on HotSpot that
already removes most boxes. ART does far less, and what is left on both VMs is what neither can see through: the
`JitRt` helpers, the property map behind a shape check, an allocation that escapes into a helper.

Measured upper bounds (hand-rewritten JS, adaptive mode; `art-perf-notes`, 2026-10-23):

| case                                   | HotSpot        | ART (API 34 emulator) | what removes the cost              |
|----------------------------------------|----------------|-----------------------|------------------------------------|
| non-escaping `{x, y}` literal in a loop | 64 -> 5 ms     | 420-560 -> 5-9 ms     | escape analysis, scalar replacement |
| 4 property loads in a loop              | 38 -> 4.7 ms   | 227 -> 3 ms           | shape guards hoisted, values unboxed |
| nested calls                            | 175 -> 28 ms   | 770-880 -> 96-104 ms  | inlining more than one level        |
| method using `this`                     | 72 -> 58 ms    | 365-422 -> 274-312 ms | inlining through property loads     |
| nbody                                   | -              | 910 -> 690 ms (`+()`) | speculation on number loads         |

A JS call costs about 70 ns on ART and an object literal about 100 ns; a box 6-8 ns. These are the costs a
speculating tier removes and T1, by its rules, cannot.

## Tiers

| tier | what                                  | speculates | code shared between blocks   | when                          |
|------|---------------------------------------|------------|------------------------------|-------------------------------|
| T0   | interpreter (`vm/Interpreter.kt`)      | no         | -                            | always available; records feedback |
| T1   | `JvmCompiler`, one pass, `TypeAnalysis` | no         | yes (`JitInput.identity`)     | as today (`jitThreshold`, OSR) |
| T2   | IR compiler (new, `jit/opt/`)          | yes        | no (one instance per block)  | hot T1 code, with `tier2` on  |

T1 stays the safety net: it compiles everything T0 runs (but generators and async functions, whose baselines the tier's
pipeline makes: docs/IR_NEUTRALITY.md, §9), it is what a block
returns to when its T2 code is invalidated, and its rules (ARCHITECTURE, "Unboxed numbers", "Inlined calls") do not
change. T2 is an addition, not a replacement, and not an alternative compiler the user picks instead of T1.

User switch: `RuntimeConfig.tier2` (internal, `-Dneonjs.jit.tier2=true` for tests) until P5; then a builder option
(`NeonEngine.Builder.optimizingTier(Boolean)`, possibly also `optimizationLevel(10)`), off by default until the P5 exit
criteria hold. The three execution modes keep their meaning; T2 only ever replaces T1 code of hot blocks:

- interpreter: no compiled code, no T2.
- compiled: T1 before the first call, as now; with `tier2`, hot T1 code goes to T2 (feedback is thinner here: see
  "Feedback").
- adaptive: T0 -> T1 as now; with `tier2`, hot T1 code goes to T2.

## Code versions (P0)

Today a block's compiled code, once installed in `CodeBlock.compiled`, is never replaced, and frames rely on that:
`Frame` does not keep its code, `Interpreter.execute(f)` reads `f.code.compiled` again, and T1 classes read the
callees they inline from `CodeBlock.inlineTargets`. With T2 a block has up to two versions:

- `CodeBlock.baseline`: the T1 code. Installed once and never replaced, together with `inlineTargets`, which belongs
  to it. `JvmCompiler.compileAll`'s "already installed" short-circuit reads this field: compiling a block for T1 a
  second time must not hand back its T2 code.
- `CodeBlock.compiled`: the entry code, the version new activations run: the baseline, or T2 code. T2 code is
  installed over the baseline and replaced by the baseline again when it is invalidated.

The contract that replaces "never replaced": every version ever installed in `compiled` supports both entries of
`CompiledCode.run` (a frame made for compiled code, from the start; an interpreted frame at a loop header, or
`JitRt.NO_OSR`), and an activation keeps running the version it started with (the JVM keeps its class alive). So a
frame need not pin its code, and every reader of `compiled` stays correct when it changes between two reads:

- `Frame`'s constructor (whether to allocate slots) and `Interpreter.invokeClosure` / `constructClosure` (the code
  passed to `runFrame`): either version runs a frame made for compiled code.
- `Interpreter.execute(f)` (single argument): re-reads `compiled` for a compiled frame: either version.
- `Jit.osr`: either version answers an OSR request (or `NO_OSR`).
- `Jit.prepare` / `Jit.loop` / `JitQueue`: test `compiled != null` (some version installed), unchanged.
- `JvmCompiler.compileAll`: reads `baseline` (see above).

T2 code is never shared through `CodeCache`: it embeds per-block feedback (shapes, call targets, constants), so each
T2 instance belongs to one block. Its class could be shared by identity like T1's, its data never; P1 starts with one
class per block (hot blocks are few) and revisits it if the definer's per-batch cost shows (dex on Android).

## Feedback

Exists already, shared by T0 and T1 (both fill the same objects):

- property shapes: `PropSite.entry` (up to 4 `PropIC` entries: receiver shape, prototype chain shapes, slot, kind);
- globals: `GlobalSite.cache` (lexical binding index or global object shape and slot);
- call targets: `CodeBlock.callFeedback` (majority callee per CALL, interpreter only) and the compiler's static
  targets (`CodeBlock.callHintPcs`);
- object literal layouts: `ObjectLiteralSite.layout`.

New in P0, `CodeBlock.profile` (a `Profile`, allocated on first use, written only by the interpreter, only with
`tier2` on in adaptive mode): the kinds of values seen

- as results of `GET_PROP`, `GET_ELEM`, `CALL` and `LOAD_ENV` (the values T2 speculates on most: loads and returns);
- in each parameter at entry.

A kind is a bit set (int32-valued number, other number, string, boolean, undefined/null, object, other) OR-ed in
place: one byte per instruction, no allocation per record. Arithmetic is not profiled: T2 speculates on the operands'
kinds (which come from the loads above, constants and other arithmetic) and learns from deoptimizations where that
was wrong (below), as V8 does for overflow.

T1 code records nothing. In adaptive mode a block runs at least `jitThreshold` (1000) interpreted calls, about 64K
loop iterations or a million ints of code in loops, before T1 compiles it, which is enough feedback for its hot paths. In compiled mode there is none
but the static targets and the existing caches; T2 then speculates only where those say something, and the deopt
counters correct it. If that proves too thin, T1 gets a profiling variant (P5), compiled only with `tier2` on.

Deopt feedback: every exit of T2 code has a counter and a reason (which speculation failed). When a block's T2 code
deoptimizes too often it is invalidated, and the next T2 compile of the block does not make the speculations that
failed (the site is marked in the profile). After a few such recompiles the block stays at T1.

## Deoptimization (P0 runtime, P3 for T2)

Only eager deoptimization: generated code tests its assumptions where it relies on them, and a failing test jumps to
an exit. There is no lazy deoptimization (no code patching, no invalidating code that is on the stack because some
other code changed an assumption): assumptions that other code can break (a prototype's shape, a global's value, a
closure's code) are tested at their use, like every other guard. Invalidating T2 code only changes which version new
activations start with.

An exit leaves compiled code for the interpreter in the middle of a function:

1. The exit materializes the interpreter state of every frame live at that point: for the outermost frame (the one
   compiled code runs), its registers and operand stack; for each inlined call around the point, the callee closure,
   its `this`, its arguments, its environment, and its registers and stack. Values held unboxed are boxed; values
   that only exist as fields of a scalar-replaced object (P4) are allocated as the object.
2. `Deopt.resume(f, pc, values, inner)` converts `f`, the frame of the compiled activation, into an interpreted frame
   in place (`Frame.slots` becomes a `var`): it keeps its identity, which `JSErrorObject.capturedAt`, `Frame.parent`
   chains and `Agent.topFrame` hold. An inlined call recorded in the frame (`Frame.inlined`) ends, since the inlined
   callee is about to get a frame of its own.
3. The innermost frame runs first: each inlined callee becomes an interpreted frame (`Interpreter.execute`, so it has
   its depth, realm and `topFrame` bookkeeping and shows in stack traces with its caller's `pc` at the call), resumes at
   its exit pc, and its result is pushed onto its caller's stack, which then resumes after the `CALL`. An exception
   leaving a callee is thrown in the caller at the `CALL`'s pc, through the caller's own handlers (a pending throw in
   `FrameExt`, which generalizes the one `await` uses).
4. The outermost frame then continues in the interpreter. When its compiled code was entered from the start, the exit
   calls `Interpreter.run(f)` and returns its result (one nested interpreter activation per deoptimized compiled
   activation). When it was entered by OSR (the frame had slots), the exit returns `JitRt.DEOPTED` instead and the
   interpreter activation that called `Jit.osr` continues with the frame's new `pc` and `sp`: otherwise a loop that
   enters compiled code and deoptimizes on every iteration would nest an interpreter per iteration.

The call that performs the exit lies outside every exception range of the method (exits are emitted after the body,
like the boxing trampolines): the interpreter has already run the frame's handlers on whatever the rest of the
function throws, so the compiled method's handlers must not see it again.

Where an exit may be placed: before an instruction that has done nothing yet (the interpreter executes it again), or
after one that completed (the interpreter continues with its result). Never after part of an instruction's effect.

T1's state at any instruction boundary is known from its type analysis, which is why T1 can exit too (the deopt
stress mode, P0): a register held as a JVM `double` or `int` local whose kind at the exit is a number is boxed from
the local; one whose kind is not a number there holds a value no load ever reads (every load of a register kept
unboxed sees a number on every path, and registers are invisible outside their function), so `undefined` is as good
as any; Object registers and stack values are copied, unboxed stack values boxed.

Tests (P0): `-Dneonjs.jit.deoptStress=N` gives T1 code exits that are taken every Nth time they are reached:
at loop headers, at the start of an inlined body (the callee's frame at pc 0 and the caller's waiting for the call,
with the values below the call on its stack), at loop headers inside an inlined body, and right after an inlined
call returns (the caller's stack below plus the result). Test262 passes with it in compiled and adaptive mode,
together with `-Dneonjs.jit.osrStress`. This exercises the runtime half of deoptimization on every program Test262
has before T2 exists.

## IR (P1)

A control flow graph of basic blocks in SSA form, not a sea of nodes: easier to dump, check and debug, and enough for
the optimizations below (V8's Maglev and Turboshaft, JavaScriptCore's DFG and B3 are CFG-based).

- `Graph`: blocks in reverse post order, the entry block, loop headers with their back edges and depth.
- `Block`: phis, a list of instructions, a terminator (`Goto`, `Branch`, `Return`, `Throw`, `Deopt`), predecessors and
  successors, its dominator.
- `Value` (instruction): an operation, inputs, a type (a set of JS kinds, as profiled), a representation (Object,
  double, int32, boolean as int), effects (reads/writes of abstract heaps: object fields by shape and slot, array
  elements, globals, environments, "anything" for a generic helper), and for those that can exit a `FrameState`.
- `FrameState` (P3, with the first exits): code block, pc, register values, stack values, and the caller's state for
  an inlined call (which also records the callee closure, `this`, arguments, environment as values). Shared between
  exits with the same state. The builder has the register and stack values at every instruction already.

The builder walks the bytecode as `TypeAnalysis` does, keeping an abstract stack and registers of SSA values; it
creates phis at merges and FrameStates at every instruction that may exit. In its first phase T2 compiled functions
without exception handlers, scope instructions (`PUSH_SCOPE` and friends), `eval`, `with` or `arguments`, and anything
else stayed T1; each later phase widened the set.

Operations (initial set): constants and parameters; the generic form of every supported instruction (a `JitRt` call,
effects "anything", exactly T1's code); typed forms (`Int32Add` with an overflow exit, `Float64Mul`, int and double
comparisons, `ToInt32`); guards (`CheckNumber`, `CheckInt32`, `CheckShape(obj, shape)`, `CheckClosureCode`,
`CheckBounds`, `CheckNotHole`), each exiting with its FrameState; loads and stores (`LoadSlot(obj, slot)`,
`StoreSlot`, `LoadElement`, `ArrayLength`, `LoadGlobalCell`); `NewObjectLiteral(site, values)`; calls (`CallGeneric`,
`CallKnown(code block)`); `Box`/`Unbox` conversions.

## Optimizations (P2-P4)

In order, each a separate pass with its own tests:

1. Inlining (in the builder, P2): call targets from `callFeedback` and the static targets, and methods from the
   shapes of the loads that produce them (`o.m()` where `o`'s shape and the holder's slot are known). Up to a depth
   and a bytecode budget per compile, recursion cut off. Inlined frames get FrameStates chained to the caller's.
2. Speculation (P3): generic operations become typed ones behind guards, from the profiles: a load that only ever
   produced int32s gets `CheckInt32`, a property load with a monomorphic `PropSite` becomes `CheckShape` + `LoadSlot`,
   a global that holds the same function object becomes a `CheckGlobalCell` + constant. Arithmetic on int32 operands
   is `Int32Add` and friends with an overflow (and -0) exit; a site that exited for overflow is compiled with doubles
   the next time.
3. Intrinsics (P3): `Math.*`, `String.prototype.charCodeAt`, array `length`/`push`, `Number.isInteger` and the like,
   behind a check that the function is the realm's original.
4. Canonicalization and constant folding; GVN over dominators, with effects deciding what a load may be merged with
   (P4); redundant guard elimination (a guard dominated by an identical one goes); LICM: guards and loads whose inputs
   are loop-invariant and whose heap is not written in the loop move to the preheader (P4).
5. Escape analysis and scalar replacement (P4): an allocation (object literal, `new` of an inlined constructor) whose
   only uses are loads and stores of known slots and FrameStates becomes its field values; FrameStates keep a virtual
   object, which an exit allocates. Partial escape analysis (materialize on the escaping branch only) after that.
6. Representation selection and dead code elimination.

No check is removed by range analysis before P5, and maybe never: overflow and bounds checks stay where the input is
not a constant or a typed result. These are the checks whose wrongful removal causes most JIT bugs elsewhere.

## Code generation (P1)

JVM bytecode again, one class per T2 compile, defined by the same `CodeDefiner` and implementing `CompiledCode`.

- Each SSA value that is used beyond its definition gets a JVM local of its representation; blocks become labels;
  the JVM operand stack is empty at every block boundary, so HotSpot can OSR-compile every loop (T1's inlined loops
  below a non-empty stack cannot be, see `art-perf-notes`).
- A phi shares its local with its inputs where the ranges they are held in do not meet, so that the edge copies
  nothing (`Coalesce`, for a language whose instructions read their inputs before they store their result,
  `IrCodegen.storesLast`: wasm). In the functions an emulator emits for its guest's code, loops that go round from
  many places with a register file of values, the copies were 308,000 of the instructions and are 24,000, and the
  code is a quarter smaller (5.0 to 3.8 MB in classes of 40 to 280 KB). On ART wasm's small functions are left out:
  their loops were a fifth slower with shared locals (Mandelbrot 0.21 ms for 0.17, an interpreter's loop 5.5 for 4.5).
- A check whose result is its input (`CHECK_CLASS`, `APPENDABLE`, `ELEM_OBJ`) has the input's local (`IrCodegen.itself`). With
  one of its own, each check moved out of a loop took a register all through it: 1,000 rounds of a loop that writes 100
  bytes of a `Uint8Array` 260 -> 170 us on ART.
- Exits are emitted after the body, outside every exception range. To keep the main method small, the code that
  boxes a FrameState's values and calls `Deopt.resume` lives in a static method of the class per exit (or per shared
  FrameState), called with the raw values: the main method only passes them. HotSpot does not compile methods over
  8000 bytes of bytecode (`MethodSizeTest`'s limit): every T2 compile has a size budget, and inlining stops before it.
- T2 data (shapes, code blocks, sites, the realm's intrinsic functions) is in an array the instance holds, read
  through a field: never class constants, so the class stays independent of the objects. Function objects are not
  held where the code block suffices (they hold their realm).
- Realms: a block can run in several realms (scripts compiled once, `createRealm`). Shapes are per prototype object,
  hence per realm, so T2 code speculating on one realm's shapes fails its guards in another, deoptimizes, and is
  eventually invalidated. Acceptable while multi-realm hot code is rare; per-realm versions would need more than one
  entry slot and are not planned.

## Safety rules for T2

These replace, for T2 only, T1's "no speculation" rule:

1. Every assumption is a guard dominating every use that relies on it, exiting with a complete FrameState. Nothing is
   assumed from a profile without a guard.
2. A guard is removed only when an identical guard dominates it, or the value is a constant or the result of a typed
   operation that guarantees it. Never because of a range, before P5.
3. An exit captures everything the interpreter reads; values the code does not hold (virtual objects) are
   materialized. An exit is placed before an instruction has any effect or after it completed.
4. Interrupt checks at loop back edges, the call depth limit, `pc` positions for stack traces (one per inlined level)
   and realm checks stay as observable as in T1.
5. Every guard can be forced to fail (`deoptStress`), and Test262 passes that way.
6. An instruction with an exit stays though nothing uses its result (`OpInfo.REMOVABLE`): of another value the interpreter
   would call a getter there, or throw. Only a check of what a value is (`OpInfo.SPECULATES`: `CHECK_NUMBER`,
   `CHECK_STRING`...) goes with the last use of it, unless something took it for granted without being a use
   (`Inst.relied`): a branch decided by it, or an operation left out because it is pure for such operands.

7. An activation that enters at a loop (on-stack replacement) ran none of the checks before it. Whatever the code took for
   granted of a register there is asked at the entry: its kind, what `KnownValues` found it to be (not null, a string, true),
   that it is the constant the code has in its place, that two registers with one value hold the same one; for every
   register the bytecode still reads there, used by the code or not, since an exit gives it back (`IrCodegen.registers`,
   `KindSystem.osrCode`). An entry that is not so stays in the interpreter.
8. A fact names all it depends on. The value read from a slot is that of a property (`KnownShapes.Key`), not of the slot's
   number: a site that saw other objects has another property there, and leaves by its own check.
9. The compiler runs beside the script. It reads what the script's thread publishes and changes none of it: it looks up
   the shapes objects took (`Shape.appended`), and takes what it cannot see yet for unknown.

Forcing exits does not test the last four, nor a guard that is missing: the interpreter gives the same results from
wherever an exit is taken. It takes functions that meet one sort of value until they are compiled, and others then; loops
entered in the middle; and functions compiled in their first loop, before what follows it ever ran.

## Phases

Sizes are rough; each phase ends with its exit criteria met and a push.

- **P0: foundations** (~1.5K lines). This document; ARCHITECTURE rescoped; code versions (`baseline` / `compiled`);
  `Profile` and interpreter recording behind `tier2`; the deopt runtime (`Deopt.resume`, in-place frame conversion,
  inlined frames, pending throws, the OSR sentinel); T1 deopt stress exits.
  Exit: Test262 0 failures in the three modes, and with `deoptStress` (compiled, adaptive, and adaptive with
  `osrStress`); fuzzer clean; no change with `tier2` off (`MethodSizeTest`, NeonBench within noise).
- **P1: IR at parity** (~2K, done). `jit/opt/`: IR, builder, kinds, verifier (terminators, predecessors, SSA
  dominance), printer, codegen with T1's unboxing rules and helper calls (`JvmEmitter`, shared with T1), on-stack
  replacement entries, `-Dneonjs.jit.t2Stress` (every block compiled by T2 right after its baseline, when it can be).
  Result: Test262 0 failures with `t2Stress` in compiled, adaptive and adaptive + `osrStress` mode (691K blocks
  compiled by T2 in compiled mode; blocks with exception handlers, `for-in`, class definitions stay T1); the IR of
  127K Test262 functions verified. On HotSpot, T2 code matches T1 but where T1 inlines calls (fib, closures: 25-40%
  slower until P2), and runs NeonBench's int case 30x faster, since HotSpot can OSR-compile its loops (T1 keeps
  values on the JVM stack below inlined loops). The T2 compile queue moves to P5.
- **P2: exits and inlining** (~1.5K, done). Exits came forward from P3: a guard that falls back to the generic call
  would merge the inlined result with the call's, boxing it again, so a failed guard exits instead.
  - FrameStates on the instructions that can exit; each exit is a private method of the class that boxes the state
    and calls Deopt.resume (the `run` method only passes the values). The class extends T2Code: the objects the code
    needs (`data`), and a deoptimization count; past 16 (`-Dneonjs.jit.t2DeoptLimit`), or 4 of one speculation
    (`t2SpecLimit`), the block's baseline runs again while the block is compiled again without the speculations that
    failed, three times at most, then not at all (`CodeBlock.t2Off`). `deoptStress` gives T2 code exits at the start
    and loop headers of each body, as it does T1's.
  - Inlining in the builder: calls named by feedback or static targets that `Inlining.eligible` accepts (400 bytecode
    ints at most, 2000 per function, three levels deep, or six for callees of 60 ints at most, recursion once as in T1), behind a guard (a closure of that
    code block in the frame's realm) that exits before the CALL. The callee's registers are graph values, so arguments
    and results stay unboxed; exits inside a body carry the caller's state at the call and the callee's closure,
    `this`, arguments and environment (InlineSite), and Deopt.resume rebuilds a frame per level.
  - Frames: where the code runs is one number, `Frame.inlined`: 0, or which of the root block's inlined places
    (`CodeBlock.place`: a table of the callee, the position of its call and the place around it) and how deep it is. A
    body is entered by storing its closure in the field of its depth (`Frame.inlineFn1` to `inlineFn6`) and the number,
    and left by storing the number of the place around it. Stack traces show each level (`Frame.activations`), and a
    call made from there adds the levels to the depth it counts itself: entering and leaving count nothing. (Every
    nested call was pushed on a list in FrameExt and counted in `Agent.depth` before: a call four levels deep took
    95-105 ns on ART and takes 56-71, 41 and 28 on HotSpot.)
  - Result: Test262 0 failures with `t2Stress` and `t2Stress` + `deoptStress` in compiled, adaptive and
    adaptive + `osrStress` mode (120K calls inlined in compiled mode; up to 520M exits, 218K inside inlined calls);
    fuzzer clean. On HotSpot: the nested-calls bound 200 ms -> 79 ms (flattened: 22-26 ms), a method using `this`
    60 -> 53 ms, NeonBench's call and closure cases as T1, fib 10-15% slower than T1. Constructor calls (`new`) are
    not inlined yet.
- **P3: speculation** (~3K). Profile-driven guards, typed arithmetic with overflow exits, shape-guarded loads and
  stores, global cells, intrinsics, deopt counters and invalidation. Exit: property-load and nbody bounds within 1.5x;
  no deopt loops in jsbench and NeonBench (counters). Done so far:
  - numbers: a GET_PROP, GET_ELEM, CALL or LOAD_ENV result, or a parameter, whose profile only saw numbers (int32s)
    is checked once (CHECK_NUMBER / CHECK_INT32, exiting after the instruction) and used unboxed; on-stack
    replacement checks such registers and declines the entry otherwise;
  - shapes: monomorphic PropSites become shape checks (the receiver's, the prototypes' for an inherited property)
    and slot reads and writes (LOAD_SLOT / STORE_SLOT, exiting before the instruction);
  - coverage: exception handlers (catch entry blocks, register homes, an exception table entry per covered block),
    for-of, for-in, destructuring and the finally dispatch; the blocks T2 leaves in compiled mode went from 166K to
    15K (class definitions);
  - tier-up: with `optimizingTier`, a block is compiled again by T2 on a thread of its own once its baseline is
    installed. T1 code compiled with the tier on looks at its block's code at each loop back edge when the interrupt
    budget runs out: once T2 code with an entry at that header is installed, the loop leaves through an exit with the
    registers boxed and enters the T2 code at once (`Deopt.tierUp`), so a long first call or a script's top-level
    loop gets it too. T1 classes are unchanged with the tier off.
  - deopt feedback: an exit where a speculation failed notes its pc on the code block it was made in
    (`CodeBlock.t2Failed`); after 16 exits the code gives way to the baseline and the block is compiled again without
    those speculations (3 times at most, then it stays at the baseline), but for those whose caches moved on ("What the
    code was made on, moved on"). A callback site that gets another function loses its inlined call, not the tier.
  - representation: a value the profile saw as int32s only stays an int where something uses it as one (bitwise,
    element keys, int comparisons, int phis); elsewhere it is checked as a double once, instead of being widened at
    every use (on ART: hoisted loads 14 -> 2.8 ms).
  - API 34 emulator, adaptive mode with the tier against without, 3 interleaved runs: the user's StarLight benchmark
    (5 loops of a 1e7-call loop and fib(30)) 343-401 -> 265-276 ms per loop, first loop included; 4 property loads in
    a loop 200-235 -> 20-29 ms; a method using `this` 239-274 -> 46-48 ms; nested calls 576-699 -> 164-172 ms;
    NeonBench mono +80-90%, call +15-30%, float +17%, int/alloc/closure unchanged; object literals in a loop
    360-420 -> 275-307 ms (the allocation stays: P4); basic.js `classes` 7% slower (class definitions stay T1, `new`
    is not inlined yet).
- **P4: optimization passes** (~3K). GVN, guard elimination, LICM, escape analysis and scalar replacement, partial
  escape analysis. Exit: literal-in-loop bound within 2x; fuzzer clean with every pass on and with each pass off.
  Done so far:
  - scalar replacement of object literals (`ScalarReplacement`): a NEW_OBJECT_LITERAL whose object is only read, by
    GET_PROP or an own LOAD_SLOT of keys it has (in the function or in bodies inlined into it), is not allocated; its
    reads are the values it was made of, and it stays in the IR as a virtual instruction that an exit allocates once
    from those values. A write, any other use, a phi or an on-stack replacement register keeps the allocation. On
    the API 34 emulator a `{x, y}` literal in a loop went 376-474 -> 4.1-4.4 ms, the same as the loop written
    without it (the bound above).
  - global variables (P3's global cells): a LOAD_GLOBAL whose site's cache holds an entry is read inline through
    it (the realm's token, then the binding's value and a TDZ check; or the lexical epoch and the global object's
    shape, then the slot), exiting before the read otherwise; writes too ("Global variables" below).
  - quiet inlined calls (`QuietInlines`): a body (with the calls inlined in it) that neither throws, calls nor catches
    is entered and left without the frame's record of inlined calls (InlineEnter/InlineExit generate nothing): no
    stack trace, depth limit or handler can look for it. Its exits still give it a frame. Back edges keep their own interrupt checks, which throw only what ends the evaluation.
  - tests made in place: a branch on a value of any kind compares it with `true` and `false`, then an object is true
    (but for `document.all`'s like); only strings, numbers and BigInts call `JitRt.truthy`. `??`, `?.` and default
    values compare with undefined and null. A slot read as an int32 right away gives its number, out of the slot's
    cell or box, without a box of its own, as one read as a double does. ART builds no call in place in a method past
    about 1,000 of its own instructions, as most of the tier's are, so each of these was a call there: richards takes
    940 us instead of 1,360 on ART.
  - LICM (`Licm`): closure guards, number checks, closure environments, `this` bound without allocating (strict
    code, arrows), and shape-guarded slot and global loads whose inputs come from outside a loop move into a block
    before its header ([Block.loopEntry]), from the blocks every iteration runs. Loads move only out of loops whose
    instructions cannot run code of their own (numbers only in arithmetic, no calls or generic operations), and not
    where the loop stores into the same slot of the same shape (or into any environment, for environment loads). Such
    an exit resumes the interpreter at the header as the loop is entered; on-stack replacement at the header makes
    those values again from the registers it loads. A value used by such a loop that is not checked as a number (no
    profile: compiled mode) keeps its loads in the loop.
  - API 34 emulator, tier on against off, 3 interleaved runs: the user's StarLight benchmark 341-348 -> 145-156 ms per
    loop (its 1e7-call loop of `0.5 * r * r * Math.PI` 164 -> 5-6 ms; fib(30) 170-176 -> 134-146 ms is the rest);
    4 property loads in a loop 217-229 -> 5.5 ms; a method using `this` 257-265 -> 22 ms; nested calls 617-711 ->
    3.5 ms; NeonBench mono +65-85%, float +25-40%, call +15-35%, int/alloc/closure unchanged; basic.js `classes`
    5% slower.
  - int32 arithmetic (P3's typed arithmetic): ADD, SUB, MUL, MOD, INC, DEC and NEG of ints give ints, exiting before
    the instruction where the result is not an int32 or is -0 (noted in `t2Failed`, so the next code keeps doubles
    there); an ADD or SUB whose uses are all bitwise wraps around without an exit, and so does `>>>` there. Exit
    states leave out the registers the bytecode writes before reading (undefined there), so that they keep neither
    values nor phis alive. TDZ-checked environment loads and global loads are profiled and checked as numbers.
    Shape checks take an object without a property map (a new array) by its prototype's empty shape, as the caches do.
  - API 34 emulator, tier on against off: NeonBench int 85K -> 221-235K; basic.js `loop` 21 -> 5 ms; StarLight
    benchmark 345 -> 136-155 ms per loop; in steady state (5 runs after 3) `classes` 103 -> 109 ms and `closures`
    62 -> 78 ms (see next).
  - ART-driven passes (ART neither inlines the runtime's helpers into these classes nor removes much around an exit's
    call in a loop):
    - number checks whose uses all take an Object (a return, a call's operand, a store) go: `() => i` made a new box
      per call (`closures` 62 -> 78 ms with the tier, now 61);
    - parameters, global lexical bindings, and entering and leaving inlined calls are bytecode of their own, not helper
      calls;
    - results nothing uses are not computed (an unused inlined result's arithmetic stayed behind an exit: 2x);
    - int32 arithmetic only where its int is used as one (bitwise, element keys, through phis; remainders always):
      a sum only read as a number stays a double, a counter only compared too;
    - LICM moves arithmetic of numbers without an exit; a counter's `++` under its loop's `i < n` (n an int) has no
      overflow check; number checks of numbers fold (a literal's property read: its loop had two exits left).
  - Speculations that fail:
    - an exit leaves undefined in registers dead there; on-stack replacement (the baseline's, the tier's) takes any
      value for a register dead at the header (the baseline's entry threw a ClassCastException after a revert);
    - where the tier's code declines an on-stack replacement (a sum that overflowed in the interpreter), the baseline
      takes the loop, and that entry is not offered again (the loop ran to its end in the interpreter: 6 -> 600 ms);
    - 4 exits of one speculation make the code give way too (`-Dneonjs.jit.t2SpecLimit`), not only 16 in all;
    - a call inlined where its guard failed before stays inlined for the function the feedback names, other functions
      being called as calls on a branch (`IsClosure`): StarLight's repeatf, which gets two callbacks, kept its loop
      past the limit instead of slowing 5x there.
  - API 34 emulator, tier on against off, 2 interleaved runs: StarLight benchmark 327-331 -> 118-120 ms per loop;
    NeonBench int 86K -> 243K, mono +70-90%, float +15-25%, call +5-30%, alloc and closure +5-10%; IR bound cases all
    at or below T1 (literal in a loop 372 -> 8.5 ms, method using `this` 244 -> 2 ms, nested calls 600 -> 3.8 ms);
    basic.js and the classes/closures/objects cases at or below T1.
  - Next:
    - T2 compiles once, right after T1 is installed: code that had not run then (a function's second loop) got no
      feedback, so no inlining or checks there, and nothing recompiled it. Done since: "Loops not run yet".
    - calls: fib(30) is most of the StarLight benchmark. simpleperf on ART showed allocation and its collection as
      the cost (36% of samples in the GC thread); frames are now reused on ART (ARCHITECTURE "Every call allocates a
      Frame": fib 120 -> 67 ms, the benchmark 130 -> 82 ms per loop). Left per call: the arguments array and the
      result's box (direct calls between T2 codes with unboxed arguments and results). Inlining recursion deeper made
      ART slower (depth 2: 141 -> 175 ms; depth 3: 1.3 s, apparently not JIT-compiled by ART).
    - a call site of a value other than a parameter (a global, a property) that gets a second function after its first
      compilation still gives way after 4 exits and is compiled again with a branch to a plain call (Unswitch copies
      only loops calling a parameter); the code compiled again then runs in ART's interpreter until ART compiles it
      (StarLight's repeatf lost 40 ms so before Unswitch: when its copied loop could not be entered, the same 40 ms
      moved to the first loop), and the call on that branch keeps LICM out of the loop.
    - environment loads with a TDZ check moved out of loops (module `const`).
    - `new` is inlined from the interpreter's feedback only: compiled mode (no feedback; static targets cover calls
      only) constructs as before.
    - fib on ART: the call machinery is 54% of the samples, the body 32%, boxing 13%; taking out of the helper what a
      direct call would skip (argument pools, `this`, flags, realm, try/finally) gained 0-3%, and inlining the
      recursion twice nothing (three times: 2.5x slower). What is left needs calls without a frame per call or boxes
      (unboxed arguments and results between T2 codes), a larger design.
  - Math builtins (P3's intrinsics): abs, sqrt, sin, cos, tan, atan, exp, log, floor, ceil, atan2 and pow carry an
    intrinsic id (`NativeFunction.intrinsic`) the interpreter notes at their call sites (`CallFeedback.intrinsic`); T2
    computes such a call with the Java method the builtin calls, behind a guard on the function's intrinsic id
    (`CheckIntrinsic`, LICM moves it with the loads of `Math.f`) that exits before the call for anything else. On ART:
    NeonBench float 12.5K -> 124K (T1 9.2K), nbody 15% faster. A loop reading a module's `const` (an environment load
    with a TDZ check) no longer keeps its loads in it. round and trunc (`MathExtra`) and min and max of two arguments
    (`Math.min`/`Math.max`, which the builtins call for two) followed: on ART a loop clamping with `Math.min(Math.max(..))`
    went from 95 to 1.6 ms, one of `Math.round` and `Math.trunc` from 90 to 4.4 ms.
  - properties added through a monomorphic transition (`AddSlot`: PropCache's ADD case in place, behind the shapes and
    an extensible check). Small on ART (a loop of `new` of a class 2-3%): most of what is left in NeonBench alloc and
    basic.js classes is the object model, a JSObject, its PropertyMap and its arrays for each object made property by
    property. Maps now share the layouts of the shapes they move to (ARCHITECTURE "Shapes and inline caches"):
    objects made in a loop 2x faster on ART, a loop of `new` of a class 115 -> 97 ms, NeonBench alloc +8-10%. And an
    object is its own map, two allocations instead of three: `binaryTrees` on ART 2149 -> 1604 ms; and holds its first
    four values itself, one allocation (`binaryTrees` on HotSpot 745 -> 463 ms). A run of additions is one instruction
    (`AddSlots`), which writes the values and then the last shape.
  - arrays: with an int key, a JS array's dense elements are read and written in place (the helpers otherwise), and
    `.length` (int32s in the profile) of an array or a string is read in place (`Length`, exiting for other objects:
    a typed array's length is a prototype getter, which may be replaced). On ART: NeonBench mono 39K -> 240K.
  - constructions: the interpreter notes the closure a `NEW` constructs as it does at a `CALL`, and a site whose
    feedback names a constructor that is neither a derived class's nor a class's default one gets its body inlined
    behind the call's guard. `NewThis` makes `this` as `Interpreter.constructClosure` does (from the constructor's
    prototype, a class's fields defined first), a `return` of anything but `this` gives `ConstructResult` (the value
    where it is an object, else `this`), and an exit inside the body resumes it as a construction (Deopt: `new.target`
    is the constructor, the result `this` unless the body returns an object). A site that gets another constructor
    after its first compilation constructs that one on a branch, as calls do.
  - callees of the other strictness are inlined (class constructors and methods are strict, scripts mostly sloppy):
    the helpers of writes that may fail read the strictness of the innermost call the frame records (`JitRt.strict`),
    and a body that runs one is not quiet, so it records its call.
  - a plain object's empty shape is found without a lookup where a prototype's objects are of several classes
    (Object.prototype: each `{}` given its properties one by one looked its root up in a HashMap).
  - On ART: NeonBench alloc 5.2-5.4K -> 6.3-6.6K; a loop of `new` of a two-property class 73-84 -> 54-58 ms (the same
    objects as literals: 34-43 ms). The rest is the object model: each property added through a transition
    (`AddSlot`) writes the map's layout, values and shape again where a literal's map is made once with its layout
    (V8 folds a constructor's adds into the allocation with the function's final map).
  - checks and loads made again (`KnownShapes`, after LICM): along each path, a shape check passed (LoadSlot,
    StoreSlot, AddSlot) makes the object's shape, its extensibility (AddSlot's, or a new object's) and its prototypes'
    shapes known until something may change shapes or run code; an AddSlot of another object of the same shape ends
    that object's facts (it may be the same one, which moved on). A later check of a known fact is not made (`known=`
    in the IR), and an instruction left without a check has no exit. A slot read, written or added is that value until
    a store of that slot, and a number check of a value checked before is that check. On ART: NeonBench mono
    221-236K -> 272-277K; a constructor's second property is added without checks, and a loop reading what an inlined
    `new` made reads the values it was given (`new` in a loop 58-62 -> 52 ms); StarLight unchanged.
  - loops copied on their callback (`Unswitch`, right after the graph is built): a call or `new` of a parameter the
    function never assigns is built as a branch on the closure the feedback names (`IsClosure`) to the body inlined
    or to a call made as a call. Such a parameter is the same all through a loop, so the loop is copied: one version
    takes the inlined body, the other the call, and a block before them tests the closure once. The inlined version is
    then a site of one callee (LICM moves its loads out), and another callback runs the copy without an exit or a
    compilation again. Only an innermost loop without exception entries, of at most 300 instructions, whose exits go
    to one block only it reaches (each value of the loop used after it merges in one phi there); a site not copied so
    becomes a guard as before. On-stack replacement enters at the original header and tests the closure first; the
    copy's header is no entry of its own. A copied function too large for a method is built again without copies.
    StarLight's repeatf (radius, then fib) no longer exits 4 times, gives way and is compiled again in the fourth loop
    (its new code ran in ART's interpreter until ART compiled it: 102-104 ms), and its loop keeps LICM in the fifth
    (63-65 ms, not 71-73): on ART, StarLight 75.4-76.2 -> 66.0-66.8 ms per loop.
  - on-stack replacement in nested loops: LICM moves what an inner loop relies on (guards included) out of the loops
    around it too, so an entry at an inner header makes the entry blocks of those loops again (outermost first) before
    its own, from the registers; a register without a local (dead at the header, a phi removed) is not loaded, and the
    exits of what is made again see it undefined. Inner headers were no entries where an outer entry block had a value
    live inside (the closure test of a copied loop, an environment): such a loop ran in the baseline, which looks for
    the tier's code where its iteration budget runs out, nearly always at an inner back edge.
  - a construction (`new F`) reads F's `prototype` through the slot its code block's closures were last seen to hold
    it at (`CodeBlock.instances`, by shape: they share it), not with a lookup (all tiers); boxes of the integers
    -1024..1023 are shared (`Ops.num`: `-i` allocated one). On ART: NeonBench alloc 6.8-6.9K -> 7.2K, `new` of a class
    without properties 17-20 -> 14 ms.
  - classes defined in the function compiled (MAKE_CLASS, the most frequent reason a block was not compiled: the
    helper's pair of prototype and constructor, then a `Part` of it for each), so the functions around them are
    compiled too: on ART, basic.js `classes` 87-98 -> 70-77 ms. A loop header's registers leave one dead there
    undefined: a value in two registers (a class's binding and MAKE_CLASS's temporary) was loaded at an entry from both,
    and the baseline's hole in the dead one overwrote it.
  - derived classes' constructors (INIT_THIS_REG: `this` once super() returned, the register's and the frame's, as the
    baseline sets them) are compiled as well. What is left not compiled in Test262's compiled mode (about 25 blocks):
    methods too large, and `with` and direct eval scopes (LOAD_NAME_CALL).
  - `s.charCodeAt(i)` of the builtin (an intrinsic, `CharCode`): a JS string's code unit at an int index in place (a rope
    flattens once), NaN past its ends, anything else through the builtin's steps. With string primitives' properties
    cached (all tiers, PropCache.getString), on ART a loop hashing chat messages by char code 47 -> 22 ms.
  - code the JVM compiles: HotSpot does not compile a method past 8,000 bytes, nor ART past 10,000 dex code units, and
    such code runs in their bytecode interpreters. `nbody` of bench/compare.js (8,099 bytes) took 31 s on HotSpot
    against 4.5 s without the tier. On ART it took 155 s against 18 s, from 14,922 code units through unoptimized dx.
    Now:
    - `run` is generated in a tree and its locals numbered by use, so the most used take short instructions. A local
      per value (and per temporary) means hundreds, and those past 255 took `wide` instructions twice the size.
    - On-stack replacement checks a header's registers in one call (`JitRt.osrKinds`) and reads each with one more
      (`slotNum`/`slotInt`/`slotBool`): 9 bytes a register instead of 33.
    - Code still past 8,000 bytes is generated again without loop copies, and past that the code definer decides
      (`CodeDefiner.compilesMethod`): HotSpot compiles larger methods only with `-XX:-DontCompileHugeMethods`; on
      Android the dex the class becomes must stay within ART's 10,000 code units (dx optimizes large methods, so JVM
      code of 12-16 KB often fits). To tell takes the method's translation, so a language whose code is as fast split
      has it split at once (`Dialect.wholeIfCompiled`: wasm). `-Dneonjs.jit.t2MaxCode` sets a fixed limit instead.
    - T1's `run` past 8,000 bytes is split as well (`JvmCompiler.split`, `T2.splitBaseline`), also where it is more than
      the 64 KB a JVM method holds. It ran in the JVM's interpreter before, slower than in this engine's: a function
      with 100 groups of statements in its loop took 150 ns a group and turn, and takes 30 (6-9 from this tier; V8 3.3).
      On ART 330 -> 48 ns, and 360 -> 13 from this tier.
    - Whether a method is split, and whether its regions fit, is found from the code's size alone. The stack map frames
      are computed once, for the class that is kept (`JvmCompiler.classBytes`, `Emitted.split`): ASM computes them in a
      time that grows with the square of a method's size. A script whose top level is 21,000 ints of bytecode took 4.5 s
      for the frames of a method that was then split; all of it now compiles in 1.5 s in place of 6.
    - HotSpot inlines nothing more into a method once its bytes and those of what it has inlined come to 8,000
      (`ClipInlining`, `DesiredMethodLimit`): in a method close to that, every box, cell and property helper is a call.
      `nbody`'s code was 7,903 bytes and took 2.1 s, 1.0 s with that check off. So a method with a loop is split past
      5,500 bytes too, into regions of 4,500 or so (`T2.ROOMY`; T1's past 3,000 into 2,500, its helpers being larger):
      `nbody` 0.9 s, `matmul` on T1 28% less. ART has no such limit (`CodeDefiner.clipsInlining`), nor does a language
      whose code calls little that is small gain by it (`Dialect.callsSmall`: JavaScript).
    - A `run` still past the limit is split (`MethodSplitter`): the block no longer keeps its baseline for its size.
      - What it makes. The method's basic blocks, in their order, are cut into regions, each a private method of
        the class, `int r$k(long[] nums, Object[] refs, int entry)`, under the limit. `run` becomes a loop that
        calls the region the last one named (`region << 16 | entry`), until one returns -1 with the result in
        `refs[0]`.
      - Locals. A region keeps the method's locals as its own JVM locals. Leaving for another region, it writes
        into the two arrays (numbers as their bits, references) the locals its code may have assigned between its
        entry and the block it leaves from, and that a block that block leaves for reads; an entry reads the ones
        the region's code uses from there on before assigning them. A loop that fits a region never touches the
        arrays, and the cuts are placed where the fewest such loops are cut. (The sets are per block: with one set
        for a whole region, a function whose loop is larger than a region, an interpreter's say, wrote some 26
        locals at each of its crossings, and a tenth of its run went there.)
      - What it reads from the bytecode. It needs nothing from the dialect: the basic blocks and the live locals
        (`Flow`), and the type of each live local at each block as the JVM's verifier has it, so that a reference
        read back from `refs` is cast to it (ASM's frames run over the blocks, keeping the live locals of each
        only: a `run` of 100 KB has thousands of locals and a few dozen live at a time).
      - A local of one kind. The code generator gives values that are read in their own block only locals that others
        of the size have had, so one local may hold a double here and a reference there; two arrays cannot hand
        such a local on, and the splitter declines it. So a method to be split has each such local made one a kind
        first (`IrCodegen.separate`). Before that, functions were split worse or stayed whole: the large program of
        docs/NEONWASM.md §4 took a seventh longer with its emulator's JIT off, and gained nothing from counts.
      - Where it cuts. Only where the operand stack is empty, and not between the ends of a jump that carries
        values on it. A handler in another region than the code it covers is entered with the exception in
        `refs[0]`. A block that ends the method and is only jumped to (an exit to the interpreter) is copied into
        the regions that jump to it, so that leaving compiled code costs no round through the arrays. Code without a
        jump is one block however long (a hash function's rounds, unrolled): past 1,500 bytes it is given one, to the
        next instruction, where the stack is empty (`breakBlocks`). Before that, a block of more than a method's
        bytes was not split, and its function never compiled.
      - A loop that fits no region: an interpreter's, with a switch of an arm per instruction. Where a switch and
        its ways do not fit a region, each way starts one, and so do the loop around the switch and what follows
        it (a way is where the switch's jump ends up: an edge's block of a jump alone is passed through). The
        region of the loop's start and the switch then holds no arm, and a turn of the loop moves the locals its
        one arm uses and no others.
      - Regions that call regions. A region other regions jump back to (such a loop's) calls the region it
        leaves for itself, where that is no such region, and looks at what it returns: an entry of its own is
        where it goes on, a region it may call it calls, anything else is `run`'s to follow. The first region,
        where nothing jumps back into it, ends in a call of the region it leaves for and returns what that
        returns. So the method's start, its loop and each turn of it are calls between the methods concerned
        and not rounds through `run`, and the calls are never more than three deep. A switch that leaves for
        several regions so writes its locals before it, once. Every jump back the splitter makes has an empty
        operand stack: HotSpot enters compiled code in a running loop only at such a jump, and the loop of such
        a region may be all that runs.
      - A jump to a block of another region that is a jump alone goes where that block's jump goes. Such blocks
        lie before the arms of a switch (the edge of each way), at the end of the region of the arm before: going
        there was a region called to be told the next. A block all the jumps to it pass by has no code left, and
        a region of such blocks alone is one nothing enters.
      - The blocks every arm ends in. Before the method is split, where the code of one way of such a loop's
        switch jumps to a few small blocks that other ways come to as well (an interpreter's "next instruction":
        move the counter on, test, jump back), those blocks are copied in place of the jump
        (`MethodSplitter.unshare`): the block jumped to and the shared ones it goes on to, up to 64 bytes for a
        jump, the blocks most jumps come to first, a tenth of the method's code at most; a conditional jump is
        turned round and jumps past the copy. Shared, they were a region of their own between each arm and the
        switch, entered and left on every turn. In the large program of docs/NEONWASM.md §4, 204 jumps get a
        copy, 10 KB in all (times there). Where the copies leave a stretch that cannot be cut too large for a
        region, the method is split without them.
      - The blocks that run seldom, by the counts of an earlier run (`SplitProfile`). A large method is mostly
        code that hardly runs, in among the code that does: a region is then cut from both, an entry reads and a
        way out writes the locals of both, and a turn of a loop passes through more regions than its own code
        fills. A run that counts (`SplitProfile.record`, `-Dneonjs.jit.splitRecord=FILE`) has every block of a
        method that is split count the times it runs, and writes the counts when it ends; it is about twice as
        slow. A run that reads them (`SplitProfile.load`, `-Dneonjs.jit.splitProfile=FILE`) moves the blocks
        that ran fewer than a 4,096th as often as the method's most-run block to the end of the method before
        it is split (`MethodSplitter.outline`; `-Dneonjs.jit.splitCold=N` for another part, 0 for none): what
        runs lies together and is cut into regions by itself, and the blocks at the end are regions of their
        own that no region calls.
        - Counted and moved are the blocks of `run` as it was generated, before the copies above: those are
          the same blocks in both runs, whatever each run's split comes to (a counting method is larger, and
          may be split without the copies where the other is split with them). A method is known by a hash of
          that code (`MethodSplitter.keyOf`) and its number of blocks; counts of other code, of another program
          or another version of the tier, match nothing and change nothing.
        - A jump is one back, the turn of a loop, by where its blocks lay before the move as well as by where
          they lie now (a block at the end that goes on in the code before it is not a loop's end). A block
          entered or left with values on the stack stays where it is, and so does every block of a method with
          an exception handler. Where the method with its blocks moved cannot be split, it is split as it was.
        - The counts are of the work the counting run did, kept as each block's share of its method's most-run
          block. A block put apart that then runs often runs as it would have, through `run`: counts are of use
          to runs that do the work of the run that counted. Several files read give each block its largest
          share, so that a block is put apart only if it ran seldom in all of the runs, and then there may be
          too little left apart to gain by.
        - The counts in use are part of what a baseline's class is known by (`GraphIdentity`): code made with
          other counts, or counting, is not taken for it.
        - Not done: counting in the code a method starts with and making its second code from the counts, in
          one run. It takes a second code for every method that is split, which a language whose code does not
          speculate now does without (above: a run of the large program with its emulator's JIT on was 6 to 7%
          faster for it), counters in the first, and a moment to decide the counts are enough.
        The large program of docs/NEONWASM.md §4 is what it was made for (times there).
      - The blocks that run most, as one region (the core), by the same counts. With the blocks that run seldom
        out of the way, what runs is still cut by size, and a turn of a large loop goes through several regions,
        each entry reading and each way out writing the locals it uses. So the blocks that ran most are put
        together, after the method's first block, as one region that is the only one to call the others
        (`MethodSplitter.outline`'s `coreAt`, `MethodSplitter.coreAt`): those with the highest counts, blocks of
        one count together, as many as fit a part of a region's size (`-Dneonjs.jit.splitCore=N`, hundredths of
        the limit, 80; 0 for none), and only where they ran at least half of all the runs of the method's blocks
        (`-Dneonjs.jit.splitCoreShare=N`, hundredths). What moves the core's locals comes on top of those bytes,
        so a core of that many is often a region too large, and is made again of fewer (below): that is meant,
        the core that comes of it being nearer the most that fits than one whose first size is safe (NeonWasm's
        large program, docs/NEONWASM.md §4: 80 against 62, a twentieth to a tenth faster; 100 no better than 62).
        - The core keeps its locals in JVM locals across the calls it makes. Before a call of a region it
          writes the locals it has changed that the region, from the block entered, may name and that are live
          there; when the region returns it reads only those the region may have assigned on that way, and goes
          on at the block the region left for, where that is one of its own (up to 12 such blocks for a call:
          each a way with its own set to read); where it is not, it writes what it holds and returns to `run`.
          What a region may assign, name and leave for is by the blocks reachable within it from the block
          entered, not by the region as a whole: a region's exits from another entry are ways the method does
          not have, and locals read there need not be live.
        - It is a dialect's to say what makes such a region worth having (`IrCodegen.hotCode`, a `HotCode`):
          code that is another form of the blocks' own, to be applied to the blocks that are not put at the
          end. WebAssembly's is its memory accesses written in place (docs/NEONWASM.md §2, "Memory in compiled
          code"): with the helpers left as calls, a core was slower than no core, since HotSpot inlines nothing
          into a method that size. A dialect without one gets no core (JavaScript has none).
        - The sizes are of the code in that other form. Where the core's region comes out past the limit (its
          calls' writes and reads are code too), the part is made smaller, by as much as the region was too
          large, and the split tried again: up to four times with a core, then with the counts and no core, as
          it was before there were cores.
        - `-Dneonjs.jit.splitCoreStress` (testing, with `splitColdStress`) makes a core of blocks picked by a
          hash in every method that is split, whatever the dialect.
      - What it does not split keeps its baseline as before (a JitBailout: `split: ...`): mostly a region that
        cannot be cut under the limit, as where one array literal's elements are computed with the array on the
        stack for more than 8,000 bytes.
      - `-Dneonjs.jit.split=false` turns it off. `-Dneonjs.jit.splitStress=N` (testing) splits every `run` of more
        than N bytes into regions of about N, and ends the process where the JVM rejects a class so made;
        `-Dneonjs.jit.splitDebug` prints each split's sizes (`=regions`: each region's too); `-Dneonjs.jit.t2Stats` counts them.
        `-Dneonjs.jit.splitCalls=false` has every region left through `run`, `-Dneonjs.jit.splitArms=false`
        cuts by size alone, `-Dneonjs.jit.splitUnshare=0` copies no shared block (all for comparison;
        `splitUnshare=N` copies up to N bytes for a jump), and `-Dneonjs.jit.splitLines` gives the code the splitter adds
        line numbers of its own, for a sampling profiler to tell it from the method's (MethodSplitter.LINES).
        `-Dneonjs.jit.splitColdStress=N` (testing) moves blocks of every method that is split to its end, all but
        one in N by their numbers, with no counts.
    - dx optimizes classes with a method that it makes more than 10,000 code units of unoptimized (neonjs-android).

    `nbody`: 7,016 bytes, 1.3 s on HotSpot (31 s before, adaptive mode 4.5 s) and 3.4 s on ART (155 s before,
    adaptive mode 18 s); docs/PERFORMANCE.md.
  - host objects' members (`HostMethod`, `HostCall`, `HostGet`): where a GET_PROP's site saw host objects only and
    its cache holds a member of the class it saw (HostObject.getAt), a method of one overload is read as the bound
    function behind a guard on the receiver's class (another receiver exits before the read), and its call is made
    through the method's generated invoker (interop.HostInvoker) by an `invokevirtual` of the tier's own, which the
    JVM profiles and inlines there, the host method with it; a field or a bean property is read the same way. Both
    fall back, in place and without an exit, to the general call or read where the member has no invoker that has
    run yet or the invoker does not take the arguments. On HotSpot `pt.len()` 26.6 -> 9.0 ns, on ART 72 -> 34 ns.
  - loops around `try`: a handler's entry reads the registers it needs from their homes (LOAD_HOME) with the join of
    the kinds stored there, and Kinds waits for those stores as it waits for a phi's inputs. (Read as "anything" until
    a store's kind was known, a counter the handler changes was an Object at the loop's head, and with it every
    value of the loop: handlers' entries come first in the graph.) A throw the code's own handler covers jumps into
    that handler past its first instruction, the exception in a local and the stack empty: HotSpot's C1 does not
    compile a method whose exception handler normal control flow also reaches, and C2 refuses on-stack replacement
    at a loop entered with a value on the stack, so such a method ran in the JVM's interpreter. HotSpot: a loop
    with a `try` in which nothing is thrown 5.6 -> 0.8 ns an iteration (baseline 1.4), `throw 1` every other
    iteration 292 -> 8.7 ns (baseline 9.0).
  - a constructor's properties at once (`AddSlots`, IrBuilder.fuseAdds): the ADD_SLOTs of an object without
    properties, one after another with no check left in the later ones (KnownShapes), are one instruction that
    installs the last shape's layout with the values where the object has no map yet, as an object literal is made.
    For an object the code just made, instructions between them that only compute stay before the run. HotSpot:
    `new F(a, b, c, d)` 71 -> 26 ns (a literal of the same properties: 14). Classes with fields, derived classes and
    base constructors that derived classes run too (their sites see several shapes) are not covered.
  - more builtins and tests in place: `Math.imul` is an intrinsic whose result is an int (`Math v, v :int`);
    `Array.isArray` and `Object.is` are `Predicate`s, booleans behind the same guard (a class test, with Ops.isArray
    for a proxy; ints or doubles compared as such); and `typeof v === "name"` (either order, `==` too, negated) is
    one `TypeofIs` of the value's class, a constant where the value's kind says it. HotSpot: `Object.is(i, i)`
    20.6 -> 1.1 ns, a loop of `Math.imul` 18.9 -> 1.0.
  - for-of over arrays: the step is in the code (`ITER_STEP`: the dense element of the array the record names, read
    in place; the helper for anything else), the end of the iteration an identity test, and the interpreter
    profiles the values the steps give: where they were all numbers, a number check at the head of the body (its
    exit before the body's first instruction) so the body's arithmetic is not boxed. HotSpot: 5.0 -> 3.1 ns an
    element (20 before the runtime read elements in place, Iteration.stepInLoop).
  - derived classes: a `new` of a class with a constructor is its body in place (Inlining.constructibleDerived:
    it may read the function and new.target, call super() and initialize `this` in its register; `this` is no
    frame's field then), and a super() whose feedback names a base constructor is that constructor's construction
    in place (IrBuilder.superCall: the object made for new.target, `NewThis fn, newTarget`; the parent's body as a
    construction's; a class's default constructor has no body). A parent that is a derived class itself is its body in
    place too, whose own super() goes on (IrBuilder.constructDerived); new.target is a value of the call's record there
    (SITE_SUPER), since an arrow function that calls super() has it from its environment, not from its frame. A class
    without a constructor nor instance elements is constructed as its parent for it as new.target (IrBuilder.newOfDefaultDerived, the parent from
    CodeBlock.superTarget, which the interpreter notes). The result's checks (`DerivedResult`) come after the body
    and are not made where every return gives the object super() made. With CodeBlock.PLAIN_INSTANCES (a class
    without fields, accessors, private methods or decorators: nothing to initialize), the function's prototype read
    as a load, and fuseAdds going on through the blocks of inlined bodies (past the entries and exits of calls that
    leave no record), the parent's properties and the class's are one `AddSlots`. An exit in such a body resumes
    as any inlined construction (Deopt: a derived parent's frame gets the caller's new.target at a SUPER_CALL, a derived
    constructor's result its checks). HotSpot: `new Derived(x)` 145 -> 16 ns (`new Base(x)`: 13), a class without a
    constructor 54 -> 26. Not covered: classes with fields and no constructor, and base constructors several classes
    extend, whose sites see several shapes (PUT_PROP then, not an addition through a transition).
  - `super.name`: GET_SUPER_PROP's site (all tiers read through it) gives the tier the slot the key was read from
    on the home object's prototype (`LoadSlot` of the base behind the shapes' checks), so `super.f()` inlines the
    parent's method; a method that reads `super.name` is compiled inlined too (`ClosureHome`: the home object is
    its closure's). HotSpot: a method returning `super.f() + this.y` 47 -> 2.0 ns a call.
  - number elements and keys: an element read that a number check follows gives the number without its box (the
    check's exit is the read's: a miss makes the whole [[Get]] first), and `a[k] += x` keeps its number key a number
    (TO_KEY_FOR_BASE). HotSpot: `f[i] += x` of a Float64Array 15.8 -> 3.6 ns, a matrix product 2.1 times as fast.
  - parameters with default values, patterns and rest parameters: `LOAD_ARG` of an inlined body is the call's
    argument, and a rest parameter is an array made of those left. HotSpot, ns a call: `({ x, y }) => ...` 39 -> 4.2,
    `(a, b = 2) => ...` 34 -> 7.5, `(...a) => ...` 51 -> 18.
  - elements in place (`ElemObj`, `ElemData`, `ElemLen`, `ElemOff`, `ElemLoad`, `ElemStore`, `ElemKey`, `TypedLength`):
    the interpreter records what each GET_ELEM and PUT_ELEM saw (`ElemForm`: a dense array, or a typed array's type and
    how its buffer is held), and the tier emits the object's check, the array that holds the elements, the length and
    the access apart. The first ones leave the loop where nothing in it runs code (a call may detach the buffer); the
    access is one load or store the JVM still checks the bounds of. Another form, a detached buffer or one turned into
    bytes since exits. ART (redroid, API 30): a matrix product 265 -> 15 ms, a sieve 117 -> 25.
  - number properties in place (PropertyMap.NumberCell): a STORE_SLOT of a number over a number changes the slot's cell
    instead of allocating a box, and a LOAD_SLOT that a number check follows reads it. No other instruction sees a cell
    (it changes with the next write): any other LOAD_SLOT gives the number's box, and leaves it in the slot. ART:
    `o.x = o.x + 0.5` 18.1 -> 8.4 ns, `nbody` 2.6 times as fast; objects read and never written so pay the test of each
    slot read (`binaryTrees` 3-4%).
  - facts in loops (`Facts`): a loop starts with what is known on the way into it and nothing in it may end, so an
    object looked at before a loop has no checks in it. A loop an activation may enter from the interpreter starts with
    what the blocks made again then establish, and those blocks with nothing: they checked too little before, and such
    an activation read slots of a shape its object did not have.
  - a counter whose `++` cannot leave the range stays an int when the kinds are inferred again after the facts (it became
    a double wherever a property was read twice). `matmul` of `compare.js` 834 -> 366 ms on HotSpot.
  - number properties read and written again (`o.x += d`, `this.n++`) through their slot's cell
    (`PropertyMap.NumberCell`; `IrBuilder.cells`): SLOT_CELL gives the cell, made in place of the box where the slot
    holds one, and the reads and writes are a load and a store of a double, with no class to check and no box. The cell
    is found once for the accesses that follow (`KnownShapes`) and before a loop that does not change the object. It
    stays the slot's as long as it is held: a call or anything else that may give the slot another value ends what is
    known of it, a number written to that slot of another object (which may be this one) goes into the cell it finds
    there, and this code's own reads of such slots as values leave the cell (elsewhere they put a box in its place).
    `nbody` of `compare.js` on ART: 3,110 -> 1,495 ms; about 10% on HotSpot, which had moved most of the checks itself.
    `-Dneonjs.jit.cells=false` turns it off.
  - strings of several parts (`"item" + i + ":" + x`, templates) are one instruction of the bytecode, CONCAT n
    (`runtime.Concat`), in every tier: each operand becomes a string or a number where its `+` converts it (TO_PART),
    then the parts are joined at once, a number written into the result without a box or a string of its own. A short
    result is one flat string; a first part of 64 chars or more, or a rope, stays one, so a string that grows is not
    copied each time. The joins are chains of `StringBuilder.append` on strings and ints, which ART (API 30) and HotSpot
    compile to one allocation. Four parts, one an int: 383 -> 91 ns on ART.
  - a method read of a number is cached as one of a string is (`Realm.numberShape`), and `n.toString()` with a radix
    known in the code is computed in place (NUMBER_STRING). `strings` of `compare.js`, with the item above: 3,100 ->
    1,363 ms on ART, 699 -> 408 ms on HotSpot.
  - smaller code, for the 8,000 bytes above: exits to one state share their code, values read only in their own block
    share locals, a block reads an object's array of values past the fourth once.
  - tried and left out: inlining recursion more than once (fib 35 -> 53-65 ns on ART).
  - what the code of small loops lacked against Java written by hand with the same boxes, on ART:
    - comparisons of values of any kind give a `boolean` that the branch takes (`===`, `==`, `<` of Objects went through
      a boxed result and ToBoolean); `=== null` and `=== undefined` compare references. Walking a list 21.5 -> 5 ns.
    - strings: a method read of a string is String.prototype's slot behind a check of the string and of the prototype's
      shape (`CheckString`, `StringSlot`; both leave a loop), `s[i]` and `s.charAt(i)` are a `CharAt`, and
      `s.charCodeAt(i)` is an int where the site gave code units only. Characters only compared with characters
      (`c >= '0' && c <= '9'`, a `switch`, `a.charAt(i) === b.charAt(j)`) are code units and no string is made
      (`IrBuilder.compareCharacters`). Where there is none, `s[i]`'s undefined is NaN and charAt's "" is -1, which compare as
      they do; but two of `s[i]` that may both be undefined are compared as they are. One that something else takes too
      (`value: c`) is read twice, as a string and as a code unit for its comparisons. Any other string is compared with one
      character by its first (`JitRt.geCharacter`). A loop of
      `charCodeAt` 76.5 -> 3 ns a character, of `s[i] === 'e'` 51.5 -> 2.5, of `charAt` 138.5 -> 3.5,
      of `a.charAt(i) === b.charAt(j)` 9 -> 4 (23 -> 5 on ART).
    - arithmetic of which only the low 32 bits are used (`h * 31 + c | 0`) is made on ints that wrap, as long as the
      numbers on the way are exact as doubles (`IrBuilder.lowBits`): a string's hash 75.5 -> 3 ns a character.
    - an exit whose state holds such a character or number makes it (virtual instructions `HeldChar`, `HeldNumber`): the
      interpreter sees no difference (`h * 31 + c` where `c` turns out a string).
    - `push` of one value, `get`, `has`, `set` and `add` of Map and Set behind the guard of `CheckIntrinsic` call a
      helper that does it for the usual receiver (`Builtin`), no argument array made: `push` 112 -> 45 ns, `Map.get`
      118 -> 61.
    - a number read from an array and stored in one keeps its box: swapping elements 12.5 -> 3.5 ns.

    `strings` of `compare.js` is 1.65 times as fast, `binaryTrees` 1.2.
- **P5: tiering and tuning** (~1.5K). T1 -> T2 counters, OSR from T1 into T2 at loop headers, background T2 queue,
  thresholds, profiling T1 if compiled mode needs it, the builder option, Android measurement. Exit: StarLight's
  NeonBench and the user's benchmark gain on ART, first run included; default stays off until a release cycle has
  run with it. (It has been on since 2026-12-25, before such a cycle.)

Total about 15K lines over several months; P0 and P1 are pure infrastructure with no speed-up of their own.

## Direct calls

A call the tier does not inline, to a function whose code is the tier's too, passes the arguments as JVM parameters
(`T2Code.direct0`..`direct4`, `DirectCalls`): the call site asks `JitRt.directTarget` for the callee's code (or one that
makes the generic call) and calls it with its own frame. The code called makes its activation itself. The frame is a
`Frame` as before, so exits, stack traces, the depth limit, interrupts and debugger hooks work on it unchanged; it is
the one the last direct call from the same caller used (`Frame.next`), and only what differs is stored.

- A frame that must not be used again leaves its caller's `next`: one an exit gave slots (`Frame.interpreted`), all of
  them where a debugger hook runs (`Agent.onDebugger`), a suspended frame's.
- A handler around the code restores the depth and the top frame. ART does not optimize loops in a method with a
  handler, so code with loops is a method of its own (`Graph.body`) that the direct one calls.
- Code that reads `arguments` or a rest parameter, constructs, suspends or has more than 4 parameters is called as
  before.
- A tail call is made from the caller's frame once the call's own is left (`Activation.tailCall`). It nests on the JVM's
  stack, so at most 8 do (`Frame.tails`, `JitRt.tailTarget`), and none past a depth of 256: the next one returns
  `Interpreter.TAIL` to the first of them, which goes on in a loop (`JitRt.directTail`). `return this.n.f(x)` in a class:
  198 -> 72 ns on ART.
- Builtins that call back (`map`, `sort`) call directly as well (`Interpreter.callClosure`).
- Numbers are passed and returned unboxed for up to 3 arguments (`T2Code.direct1(…, a: Double, odd)`, `number1`). A
  function's code has one form (`Graph.numbers`, `numResult`; `DirectCalls.numbers`): a parameter is a double where the
  code only checks it as a number, passes it on to a double or returns it; the result is one where every return is. What
  is no number after all travels beside the double (`odd`: an array of such arguments; `VmAgent.notNumber` with NaN: such
  a result), so semantics do not depend on the guess, and the code exits where it checks the value. A call uses the form
  of the function its site was seen to call (`CallFeedback`), and any other function's boxed one stands in. A function no
  site was seen to call (`CodeBlock.calledAtSites`), such as `map`'s callback, keeps the boxed form: the detour cost
  `functional` 10%. `-Dneonjs.jit.numberCalls=false` turns it off.

On ART (redroid, API 30) `fib` went from 35 to 19 ns a call, a call with small ints from 43 to 21, `binaryTrees` of
`compare.js` is 1.16 times as fast, `functional` and `polymorphic` 1.1; on HotSpot `functional` 1.8, `binaryTrees` and
`regex` 1.3. With numbers unboxed `fib` takes 14 ns, `ack` 17 (29 before), a call with a double argument 16 (27).
`-Dneonjs.jit.directCalls=false` turns them off.

## Builtins with callbacks

`forEach`, `map`, `filter`, `some`, `every`, `find`, `findIndex`, `findLast`, `findLastIndex`, `reduce`, `reduceRight`,
`sort` and `toSorted` of arrays called with a function are built at the call as if they were JavaScript
(`jit.opt.HostedSite`): the site has a small code block of its own with the builtin's loop in bytecode, inlined like any
callee, and the callback the site was seen to call is inlined in that. Element, index and result stay unboxed, and what
the callback captures is the caller's.

- `HOSTED_ENTER` (`JitRt.hosted`) guards the entry: the builtin is the one seen, the receiver a plain array with only
  dense elements (`JSArray.protoChainClean`), its species the default; else the call is made as before. After that only
  the callback changes anything. `HOSTED_ELEM` reads an element, or goes on with the next where there is none.
- An exit gives the builtin a frame like any inlined callee's. The interpreter runs the block only to the loop's next
  turn: `HOSTED_REST` there has `ArrayBuiltins` do what is left (`forEachFrom`, `mapFrom`..., `MergeSort`), whatever the
  callback did to the array. The bytecode and the builtin make the same steps in the same order, so a comparator that
  contradicts itself gives the same order in either, and an exit in the middle of a merge changes nothing.
- The block's frames are not shown: stack traces, `Error.stack` and `getCallSites` leave out `CodeBlock.HOSTED`, as they
  have no frame for a builtin.
- Elements are checked to be numbers once per call of the callback, and the check's failure is noted at that call only.
- A callback that is not inlined (too large, or recursive) is called directly with the arguments it takes.
- Only the optimizing tier does this. The interpreter and the baseline call the builtin, and record the callback at the
  site (`CallFeedback.hosted`). `-Dneonjs.jit.hosted=false` turns it off.

Per element on HotSpot, before -> after (node): `map` 21.6 -> 6.4 ns (2.4), `filter` 21.2 -> 6.7 (4.4), `reduce` 23.4 -> 3.0
(0.4), `some` 14.6 -> 1.1 (0.4), `sort` with a comparator 319 -> 129 (122). `functional` of `compare.js` is 2.0 times as
fast.

## Builtins called with the values themselves

A builtin called through its function object costs 70 to 150 ns on ART before it does anything: an array of arguments, a
box for each number, a call through an interface, a box for the result. `DIRECT` calls a static method of
`builtins.Direct` instead, one per builtin and kinds of arguments (`slice` of a string and one or two numbers, `isNaN` of
a number...), about 60 builtins of String, Number, Math, Date, Object, Array and the global object.

- `CHECK_INTRINSIC` guards the function (`NativeFunction.intrinsic`), a check the kind of each value; each leaves before
  the call. Which form a site takes is by its number of arguments and the kinds known.
- A method does what the builtin does for such values and nothing else that can be seen, so it is removed when its result
  is not used (`Math.random` is not). What it does not do for them, an error to throw or a string past what is made at
  once, it answers with null or a negative int: the code leaves before the call, and the interpreter calls the builtin.
- `Math.min` and `max` of up to eight arguments are made of `Math.min` and `max` of two; the elements of a list spread there
  are taken to be numbers.
- Of objects, `CHECK_CLASS` asks for the class the builtin is for: `get`, `has`, `set` and `add` of Map and Set ("Small
  operations"), WeakMap and WeakSet, `get` and `set` of DataView, the getters of Date, and `push` of one element, `pop` and `shift` of arrays that are plain.
- `Object.keys`, `values`, `entries` and `freeze` of any object (what they leave for: a proxy, a host object, a getter),
  `subarray` of a typed array, `test` of a regexp and the Intl module's `localeCompare`, which get the function called for its
  realm (`F` in the place of `this`, `@` after the arguments). `freeze`, `subarray` and `test` count as writes to the heap.
- `push`, `pop`, `shift` and `fill` write an array and nothing else (`OpInfo.WRITES_ARRAY`): lengths and element stores are
  read again after them, while shapes stay known, so that a loop that pushes finds the method once, before it. `push` and
  `pop` are made in place (below).

- `new` of Array (of nothing or of a length; `Array(n)` too), Map, Set (empty) and Date (now, or of a number): the
  interpreter notes the builtin at a `NEW` as at a call, and the method gets the function (`F`), whose realm's prototype
  the object has: a builtin's `prototype` cannot be changed. The first element written to an array made with a length of
  up to 1,024 makes room for all of them.
- Of arrays also `includes`, `indexOf`, `lastIndexOf`, `at`, `slice`, `join` and `Array.from` (dense ones, whose iterator,
  species and prototype are as they were); `Object.create`, `getPrototypeOf` and `hasOwn`, `hasOwnProperty`,
  `propertyIsEnumerable` and the `toString` of Object.prototype; `delete` and `size` of Map and Set (`size` is a getter:
  the property cache notes which builtin's); `concat` of strings.
- `concat` of an array and one more value, `slice` of a typed array, `exec` of a regexp, `match` and `split` of a string,
  `Reflect.get` of a property that is data, and `description` of a symbol (a getter's builtin is noted as `size`'s is; a
  symbol's properties are cached as an object's). Whether Array.prototype, its iterator, `Symbol.species` and
  `Symbol.isConcatSpreadable` are as they were is a few shapes compared (`Realm.iterationSlots`, `concatArrayShape`), what a
  regexp's methods look up one check for all. Copies are made with `System.arraycopy` into a new array: `Arrays.copyOfRange`
  takes half as long again on ART.
- `a.at(k)` of a constant is the element itself, read as `a[k]` or `a[a.length - 1]` is. Where there was none, or a hole, the
  method is called from then on.
- `encodeURIComponent`, `encodeURI`, `decodeURIComponent` and `decodeURI` of a string: a table says which characters stay, and
  the result is made in an array of chars of the length known before.
- `includes(x)` of an array literal, or `indexOf(x)` whose result is only compared with 0 or -1, is a comparison with each
  element (`ONE_OF`, up to 16 elements): the literal is not made.
- `BigInt(x)`, `BigInt.asIntN(n, x)` and `asUintN(n, x)` of BigInts and numbers.
- Objects of `Object.create(null)` share a tree of shapes, so a site that reads their properties sees one shape.

On ART (redroid, API 30, ns a call, before -> after): `slice` 633 -> 100, `indexOf` 504 -> 47, `codePointAt` 505 -> 15,
`startsWith` 164 -> 27, `parseInt` 228 -> 22, `isNaN` 73 -> 3, `Math.max` of three 173 -> 3, `Math.random` 82 -> 16,
`Date.now` 412 -> 33. Part of that is `Agent.threadState`: a builtin asks for its thread's agent, and `ThreadLocal.get`
takes up to 250 ns on ART; the states of the threads running an agent are now also in an array by thread id. Constructors,
HotSpot and ART: `new Array(8)` 15.6 -> 0.7 and 102 -> 38, `new Date(t)` 29 -> 6 and 176 -> 63. Of objects:
`Object.keys` 36 -> 26 and 184 -> 64, `values` 69 -> 25 and 199 -> 73, `entries` 59 -> 40 and 473 -> 218, `freeze` 81 -> 13
and 520 -> 75, `subarray` 106 -> 32 and 495 -> 116, `localeCompare` 40 -> 18 and 180 -> 35, `test` 72 -> 52 and 298 -> 201;
an entry of `for (const [k, v] of map)` 29 -> 9 and 176 -> 53. `includes` 29 -> 19 and 133 -> 37,
of a literal of three 46 -> 7 and 181 -> 18, `slice(1, 3)` 55 -> 35 and 240 -> 146, `at` 21 -> 0.7 and 91 -> 14,
`Array.from(array)` 108 -> 56 and 322 -> 151, `hasOwnProperty` 31 -> 22 and 91 -> 42, `Object.create(null)` 61 -> 4 and
380 -> 54, `getPrototypeOf` 19 -> 2.5 and 57 -> 7, `map.size` 17 -> 0.7 and 58 -> 3, `concat` 33 -> 19 and 160 -> 59.

A list of arguments (`f.apply(t, list)`, `f(...list)`) of a plain or typed array is read at once, which runs no code
(`builtins.ArgumentLists`), and `String.fromCharCode`, `Math.max` and `Math.min` read it where it is, no box made for an
element. This holds in every tier. A character of `String.fromCharCode.apply(null, bytes)` 9.0 -> 0.7 on HotSpot and 58 -> 3 on ART;
`Math.min(...five)` 28-37 -> 11 and 180 -> 63; `encodeURI` 98 -> 31 and 837 -> 114; `a.at(-1)` 15.7 -> 1.0 on ART.

HotSpot and ART: `concat` 185 -> 50 and 437 -> 137, `Array.from(array)` 58 -> 21 and 178 -> 99, `split` into three 100 -> 31
and 482 -> 138, `match` 211 -> 122 and 590 -> 406, `slice` of a typed array 96 -> 55 and 387 -> 238, `Reflect.get` 30 -> 21 and
115 -> 38, `description` 17 -> 10 and 79 -> 33, `exec` 432 -> 338 on ART. `slice()` of five elements, 20 -> 17 and 126 -> 96,
is little more there than its two allocations: an array is 72 bytes, and an allocation takes 10 to 40 ns by its size.

BigInts have an implementation of their own (`runtime.JSBigInt`; ARCHITECTURE.md), in every tier. ns a step, HotSpot and ART,
before -> after: a 64-bit hash with `asUintN` 269 -> 24 and 3335 -> 182, sums and products that fit 64 bits 48 -> 14 and
1643 -> 89, `modpow` of 127-bit numbers 237 -> 226 and 2323 -> 527, a factorial's steps 39 -> 49 and 1029 -> 183, printing
153 -> 167 and 136 -> 128, parsing 366 -> 242 and 1067 -> 618, elements of a `BigInt64Array` 25 -> 12 and 839 -> 112.

A block that only tests a value its predecessors give it is passed by those the outcome is known for
(`GraphBuilder.threadBranches`): by the value (a number is not nullish), or by the same test made before (`a || b`). What
meets after it then keeps its kind: in `objs[i]?.id ?? 1` the number was boxed to be asked whether it is null (8.3 -> 4.2 ns
on HotSpot, 27.5 -> 6.3 on ART).

`o[k]` in `for (k in o)` is given the loop's iterator (`forInValue`): it knows the slot of the key it gave last, which holds
for any object of the shape enumerated. Six keys read that way went from 282 to 196 ns on ART.

## Small operations

What programs do most is a few machine instructions, and there a call too many is most of the cost. ART makes a call of each
method that the compiled one names once that is past about 1,000 instructions, as code of this tier soon is.

- A value compared by `===` with a constant string, as a `switch` does, is compared in place. `String.equals` takes ART 8 ns
  and HotSpot next to nothing, so on ART a constant of up to four characters is compared by its length and characters alone,
  a longer one by its length, first and last character before `equals`; on HotSpot only one of a single character is
  (`TextComparison`; `-Dneonjs.jit.byCharacter=4` gives HotSpot ART's code, for tests). Two strings neither of which is
  a constant are told apart by length and first character first (`JitRt.strictEq`).
- `get`, `has`, `set` and `add` of Map and Set call the method of the table (`OrderedTable`) for the kind of key: an int, a
  number, a string, or a value of any kind. Each finds the entry in its own body, and one that adds the key does so by the
  hash it has. The class and which of the two it is are asked before the call.
- What `map.get(k)` or `a[i]` gave is a number or undefined, and programs ask which (`(m.get(k) || 0) + 1`, `v === undefined ? 1 :
  v + 1`, `if (v != null && v > best)`). Where the profile saw nothing else and the program asked, arithmetic and comparisons
  after that check for a number, with an exit, and are made without a box. One that fails is noted at a place of its own
  (`ElemForm.opened`) and is the generic instruction from then on.
- `a[a.length] = x`, `r[i] = x` in a loop that fills `r`: a site whose stores went right after the last element
  (`ElemForm.OPEN` of a store) is `ELEM_NEXT`, a comparison, a store and the new length as `push` in place is. An element that is
  there already, or one with no room, is `JSArray.putNext`'s; a store elsewhere exits once.
- The checks of the class and of `APPENDABLE` leave a loop as the others do ("On ways a loop does not always take").

### Room for elements

An array grows by moving to one twice as large, and one of 25 numbers was in 8, 16 and 32: half of what filling it cost on
ART, which takes an allocation by its bytes. Each place in the program that makes an array which this tier's code adds to has an
`ArrayRoom`: of every 72 arrays made there eight are watched, from the room for eight elements on, and the others start with the
room that at least seven of those eight went on to need, up to about 1,100. A place whose arrays are small, or of any size, has
them start with room for eight, as any does. Of the arrays that start with more than 128 only 16 go by before it looks again.

ns an operation, HotSpot and ART (redroid, API 30), before -> after, and node 24 on the same machine:

| | HotSpot | ART | node |
|---|---|---|---|
| `t === '+' \|\| t === '-'` | 7.6 -> 4.7 | 25.1 -> 7.8 | 1.3 |
| `switch` of four words | 6.1 -> 6.4 | 22.9 -> 8.5 | 1.5 |
| `a[i] === a[j]` of strings | 5.7 -> 5.9 | 20.3 -> 9.8 | 1.9 |
| `set.has(int)` | 10.1 -> 2.1 | 43.3 -> 7.7 | 4.3 |
| `set.has(string)` | 10.1 -> 5.5 | 39.6 -> 14.2 | 5.2 |
| `set.has(object)` | 11.8 -> 8.0 | 41.7 -> 13.2 | 4.8 |
| `map.get(int)` | 11.2 -> 2.4 | 56.0 -> 10.6 | 3.8 |
| `map.get(string)` | 12.6 -> 8.2 | 34.4 -> 16.2 | 13.1 |
| `map.set(int, int)` of a key there | 9.4 -> 8.7 | 15.6 -> 13.9 | 7.4 |
| `m.set(w, (m.get(w) \|\| 0) + 1)` | 23.4 -> 21.1 | 91.8 -> 46.7 | 14.3 |
| `if (!s.has(x)) s.add(x)` | 11.7 -> 9.1 | 36.5 -> 24.0 | 10.0 |
| `r[i] = x` of a new array, 25 numbers | 6.2 -> 3.7 | 29.6 -> 12.0 | 3.7 |
| `r[r.length] = x`, 1,000 | 5.9 -> 4.8 | 25.3 -> 11.3 | 7.0 |
| `r.push(int)`, 25 | 4.5 -> 2.5 | 20.0 -> 12.5 | 3.9 |
| `r.push(int)`, 1,000 | 6.1 -> 3.1 | 16.0 -> 9.4 | 7.4 |

## Elements by one key

`o[key]` where the key is a symbol, or a string that names no index, and always the same one (`o[Symbol.iterator]`,
`table[RED]`) is a property like any other. The interpreter keeps the key and an inline cache for each `GET_ELEM` and
`PUT_ELEM` that has seen one key only (`KeyedSite`; keys are compared by identity, so an equal string made elsewhere counts
as another), and the tier compiles such an access as the property's, behind `CHECK_IS` of the key, which leaves the loop
where the key does not change in it. Another key later exits once; the access is then made as before.

A template object (`TEMPLATE_OBJECT`) is made the first time and the same from then on, so it is taken once before a loop.

ns, HotSpot and ART: `o[sym]` 12.5 -> 0.7 and 29.6 -> 1.0, a tagged template 10.2 -> 1.0 and 68.9 -> 1.0.

An ordinary object by an int key (`o[i & 255] = i`, a dictionary of numbers) is asked for the entry of the int, for which no
box is made (`Layout.findIndex`), and a number is written into the entry's cell as a store to a field does. A key
the object does not have yet, an accessor, a constant or an exotic object takes the general steps. A store 18.7 -> 7.0 on
HotSpot, 71 -> 27 on ART.

## Arrays of numbers

A `Double` made for each number stored was most of what a loop that writes numbers to an array took. An array of numbers
alone, without a hole, may have its elements unboxed: `JSArray.nums`, a `double[]`, in the place of `elems`.

- Only code of this tier makes an array so: where it stores a number it has no box of (`ELEM_DATA` of `ElemForm.NUMS` calls
  `JSArray.unbox`), pushes one, or fills an array with one. All else sees the elements through `denseAt`, which makes a
  box for the one asked for, or through `dense`, which puts them all back in boxes (`box`).
- An array that is given something else than a number has boxes for good (`BOXED`), and so has one that went back and forth
  four times (`REBOXED`): the moves cost a few times what making the array did, whatever the program does.
- What a program did while it started is not held against an array that lives long: code that has numbers to store and finds
  boxes asks for the elements without (`JSArray.wanted`), at a `push` and before the loops (`Unboxing`), and once it
  asked twice for each element, whether all are numbers is looked at again. The cost is a part of what the stores cost.
  Before a loop it asks only where nothing read of an array before is used after.
- An array without elements has its first one, pushed by this tier's code, without a box if it is a number, a constant too.
- `unbox` leaves holes in the old `Object[]`: code that took it before finds nothing in it and exits. So `unbox` may happen
  at a store that counts as one of an element only. `box` may not: what is taken for a read (`JsOps`: no `WRITES_ARRAY`,
  `RUNS_CODE` or `WRITES_HEAP`) uses `denseAt`, `boxes` and `part`.
- Loads are of three forms: `ARRAY` (boxes; an array of numbers exits once), `NUMS`, and `EITHER`, which looks at each
  access. A site whose array was of the other form is noted (`ElemForm.noted`) and is `EITHER` from then on.
- `push(x)` and `pop()` of an array `APPENDABLE` says yes to (asked before the loop where nothing in it changes that) are a
  comparison, a store and the new lengths, in place; `Direct.arrayPush` grows it ("Room for elements").
- An element read again, or read where it was just stored, is that value (`KnownShapes.Element`) until an element that may
  be the same is written: one of another form or at an index a constant apart is not. An element read by a key that does not
  change in a loop is read before it (`OpInfo.HOIST_ELEMENT`: a row, `a[i]` in a matrix product), where every store in the
  loop leaves it: numbers stored to unboxed arrays do not write a row, which is an object.

ns an element, HotSpot and ART (redroid, API 30), before -> after: a number that is no int stored 2.42 -> 0.66 and
8.91 -> 1.29, an int 2.32 -> 0.64 and 7.36 -> 1.03, `a[i] += x` 3.46 -> 0.59 and 7.58 -> 1.48, two elements swapped
4.88 -> 1.13 and 5.24 -> 2.09, `push` of a number to a new array 9.68 -> 4.88 and 31.3 -> 14.5, `push` and `pop` 8.52 -> 0.39
and 19.5 -> 2.1, `map` to numbers 3.69 -> 2.88 and 9.29 -> 4.52, `new Array(n).fill(0)` 1.15 -> 0.03 and 2.43 -> 2.27, a
matrix product of arrays of arrays 2.85 -> 1.66 and 4.04 -> 3.31. A binary heap that lives as long as the
program, a value put in and the least taken out, 135 -> 47 and 515 -> 125. A for-of of numbers 1.42 -> 0.99 on ART and as before on
HotSpot.

## Reads where there is no element

`a[i] || 0`, `(x = a[i]) !== undefined`, `s[i] >= '0'` at the end of a scanner's text: a read past the end is common in programs
that work as they should. The interpreter notes that a site read where there is no element (`ElemForm.OPEN`: past the end or before
the start; `HOLES`), and `IrBuilder.openElement` makes two ways of the read:

- `ELEM_IN` tells whether the index is one of the elements'. If so the element is loaded as at any other site, a number where only
  numbers were seen. If not the value is undefined, once `ELEM_ABSENT` found that no prototype has it either (`JSArray.absentAt`;
  a typed array needs no such check). A hole is told where the element was loaded (`ELEM_PRESENT`).
- What the program does with undefined is decided on that way (`GraphBuilder.threadBranches`): a test of the value, by itself or in a
  comparison, sends it where the program would, so the other way has an element that is a number, no value that may be undefined.
- A string's character is one `CHAR_AT` with `CHAR_OPEN`, which gives undefined. Compared with characters it is a code unit, the NaN of
  none being neither equal to one nor above or below it.

An exit of either way is noted at a place of its own (`ElemForm.opened`); the site is then the generic read.

## BigInts of 64 bits

Programs that use BigInts for 64-bit arithmetic (hashes, random numbers, ids) say so: `BigInt.asUintN(64, x)`, `x & 0xffff...n`,
a `BigInt64Array`. `BigWords` follows what a BigInt can be from the operations that make it, as bounds (sums, products, masks,
shifts by a constant...; those of a loop's variables grow in steps to those of the 64 bits), and holds one that is always a
signed or an unsigned 64-bit integer as a JVM `long`, of kind S64 or U64. An object is made of it where something takes it as one
(`BIG_BOX`). There is no speculation and no check.

- One that may be larger is computed too, as its low 64 bits, where nothing else of it is used: the product in
  `BigInt.asUintN(64, h * p)`. An exit whose state holds it computes the number itself (`HELD_BIG`, of the operands).
- A loop may be entered from the interpreter with any BigInt in its registers, so of a value in one no more is taken for granted
  than its kind says, which the entry checks (`JsKinds.osrCode`).
- Elements of a `BigInt64Array` or a `BigUint64Array` are read and written as the 64 bits. The buffer such an array makes for
  itself is a `long[]` (`JSArrayBuffer.store`), as a `Float64Array`'s is a `double[]`.
- A BigInt from elsewhere (a parameter, a property) is an object, but what is made of it by a mask is not.

ns a turn, before -> after (node 24): a 64-bit FNV-1a hash (`h = BigInt.asUintN(64, (h ^ BigInt(c)) * p)`) HotSpot 23 -> 1.0,
ART 176 -> 1.0 (4.7); a store to and a load from a `BigInt64Array` and an addition that may pass 64 bits 13 -> 10 and
106 -> 46 (4.7). Sums and products of any size are as they were.

## Private elements

A private field, method or accessor stands in a slot of the object, keyed by its `PrivateName`, as a property does
(`vm.PrivateElements`; it was an identity map per object: 88 ns a read on ART). The shape says where it is, `GET_PRIVATE`
and `PUT_PRIVATE` have an inline cache per site (`PrivateSite`), and this tier compiles them as `LOAD_SLOT` and
`STORE_SLOT` behind `CHECK_IS`, a comparison of the private name with the one the site saw: another evaluation of the
class has another name. A private method is the function of its element (`PRIVATE_METHOD`), whose call is inlined as any
other. Accessors stay calls.

Nothing that lists an object's keys gives them: it takes the strings and symbols. What copies a map as a whole
(`PropertyMap.startAs`) is only used for objects without private elements (`EnumCache.Entry.plain`).

A new instance gets its private methods and the fields whose initializers are constants at once (`InstancePlan`), up to
the first initializer that runs code, from whatever shape its class's instances start.

## Variables of environments, `this` and guards

A captured variable is a value like any other between the places that may change it. Its load (`EnvLoad`) names the
environment by the scopes to go out from the activation's, or from the closure's in an inlined body; an exit takes the place
of the error where it is not initialized.

- Read again (`KnownShapes`): the value read or stored before is taken until a variable of that number is stored in any
  environment (two may be one environment), code runs, or, for the activation's own, a scope is entered or left
  (`CHANGES_ENV`: the only operations that write `Frame.env`). A constant's (`const`, a class's name in its body, a private name, a captured
  `this`: `CodeBlock.constantPcs`, by the kind of binding the analyzer resolved) outlives calls. So does a global `const`
  (`GlobalIC.constant`).
- Moved before a loop (`Licm`): a variable where the loop writes none and runs no code; a constant whatever the loop calls,
  unless a scope is entered or left in it or its number is stored: the constants of a turn of `for (let ...)` stay there.
- `this`, the function and new.target are the activation's for good. The frame's `this` of a derived constructor is not:
  super() sets it.
- Whatever `Licm` may move out of any loop, its inputs being all it depends on (a guard, a closure's environment), is
  made once on a path.

So a shape is checked once for `this.a`, `this.b` and `this.a` again, and for the constants of a module.

### On ways a loop does not always take

What `Licm` moved stood in blocks that run on every turn. Of a call of two classes' methods, both compiled in place, neither
does, so all that both ask of the arguments, the prototypes and the functions they call was asked at every call: a loop over
a scene of two classes took 3 times what it took over one. Checks and loads in such blocks move too (`Inst.early`):

- Only what checks all it takes for granted, and leaves where that is not so, or takes only its inputs for what they are
  (`OpTable.earlyOf`). A closure's environment moves with the check of the closure, a variable read without a check only
  where the loop writes none.
- Not from a way decided by what is the same all through the loop: `if (options) options.rate` may never be taken.
- Not of a value of which the loop asks two things (that it is a number here, an object of some shape there:
  `OpTable.asks`), nor of a constant: a check of one that is still there does not pass (an argument left out, asked by a
  callee that another call of the same function has).
- 96 of a loop at most (`-Dneonjs.jit.t2EarlyChecks=N`; 0: none).

One that fails says nothing of the place it is from, which the program may not have come to. The exit is to the loop's
header, as of any check before a loop; after the 4th the function is compiled again with that one left where it is
(`Failures.setLate`), and neither the place's speculation nor `t2Recompiles` counts it. After 4 such compilations of a
function (`Failures.early`, `-Dneonjs.jit.t2MostEarly=N`) none is moved in it.

us for 3,072 calls (768 for the last) before, after, and with node 24:

| loop                                           | HotSpot    | ART        | node |
|------------------------------------------------|------------|------------|------|
| `scene[k].hit(o, d)`, two classes              | 49.9, 22.0 | 171, 90    | 15.2 |
| the same with `for-of`                         | 50.2, 24.7 | 163, 75    | 20.5 |
| the same, the nearest hit kept                 | 56.3, 25.4 | 180, 94    | 22.0 |
| shading: `add`, `mul`, `normal` of two, `dot`  | 61.3, 13.1 | 142, 39    | 11.9 |

Whole programs take 0.76 to 0.87 of the time where this matters (a ray tracer, a bytecode interpreter, the game of life, a
sieve, deltablue; HotSpot, a JVM each) and 0.44 to 0.79 on ART (without deltablue, the same there); of 33 others none is
measurably slower.

## Captured numbers

A number written to a captured variable again and again (`n += x` in a function that closes over `n`) made a box each time.
`STORE_ENV` of a number now writes the variable's cell (`DeclEnv.putNumber`), a `PropertyMap.NumberCell` as a property's
is: a variable gets one when it held a number before. A load that a number check follows reads the cell; any other gives
the number's box and leaves it in the slot (`DeclEnv.at`), so a value that is only read is boxed once. A cell belongs to
one variable of one environment: a turn's copy of a loop's scope has cells of its own. Everything outside the tier's code
reads through `at`.

ns a turn, before -> after: a `forEach` whose callback adds to a variable around it, in a loop of its own: HotSpot
5.4 -> 3.7, ART 16.9 -> 8.6.

## Global variables

A script's own variables are global: `var` and functions make properties of the global object, `let`, `const` and
classes bindings of the global environment (`GlobalEnv`). Compiled code reads and writes both through what the site's
cache saw (`GlobalCache`), an exit where that is no longer so:

- A lexical variable is a `GlobalBinding` object. `GLOBAL_BINDING` finds it (its environment's token, then its index: a
  binding is never replaced, so this leaves every loop), `LOAD_GLOBAL_LEX` and `STORE_GLOBAL_LEX` read and write it, with
  an exit where it is not initialized, but once it was read or written it stays so. Numbers are kept as captured
  variables' are (`GlobalBinding.raw`: a cell from the second number written on; everything but compiled code reads
  `value`, which puts the box back). A write to a constant is the interpreter's.
  A `const` that holds a number, a string, a BigInt or the like is that value in the code (`GlobalIC.value`), as if written
  there: a mask (`x & MASK`) says as much of the bits, a comparison is decided. An object is not kept by the code.
- A property of the global object is read and written with `LOAD_SLOT` and `STORE_SLOT`, as any object's of a known
  layout, so all that is known of those holds here too (the values and cells of its slots, what leaves loops, an access
  through `globalThis` being perhaps the same slot). The object is `GLOBAL_OBJECT`; `CHECK_EPOCH` sees that no lexical
  variable was declared since that may hide the property.

Before, a write was the generic operation, which ended all that was known of objects and kept every load in its loop.
In a loop, `counter++` is a load and a store of a double. ns a turn of a loop that adds to a global variable, before ->
after: HotSpot 9.3 -> 0.75, ART 30 -> 2.7.

## Environments as values

A function that enters a scope whose variables a closure captures (`for (let i ...) f(() => i)`) used to write
`Frame.env` as it ran, which kept it from being built in place where it was called, and every scope entered hid what was
known of the variables around it. In a body that enters scopes (`Environments.explicit`: unless something else in it asks
the frame for its environment, as a direct eval, `with` or names looked up at run time do) the environment is now a
register of the builder's own, after the bytecode's (`GraphBuilder.Body.hidden`):

- `PUSH_SCOPE` is `NewEnv` of the environment around it, `COPY_SCOPE` (a loop's next turn) `CopyEnv`, `POP_SCOPE`
  `EnvParent`; where paths meet, a phi. Loads, stores and closures made take the environment as an input.
- `Frame.env` is written only where the interpreter goes on: at an exit and at a suspension (`IrCodegen.leaveHidden`). An
  exit's state has the register after the bytecode's; the frame has no slot for it.
- An activation that suspends reads it back where it resumes (`RESUME_SLOT` with b = 1), a loop entered while it runs at
  its entry, a handler from the register's home, as any other register.
- An inlined body has one of its own, which starts as its closure's environment (`ClosureEnv`). So functions that enter
  scopes and make closures are built in place (`Inlining.TIER_ALLOWED`), and a closure returned by one is known to its
  caller: `adder(i)(1)` has no call left, only what it allocates.
- As scopes entered are values, entering one changes nothing: what `KnownShapes` and `Licm` know of the variables around
  it holds (`CHANGES_ENV` stays for the bodies that keep `Frame.env`).

## Scopes and functions that are not made

`let s = 0; a.forEach(x => { s += x })` has a scope, for `s` is captured, and a closure, and once the callback is built in
place nobody sees either. `VirtualEnvironments` leaves them out: the variables are values like any other, with phis where
ways meet, and `Inst`s that made or read them go. It runs before kinds are inferred, so a captured number is a double in a
JVM local.

- An environment stays unmade while it is only read, written, copied, left, closed over by functions that are not made
  either, and the parent of such environments; a closure while it is called in place (its guard is then decided), held by
  such variables or passed to a builtin that is built in place. Any other use, on any way through the code, makes it, and
  all it holds; so does a read of a variable that may not be initialized yet.
- The environments of a `for (let ...)` are one for the pass: the phi of the loop's header, whose variables have phis of
  their own. What comes in is nobody's from there on; where something still holds it, all are made.
- The values are found by walking the blocks in order with what each environment holds. A loop is first taken to change
  nothing; what turns out otherwise (a phi needed, something made) is noted, and the walk made again until nothing new
  turns up. What is noted only grows, so that ends.
- An exit holds `HeldEnv` and `HeldClosure`, virtual as an object literal that is not made (P4): what the environment holds
  at that point, made once an exit however many registers and closures have it. A closure may be a variable of the scope it
  was made in (`const f = n => n ? f(n - 1) : 0`), so an environment is made first and filled then
  (`IrCodegen.holdsItself`). Exits moved before a loop (`Licm`) hold what comes into it, not what the loop's turns hold.
- The records of calls compiled inlined name the function called, for stack traces and strictness: they get a `StandIn`,
  one closure of its code for a realm, not one a call.
- A loop cannot be entered from the interpreter or the baseline where something unmade is live: there is an object there,
  which something else may have. An activation that comes to such a loop goes on in the baseline. If it is still there some
  ten thousand turns later (`T2Code.missed`), or if the function was hardly called before its loop asked for the code
  (`Jit.loop`), the code is made to be entered (`CodeUnit.enteredAtLoops`), and what is live at its loops is made.
- Such a function may be called again: the first activation that starts in code made to be entered, where that made
  something for it (`Graph.forLoops`), has the function compiled once more, for its calls (`T2Code.startedAgain`). That
  version is installed and names the other (`T2Code.atLoops`), where activations in a loop go on
  (`T2Code.enteredAt`). A sum over `forEach` in a function of long loops: 3.7 -> 0.8 ns an element on HotSpot.

`-Dneonjs.jit.virtualEnvs=false` makes all of them, to compare.

## Strings that grow in loops

Every `s += x` makes a string, a `Rope` that shares its buffer with the versions before it, and in a loop only the last is
ever seen. `Appends` finds the ADDs whose result comes to be their left operand again. The Rope one makes there belongs to
the activation (`Rope.owner`, an object made at each entry), and the next appends to that very Rope: no object a turn, 61 ->
24 ns on ART for a character.

A string is immutable for whoever may see it, so:

- What such an ADD made goes only to phis and further ADDs. Before any other instruction that takes it (a call, a store, a
  closure, a handler's home, a return) `CLOSE_STRING` ends the ownership, for good; the next ADD makes a new Rope. Only its
  length and type may be asked for without.
- An ADD appends in place only where no other value that may be the same string is read later, by an exit's state either
  (`p = s; s += x; ... p`): else its operand is closed first.
- An exit takes the string to the interpreter, and the activation that owned it is over; one that enters the code again has
  an owner of its own.

It is the last pass: nothing moves or replaces an instruction after it. `-Dneonjs.jit.appends=false` turns it off.

## Getters, setters and functions' prototypes

A property's inline cache notes whose code the getter or setter it found was (`PropIC.target`, a hint as call feedback is).
Where the cache saw one, the access is a call of it like any other, built in place: the accessor's slot behind the checks
of the shapes, the function in it (`Accessor`), the guard of its code. An exit inside it goes on after the access: a
getter's result is pushed, a setter's dropped, the value assigned being on the stack already (`Deopt.finishCall`).

`this` of strict code compiled in place is the receiver itself, so what is known of its shape holds in the body; sloppy
code's is where the receiver is known to be an object.

A function's `prototype` object is made when something first reads it (`PropertyMap.LAZY`, `Rt.closurePrototype`): most
functions are never constructors. The slot holds a marker until then, found by the same test as a number cell's, so a read
of any other slot costs nothing. The optimizing tier takes no cell of such a slot and writes none in place
(`JsIr.lazySlot`). What else the closures of a code block start with is noted with the block (`ClosureSite`).

## Iterators of the program

for-of over an object whose `next` is a function of the program calls that at every turn, and the interpreter notes which
(`CodeBlock.callFeedback` of the `ITER_STEP`). The tier builds it in place like any call (`IrBuilder.iterNext`), behind the
guard of its code; the record keeps the `next` and the iterator it read when the loop began, so both are read once.

The result object is what such a loop would spend its time on. Each `return` of the function therefore goes on by itself:

- One that returns an object literal just made (by a function `next` calls, too) has `done` and `value` in hand. The object
  is not made, a `done` that is a constant is no test, and `value` is not read of a step that ends the loop.
- Of anything else `ITER_RESULT_STEP` reads them in the specification's order: an object that is kept and filled again,
  getters, a `done` that the literal has not and its prototype may have, a result that is no object.

An exit inside the function returns to the interpreter in the middle of a step: when the function's frame is done, its
result ends the step as `ITER_STEP` would have (`Deopt.finishCall`). What throws in `next` or in reading its result leaves
the loop without closing the iterator, as before: `ITER_STEP` is outside the loop's handler.

Measured (ns a turn, HotSpot | ART; Node.js 4.4): `next` a closure over a counter 54 → 12 | 209 → 34; a method counting in
`this` 50 → 5.4 | 185 → 15.

## Objects made by `new`

A constructor's code block notes what its instances start with (`InstanceStart`: the slot of the class's `prototype`, by
shape, and the shape an object with that prototype has) and, where a class has fields, the plan that adds them
(`CodeBlock.instancePlan`). A `new` whose call is built in place then makes the object itself:

- `CTOR_PROTO` reads the prototype behind the class's shape and exits where it is not an object whose children's shape is
  the one noted; `CHECK_PLAN` that the class still starts its instances with the plan the code was built for;
  `NEW_INSTANCE` allocates. A parent's constructor sees every subclass's objects: which entry of its sites' caches is this
  object's follows from the shape the object was given here (`IrBuilder.madeShapes`).
- What a property added may meet on the prototypes (a setter, one that is read-only) is one check of their shapes
  (`CHECK_CHAIN` on the prototype), and a method of the object is read from the prototype itself: neither needs the
  object, so both leave a loop whose class does not change.
- `KnownShapes` knows the shape and the values of an object nothing else has seen (`Fresh`): no call changes them.

`instanceof` has a site with the caches of the two properties it asks its right operand for (`InstanceOfSite`:
`Symbol.hasInstance` and `prototype`), used in every tier. Where the first was Function.prototype's own, the optimizing tier
reads both behind the function's shape, compares the handler (`CHECK_IS`) and looks for the prototype among the value's
(`INSTANCE_OF`; a proxy among them exits, its trap runs code). Of an object made in place only the prototype is asked, so
the question does not make the object.

`jit.opt.MadeObjects` then makes each object where something first takes it as an object, with every property it has by
then in one `AddSlots`, or not at all where it is only read: `new P(i, 1).x` allocates nothing, and all its checks are made
once before the loop. The place is one that dominates every use, in no loop the object was not made in and not in a block
an entry at a loop runs again; every way to it has to see one state of the object, or the object is made earlier. An exit
before it holds a virtual object (`HELD_OBJECT`) of the state at that exit, made by `JitRt.heldObject` when the exit is
taken. The records of the calls such an exit is in (`InlineSite`) are copied with it, the object replaced in them too.

Where the program goes on with one of several (`c ? new P(1, 2) : new P(3, 4)`, or the results of two classes' methods at one
call), a phi took them, and each had to be made for it. `jit.opt.MergedObjects`, before the other passes, makes one object
there in their place, its properties phis of theirs: where all are of one shape, nothing but that phi has them, and each is
another whenever the program comes there (one made before a loop and taken in it is the same each time round). Whether it
is made at all is then `MadeObjects`' question, as of any other. The prototypes of the two may be read in two ways (a
closure's `P`, the global one) and are one all the same, for the shapes a prototype's objects start from are its alone:
`Licm` takes the first for both once both are read before the loop (`OpTable.alike`), so what is asked of it leaves the
loop too.

An object literal of static keys is such an object too: `NEW_INSTANCE` of the realm's Object.prototype (`OBJECT_PROTO`,
which exits where its plain objects start from other shapes than the site's did), then its properties added.
`{}` is a literal without keys. The interpreter and the baseline make it as before (`ObjectLiteralSite`).

A literal that starts with a spread, `{ ...state, sel: i }`, is one as well. Its first source makes the object
(`SPREAD_OBJECT`), and the site (`SpreadSite`) keeps the shape of the sources it saw: ordinary objects, all of whose own
properties are enumerable data ones with string keys. The tier checks the source for that shape, reads its slots and adds
the properties one by one, so that an update that only few properties are read of makes no object. Later spreads and
`key: value` pairs write or add to it (`DEFINE_FIELD`, `COPY_DATA_PROPS`) as long as all its keys are known; a computed key,
`__proto__: v` or a source of another kind ends that, and the rest is done by the instructions. The baseline copies the
values straight into the shape the site has for them.

## What is decided by what is known

In a call built in place the arguments are the caller's values, often constants or left out. `KnownValues` says of a
value which sorts it can be (undefined, null, falsy, truthy, not initialized), a phi's being all those of its inputs:

- A branch that can go one way only is a jump (`GraphBuilder.foldBranches`, before every other pass): the test of a
  default, `??`, `?.`, `||` of a constant. What only the other way reached goes, and phis with one value left are that
  value, which may decide the next. So are comparisons of two constants, and of a value with `undefined` or `null` that
  is known to be, or not to be, one. What a check says of a value counts where the check is; it stays then (rule 6 of the
  safety rules).
- A variable known to be initialized needs no TDZ check, a value known to be an object no check for a pattern.
- A property that neither the object nor its prototypes had (`PropCache.ABSENT`) is `undefined` behind a check of their
  shapes (`CHECK_ABSENT`), which leaves loops and is not repeated while they are known. The check is no input of
  anything and is never removed as unused: the branches decided by the `undefined` rely on it.

## Calls through `call` and `apply`, spread arguments, tail calls

A call names its callee in more ways than `f(x)`, and each is built as that call once it is known what it calls
(`IrBuilder.called`):

- `f.call(x, ...)` and `f.apply(x, [...])`: the interpreter notes the callee behind the builtin as well
  (`CallFeedback.inner`). `CHECK_INTRINSIC` holds the callee to `Function.prototype.call`/`apply`; the operands on the
  stack are then those of a call of `f`, which goes on as any other (in place, directly, or `CHECK_FUNCTION` and a call).
- `f(...list)`, `f(a, ...list)` and `apply`'s list: where the list always had the same length, up to `MAX_SPREAD`, its
  elements are read after a check of it and of the iteration of arrays. An array literal that only this reads is never made.
  Where the length differs from call to call (an event emitter's `f.apply(this, args)`), a function that reads its
  parameters and nothing else gets as many elements as it has parameters, undefined past the last (`ArrayItem` with b = 2),
  and is built in place all the same. Another one, or one of several, is called with the list (`CallList`): code of this tier
  through its direct entry, a builtin through its form for so many operands, and only what is left through an array of
  arguments. What is no array is taken as before (`CallFeedback.NO_ARRAY`).
- `return f(x)` in strict code (classes and modules: most methods that pass a call on) is a `TAIL_CALL`. In place it is as
  any call; the frame it replaces is gone all the same, in what an error's trace shows (`SITE_TAIL`, `Inlined.tail`,
  `Agent.walkStack`) as in what an exit makes of it. A function's tail call of itself stays a call that replaces the
  frame: it may go on without end.

An exit in the middle of such a call returns to before the instruction, with the operands it had (`At.given`): the
builtin's call has not begun there. An argument that the callee only ever saw as a number is checked to be one before the
call, where the check may leave a loop, not in the body.

Measured (ns, HotSpot | ART): `return this.h(k)` in a method 38 → 1.0 | 93 → 1.0; `add.call(null, i, 1)` 37 → 1.0 |
160 → 1.0; `add.apply(null, [i, 1])` 45 → 1.3 | 260 → 74; `sum3(...arr)` 102 → 8 | 296 → 45. Lists of none to three
elements in turn: `f.apply(null, args)` 46 → 18 | 225 → 84; `f(...args)` 78 → 24 | 259 → 116; three calls of a function that
passes its rest parameter on 180 → 13 | 899 → 131; `Math.max(...list)` 52 → 21 | 181 → 94. The baseline tier does not build
these in place.

A call of a bound function (`fn.bind(o, x)`) is such a call too: of its target, with what it is bound to before the
arguments. `CHECK_BOUND` sees that the function is one bound to as many arguments as before, and `BOUND_PART` reads the
target, `this` and each argument, which never change: all of it leaves loops. The target is then called, or built in
place, as if the code had named it; so is a bound callback of `forEach` and the others (`HostedSite.learn`).

## `arguments` without an object

A function that only reads `arguments.length` and `arguments[k]`, spreads `arguments`, or passes it to `apply` makes no
arguments object (`FnInfo.plainArguments`, decided by the compiler, so in every tier): `ARGS_LENGTH`, `ARGS_ELEM`,
`SPREAD_ARGS` and `APPLY_ARGS` work on the call's arguments. Sloppy code's object is mapped to the parameters: there it is
so only where no parameter is written, and `arguments` is not passed on where there are any. Whatever asks for more than
the arguments have (another property, a key that is no index, an index past them that `Object.prototype` has, an `apply`
or an iteration that is not the engine's own) gets the object after all, made once and used from there on
(`Rt.argumentsObject`): what took it may have changed it.

In a body built in place the arguments are the caller's values: `arguments.length` is a constant, `arguments[0]` the
value itself, and `f.apply(this, arguments)` and `f(...arguments)` are calls of `f` with them. In a function's own code
they are the frame's (`ARGS_ARRAY`; `CHECK_ARGS` where the number passed on was always the same).

`new F(...list)` and `super(...list)` are built in place as calls with spread arguments are, the usual constructor of a
derived class (`constructor(...args) { super(...args); }`) included.

Measured (ns): `sum` over `arguments` 118 → 12.6 (baseline tier 159 → 45), `arguments.length > 1 ? arguments[1] : 1`
222 → 1.0 (214 → 28), `f.apply(null, arguments)` 194 → 0.9 (170 → 69), `f(...arguments)` 306 → 0.9 (315 → 104),
`super(...arguments)` 278 → 0.7 (313 → 160).

## Several layouts, several functions

A property's cache holds up to eight shapes (`PropCache.MAX_POLY`). Where it saw two or more, a read is `LoadSlots` and a
write of an own property `StoreSlots`: the shapes compared one after the other, own properties in the same slot sharing
one access; an object of none of them leaves the code. Where that happened, the comparison stays and what is left goes to
the helper, so that such a place does not leave again. A `StoreSlots` writes one of a few known locations: a loop with
one keeps its other loads outside.

A call that saw two to eight functions, all small (`MAX_SHARED_CODE`), has the body of each in place, tested for one after
the other, the most frequent first (`CallFeedback.targets`, `IrBuilder.inlineTargets`); the last is a guard, or a call
where the guard failed before.

Past eight shapes a site gives its cache up after 32 fills. What it asks of a shape is then kept with the shape
(`Shape.found`, a small table by key, counted in the size of the shapes' tree), in every tier.

Measured on HotSpot (ns, an access and the loop around it, for 2 / 4 / 8 / 12 layouts): read 8.1 / 9.1 / 15.1 / 17.4 →
5.1 / 5.2 / 5.3 / 14.4, write 9.2 / 12.3 / 18.8 / 21.1 → 5.2 / 6.3 / 7.1 / 16.4, method call 30.8 / 34.8 / 65.3 / 69.8 →
6.8 / 7.7 / 8.1 / 45.3 (node: 5.1 / 5.1 / 5.8 / 5.9, 5.1 / 5.1 / 6.7 / 7.0, 5.1 / 5.1 / 16.9 / 19.1).

## Array literals and patterns

`[a, b] = [b, a]` makes an array, an iterator and its record, steps it twice and closes it: 227 ns on ART.
`jit.opt.ArrayPatterns`, before scalar replacement:

- `NEW_ARRAY` and its `ARRAY_PUSH`es are one `ARRAY_LITERAL` of up to 16 elements; exits between them hold a virtual literal
  of the elements so far.
- A pattern's `GET_ITERATOR`, steps and `ITER_CLOSE` are `PLAIN_ITERABLE` and `ARRAY_ITEM`s, where nothing between them
  runs code, throws or changes a shape. `Iteration.plainIterable` checks at the start what iterating an array is: the
  original `Symbol.iterator` and `next`, no `return` on the iterator's prototypes. An element that is not there exits
  before its step. Exits hold a virtual record (`HELD_ITERATOR`), which the interpreter goes on with.
- A literal only a pattern reads is not made: a swap is two moves, `const [q, r] = divmod(a, b)` with `divmod` inlined
  its two values.
- Nor is a literal made of which only the length and the elements it has are read, by constant index, by a spread argument
  or by `apply`: a rest parameter of an inlined call (the survey's `restArgs` went from 66 to 1.2 ns on ART), a pair a
  function returns.
- The check moves out of a loop unless the loop runs code or writes a property the check depends on (below).
- `[k, v]` of what a loop over a Map gives, where only the pattern takes it: the step gives the table's cursor
  (`Iteration.stepEntry`) and the items are read from it, with no array made for the entry. An exit makes the array
  (`HELD_ENTRY`). A handler's homes keep the registers live at that handler only: with all of them, the loop before kept
  its iterator in a home and the pattern was never taken apart.

- A for-of of an array takes no iterator (`jit.opt.ArrayLoops`): where the interpreter saw only arrays iterated by the
  original iterator at the `GET_ITERATOR` (`ValueProfile.iterated`), that is `PLAIN_ITERATION` and `PLAIN_ITERABLE`, each
  `ITER_STEP` an `ARRAY_STEP` of the array and an index of the graph (an int; `NEXT_INDEX` after each step), and the
  `ITER_CLOSE` of a `break` or `return` a `PLAIN_ITERATION`. A step is then a comparison with the dense length and a load of
  the element (`ArrayLoops.steps`), which other passes know as those of any loop: length and elements are read again only
  where the loop may write an array. At the end `ARRAY_END` looks whether the array has more than the dense elements, and
  exits where it does; so does a hole, before the step. Exits hold the record
  (`HELD_ITERATOR` of the array and the index). A handler, the loop's own, which closes the iterator, or that of a `try` in
  the loop, has the array as any value (below: "Loops with handlers") and the index from a home of its own, and the record
  is made only where one is closed. So loops in each other take none either: the inner one's handler had the outer one's
  iterator among its registers. A loop of the function's own that activations enter from the interpreter
  (`enteredAtLoops`) keeps its iterator, whose record they bring.
- That iterating is what it was (`PLAIN_ITERATION`, `PLAIN_ITERABLE`) is a fact (`KnownShapes`), asked once and moved out of
  loops, until code runs or something writes a property it depends on: `next`, `return` or `Symbol.iterator`
  (`JsIr.iterationSlot`), of any object.

In every tier the iterator object of an array is made only when something asks for it (`IteratorRecord.iterator`): a
`return` method found on its prototypes.

## Exception handlers of inlined calls

A function with `try`, a for-of or an array pattern has exception handlers, and was called for that. A body with up to
six (`Inlining.handled`) is built in place as any other:

- Its handlers' entries are the graph's: the block that enters the body ends with `TRY`, a jump to the body whose other
  targets are those entries, never taken, so that the caller's values from before the call dominate the handlers' code,
  which goes on into the caller's. `Block.raises` names that handler: what is live at its entry is live all through the
  blocks it covers (`Coalesce`, `Appends`), and what they write to an object not made (`MadeObjects`) is what the entry
  finds, merged. An environment such a handler reaches is made.
- Each body has homes of its own (`firstHome`) for the registers its handlers read.
- A handler drops the records of the calls inlined below its body only (`JitRt.catchValueIn`); its own call goes on.
- One entered with operands of its body on the stack is not built in place, unless it only closes an iterator and throws
  on (that of a for-of or a pattern).
- The environment a `try` keeps for its handler (`GET_ENV`, `SET_ENV`) is the body's own where it enters no scope.

Once the kinds are known, a block none of whose instructions throws or runs code loses its handler, one no block needs
goes with its homes (`GraphBuilder.dropHandlers`), and a `finally` then reached in one way goes on in that one. So
`try { return o.v } catch { … }` of a known shape is the read, and leaves no record of the call.

What it gave (ns a call, HotSpot and ART, before → after; Node.js 24 in parentheses): an emitter's
`for (var f of this.h[e] || []) f(...a)` with two listeners 88 → 11 and 385 → 37 (12); the sum of an array of four 26 → 9
and 94 → 13 (4.2); `for (const o of a) if (o.v === v) return o` 24 → 9.3 and 132 → 17 (4.5); `function len([x, y])` of an
array 19 → 0.7 and 63 → 4 (2.5), of a literal 27 → 0.9 and 131 → 1.0 (0.8); `try { return x.v + 1 } catch` 14 → 2.2 and
27 → 5.1 (1.7); `try { o.v = i; return o.v } finally { counter++ }` 19 → 2.7 and 63 → 7.7 (2.5).
`-Dneonjs.jit.inlineHandlers=false` calls such functions, to compare.

### Loops with handlers

The function's own handlers have ways in as well (`GraphBuilder.tryEdges`): every edge into the range of a handler, from
the code before it or from a loop's back edge, ends with `TRY`. A handler's entry used to hang from the method's entry, as
code only exceptions reach; what it goes on to, the next round of the loop around the `try` most often, then had a way in
past the loop's header, and nothing was moved out of such a loop, whether its handler was still there or not. Code that
suspends keeps entries without a way in, for it resumes past those blocks.

- A loop's blocks are those its back edges are reached from, by jumps or by an exception (`Licm.body`). A block that always
  throws, its handler going on in the loop, is one of them: what it changes the loop finds changed the next time around.
  Moving loads and guards, what holds at a header (`Facts`) and the entry blocks an on-stack replacement makes again all
  go by that.
- So `CATCH_VALUE`, `LOAD_HOME` and `THROW` are no barriers themselves: they change nothing a script sees.
- `IrVerifier` checks that what dominates a handler's entry dominates every block it covers.
- What a handler reads of a register is not taken from the register's home where the register has one value all through the
  handler's range and that value is there on every way in (`GraphBuilder.resolveHomes`): it is the value. Registers the
  `try` does not change are then the same all through the loop around it, their phis are gone, and nothing is stored for the
  handler at each round but what changes.

HotSpot moves most of this itself. On ART, which optimizes no loop of a method with a handler left in it, a loop over
`try { s += a[i % 1000].v } catch { … }` went from 10.8 to 6.0 ns a round, and in a function called once, which on-stack
replacement enters, from 51 to 20 ns; with `finally` and a `continue` in the block that was 72 → 31 ns.

ns an element, HotSpot and ART, `for (r of rows) for (x of r)` with rows of three went from 3.2 to 2.4 and from 12.4 to
2.4, over objects with a list of two each from 4.0 to 3.2 and from 17.8 to 4.2, and `for ([a, b] of pairs)` from 4.9 to 2.2
and from 27.3 to 8.9.

## Ways never taken

Much of a function is for what does not happen: an argument that is missing, an error made and thrown. Built with the rest,
such code took part in everything: `if (x < 0) throw new Error(…)` in a loop with a `try` needed the handler, which ART
optimizes no loop of; a value the way changes was another after it, and what the way may do kept checks in the loop.

- The interpreter counts which way each conditional jump goes, while it is one alone (`ValueProfile.way`: the byte of its pc,
  the way and a count up to 63).
- Of a jump that went one way 50 times or more (`-Dneonjs.jit.t2Cold=N`; 0: never) the other is not built
  (`IrBuilder.neverTaken`): `CHECK_WAY` checks that the value goes the way it always did, and is a guard like any other,
  moved before the loop where the value is the same in it. Its exit is at the jump, with a value on the stack that the
  interpreter goes the other way for (`false` for a `JUMP_IF_FALSE`), so the one tested need not be kept.
- Liveness goes by the bytecode, all ways: an exit gives the interpreter what either needs.
- A way taken at last fails its speculation, and the function is compiled again with it. These recompilations are counted by
  themselves (`CodeUnit.t2Cold`): a function whose cases turn up one after another is no reason to give it up. After four
  (`-Dneonjs.jit.t2MostCold=N`) all ways are built.
- Code made to be entered in a loop has the ways out of it, which had no chance to be taken, unless all they do is throw.
- Code that resumes or is entered at a loop where the graph has none goes on in the interpreter or the baseline, as from
  any pc that is no entry.

ns an element, a sum over an array whose loop has a `try` with a `throw` never reached: 4.8 → 0.46 on HotSpot, 5.5–7.4 →
1.4 on ART; the loop in the block of such a `try` 2.4 → 0.40 and 2.3 → 1.2–1.6.

### Loops not run yet

A function whose first loop is long is compiled while that runs, and nothing is known of the loops after it. They were built
for any value, boxed, and stayed so: a benchmark that fills an array and then works on it, a script that is one loop after
another. Which loops were known depended on how soon the code was ready, so the same program ran at either speed (`matmul` of
bench/compare.js one time in fifteen at 1/30 of the other on ART).

- A loop in which the profile has nothing (`IrBuilder.unseen`) is left out: `Ir.LEAVE` at its header is an exit, always taken.
  The interpreter goes on, and notes what it sees.
- `Graph.unseen` (`T2Code.unseen`) names the loop headers the code does not have, those only a loop left out leads to among
  them. When the interpreter has been in one for a while (`Jit.osr`, after 4,096 turns or so) the function is compiled again
  (`T2Code.seen`), and the baseline runs until that is ready.
- An activation in the baseline that finds the code has no such loop goes back to the interpreter first (`VmRt.canTierUp`,
  `VmDeopt.tierUp`): the baseline notes nothing.
- A loop around one left out is none in that code, which holds what was in the registers in its first turn for constant: it
  declines the next turn's activation, and is made again as well.
- A loop of a few turns is found by the exits, four of them, as a way never taken is. These recompilations are counted by
  themselves too (`CodeUnit.t2Loops`), and after eight (`-Dneonjs.jit.t2MostLoops=N`) every loop is built.
- A loop that suspends (`yield`, `await`) is built: an activation that resumes in it needs the code.
- `-Dneonjs.jit.t2Trace=1` prints every version made, and each exit and tier-up between them.

ns a turn, loops one after another in a function called the second time: a sum over an array 36 → 5 on ART, fields of objects
100 → 17, a `Float64Array` 103 → 2.7, characters of a string 78 → 4.7, `for-of` 53 → 3; on HotSpot, at the eighth call, the
`Float64Array` 25 → 0.7, characters 24 → 2.8.

### What the code was made on, moved on

A speculation on a shape can fail because the program does something else there, or because it changed for good what the
code was made on: a method added to a prototype, a static property to a class, a global variable declared by a later script.
The two were one bit, so after the second kind the place was left without the speculation for as long as the program ran,
in every function the code there is compiled into: a `new Vec` whose fields are added by calls is an object that has to be made.

- `Grounds` is what a speculation was made on: the entries of a property's cache (`PropGrounds`), of a global variable's
  (`GlobalGrounds`), or what a constructor's instances start as (`InstanceGrounds`). The builder notes them by pc
  (`Graph.rely`), an exit of a check of theirs has them (`Speculation.grounds`), and `Failures` (`CodeUnit.t2Failed`)
  keeps those that failed.
- The baseline and the interpreter go on filling the caches. The next compilation makes the speculation again if the cache
  holds something that has not failed yet, and no more shapes than it did. A receiver that moved on itself (a function
  added to a namespace) leaves its old shape in the cache beside the new one: where there was one, the new one is tried
  alone, once.
- A failure counts from the second on the same grounds. The first exit comes before the interpreter has filled the cache:
  a function compiled in between was left without the speculation, and no exit would have told (1 run of 15).
- A block is compiled again so 8 times at most (`Failures.moved`, `-Dneonjs.jit.t2MostMoved=N`), apart from `t2Recompiles`,
  and 8 different grounds are tried at a place. After that a place that fails is left alone, and global variables are not
  speculated on: each one declared fails every site of such a function in turn. Grounds that come back (two contexts that
  run one script in turn) are not tried twice.
- `Object.prototype` and the four other objects that tell whether arrays do as they were made to (`PlainArrays`) get the
  shape they are watched with when the realm is set up. The first `for-of`, spread or `map` of a program gave them another
  one before, and all code with a prototype chain in it failed.

us for a loop of 2,000 turns before the change of the program and after it, and after it as it was:

| loop                             | the change                  | HotSpot   | as it was | ART       | as it was |
|----------------------------------|-----------------------------|-----------|-----------|-----------|-----------|
| `a.sub(b).dot(b)`, two `new Vec` | a method added to `Vec`     | 3.8, 4.0  | 136       | 5.0, 4.7  | 693       |
| `new V(i).x`                     | a static property added     | 1.7, 1.7  | 30        | 2.5, 2.1  | 130       |
| a getter of a class              | a property of its prototype | 1.9, 1.9  | 44        | 3.0, 2.0  | 134       |
| `instanceof`                     | one of `Function.prototype` | 1.7, 1.6  | 23        | 2.1, 2.0  | 61        |
| `charCodeAt`                     | one of `String.prototype`   | 1.5, 2.0  | 27        | 3.0, 2.5  | 101       |
| a global variable read           | another one declared        | 2.0, 2.3  | 12        | 2.5, 2.6  | 62        |
| `util.add(i, util.k)`            | a function added to `util`  | 3.1, 2.2  | 2.6       | 3.1, 2.6  | 15        |

A ray tracer's loop over a scene with `for-of` went from 403 to 50 us, the whole program from 2.8 to 1.4 ms a run, a
parser's from 544 to 278 us; of 17 other programs none is measurably slower (HotSpot, a JVM each).

## Loops that run on

ART compiles a method that is called once and runs long while it runs, for the loop it is in (on-stack replacement), and
that code is not the code it makes of the method for the next call. In it every loop counts as one that may be entered
anywhere: nothing is moved out of a loop, and its values are in memory at each turn. The activation stays in that code
until it returns, so a program whose work is one call of a function, or a loop of the script itself, never got to the code
that ART had made of the same method meanwhile. HotSpot's code for a loop that runs is as good as any.

- A loop of the tier's speculating code leaves it now and then and enters it again at once (`T2.REENTER`,
  `VmDeopt.reenter`): the registers of the loop's header go into the frame, the method returns, and it is called again
  with the frame at that header, as code compiled while a loop runs is entered. The new call runs what ART has made of
  the whole method.
- Where the interrupt check is made (every 4,096 back edges, `IrCodegen.reenterCheck`), the code asks `T2Code.reenter`
  whether it is time: at the second look of the code's activations, and then each time half as many again have been made as
  there were. The code leaves a few dozen times in an hour, and a loop is in the good code at the latest half as long
  again after that was there as it had run until then. The turns between two checks are as they were.
- A loop around others looks when half of the budget is gone, since the turns of those in it use up the same budget and
  they may have no entry of their own (those of calls compiled inlined).
- An activation that started in the code goes on from `VmDeopt.reenter`, under it, once; from then on the code returns
  `VmRt.REENTER` to where it was called with the frame (`Jit.reenter`), so that activations do not nest. Code that
  suspends is given back its frame by what runs it (`Interpreter.executeSuspendable`).
- A header with an entry is left through that entry, so nothing new is taken for granted there. One without (an object that
  is not made lives across it, "Objects made by `new`"; the operand stack holds something) is not left.
- NeonWasm's code, which speculates on nothing and is a function's only code, does so too (docs/NEONWASM.md §4, "One
  call that runs on"). Its entries look at no register, so the loop passes those an entry reads and no more
  (`IrCodegen.entryReads`): the values live at the header, and what the code made again before it is computed from.
- It is on where the platform is ART, and off on HotSpot, whose code is unchanged (`-Dneonjs.jit.reenter=true|false`).
  `-Dneonjs.jit.reenterStress=N` looks at every turn and leaves at one in N, on either.

One call of a few seconds on ART (x86-64, API 30), us per unit of work in its last third:

| program       | as it was | entering again | node |
|---------------|-----------|----------------|------|
| n-body        | 1,172     | 517            | 89   |
| Mandelbrot    | 155       | 26             | 14   |
| small VM      | 2,923     | 1,331          | 551  |
| matrices      | 3,395     | 901            | 353  |
| CRC           | 509       | 252            | 130  |
| text          | 221       | 75             | 26   |
| objects       | 1,911     | 1,608          | 196  |
| game          | 444       | 173            | 43   |

Programs that call their functions again and again were there already: of 41, warmed up for 1.2 s, none changed by more
than the runs of one build differ.

## Testing

- Modes: `-Dneonjs.jit.tier2`, `-Dneonjs.jit.t2Stress` (P1), `-Dneonjs.jit.deoptStress=N`, combined with Test262's
  `--mode compiled|adaptive`, `-Dneonjs.jit.osrStress` and `-Dneonjs.jit.reenterStress=N`. The runner prints deoptimization counts next to the OSR line.
  `-Dneonjs.jit.t2Print=name` prints the IR of each block compiled whose name contains `name`; `-Dneonjs.jit.t2Stats`
  prints the tier's counters (blocks compiled, exits, tier-ups) when the process exits; `-Dneonjs.jit.t2Verify` checks
  every graph;
  `-Dneonjs.jit.t2Speculate=false` compiles without speculations.
- Fuzzer (`neonjs-test262` `Fuzz.kt`): differential against the interpreter in each mode, then with the stress flags.
- Unit tests: deopt chains built by hand (P0); IR dumps for small functions (golden text); one test per pass on the
  shapes it should and should not change.
- Benchmarks: the IR bound cases (scratchpad `bench/ir.js`, to be moved into the repo), jsbench, NeonBench, on HotSpot
  and on the API 34 emulator; the phone only to confirm, pinned to the prime cores (`starlight-app` notes).

## Risks

- Compile time and memory on Android: T2 compiles only hot blocks, in the background; dex conversion is per batch.
- Code size: HotSpot's 8000-byte limit and the 64KB method limit; budgets in the inliner, exits outside the main
  method.
- Deopt loops: per-exit counters, invalidation, a recompile limit per block.
- Correctness: the stress modes force every exit; Test262 and the fuzzer run in every mode before each push; T1 stays
  the reference and the fallback.
- Effort: P0-P1 bring no speed-up; the plan can stop after any phase with T1 unchanged.
