package com.eleventv.tv.data.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 钉住 SMB 预读的自适应规则。
 *
 * 背景：预读块大小直接决定 SMB 吞吐上限（吞吐 ≈ 块 / 往返耗时）。2.1.88 把 512KB 提到
 * 1MB，用来喂 4K remux；但 SMB2 协商的 MaxReadSize 有的只有 512KB，服务端会**静默
 * 截断**而不是报错。所以降级规则必须满足三条：
 *
 * 1. 一次短读不算数（网络抖动、NAS 忙都可能短读一次），连续两次才认；
 * 2. 文件尾的短读**绝不能**触发降级，否则每播完一部片子就把上限降一档，下一部更慢；
 * 3. 降下去就不回升，避免「降—试探—再降」的来回折腾。
 */
class PrefetchPolicyTest {

    private fun eval(
        current: Int = PrefetchPolicy.BLOCK_BYTES,
        want: Int = PrefetchPolicy.BLOCK_BYTES,
        filled: Int,
        remaining: Long = Long.MAX_VALUE,
        streak: Int = 0,
    ) = PrefetchPolicy.evaluate(current, want, filled, remaining, streak)

    @Test
    fun `默认块是 1MB，降级下限 256KB`() {
        assertEquals(1024 * 1024, PrefetchPolicy.BLOCK_BYTES)
        assertEquals(256 * 1024, PrefetchPolicy.MIN_BYTES)
        // 下限必须小于默认值，否则「降级」反而会变大
        assertTrue(PrefetchPolicy.MIN_BYTES < PrefetchPolicy.BLOCK_BYTES)
    }

    @Test
    fun `读满时保持 1MB 并清零计数`() {
        val d = eval(filled = PrefetchPolicy.BLOCK_BYTES, streak = 1)
        assertEquals(PrefetchPolicy.BLOCK_BYTES, d.capBytes)
        assertEquals(0, d.shortStreak)
    }

    @Test
    fun `第一次短读只记数，不降级`() {
        val d = eval(filled = 512 * 1024, streak = 0)
        assertEquals(PrefetchPolicy.BLOCK_BYTES, d.capBytes)
        assertEquals(1, d.shortStreak)
    }

    @Test
    fun `连续两次只拿回一半就降到实际值`() {
        val first = eval(filled = 512 * 1024, streak = 0)
        val second = eval(
            current = first.capBytes,
            want = first.capBytes,
            filled = 504 * 1024,
            streak = first.shortStreak,
        )
        // 504KB 向下取整到 64KB 的倍数 = 448KB
        assertEquals(448 * 1024, second.capBytes)
        assertEquals(0, second.shortStreak)
    }

    @Test
    fun `文件尾的短读不触发降级`() {
        // 剩 100KB，请求量被夹到 100KB，读回 100KB 以下都是正常的
        val d = eval(want = 100 * 1024, filled = 100 * 1024, remaining = 100L * 1024, streak = 1)
        assertEquals(PrefetchPolicy.BLOCK_BYTES, d.capBytes)
        assertEquals(0, d.shortStreak)
    }

    @Test
    fun `文件尾连续短读也不降级`() {
        var cap = PrefetchPolicy.BLOCK_BYTES
        var streak = 0
        repeat(5) {
            val d = PrefetchPolicy.evaluate(
                current = cap,
                want = 80 * 1024,
                filled = 80 * 1024,
                remaining = 80L * 1024,
                streak = streak,
            )
            cap = d.capBytes
            streak = d.shortStreak
        }
        assertEquals(PrefetchPolicy.BLOCK_BYTES, cap)
    }

    @Test
    fun `读失败不参与降级`() {
        val d = eval(filled = -1, streak = 1)
        assertEquals(PrefetchPolicy.BLOCK_BYTES, d.capBytes)
        assertEquals(0, d.shortStreak)
    }

    @Test
    fun `降级不会低于 256KB`() {
        // 只拿回 40KB（小于下限），对齐后按 256KB 兜底
        val d = eval(filled = 40 * 1024, streak = 1)
        assertEquals(PrefetchPolicy.MIN_BYTES, d.capBytes)
    }

    @Test
    fun `降级后不会回升`() {
        // 已经是 448KB，这次读满 448KB 也只是清零计数，不会回到 1MB
        val d = eval(current = 448 * 1024, want = 448 * 1024, filled = 448 * 1024, streak = 0)
        assertEquals(448 * 1024, d.capBytes)
        assertEquals(0, d.shortStreak)
    }

    @Test
    fun `吞吐估算——1MB 才够 4K remux 的余量`() {
        // 吞吐 ≈ 块 / 往返耗时。40ms 往返是电视 SMB 的典型值
        fun mbps(bytes: Int, rttMs: Int) = bytes / 1024.0 / 1024.0 / (rttMs / 1000.0) * 8
        val old = mbps(512 * 1024, 40)
        val new = mbps(1024 * 1024, 40)
        assertTrue("旧 512KB 只有 ${old}Mbps，贴着 4K remux 码率", old < 110)
        assertTrue("新 1MB 应有 ${new}Mbps 的余量", new > 190)
    }
}
