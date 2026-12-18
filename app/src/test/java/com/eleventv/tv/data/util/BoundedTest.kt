package com.eleventv.tv.data.util

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** 有界任务调度：worker 数限制、条目完整、取消传播（审查 2.2.27 P2）。 */
class BoundedTest {

    @Test
    fun `固定 worker 限制并发且每个条目恰好处理一次`() = runBlocking {
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val seen = ConcurrentHashMap.newKeySet<Int>()
        val items = (1..40).toList()

        runBounded(items, workers = 4) { i ->
            val now = active.incrementAndGet()
            maxActive.updateAndGet { maxOf(it, now) }
            try {
                Thread.sleep(20)
                seen += i
            } finally {
                active.decrementAndGet()
            }
        }

        assertEquals(items.toSet(), seen)
        assertTrue("并发不得超过 worker 数：${maxActive.get()}", maxActive.get() in 1..4)
        assertEquals("全部结束后不应有残留 worker", 0, active.get())
    }

    @Test
    fun `取消后不再领取新任务`() = runBlocking {
        val processed = AtomicInteger(0)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val job = launch {
            runBounded((1..100).toList(), workers = 2) {
                processed.incrementAndGet()
                if (!started.isCompleted) started.complete(Unit)
                gate.await()
            }
        }
        started.await()
        job.cancelAndJoin()
        assertTrue("取消后最多只应启动 worker 数个任务：${processed.get()}", processed.get() <= 2)
    }
}
