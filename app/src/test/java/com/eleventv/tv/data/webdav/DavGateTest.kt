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

    /**
     * P0-1：探测请求没归还探测位（例如 block() 抛出 XmlPullParserException 等未归类异常）
     * 时，等待者不能无限 50ms 轮询。超过 probeTimeoutMs 后由当前调用者接管探测。
     */
    @Test(timeout = 5_000)
    fun `探测位超时未归还会被后续请求接管`() {
        val clock = FakeClock()
        val g = DavGate(
            baseBackoffMs = 100,
            maxBackoffMs = 400,
            openAfterFailures = 3,
            openCooldownMs = 1_000,
            maxOpenCooldownMs = 2_000,
            giveUpAfterMs = 600_000,
            nowMs = { clock.now },
            sleepMs = { clock.sleep(it) },
            probeTimeoutMs = 500,
        )
        repeat(3) { g.onFailure("f$it", null) }
        g.awaitReadyBlocking() // 冷却 1000ms 后成为探测请求
        assertEquals(1_000L, clock.now)
        clock.sleeps.clear() // 只观察探测位丢失后的轮询

        // 探测位丢失：等待者先按 50ms 轮询，超过 500ms 后接管探测并立即返回（不再无限自旋）
        g.awaitReadyBlocking()
        assertTrue("等待应只按 50ms 轮询：${clock.sleeps}", clock.sleeps.all { it == 50L })
        assertTrue("应在超时后接管而不是无限等待：now=${clock.now}", clock.now <= 1_000L + 500L + 50L)
        assertTrue("确实经历了轮询：${clock.sleeps.size}", clock.sleeps.size >= 10)

        // 接管后探测成功即复位，后续请求不再等待
        g.onSuccess()
        val at = clock.now
        g.awaitReadyBlocking()
        assertEquals("成功后不再等待", at, clock.now)
    }

    /** P0-1：探测在途且持续失败超过 giveUpAfterMs 时，等待者快速失败而不是空转 */
    @Test(timeout = 5_000)
    fun `探测在途且已超放弃阈值时等待者快速失败`() {        val clock = FakeClock()
        val g = DavGate(
            baseBackoffMs = 100,
            maxBackoffMs = 400,
            openAfterFailures = 3,
            openCooldownMs = 1_000,
            maxOpenCooldownMs = 2_000,
            giveUpAfterMs = 500,
            nowMs = { clock.now },
            sleepMs = { clock.sleep(it) },
            probeTimeoutMs = 60_000,
        )
        repeat(3) { g.onFailure("f$it", null) }
        g.awaitReadyBlocking() // 成为探测：now = 1000，首败时间=0
        clock.now = 1_001
        // 仍在探测位（未超 60s）且已超过放弃阈值：等待者直接失败
        try {
            g.awaitReadyBlocking()
            fail("已超过 giveUpAfterMs 时应快速失败")
        } catch (e: DavException) {
            assertFalse("快速失败不应可重试", e.retryable)
        }
    }

    /** 2.4.4（审查 #3）：onSuccess() 唤醒正在退避的线程，不能让它睡满旧冷却窗口 */
    @Test(timeout = 5_000)
    fun `成功事件立即唤醒退避中的等待者而不必睡满冷却`() {
        val g = DavGate(
            baseBackoffMs = 30_000,
            maxBackoffMs = 30_000,
            openAfterFailures = 9,
            openCooldownMs = 30_000,
            maxOpenCooldownMs = 30_000,
            giveUpAfterMs = 120_000,
        )
        g.onFailure("f", null)
        val started = CountDownLatch(1)
        val done = CountDownLatch(1)
        val t = thread(isDaemon = true) {
            started.countDown()
            g.awaitReadyBlocking()
            done.countDown()
        }
        assertTrue(started.await(1, TimeUnit.SECONDS))
        var waiting = false
        for (i in 0 until 400) {
            val state = t.state
            if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) {
                waiting = true
                break
            }
            Thread.sleep(5)
        }
        assertTrue("等待线程应进入条件等待", waiting)

        val beginNs = System.nanoTime()
        g.onSuccess()
        assertTrue("onSuccess 应立即唤醒等待者", done.await(1, TimeUnit.SECONDS))
        val elapsedMs = (System.nanoTime() - beginNs) / 1_000_000L
        assertTrue("不应睡满 30s 冷却：elapsed=$elapsedMs", elapsedMs < 1_000)
        t.join(1_000)
    }

    /** 2.4.4（审查 #3）：单调时钟可能为负，持续失败判定与复位不能依赖「>= 0 / 0」哨兵 */
    @Test
    fun `负值单调时钟下持续失败判定与复位仍正常`() {
        var now = -1_000_000L
        val sleeps = mutableListOf<Long>()
        val g = DavGate(
            baseBackoffMs = 1_000,
            maxBackoffMs = 1_000,
            openAfterFailures = 9,
            openCooldownMs = 1_000,
            maxOpenCooldownMs = 1_000,
            giveUpAfterMs = 500,
            nowMs = { now },
            sleepMs = { sleeps += it; now += it },
        )
        g.onFailure("f1", null)
        g.awaitReadyBlocking()
        assertEquals("首次失败应睡满退避", listOf(1_000L), sleeps)

        g.onFailure("f2", null)
        try {
            g.awaitReadyBlocking()
            fail("负值时钟下超过 giveUpAfterMs 也应快速失败")
        } catch (e: DavException) {
            assertTrue("应带最后一次失败原因：${e.message}", e.message.orEmpty().contains("f2"))
            assertFalse(e.retryable)
        }
        g.onSuccess()
        g.awaitReadyBlocking()
        assertEquals("复位后不应再等待", listOf(1_000L), sleeps)
    }
}
