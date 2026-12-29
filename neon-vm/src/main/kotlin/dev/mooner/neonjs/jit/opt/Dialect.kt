package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.compiler.CodeUnit
import dev.mooner.neonjs.jit.CodeDefiner
import dev.mooner.neonjs.jit.CodeDefiners
import dev.mooner.neonjs.jit.CompiledCode
import dev.mooner.neonjs.vm.VmFrame
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor

/**
 * A language of the optimizing tier (docs/IR_NEUTRALITY.md): how its code blocks become graphs ([build]: its
 * [GraphBuilder], [OpTable] and [KindSystem]) and how their instructions become JVM code ([codegen]: its
 * [IrCodegen]). Everything between, the passes and the code's frame, exits and entries, is the core's.
 *
 * (Part of the core's interface for languages: public for NeonJS's language modules, not a stable API.)
 */
interface Dialect {
    /**
     * The graph of [cb] for the optimizing tier, or a JitBailout where it has none. A [baseline]'s speculates on nothing
     * and has no exits but the stress mode's (docs/IR_NEUTRALITY.md §5).
     */
    fun build(cb: CodeUnit, stressExits: Boolean, unswitch: Boolean, baseline: Boolean = false): Graph

    /** How its code's exits continue in its interpreter. */
    val resumer: Resumer

    /**
     * Whether the tier's code of this language speculates: assumes what the interpreter saw and leaves for it where
     * that no longer holds, which is what a block keeps a baseline for. A language whose code does not (WebAssembly:
     * its types are in its code) has one code for a block where the tier is on, its baseline made with the tier's
     * passes, and the tier does not compile the block again ([T2.compileBaselines]).
     */
    val speculates: Boolean get() = true

    /**
     * What a baseline's code depends on besides its graph (GraphIdentity): the language's settings, what its code
     * generator reads of the block (JavaScript: its loop headers).
     */
    fun identityExtras(g: Graph, out: java.io.DataOutputStream) {}

    /** Its facts after guards for [g] (null: none), [Facts]. */
    fun facts(g: Graph, kinds: Kinds): FactRules?

    /**
     * The generator of the `run` method of [g]'s class [className], written to [mv]. ([cw] is handed on to IrCodegen,
     * which writes nothing to it: the class is written after its code is generated, IrCodegen.emit.)
     */
    fun codegen(g: Graph, mv: MethodVisitor, kinds: Kinds, cw: ClassWriter, className: String): IrCodegen

    /** The parameters of [g]'s function where compiled code may call it directly (Graph.direct), or -1. */
    fun directParams(g: Graph): Int = -1

    /** The method [g]'s code is made in where it is not `run` ([EntryMethod]); null: `run`. */
    fun entryMethod(g: Graph): EntryMethod? = null

    /** The superclass of its code's classes (internal form): T2Code, or the language's subclass with its constructor. */
    val codeClass: String get() = "dev/mooner/neonjs/jit/opt/T2Code"

    /** The kind of a number held as a double ([directParams] of a graph with Graph.numResult). */
    val number: Byte get() = throw UnsupportedOperationException()

    /**
     * Writes `run` and the other T2Code.direct methods of class [name], calling [g]'s code, its Graph.codeMethod; with
     * [entryMethod], what the class has besides that method.
     */
    fun directEntries(g: Graph, cw: ClassWriter, name: String) {}

    /**
     * Writes what a class [name] of [g]'s code has besides its methods: fields, to [cw], and to [init], the end of its
     * constructor (the object in local 0, [Graph.data] in 1), what they are given there.
     */
    fun members(g: Graph, cw: ClassWriter, init: MethodVisitor, name: String) {}

    /** Whether some tier compiles [cb] (the JIT's policy asks: Jit.canCompile); a NO_JIT block stays interpreted. */
    fun canCompile(cb: CodeUnit): Boolean = cb.flags and CodeUnit.NO_JIT == 0

    /**
     * The most instructions of a block that is compiled (Jit.canCompile): the core's own limit (Jit.MAX_CODE_SIZE),
     * unless the language sets one for its code. A larger block takes longer to compile, with no check inside, on
     * the calling thread where the block is compiled there: the limit is what bounds that time.
     */
    val maxCodeSize: Int get() = dev.mooner.neonjs.jit.Jit.MAX_CODE_SIZE

    /**
     * Whether a method past the size every platform compiles stays whole where the platform compiles it all the same
     * (CodeDefiner.compilesMethod: on ART it takes the method's translation to tell). Otherwise such a method is split
     * at once, and the platform asked only where it cannot be.
     */
    val wholeIfCompiled: Boolean get() = true

    /**
     * Whether what this language's code calls most is small methods that the platform's JIT has to inline (a box, a
     * property's cell, an array's bounds): a method with a loop is then split before it is so large that HotSpot inlines
     * nothing into it (CodeDefiner.clipsInlining, [T2.ROOMY]).
     */
    val callsSmall: Boolean get() = false

    /** The source line of the statement at [pc] of [cb], for the line numbers of generated code (profilers); -1 if unknown. */
    fun lineAt(cb: CodeUnit, pc: Int): Int = -1

    /** The source name of [cb], for generated code's SourceFile (profilers); null if unknown. */
    fun sourceNameOf(cb: CodeUnit): String? = null

    /**
     * Whether an interpreted loop of [cb] gets it compiled and goes on in its code (Jit.loop), as its calls get it
     * compiled; JavaScript's eval code and module bodies are compiled at neither.
     */
    fun compilesAtLoops(cb: CodeUnit): Boolean = true

    /**
     * The baselines of [blocks], all of this language (ClassBackend; null where one has none): the tier's pipeline's
     * ([T2.compileBaselines]), unless the language has a baseline compiler of its own (JavaScript's T1).
     */
    fun compileBaselines(blocks: List<CodeUnit>, definer: CodeDefiner, tierUp: Boolean): List<CompiledCode?> =
        if (CodeDefiners.isUsable(definer)) T2.compileBaselines(blocks, definer, tierUp) else arrayOfNulls<CompiledCode>(blocks.size).asList()

    /**
     * Continues [f], an interpreted frame of this language, in its interpreter from its pc, and returns its result (a
     * loop whose later code declined the frame, VmDeopt.tierUp).
     */
    fun interpret(f: VmFrame): Any? = throw UnsupportedOperationException("${javaClass.simpleName} has no interpreter")

    /**
     * What [e], thrown by compiled code running [f], is as it leaves the frame (JavaScript's notes where in the frame it
     * was thrown); the records of the calls compiled inlined in [f] go ([dropInlined]).
     */
    fun leaveCompiled(e: Throwable, f: VmFrame): Throwable = e

    /** Drops the records of the calls compiled code ran inlined in [f] (the frame goes on in the interpreter). */
    fun dropInlined(f: VmFrame) {}

    /**
     * Writes the identity of constant [value] (GraphIdentity) where the language tells its own constants apart (its
     * singletons) and returns true; false for the core's way (by index in the constants, by value, by class and text).
     */
    fun constIdentity(value: Any, out: java.io.DataOutputStream): Boolean = false

    /**
     * Writes what the code may hold of constant [value], neither a number nor one of the language's singletons, besides
     * reading it from the constants: all a code generator asks of it (GraphIdentity).
     */
    fun constContent(value: Any, out: java.io.DataOutputStream) {}
}

/** The dialect of each code block. */
internal object Dialects {
    /** [cb]'s language: the dialect it names (the JS compiler gives its blocks [JsDialect]). */
    fun of(cb: CodeUnit): Dialect = cb.dialect as Dialect
}
