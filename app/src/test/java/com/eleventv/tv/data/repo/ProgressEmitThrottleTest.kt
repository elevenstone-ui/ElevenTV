package com.eleventv.tv.data.repo

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 刮削进度发射节流单测（2.3.9 / 审查 P2-6 表 P2-3）。
 */
class ProgressEmitThrottleTest {

    @Test
    fun `first item emits immediately then suppresses within the window`() {
        var now = 1_000L
        val throttle = ProgressEmitThrottle(200L) { now }
        assertTrue("首条进度必须立即发射", throttle.due(1))
        now = 1_100L
        assertFalse("时间窗内应合并，不逐条发射", throttle.due(2))
        assertFalse(throttle.due(3))
        now = 1_200L
        assertTrue("满一个时间窗后放行一条", throttle.due(4))
        now = 1_250L
        assertFalse(throttle.due(5))
        now = 1_400L
        assertTrue(throttle.due(6))
    }

    @Test
    fun `zero or negative counts never emit`() {
        val throttle = ProgressEmitThrottle(200L) { 1_000L }
        assertFalse(throttle.due(0))
        assertFalse(throttle.due(-3))
        assertTrue(throttle.due(1))
    }

    @Test
    fun `reset allows the next round to emit immediately`() {
        var now = 1_000L
        val throttle = ProgressEmitThrottle(200L) { now }
        assertTrue(throttle.due(1))
        now = 1_050L
        assertFalse(throttle.due(2))
        throttle.reset()
        assertTrue("新一轮首条必须立即发射", throttle.due(1))
    }
}
