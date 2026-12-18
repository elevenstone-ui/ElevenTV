package com.eleventv.tv.data.webdav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * [DavGate] 退避/熔断行为（2.2.32）：用可注入的假时钟与睡眠验证等待时长与状态迁移，
 * 不依赖真实时间。
 */
class DavGateTest {

    private class FakeClock {
        var now = 0L
        val sleeps = mutableListOf<Long>()
        fun sleep(ms: Long) {
            sleeps += ms
            now += ms
        }
    }

    private fun gate(
        clock: FakeClock,
        baseBackoffMs: Long = 100,
        maxBackoffMs: Long = 400,
        openAfterFailures: Int = 3,
        openCooldownMs: Long = 1_000,
        maxOpenCooldownMs: Long = 2_000,
        giveUpAfterMs: Long = 60_000,
    ) = DavGate(
        baseBackoffMs = baseBackoffMs,
        maxBackoffMs = maxBackoffMs,
        openAfterFailures = openAfterFailures,
        openCooldownMs = openCooldownMs,
        maxOpenCooldownMs = maxOpenCooldownMs,
        giveUpAfterMs = giveUpAfterMs,
        nowMs = { clock.now },
        sleepMs = { clock.sleep(it) },
    )

    @Test
    fun `失败后指数退避成功一次即复位`() {
        val clock = FakeClock()
        val g = gate(clock)

        g.onFailure("f1", null)
        g.awaitReadyBlocking()
        assertEquals("首次失败等待 baseBackoff", 100L, clock.now)

        g.onFailure("f2", null)
        g.awaitReadyBlocking()
        assertEquals("第二次失败等待翻倍", 300L, clock.now)

        g.onSuccess()
        g.awaitReadyBlocking()
        assertEquals("成功后不再等待", 300L, clock.now)
    }

    @Test
    fun `连续失败进入熔断冷却并在成功后复位`() {
        val clock = FakeClock()
        val g = gate(clock)
        repeat(3) { g.onFailure("f$it", null) }
        assertTrue("连续失败达到阈值应开路", g.isOpen)

        g.awaitReadyBlocking()
        assertEquals("开路冷却后成为探测请求", 1_000L, clock.now)
        g.onSuccess()
        assertFalse("探测成功后应复位", g.isOpen)
        g.awaitReadyBlocking()
        assertEquals("复位后不再等待", 1_000L, clock.now)
    }

    @Test
    fun `探测失败后熔断冷却翻倍且封顶`() {
        val clock = FakeClock()
        val g = gate(clock)
        repeat(3) { g.onFailure("f$it", null) }
        g.awaitReadyBlocking() // now = 1000，成为探测
        g.onFailure("probe1", null) // 冷却 1000 → 2000
        g.awaitReadyBlocking()
        assertEquals(3_000L, clock.now)
        g.onFailure("probe2", null) // 冷却已是 2000，不再翻倍
        g.awaitReadyBlocking()
        assertEquals(5_000L, clock.now)
    }

    @Test
    fun `持续失败超时后冷却内快速失败冷却结束仍可探测恢复`() {
        val clock = FakeClock()
        val g = gate(clock, baseBackoffMs = 1_000, maxBackoffMs = 1_000, giveUpAfterMs = 500)
        g.onFailure("boom", null) // 退避 1000 → blockedUntil=1000
        // 已超过 giveUpAfterMs 但仍在冷却窗口内：直接拒绝，不再等待
        clock.now = 600
        try {
            g.awaitReadyBlocking()
            fail("超过 giveUpAfterMs 且仍在冷却窗口内应直接拒绝")
        } catch (e: DavException) {
            assertTrue("应带上最后一次失败原因：${e.message}", e.message.orEmpty().contains("boom"))
            assertFalse("放弃等待的错误不应可重试", e.retryable)
        }
        // 冷却结束后仍放行一个探测请求（服务恢复后可自行恢复）
        clock.now = 1_200
        g.awaitReadyBlocking()
        assertEquals("冷却结束后不应再睡眠", 1_200L, clock.now)
        g.onSuccess()
        g.awaitReadyBlocking()
        assertEquals("成功后完全复位", 1_200L, clock.now)
    }

    @Test
    fun `熔断后只放行一个探测其余等待`() {
        // 真实时钟 + 很短冷却：验证并发下的单探测语义
        val g = DavGate(
            baseBackoffMs = 10,
            maxBackoffMs = 20,
            openAfterFailures = 2,
            openCooldownMs = 20,
            maxOpenCooldownMs = 40,
            giveUpAfterMs = 10_000,
        )
        repeat(2) { g.onFailure("f", null) }
        assertTrue(g.isOpen)

        // 第一个调用等完冷却后成为探测
        g.awaitReadyBlocking()
        val passed = CountDownLatch(1)
        val t = thread {
            g.awaitReadyBlocking()
            passed.countDown()
        }
        assertFalse("探测未结束前第二个请求不能通过", passed.await(100, TimeUnit.MILLISECONDS))

        g.onSuccess()
        assertTrue("探测成功后等待者应被放行", passed.await(2, TimeUnit.SECONDS))
        t.join(2_000)
    }

    @Test
    fun `退避等待可被线程中断取消`() {
        val g = DavGate(
            baseBackoffMs = 10_000,
            openAfterFailures = 99,
            nowMs = { 0L },
        )
        g.onFailure("f", null)
        val err = AtomicReference<Throwable?>()
        val t = thread {
            try {
                g.awaitReadyBlocking()
            } catch (e: Throwable) {
                err.set(e)
            }
        }
        Thread.sleep(50)
        t.interrupt()
        t.join(2_000)
        assertTrue("被中断应抛 InterruptedIOException：${err.get()}", err.get() is InterruptedIOException)
    }
}
