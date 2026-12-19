package com.eleventv.tv.data.webdav

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

/**
 * [gateOutcomeOf] 单测（2.3.10 / 审查 P3-4）：协程取消不累计失败、不触发熔断；
 * 明确业务 4xx 视为服务器可达；其余按故障处理。
 */
class GateOutcomeTest {

    @Test
    fun `cancellation exception is cancelled even without interrupt flag`() {
        // 非 runInterruptible 的协程取消：中断位可能未置，旧实现会走 onFailure 累计失败
        assertEquals(
            GateOutcome.CANCELLED,
            gateOutcomeOf(CancellationException("cancelled"), interrupted = false),
        )
    }

    @Test
    fun `interrupted io failure is cancelled`() {
        assertEquals(GateOutcome.CANCELLED, gateOutcomeOf(IOException("socket closed"), interrupted = true))
    }

    @Test
    fun `retryable io failure is a gate failure`() {
        assertEquals(GateOutcome.FAILURE, gateOutcomeOf(IOException("timeout"), interrupted = false))
        assertEquals(
            GateOutcome.FAILURE,
            gateOutcomeOf(DavException("503", retryable = true), interrupted = false),
        )
    }

    @Test
    fun `non retryable dav exception means server is reachable`() {
        assertEquals(
            GateOutcome.SERVER_OK,
            gateOutcomeOf(DavException("401 Unauthorized", retryable = false), interrupted = false),
        )
    }

    @Test
    fun `unknown exception is a failure`() {
        assertEquals(
            GateOutcome.FAILURE,
            gateOutcomeOf(IllegalArgumentException("bad"), interrupted = false),
        )
    }
}
