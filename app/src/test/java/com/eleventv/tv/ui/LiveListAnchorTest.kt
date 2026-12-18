package com.eleventv.tv.ui

import com.eleventv.tv.ui.screens.liveListAnchorId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 直播中栏列表焦点锚点（2.2.35 修复「深列表播放后回收藏无法选择右侧列表」的配套纯逻辑）。
 *
 * 旧实现把 requester 挂在「focusedChannelId 或第一台」那一行上：
 * - 聚焦项被搜索筛掉 / 切栏残留旧 id 时，requester 直接悬空；
 * - 若那一行又恰好未参与组合（深滚动后切栏沿用旧滚动位置），requestFocus 静默失败。
 * 现在统一由 [liveListAnchorId] 选锚点，保证锚点永远是当前可见列表里的合法项。
 */
class LiveListAnchorTest {

    @Test
    fun `空列表没有锚点`() {
        assertNull(liveListAnchorId(null, emptyList()))
        assertNull(liveListAnchorId("ghost", emptyList()))
    }

    @Test
    fun `还没聚焦过时落在第一台`() {
        assertEquals("a", liveListAnchorId(null, listOf("a", "b", "c")))
    }

    @Test
    fun `聚焦台仍在可见列表里时优先回到它`() {
        assertEquals("b", liveListAnchorId("b", listOf("a", "b", "c")))
    }

    @Test
    fun `聚焦台被筛掉或切栏残留旧 id 时回落到第一台`() {
        // 搜索筛选后原聚焦台不在结果里：不能把 requester 留在不存在的 id 上
        assertEquals("x", liveListAnchorId("b", listOf("x", "y")))
        // 切栏残留旧栏目频道 id：同样回落到新列表第一台
        assertEquals("f1", liveListAnchorId("domestic-9", listOf("f1", "f2")))
    }
}
