package com.eleventv.tv.data.util

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [PerfStats] 的格式与增量语义（2.2.30 / 性能路线图 Phase 0 基线）。
 *
 * 计数器是全局单例，每个用例前后重置，避免互相干扰。
 */
class PerfStatsTest {

    @Before
    fun setUp() = PerfStats.reset()

    @After
    fun tearDown() = PerfStats.reset()

    @Test
    fun `recordWrite 同时累计次数字节与耗时`() {
        PerfStats.recordWrite(bytes = 2048, durationMs = 12)
        PerfStats.recordWrite(bytes = 1024, durationMs = 8)

        assertEquals(2L, PerfStats.count(PerfStats.KEY_WRITE_COUNT))
        assertEquals(3072L, PerfStats.count(PerfStats.KEY_WRITE_BYTES))
        assertEquals(20L, PerfStats.count(PerfStats.KEY_WRITE_MS))
        assertEquals(0L, PerfStats.count(PerfStats.KEY_WRITE_FAIL))
    }

    @Test
    fun `失败写入单独计数，不计入成功次数`() {
        PerfStats.recordWriteFailure()

        assertEquals(1L, PerfStats.count(PerfStats.KEY_WRITE_FAIL))
        assertEquals(0L, PerfStats.count(PerfStats.KEY_WRITE_COUNT))
    }

    @Test
    fun `recordTask 按任务名累计次数与总耗时`() {
        PerfStats.recordTask("scrape", 1000)
        PerfStats.recordTask("scrape", 500)
        PerfStats.recordTask("scan", 200)

        assertEquals(2L, PerfStats.count("scrape.runs"))
        assertEquals(1500L, PerfStats.count("scrape.ms"))
        assertEquals(1L, PerfStats.count("scan.runs"))
        assertEquals(200L, PerfStats.count("scan.ms"))
    }

    @Test
    fun `delta 只列出发生变化的键并按名称排序`() {
        val before = PerfStats.snapshot()
        PerfStats.recordWrite(bytes = 100, durationMs = 5)
        PerfStats.recordTask("scrape", 250)

        val text = PerfStats.delta(before)

        assertEquals(
            "json.write.bytes=100, json.write.count=1, json.write.ms=5, scrape.ms=250, scrape.runs=1",
            text,
        )
    }

    @Test
    fun `没有变化时 delta 返回空串`() {
        val before = PerfStats.snapshot()
        assertEquals("", PerfStats.delta(before))
    }

    @Test
    fun `reset 清空全部计数器`() {
        PerfStats.recordWrite(bytes = 64, durationMs = 1)
        PerfStats.recordTask("scrape", 10)

        PerfStats.reset()

        assertTrue(PerfStats.snapshot().isEmpty())
        assertEquals(0L, PerfStats.count(PerfStats.KEY_WRITE_BYTES))
    }
}
