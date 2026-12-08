package dev.mooner.neonwasm

import dev.mooner.neonjs.jit.opt.IrCodegen
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.FrameNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.LineNumberNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode

/**
 * A function's calls of [WasmRt]'s loads and stores, changed to the access where the instruction is (WasmCodegen,
 * the comment above its `bytes`): for a function whose blocks that ran most are put together as one method
 * (IrCodegen.hotCode), where a call would stay a call and the access in place is the JVM's own code.
 *
 * A call is changed where its arguments are each pushed as WasmCodegen pushes a value: a local or a constant, or
 * one of those as the other kind (an i32 held as a long, taken as an int: `LLOAD; L2I`). Any other stays a call.
 * The memory's push stays where it is, as the first instruction of its block if it is that: the splitter knows
 * blocks by those.
 */
internal object AccessInPlace : IrCodegen.HotCode {
    private const val MEM = "dev/mooner/neonwasm/WasmMemory"
    private const val VIEWS = "dev/mooner/neonwasm/LEViews"
    private const val VAR_HANDLE = "java/lang/invoke/VarHandle"

    /** A helper's access: its bytes, whether it stores, the view's field (null: a byte, the array's own), and what follows a load. */
    private class Access(val bytes: Int, val store: Boolean, val desc: String, val view: String?, val handle: String, val mask: Int)

    private val accesses = mapOf(
        "load32" to Access(4, false, "(L$MEM;II)I", "I32", "([BI)I", 0),
        "load64" to Access(8, false, "(L$MEM;II)J", "I64", "([BI)J", 0),
        "load16S" to Access(2, false, "(L$MEM;II)I", "I16", "([BI)S", 0),
        "load16U" to Access(2, false, "(L$MEM;II)I", "I16", "([BI)S", 0xFFFF),
        "load8S" to Access(1, false, "(L$MEM;II)I", null, "", 0),
        "load8U" to Access(1, false, "(L$MEM;II)I", null, "", 0xFF),
        "store32" to Access(4, true, "(L$MEM;III)V", "I32", "([BII)V", 0),
        "store64" to Access(8, true, "(L$MEM;IJI)V", "I64", "([BIJ)V", 0),
        "store16" to Access(2, true, "(L$MEM;III)V", "I16", "([BIS)V", 0),
        "store8" to Access(1, true, "(L$MEM;III)V", null, "", 0),
    )

    override fun apply(run: MethodNode, until: AbstractInsnNode?): Int {
        val list = run.instructions
        var changed = 0
        var insn = list.first
        while (insn != null && insn !== until) {
            val next = insn.next
            if (insn is MethodInsnNode && insn.opcode == INVOKESTATIC && insn.owner == WasmCodegen.RT) {
                val a = accesses[insn.name]
                if (a != null && a.desc == insn.desc && change(list, insn, a)) changed++
            }
            insn = next
        }
        return changed
    }

    /** The instruction before [insn] in the same run of code (null: a label is between them, or nothing is before it). */
    private fun before(insn: AbstractInsnNode): AbstractInsnNode? {
        var p = insn.previous
        while (p is LineNumberNode || p is FrameNode) p = p.previous
        return if (p == null || p.opcode < 0) null else p
    }

    /** The int [insn] pushes, if it is a constant's push. */
    private fun intOf(insn: AbstractInsnNode): Int? = when {
        insn.opcode in ICONST_M1..ICONST_5 -> insn.opcode - ICONST_0
        insn.opcode == BIPUSH || insn.opcode == SIPUSH -> (insn as IntInsnNode).operand
        insn is LdcInsnNode && insn.cst is Int -> insn.cst as Int
        else -> null
    }

    private fun plainInt(insn: AbstractInsnNode) = insn.opcode == ILOAD || intOf(insn) != null

    private fun plainLong(insn: AbstractInsnNode) =
        insn.opcode == LLOAD || insn.opcode == LCONST_0 || insn.opcode == LCONST_1 || insn is LdcInsnNode && insn.cst is Long

    /** The instructions of one value's push, [first] to [last]. */
    private class Push(val first: AbstractInsnNode, val last: AbstractInsnNode)

    /**
     * The push of an int (of a long, with [long]) that ends before [insn]: a local or a constant, or one of the other
     * kind and its conversion. Null: other code.
     */
    private fun pushBefore(insn: AbstractInsnNode, long: Boolean): Push? {
        val p = before(insn) ?: return null
        if (if (long) plainLong(p) else plainInt(p)) return Push(p, p)
        if (p.opcode != (if (long) I2L else L2I)) return null
        val q = before(p) ?: return null
        return if (if (long) plainInt(q) else plainLong(q)) Push(q, p) else null
    }

    private fun push(v: Int): AbstractInsnNode = when (v) {
        in -1..5 -> InsnNode(ICONST_0 + v)
        in Byte.MIN_VALUE..Byte.MAX_VALUE -> IntInsnNode(BIPUSH, v)
        in Short.MIN_VALUE..Short.MAX_VALUE -> IntInsnNode(SIPUSH, v)
        else -> LdcInsnNode(v)
    }

    private fun change(list: InsnList, call: MethodInsnNode, a: Access): Boolean {
        // the arguments, last first: the offset, a store's value, the address, the memory
        val offset = before(call) ?: return false
        val off = intOf(offset) ?: return false
        var p = offset
        if (a.store) p = (pushBefore(p, a.bytes == 8) ?: return false).first
        val address = pushBefore(p, false) ?: return false
        val memory = before(address.first) ?: return false
        if (memory.opcode != ALOAD) return false

        if (a.view != null) list.insertBefore(memory, FieldInsnNode(GETSTATIC, VIEWS, a.view, "L$VAR_HANDLE;"))
        list.insert(memory, FieldInsnNode(GETFIELD, MEM, "bytes", "[B"))
        // the index (WasmCodegen.index): the address, or a number out of every array's range
        val index = InsnList()
        if ((off.toLong() and 0xFFFFFFFFL) + a.bytes > Int.MAX_VALUE) {
            index.add(InsnNode(POP))
            index.add(InsnNode(ICONST_M1))
        } else if (off != 0) {
            index.add(push(off))
            index.add(InsnNode(IADD))
            var q = address.first
            while (true) {
                if (q.opcode >= 0) index.add(q.clone(null))
                if (q === address.last) break
                q = q.next
            }
            index.add(IntInsnNode(BIPUSH, 31))
            index.add(InsnNode(ISHR))
            index.add(InsnNode(IOR))
        }
        list.insert(address.last, index)
        list.remove(offset)
        val access = InsnList()
        when {
            a.view == null -> access.add(InsnNode(if (a.store) BASTORE else BALOAD))
            else -> {
                if (a.store && a.bytes == 2) access.add(InsnNode(I2S))
                access.add(MethodInsnNode(INVOKEVIRTUAL, VAR_HANDLE, if (a.store) "set" else "get", a.handle, false))
            }
        }
        if (a.mask != 0) {
            access.add(push(a.mask))
            access.add(InsnNode(IAND))
        }
        list.insertBefore(call, access)
        list.remove(call)
        return true
    }
}
