package com.eleventv.tv.data.util

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [runCatchingCancellable] 的语义：吞业务异常、**不**吞取消。 */
class CancellationTest {

    @Test
    fun `成功值原样返回`() {
        val r = runCatchingCancellable { 42 }
        assertEquals(42, r.getOrNull())
    }

    @Test
    fun `业务异常收进 failure`() {
        val r = runCatchingCancellable<Int> { error("网络不通") }
        assertTrue(r.isFailure)
        assertEquals("网络不通", r.exceptionOrNull()?.message)
    }

    @Test
    fun `取消异常必须继续抛`() {
        var caught: Throwable? = null
        try {
            runCatchingCancellable<Int> { throw CancellationException("已取消") }
        } catch (e: Throwable) {
            caught = e
        }
        assertTrue(
            "被吞掉的取消会让循环带着取消状态继续跑完剩下的条目",
            caught is CancellationException,
        )
    }
}
