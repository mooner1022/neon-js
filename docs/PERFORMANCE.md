# Performance: NeonJS, V8 and Rhino

Measured on 2026-12-08 at commit 8928fe95, on a desktop JVM. The benchmark is
[`bench/compare.js`](../bench/compare.js) and the runner [`bench/compare.sh`](../bench/compare.sh). Android, NeonJS's
main target, is measured on ART: see [Android](#android). Its tables are those of October, at earlier commits; a
run on a phone at this commit gave geometric means only. What has changed since, above all with the optimizing tier, is
in a [section of its own](#the-optimizing-tier-december-2026), measured on another machine.

## Setup

| | |
|---|---|
| Machine | AMD Ryzen 7 9800X3D (8 cores, 16 threads), 31 GB, Windows 11 |
| JVM (NeonJS, Rhino) | Temurin 25.0.2, default heap, `-Xss16m` |
| NeonJS | 8928fe95, CLI (`neonjs --interpreter / --compiled / --adaptive`); T2: `--adaptive` with `-Dneonjs.jit.tier2=true` (the default since 2026-12-25; `false` gives what is called adaptive here) |
| V8 | Node.js 25.9.0 (V8 14.1.146.11) |
| Rhino | 1.9.1 (`rhino-all`), `-version 200`; interpreted `-opt -1`, compiled `-opt 9` |

`bench/compare.js` has ten workloads, each aimed at a different part of an engine:
- `sieve`: integer loop over a `Uint8Array`
- `nbody`: floating point on object fields
- `binaryTrees`: allocation and GC
- `polymorphic`: one call site over six shapes
- `strings`: build, join, search, case mapping, split
- `regex`
- `functional`: closures, `map`/`filter`/`reduce`/`sort`
- `collections`: `Map` and `Set`
- `matmul`: a `Float64Array` matrix product
- `json`: `stringify` and `parse`

They are the algorithms of `jsbench.js`, written in a dialect all three engines parse. Rhino has no block scoping in
loops and no classes, so the file uses `var`, constructor functions and no destructuring. Every engine runs the same
file.

Method:
- Each workload runs once at a quarter of its size to warm up, then three times; the median of the three is
  reported.
- Each workload returns a checksum, which must match on every engine. A result computed differently is not a time.
- Every configuration runs in its own process, one at a time, on an otherwise idle machine.
- The whole run was repeated three times; the tables give the median of the three medians, except for `regex` (³).
- Run-to-run spread was within 25% except where noted. Read differences under about 20% as noise.

## Results

Milliseconds per run, lower is faster:

| workload | V8 | NeonJS interpreter | NeonJS compiled | NeonJS adaptive (default) | NeonJS adaptive + T2 | Rhino interpreted | Rhino compiled |
|---|---:|---:|---:|---:|---:|---:|---:|
| sieve | 129 | 12,097 | 776 | 778 | 444 | 10,949 | 457 |
| nbody | 176 | 33,975 | 4,634 | 4,736 | 1,257 ¹ | 38,031 | 4,823 |
| binaryTrees | 83 | 2,392 | 437 | 458 | 380 | 4,930 | wrong result ² |
| polymorphic | 197 | 1,660 | 457 | 450 | 309 | 2,271 | 434 |
| strings | 172 | 1,022 | 345 | 352 | 331 | 1,842 | 563 |
| regex ³ | 151 | 1,619 | 1,686 | 1,561 | 1,674 | 2,987 | 2,730 |
| functional | 168 | 1,615 | 576 | 578 | 556 | 2,485 | 492 |
| collections | 145 | 507 | 322 | 287 | 279 | 796 | 387 |
| matmul | 135 | 32,982 | 2,072 | 3,086 | 2,892 | 28,954 | 1,729 |
| json | 168 | 249 | 255 | 253 | 288 | 415 | 389 |

Geometric mean of the time ratios (lower is faster):

| | vs V8 (10 workloads) | vs the Rhino counterpart |
|---|---:|---:|
| NeonJS interpreter | 17.9x | 0.70x of Rhino interpreted (10) |
| NeonJS compiled | 4.9x | 0.93x of Rhino compiled (9, without `binaryTrees`) |
| NeonJS adaptive (default) | 5.0x | 0.95x of Rhino compiled (9) |
| NeonJS adaptive + T2 | 3.9x | 0.74x of Rhino compiled (9) |
| Rhino interpreted | 25.4x | — |
| Rhino compiled | 5.2x (9) | — |

Wall time of the whole run, including JVM start, warm-up and compilation:
- V8: 5–6 s.
- NeonJS: compiled 40–41 s, adaptive 43–45 s, interpreter 287–292 s, adaptive + T2 28–31 s.
- Rhino: compiled 42–45 s, interpreted 303–314 s.

¹ The optimizing tier compiles `nbody` into a JVM method of about 7,020 bytes. HotSpot never JIT-compiles a method
of more than 8,000 (`-XX:+DontCompileHugeMethods`). At fa1a7b0 the method was 8,099 bytes and ran in the JVM's
bytecode interpreter (31,163 ms), until 98075ae had the tier number its locals by use, so that fewer take `wide`
instructions. Since d8eee748 code still past 8,000 bytes is split into methods under that size instead of keeping
the baseline's: the function of `regex` here, 12,285 bytes, runs as three.

² Rhino 1.9.1's compiled mode (`-opt 0` and above) evaluates `{ l: make(d - 1), r: make(d - 1) }` wrongly: `make(2)`
returns a tree of depth 1. Its checksum differs (87377), so the time (about 10 ms) is left out. Interpreted Rhino
gets it right. Rhino 1.7.15.1's compiled mode has the same bug (the same checksum on Android).

³ `regex` runs at one of two levels in a NeonJS process, about 1.6 s and 1.9–2.0 s: four runs of it alone in the
interpreter (at 20598821) ranged from 1,572 to 2,060 ms, and four at fa1a7b0 from 1,598 to 2,031 ms. A median of
three passes says which level two of them had, so the row gives the lowest of the three passes, for every engine,
and the ratios are of those. The medians: V8 160, NeonJS 1,813, 1,724, 1,647 and 1,898, Rhino 3,194 and 2,846 ms,
in the table's order.

## Reading the numbers

- **Against Rhino**, the engine NeonJS replaces in most embeddings, the default adaptive mode matches Rhino's
  compiled mode overall (geometric mean 0.95x). By workload:
  - NeonJS is faster on regular expressions (0.57x), strings (0.63x), JSON (0.65x) and `Map`/`Set` (0.74x).
  - It is slower on the typed-array loops: `sieve` 1.70x, `matmul` 1.78x.
  - It is slower on `functional` (1.18x).
  - `nbody` and `polymorphic` are even.
  
  NeonJS's interpreter takes 30% less time than Rhino's on the geometric mean: half on allocation, and 0.54–0.65x
  on `regex`, strings, JSON, `Map`/`Set` and `functional`. On `sieve` and `matmul` it takes 1.10x and 1.14x.
- **Against V8**, NeonJS's compiled tiers take about 5x the time, as does compiled Rhino. The gap is widest for
  numeric code: 27x on `nbody`, 15x on `matmul` in compiled mode and 23x in adaptive mode. It is narrowest where the
  work happens in built-ins: `json` 1.5x, `collections` 2.0x, `strings` 2.0x. V8 also reaches its speed within the
  warm-up run, while the JVM engines need their whole run and a JVM start.
- **The optimizing tier (T2)**, off by default then, speeds up the shape- and type-dependent workloads over adaptive mode:
  `nbody` 3.8x, `sieve` 1.8x, `polymorphic` 1.5x, `binaryTrees` 1.2x. The others are within 14% of adaptive mode. Its
  geometric mean is 0.78x of adaptive mode's time (0.88x without `nbody`).
- **Adaptive against compiled mode** is the same within 11%, except for `matmul`, where adaptive mode takes 3,086 ms
  against 2,072 ms, in all three passes, as it did in October (2,801 ms against 1,972 ms). The cause has not been
  analyzed.
- **Since October** (fa1a7b0, and 56e316a for T2), V8 and Rhino, which are the same versions, repeat within 15% on
  every workload. Two things changed in NeonJS:
  - `json` takes 0.7x the time in the interpreter, compiled and adaptive mode (249–255 ms against 354–364 ms).
  - `matmul` in compiled mode took 1.26x the time at 20598821 (2,492 ms against 1,972 ms), which 8928fe95, the
    commit measured here, undoes (2,072 ms). The loop's `C[i * N + j] += …` reads the element through
    `Rt.getElem`, which f38c3a0b (host Lists and arrays read by index) had grown from 303 to 436 bytes of bytecode.
    HotSpot inlines a hot method of up to 325 (`-XX:FreqInlineSize`) and calls a larger one ("hot method too big").
    `matmul` alone took 1.9 s at 20598821 against 1.2 s at fa1a7b0, and 1.2 s with `-XX:FreqInlineSize=500`.
    `Rt.getElem` is 226 bytes now, with the reads of host collections and of primitives in methods of their own,
    and a test holds it and `Rt.putElem` under 325 (`MethodSizeTest`).
  
  One more differs by over 20% and has not been analyzed: `strings` with T2 takes 331 ms against 246 ms. Its passes
  then ranged from 236 to 312 ms, and alone it takes 279–315 ms now, at 8928fe95 as at 20598821.

## Noted spread

Medians over the three passes; these varied by more than 25% between passes (`regex`: ³):
- NeonJS adaptive + T2: `collections` 260–344 ms, `matmul` 1,788–3,080 ms, `json` 262–340 ms.
- Rhino compiled: `sieve` 442–605 ms, `collections` 342–431 ms.
- Rhino interpreted: `json` 388–518 ms.

## Android

Measured on ART in the Android emulator: Rhino and NeonJS's interpreter on 2026-10-25 at fa1a7b0, NeonJS's compiled
tiers again on 2026-10-26 at 56e316a. These tables have not been measured again at the commit of the desktop tables
above. A run on a phone at that commit is under [On a phone](#on-a-phone): it gives geometric means, no table of
workloads. The emulator runs ART for x86_64 on the desktop machine above, so:
- the numbers compare engines and tiers on ART;
- they are not phone times.

A phone was not used for the tables because its clock could not be held steady between runs.

| | |
|---|---|
| Device | Android emulator, `sdk_phone64_x86_64` Android 14 (API 34, UE1A.230829.036), 6 vCPUs, 4 GB, on the Ryzen 7 9800X3D above (WHPX), otherwise idle |
| Runtime | ART of that image, `app_process`; default heap (`dalvik.vm.heapgrowthlimit` 192 MB, as an app without `largeHeap`) |
| Engines | dex bundles compiled ahead of time (`dex2oat --compiler-filter=speed`); code each engine generates is turned into dex at run time and compiled by ART's JIT |
| NeonJS | the CLI's main class: interpreter at fa1a7b0, compiled tiers at 56e316a; T2 as on the desktop |
| Rhino compiled | 1.7.15.1 with rhino-android 1.6.0 (`AndroidContextFactory`, dx) |
| Rhino interpreted | 1.9.1 and 1.7.15.1 |

Why Rhino 1.7 for compiled mode: from 1.8 on, Rhino's compiled code links against `jdk.dynalink`. Android has no
`jdk.dynalink`, so compiled Rhino 1.9.1 fails there with `ClassNotFoundException`, and 1.7.15.1 is the newest Rhino
that compiles on Android. It is not a weak baseline: on ART its interpreter takes 0.92x the time of 1.9.1's. The
launcher, the runner and their setup are in [`bench/android`](../bench/android/README.md).

Method:
- As on the desktop, with one change: the interpreters ran at a quarter of the size, since a full-size run of one
  interpreter takes about ten minutes on ART. Every row is a median of the three passes, `regex` too.
- The emulator ran the whole set three times, one process at a time, unpinned. The tables give the median of the three
  medians.
- Spread between the passes was within 20%, except Rhino 1.7 interpreted on `matmul` (13.2–16.9 s).
- Every checksum matched, except Rhino 1.7's compiled `binaryTrees` (²). At full size the checksums match the expected
  values. At a quarter size they match V8's at that size.

Compiled tiers at full size, milliseconds per run:

| workload | NeonJS compiled | NeonJS adaptive (default) | NeonJS adaptive + T2 | Rhino 1.7 compiled |
|---|---:|---:|---:|---:|
| sieve | 2,275 | 2,279 | 2,989 | 3,968 |
| nbody | 18,091 | 18,149 | 3,363 ⁴ | 38,485 |
| binaryTrees | 1,582 | 1,592 | 1,185 | wrong result ² |
| polymorphic | 1,263 | 1,086 | 639 | 1,837 |
| strings | 2,312 | 2,329 | 1,902 | 5,598 |
| regex | 3,464 | 3,431 | 3,419 | 9,261 |
| functional | 1,668 | 1,678 | 1,444 | 3,875 |
| collections | 1,109 | 1,212 | 1,121 | 1,642 |
| matmul | 17,280 | 15,849 | 17,988 | 15,524 |
| json | 1,810 | 1,785 | 1,780 | 2,616 |

Interpreters at a quarter of the size, milliseconds per run (compare them with each other only, not with the table
above):

| workload | NeonJS interpreter | Rhino 1.9.1 interpreted | Rhino 1.7 interpreted |
|---|---:|---:|---:|
| sieve | 5,614 | 5,769 | 6,069 |
| nbody | 15,314 | 31,538 | 29,055 |
| binaryTrees | 5,729 | 15,308 | 11,343 |
| polymorphic | 854 | 1,664 | 1,128 |
| strings | 922 | 1,877 | 1,824 |
| regex | 928 | 3,201 | 2,569 |
| functional | 1,254 | 2,596 | 3,114 |
| collections | 384 | 512 | 554 |
| matmul | 14,610 | 14,506 | 13,414 |
| json | 446 | 659 | 660 |

Geometric mean of the time ratios (lower is faster):

| | against | ratio |
|---|---|---:|
| NeonJS compiled | Rhino 1.7 compiled (9, without `binaryTrees`) | 0.57x |
| NeonJS adaptive (default) | Rhino 1.7 compiled (9) | 0.56x |
| NeonJS adaptive + T2 | Rhino 1.7 compiled (9) | 0.44x |
| NeonJS interpreter | Rhino 1.9.1 interpreted (10) | 0.56x |
| NeonJS interpreter | Rhino 1.7 interpreted (10) | 0.61x |

Wall time of the whole run, including the start of the process:
- NeonJS: compiled 163–176 s, adaptive 161–165 s, adaptive + T2 120–123 s.
- Rhino 1.7 compiled: 269–272 s.
- At a quarter of the size: NeonJS interpreter 154–155 s, Rhino 1.9.1 interpreted 261–271 s, Rhino 1.7 interpreted
  234–250 s.

⁴ At fa1a7b0, 155,476 ms. ART's JIT does not compile a method of more than 10,000 dex code units
(`--huge-method-max`), and dx, translating the method of ¹ without its optimizer, made 14,922. It ran in ART's
interpreter. Since f1063d9 dx optimizes classes whose methods could come near that size. The method measured here
(7,016 bytes at 56e316a) takes 4,204 code units optimized, 13,572 unoptimized: numbering locals by use does not
shrink dex from unoptimized dx, which still gives each local a register.

### Reading the Android numbers

- **NeonJS's default mode takes 0.56x the time of compiled Rhino** on ART. On the desktop it took 1.00x of Rhino
  1.9.1's time then (0.95x in the tables above). The Rhino version is not the whole difference: here Rhino 1.7's
  interpreter is as fast as 1.9.1's. By workload, against compiled Rhino:
  - `regex` 0.37x, `strings` 0.42x, `functional` 0.43x, `nbody` 0.47x.
  - `sieve` 0.57x, `polymorphic` 0.59x, `json` 0.68x, `collections` 0.74x.
  - `matmul` even.
- **NeonJS's interpreter takes 0.56x the time of Rhino 1.9.1's** (0.73x on the desktop then, 0.70x in the tables
  above). It takes about a third of the time on allocation (`binaryTrees`) and `regex`, and half on `nbody`,
  strings, `polymorphic` and `functional`. It is even on `sieve` and `matmul`.
- **`matmul` takes about the same time in every engine and every tier**: 15.5–18.0 s compiled, 13.4–14.6 s
  interpreted at a quarter of the size. Where that time goes on ART, in both engines alike, has not been analyzed.
- **T2 on ART**, over adaptive mode:
  - It speeds up `nbody` 5.4x and `polymorphic` 1.7x, and `binaryTrees`, `strings` and `functional` 1.2-1.3x.
  - It slows down `sieve` by 1.3x and `matmul` by 1.1x.
  - Its geometric mean is 0.77x of adaptive mode's time (0.91x without `nbody`).
- **Compiled and adaptive modes are even** on ART, within 16%. That includes `matmul`, where adaptive mode is slower
  on HotSpot.

### On a phone

The same bundles, files and method ran on a phone in the night of 2026-12-08, at the commit of the desktop tables
(8928fe95):

| | |
|---|---|
| Device | Galaxy Z Fold7 (SM-F966N), Snapdragon 8 Elite for Galaxy (SM8750: 2 cores of 4.47 GHz, 6 of 3.53 GHz), 12 GB, Android 17 (API 37, CP2A.260605.016), arm64 |
| Runtime | ART of that system, `app_process`; `dalvik.vm.heapgrowthlimit` 512 MB |
| Run | three rounds of the seven configurations, every process held to the two fast cores (`CORES=c0`), its JIT and collector threads with it; `COOL=360 HOT=420` (neither limit was met) |

It gives no time for a workload. The phone was in its owner's use and not held in one state: its screen came on
and its charging started and stopped during the run.
- The system moved the clock limit of the fast cores (`scaling_max_freq` of cpu6) between 1.96 and 4.47 GHz from one
  10 s sample to the next, also with no benchmark running. The battery was at 26.7°C when the first run began and at
  32.7–35.3°C from the third one on.
- One configuration's whole run took 256, 497 and 397 s in the three rounds (adaptive mode), or 500, 708 and 856 s
  (compiled Rhino 1.7).
- A workload's time in one configuration differed between rounds by up to 2.4x in NeonJS and up to 5.3x in Rhino.
- The ratio of two engines on one workload turns over between rounds: adaptive mode against compiled Rhino took
  0.54x, 1.03x and 0.30x on `polymorphic`, and 0.28x, 0.06x and 0.35x on `json`.

So an engine's time on a workload is taken as the lowest of its three rounds: a lower clock only adds time, so the
lowest is the nearest to what the engine takes, and the rule is the same for both engines of a ratio. Geometric
means of the time ratios (lower is faster), by those times, and within each round, where the configurations ran
one after another:

| | against | by the lowest times | within round 1, 2, 3 |
|---|---|---:|---:|
| NeonJS adaptive (default) | Rhino 1.7 compiled (9, without `binaryTrees`) | 0.40x | 0.37x, 0.33x, 0.24x |
| NeonJS compiled | Rhino 1.7 compiled (9) | 0.42x | 0.47x, 0.34x, 0.21x |
| NeonJS adaptive + T2 | Rhino 1.7 compiled (9) | 0.30x | 0.29x, 0.27x, 0.19x |
| NeonJS adaptive + T2 | NeonJS adaptive (10) | 0.73x | 0.75x, 0.81x, 0.82x |
| NeonJS interpreter | Rhino 1.9.1 interpreted (10, a quarter of the size) | 0.60x | 0.69x, 0.44x, 0.28x |
| NeonJS interpreter | Rhino 1.7 interpreted (10, a quarter of the size) | 0.69x | 0.73x, 0.38x, 0.44x |

- The ratios within a round fall from round to round because Rhino slowed down more than NeonJS: the times of
  compiled Rhino's ten workloads add up to 154, 226 and 286 s in the three rounds, those of adaptive mode to 68, 94
  and 78 s. The last round's ratios are those of the round in which Rhino was slowest.
- NeonJS's default mode takes 0.40x of compiled Rhino's time, against 0.56x in the emulator. What of that difference
  is the device (arm64, Android 17's ART, two cores for the engine's threads) and what the clock was not separated.
- T2 takes 0.73x of adaptive mode's time, as in the emulator (0.77x) and on the desktop (0.78x); on `nbody`, 0.17x.
- NeonJS's interpreter takes 0.60x of the time of Rhino 1.9.1's and 0.69x of Rhino 1.7's (0.56x and 0.61x in the
  emulator).
- Every checksum matched, except Rhino 1.7's compiled `binaryTrees` (²); at a quarter of the size they are V8's.

## The optimizing tier, December 2026

Measured on 2026-12-25, on another and slower machine than the tables above, which these numbers do not compare with: AMD
Ryzen 3 PRO 4350G (4 cores, of which other services took one), Linux, Node.js 24.22.1, Temurin 24.0.2, and ART of an
Android 11 container (x86_64) limited to two CPUs and a heap of 256 MB. Milliseconds per run of `bench/compare.js` at full
size, at 05516636 (main then) → at 3ab8413d. The median of three processes; ART without T2: one process each.

| workload | V8 | HotSpot, adaptive | HotSpot, adaptive + T2 | ART, adaptive | ART, adaptive + T2 |
|---|---:|---:|---:|---:|---:|
| sieve | 274 | 1,389 → 1,281 | 908 → 690 | 4,432 → 4,642 | 5,550 → 951 |
| nbody | 377 | 9,918 → 8,722 | 2,702 → 878 | 41,600 → 35,407 | 8,330 → 1,514 |
| binaryTrees | 164 | 1,148 → 796 | 946 → 386 | 3,679 → 2,464 | 2,464 → 858 |
| polymorphic | 262 | 900 → 881 | 645 → 91 | 2,971 → 2,285 | 1,597 → 295 |
| strings | 385 | 964 → 860 | 789 → 324 | 5,716 → 3,107 | 4,878 → 1,054 |
| regex | 349 | 3,714 → 586 | 3,607 → 565 | 6,210 → 1,239 | 6,042 → 1,190 |
| functional | 294 | 1,285 → 1,330 | 1,169 → 709 | 3,360 → 3,517 | 3,072 → 1,446 |
| collections | 447 | 944 → 584 | 874 → 406 | 2,278 → 1,099 | 2,199 → 723 |
| matmul | 277 | 6,417 → 3,515 | 6,644 → 344 | 37,863 → 19,762 | 41,576 → 703 |
| json | 422 | 659 → 450 | 675 → 502 | 1,758 → 1,090 | 1,766 → 1,095 |
| geometric mean, against V8 | 1 | 5.6x → 3.7x | 4.3x → 1.4x | 18.2x → 11.2x | 14.0x → 2.9x |

- With T2 no workload takes ten times V8's: at most 2.5x on HotSpot (`sieve`) and 5.2x on ART (`binaryTrees`).
- Without it, code on boxed numbers remains far behind: `nbody` 94x, `matmul` 71x and `sieve` 17x on ART.

## Reproducing

```bash
./gradlew :neonjs-cli:installDist
bench/compare.sh build/bench-results path/to/rhino-all-1.9.1.jar    # node on the PATH
```

`compare.sh` writes one file per configuration (`workload median-ms warm-up-ms checksum`). A single engine runs
`compare.js` directly:
- `node bench/compare.js`
- `neonjs bench/compare.js`
- `java -jar rhino-all.jar -version 200 bench/compare.js`

Only V8 and Rhino receive the scale argument; NeonJS's CLI passes script arguments to `--node` scripts only.

On Android, see [`bench/android/README.md`](../bench/android/README.md).
