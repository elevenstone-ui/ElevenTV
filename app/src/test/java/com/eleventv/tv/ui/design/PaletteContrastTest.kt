package com.eleventv.tv.ui.design

import androidx.compose.ui.graphics.Color
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 配色可读性守门测试。
 *
 * 浅色主题最容易出的不是"难看"，而是**看不见**：把深色那套品牌色直接搬白底上，
 * Mint 只有 1.67:1、Gold 1.77:1（WCAG AA 正文要求 4.5:1），角标和状态文字全糊掉。
 *
 * 这里把两套配色的关键对照固定下来，以后谁调色值调过头，单测先红。
 * 阈值：主/次文字 4.5:1（AA 正文）；弱文字（10–11sp 角标、元信息）4.0:1；
 * 浅色的功能色要能直接当文字用，所以也按 4.5:1 卡。
 */
class PaletteContrastTest {

    private fun channel(c: Float): Float =
        if (c <= 0.03928f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)

    private fun luminance(c: Color): Float =
        0.2126f * channel(c.red) + 0.7152f * channel(c.green) + 0.0722f * channel(c.blue)

    private fun contrast(a: Color, b: Color): Float {
        val la = luminance(a)
        val lb = luminance(b)
        return (max(la, lb) + 0.05f) / (min(la, lb) + 0.05f)
    }

    private fun assertAtLeast(ratio: Float, expected: Float, what: String) {
        // JUnit4 的签名是 (message, condition)，消息在前
        assertTrue(
            "$what 对比度只有 %.2f:1，低于 %.1f:1".format(ratio, expected),
            ratio >= expected,
        )
    }

    @Test
    fun `深色主次文字在页底与卡片上都达标`() {
        listOf("页底" to DarkPalette.ink0, "卡片" to DarkPalette.ink1).forEach { (where, bg) ->
            assertAtLeast(contrast(DarkPalette.text1, bg), 4.5f, "深色 text1 压在$where")
            assertAtLeast(contrast(DarkPalette.text2, bg), 4.5f, "深色 text2 压在$where")
            // 弱文字：现状 4.2/4.1，是既有的视觉基线，不为了过 AA 去提亮深色主题
            assertAtLeast(contrast(DarkPalette.text3, bg), 4.0f, "深色 text3 压在$where")
        }
    }

    @Test
    fun `浅色主次文字在页底与卡片上都达标`() {
        listOf("页底" to LightPalette.ink0, "卡片" to LightPalette.ink1).forEach { (where, bg) ->
            assertAtLeast(contrast(LightPalette.text1, bg), 4.5f, "浅色 text1 压在$where")
            assertAtLeast(contrast(LightPalette.text2, bg), 4.5f, "浅色 text2 压在$where")
            assertAtLeast(contrast(LightPalette.text3, bg), 4.5f, "浅色 text3 压在$where")
        }
    }

    @Test
    fun `浅色功能色可以直接当文字用`() {
        val bgs = listOf("卡片" to LightPalette.ink1, "页底" to LightPalette.ink0)
        bgs.forEach { (where, bg) ->
            assertAtLeast(contrast(LightPalette.brand, bg), 4.5f, "浅色 brand 压在$where")
            assertAtLeast(contrast(LightPalette.mint, bg), 4.5f, "浅色 mint 压在$where")
            assertAtLeast(contrast(LightPalette.gold, bg), 4.5f, "浅色 gold 压在$where")
            assertAtLeast(contrast(LightPalette.error, bg), 4.5f, "浅色 error 压在$where")
            assertAtLeast(contrast(LightPalette.brand2, bg), 4.5f, "浅色 brand2 压在$where")
        }
    }

    @Test
    fun `深色文字压在品牌色上仍是浅色`() {
        // onPrimary = ink0 的成对反转：品牌色是中等明度，压上去的字必须是「底色」那一端
        assertAtLeast(contrast(DarkPalette.ink0, DarkPalette.brand), 4.5f, "深色 onBrand")
        assertAtLeast(contrast(LightPalette.ink0, LightPalette.brand), 4.5f, "浅色 onBrand")
    }

    @Test
    fun `两套主题的层数一致`() {
        // 结构守门：让两套 palette 的字段数量与占位色数量保持同步，
        // 以后加令牌只加一边会在这里报出来
        assertTrue(DarkPalette.placeholder.size == LightPalette.placeholder.size)
        assertTrue(DarkPalette.placeholder.isNotEmpty())
    }
}
