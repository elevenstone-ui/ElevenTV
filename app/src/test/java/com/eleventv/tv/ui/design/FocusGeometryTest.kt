package com.eleventv.tv.ui.design

import kotlin.math.max
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 焦点视觉的几何一致性。
 *
 * 这几个值之间是有算术关系的，历史上每一处都被改错过一次：
 *
 * - 光晕收了、进度条空隙没跟着算 → 带进度的卡片压住焦点环（2.1.82）；
 * - 内环与光晕都收细，反转控件（底色就是文字色）的焦点提示一起被削掉；
 * - 环粗于光晕，观感变成「贴了一条胶带」而不是「细边 + 衬底」。
 *
 * 单测把关系钉住，改任一常量时若破坏了另一处，这里直接红。
 */
class FocusGeometryTest {

    /** 卡片焦点态的放大倍数，与 Cards.kt 里 CARD_FOCUS_SCALE 一致（规范 5.2 区间 1.05–1.08） */
    private val maxCardScale = 1.06f

    @Test
    fun `环细于光晕——视觉是细边加衬底，不是一条胶带`() {
        assertTrue(
            "FocusRing(${D.FocusRing}) 不应粗于 FocusGlow(${D.FocusGlow})",
            D.FocusRing.value < D.FocusGlow.value,
        )
    }

    @Test
    fun `反转控件的光晕比普通控件粗`() {
        assertTrue(
            "反转控件底色与内环同色、内环隐形，光晕必须更粗：" +
                "FocusGlowInverted(${D.FocusGlowInverted}) 需 > FocusGlow(${D.FocusGlow})",
            D.FocusGlowInverted.value > D.FocusGlow.value,
        )
    }

    @Test
    fun `进度条空隙能同时容纳光晕与焦点放大溢出`() {
        // 取三处图片卡片的最大高度：放大时下沿溢出 = 高 × (scale-1) / 2
        val overflow = max(D.PosterH.value, max(D.WideH.value, D.EpisodeH.value)) *
            (maxCardScale - 1f) / 2f
        val needed = D.FocusGlow.value + overflow
        assertTrue(
            "CardBarGap(${D.CardBarGap}) 至少要 ${"%.2f".format(needed)}dp " +
                "（光晕 ${D.FocusGlow.value} + 放大溢出 ${"%.2f".format(overflow)}），" +
                "否则进度条会盖住图片底部的焦点环",
            D.CardBarGap.value >= needed,
        )
    }

    @Test
    fun `卡片标题间距足够放下进度条`() {
        assertTrue(
            "图片到标题的间距(${D.CardTextGap}) 必须大于进度条高度(${D.CardBar})，否则条会压到标题",
            D.CardTextGap.value > D.CardBar.value,
        )
    }

    @Test
    fun `焦点描边总宽落在规范的两 dp 附近`() {
        // 《Cinema 2.2》5.2：聚焦态「2dp 左右视觉描边」。这里把「内环 + 外光晕」当成总宽，
        // 允许 0.2dp 误差；换成单层 2.5dp 以上的粗环会在这里被挡下——那是「贴胶带」的观感。
        val total = D.FocusRing.value + D.FocusGlow.value
        assertTrue(
            "焦点描边总宽 ${total}dp 偏离 2dp 太多",
            total in 1.8f..2.4f,
        )
    }

    @Test
    fun `卡片放大倍数落在规范的 1_05 到 1_08 之间`() {
        assertTrue(
            "卡片焦点放大 $maxCardScale 不在规范区间 1.05–1.08",
            maxCardScale in 1.05f..1.08f,
        )
    }

    @Test
    fun `横向列表的余量放得下最宽卡片的单侧溢出`() {
        // 选集卡最宽（208dp），放大 4% 后单侧溢出 = 宽 × (scale-1) / 2，再加一圈光晕。
        // 这个余量是 LazyRow 视口外扩的量，不够就会把第一张卡的左半圈环切掉（详情页实测）。
        val widest = max(D.PosterW.value, max(D.WideW.value, D.EpisodeW.value))
        val overflow = widest * (maxCardScale - 1f) / 2f
        val needed = D.FocusGlow.value + overflow
        assertTrue(
            "FocusOverflowRoom(${D.FocusOverflowRoom}) 至少要 ${"%.2f".format(needed)}dp " +
                "（最宽卡 ${widest}dp 的放大溢出 ${"%.2f".format(overflow)} + 光晕 ${D.FocusGlow.value}），" +
                "否则列表首尾的焦点环会被视口切掉",
            D.FocusOverflowRoom.value >= needed,
        )
    }
}
