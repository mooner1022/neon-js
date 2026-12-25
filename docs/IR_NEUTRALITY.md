# A language-neutral optimizing pipeline: what T2 can share (draft)

Status (2026-11-05): the steps of §6, and the follow-ups §8 lists (step 8), are done on branch `ir-neutral-core`. Steps 1 to 6 leave the classes generated for
JavaScript unchanged (`tools/check.sh codegen`, docs/TESTING.md); step 7 adds classes (generators and async functions,
§9) and changes none. A toy language compiles and runs on the core (`ToyDialectTest`). §8 lists what the steps found and
what is left. This document answers, for the plan in docs/PYTHON_PLATFORM.md, how much of the optimizing tier
(`jit/opt/`, docs/OPTIMIZING_TIER.md) can become a core that several languages share, so that a language
implementation provides its semantics and gets JVM/ART-shaped code (unboxed locals, empty JVM stack at block
boundaries, exits outside the main method, size budgets, OSR) without writing an optimizer of its own.

## 1. Summary

- **About two thirds of `jit/opt/` is neutral as a mechanism already**; what binds it to JS is (a) which opcodes the
  passes switch on, (b) the kind lattice, (c) the frame/call shape that exits rebuild, and (d) the feedback the builder
  reads. None of the four is structural: the SSA form, the passes' algorithms and the code generator's framework stay.
- **The largest single lever is an op descriptor table (`OpInfo`).** Seven predicate switches across five files
  hand-maintain the same few facts about each opcode. One table owned by the language (the *dialect*), queried by the
  core, removes most of the JS opcodes from the passes, and it can be done first and checked with no behaviour change.
- **A language needs no T1 of its own.** The neutral pipeline in a non-speculating mode can be a language's baseline
  (§5). JS keeps `JvmCompiler` as it is.
- **The split reaches beyond `jit/opt/`**: exits and on-stack replacement go through `jit/Deopt.kt`, `vm/Frame.kt` and
  `JvmEmitter`, which T1 uses as well (§6, step 4).

## 2. Size of the code concerned

| file | lines | role |
|---|---|---|
| `opt/Ir.kt` | 344 | graph, blocks, values, FrameState, InlineSite, the `Ir.*` operations |
| `opt/IrBuilder.kt` | 1,301 | bytecode → SSA, inlining, speculation choices, cleanup passes |
| `opt/IrCodegen.kt` | 1,861 | JVM bytecode: locals, edges, exits, OSR entries, one case per specialized op |
| `opt/Kinds.kt` | 119 | kind inference (fixpoint) |
| `opt/Licm.kt`, `KnownShapes.kt`, `ScalarReplacement.kt`, `Unswitch.kt`, `QuietInlines.kt` | 125 / 161 / 96 / 241 / 44 | passes |
| `opt/T2.kt`, `T2Code.kt`, `IrCheck.kt` | 140 / 74 / 149 | driver, deopt counters, verifier and printer |
| `jit/JvmEmitter.kt` | 485 | shared with T1: boxing, conversions, comparisons, interrupt check, **`emitHelper`: the generic code of each JS op** |
| `jit/Deopt.kt`, `vm/Frame.kt` | 137 / 241 | exits' runtime, the frame they convert |

## 3. Classification

### 3.1 Neutral as it is

| what | where |
|---|---|
| SSA construction: a phi per register and stack slot at merges, trivial and dead phi removal, value resolution through states and inline sites | `IrBuilder.buildBlock` (`:569`), `fillPhis` (`:888`), `removeTrivialPhis` (`:1120`), `removeDeadPhis` (`:1208`), `resolveAll` (`:1176`) |
| reverse post order, loop headers, unreachable predecessors | `IrBuilder.order` (`:1069`), `Body.reversePostOrder` (`:532`) |
| dominators, verifier | `IrCheck.kt` (`IrVerifier`) |
| register liveness for exit states (dead registers left undefined) | `Body.liveness` (`:403`), `regAt` (`:393`); only `regUse` (`:456`) and `instSuccessors` (`:441`) read opcodes |
| dead code removal driver | `IrBuilder.removeDeadCode` (`:258`); the predicate `pure` is JS (§3.3) |
| LICM: loop bodies, latches, the preheader block (`loopEntry`), exits resuming at the header | `Licm.hoist`; the predicates `movable`/`clean` are JS |
| loop copying on a callee test | `Unswitch.kt` (touches only `IS_CLOSURE`, `CHECK_CLOSURE`, `BRANCH`, `GOTO`) |
| quiet inlined calls driver | `QuietInlines.run`; the predicate `quiet` is JS |
| codegen framework: a local per value by kind, parallel copies on edges, empty JVM stack at block boundaries, labels, the exception table per block, interrupt checks on back edges | `IrCodegen.allocate` (`:256`), `load`/`store`/`done` (`:278-334`), `emitBlock`/`edge` (`:559-580`), `GOTO`/`SWITCH`/`RETURN` terminators |
| exits as private methods outside every exception range, virtual objects allocated there | `IrCodegen.emitExit`/`exitMethod` (`:105-216`): the mechanism; what it builds (`Deopt.Inlined`) is JS |
| on-stack replacement: which headers are entries, entry blocks of enclosing loops made again, declining entries | `IrCodegen.osrEntries` (`:387`), `liveIn` (`:527`) |
| size discipline: locals renumbered by use, `MAX_CODE`, retry without loop copies | `IrCodegen.renumber`/`codeLength`, `T2.compile` |
| deopt counters, per-speculation limits, revert and recompile policy | `T2Code` (`exit`, `DEOPT_LIMIT`, `SPEC_LIMIT`, `RECOMPILES`) |
| code versions | `Jit.install`/`Jit.revert` (`jit/Jit.kt:118-129`) |

### 3.2 Neutral mechanism, JS content

| what | the JS part | how to neutralize |
|---|---|---|
| `Kinds` (`opt/Kinds.kt`) | the lattice is `JT` (ANY/NUM/BOOL/INT, `jit/JitTypes.kt:27-32`), shared with T1's `TypeAnalysis` and `JvmEmitter.box/convert/truth`; `result()` switches on JS ops | the fixpoint stays in the core; the lattice, its JVM types (`D`, `I`, `J`, Object), boxing and conversions become a `KindSystem` the dialect provides. Python needs `INT64` (long, exits on `Math.*Exact` overflow) and a boolean kind; the result kind of each op comes from `OpInfo` |
| `KnownShapes` | facts are `Shape`s, prototype chains, extensibility; `LOAD_SLOT`/`STORE_SLOT`/`ADD_SLOT` establish them | generalize to facts `(guard kind, value, token)` established by guard ops and killed by ops whose `OpInfo` says they may change them (writes, user code). Python: type version tags, instance layouts, dict versions. The largest pass change; do it after the table |
| `ScalarReplacement` | the candidate is `NEW_OBJECT_LITERAL` with an `ObjectLiteralSite`; reads are `GET_PROP`/`LOAD_SLOT` by `PropSite` key | `OpInfo` marks allocations with fixed fields and reads/writes of a field by key; the escape analysis is the core's |
| speculation exits and their feedback | `Speculation(code, pc)`, `CodeBlock.t2Failed` | stays as it is if the language's code unit has the same two fields (§4.2) |
| on-stack replacement dispatch | `JvmCompiler.backEdgeTargets` (JS jumps), `JitRt.osrKinds`/`slotNum`/`slotInt`/`slotBool`, `Frame.slots`/`pc`/`NO_SLOTS` | back-edge targets from the dialect; the slot readers per kind from the `KindSystem`; the frame accessors behind the frame interface (§3.3) |
| inlining policy | budgets (`MAX_INLINE_DEPTH` 3, `MAX_CALLEE_CODE` 400, `INLINE_BUDGET` 2000), recursion once, the guard or the branch to a real call (`IrBuilder.inline`, `:938`) | the policy and the shape (guard / `IS_CLOSURE` branch, join block, result phi) stay; *which* calls are candidates, how arguments bind and what a callee frame holds come from the dialect |

### 3.3 Dialect (each language's own)

| what | where today |
|---|---|
| **the bytecode walk**: stack effects, operand decoding, jumps, the per-op cases | `Body.buildBlock`'s `when (op)` (`IrBuilder.kt:634-861`), `arity`/`pushes`/`BUILT_OPS`/`isJumpOp` (`:1236-1300`), `scan`/`successors` |
| **operand meaning**: `Inst.a/b/c` are raw bytecode operands, reinterpreted per op (`LOAD_SLOT`: a = shape's data index, b = slot, c = chain) | `Ir.kt:109-140`; the descriptor must own this, or the IR needs typed operands |
| constants: `Undefined`, `Null`, booleans, `Double` as boxed by `Ops.num` | `Const`, `IrCodegen.pushConst`/`constObject` (`:234-322`), `IrBuilder.undefined` |
| the call shape: `InlineSite(fn, thisValue, args, env, construct)`, `INLINE_THIS`, `CLOSURE_ENV`, `NEW_THIS`, `CONSTRUCT_RESULT`, `Deopt.Inlined` | `Ir.kt` `InlineSite`, `IrBuilder.inline`, `jit/Deopt.kt:28-36` |
| frame access in generated code: `Frame.code.constants`, `realm.agent`, `args` (`PARAM`), `inlineFn`/`inlinePc` (`INLINE_ENTER`), `pc` stores for stack traces | `IrCodegen.prologue` (`:338`), `PARAM` (`:727`), `inlineEnter` (`:1576`), `storePc` (`:712`) |
| branch flavors: ToBoolean of a kind, `ITER_STEP`'s `NotFound`, `FOR_IN_NEXT`'s null, nullish and undefined tests | `IrCodegen.terminator` `BRANCH` (`:598`) |
| specialized forms: shape checks, slot loads/stores/adds, dense array elements, `length`, `charCodeAt`, Math intrinsics, int32 arithmetic with overflow exits | `IrCodegen.inst` (`:723-1480`), `binary`/`intBinary`/`intUnary` (`:1481-1767`) |
| **the generic form of every op**: a helper call with Object operands | `JvmEmitter.emitHelper` (`jit/JvmEmitter.kt:256`) |
| the speculation choices and their feedback: `ValueProfile` bits, `PropSite.entry`, `GlobalSite.cache`, `callFeedback`, `callHint`, intrinsic ids | `IrBuilder.numberCheck` (`:1021`), `monomorphic` (`:1032`), `inlineTarget` (`:902`), `intrinsicAt` (`:927`), and the `GET_PROP`/`LOAD_GLOBAL`/`PUT_PROP` cases |
| JS-only analyses | `boundedSteps` (`<` on int32 counters), `demandInts`/`preferDoubles`/`intArith` (int32 vs double choice), `readsThis`, `unassignedParams` |
| exception handlers: `CATCH_VALUE` (`JitRt.catchValue`), homes | `buildCatchEntry`, `IrCodegen` `CATCH_VALUE` (`:1099`); the homes mechanism is neutral, the catch value is the language's |

## 4. The core's interfaces

### 4.1 `OpInfo`: one table instead of seven switches

These functions each list opcodes for the same few properties:

| predicate | file | asks |
|---|---|---|
| `pure` | `IrBuilder.kt:288` | computes only its result (may be removed when unused) |
| `takesObject` | `IrBuilder.kt:1169` | takes all operands as Objects (a number check before it is wasted) |
| `pushes`, `arity`, `BUILT_OPS` | `IrBuilder.kt:1239-1300` | result or not, stack inputs |
| `clean`, `movable` | `Licm.kt:112`, `:66` | cannot run code nor write (but slots by shape); may leave a loop |
| `keeps` | `KnownShapes.kt:148` | cannot run code nor change shapes |
| `quiet` | `QuietInlines.kt:31` | cannot throw nor run code |
| `result` | `Kinds.kt:27` | the result kind given the inputs' |

Most entries share the same qualifier: "true when every input is a number" (no `valueOf`, no BigInt mixing). A
descriptor per op covers all of them:

```kotlin
class OpInfo(
    val name: String,
    val inputs: Int,              // stack inputs, or VARIABLE with a decoder
    val result: Boolean,
    val effects: Int,             // READS_HEAP, WRITES_SLOT, WRITES_ENV, WRITES_ANY, RUNS_CODE, THROWS, ALLOCATES
    val pureWhen: Cond,           // ALWAYS, NEVER, INPUTS_NUMERIC (the dialect's notion of "primitive enough")
    val exits: ExitPoint,         // NONE, BEFORE, AFTER (where its FrameState applies)
    val movable: Boolean,         // LICM may move it when its inputs are invariant and its heap is not written
    val objectOperands: Boolean,  // takesObject
    val resultKind: (Inst, KindSystem) -> Kind,
)
```

The passes then ask `info(i).effects and RUNS_CODE == 0 || info(i).pureWhen == INPUTS_NUMERIC && numeric(i)` instead
of listing ops. The JS table is the current switches transcribed; the step changes no generated code, which Test262
and the stress modes confirm byte for byte (`-Dneonjs.jit.dump` before and after can be diffed).

### 4.2 The other interfaces

- `KindSystem`: the lattice (join, which kinds are numbers, which are ints), JVM type per kind, `box`/`convert`/`truth`,
  OSR slot readers, the constant kinds. JS's is `JT`; T1 keeps using `JT` directly.
- `Dialect.builder(code)`: bytecode → blocks with `Inst`s of the dialect's ops, `FrameState`s where an op may exit,
  and the inline call sites (a callee, its argument binding, a guard). The SSA and cleanup machinery is a base class
  the builder calls (`newBlock`, `goto`, phis at merges, `state(pc)`), so a dialect writes the `when (op)` and its
  speculation choices, not the graph mechanics.
- `Dialect.emit(i, ctx)`: the code of a dialect op (specialized or generic); `ctx` gives `load(v, kind)`, `done`,
  `temp`, exits, `storePc`. `emitHelper` moves behind it.
- `FrameModel`: the prologue (constants, agent), parameters, the position store for stack traces, entering and leaving
  an inlined call (depth, interrupt budget, records for stack traces), and what an exit passes to resume a frame and
  each inlined call. JS's is today's `Frame`/`Deopt.Inlined`; a Python frame holds fast locals, cells, keyword
  arguments, the exception state. `InlineSite` keeps `parent`, `callPc`, `callerState`, `depth`, `quiet`, and an opaque
  per-dialect callee state (values the exit serializes).
- Code unit: what the core reads of a code block: code array, constants, line table, handlers, `t2Failed`,
  `t2Recompiles`, `t2Off`, `compiled`/`baseline`. Either a small interface `CodeBlock` implements, or Python code
  units are `CodeBlock`s with their own instruction set (simpler; the JS-only fields stay unused).

## 5. Does each language need a T1?

No, on conditions that can be measured.

T1's role is a baseline that does not speculate, does not deoptimize, is never replaced, and compiles everything the
interpreter runs. The neutral pipeline with speculation off can play it:

- P1 ("IR at parity", docs/OPTIMIZING_TIER.md) passed Test262 with `t2Stress` in every mode, 691K blocks compiled by
  the IR path, its code matching T1's except where T1 inlined calls;
- `T2.SPECULATE` (`-Dneonjs.jit.t2Speculate=false`) already turns every profile- and cache-driven choice off;
- `IrBuilder.inline` already has T1's form of inlining in IR: the `IS_CLOSURE` branch to the body or to a real call;
- `Jit.install`/`revert` only require that the baseline is the version never replaced, not that `JvmCompiler` made it.

What a language provides is the same with one tier or two: interpreter, builder, `OpInfo` + emission, frame model.
JS keeps `JvmCompiler` (the reference Test262 is checked against, and what decides when the paths disagree);
replacing it is a separate decision for later, on measurements.

Conditions for the baseline mode (exit criteria of step 6):

1. **No exits.** With speculation off, inlined calls still get `CHECK_CLOSURE` with a state (`IrBuilder.kt:964`): an
   exit. The baseline mode must build every inlined call as the `IS_CLOSURE` branch (or not inline), and keep only
   the stress mode's exits. Check: the Test262 runner's deopt count is 0 without `deoptStress`. (The measurement
   below had 0 exits, but only because no guard failed there: the exits are in the code.)
2. **Class sharing.** T1 shares classes by `JitInput.identity` through `CodeCache` (library code compiled once for
   every context). `T2.compile` makes one class per block with `g.data`. Without speculation, `data` holds little
   (inlined callees' constants, `Speculation`s), so an identity of the graph's inputs is possible: a design item.
3. **Batches on Android.** T1 goes through `JitBackend` (`ClassBackend.defineAll`: one dex file per batch);
   `T2.compile` defines classes one by one. A baseline compiles every block that gets hot, so it must go through
   `JitBackend`.
4. **Compile time.** IR construction, `Kinds.infer` up to three times and the cleanup passes, against T1's one pass.
   A first rough measurement (below): under about 2 times T1's cost on HotSpot, as an upper bound (T1's cost there is
   its compile time minus what its code gained on execution, and the number of blocks T1 compiled is not counted).
   Android (dx/D8 per class) is not measured.
5. **Size.** Blocks whose IR code is past `T2.MAX_CODE` (8,000 bytes) are not compiled by the IR path; T1 compiles
   them, without checking that limit: 8–9 of ~900 in the measurement below. A baseline has to compile them anyway: split them, or accept code the
   JVM leaves in its bytecode interpreter (still faster than NeonJS's interpreter? unmeasured).
   Since then the core splits them (`MethodSplitter`, docs/OPTIMIZING_TIER.md): a `run` past the limit becomes a
   loop over methods under it, for any dialect, working on the bytecode alone. A language with no baseline compiler
   of its own (WebAssembly) has its large functions compiled that way.
6. **Coverage.** Whatever the interpreter runs. The IR path already covers exception handlers (T1's are JVM handlers
   too); neither covers generators and async functions (`JvmCompiler.canCompile`, `IrBuilder.build:50`): the neutral
   core adds them once, for both languages (`docs/PYTHON_PLATFORM.md` §4.7).

First measurement (2026-11-05, HotSpot 25.0.5, 8 cores, the CLI in compiled mode with `--node`, a script loading 11 of
the Node modules and running `util.inspect` 200 times; 3 runs each, twice, interleaved; wall time of the process):

| mode | wall time | T2 blocks compiled / not compiled | calls inlined | exits |
|---|---|---|---|---|
| `--interpreter` | 1,406–1,514 ms | – | – | – |
| `--compiled` (T1) | 1,650–1,799 ms | – | – | – |
| `--compiled`, `t2Stress`, `t2Speculate=false` | 2,102–2,260 ms | 817–986 / 8–9 (code past 8,000 bytes) | 249–276 | **0** |

T1 adds ~0.27 s over the interpreter; the IR path, compiling the same blocks again right after T1 (JitQueue.kt:126,
partly on worker threads), adds ~0.47 s more. Indicative only: the runs mix compilation with execution, and the
number of blocks compiled varies with how far background compilation got before the process ended. A proper
measurement times `T1` and `T2.compile` per block.

## 6. Order of the split

Each step ends with no change in behaviour, checked with `tools/check.sh` (docs/TESTING.md): `quick` (unit tests,
`MethodSizeTest` among them, and 1 in 20 of Test262 in the stress modes) and, where the step should not change
generated code, `codegen` (the classes generated before and after compared). All of Test262 in the stress modes
(`full`) and NeonBench before the pull request.

| step | what | touches | should generated code change | done |
|---|---|---|---|---|
| 1 | `OpInfo` table for JS; the seven predicates become lookups | `opt/*` | no | `OpInfo`, `JsOps` |
| 2 | `KindSystem` behind the core's uses of `JT` (T1 unchanged) | `Kinds`, `IrCodegen`, `JvmEmitter` | no | `KindSystem`, `Rep`, `JsKinds` |
| 3 | builder base class (SSA, states, inline shape) + JS builder; `Dialect.emit` with JS's cases and `emitHelper` | `IrBuilder`, `IrCodegen` | no | `GraphBuilder`/`IrBuilder`, `IrCodegen`/`JsCodegen`, `Emit`/`JsEmit`, `Dialect` |
| 4 | `FrameModel`: prologue, parameters, positions, inlined call records, exit payload and resume entry; opaque callee state in `InlineSite` | `IrCodegen`, `Ir.kt`, **`jit/Deopt.kt`, `vm/Frame.kt`** (used by T1 too) | no | `InlineSite.frame`, `JsSites`, exit hooks, `Resumer`; `Frame` itself not (§8) |
| 5 | `KnownShapes` → generic facts; `ScalarReplacement` on `OpInfo` | passes | no | `Facts`/`FactRules`, `OpInfo.fields`/`readsField` |
| 6 | baseline mode (§5's conditions): no-exit inlining, identity and `CodeCache`, `JitBackend` batches, compile time measured | `T2`, `Jit`, `JitBackend` | only in the new mode | `T2.compileBaselines`, `-Dneonjs.jit.irBaseline`; identity before generating not (§8) |
| 7 | generators and async functions in the core (state machine: resume dispatch, locals saved in the frame) | core, JS dialect, `Deopt` | yes (new coverage) | `Ir.SUSPEND`/`RESUME_SLOT`, §9 |

Only after these does a second dialect start (Python's, docs/PYTHON_PLATFORM.md). A toy dialect (a few arithmetic and
call ops over its own small bytecode) between steps 4 and 6 would show whether the interfaces are enough, before
Python's front end exists.

Scheduling against OPTIMIZING_TIER.md: P4 and P5 keep changing `IrBuilder`, `IrCodegen` and the passes. Step 1 is
mechanical and small enough to do now; steps 3 and 4 move most lines and are best done between T2 changes, not
alongside them.

## 7. What stays in the language's hands

Even with every step done, a dialect decides what is worth speculating on and writes the specialized code of its own
ops (a Python `BINARY_OP` on two small ints: `Math.addExact` with an exit; an attribute load behind a type version
check). The core gives it the mechanisms (guards with exits, kinds and unboxing, LICM of what `OpInfo` marks movable,
facts after guards, scalar replacement of fixed-field allocations, inlining with frame rebuilding, size budgets, OSR)
so that the dialect never handles JVM locals, edges, exit methods or ART's limits itself.

## 8. What the steps found, and what is left

Measured on 1 in 20 of Test262 (docs/TESTING.md), HotSpot 25, 8 cores:

| | wall time | notes |
|---|---|---|
| compiled mode, T1 baselines | 9.3–9.6 s | every block compiled before it runs: compilation is most of the time |
| compiled mode, `irBaseline` | 20.8–22.2 s | 50K baselines, 90% sharing a class; 31 left to T1 (`with` and direct eval scopes, code past 8,000 bytes); 0 exits |
| adaptive mode, T1 baselines | 7.6–7.7 s | |
| adaptive mode, `irBaseline` | 8.5–8.6 s | 6.8K baselines, 4 left to T1 |

`bench/basic.js` runs as fast on the pipeline's baselines as on T1's (`closures` faster: 49 → 31 ms).

What the steps left of JavaScript in the core, and what became of it:

| | now |
|---|---|
| generators and async functions | compiled (step 7, §9): by the tier only, T1 leaving them as before; `yield*` and async iteration too. Not yet: `await using` (`DISPOSE_STEP` gives two values) and, as for every function, `with` and direct-eval scopes |
| the frame (`vm/Frame.kt`) | open: a language keeps its own state in a subclass; the core reads `code`, `realm.agent`, `args`, `slots`, `sp`, `pc`, `inlinePc` and the records of inlined calls (`fn`, `thisValue`, `newTarget`, `env` are JavaScript's, null elsewhere, as in the toy language) |
| the deoptimization runtime | the language's, by design: exits and suspensions reach its interpreter through its `Resumer` and its suspension helper |
| JavaScript's own IR operations | `JsIr`, numbered from 2000; `Ir` keeps the core's (1000–1999); a language's bytecode is below 1000 |
| profiles | the language's: `ValueProfile` is JavaScript's interpreter's, read by its builder only |
| T1 (`JvmCompiler`) | JavaScript's by design (§5); what it shares with the tier (`Emit`) is neutral |

Left, not tied to JavaScript, and done since (step 8):

- **Compile time of baselines**: generating a class took most of a baseline's time (1 in 20 of Test262, compiled mode,
  `irBaseline`, one thread: 17 s of code generation against 9 s of building graphs). A baseline is now looked up by the
  identity of its graph (`GraphIdentity`: everything the code generator reads, the language's settings through
  `Dialect.identityExtras`) and generated only for a graph not compiled before: 114K of 119K found so, code generation
  17.1 → 1.2 s, wall time on 8 threads 21–22 → 12.9–13.8 s (T1: 9.3–10 s). `-Dneonjs.jit.baselineCheck` generates
  every class anyway and compares; the quick check runs it (no difference found).
- **Tier-up from pipeline baselines**: a baseline compiled with the tier on (`Graph.tierUp`) checks at a loop back edge
  whose budget ran out whether the tier's code with an entry at that header is installed, and goes on there
  (`Deopt.tierUp`), as T1's code does (`BaselineTierUpTest`).
- **A language that does not speculate is compiled once** (`Dialect.speculates` false: WebAssembly). A baseline is
  what speculating code goes back to; code with no exits needs none. With the tier on, such a language's baseline is
  built with the tier's passes (`T2.compileBaselines`), is marked as the block's only code (`T2Code.whole`), has no
  checks for later code at its loops, and the queue does not hand the block to the tier again. Compiled twice, a
  block was two classes for the JVM to load, interpret, and compile, the second right after the first: in the large
  program of docs/NEONWASM.md §4, 750 functions and 490 splits of large methods where half do. A pass can leave a
  loop header without an entry for on-stack replacement (a value it moved cannot be made again from the frame's
  registers); with one code an activation interpreted in that loop would stay interpreted, so such a block is
  compiled as before, baseline and then the tier's code (none in the 37,180 functions of NeonWasm's test programs).
  The class is shared by its graph's identity as any baseline's. `-Dneonjs.jit.t2Once=false` compiles twice, as
  the stress mode (`t2Stress`) always does, to run both kinds of code.
- **`await using`**: DISPOSE_STEP's two values are two instructions (`JsIr.DISPOSE_MORE`, `DISPOSE_AWAIT_VALUE`).
- **Generators' protocol**: for-of steps a generator whose next is the intrinsic one without its iterator result
  objects (`JSGenerator.step`, as for array iterators): a for-of over a generator that only yields 208–242 → 105–114 ms,
  a Fibonacci generator 31–65 → 17–19 ms (adaptive, HotSpot).

After step 8, what a language besides JavaScript needed of the core (found with Python's first slice, which comes
separately: docs/PYTHON_PLATFORM.md):

- **Another language's blocks go to the tier's pipeline**: `Jit.canCompile` takes a block with a dialect (unless
  `NO_JIT`), `ClassBackend` sends such blocks to `T2.compileBaselines` (a batch of both is split), `T2.submit` asks
  `Jit.canCompile`. T1 never sees them (`ToyDialectTest.theJitGivesAnotherLanguageTheTiersBaseline`).
- **The language interface is public** (`Dialect`, `Graph`'s constructor and the fields a builder reads,
  `GraphBuilder`, `IrCodegen`, `KindSystem`, `OpTable`, `Emit`, `JvmEmitter`, `Kinds`, `Facts`, `FactRules`), each
  marked as the interface of NeonJS's language modules, not a stable API.
- `CodeBlock.dialectData`: what a language keeps of a block besides its bytecode (Python: its locals' names).
- A graph's identity includes its dialect: two languages' graphs never share a baseline class.

Left:

- **Inlining a generator into the loop consuming it** (its yields becoming jumps into the loop's body): what is left of
  the protocol's cost, a resumption per value. A larger project, for code built on generators (Python's).
- `with` and direct-eval scopes stay at their baseline (T1's) or interpreted, as before.

## 9. Suspensions (step 7)

A generator's or an async function's frame is an interpreted one (it keeps its slots between suspensions), and the
interpreter suspends it at GENERATOR_INIT, YIELD, YIELD_RAW and the AWAITs, writing pc, sp and the value handed over to
the frame, and returning SUSPENDED. Compiled code does the same, so that either can resume what the other suspended:

- **Suspending.** The builder ends the block with `Ir.SUSPEND` (a terminator; `GraphBuilder.At.suspend`), whose state
  is the interpreter's at the next instruction. Its code is an exit method, as for a deoptimization: it boxes the state
  (allocating scalar-replaced objects) and calls the language's suspension (`IrCodegen.suspendCall`; JavaScript's
  `JitRt.suspend`), which writes the frame as the interpreter does and returns SUSPENDED.
- **Resuming.** The instructions after go on in a block of their own (`Block.resumeEntry`), which starts by reading the
  registers live there and the operand stack from the frame (`Ir.RESUME_SLOT`), with the value the resumption pushed.
  The code's entry dispatch, which on-stack replacement already uses, enters it at that pc, and enters the start at
  pc 0 (the frame is an interpreted one from its first run).
- **Running.** `Interpreter.execute` runs such a frame in its block's compiled code where there is some
  (`executeSuspendable`): where the code has no entry at the frame's pc, or deoptimizes, the interpreter goes on. The
  calls of generators and async functions go through the JIT's policy (`Generators.start`, `Jit.prepare`), and their
  baselines are the tier's (`ClassBackend`, `T2.suspendable`); the tier's speculating code compiles over them as over
  any baseline. `-Dneonjs.jit.suspendable=false` leaves them interpreted.
- **What it resumes with.** `RESUME_SLOT` reads a register back as the kind of what the suspension wrote there
  (`Graph.resumed`; `KindSystem.resumeKind`: JavaScript's numbers, int32s and booleans), checked where the activation
  enters: the interpreter, or an earlier version of the code, may have suspended it with something else. The baseline goes
  on with that one (`T2Code.resumeDeclined`), and the code made after some of them reads any value there. A slot that still
  holds the value is not written again; an activation that came into the code at a loop on the way has in its slots what
  the registers were at the loop's header, so the register has to be the same there (`IrCodegen.stillIn`). The
  environment of a function without scopes of its own stays in the frame, so it is read again before the block
  (`IrCodegen.fromFrame`); any other value kept across a suspension is a bailout.
- **What a graph that suspends does not get.** LICM and Unswitch would put values before a loop, or copy it, where a
  resumption does not make them again: such graphs skip both. The facts after guards start empty where an activation
  resumes (anything may have changed while it was suspended).
- **JavaScript's.** An await's promise is made in the code before it suspends (`JsIr.AWAIT_VALUE`: its exception is the
  function's, its handlers'), a rejected one thrown where it resumes (`JsIr.AWAIT_RESUMED`, as the interpreter throws it
  at the AWAIT); RESUME_DISPATCH and RESUME_MODE read the frame's mode; yield* is a step and its parts (`JsIr.YSTAR_*`);
  async iteration steps as ITER_STEP does.

Checked: 4,711 Test262 tests of generators, async functions and generators, `for await`, `await`, `yield` and class
elements, compiled (9.9K baselines of such blocks, 23 not: `await using`, `with`), compiled with `t2Stress` and
`deoptStress`, adaptive with `t2Stress` and `osrStress` with and without `deoptStress`, and with `irBaseline`: all pass.
The classes generated for the rest are those of before (`tools/check.sh codegen` with `SUBSET=1`: none changed; a few
small functions are no longer compiled on their own, their calls inlined into the code of the generators calling them).
Translated by dx (Android's code generation), the same tests pass.

A suspension writes the state straight into the frame's slots (no array), as the interpreter keeps it. Speed, adaptive
mode, HotSpot, against `-Dneonjs.jit.suspendable=false`: a Fibonacci generator taken 70 values at a time 57–66 →
30–52 ms; a `for (const v of range(n))` over a generator whose body only yields, about the same (176–207 ms both): there
the generator's protocol (a resumption, an iterator result per value) costs more than its body. Inlining a generator
into the loop that consumes it would remove that, and is the next step for code built on generators (Python's).

## 10. The core as a module of its own (step 9)

Until now the core lives in `neonjs-core` with JavaScript, and leans on it: a language's frame is JavaScript's `Frame`
(its realm a JavaScript realm, its registers JavaScript's `Undefined`), its code unit is the JS compiler's
`CodeBlock` (with `FunctionKind`), its limits are JavaScript's `Agent`. Step 9 makes the core a module, `neon-vm`
(a working name: the core's own name and packages come later, in a commit of their own), on which JavaScript
(`neonjs-core`) and other languages (NeonPy) depend, and which compiles and is tested without JavaScript.

The packages stay as they are (`dev.mooner.neonjs.jit`, `.jit.opt`, and the base classes beside their JavaScript
subclasses): a package's name is in every class the JIT generates.

### 10.1 Steps

The base classes and hooks come first, in `neonjs-core`. JavaScript's generated classes stay the same after each
step, or differ only by the renames listed for it, and are checked that way. Then the files move.

| | what | JavaScript's generated classes |
|---|---|---|
| a | A block's dialect decides how it is compiled: `Dialect.canCompile`, `Dialect.compileBaselines` (JavaScript's: T1, and the tier for what T1 leaves). The JS compiler gives each `CodeBlock` `JsDialect`, so no dialect no longer means JavaScript | the same |
| b | `CodeUnit`: what the core reads of a code block (code, constants, handlers, registers, stack, line table, flags, parameters, name, compiled code, the tiers' state, dialect). `CodeBlock : CodeUnit` keeps JavaScript's fields | the same (an inherited field keeps the subclass as its owner) |
| c | `VmConfig` and `VmAgent`: the JIT's settings and the limits (call depth, time, instructions, memory, interrupts), and the exceptions that end an execution. `RuntimeConfig : VmConfig`, `Agent : VmAgent` | the same |
| d | `VmFrame`: `slots`, `sp`, `pc`, `inlinePc`, `args`, with the frame's code unit and agent as abstract accessors. JavaScript's `Frame : VmFrame` keeps its own typed `code`, `realm` and the rest, and fills its registers with `Undefined`. `CompiledCode.run` takes a `VmFrame`. The core's code generator names the frame, agent and code unit classes and loads the constants and agent through hooks (JavaScript's: its own classes and sequences). The core's helpers move to `VmRt` (`NO_OSR`, `DEOPTED`, `canTierUp`) and `VmDeopt` (`write`, `tierUp`). The kinds check of an on-stack replacement entry goes behind `KindSystem`, and constants' identity behind the dialect | `run`'s parameter type, and one cast of the frame at its start: compared with these normalized (`tools/codegen-equiv.txt`) |
| e | The module: `neon-vm` gets the neutral files; `neonjs-core` depends on it (`api`); what crosses is public, marked as no stable API. `ToyDialectTest` moves to `neon-vm`, with a frame of its own: the core is tested without JavaScript | as after d |
| f | NeonPy (its branch) depends on `neon-vm` only: `PyFrame : VmFrame`, its code a `CodeUnit`, its context a `VmAgent`, no realm, its own value for a local without one | — |

Done when: `neon-vm` compiles with no JavaScript on its class path, NeonPy's compile class path holds `neon-vm` and
not `neonjs-core`, the quick check passes, the normalized codegen check passes, `bench/basic.js` is as fast, and the
full check passes before the pull request.

### 10.2 Where it stands

Steps a–e are done. `neon-vm` holds, in their packages as before:
- the JIT's policy and queue (`Jit`, `JitQueue`, `JitBackend`, `ClassBackend`) and the `CodeDefiner` SPI;
- `CompiledCode`, `JitBailout`, `Emit`/`JvmEmitter` and the names generated code uses;
- `VmRt`, `VmDeopt`, `CodeUnit`, `VmFrame`, `VmConfig`, `VmAgent` and the `TerminationException` family;
- the optimizing tier's neutral core (`jit.opt`: IR, builder and code generator bases, kinds, op tables, the passes,
  graph identity, `T2`, `T2Code`).

It compiles with no JavaScript on its class path. `ToyDialectTest` runs there with a frame (`ToyFrame : VmFrame`), a
code unit and an agent of the core's own: the core is tested without JavaScript. `neonjs-core` depends on it (`api`),
and so does everything built on `neonjs-core`. A language's code is defined in its dialect's class loader, which sees
its runtime.

JavaScript's generated classes, against f186d45 (step 8): the same classes are compiled (41,119, 42,157 and 11,554 in
the three variants). As generated, 5,672, 5,704 and 1,105 names differ; modulo `tools/codegen-equiv.txt`, none.
`bench/basic.js` in compiled mode is as fast (medians of 8 runs).

Left: f, NeonPy on `neon-vm` alone (its branch); the core's own name and packages.
