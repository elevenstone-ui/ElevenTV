package com.eleventv.tv.data.scan

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * 自适应并发限制器（2.2.32）：额度限制、失败降档、连续成功恢复、取消不丢名额。
 */
class ScanLimiterTest {

    @Test
    fun `初始额度限制并发且失败降档成功若干次后恢复`() = runBlocking {
        val limiter = AdaptiveLimiter(
            maxPermits = 4,
            initialPermits = 2,
            minPermits = 1,
            recoverAfterSuccesses = 3,
        )
        assertEquals(2, limiter.currentLimit)

        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        coroutineScope {
            repeat(6) {
                launch(Dispatchers.Default) {
                    limiter.withPermit {
                        val now = active.incrementAndGet()
                        peak.updateAndGet { maxOf(it, now) }
                        delay(30)
                        active.decrementAndGet()
                    }
                }
            }
        }
        assertTrue("峰值并发应不超过起始额度 2：${peak.get()}", peak.get() in 1..2)
        assertEquals("全部结束后不应残留名额", 0, limiter.activeCount)

        limiter.onFailure()
        assertEquals(1, limiter.currentLimit)
        limiter.onFailure()
        assertEquals("不应低于下限", 1, limiter.currentLimit)

        repeat(3) { limiter.onSuccess() }
        assertEquals(2, limiter.currentLimit)
        repeat(3) { limiter.onSuccess() }
        assertEquals(3, limiter.currentLimit)
        repeat(3) { limiter.onSuccess() }
        assertEquals(4, limiter.currentLimit)
        repeat(3) { limiter.onSuccess() }
        assertEquals("不应超过上限", 4, limiter.currentLimit)
    }

    @Test
    fun `取消排队中的等待者不会丢失名额`() = runBlocking {
        val limiter = AdaptiveLimiter(
            maxPermits = 1,
            initialPermits = 1,
            minPermits = 1,
            recoverAfterSuccesses = 100,
        )
        val entered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val first = launch(Dispatchers.Default) {
            limiter.withPermit {
                entered.complete(Unit)
                releaseFirst.await()
            }
        }
        entered.await()

        val waiter = launch(Dispatchers.Default) { limiter.withPermit { } }
        delay(50) // 让 waiter 进入排队
        waiter.cancelAndJoin()

        releaseFirst.complete(Unit)
        first.join()
        assertEquals("取消排队者不应泄漏名额", 0, limiter.activeCount)

        // 名额没丢：后续请求仍能在超时内拿到
        val ran = CompletableDeferred<Unit>()
        withTimeout(1_000) { limiter.withPermit { ran.complete(Unit) } }
        assertTrue(ran.isCompleted)
        assertEquals(0, limiter.activeCount)
    }

    @Test
    fun `路径层级换算与遍历深度一致`() {
        assertEquals(0, pathSegments(""))
        assertEquals(0, pathSegments("/"))
        assertEquals(1, pathSegments("TV"))
        assertEquals(2, pathSegments("TV/Show"))
        assertEquals(2, pathSegments("/TV/Show/"))
        // 失败目录补扫：根 "Video"（1 层）下的 "Video/TV/Show"（3 层）→ 深度 2
        assertEquals(2, (pathSegments("Video/TV/Show") - pathSegments("Video")).coerceAtLeast(0))
    }
}
