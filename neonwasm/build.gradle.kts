plugins {
    `java-library`
}

description = "NeonWasm: a WebAssembly runtime on the Neon execution core (experimental): decoder, validator, " +
    "interpreter and JIT (a dialect of the core's optimizing tier), within the core's limits"

// NeonWasm's own coordinates (dev.mooner.neonwasm:neonwasm), apart from NeonJS's
group = "dev.mooner.neonwasm"

dependencies {
    // the execution core only (its limits, its JIT and optimizing tier): no JavaScript
    api(project(":neon-vm"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.14.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// An experiment: boots unkernel's kernel bundle (Linux as one wasm module; not part of this repository), each kernel
// task a thread (UnkernelHost.kt in the test sources). Compiled once hot by default; --jit interpreter|compiled otherwise:
//   ./gradlew :neonwasm:unkernel --console=plain -q -Punkernel.wasm=/path/to/unkernel.wasm [-Punkernel.args="--mem 512"]
// To type at its console from the terminal gradle runs on (a line at a time: the terminal stays in line mode, so no
// Tab or arrow keys, and Ctrl-C ends the host): -Punkernel.args="--stdin --local-echo"; through a pipe: "--stdin"
// A distro image of unkernel's release (debian.erofs, alpine.erofs) as its read-only disk: --distro FILE --mem 1024;
// a data disk for what the guest changes (made if the file is not there): --data FILE; a network: --net
tasks.register<JavaExec>("unkernel") {
    group = "verification"
    description = "Boots unkernel's kernel bundle (-Punkernel.wasm=FILE) on NeonWasm (an experiment)"
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.mooner.neonwasm.unkernel.UnkernelHostKt")
    maxHeapSize = "4g"
    standardInput = System.`in`
    argumentProviders.add(CommandLineArgumentProvider {
        val wasm = providers.gradleProperty("unkernel.wasm").orNull ?: throw GradleException("-Punkernel.wasm=/path/to/unkernel.wasm")
        listOf(wasm) + (providers.gradleProperty("unkernel.args").orNull?.split(' ')?.filter { it.isNotEmpty() } ?: emptyList())
    })
}

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "2g"
    jvmArgs("-Xss16m")
    // the spec tests as tools/wasm-spec.sh converts them (skipped where they are not there)
    systemProperty("neonwasm.spec", rootProject.layout.buildDirectory.dir("wasm-spec").get().asFile.path)
    systemProperty("neonwasm.known", layout.projectDirectory.file("spec-known-failures.txt").asFile.path)
    // the WASI testsuite as tools/wasi-testsuite.sh fetches it
    systemProperty("neonwasm.wasiTestsuite", rootProject.layout.projectDirectory.dir("third_party/wasi-testsuite").asFile.path)
    systemProperty("neonwasm.wasiKnown", layout.projectDirectory.file("wasi-known-failures.txt").asFile.path)
    // the suites under one execution mode, and with the JIT's testing flags (docs/NEONWASM.md §3):
    //   -Pneonwasm.executionMode=interpreter|adaptive|compiled -Pneonwasm.jitFlags=tier2,t2Stress,t2Verify,osrStress
    (findProperty("neonwasm.executionMode") as String?)?.let { systemProperty("neonwasm.executionMode", it) }
    // (a flag with a value as name=value: splitStress=200)
    (findProperty("neonwasm.jitFlags") as String?)?.split(',')?.forEach {
        systemProperty("neonjs.jit.${it.trim().substringBefore('=')}", if ('=' in it) it.substringAfter('=').trim() else "true")
    }
    // -Pneonwasm.rawMemory=true: memory accessed as on ART (RawMemory)
    (findProperty("neonwasm.rawMemory") as String?)?.let { systemProperty("neonwasm.rawMemory", it) }
    inputs.property("neonwasm.rawMemory", findProperty("neonwasm.rawMemory") ?: "")
    inputs.property("neonwasm.executionMode", findProperty("neonwasm.executionMode") ?: "")
    inputs.property("neonwasm.jitFlags", findProperty("neonwasm.jitFlags") ?: "")
}
