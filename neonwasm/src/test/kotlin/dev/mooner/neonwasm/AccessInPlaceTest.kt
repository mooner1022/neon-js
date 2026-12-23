package dev.mooner.neonwasm

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * [AccessInPlace]: a call of one of [WasmRt]'s loads and stores, as WasmCodegen writes it, and the access the call is
 * changed to, on the same memory with the same address and offset. They read the same value, write the same bytes,
 * and fail for the same addresses, whatever the offset: the call with wasm's trap, the access with the JVM's
 * IndexOutOfBoundsException (which compiled code's caller makes the trap: WasmRt.outOfBounds).
 */
class AccessInPlaceTest {
    private class Loader : ClassLoader(AccessInPlaceTest::class.java.classLoader) {
        fun define(name: String, b: ByteArray): Class<*> = defineClass(name, b, 0, b.size)
    }

    private val MEM = "dev/mooner/neonwasm/WasmMemory"

    private fun push(v: Int) = when (v) {
        in -1..5 -> InsnNode(ICONST_0 + v)
        in Byte.MIN_VALUE..Byte.MAX_VALUE -> IntInsnNode(BIPUSH, v)
        in Short.MIN_VALUE..Short.MAX_VALUE -> IntInsnNode(SIPUSH, v)
        else -> LdcInsnNode(v)
    }

    /**
     * `static long f(WasmMemory, long address, long value)`: the helper [name]'s call with [off], the address taken
     * as an int local ([asLong] false: copied to one first) or as a long's low 32 bits, as an i32 held in a long is.
     */
    private fun method(name: String, desc: String, off: Int, asLong: Boolean): MethodNode {
        val m = MethodNode(ACC_PUBLIC or ACC_STATIC, "f", "(L$MEM;JJ)J", null, null)
        val il = m.instructions
        val store = desc.endsWith("V")
        val wide = desc.contains("J")
        // locals: 0 the memory, 1 the address, 3 the value, 5 the address as an int, 6 the value as an int
        il.add(VarInsnNode(LLOAD, 1)); il.add(InsnNode(L2I)); il.add(VarInsnNode(ISTORE, 5))
        il.add(VarInsnNode(LLOAD, 3)); il.add(InsnNode(L2I)); il.add(VarInsnNode(ISTORE, 6))
        il.add(VarInsnNode(ALOAD, 0))
        if (asLong) { il.add(VarInsnNode(LLOAD, 1)); il.add(InsnNode(L2I)) } else il.add(VarInsnNode(ILOAD, 5))
        if (store) {
            when {
                wide -> il.add(VarInsnNode(LLOAD, 3))
                asLong -> { il.add(VarInsnNode(LLOAD, 3)); il.add(InsnNode(L2I)) }
                else -> il.add(VarInsnNode(ILOAD, 6))
            }
        }
        il.add(push(off))
        il.add(MethodInsnNode(INVOKESTATIC, "dev/mooner/neonwasm/WasmRt", name, desc, false))
        when {
            store -> il.add(InsnNode(LCONST_0))
            !wide -> il.add(InsnNode(I2L))
        }
        il.add(InsnNode(LRETURN))
        return m
    }

    private fun define(loader: Loader, name: String, m: MethodNode): Method {
        val c = ClassNode()
        c.version = V1_8
        c.access = ACC_PUBLIC
        c.name = name
        c.superName = "java/lang/Object"
        c.methods.add(m)
        val w = ClassWriter(ClassWriter.COMPUTE_MAXS)
        c.accept(w)
        return loader.define(name, w.toByteArray()).getMethod("f", WasmMemory::class.java, Long::class.javaPrimitiveType, Long::class.javaPrimitiveType)
    }

    /** The call's result: a value, or what it failed with (the trap, or the JVM's exception of an index). */
    private fun run(f: Method, mem: WasmMemory, addr: Long, value: Long): Any = try {
        f.invoke(null, mem, addr, value) as Long
    } catch (e: InvocationTargetException) {
        when (val t = e.targetException) {
            is WasmTrap -> "out of bounds"
            is IndexOutOfBoundsException -> "out of bounds"
            else -> throw t
        }
    }

    private fun memory(): WasmMemory {
        val mem = WasmMemory(MemType(Limits(1, 1)))
        var x = 0x9E3779B9.toInt()
        for (i in mem.bytes.indices) {
            x = x * 1103515245 + 12345
            mem.bytes[i] = (x ushr 16).toByte()
        }
        return mem
    }

    @Test
    fun anAccessInPlaceIsTheHelpersCall() {
        assumeTrue(LE.USE_VAR_HANDLES)
        val helpers = listOf(
            "load32" to "(L$MEM;II)I", "load64" to "(L$MEM;II)J", "load16S" to "(L$MEM;II)I", "load16U" to "(L$MEM;II)I",
            "load8S" to "(L$MEM;II)I", "load8U" to "(L$MEM;II)I",
            "store32" to "(L$MEM;III)V", "store64" to "(L$MEM;IJI)V", "store16" to "(L$MEM;III)V", "store8" to "(L$MEM;III)V",
        )
        val size = WasmMemory.PAGE
        // offsets: none, small, the memory's last bytes and past them, the largest an array's index is, past 2^31
        val offsets = intArrayOf(0, 1, 8, 4096, size - 8, size - 1, size, Int.MAX_VALUE - 8, Int.MAX_VALUE, Int.MIN_VALUE, -8, -1)
        val addresses = longArrayOf(
            0, 1, 7, 8, 100, size - 9L, size - 8L, size - 7L, size - 4L, size - 3L, size - 2L, size - 1L, size.toLong(), size + 1L,
            Int.MAX_VALUE - 7L, Int.MAX_VALUE.toLong(), 0x80000000L, 0xFFFFFFF8L, 0xFFFFFFFFL,
            // (an i32 held in a long: only its low 32 bits are the address)
            0x1_0000_0000L, 0x7FFF_FFFF_0000_0010L, -1L shl 32,
        )
        val loader = Loader()
        var n = 0
        var compared = 0
        for ((name, desc) in helpers) for (off in offsets) for (asLong in listOf(false, true)) {
            // (the helper of any offset, with the address a long: what the other two are to do)
            val call = define(loader, "AccessCall${n}", method(name, desc, off, asLong))
            val near = if (off >= 0) define(loader, "AccessInLoop${n}", method(name + "InLoop", desc, off, asLong)) else null
            val changed = method(name, desc, off, asLong)
            assertEquals(1, AccessInPlace.apply(changed, null), "$name, offset $off")
            assertEquals(0, AccessInPlace.apply(changed, null), "$name, offset $off: changed once")
            val inPlace = define(loader, "AccessInPlace${n++}", changed)
            val m1 = memory()
            val m2 = memory()
            val m3 = memory()
            for (addr in addresses) {
                val value = 0x0123456789ABCDEFL * (addr + 3)
                val what = "$name(${java.lang.Long.toHexString(addr)}) + ${Integer.toHexString(off)}${if (asLong) ", a long" else ""}"
                val expected = run(call, m1, addr, value)
                assertEquals(expected, run(inPlace, m2, addr, value), what)
                assertArrayEquals(m1.bytes, m2.bytes, what)
                if (near != null) {
                    assertEquals(expected, run(near, m3, addr, value), what)
                    assertArrayEquals(m1.bytes, m3.bytes, what)
                }
                compared++
            }
        }
        assertEquals(helpers.size * offsets.size * 2 * addresses.size, compared)
    }

    /** A call whose arguments are not pushed as WasmCodegen pushes them stays a call. */
    @Test
    fun anyOtherCallStays() {
        val m = method("load32", "(L$MEM;II)I", 4, asLong = false)
        // the address computed in place: `ILOAD 5; ICONST_1; IADD` is no push of one value
        val address = m.instructions.toArray().last { it.opcode == ILOAD }
        m.instructions.insert(address, InsnNode(IADD))
        m.instructions.insert(address, InsnNode(ICONST_1))
        assertEquals(0, AccessInPlace.apply(m, null))
        // and what is past [until] is not looked at
        val plain = method("load32", "(L$MEM;II)I", 4, asLong = false)
        assertEquals(0, AccessInPlace.apply(plain, plain.instructions.first))
        assertEquals(1, AccessInPlace.apply(plain, null))
    }
}
