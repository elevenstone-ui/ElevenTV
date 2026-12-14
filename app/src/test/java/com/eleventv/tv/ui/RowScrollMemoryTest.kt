package com.eleventv.tv.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 横向行滚动位置的记忆。
 *
 * 页面的组合会随导航整体销毁，滚动位置只能存在路由层。这里钉住「写什么、读什么、
 * 没记录时返回 null」三条，避免以后有人把默认值改成 0 导致「明明存过却从头开始」。
 */
class RowScrollMemoryTest {

    @Test
    fun `没记录过的行返回 null`() {
        assertNull(RowScrollMemory().restore("continue"))
    }

    @Test
    fun `记录后能原样读回下标与偏移`() {
        val memory = RowScrollMemory()
        memory.save("movie", 7, 32)

        val entry = memory.restore("movie")
        assertEquals(7, entry?.index)
        assertEquals(32, entry?.offset)
    }

    @Test
    fun `同行再次保存会覆盖旧位置`() {
        val memory = RowScrollMemory()
        memory.save("movie", 7, 32)
        memory.save("movie", 2, 0)

        assertEquals(2, memory.restore("movie")?.index)
        assertEquals(0, memory.restore("movie")?.offset)
    }

    @Test
    fun `不同行互不影响`() {
        val memory = RowScrollMemory()
        memory.save("continue", 1, 0)
        memory.save("recent", 9, 12)

        assertEquals(9, memory.restore("recent")?.index)
        assertEquals(1, memory.restore("continue")?.index)
    }

    @Test
    fun `清空后所有行都回到未记录状态`() {
        val memory = RowScrollMemory()
        memory.save("recent", 3, 0)
        memory.clear()

        assertNull(memory.restore("recent"))
    }
}
