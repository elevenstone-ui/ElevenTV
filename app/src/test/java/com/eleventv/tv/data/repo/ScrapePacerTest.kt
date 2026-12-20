package com.eleventv.tv.data.repo

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 刮削中途落盘的「条数 + 时间窗」双阈值节流（2.2.30 / 性能路线图 S1）。
 */
class ScrapePacerTest {

    @Test
    fun `未达到批大小不落盘`() {
        val pacer = ScrapePacer(batch = 100, minIntervalMs = 10_000L, clock = { 1_000L })

        assertFalse(pacer.due(0))
        assertFalse(pacer.due(1))
        assertFalse(pacer.due(99))
    }

    @Test
    fun `首次满批立即放行，不受时间窗限制`() {
        var now = 100_000L
        val pacer = ScrapePacer(batch = 100, minIntervalMs = 10_000L, clock = { now })

        assertTrue(pacer.due(100))
    }

    @Test
    fun `时间窗内即使满批也先攒着`() {
        var now = 100_000L
        val pacer = ScrapePacer(batch = 100, minIntervalMs = 10_000L, clock = { now })

        assertTrue(pacer.due(100))
        now += 9_999L
        assertFalse("距上次落盘不足 10s，应继续攒批", pacer.due(200))
        now += 1L
        assertTrue("满 10s 后应放行", pacer.due(300))
    }

    /** 2.4.4（审查 #11）：时间窗后按距上次落盘的增量判 batch，不再等 batch 整数倍 */
    @Test
    fun `时间窗后非整批完成数也能立即落盘`() {
        var now = 100_000L
        val pacer = ScrapePacer(batch = 100, minIntervalMs = 10_000L, clock = { now })
        assertTrue(pacer.due(100))
        now += 9_999L
        assertFalse("时间窗未到", pacer.due(250))
        now += 1L
        assertTrue("满窗后累计已增 150 条，应放行（旧实现要等到 300）", pacer.due(250))
        now += 1_000L
        assertFalse("距上次落盘仅增 80 条，不足 batch", pacer.due(330))
        now += 9_000L
        assertTrue("满窗且增量达 batch，应放行", pacer.due(360))
    }

    @Test
    fun `reset 后本轮首次满批重新立即放行`() {
        val now = 100_000L
        val pacer = ScrapePacer(batch = 100, minIntervalMs = 10_000L, clock = { now })

        assertTrue(pacer.due(100))
        assertFalse(pacer.due(200))

        pacer.reset()
        assertTrue("新一轮刮削不应被上一轮的时间戳压住", pacer.due(100))
    }

    @Test
    fun `多个 worker 同时满批只有一个被放行`() {
        val threads = 8
        val pacer = ScrapePacer(batch = 100, minIntervalMs = 10_000L, clock = { 1_000L })
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val results = Collections.synchronizedList(ArrayList<Boolean>())
        val done = CountDownLatch(threads)
        try {
            repeat(threads) {
                pool.execute {
                    try {
                        start.await()
                        results += pacer.due(100)
                    } catch (_: InterruptedException) {
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue("等待并发放行超时", done.await(5, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }

        assertEquals("同一时刻只能放行一次落盘", 1, results.count { it })
    }
}
