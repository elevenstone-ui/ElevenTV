package com.eleventv.tv.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [HomeFocusRules] 决策单测。
 *
 * 这些规则在 2.2 首页改版里是「上真机逐键试」试出来的，电视 adb 丢键让结论本身不可信。
 * 钉成单测之后，翻页回绕、落点优先级、滚不滚顶部这几条不必再靠遥控器验证。
 */
class HomeFocusRulesTest {

    // ---- 内容区入口：空态 > 主视觉 > 首行首卡 ----

    @Test
    fun `库空时入口给空态按钮而不是主视觉`() {
        assertEquals(
            HomeEntry.EMPTY_ACTION,
            HomeFocusRules.entry(emptyActionAvailable = true, heroCount = 0),
        )
    }

    @Test
    fun `库空但有主视觉时仍先给空态按钮`() {
        // 理论上不会同时成立（库空就没有条目），但优先级必须写死，
        // 否则数据短暂不一致时焦点会落到还没组合出来的按钮上
        assertEquals(
            HomeEntry.EMPTY_ACTION,
            HomeFocusRules.entry(emptyActionAvailable = true, heroCount = 6),
        )
    }

    @Test
    fun `有主视觉时入口给主按钮`() {
        assertEquals(
            HomeEntry.HERO_ACTION,
            HomeFocusRules.entry(emptyActionAvailable = false, heroCount = 6),
        )
    }

    @Test
    fun `没有主视觉时入口退回首行首卡`() {
        assertEquals(
            HomeEntry.NAV_CONTENT,
            HomeFocusRules.entry(emptyActionAvailable = false, heroCount = 0),
        )
    }

    // ---- 首行按上 ----

    @Test
    fun `首行按上回主视觉主按钮`() {
        assertEquals(HomeEntry.HERO_ACTION, HomeFocusRules.upFromFirstRow(heroCount = 6))
    }

    @Test
    fun `没有主视觉时首行按上还给顶部菜单`() {
        // 不能退成 NAV_CONTENT：内容入口就挂在首行首卡上，再落回自己等于把按键吃掉
        assertEquals(HomeEntry.NAV_TAB, HomeFocusRules.upFromFirstRow(heroCount = 0))
    }

    // ---- 主视觉翻页回绕 ----

    @Test
    fun `右移一页`() {
        assertEquals(1, HomeFocusRules.heroPage(current = 0, delta = 1, count = 6))
    }

    @Test
    fun `右移越过末页回绕到第一页`() {
        assertEquals(0, HomeFocusRules.heroPage(current = 5, delta = 1, count = 6))
    }

    @Test
    fun `左移越过首页回绕到末页`() {
        assertEquals(5, HomeFocusRules.heroPage(current = 0, delta = -1, count = 6))
    }

    @Test
    fun `只有一条时左右都不翻`() {
        assertEquals(HomeFocusRules.NO_PAGE, HomeFocusRules.heroPage(0, 1, count = 1))
        assertEquals(HomeFocusRules.NO_PAGE, HomeFocusRules.heroPage(0, -1, count = 1))
    }

    @Test
    fun `没有任何主视觉时翻页返回无页`() {
        assertEquals(HomeFocusRules.NO_PAGE, HomeFocusRules.heroPage(0, 1, count = 0))
    }

    @Test
    fun `连按右六次正好绕一圈回到起点`() {
        // 「6 个视频可以循环」这件事本身是需求，用累计模拟钉住
        var page = 0
        repeat(6) { page = HomeFocusRules.heroPage(page, 1, count = 6) }
        assertEquals(0, page)
    }

    @Test
    fun `连按左六次也绕回起点`() {
        var page = 3
        repeat(6) { page = HomeFocusRules.heroPage(page, -1, count = 6) }
        assertEquals(3, page)
    }

    // ---- 按 id 定位主视觉 ----

    @Test
    fun `按 entryId 定位到对应页`() {
        val ids = listOf("a", "b", "c")
        assertEquals(1, HomeFocusRules.heroIndexFor(ids, "b"))
    }

    @Test
    fun `不在主视觉里的条目返回无页`() {
        val ids = listOf("a", "b")
        assertEquals(HomeFocusRules.NO_PAGE, HomeFocusRules.heroIndexFor(ids, "z"))
    }

    @Test
    fun `没有返回意图时不去找页`() {
        assertEquals(HomeFocusRules.NO_PAGE, HomeFocusRules.heroIndexFor(listOf("a"), null))
    }

    // ---- 行在 LazyColumn 里的序号偏移 ----

    @Test
    fun `有主视觉时行序号整体后移一位`() {
        assertEquals(1, HomeFocusRules.rowItemIndex(rowIndex = 0, heroCount = 6))
        assertEquals(4, HomeFocusRules.rowItemIndex(rowIndex = 3, heroCount = 6))
    }

    @Test
    fun `没有主视觉时行序号就是原值`() {
        assertEquals(0, HomeFocusRules.rowItemIndex(rowIndex = 0, heroCount = 0))
        assertEquals(3, HomeFocusRules.rowItemIndex(rowIndex = 3, heroCount = 0))
    }

    @Test
    fun `不存在的行返回无页`() {
        assertEquals(HomeFocusRules.NO_PAGE, HomeFocusRules.rowItemIndex(rowIndex = -1, heroCount = 6))
    }

    // ---- 落点之后要不要滚回顶部 ----

    @Test
    fun `落主视觉主按钮要滚回顶部`() {
        // 不滚的话 bringIntoView 把按钮送到视口中部，主视觉顶部被推出屏幕，
        // 加高的 72dp 等于白加——这正是「高度看着没变」的成因
        assertTrue(HomeFocusRules.landingScrollsToTop(HomeEntry.HERO_ACTION))
    }

    @Test
    fun `落空态与内容首卡不滚顶部`() {
        assertFalse(HomeFocusRules.landingScrollsToTop(HomeEntry.EMPTY_ACTION))
        assertFalse(HomeFocusRules.landingScrollsToTop(HomeEntry.NAV_CONTENT))
        assertFalse(HomeFocusRules.landingScrollsToTop(HomeEntry.NAV_TAB))
    }

    // ---- 返回键之后要不要滚回顶部 ----

    @Test
    fun `首页焦点回到菜单后要滚回顶部`() {
        assertTrue(HomeFocusRules.returnScrollsToTop(Screen.Home, navHasFocus = true))
    }

    @Test
    fun `焦点还在内容区时不要抢着滚`() {
        // 卡片还持有焦点时滚，卡片 bringIntoView 会把列表拽回去，两边打架
        assertFalse(HomeFocusRules.returnScrollsToTop(Screen.Home, navHasFocus = false))
    }

    @Test
    fun `其它页面不碰首页的滚动`() {
        assertFalse(HomeFocusRules.returnScrollsToTop(Screen.Settings, navHasFocus = true))
        assertFalse(HomeFocusRules.returnScrollsToTop(Screen.Search, navHasFocus = true))
    }

    // ---- 空库扫描完成后要不要重新落焦（B-13-2） ----

    @Test
    fun `空库扫描完成翻成非空时要重新落焦`() {
        // 空态按钮落过焦后 focusRequested 已是 true，扫描中该按钮销毁；
        // 库变非空这一帧若不重置，焦点就丢了
        assertTrue(HomeFocusRules.shouldRelandAfterScan(wasEmpty = true, nowEmpty = false))
    }

    @Test
    fun `其余三种变化都不重新落焦`() {
        assertFalse(HomeFocusRules.shouldRelandAfterScan(wasEmpty = true, nowEmpty = true))
        assertFalse(HomeFocusRules.shouldRelandAfterScan(wasEmpty = false, nowEmpty = false))
        assertFalse(HomeFocusRules.shouldRelandAfterScan(wasEmpty = false, nowEmpty = true))
    }
}
