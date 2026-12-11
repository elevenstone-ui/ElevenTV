package com.eleventv.tv.data.store

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/**
 * 落盘闸门的 JVM 单测。
 *
 * 这一层是「内存已经改了、磁盘没改」的唯一防线，出错的表现是**重启后数据回退**，
 * 在真机上极难复现（要正好磁盘满 / 权限异常）。所以规则必须用测试钉死。
 */
class SaveGateTest {

    @Test
    fun `写盘返回 false 时视为失败且不推进版本`() = runBlocking {
        val gate = SaveGate()
        val attempted = Collections.synchronizedList(mutableListOf<Long>())

        val first = gate.write(gate.next()) {
            attempted += 1L
            false // 模拟 JsonStore.write 写失败（不抛异常，只返回 false）
        }
        assertFalse("block 返回 false 时闸门必须报失败", first)

        // 关键：版本号不能推进。否则下一次（更旧的）快照会被误判为过期直接丢弃，
        // 而磁盘上其实没有第一次的内容。
        val second = gate.write(gate.next()) {
            attempted += 2L
            true
        }
        assertTrue(second)
        assertEquals(listOf(1L, 2L), attempted)
    }

    @Test
    fun `失败后更旧的版本仍允许写盘`() = runBlocking {
        val gate = SaveGate()
        val v1 = gate.next()
        assertFalse(gate.write(v1) { false })

        // v1 失败后 written 仍是 0，任何一个版本都还有机会把内容写下去
        assertTrue(gate.write(gate.next()) { true })
    }

    @Test
    fun `已写入更新的快照时旧版本直接丢弃`() = runBlocking {
        val gate = SaveGate()
        val old = gate.next()
        val newer = gate.next()
        assertTrue(gate.write(newer) { true })

        var ran = false
        val result = gate.write(old) {
            ran = true
            true
        }
        assertTrue("过期快照被丢弃不算失败", result)
        assertFalse("过期快照不该再写一次盘", ran)
    }

    @Test
    fun `同一版本重复写只落一次`() = runBlocking {
        val gate = SaveGate()
        val v = gate.next()
        var writes = 0
        gate.write(v) { writes++; true }
        gate.write(v) { writes++; true }
        assertEquals(1, writes)
    }

    @Test
    fun `block 抛普通异常不向调用方抛且不推进版本`() = runBlocking {
        val gate = SaveGate()
        val failed = gate.write(gate.next()) { throw IllegalStateException("磁盘满") }
        assertFalse(failed)
        assertTrue("异常已被吞成失败结果，后续写入仍可继续", gate.write(gate.next()) { true })
    }

    @Test
    fun `block 抛取消异常必须继续向上抛`() {
        val gate = SaveGate()
        var caught: Throwable? = null
        try {
            runBlocking {
                gate.write(gate.next()) { throw CancellationException("用户停止") }
            }
        } catch (e: Throwable) {
            caught = e
        }
        assertTrue(
            "CancellationException 被当成「写失败」吞掉会让协程带着取消状态继续跑",
            caught is CancellationException,
        )
    }
}
