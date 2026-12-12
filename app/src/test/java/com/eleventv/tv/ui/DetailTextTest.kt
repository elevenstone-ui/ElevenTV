package com.eleventv.tv.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 季简介去重：同一段话被刮削源同时填进整剧简介和季简介时，只显示一遍。
 */
class DetailTextTest {

    private val overview = "几个出身平凡的好友抓住机会，闯荡 20 世纪 70 年代的演艺圈。"

    @Test
    fun `整剧简介与季简介相同时不显示季简介`() {
        assertNull(DetailText.seasonOverview(overview, overview))
    }

    @Test
    fun `只差换行与空格也算同一段`() {
        val spaced = "几个出身平凡的好友抓住机会，\n  闯荡 20 世纪 70 年代的演艺圈。"
        assertNull(DetailText.seasonOverview(overview, spaced))
    }

    @Test
    fun `季简介不同则照常显示`() {
        val season = "本季讲他们第一次登台的那段日子。"
        assertEquals(season, DetailText.seasonOverview(overview, season))
    }

    @Test
    fun `没有季简介时不显示`() {
        assertNull(DetailText.seasonOverview(overview, null))
        assertNull(DetailText.seasonOverview(overview, "   "))
    }

    @Test
    fun `没有整剧简介时季简介照常显示`() {
        assertEquals("本季简介。", DetailText.seasonOverview(null, "本季简介。"))
    }

    @Test
    fun `两者都为空时不显示`() {
        assertNull(DetailText.seasonOverview(null, null))
        assertNull(DetailText.seasonOverview("", ""))
    }
}
