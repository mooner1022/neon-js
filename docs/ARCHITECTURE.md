# NeonJS architecture

This document describes how NeonJS is put together and the invariants contributors must preserve.

```
source ──► Lexer/Parser ──► AST ──► ScopeAnalyzer ──► Emitter ──► CodeBlock (stack bytecode)
                                                                     │
                                       ┌─────────────────────────────┴───────────────┐
                                       ▼                                             ▼
                              Interpreter (vm)                          JvmCompiler (jit, ASM)
                                       │                                             │
                                       └──────────► Runtime (objects, builtins) ◄────┘
```

## Parsing (`dev.mooner.neonjs.parser`)

A hand-written recursive-descent parser in the style of acorn: cover grammars for arrow parameters, destructuring
assignment targets and `async` arrows; all early errors are reported at parse time (duplicate bindings, invalid
assignment targets, `using` placement, class private names, regular-expression literal syntax via the RegExp
compiler, Unicode 17 identifiers from the generated tables). AST nodes carry two annotation slots filled by later
passes: `scope` and `ref`.

### Recovery mode

`Parser.parseTolerant` reads on after errors, for the linter (`neonjs-lint`, docs/LINT.md). `RecoveringParser`, a
subclass of `ParserImpl`, overrides only:
- `parseListedStatement`, called at a statement list's statements;
- `declareName`, called for each declared name;
- `parseClassMembers`, called once per class body;
- `parseParams`, called once per function;
- the methods called on an error's path (`raise`, `fail`, `expectFailed`, `expressionExpected`, ...).

The engine's parse is unchanged. Each error is handled as follows:
- An early error (`raise`) is recorded, and the parse goes on from it.
- A token missing where the next token can follow it is taken as there.
- Any other error (`fail`, or the lexer's) ends the statement or class member. Its effects on the parser's state are
  undone, the tokens are passed over to the next statement, and an `ErrorNode` keeps the names it declared.
  `ScopeAnalyzer` declares those names.
- A token the lexer cannot read is repaired, with the same length, in a copy of the source, which is then read again.

## Scope analysis (`compiler/Scopes.kt`)

`ScopeAnalyzer` builds a `Scope` tree (function, block, catch, class, with, module, global, eval) and resolves every
identifier to one of

- `LocalRef(binding)` – a binding in an enclosing function; it lives in a **register** of the frame unless it is
  *captured* by a nested function, `eval`, or `with`, in which case it lives in a heap environment slot;
- `GlobalRef(name)` – global object property or global lexical binding;
- `DynamicRef(name)` – resolved at run time (inside `with`, or code reachable from sloppy direct `eval`).

It also decides TDZ checks (elided when the use is provably after the declaration in the same function), the
`arguments` object kind (mapped arguments force parameters into the environment), Annex B block-function hoisting (but
for a function with a `"use strict"` of its own: the README's known differences),
the var scope receiving `eval`-declared variables, and pseudo-bindings for `this`, `new.target`, the home object
and the active function when arrow functions or `eval` capture them.

## Bytecode (`compiler/Op.kt`, `CodeBlock.kt`, `Emitter*.kt`)

A stack machine with registers. A `CodeBlock` has an `IntArray` of instructions, a constant pool, a handler table
(`start, end, handler, stack depth` per entry), line tables and flags. Notable design points:

- `finally` is compiled with a (kind, value) register pair and a `JUMP_TABLE`; `break`/`continue`/`return` crossing
  a finally record a pending-jump kind. The same machinery implements `using` disposal regions (the finalizer runs
  `DisposeResources`, with `AWAIT_CATCH` steps for `await using`) and iterator closing (`IterCtl`).
- Named property accesses (`GET_PROP`/`PUT_PROP`) and global accesses (`LOAD_GLOBAL`/`STORE_GLOBAL`) carry a
  per-instruction `PropSite`/`GlobalSite` constant that holds the inline cache. Every emitted instruction gets its
  own site; a site is never shared between a load and a store.
- A function's bytecode, line table and callee positions are packed (`PackedInts`: small numbers in a byte) until something
  reads them, which for most functions of a library is never; its inline caches are made then too, their constants being
  the keys until that (`CodeUnit.pack`, `CodeBlock.unpacked`). Whatever runs or compiles a block reads `code` before
  `constants`. Contexts on several threads may unpack a block at once, and unpacking that ran out of stack goes on at the
  next call. typescript.js (9.1 M characters) keeps 13.3 MB besides its text, 20.7 MB before, and loads as fast.
- Calls in tail position of strict functions are emitted as `TAIL_CALL` (proper tail calls).
- Derived constructors return a `DerivedResult` and the realm-sensitive checks run in the caller.
- Strictness is a property of the code block, with one exception: all parts of a class are strict, including the
  heritage, computed keys and decorators that run in the enclosing (possibly sloppy) function. The emitter records
  the start offsets of such instructions in `CodeBlock.strictPcs` when one of them behaves differently in strict code
  (property stores, deletes, name resolution…); the interpreter consults it (`strictAt`) and the JIT leaves those
  rare code blocks interpreted.
- Classes with decorators or `accessor` fields are built at run time from a `ClassDef` (`vm/Decorators.kt`):
  `CLASS_DEF_NEW`, one `CLASS_ELEMENT` per element, `CLASS_FINISH` (element decorators in the specified order:
  static methods/accessors, instance methods/accessors, static fields, instance fields), `CLASS_DECORATE` and, once
  the class binding is initialized, `CLASS_STATIC_INIT` (static initializers run against the decorated class).

## Interpreter (`vm/Interpreter.kt`)

`execute(frame)` does realm/stack bookkeeping and depth/interrupt checks, then runs either the compiled code of the
`CodeBlock` or `run(frame)`, the main dispatch loop. Frequent instructions are in `run`; less frequent ones in
`slowOp` and `rareOp`. **Each of these methods must stay below 8000 bytes of JVM bytecode**: HotSpot never
JIT-compiles larger methods, which silently makes the whole interpreter several times slower.
`MethodSizeTest` enforces this for the `vm`, `runtime`, `jit`, `builtins` and `interop` packages.

Generators and async functions suspend by returning `SUSPENDED` from `run`; their frame keeps registers, stack and
pc. Async functions, async generators and async module bodies are resumed by promise reactions. A generator suspended in
a `yield*` of another generator (by its intrinsic `next`) runs that one's frame in its place, and the innermost of a chain
of them (`JSGenerator.advance`): a value passes the others without their frames being resumed or a result object made. They
are all "executing" meanwhile and below the running frame for an error's stack; an end or a throw resumes the next one out,
at its `yield*`. A walk of a tree of 1,000 nodes by `yield*`: 1,669 -> 588 ns a value in the baseline tier on HotSpot.

Promises, and the async functions on them, make no object a program cannot see where it left the builtins involved alone
(`vm/Promises.kt`); the turns of the job queue are the specification's either way, which `AsyncStepsTest` holds against
Node.js, with the builtins changed as well:

- A reaction (`PromiseReaction`) is itself the job queued when its promise settles. A promise has none, one or a list of
  them, whichever way it settles. An activation of an async function has one for all its AWAITs, and awaiting a value that
  is no thenable queues it without a promise.
- Resolving with a promise whose `then` is the original one looks nothing up twice and hands out no resolving functions
  (`Adoption`); `then`, `catch`, the combinators and `await` do the same after checking the constructor and
  `Symbol.species` (`Promises.plain`). `new Promise(resolve => ...)` makes `reject` only where the executor's code can see
  a second argument (`CodeBlock.seesSecondArgument`).
- Each resumption counts as a call to the JIT: a function called once whose loop awaits is never seen running long.
- An async function without an `await` never suspends. Its code is a plain function's (`CodeBlock.PROMISES`) that makes the
  promise where it returns, and in a handler around all of it where it throws (`PROMISE_OF`): no activation to keep, no
  steps, compiled and inlined as any function, and the promise not made where nothing takes it. One with a loop, or with a
  direct `eval`, is compiled as before: ART does not optimize loops in a method with a handler. Where the stack ends, the
  call throws, as V8's does, and not its promise.

ns an operation, before and after, HotSpot with the baseline tier | ART with the optimizing tier: `await` of a value in a
loop 131 -> 40 | 559 -> 168, a call of an async function 162 -> 51 | 496 -> 171, awaiting one 248 -> 116 | 810 -> 376,
`new Promise` awaited 432 -> 163 | 1,435 -> 622, a chain of `then` 274 -> 83 | 872 -> 348, `Promise.all` of ten, each
518 -> 172 | 1,556 -> 441, a step of `for await` over an async generator 509 -> 225 | 1,554 -> 589. Of a function that awaits
nothing, HotSpot with the baseline tier | with the optimizing one | ART with that: a call whose promise is kept 45 -> 19 | 51 -> 10 |
174 -> 54, one whose promise nothing takes 39 -> 7 | 51 -> 1 | 172 -> 8, one awaited 140 -> 78 | 126 -> 58 | 382 -> 249.

Every call allocates a `Frame`, so it is kept small (64 bytes on ART, where each allocation costs: going from 96 made
calls 10-17% faster). The state only generators, async functions, pending tail calls and eval code use (resume mode,
awaited value, generator object, tail-call target, an eval's home object) lives in a `Frame.FrameExt` made on first
use, and a frame does not keep its compiled code: a frame run by compiled code has no slots (`Frame.isCompiled`), and
the code block's installed code, which is never replaced, is the code it was made for. A call from compiled code is one
helper, `JitRt.call0`..`call4`, which includes the steps of `callClosure` and `execute` (`Interpreter.invokeClosure`,
inline functions): ART's ahead-of-time code does not inline across the three, and HotSpot gives up on them as a chain.
Together with the smaller frame this made calls 15-30% faster on HotSpot; each change alone gained little.

On ART, calls and constructions of compiled code also reuse frames: the agent keeps up to 64 frames of such calls
that returned (`Agent.framePool`, without extra state and while no debugger hook may hold one), and `Frame.reuse` makes
one the next call's. Allocating and collecting frames took about 45% of a recursive call there (the StarLight benchmark:
330 -> 290 ms per loop in T1, 130 -> 82 ms with the optimizing tier), and so do the arrays of 1 to 4 arguments compiled
code passes to JS functions (`Agent.argsPool`: 82 -> 76 ms; not where the callee's frame lives on, a generator's or an
async function's). The frames of async functions that returned are kept the same way, with their slots
(`Agent.asyncPool`). Nothing else holds a frame or its arguments once its call returned: stack traces are strings,
arguments objects hold the arguments and the environment, and an error object holds the frame it was made in weakly, with
that frame's activation (`Frame.activation`, bumped on reuse). HotSpot's compilers remove the allocation of a frame that
does not escape, which the pool would defeat (calls of closures 40% slower), so it is off there;
`-Dneonjs.framePool=true|false` decides instead.

The code of the texts last given to `new Function` and to indirect `eval` is kept by the realm (`vm/CodeCache.kt`, from a
text's second time on, 64 of them, softly): a function made of the same text in a loop and called 1,559 -> 73 ns on
HotSpot, 7,975 -> 362 ns on ART.

Proper tail calls: `TAIL_CALL` to a plain closure stores the callee in the frame and returns `TAIL`; `callClosure`
loops (a trampoline), so tail-recursive code runs in constant JS and JVM stack. Other callees (natives, proxies,
bound functions) are called directly in the calling function's realm.

## JIT (`jit/`)

`JvmCompiler` translates a `CodeBlock` to one JVM hidden class implementing `CompiledCode.run(Frame)`. The IR stack
maps to the JVM operand stack and registers map to JVM locals; exception handlers become JVM try/catch blocks
converting the throwable with the same `catchValue` logic as the interpreter; loop back-edges count down an
interrupt budget. Operations call static helpers in `JitRt`, which HotSpot inlines; the call each instruction gets
when nothing about it is specialized is emitted by `JvmEmitter` (`jit/JvmEmitter.kt`), which every code generator
extends. Generators and async functions that suspend are not compiled by this generator: the optimizing tier's pipeline makes their
code (docs/IR_NEUTRALITY.md, §9); the rare unsupported instruction or oversized function stays in the interpreter.

Generated classes (JIT code and `Java.extend` adapters) become classes through a `CodeDefiner`
(`jit/CodeDefiner.kt`): hidden classes on standard JVMs, dex loaded by `InMemoryDexClassLoader` on Android
(`neonjs-android`), where a `DexConverter` translates each class: dx by default, D8 with `neonjs-android-d8`. The
generated code therefore uses only public engine members, Java 8 class file features
when the definer asks for them (`classFileVersion`), and no class refers to another, so each can have its own loader.
A definer is probed once with a trivial class before any real code is generated; without a usable one the engine stays
in the interpreter. The generator reads a code block only through `JitInput` (instructions, handler ranges, registers,
statement starts; constants are read from the frame at run time), and class names end with a hash of it: equal names
mean equal class files, in every run, so code blocks can share a class and a definer can cache translations. A
`CodeCache` per definer hands out one compiled instance per identity (weakly held, so classes still unload): library
code run in many contexts, or functions differing only in constants, compile once. Compilation goes through a
`JitBackend` (`jit/JitBackend.kt`), which takes a batch of code blocks: `ClassBackend` generates their classes and
defines them with one `CodeDefiner.defineAll` call, which `DexCodeDefiner` turns into one dex file and one class
loader per batch (a rejected batch is retried class by class). A backend that emits dex directly would plug in at
`JitBackend`, below the tiering policy and the background compiler. JVM debug
info (source name, line numbers) is left out unless `-Dneonjs.jit.debugInfo` is set; JS stack traces do not need it.

Unboxed numbers (`jit/JitTypes.kt`): before generating a class, `TypeAnalysis` runs a forward dataflow over the code
block and gives each stack slot and register a kind at each instruction: a JVM `double` (NUM), a JVM `int` holding an
int32 number (INT), a JVM `int` 0/1 (BOOL) or an Object (ANY). Registers that only ever hold numbers become `double`
locals; arithmetic and comparisons on two numbers are JVM instructions (`DADD`, `DREM` for `%`, `DCMPG` for `<`/`<=`
and `DCMPL` for the others, so NaN compares false), and an operation with one number and one value of unknown type
calls a `JitRt` helper (`subDA`, `ltAD`, ...) that falls back to the generic operator with the number boxed, so
`valueOf` runs at the same point and BigInt mixing throws the same error. Comparisons test `instanceof Double` inline
instead of calling a helper: HotSpot compiles a boolean helper inlined into a loop condition poorly (split-if), five
times slower. Values are boxed where paths with different kinds meet and before every instruction that is not
specialised. The rules that keep this sound:

- No speculation in this tier (T1; the optimizing tier, `docs/OPTIMIZING_TIER.md`, speculates under rules of its own).
  Kinds come from what instructions produce (number constants, arithmetic results), never from profiles; no check is
  removed because of a kind and nothing deoptimizes. A wrong kind could only surface as a JVM
  `ClassCastException` (every unbox is a `checkcast`, and every double taken as an INT goes through `exactInt`, which
  throws unless it is an int32 and not -0) or a verifier error, never as one value read as another.
- A closed list of instructions is specialised; every other instruction gets Object operands and the same code as
  before. A register is a `double` only when no instruction but `LOAD_REG` / `STORE_REG` touches it (registers read by
  TDZ checks, iterators, the finally dispatch `JUMP_TABLE`, `INIT_THIS_REG` and `MAKE_METHOD` stay Objects) and every
  read sees a number. Registers are invisible outside their function (closures, `eval`, `with` and mapped `arguments`
  use environment slots), and compiled code is entered at its start or at a loop header by on-stack replacement (below),
  where a `double` or `int` local is loaded from the interpreter's register through the same `checkcast` / `exactInt`
  as any load, and only where the analysis has a number in it; nothing else reads or writes such a local.
- INT is only what is an int32 by definition: integer literals and constants that are int32s (not -0), and the results
  of `&`, `|`, `^`, `<<`, `>>` and `~`. Bitwise operators on two numbers are ToInt32 and a JVM int instruction (the
  JVM masks shift counts to 5 bits, as JS does; `>>>` gives its uint32 as a double), comparisons of two ints are
  `IF_ICMP*`, and an int key goes to `getElemI` / `putElemIA`. No arithmetic is done on ints: `+`, `-`, `*`, `/`, `%`,
  `**`, `++`, `--` and unary `-` widen ints to doubles (int arithmetic would wrap at 2^31, lose -0 as in `-x` or
  `0 * -1`, or throw on `/` and `%`), so their results are NUM. INT and NUM join to NUM (a loop counter starts as the
  literal 0 and is incremented as a double); a register is an `int` local when every read sees INT and a `double` when
  every read sees a number (a read of it that is INT goes through `exactInt`: every store reaching it was an int).
- A number stored with a number key (`a[i] = x`) stays unboxed as the assignment's value, and a typed array of a
  Number type stores it without a box (`setElemII`/`ID`/`DI`/`DD`): TypedArraySetElement converts nothing for a
  Number, so no user code runs between the index check and the store. Other receivers, and BigInt arrays (whose
  ToBigInt throws), take the boxed path as before.
- A GET_ELEM with a number key whose value the next few instructions use as a number (constants, register loads,
  operators and an element store, with no label or handler bound among them) is compiled twice. When the receiver is
  a typed array (tested inline; other arrays hold boxed numbers already, so they gain nothing and go straight to the
  slow copy), the fast copy calls `elemNumI`/`elemNumD`, or `elemInt32I`/`elemInt32D` (the ToInt32) when the
  element's first use is a bitwise operator, and continues with the element unboxed. These read a Number element
  within the array's current length; they only check and read, so no user code runs between the length check and the
  read. Otherwise (BigInt types, out-of-range keys) they set `Agent.elemMiss`, which the slow copy clears; the slow
  copy performs the whole [[Get]] once (`getElemI`/`getElemD`) and runs the same instructions on the Object.
  The instructions are picked by simulating them with the analysis's own rules (`TypeAnalysis.stackStep`), and both
  copies end with the analysis's kinds and store the pc at the same line table entries. A stale `elemMiss` can only
  send a read to the slow copy.
- Exception handlers see, for each register, the join of its kinds over the protected range, and an Object stack.
- Constant kinds are part of `JitInput` (blocks share classes, and constants are read at run time), and so are the
  `neonjs.jit.typed`, `neonjs.jit.int32` and `neonjs.jit.elem` settings; `FORMAT` changes whenever the generated code does, since a
  dex-caching definer keys translations by class name.
- A block the analysis gives up on, or whose unboxed code exceeds the JVM method size limit, gets the Object-only code
  (`JvmCompiler.untypedReasons` counts them). `-Dneonjs.jit.typed=false` turns unboxing off,
  `-Dneonjs.jit.int32=false` only INT (integers are then NUM), `-Dneonjs.jit.elem=false` the unboxed element stores
  and reads; `-Dneonjs.jit.dump=DIR` writes every generated class to DIR. These are JVM properties of the host, not
  reachable from scripts.

The approach is Rhino's (its optimizer gives variables proven numeric `double` locals). V8, JavaScriptCore and
SpiderMonkey speculate on profiled types and deoptimize when a guard fails; their JIT bugs typically come from a typer
that proves too much and lets a later phase drop a bounds or type check. Here nothing is dropped: interrupt checks,
`pc` stores, element access paths and every runtime check are the same as in the Object code. V8 and JavaScriptCore
also keep int32s unboxed, doing int arithmetic with overflow and -0 checks that deoptimize; the bugs there come from
range analysis that removes those checks. Here int arithmetic is never done, so there is no such check to remove.

Inlined calls (`jit/Inlining.kt`): in adaptive mode the interpreter records, at each `CALL`, the code block of the JS
function called most (`CodeBlock.callFeedback`, a majority vote). When the caller is compiled, a call whose recorded
callee ran at least 16 times there (`-Dneonjs.jit.inlineMinCount`) and is small and simple enough gets the callee's
body compiled into the caller. A block without feedback (compiled mode records no calls; adaptive mode may compile a
loop before any call) uses the compiler's static targets instead (`CodeBlock.callHintPcs`): a `CALL` whose callee is a
name that a function declaration, or a `var`/`let`/`const` declaration with a function or arrow, binds (the emitter
records the call sites and `ScopeAnalyzer.resolveCallSites` looks the bindings up once the whole source is compiled,
so a function declared after its caller is found too). At most 8 calls per function are inlined, and never further
inside an inlined body. The callee must be an ordinary function (not a generator, a function that awaits or a class constructor)
of at most 96 bytecode ints, with no exception handlers and only instructions from a closed list: none reads the
callee's own frame (`arguments`, `new.target`, the function), creates scopes or closures, or resolves names
dynamically. A parameter with a default value or a pattern is read with `LOAD_ARG`: in an inlined body, the call's
argument itself. `this` is bound when the body is entered (`JitRt.inlineThis`), by the same
`Interpreter.thisFor` that binds it for a call (the closure's lexical `this` for an arrow, the receiver as is in
strict code, the global `this` for `undefined` and `null` in sloppy code, a wrapper object for a primitive there). The
inlined body runs behind a guard: the function called is a `JSClosure` whose code block is that very block
(`CodeBlock.inlineTargets[k]`, an object identity) and whose realm is the caller's; anything else takes the ordinary
call, which is compiled next to it. Nothing is assumed beyond the guard, so nothing deoptimizes. The callee's
registers become JVM locals of the caller (missing arguments are `undefined`, extra ones are evaluated and dropped),
its constants are read from the closure's code block and its variables from the closure's environment, and the kinds
of the arguments flow into its type analysis, so a number argument stays unboxed. `RETURN` stores into a result local
and jumps to the end of the body; when every return gives a number of one kind and the caller uses the result as a
number, the instructions after the call are compiled twice as for `GET_ELEM` above, the fast copy with the result
unboxed. The rules that keep calls the same as before:

- Depth: `JitRt.inlineEnter` records the call in the frame (`Frame.inlined`), and a call made from the body counts it
  against the depth limit with its own (`Frame.inlinedDepth`). The record ends on the way out of the body: by
  `inlineExit`, by `JitRt.catchValue` when the caller catches an exception from it, by `JitRt.leaveCompiled` when the
  exception leaves the caller.
- Stack traces: while the body runs, `Frame.inlineFn1` is the callee and `Frame.inlinePc` its position (compiled code
  stores positions there instead of `Frame.pc`, which stays at the call). `Agent.captureStack` prints the inlined
  call as a frame of its own; errors raised by the body (and messages such as "f is not a function", which quote the
  source) name the callee's code. An exception caught by the caller gets its stack before the frame leaves the body.
- Realms: one code block runs in several realms (a script compiled once, Test262's `createRealm`) and compiled code
  reads globals and intrinsics from the frame's realm, so a closure of the same code from another realm is called.
- Strictness: the helpers that behave differently in strict code (`PUT_PROP`, `PUT_ELEM`, `STORE_GLOBAL`: a failed
  assignment throws) read that of the innermost call the frame records (`JitRt.strict`, `Frame.body`), so a callee of the other strictness (class methods are strict, scripts mostly sloppy) is
  inlined as any other; its `this` is bound by its own strictness.
- Identity: the inlined sites and the callees' own `JitInput`s are part of the caller's `JitInput`, and
  `CodeBlock.inlineTargets` is set before the code is installed through the volatile `compiled` field. A block whose
  code with inlined calls would exceed the JVM method size limit is compiled without them
  (`JvmCompiler.notInlinedReasons`). `-Dneonjs.jit.inline=false` turns inlining off.

V8 (TurboFan), JavaScriptCore (DFG/FTL) and SpiderMonkey (Warp) inline from the same kind of call target feedback,
behind a check of the closure or its code; a failing check deoptimizes, and their inlining bugs come from frame states
rebuilt wrongly on deoptimization, missing stack frames, or the inlined function's `arguments`. Here a failing check
takes the ordinary call compiled next to it, the frame keeps the position of both functions, and callees that read
their own frame (but for `this`) are not inlined.

Background compilation (`jit/JitQueue.kt`): a block due for compilation gets a `JitTask` (`CodeBlock.jitTask`,
set by CAS, so one thread compiles it) and is queued; daemon workers drain whatever is queued (up to a batch) and
hand it to the backend, one batch per backend. A thread that needs the code now (compiled mode) takes a queued task
over or waits for the worker compiling it. The generator reads only immutable code block fields, so it runs on any
thread; the code is published through the volatile `compiled` field before the task is detached. Closing a context
withdraws its queued tasks.

`Jit.prepare` implements tiering: `INTERPRETER` never compiles, `COMPILED` compiles before the first call (the
caller waits for its block only, then queues the blocks it defines), `ADAPTIVE` queues a block after `jitThreshold`
calls and keeps interpreting it until its code is installed. Compiled code and interpreted code share frames and are
interchangeable at call boundaries, and at loop headers:

On-stack replacement (`Jit.loop`, `Jit.osr`): every 4096 back-edges of an interpreted loop (`Jit.LOOP_CHECK`, also the
period of the interrupt checks), `Jit.loop` credits 64 calls toward the block's threshold and, in adaptive mode, queues
the block once it is due, without waiting for its next call. So does every 64K of code gone over in loops
(`Jit.LOOP_WORK`: the lengths of the backward jumps, counted from one activation to the next, `CodeUnit.loopWork`): a turn
of a loop a thousand statements long takes as long as hundreds of turns of a small one, and a loop of fewer than 4096
iterations a call was never seen before. Once its code is installed, a backward `JUMP`,
`JUMP_IF_TRUE` or `JUMP_IF_FALSE` with an empty operand stack continues the frame in it: `run` leaves its exception
dispatch first (compiled code runs the handlers of what it throws, and its exceptions leave through
`JitRt.leaveCompiled`), then calls the code with the interpreted frame. Generated code recognizes such a frame by its
slots (`Frame.isCompiled` is false), loads the registers from them and jumps to the loop header in `Frame.pc`; a header
whose stack the analysis does not have empty gets `JitRt.NO_OSR` back before anything happens, and the interpreter
goes on. Every class of a block with a backward jump has this dispatch, typed or not, since the interpreter tries all
of them. Only functions and classic scripts (`CodeBlock.SCRIPT`) are compiled from a loop: eval code and module bodies
stay interpreted, as before. `-Dneonjs.jit.osrStress` enters every loop after its first iteration (compiling on the
calling thread) to test this; interrupt checks then run at every back-edge, so statement limits run out sooner.

Deoptimization (`jit/Deopt.kt`): compiled code can also leave an activation to the interpreter midway, at an exit, with
the interpreter state of every frame live there (`Deopt.resume`; docs/OPTIMIZING_TIER.md has the protocol). The
frame becomes interpreted in place (`Frame.slots` is replaced, its identity kept); a call compiled inlined that is live
at the exit gets a frame of its own and completes first (`Frame.deoptCall`, which `Interpreter.run` finishes before
anything else, so a chain of them unwinds innermost first with each frame on the agent's frame chain), its result
pushed on the caller's stack, or its exception thrown in the caller at the `CALL` through the caller's handlers
(`Frame.pendingThrow`, thrown before anything else, as an `await` rejection is). Code entered by on-stack replacement returns
`JitRt.DEOPTED` instead of running the interpreter itself, and the interpreter that entered it continues the frame. The
exit's call lies outside every exception range of the compiled method. Nothing in T1 deoptimizes, but with
`-Dneonjs.jit.deoptStress=N` (part of the class identity) its code gets exits at its start, its loop headers, the start
and loop headers of the bodies it inlines and after each inlined call, and takes one in N of those it reaches
(pseudo-randomly, per agent): that runs Test262 through the runtime. Such an exit boxes what the type analysis has at
that instruction: unboxed registers whose kind there is a number, and every stack value; a register held as a `double`
or `int` without a number in it there is passed as `undefined`, since no load reads it before a store (every load of
such a register sees a number on every path) and registers are invisible outside the function.

Optimizing tier (`jit/opt/`: docs/OPTIMIZING_TIER.md). `IrBuilder` turns a code block into a control
flow graph in SSA form (`Ir.kt`): registers and operand stack slots become values, with a phi for each of them at every
merge, then phis merging one value are replaced by it and unused ones dropped; `Kinds` gives every value the kind
T1's type analysis would, by the same rules; `IrVerifier` checks terminators, predecessors and dominance. `IrCodegen`
gives each value used a JVM local of its kind and copies phi inputs at the end of each predecessor (loaded, then
stored: a parallel copy), so the JVM operand stack is empty at every block boundary, and emits T1's code for each
instruction (`JvmEmitter`); its on-stack replacement entries load each register into the local of the value it holds
at the loop header. Blocks with exception handlers or instructions the IR does not have yet keep their baseline.
Calls that feedback or static targets name, and `Inlining.eligible` accepts, have the callee's body built in place,
up to three levels deep (small ones six), behind a guard (the closure's code block and realm) that exits before the `CALL` when it
fails. An exit (`FrameState` on the instruction) is a private method of the generated class (a `T2Code`) that boxes
the interpreter's state, with a `Deopt.Inlined` per call inlined around it, and calls `Deopt.resume`; past 16 exits,
or 4 of one speculation, the block's baseline runs again while the block is compiled again without the speculations that
failed, three times at most (`CodeBlock.t2Off` then), or with them made on the shapes the caches hold now, where the program
changed a prototype or declared a global for good (`Grounds`), or with a check asked in its place that had moved before a
loop which did not get to it (`Inst.early`). The inlined calls the code is in are one number in the frame
(`Frame.inlined`: which of the block's `InlinePlace`s, and how deep) and a closure for each level. The tier is on by
default (`optimizingTier(false)` of the engine's builder and `-Dneonjs.jit.tier2=false` turn it off); without it, it still
makes the compiled code of generators and async functions. `-Dneonjs.jit.t2Stress` compiles every block right after its baseline is
installed and installs the result over it (`Jit.install`); Test262 passes that way in every mode, with
`-Dneonjs.jit.deoptStress` too.

Contracts for other code generators (an optimizing tier with its own IR, or front ends other than JS bytecode). The
present generator follows them, and so must anything added next to it:

- Entry: `CompiledCode.run(Frame)` starts a block at its beginning given a frame made for compiled code, and continues
  it at a loop header given an interpreted frame (registers in `Frame.slots`, an empty operand stack; environment,
  `this`, arguments and realm in the frame), returning the frame's result, `Interpreter.TAIL` for a tail call, or
  `JitRt.NO_OSR` where it has no entry. A generator chooses which headers it supports. A block's first code
  (`CodeBlock.baseline`, T1's) is never replaced; the code new activations run (`CodeBlock.compiled`) may change to a
  later version and back (`Jit.install`, `Jit.revert`). Frames do not keep their code: since every version runs both
  kinds of frame, a reader of `compiled` gets a version that works whichever it gets, and an activation keeps running
  the one it started with.
- Input: the generator reads a code block only through `JitInput`, whose identity names the class. Call feedback
  (`CodeBlock.callFeedback`) and the compiler's static call targets (`CodeBlock.callHintPcs`) are hints for any tier;
  code that uses one checks it where it runs.
- Semantics: an instruction's meaning lives in the runtime (`runtime/`, `vm/Rt`, the `JitRt` helpers), shared by every
  tier; where a tier does a step itself, it shares the definition (`Interpreter.thisFor`, `PropCache` entries).
- Speculation: T1 and other front ends' code generators do not speculate: kinds come from what instructions produce,
  and a guard falls back to the generic code compiled next to it. The optimizing tier (T2, `docs/OPTIMIZING_TIER.md`)
  speculates on profiles and deoptimizes to the interpreter when a guard fails, under the rules that document sets:
  eager exits only, every assumption guarded at its use, a complete interpreter state at every exit, and T1 as the code
  a block returns to.
- TypeScript: types are erased with the syntax and never become kinds, since any value can arrive at run time; TS code
  gets the bytecode its JavaScript would get.
- WebAssembly: functions typed by validation would not go through the code block pipeline (`JitInput`, `TypeAnalysis`,
  `JvmCompiler`, `CompiledCode`, which are about JS frames), but share what turns classes into code: `CodeDefiner`
  (hidden classes on the JVM, dex on Android) and an identity cache like `CodeCache`.

## Object model (`runtime/`)

- **Values**: `Undefined`, `Null`, `Boolean`, `Double` (all numbers), `String`/`Rope` (`CharSequence`),
  `JSBigInt`, `JSSymbol`, `JSObject`. Internal sentinels: `Uninitialized` (TDZ), `Hole`, `NotFound`.
- **BigInts**: a `JSBigInt` holds a long, a magnitude of 64 bits and a sign, or up to 16 ints (32 on Android), with its own
  arithmetic; beyond that a `java.math.BigInteger`. `BigInts` charges what operations of the last kind will take. On older
  Androids a BigInteger is a number in native memory, whatever its size, and about a microsecond to make. Hosts give and
  get `BigInteger`s.
- **Strings that grow**: a concatenation of some length is a `Rope`, flattened when its characters are asked for. One that
  short strings were appended to several times in a row goes on in a buffer its versions share, each the start of it; only
  the longest appends in place, and only on the thread that made the buffer. A string that leaves its context (a
  `NeonValue`, a structured clone) is flat.
- **Numbers as decimals** are written and read by `Decimals`: the shortest digits that read back as the number (which
  `Double.toString` gives since JDK 19, and not on Android), and the nearest number to a literal, with the platform's
  `parseDouble` for the few the 128-bit product does not decide.
- **Property keys**: `Int` for array indices ≤ `Int.MAX_VALUE`, otherwise `String`; or `JSSymbol` (`PK`).
- **`JSObject`** implements the ordinary internal methods; exotic objects override them and must set `special`
  bits (`EXOTIC_OWN`, `SPECIAL_GET/SET/HAS`) so generic algorithms and caches treat them correctly.
- **`PropertyMap`** stores properties in insertion order. It is `JSObject`'s superclass: an object is its own map, of a
  `Shape`, the values of its first four properties (`s0` to `s3`) and an array of the others' (`more`), so an object of up
  to four properties is one allocation. The keys, flags, hashes and index are the shape's (`Shape.layout`, a `Layout`:
  linear search for small maps, an open-addressing index beyond 8 entries). An object without properties has no map:
  `shape` is null then, and so is `JSObject.props`, which is the object itself otherwise.

### Shapes and inline caches

Every map carries a `Shape` token. Shared shapes form transition trees rooted per *(prototype object,
Java class)*; appending a property follows a transition. Any other structural change — delete, attribute change,
compaction, prototype change that cannot be replayed — gives the map a fresh unique token. Hence two maps with the
same cacheable shape have the same keys, slots, attributes, prototype and class.

So a map owns its values only, and what its entries are is the shape's. The shapes of a transition tree share `Layout`s
too: a shape's entries are its layout's first `size` ones, the first shape made from another goes on in the other's
layout, and the next ones copy it. Any change that is not an addition along a transition gives the map a shape and a
layout of its own first (`PropertyMap.own`). A value is written before the shape that has it, so that an object is never
seen with a property that has no value. `PropertyMapTest` changes objects at random against a model.

`PropCache` (property sites) caches own data/accessor hits, prototype-chain hits (validated by the shapes of every
object on the chain), absent properties, existing-slot stores, add-property transitions and prototype setters, up
to 4 receiver shapes per site. A string primitive is a receiver too (`PropCache.getString`): its entries have the
realm's `stringShape` (no own named property but `length`) and a chain from String.prototype, whose named keys are
ordinary (`JSStringObject.icSafeKey`), and a getter gets the primitive as `this`; `s.charCodeAt` looked the method up
by key each time before. `GlobalCache` caches global lexical bindings by index and global-object properties
by shape. Cache entries are immutable and published with a single field write because code blocks (and so sites)
are shared by contexts running on different threads; shapes belong to one context, so entries never hit across
contexts. Objects with exotic `[[Get]]`/`[[Set]]` use `Shape.UNCACHEABLE`.

**Invariant:** never write what a `Layout` holds directly (it is shared) — use `add`, `setFlags`, `removeAt`
(`JSObject.defineOwn`, `defineOwnProperty`...). Writing an existing data slot (`put(i, v)`) is fine; reading a value
goes through `at(i)`, since a slot may hold a `NumberCell`: a number property that the optimizing tier's code writes
again and again is changed in place there instead of being boxed each time. A cell belongs to one slot and never leaves
the map: `at` gives the number and puts its box back, a copied map gets boxes. Only the tier's code makes cells.
`PropertyMap.cells` says whether a map ever had one, which is all other maps' reads test. `Object.values` and `entries`
read the slots and leave the cells where they are: compiled code that holds one takes them to write nothing.

A cacheable shape keeps the enumerable string keys of its objects and their slots (`EnumCache`), which `for-in`,
`Object.keys`, `values` and `entries` and `JSON.stringify` read (each key's text in JSON with it), and the shape its
objects have frozen (`Shape.frozen`).

## Environments

`DeclEnv` (slots described by a `ScopeInfo`, plus an `extension` map for sloppy-eval variables), `ObjectEnv`
(`with`), `GlobalEnv` (lexical declarations + global object). Dynamic resolution goes through `Names`; `NameRef`
gives reference semantics for assignments that must resolve before evaluating the right-hand side.

## Agent, realm, jobs

An `Agent` (one per `NeonContext`, thread-local while entered) holds the job queue, the current realm, the frame
stack used for stack traces, and all limits (deadline, instruction budget, depth, allocation budget). A `Realm`
holds the intrinsics and the global environment; `$262.createRealm` and `ShadowRealm` create more realms in the same
agent (a ShadowRealm gets fresh built-ins only, shares the module loader but not host-defined modules).

**Builtin functions** are made when they are first read. A realm has some nine hundred, of which a program reads a few
tens. Its objects (`BuiltinObject`) hold a `NativeDef` for each instead, in their `Layout`, and `PropertyMap.LAZY` in the
slot, which `at` replaces by the function. While a realm is set up (`Realm.settingUp`) its objects have no shape for each
property added; at the end each gets the layout of an equal object of another realm, where there is one
(`Layout.common`): the same keys, flags and definitions. Definitions are equal where their Kotlin captures nothing (on
ART, where a lambda is a new object each time, by its class: `NativeDef.same`), so what tells one builtin from the next, a
name or a type, is in static lists (`NativeDefs`). Changing such an object gives it a layout of its own first, as any
other. The functions of Array.prototype are made at once: it is an array, and `JSArray` stays final for ART. A context
keeps 52 KB on HotSpot and 49 KB on ART, 223 and 199 KB when all were made at its start; one with the web APIs 119 and
105 KB, 324 and 284 KB before.

**External jobs.** Work completing on other threads — host `CompletionStage`s handed to JS, timers, Atomics.waitAsync
wake-ups, `$262.agent` reports — never runs guest code there: the other thread posts a job
(`Agent.postExternalJob`) to the agent's external queue. `runJobs` is a run of event-loop turns: it empties the job
queue (a microtask checkpoint), then takes the external jobs one at a time as tasks, each followed by a checkpoint.
While such work is outstanding it is registered as an `ExternalSource`, so an event loop (`NeonContext.runEventLoop`,
`NeonValue.await`) knows to wait; `closeExternal` (context close) cancels every source. Blocking waits check only
the interrupt flag and the deadline (`checkWaitLimits`), not the instruction budget.

`NeonContext` waits for a post (`waitForExternal`) without the context lock when it waits at the top of a call (no
JS frames of the thread live), so other threads can enter meanwhile; their entries start limits of their own, so
the waiting thread restores its limits (`saveLimits`), its current realm and its depth afterwards, and an interrupt
counter (`interruptCount`) shows it requests a later `startLimits` cleared. With `limitsPerTask`, `runJobs` restarts
the limits before each task (`restartLimits`, keeping a requested interrupt) and waits count against none of them.
With an `Agent.uncaught` sink, a job's exception goes to the sink instead of ending `runJobs`, and promises
rejected without a handler (`trackRejection`, HostPromiseRejectionTracker) are reported at the end of each
checkpoint.

## Modules (`vm/Modules.kt`)

Cyclic module records implement Link, Evaluate (with top-level-await ordering), ResolveExport and namespaces;
imports are live bindings (`ImportRef`). Synthetic modules back JSON modules and host-defined modules
(`NeonContext.defineModule`). Loading goes through a `ModuleLoader` (host-provided `NeonModuleLoader`).

## Built-ins

Defined with a small DSL in `builtins/Builtins.kt` (`method`, `getter`, `accessor`, `makeCtor`...). The RegExp engine
(`regexp/`) is a port of the quickjs-ng design: parser → bytecode → backtracking matcher with an explicit stack,
interrupt checks, and fast paths for the common `exec`/`test`/`replace`/`split` cases. Unicode data
(`unicode/UnicodeData.kt`) is generated by `neonjs-core/tools/gen_unicode.py` from the Unicode Character Database.
A regexp whose flags, `exec` and Symbol methods are the intrinsic ones (`RegExpBuiltins.pristine`: no own property but
`lastIndex`, the flag getters and methods of RegExp.prototype unchanged) has its flags taken from its program, and the
String methods call its Symbol methods directly; the `flags` getter alone made nine property reads and eight calls per
`replace`. Redefining a getter changes its `Accessor` in place, without a new shape, so the check compares the getters
each time, not only the prototype's shape. `test` needs `exec` unchanged and no more (`plainExec`). Exec results get `index`, `input` and `groups` from one shared layout.
`split` by such a regexp, whose species is %RegExp%, makes no splitter regexp: the splitter would be unreachable
and made by reading intrinsics only, so the regexp's own program searches for it.

A search skips the positions no match can start at: `RegExpProgram` works out, once, the first character, the first
set, or the set of characters any path of the pattern starts with (assertions taken as passed; none where a path
consumes nothing). A program tried a thousand times (`RegExpProgram.heat`) is compiled to a JVM method by `RegExpJit`,
on the thread that makes host invokers: the interpreter's loop (`RegExpMatcher.run`) unrolled over the program, on the
matcher's own captures and stack, so choice points, undo records, interrupt checks and the stack's limit are the
interpreter's. A greedy loop over one character set makes no choice points where what follows cannot match a character
of the set, or cannot fail (`RegExpJit.exclusive`): each would fail at once, or never be needed. Rare instructions
(back references, class strings, the end of a lookaround) call the matcher. Programs over 4,000 ints or whose method
the platform's JIT would not compile stay interpreted, and so does everything in the interpreter's execution mode.
`-Dneonjs.regexp.jitThreshold=0` compiles each program before its first match (tests), `-Dneonjs.regexp.jit=false` none.

A pattern that matches one character of a set and captures nothing (`/[A-Za-z_]/`, `/\d/`: `RegExpProgram.single`) is
looked for by `test` without a matcher. The optimizing tier calls `test` of a literal that nothing else sees, neither
global nor sticky, without its object (`IrBuilder.literalTests`, `HeldRegExp`): `test` is read of the prototype the realm's
literals have, `exec` is compared as above, and an exit in between makes the object. `/[A-Za-z0-9_]/.test(s[i])` took 51 ns on
HotSpot and 209 on ART, 15 and 44 now; `/^[a-z]+$/.test(word)` 47 and 196, 25 and 79 now.

Whether the arrays of a realm do as they were made to is asked at each `for...of`, destructuring, spread, `slice`,
`concat` and push past the end: Array.prototype's `Symbol.iterator` and `constructor`, the iterator's `next`, `return`
nowhere among its prototypes, Array's species, no `Symbol.isConcatSpreadable`, no element in a prototype. The answer is one
bit of Array.prototype (`PlainArrays`, `JSObject.INTACT`), found out once. The five objects it depends on are watched
(`PropertyMap.watch`) from when the realm is set up: they have shapes of their own, no cache holds a write of theirs, and any change of their properties
takes the bit back, a getter's change in place too; the next question finds out again. Elements of Array.prototype
itself are looked at each time. Before, each question compared the shapes and values of up to five objects, a fifth of the
time of a program that joins small arrays on ART.

The species of a typed array is found in the same way (`TypedArrayBuiltins.defaultSpecies`): with the shapes of its type's
prototype and constructor and of %TypedArray% as they were, the values of `constructor` and the getter of
`Symbol.species` are compared each time, and `subarray`, `slice` and the others make their result without a call.

Maps and Sets (`OrderedTable`) keep their entries in arrays in the order added, chained by index within a bucket, with
each key's hash; a deleted entry is a tombstone until half are, when a compaction moves the others over them. The table
knows of no iterator: entries are numbered in the order added, an iterator keeps the number of the last one it gave, and
after a compaction finds its place by it. So `map.keys().next().value`, the oldest key of a cache, costs no more than the
iterator, however many were dropped half way. From the first chain of more than 64 on, keys go by a hash of the
process's seed, as in `PropertyMap`: keys of one hash are easy to make.

A `PromiseCapability` of the realm's own Promise constructor starts without its resolving functions and settles its
promise itself, as a call of them would; they are made, once, where a program can see them (`withResolvers`, `race`, a
thenable's `then`).

The array methods that call back (`map`, `filter`, `forEach`, `some`, `every`, `reduce`) read an element of a dense
`JSArray` directly and add elements to a result array without a property descriptor (`JSArray.createIndexFast`), the
other cases taking the specification's steps. The checks are made for each element, on the array's state at that
moment, and nothing about either array (length, storage, extensibility) is kept across a callback, which may freeze
the result array (reachable through `Symbol.species`), make it sparse, delete elements of the source or put getters
on `Array.prototype`. Fast paths in other engines have broken exactly there, by trusting a length or an element store
read before the callback.

for-of over an array iterator whose `next` is the intrinsic one steps it without its result object
(`Iteration.stepValue` → `ArrayBuiltins.step`): the object would be fresh, so reading its `done` and `value` is
unobservable. The iterator record keeps the `next` read when the loop started, as the specification has it. The same
holds of generators, strings, Maps and Sets (`Iteration.builtinStep`); results that are made come from one layout.
An array iterated by the original iterator (made without a lookup, `Iteration.getIterator`) has its record name the
array, and the steps of for-of and of destructuring read its dense element in place (`Iteration.stepInLoop`): the loops
of interpreted and compiled code check the limits at their back edges, so no call is counted there.

## Interop (`interop/`)

`HostBridge` converts values in both directions and selects overloads by conversion cost, breaking ties by
specificity and then by a fixed order, never by the order reflection lists methods in (it differs between HotSpot and
ART). A `long` becomes a number up to 2^53 - 1 in magnitude and a BigInt beyond, and a BigInt going to an `Object`
parameter becomes a `Long` when it fits in 64 bits, so 64-bit values round-trip exactly (Rhino and GraalJS keep an
exact long inside a JS number; NeonJS numbers are only doubles). `HostClassInfo` is the reflective view of a
class under a `HostAccess` policy, cached in the policy (fields, methods, bean
properties, constructors, nested classes, functional method). Members are what Java code outside the class's package
can call: a member is reached only through a type JS may use itself, so an object of a class it may not use (not
public, in a denied package such as the `sun.*` stream `URL.openStream` returns, or rejected by the class filter)
gets the methods of its supertypes it may use, called through them as in Rhino (`publicVersion`, `usableVersion`),
while objects of classes denied by name (a `Thread`, a `ClassLoader`, the engine's contexts) and their subclasses stay
opaque; and the
bridges through which a method is called by its name are members (javac's for methods inherited from a non-public
class, Kotlin's for the Java names of mapped types), while covariant and generic bridges are not. `HostObject` and
`HostClassObject` are exotic objects exposing them. An array-like `HostObject` (a Java array or `List` under array or
list access) is a foreign array as in GraalJS:
- `Array.prototype` is its prototype, and `Ops.isArray` is true of it (`JSObject.FOREIGN_ARRAY`).
- `Array.prototype`'s methods that change the length hand their work to `ForeignArray.spliceElements`. A `List`
  changes in one step, and a fixed length fails before any element changes.

A Java `Map` under map access is a foreign hash map in the same way:
- `Map.prototype` is its prototype (`JSObject.FOREIGN_MAP`).
- `Map.prototype`'s methods reach its entries through `ForeignMap`. Iteration runs over a snapshot of the keys,
  skipping removed ones.

The buffer a typed array's constructor makes for elements of more than a byte holds them as a `double[]`, `float[]`,
`int[]`, `short[]` or, of BigInts, `long[]` (`JSArrayBuffer.store`): ART has no fast view of a `byte[]`. Whatever needs the bytes (`data`:
another view, DataView, Atomics, the host, a transfer) turns them into a `byte[]` once, for good. Shared, resizable and
immutable buffers are bytes from the start.

A host `ByteBuffer` under buffer access is a `ForeignBuffer`: the TypedArray and DataView constructors take the
ArrayBuffer it gives (`ArrayBufferBuiltins.overHostBuffer`). That ArrayBuffer shares a writable heap buffer's array
and copies anything else, since `JSArrayBuffer.data` is a byte array that the JIT reads directly. `HostBridge.cost`
and `toHost` run the policy's `TargetMapping`s around NeonJS's own conversions (`defaultCost`, `convert`); overloads
with mapped parameter types remember no choice. `new Date` reads a host date-time's instant through `ForeignDate`. One that names an instant (`Instant`,
`ZonedDateTime`, `OffsetDateTime`, `java.util.Date`) is also a foreign date: `Date.prototype` is its prototype
(`JSObject.FOREIGN_DATE`), and the getters read it through `DateBuiltins.thisTime`. A host function has
`Function.prototype`; `prototypeFor` in HostObjects.kt picks the prototype: array, Map, date, function, object. A HostError keeps its exception under a symbol of
the bridge (`HostBridge.hostCauseOf`); a host class's `Symbol.hasInstance` looks there too.

Interface implementations are `java.lang.reflect.Proxy`s whose
handler (`JSImplementation`) turns back into the JS object when the proxy returns to its context; `Java.extend`
generates subclasses with ASM (`Adapters.kt`), each in its own class loader. All host→JS re-entry (callbacks,
proxies, adapters, `List`/`Map` views) goes through the context's `ContextGate`, which takes the context lock.
`CompletionStage`s become promises settled by external jobs, and promises passed as
`CompletableFuture`/`CompletionStage`/`Future` become futures completed by promise reactions; JS
`Date`/`Temporal.Instant` convert to `java.time` types.

What a call needs is computed once per context, in the bridge, since reflection copies arrays on every call and ART
parses generic signatures and compares Methods in native code:
- a `Sig` per method or constructor (parameter types, return type, generic types where conversions use them), found
  by identity for the members of `HostClassInfo`s and by equality for the interface methods proxies run (ART hands a
  proxy a new `Method` for every call);
- per overload list, `Overloads`: the Sigs and up to 8 choices remembered by the kinds of the arguments (a 4-bit code
  per argument of what `cost` looks at), except for enum parameters and arguments that are host objects or proxies;
- the JS objects of host classes, and the wrappers of host objects in a weak identity map (never the host's
  `equals`/`hashCode`);
- the views of `Java.extend` adapter classes, which would otherwise keep them loaded beyond their context.

A property site keeps the member its key names in a host object's class (`PropSite.aux`, read by `HostObject.getAt`
where the property cache misses, as it always does for host objects): a field, methods or a bean getter, the same
for every instance of the class under the policy. Reading `list.size` then skips the name lookups in the class's
tables, and a host object keeps its bound methods by index (`HostClassInfo.methodIndex`). On ART a host method call
took 10-20% less.

## Optional modules and extensions

- **`neonjs-lint`** is a linter: the parser's recovery mode, the compiler's scope analysis and rules for mistakes that
  are valid code, behind `NeonLint.lint` (no engine needed). `EngineGlobals` lists the globals of each engine
  configuration. A host's own rules read the tree through `@LintTreeApi`. See docs/LINT.md.

- **`neonjs-intl`** implements ECMA-402 on ICU4J. Core only defines the `IntlProvider` SPI (found with
  `ServiceLoader`); the provider is installed last in `Builtins.install`, so it can replace the locale-sensitive
  methods of Date, Number, BigInt, String, Array and %TypedArray%. ICU is loaded lazily on first use; non-thread-safe
  ICU objects belong to one Intl object, and shared caches hold immutable values only.
- **`ext/`**: the console (`ConsoleBuiltins`, formatting by `Inspector`, which never runs guest code, unless an
  engine module sets a realm `Formatter`, as neonjs-node does with Node's util) and the opt-in web globals. `WebGlobals` installs them per realm: timers (`Timers`, on one shared daemon scheduler that only posts
  external jobs; other APIs schedule tasks through it within the same `maxTimers` limit), `structuredClone`,
  `DOMException` and `QuotaExceededError`, base64, text codecs, and one file per API family: `Events` (Event,
  EventTarget, event handler attributes, MessageEvent, CloseEvent, ErrorEvent), `Abort`, `Performance`, `Crypto`,
  `Blob` (Blob, File), `FormData` (with multipart encoding and parsing), `Headers` (with the request guard), `Fetch`
  (Request, Response, and fetch's redirects and aborts), `WebSockets` (the WebSocket interface), `Url` (URL,
  URLSearchParams). `fetch` and `WebSocket` exist once an engine module gives the realm transports through
  `WebNetwork` (an SPI: one HTTP exchange; a WebSocket connection and its events), which call back from any thread:
  each fetch in flight and each open socket is an external source of the agent, and every report is posted as a job. `WebIdl` holds what WebIDL's ECMAScript binding requires of all of them:
  `WebInterface` defines an interface (interface object, prototype, enumerable operations and attributes, constants,
  promise operations that reject instead of throwing, pair iterators) and `Idl` converts arguments (USVString,
  ByteString, dictionaries, records, sequences, callbacks, ConvertToInt, BufferSource). Domains go through
  `unicode/Idna` (UTS #46 ToASCII, Punycode) on tables generated by `tools/gen_idna.py`.

- **`neonjs-net`** is a `NeonExtension` giving each realm `WebNetwork` transports over one OkHttp client per
  extension, derived from the host's with the policy (`NetOptions`): `PolicySocketFactory` makes sockets that check the
  address before connecting (`AddressRules`), redirects, cache, cookies and proxies are off. `OkHttpFetch` checks the
  host patterns and the per-context limits, and reads bodies up to their limit; `OkHttpWebSockets` makes the HTTP/1.1
  upgrade with OkHttp and then reads and writes RFC 6455 frames itself (its own size limit, no extensions, a reader
  thread per connection and a write queue). It also defines the `undici` and `ws` modules over the globals.

- **`neonjs-node`** is a `NeonExtension`: `NodeExtension.install` makes a `NodeRuntime` per realm, which registers
  the `node:` modules as built-ins (`Modules.defineBuiltin`, created on first import or `require`), defines
  `require`, `global`, the lazy `Buffer`, `Error.captureStackTrace` (`ErrorStack`) and Node's timers as the global
  ones, and chains an `uncaughtInterceptor` so that `process`'s listeners see what jobs leave uncaught. The modules are
  CommonJS files in `lib/` (resources; `/` in a name as `_`), compiled once per engine by `NodeLib` in a wrapper of
  `(exports, require, module, binding[, primordials][, process])`: `primordials` (Node's generator, run on first use)
  and `process` are given to the files that use them, except to those node:process itself loads. Their `require`
  also resolves `internal/...`, the libraries' own modules (cycles give what has loaded so far). `binding` is the
  Kotlin side: `Binding` (process, timers, IDNA, EventTarget listeners), `BufferBinding` and `Codecs` (Buffer's
  encodings, fills and searches over views JS allocated), `StringDecoderBinding` (a port of Node's native decoder),
  `Types` (internal slots, promise/proxy details, iterator previews, for `util.types` and `inspect`),
  `CryptoBinding` (MessageDigest, Mac) and `ZlibBinding` (Node's zlib handle over java.util.zip: a stream that each
  write advances from a slice of input into a slice of output JS allocated). Node's own files are made by
  `tools/port_node.py` from Node's sources with the replacements in `tools/ports/`, the coded errors by
  `tools/gen_errors.py` from Node's `lib/internal/errors.js`; `process`, `timers`, `buffer`, `os`, `crypto` and the
  unavailable modules are NeonJS's own, and so are the small `internal/...` modules that give Node's files the web
  globals or the engine (`internal/zlib`, `internal/blob`, `internal/abort_controller`...).

## Testing

During development, `tools/check.sh` runs the quick checks, compares the code the JIT generates with another
commit's, or runs everything before a large pull request (docs/TESTING.md).

- `neonjs-core` unit tests: public API, interop, sandbox/security, inline-cache invalidation, console, language
  corner cases, proposals (decorators, ShadowRealm, deferred imports), web globals, method sizes; inlined calls
  (`InliningTest`: each case interpreted and in adaptive mode with calls inlined, stack traces and limits included);
  the event loop used by several threads (`EventLoopTest`: other threads entering while a loop waits, interrupts,
  each thread's limits, loops ending in any order, uncaught errors).
  Interop: `InteropContractTest` states the host interop rules value by value (what host values become, which
  objects are functions, overload choice); `HostMemberSweepTest` checks, over common JDK, Kotlin and fixture classes
  (Java fixtures in `src/test/java`), that every public method Java code could call is a JS member and that calling
  one fails only in the method, with the expected names taken from the running JVM's reflection; `AndroidCheck`
  repeats the essentials on ART; `SecurityTest` lists the compiled classes of the engine package, each of which must
  be denied or declared harmless.
- `neonjs-intl` unit tests: Intl basics, default locale and host-locale hiding, input caps, threads, method sizes.
- The parser's recovery mode, in neonjs-core:
  - `RecoveryTest` covers its cases;
  - `TolerantProbeTest` reads all of Test262 with it;
  - `MutationTest` reads mutants of Test262's and Node.js's code.
- The linter: neonjs-lint's `LintTest` (each rule), `EngineGlobalsTest`, `Test262LintTest` and `LintBenchTest`.
- The parser's own checks: `ParseBaseline` and `ParseBench` in neonjs-test262 (docs/TESTING.md).
- `neonjs-test262`: the Test262 runner, the mutation fuzzer `FuzzKt` (see the README), and `WptKt`, which runs
  web-platform-tests' `.any.js` tests as WPT's server runs them in a worker (testharness.js in its shell
  environment, all scripts one task, then the event loop until the harness completes; to idlharness.js the global
  object looks like a dedicated worker's). The directories it needs are in `wpt-paths.txt`, the failures CI expects
  in `wpt-known-failures.txt`, one commented section per directory. Fuzzer findings become
  regression tests (`SecurityTest.fuzzerRegressions`, `builtinLoopsOverHugeArrayLikesAreInterruptible`).
- `bench/`: micro-benchmarks (`basic.js`, `props.js`), run with the CLI in each execution mode; host interop
  calls are timed by `InteropBench` in `neonjs-test262`, on the JVM and on devices (the CLI has no `Java` global).
