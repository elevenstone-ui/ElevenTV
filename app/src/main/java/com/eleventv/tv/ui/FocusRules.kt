package com.eleventv.tv.ui

import com.eleventv.tv.data.model.MediaKind

/**
 * 焦点落点的决策规则（纯函数，无 Compose / 无副作用）。
 *
 * ## 为什么要抽出来
 *
 * 2.1.93～2.1.95 连着三版都在改焦点：焦点环脱开、菜单上下键落点、详情页下键落最近播放。
 * 这些 bug 全靠真机截图肉眼验，改 A 处很容易碰坏 B 处（比如把「非首行上键」也改成跳菜单）。
 * 决策本身是纯逻辑，抽出来补单测后，"菜单↓→首卡 / 首行↑→当前标签 / 详情页↓→最近播放 /
 * 返回键两级"这四条规则就有回归保护，UI 层只剩"按决策请求焦点"的副作用。
 *
 * 这里只放**决策**：输入状态、输出"该落到哪 / 该做什么"。真正调 `requestFocus()`、
 * `scrollToItem()` 的副作用仍留在各个 Composable 里。
 */
object FocusRules {

    /**
     * 该页面对应的顶部菜单标签 id（内容首行按↑、返回键收焦点时都用它）。
     *
     * 注意纪录片（DOCUMENTARY）在媒体库里有独立的 Browse 页面，但顶部菜单没有该标签，
     * 已并入「剧集」——返回落点必须归到 series，否则 `initialFocusId` 找不到匹配项，
     * 焦点会掉回默认位置。这条映射历史上漏过一次，单测专门钉住。
     */
    fun navTabFor(screen: Screen): String = when (screen) {
        Screen.Home -> "home"
        is Screen.Browse -> if (screen.kind == MediaKind.DOCUMENTARY) {
            "series"
        } else {
            screen.kind.name.lowercase()
        }
        Screen.Settings -> "settings"
        Screen.Search -> "search"
        Screen.Live -> "live"
        Screen.Franchises, is Screen.FranchiseDetail -> "franchise"
        else -> "home"
    }

    /** 该页面是否显示顶部菜单（决定返回键走"两级返回"还是"逐层退栈"） */
    fun hasNavBar(screen: Screen): Boolean = screen is Screen.Home ||
        screen is Screen.Browse ||
        screen is Screen.Settings ||
        screen is Screen.Franchises ||
        screen is Screen.Search ||
        screen is Screen.Live

    /**
     * 返回键决策。顺序与 UI 严格一致，改动前先看 App.kt 的三条踩坑注释：
     * 1. 不能用栈深度判断是否"在根部"——顶层页入栈后栈大小就是 1；
     * 2. enabled 不能绑 confirmExit——弹窗开着时 handler 必须仍存活，否则按键穿透到桌面；
     * 3. 引导页必须吞掉返回，不能穿透。
     */
    fun backAction(
        confirmExit: Boolean,
        onboarding: Boolean,
        showNav: Boolean,
        navHasFocus: Boolean,
        home: Boolean,
        stackSize: Int,
    ): BackAction = when {
        confirmExit -> BackAction.CancelExit
        onboarding -> BackAction.Swallow
        showNav && !navHasFocus -> BackAction.FocusNavTab
        showNav && !home -> BackAction.GoHome
        home -> BackAction.ConfirmExit
        stackSize > 1 -> BackAction.PopStack
        else -> BackAction.HomeStack
    }

    /**
     * 详情页按↓时，横向选集列表应滚到的目标卡下标。
     * 有最近播放集就落在它上面；没播过（currentIndex = -1）落第一张。
     */
    fun episodeJumpTarget(currentIndex: Int): Int = currentIndex.coerceAtLeast(0)

    /**
     * 选集行在外层 LazyColumn 里的固定 item 序号。
     * overview 恒有，seasons 只在多季时出现，seasonOverview 恒有——
     * 多季时选集是第 3 项（index 3），单季时是第 2 项（index 2）。
     * 按↓必须先让外层滚到这里，内层 effect 才会组合（2.1.95 踩过的坑）。
     */
    fun episodesItemIndex(seasonCount: Int): Int = if (seasonCount > 1) 3 else 2
}

/** 返回键决策结果；UI 层只负责执行对应副作用 */
enum class BackAction {
    /** 退出确认框开着：返回 = 取消 */
    CancelExit,
    /** 引导页：吞掉，什么都不做 */
    Swallow,
    /** 焦点在内容区：先还给顶部菜单当前项，不切页 */
    FocusNavTab,
    /** 焦点已在菜单且非首页：回首页并把焦点落「首页」标签 */
    GoHome,
    /** 首页焦点已在菜单：弹退出确认 */
    ConfirmExit,
    /** 普通页面有上一页：退栈 */
    PopStack,
    /** 普通页面无上一页：回首页 */
    HomeStack,
}
