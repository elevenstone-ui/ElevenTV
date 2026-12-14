package com.eleventv.tv.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** [PosterGrid] 列数计算单测。写死过 6 列，回归就靠这里。 */
class PosterGridTest {

    @Test
    fun `1080p 电视算出来是 6 列`() {
        // 960dp 画布扣掉左右各 48dp 页边距 = 864dp
        assertEquals(6, PosterGrid.columns(availableWidthDp = 864f))
    }

    @Test
    fun `窄屏会自动减列而不是挤窄海报`() {
        // 720p 盒子的画布是 960x540dp 的一半左右
        assertEquals(3, PosterGrid.columns(availableWidthDp = 432f))
    }

    @Test
    fun `宽屏会加列但有上限`() {
        // 超宽屏不无限加列：超过 8 列遥控器横移太费劲
        assertEquals(PosterGrid.MAX_COLUMNS, PosterGrid.columns(availableWidthDp = 4000f))
    }

    @Test
    fun `刚好放得下时不多算一列`() {
        // 6 * 130 + 5 * 12 = 840 ≤ 840（available + gap = 852，span = 142，852/142 = 6）
        assertEquals(6, PosterGrid.columns(availableWidthDp = 840f))
        // 少 1dp 就只放得下 5 列
        assertEquals(5, PosterGrid.columns(availableWidthDp = 839f))
    }

    @Test
    fun `调大最小宽度会减少列数`() {
        assertEquals(5, PosterGrid.columns(availableWidthDp = 864f, minPosterWidthDp = 150f))
    }

    @Test
    fun `异常输入返回一列而不是崩掉`() {
        assertEquals(1, PosterGrid.columns(availableWidthDp = 0f))
        assertEquals(1, PosterGrid.columns(availableWidthDp = -100f))
        assertEquals(1, PosterGrid.columns(availableWidthDp = 864f, minPosterWidthDp = 0f))
    }
}
