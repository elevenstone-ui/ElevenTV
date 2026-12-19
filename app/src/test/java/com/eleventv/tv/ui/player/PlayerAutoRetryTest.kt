package com.eleventv.tv.ui.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自动重试延迟回调判定单测（2.3.7 / 审查 P1-4）：
 * 缓冲超时留下错误页后播放器真报可恢复 IO 错误时，重试必须仍能执行。
 */
class PlayerAutoRetryTest {

    @Test
    fun `normal buffering allows auto retry`() {
        assertTrue(
            shouldRunAutoRetry(released = false, errorIsNull = true, errorFromStall = false, generationMatches = true),
        )
    }

    @Test
    fun `stall error does not swallow auto retry`() {
        // 回归点：error != null 但来自缓冲超时（errorFromStall=true）→ 允许重试
        assertTrue(
            "缓冲超时提示不得吞掉自动重试",
            shouldRunAutoRetry(released = false, errorIsNull = false, errorFromStall = true, generationMatches = true),
        )
    }

    @Test
    fun `real player error blocks auto retry`() {
        // 真正的终局错误（errorFromStall=false）不能被延迟回调覆盖
        assertFalse(
            shouldRunAutoRetry(released = false, errorIsNull = false, errorFromStall = false, generationMatches = true),
        )
    }

    @Test
    fun `released or stale generation blocks auto retry`() {
        assertFalse(
            shouldRunAutoRetry(released = true, errorIsNull = true, errorFromStall = true, generationMatches = true),
        )
        assertFalse(
            "用户已换集/切解码器（generation 递增）时不得打断",
            shouldRunAutoRetry(released = false, errorIsNull = true, errorFromStall = true, generationMatches = false),
        )
    }
}
