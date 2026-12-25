# NeonJS security model

NeonJS is designed so that a host can run scripts it does not trust. This document states what the sandbox
guarantees, how, and where the host remains responsible.

## Threat model

Scripts may be malicious: they may try to exhaust CPU, memory or stack, escape to the host (reflection, class
loading, file/process access), interfere with other contexts, observe host internals, or prevent their own
termination. The host's Java code and the classes it chooses to expose are trusted.

## Guarantees

**Isolation.** Each `NeonContext` has its own realm, intrinsics, globals, job queue and object graph. Shapes and
inline caches never carry state between contexts (see ARCHITECTURE.md). Compiled scripts can be shared between
contexts because code blocks are immutable apart from caches that are validated per context.

**Termination.** With a `SandboxPolicy` the engine enforces, per top-level evaluation (including the promise jobs
it triggers; with `limitsPerTask`, the time, instruction and allocation limits per event-loop task instead, waits
uncounted):

| Limit | Policy | Enforcement points |
|---|---|---|
| wall-clock time | `maxExecutionTime` | loop back-edges, calls, job dispatch, RegExp matcher, long built-in loops (including generic array methods over array-likes with lengths up to 2^53 - 1), `Atomics.wait`, event-loop waits |
| instruction budget | `maxStatements` | same as above |
| call depth | `maxCallDepth` | every JS call (proper tail calls do not grow the depth but remain interruptible) |
| string length | `maxStringLength` | every string a built-in or concatenation makes (a catchable `RangeError`, see below) |
| allocated bytes | `maxAllocatedBytes` | sampled with the time checks; large allocations (buffers, Java arrays, long strings) are charged before they happen; so is a host `List` padded through its `length`, which is also checked every 1,024 elements |
| host interrupt | `NeonContext.interrupt()` | same as time; also ends an event loop waiting in the context |

Termination exceptions are not JS exceptions: `catch`, `finally` and promise reactions cannot intercept them. The
string-length limit is the exception: like the fixed limit of V8 and GraalJS it is a `RangeError` ("Invalid string
length"), which the script may catch; the string is never made, and memory stays bounded by the allocation limit.
Concatenation and the joining of strings check it from 65,536 characters, so a smaller limit bounds the strings
those make only from there.
Exceeded limits are sticky for the rest of the evaluation, so the condition is raised again at the next check even
if host code swallowed the exception. Every entry into a context from the host (`eval`, a call through a
`NeonValue`, a callback proxy invoked by a host thread) starts a fresh limit window. A call that ends with a limit's
exception or an interrupt drops what the stopped script left pending (its queued jobs, timers, `Atomics.waitAsync`
waiters and scheduled tasks), so that it does not go on in the next call with a new window;
`cancelPendingOnTermination(false)` keeps them, as a browser keeps a page's timers.

**Host access.** Nothing of the host is visible unless the host puts it there (`ctx[...]`, `exposeClass`,
`defineModule`, `setFunction`) or enables the `Java` global or the package globals (`exposeJavaPackages`: `java.x.Y`
resolves only where `Java.type` would load it). `HostAccess` decides what is visible on those objects:

- `NONE`: host objects are opaque: no members, not callable, not array-like.
- `EXPLICIT`: only members annotated with `@HostExport` (or members of annotated classes).
- `ALL`: all public members, and the contents of Java arrays, `List`s, `Map`s, `Iterable`s and `Iterator`s (elements
  by index, `Map` entries as properties, iteration; written through as well).

The contents are views a level other than `ALL` shows only where the embedder enables them
(`HostAccess.Builder.allowArrayAccess`, `allowListAccess`, `allowMapAccess`, `allowIterableAccess`), as GraalVM's
presets do; an enabled view shows the contents of collections even under `NONE`, whose members stay hidden. No view
applies to an instance of a class denied by name. A `List` view lets scripts change the List's length as well
(`push`, `splice`, `length = 0`), as in GraalJS, even where its methods are hidden; a Java array's length is fixed.
A `Map` view is a JS Map: through `Map.prototype`'s methods scripts reach entries of any key type, not only the
string-keyed ones that are properties.

`allowBufferAccess` (on under `ALL`) shares memory between JS and the host, both ways:
- A heap `ByteBuffer` a script makes a typed array over is written by the script.
- A JS buffer passed as a `ByteBuffer` is readable and writable by the host while it holds it. A JS buffer that is
  later detached, transferred or resized is no longer what that `ByteBuffer` sees.
- Direct and read-only host buffers are copied; a read-only one stays read-only.

`allowObjectViews` and `targetTypeMapping` change only what host code receives. The mappings' functions run on the
context's thread as host code, under no sandbox limits of their own.

At every level a deny list blocks `java.lang.Class`, class loaders, `System`, `Runtime`, processes, threads,
`SecurityManager`, modules, `StackWalker`, `Unsafe`, `MethodHandles`, object serialization streams, reflection
and `java.lang.invoke` packages, `sun.*`/`com.sun.*`/`jdk.internal.*`, `java.security.*`, management and
instrumentation APIs, the APIs that are reflection by other means (`java.beans` calls by name, JNDI's `javax.naming`,
JMX's `javax.management`, XSLT's extension functions in `javax.xml.transform`, `jdk.jshell`, `javax.tools`,
`java.rmi`, `jdk.dynalink`, native memory in `java.lang.foreign`), Android's system calls and runtime
(`android.system.*`, `dalvik.*`, `libcore.*`, `com.android.*`, `android.os.Process`, `ServiceManager`,
`SystemProperties`, `Debug`, `android.app.ActivityThread`), and the engine itself: all of its packages, and the API classes that control engines, contexts,
policies and values or read files (`NeonEngine`, `NeonContext`, `NeonValue`, `NeonScript`, `HostAccess`,
`SandboxPolicy`, the module loaders), so engine objects a script gets hold of are opaque (exceptions, annotations and
the interfaces host code implements stay visible). `getClass` (while `java.lang.Class` is denied),
`wait`, `notify*` and `finalize` are never exposed. Arrays are judged by their element type, host objects by their
own class (an instance of a denied class stays opaque, and cannot be called, even when it is typed as an allowed
interface). An object of a non-public class shows the methods of its public supertypes, as Java code outside its
package sees them, and only those of supertypes that are not denied. Two denied bases are not held against the
instances of their subclasses unless the embedder denies them itself: `java.lang.reflect.Proxy`, whose instances'
public methods are those of their interfaces, and `kotlin.jvm.internal`, the bases of Kotlin lambdas and function
references, which can then be called while their own members (reflection) stay hidden. Only lambdas, anonymous
classes and objects whose only role is a functional interface are callable, through that interface. `Java.type`
additionally requires an explicit `allowLookup` predicate. Make it an allow list of the classes scripts need
(`setOf(...)::contains`, or a package or two), not `{ true }` or a list of what to refuse: the deny list is a list of
known dangers, and the JDK, Android and the host's libraries have more classes than it names. `Java.extend` requires `allowImplementations` and only
extends accessible, non-final, non-denied classes; adapters are defined in their own class loader, and under
`EXPLICIT` their methods are visible only where they override an exported method. At every level an adapter shows
only overrides of methods JS could call on the base class (public, passing the member filter), and is constructed only
through base constructors the policy allows (exported under `EXPLICIT` unless the class is abstract; passing the member
filter; protected ones included, as a subclass calls them). `Java.from` copies only what the policy shows as an array or
a collection. Host-defined modules
(`defineModule`) expose exactly the values given.

Members a script calls often are called by generated classes instead of reflection (`directHostCalls`, on by
default). Which members a script reaches is decided before, when a class's members are collected under the policy;
a generated class calls the one member it was made for, converts arguments and results as the reflective path does,
and never reaches a script. The platform's methods that act on behalf of their caller (`@CallerSensitive` ones, and
those of `Class`, `ClassLoader`, `Thread`, `System`, `java.lang.reflect`, `java.lang.invoke`, `java.security` and the
like, where a lifted deny list exposes them) stay on reflection, so their caller is the engine as before.

The embedder can lift entries of the built-in deny list (`HostAccess.Builder.allowClass`, `allowPackage`) or drop it
(`defaultDenyList(false)`); classes it denies itself (`denyClass`, `denyPackage`) stay denied. A lifted class is then
as exposed as any other: lifting `java.lang.System` hands scripts `exit`, `setProperty`, `getenv` and `load` unless a
member filter removes them, and lifting `java.lang.Class` also exposes `getClass()`. Lifting the engine's internal
packages breaks the sandbox's assumptions.

**Realms created by scripts.** A `ShadowRealm` gets fresh intrinsics only: none of the host's globals, no `Java`
object, no console, and it cannot import host-defined modules (`defineModule`; modules from the context's
loader are available). Only primitives and callables cross its boundary (callables as
wrapped functions), so host objects cannot be smuggled in or out. It shares the agent of its creator, so every
limit above applies to code running inside it, and `allowEval(false)` also disables `ShadowRealm.prototype.evaluate`.

**Determinism and host fingerprinting.** `SandboxPolicy.builder().deterministic(seed, fixedTime)` makes
`Math.random`, `Date.now`, `new Date()` reproducible, which also removes timing side channels based on the clock,
and pins the time zone to UTC and the default locale to `en-US`. `timeZone(...)` and `defaultLocale(...)` set them
explicitly; without either, scripts can observe the host's time zone and locale.

**Engine faults.** An exception the engine did not expect of its own code ends the evaluation like a limit:
scripts cannot catch it, what the evaluation left pending is dropped, and the host gets a `NeonEngineFaultException`
(a `NeonTerminatedException`) with the original exception as its cause, never the raw exception. No script runs after
it: an iterator a built-in was reading is not closed, and resources left to dispose of are not disposed of. What the
host's own code throws is not a fault. An exception from a host function, a host object's member, a host collection
read as an array or a map, the console or the uncaught error handler is a host exception: a script can catch it where
it called that code, it rejects promises and closes iterators as the script's own exceptions do, and uncaught the host
gets a `NeonException` with it as the cause. (A module loader's exception
is the `TypeError` of the failed import.) An `Error` thrown by a host function or the module loader (a failed
assertion in a callback) also ends the evaluation, and reaches the host as it was thrown.

**Robustness.** Deeply nested source code, runaway recursion and pathological regular expressions end in catchable
`SyntaxError`/`RangeError`s or termination, never in a crashed host thread. Recursion past `maxCallDepth` is a
catchable `RangeError`; running out of the thread's stack first (a `StackOverflowError`, from wherever in native code
it happens) ends the evaluation with `NeonResourceLimitException("Maximum call stack size exceeded")`, which scripts
cannot catch: the engine may have been halfway through updating its state, and on ART building the error alone can
take a second. That end is the last resort, and the engine works to make it rare. Values nested in values (arrays
joined or flattened, JSON text and the values it is made from, `structuredClone`, proxies of proxies, bound functions
of bound functions, iterator helpers of iterator helpers) count against `maxCallDepth` as calls do, so walking them
ends in the `RangeError` too. And a thread whose stack ran out is held, for the next minute, to half the depth it
ran out at (see Thread stack size below): the first recursion with no end on a thread too small for `maxCallDepth`
ends its evaluation, the ones after it get their `RangeError` (after one more such end, where their calls take over
twice the stack the first one's did). Source text nested too deep for the parser, and recursion in the host's own
code, still end the evaluation. A mutation fuzzer over the Test262 corpus
(`dev.mooner.neonjs.test262.FuzzKt`) checks for engine-internal exceptions, runs that escape the time limit, and
differences between the interpreter and compiled code. Classes used on error paths are initialized eagerly so that a
`StackOverflowError` cannot poison class initialization for the whole JVM. On ART, which (unlike HotSpot) does not
check for stack room at a method's entry, every class of the engine with a static initializer is (the build lists
them; `-Dneonjs.preinit=all|errors` chooses): a script recursing to the end of a thread's stack through a native
callback could otherwise make a class's first use fail there, and with it every context of the process. Classes of
the platform and of other libraries are not covered: give threads running untrusted scripts a stack larger than the
call depth needs (see below).

**Fewer globals.** `SandboxPolicy.Builder.omitGlobals(...)` deletes globals from every realm of a context, the
realms `new ShadowRealm()` makes included. `SandboxPolicy.OPTIONAL_GLOBALS` names the ones most untrusted scripts do
not need: `ShadowRealm`, `SharedArrayBuffer`, `Atomics`, `WeakRef`, `FinalizationRegistry` and `Temporal`.
`widgetProfile()` omits those and sets limits for small widgets (500 ms, call depth 1,000, 1 Mi-character strings,
64 MB allocated per evaluation, 64 timers). Omitting `Temporal` also removes `Date.prototype.toTemporalInstant`.
Otherwise only the global's name goes: an object of that kind that the host, or another global it didn't omit,
hands to a script stays usable.

## Host responsibilities

- **Expose carefully.** Everything reachable from an exposed object is reachable from JS (subject to `HostAccess`):
  return values, fields, nested objects. Prefer `EXPLICIT` access with small facade classes for untrusted code.
- **Callbacks run on your threads.** A Java thread invoking a JS callback (listener proxy, `Java.extend` adapter,
  `List`/`Map` view) enters the context and holds its lock while JS runs, so other threads using that context wait
  for it — at most the policy's time limit, after which they get a `NeonTimeoutException`. That also ends the case of
  JS blocking on host work that needs the same context on another thread (a host method waiting on a future that
  evaluates in the context), which would otherwise wait forever; without a time limit the wait is unbounded. Once
  the context is closed, entering it throws `IllegalStateException`, from callbacks and proxies too: unregister
  listeners that hold JS functions before closing. Likewise, a `CompletableFuture` made from a JS promise is completed
  in a job on the context's thread with the context lock held, so its dependent stages (`thenAccept`…) run there
  too unless they are `*Async` stages.
- **Termination crossing Java frames.** If JS is terminated while running inside a host callback, the termination
  exception propagates through the host's Java frames. Host code that catches `RuntimeException` broadly may
  swallow it; the engine re-raises the condition at the next check, but avoid catching `Throwable`/
  `RuntimeException` around callbacks into JS.
- **Thread stack size.** The engine bounds JS recursion with `maxCallDepth`, but the JVM stack of the calling
  thread must be large enough to reach that depth; otherwise deep recursion runs out of the thread's stack first and
  ends the evaluation (see Robustness) earlier than configured, and with a slow `StackOverflowError` on ART. Run
  untrusted scripts on threads the engine makes: `engine.newThread(name, runnable)`, or
  `engine.threadFactory(namePrefix)` for an executor. Their stack is `engine.threadStackSize`
  (`NeonEngine.stackSizeFor(maxCallDepth)`): 8 KB a call and 1 MB besides, about 25 MB for the default depth of 3,000
  and 9 MB for 1,000, which is address space reserved, not memory used. The figure is from HotSpot (JDK 25), where
  the calls that take the most (a generator resuming a generator, a callback of `replace`, a `JSON.parse` reviver)
  took up to 4.7 KB each in a JVM just started and 0.7 to 2.8 KB once it had compiled the engine's code; a plain
  call took 2.4 KB and then 0.1 to 0.7 KB. ART's calls were not measured, and its default thread stack of 1 MB ran
  out before a depth of 1,000: check on the devices you ship to that deep recursion ends in the `RangeError` of
  `maxCallDepth`, not in the termination, and pass a larger size to `Thread(null, runnable, name, stackBytes)` if
  it does not. The CLI uses `-Xss16m`.

  On any other thread (a platform's default stack is 512 KB to 1 MB, as a rule) the engine fits the depth to the
  stack after the fact. When a thread's stack runs out under a script, that evaluation ends, and for the next minute
  scripts on that thread, in any context, are refused calls past half the depth it ran out at, with the `RangeError`
  of `maxCallDepth`. Half, because calls differ in what they take of the stack (a callback of `sort` took 1.6 times
  a plain call's, a callback of `replace` 3.8 times): a recursion of a heavier kind may run out once more, and
  halves the limit again. So may the same recursion while the JVM is compiling the engine's code: a 2 MB thread ran
  out at 2,700 plain calls in a JVM just started and at 930 moments later. A minute, because the depth a stack holds
  is not a constant: a 1 MB thread that held 500 calls early in a JVM's life held 2,300 once the JVM had compiled
  the engine's code, so a limit kept for good would refuse, from then on, calls the thread holds. After the minute
  the next recursion with no end measures the stack again, ending its evaluation: a script that recurses without end
  each time it runs ends that way once a minute, where it did every time before. A script can lower, for that
  minute, the depth of the scripts that share its thread, to no less than 32 calls and only by recursing itself to
  the end of the stack. Overflows that say nothing of the calls are not used: ones in the parser, in the regular
  expression compiler, in the host's own code, or under fewer than 64 calls.
- **Allocation budget** counts the thread's allocations with HotSpot's per-thread counter
  (`com.sun.management.ThreadMXBean`). Where there is none (ART), it is the heap's growth since the evaluation started,
  sampled with the time checks and before large allocations: what other threads allocate meanwhile counts too, the
  heap is collected once before an evaluation is stopped for it, and an evaluation is also stopped when it brings the
  heap within a sixteenth of its maximum. It is coarser than HotSpot's (garbage made and collected does not count),
  but it stops a script before the process runs out of memory. Memory retained across evaluations is not limited:
  bound the lifetime of contexts that run untrusted code.
- **Module loading.** `FileSystemModuleLoader` confines resolution to its root directory (including through
  symbolic links). Custom loaders must do their own confinement.
- **Futures.** A `CompletionStage` given to JS counts as pending work until it completes: `runEventLoop` and
  `NeonValue.await` wait for it (bounded by the time limit and `interrupt()`). Its completion value goes through
  the normal host → JS conversion, and a failure becomes an Error carrying only the exception's message and class name
  (`HostError` under `NONE`), as any host exception does unless `HostAccess.Builder.allowExceptionAccess` gives
  scripts its methods.
- **Timers** (`webGlobals(true)`). One shared daemon thread schedules all timers; it only queues jobs, and the
  callbacks run on the context's thread under its limits. Timers are capped per context (`maxTimers`, which
  `AbortSignal.timeout` and `Atomics.waitAsync` waiters count against too), take no string callbacks, and are cancelled when the context is closed.
  An exception thrown by an event listener does not escape `dispatchEvent`: it is rethrown by a microtask, so it
  reaches the context's uncaught error handler (or ends the call running jobs without one). A `Blob`'s size is
  charged to the allocation budget before its bytes are allocated (a blob of many copies of another is cheap to ask
  for), and the bytes of a blob are shared with its slices and clones, never written.
- **Network** (`neonjs-net`). Without the module there is no `fetch` or `WebSocket`. With it, a request or
  connection goes only to a host the options allow (none by default), over TLS unless cleartext is allowed, and never
  to a loopback, private, carrier-grade NAT, link-local, multicast, unspecified or reserved address unless its range
  is allowed: the check is made by the sockets themselves on the address they are about to connect to, before any
  packet is sent, so a name resolving to such an address (DNS rebinding included), an IP literal, an IPv4 address
  inside an IPv6 one and a redirect all meet it, and a refused address gives a script no timing of whether a port is
  open there. Redirects are followed by the engine (each hop checked; credentials not carried to another origin);
  OkHttp's are off, as are its cache, cookie jar and proxies, also on a client the host gives. A script cannot set
  the headers that frame or route the request (`Host`, `Content-Length`, `Transfer-Encoding`, `Connection`...), so it
  cannot reach another virtual host of an allowed server or smuggle requests. Each context has a limit of fetches in
  flight and of open sockets; a response body (decoded, so a compressed one cannot expand past it) and a received
  WebSocket message larger than their limits fail before they are read whole, and WebSocket offers no compression
  extension, so nothing is inflated. The bytes of a response or message are read on OkHttp's and the module's
  threads, at most a limit each, and are checked against the allocation budget when they reach the script. OkHttp's
  and Okio's packages and the module's own are on the deny list.
- **Node.js APIs** (`neonjs-node`). The `node:` modules are script code of the context's own realm (Node's
  libraries and NeonJS's), with no privilege a script lacks: their native side (`binding`) is a function argument
  only, never reachable from scripts, and its classes are on the deny list. `require` loads built-in and host-defined
  modules only. Nothing of the host shows unless `NodeOptions` gives it: `process.env` is empty, `argv`, `cwd` and
  `platform` are the options' (by default the host's OS family and its root directory, never the host's working
  directory), `os` reports neutral
  values and the engine's own memory. `process.exit` interrupts the evaluation (and calls `onExit`), never the host
  process. There is no file system, process, socket or DNS access: those modules load and throw `ERR_UNAVAILABLE`.
  `Buffer` allocates through the engine's typed arrays (charged to the allocation budget); `Buffer#indexOf` (as slow
  as haystack times needle) and `zlib` check the time limit as they go; zlib writes only into the chunks its
  JavaScript allocates (charged to the budget), as many as `maxOutputLength` allows, and reads a gzip header's
  optional fields without keeping them; strings stay within V8's 0x1fffffe8 characters.
  `util.inspect` runs guest code as Node's does (custom inspection, getters when asked), but never a proxy's traps;
  so does `console` under `neonjs-node` unless `NodeOptions.consoleInspect` is false (a script's code then runs
  while it logs, within the same limits as the rest of it).
- **Intl data.** `neonjs-intl` bundles ICU4J; all of its packages (`com.ibm.icu.*`) are on the deny list, so
  scripts reach locale data only through `Intl`. `Intl` resolves locales itself and passes ICU only available
  locales (or root), so the host's locale is never used implicitly, and it caps language tags (512 characters) and
  locale lists (1,000 entries).

## Reporting

Please report vulnerabilities privately to the maintainers rather than in public issues.
