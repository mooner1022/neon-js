package dev.mooner.neonwasm

import dev.mooner.neonjs.runtime.ResourceLimitException
import dev.mooner.neonjs.runtime.VmConfig
import dev.mooner.neonwasm.WasmBytes.I32
import dev.mooner.neonwasm.WasmBytes.body
import dev.mooner.neonwasm.WasmBytes.bytes
import dev.mooner.neonwasm.WasmBytes.cat
import dev.mooner.neonwasm.WasmBytes.code
import dev.mooner.neonwasm.WasmBytes.export
import dev.mooner.neonwasm.WasmBytes.exports
import dev.mooner.neonwasm.WasmBytes.funcType
import dev.mooner.neonwasm.WasmBytes.funcs
import dev.mooner.neonwasm.WasmBytes.memory
import dev.mooner.neonwasm.WasmBytes.module
import dev.mooner.neonwasm.WasmBytes.section
import dev.mooner.neonwasm.WasmBytes.types
import dev.mooner.neonwasm.WasmBytes.u32
import dev.mooner.neonwasm.WasmBytes.vec
import dev.mooner.neonwasm.wasi.WasiError
import dev.mooner.neonwasm.wasi.WasiFs
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/**
 * Small modules that made the host allocate far more than they are, outside the allocation budget: a memory, tables,
 * declared locals, the value stack, WASI files.
 */
@Timeout(60)
class WasmLimitsTest {
    private fun context() = WasmContext(VmConfig().apply { maxAllocatedBytes = 64L shl 20; maxExecutionMillis = 10_000 })

    private fun usedMb(): Long {
        val r = Runtime.getRuntime()
        System.gc()
        return (r.totalMemory() - r.freeMemory()) shr 20
    }

    @Test
    fun anInitialMemoryIsCharged() {
        // 15 bytes: a memory of 32,767 pages (2 GiB)
        val m = WasmModule.decode(module(memory(32767)))
        assertThrows(ResourceLimitException::class.java) { context().instantiate(m) }
    }

    @Test
    fun tablesAreCharged() {
        // 20 tables of 10 million funcrefs
        val table = cat(bytes(0x70, 0x00), u32(10_000_000))
        val m = WasmModule.decode(module(section(4, vec(List(20) { table }))))
        assertThrows(ResourceLimitException::class.java) { context().instantiate(m) }
        // table.grow: -1 where the budget refuses
        val t = WasmTable(0x70, 0, -1)
        val ctx = context()
        ctx.agent.startLimits()
        assertEquals(-1, t.grow(9_000_000, null, ctx.agent))
        assertEquals(0, t.grow(10, null, ctx.agent))
    }

    @Test
    fun growEndsAtTheInstructionLimitRatherThanFailing() {
        // the reservation's work can reach the instruction limit: that ends the execution, it is not a refused grow
        val ctx = WasmContext(VmConfig().apply { maxStatements = 1 })
        ctx.agent.startLimits()
        val e = assertThrows(ResourceLimitException::class.java) { WasmMemory(MemType(Limits(0, -1))).grow(1024, ctx.agent) }
        assertEquals("Instruction limit exceeded", e.message)
        assertThrows(ResourceLimitException::class.java) { WasmTable(0x70, 0, -1).grow(9_000_000, null, ctx.agent) }
    }

    @Test
    fun declaredLocalsAreNotExpanded() {
        // 2,000 functions of 50,000 i32 locals each, 7 bytes apiece: 400 MB as arrays of their types
        val f = body(listOf(50_000 to I32), bytes(0x0B))
        val bytes = module(types(funcType(emptyList(), emptyList())), funcs(*IntArray(2000)), code(*Array(2000) { f }))
        val before = usedMb()
        val m = WasmModule.decode(bytes)
        assertTrue(usedMb() - before < 64, "decoding took ${usedMb() - before} MB")
        assertEquals(2000, m.codes.size)
    }

    @Test
    fun theValueStackIsChargedAndATrapWhenItFails() {
        // (func (export "f") (param i32) (local 50000 i32) local.get 0 (if (then local.get 0 i32.const 1 i32.sub call 0)))
        val f = body(listOf(50_000 to I32), bytes(0x20, 0, 0x04, 0x40, 0x20, 0, 0x41, 1, 0x6B, 0x10, 0, 0x0B, 0x0B))
        val m = WasmModule.decode(module(types(funcType(listOf(I32), emptyList())), funcs(0), exports(export("f", 0, 0)), code(f)))
        val inst = context().instantiate(m)
        assertThrows(ResourceLimitException::class.java) { inst.function("f")!!.call(2900) }
        // within the budget it runs
        inst.function("f")!!.call(10)
        // without a budget the stack is capped: a trap, not the host's OutOfMemoryError
        val unlimited = WasmContext(VmConfig().apply { maxCallDepth = 100_000 }).instantiate(m)
        assertEquals("call stack exhausted", assertThrows(WasmTrap::class.java) { unlimited.function("f")!!.call(2900) }.message)
    }

    @Test
    fun wasiFilesShareALimit() {
        val fs = WasiFs(maxBytes = 1L shl 20)
        val f = fs.addFile("a", ByteArray(0))
        // a write of four bytes at an offset near 2 GiB made an array of 2 GiB
        assertThrows(WasiError::class.java) { f.resize(2_147_483_000L) }
        f.resize(512 * 1024)
        val g = fs.addFile("b", ByteArray(0))
        assertThrows(WasiError::class.java) { g.resize(600 * 1024) }
        g.resize(256 * 1024)
        assertTrue(fs.usedBytes <= 1L shl 20)
    }
}
