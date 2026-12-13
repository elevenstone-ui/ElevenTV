package com.eleventv.tv.ui

import com.eleventv.tv.data.model.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [FocusRules] 决策单测。
 *
 * 2.1.93～95 连改三版焦点，全靠真机截图肉眼验；这里把四条规则钉成回归保护：
 * 页面→标签映射、返回键两级、详情页下键落点、选集行外层滚动序号。
 */
class FocusRulesTest {

    // ---- 页面 → 顶部菜单标签 ----

    @Test
    fun `各页面映射到对应菜单标签`() {
        assertEquals("home", FocusRules.navTabFor(Screen.Home))
        assertEquals("settings", FocusRules.navTabFor(Screen.Settings))
        assertEquals("search", FocusRules.navTabFor(Screen.Search))
        assertEquals("live", FocusRules.navTabFor(Screen.Live))
        assertEquals("franchise", FocusRules.navTabFor(Screen.Franchises))
        assertEquals("franchise", FocusRules.navTabFor(Screen.FranchiseDetail("哈利波特")))
    }

    @Test
    fun `普通分类页标签用类型名小写`() {
        assertEquals("movie", FocusRules.navTabFor(Screen.Browse(MediaKind.MOVIE)))
        assertEquals("series", FocusRules.navTabFor(Screen.Browse(MediaKind.SERIES)))
    }

    @Test
    fun `纪录片归到剧集标签——顶部菜单没有纪录片项`() {
        // 这条漏过一次：返回焦点落不到任何标签，直接掉回默认位置
        assertEquals("series", FocusRules.navTabFor(Screen.Browse(MediaKind.DOCUMENTARY)))
    }

    @Test
    fun `详情页等无菜单页面回落到首页标签`() {
        assertEquals("home", FocusRules.navTabFor(Screen.Detail("t1")))
        assertEquals("home", FocusRules.navTabFor(Screen.Collection("动作", genre = "动作")))
        assertEquals("home", FocusRules.navTabFor(Screen.Onboarding))
    }

    @Test
    fun `hasNavBar 只认带顶部菜单的页面`() {
        assertTrue(FocusRules.hasNavBar(Screen.Home))
        assertTrue(FocusRules.hasNavBar(Screen.Settings))
        assertTrue(FocusRules.hasNavBar(Screen.Browse(MediaKind.MOVIE)))
        assertFalse(FocusRules.hasNavBar(Screen.Detail("t1")))
        assertFalse(FocusRules.hasNavBar(Screen.Collection("动作", genre = "动作")))
        assertFalse(FocusRules.hasNavBar(Screen.Onboarding))
    }

    @Test
    fun `设置二级页不挂顶部菜单且返回落回设置首页`() {
        // 规范 3.6 / 6：二级设置要有「返回上级设置」这一层
        val section = Screen.SettingsSection("playback")
        assertEquals("settings", FocusRules.navTabFor(section))
        // 挂了菜单的话 backAction 会命中 GoHome，直接从二级页掉到首页、跳过设置首页
        assertFalse(FocusRules.hasNavBar(section))
        assertEquals(
            BackAction.PopStack,
            FocusRules.backAction(
                confirmExit = false, onboarding = false,
                showNav = FocusRules.hasNavBar(section), navHasFocus = false,
                home = false, stackSize = 2,
            ),
        )
        // 菜单↓仍要落到设置页首卡（虽然二级页没菜单，规则保持一致不埋坑）
        assertEquals(ContentEntryTarget.FIRST_BUTTON, FocusRules.contentEntryTarget(section))
    }

    // ---- 返回键两级决策 ----

    @Test
    fun `退出确认框开着时返回等于取消`() {
        // 优先级最高：即使同时处于首页、焦点在菜单，也是先取消弹窗
        assertEquals(
            BackAction.CancelExit,
            FocusRules.backAction(confirmExit = true, onboarding = false,
                showNav = true, navHasFocus = true, home = true, stackSize = 1),
        )
    }

    @Test
    fun `引导页吞掉返回不穿透到桌面`() {
        assertEquals(
            BackAction.Swallow,
            FocusRules.backAction(confirmExit = false, onboarding = true,
                showNav = false, navHasFocus = false, home = false, stackSize = 3),
        )
    }

    @Test
    fun `焦点在内容区时先把焦点还给菜单不切页`() {
        // 剧集海报墙按返回 → 焦点落「剧集」，而不是跳回首页
        assertEquals(
            BackAction.FocusNavTab,
            FocusRules.backAction(confirmExit = false, onboarding = false,
                showNav = true, navHasFocus = false, home = false, stackSize = 1),
        )
    }

    @Test
    fun `焦点在菜单且非首页时回首页`() {
        assertEquals(
            BackAction.GoHome,
            FocusRules.backAction(confirmExit = false, onboarding = false,
                showNav = true, navHasFocus = true, home = false, stackSize = 1),
        )
    }

    @Test
    fun `首页焦点在菜单时弹退出确认`() {
        assertEquals(
            BackAction.ConfirmExit,
            FocusRules.backAction(confirmExit = false, onboarding = false,
                showNav = true, navHasFocus = true, home = true, stackSize = 1),
        )
    }

    @Test
    fun `普通页面有上一页退栈无上一页回首页`() {
        assertEquals(
            BackAction.PopStack,
            FocusRules.backAction(confirmExit = false, onboarding = false,
                showNav = false, navHasFocus = false, home = false, stackSize = 3),
        )
        assertEquals(
            BackAction.HomeStack,
            FocusRules.backAction(confirmExit = false, onboarding = false,
                showNav = false, navHasFocus = false, home = false, stackSize = 1),
        )
    }

    @Test
    fun `顶层页栈大小为1也走GoHome而不是靠栈深度判断`() {
        // 踩过的坑：顶层页入栈后 size=1，拿 size>1 判断"在根部"会误判
        assertEquals(
            BackAction.GoHome,
            FocusRules.backAction(confirmExit = false, onboarding = false,
                showNav = true, navHasFocus = true, home = false, stackSize = 1),
        )
    }

    // ---- 详情页下键落点 ----

    @Test
    fun `有最近播放集落到那一集没播过落第一张`() {
        assertEquals(0, FocusRules.episodeJumpTarget(0))
        assertEquals(20, FocusRules.episodeJumpTarget(20))
        // currentIndex = -1 表示没找到播放记录
        assertEquals(0, FocusRules.episodeJumpTarget(-1))
    }

    @Test
    fun `选集行外层滚动序号多季为3单季为2`() {
        assertEquals(3, FocusRules.episodesItemIndex(2))
        assertEquals(3, FocusRules.episodesItemIndex(5))
        assertEquals(2, FocusRules.episodesItemIndex(1))
        assertEquals(2, FocusRules.episodesItemIndex(0))
    }

    // ---- 菜单↓的内容入口（2.1.98 修复：搜索框/设置页被海报网格夹死）----

    @Test
    fun `搜索页入口落输入框不再被海报网格抢走`() {
        // 菜单↓→海报第一卡、海报↑→菜单，会把搜索框和筛选 chip 两头夹死
        assertEquals(ContentEntryTarget.SEARCH_FIELD, FocusRules.contentEntryTarget(Screen.Search))
    }

    @Test
    fun `设置页入口落首按钮才能逐项下移并滚动`() {
        assertEquals(ContentEntryTarget.FIRST_BUTTON, FocusRules.contentEntryTarget(Screen.Settings))
    }

    @Test
    fun `首页入口落在主视觉主按钮上`() {
        // 2.2 起首页第一可交互元素是主视觉的「播放/继续观看」，不是第一行首卡。
        // 媒体库没有可用背景图时首页不出主视觉，由 HomeScreen 把入口改挂回首卡或空态按钮。
        assertEquals(ContentEntryTarget.HERO_ACTION, FocusRules.contentEntryTarget(Screen.Home))
    }

    @Test
    fun `其余带菜单页面入口仍是海报首卡`() {
        assertEquals(ContentEntryTarget.POSTER_FIRST, FocusRules.contentEntryTarget(Screen.Browse(MediaKind.MOVIE)))
        assertEquals(ContentEntryTarget.POSTER_FIRST, FocusRules.contentEntryTarget(Screen.Franchises))
        assertEquals(ContentEntryTarget.POSTER_FIRST, FocusRules.contentEntryTarget(Screen.Live))
    }
}
