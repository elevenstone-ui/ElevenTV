package com.eleventv.tv.ui

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type

/**
 * 顶部菜单 ↔ 内容区 的焦点桥。
 *
 * ## 为什么需要它
 *
 * 遥控器的上下键默认走「空间搜索」：从顶部菜单按下键时，落点是**水平方向最近**的那张卡
 * （焦点停在 x≈600 的「电影」上，就落到第 3 列），而不是第一张；反过来从海报墙按上键，
 * 也会落到离得最近的那个菜单项（常常是「搜索」「设置」），而不是当前这一页对应的标签。
 * 两条都不是用户预期，光靠布局调不出来——必须显式指定落点。
 *
 * 于是两端各给一个出口：
 * - 菜单按下键 → [contentEntry]（各页挂在自己的第一张卡上）
 * - 内容第一行按上键 → [focusNavTab]（App 设成「聚焦当前页面对应的菜单项」）
 *
 * ## 为什么用 CompositionLocal
 *
 * 需要挂这两个行为的容器只有「首页的行」与「海报墙」两类，但它们的调用点散在 6 个页面，
 * 层层传参会把签名污染一遍；而且这是纯粹的焦点管道，与页面业务无关。
 *
 * 取不到（null）时组件必须退回默认空间导航，不能因为没提供就吞键——详情页、对话框
 * 这些没有顶部菜单的地方也在用同一批组件。
 */
class NavFocusState {

    /**
     * 「内容区入口」的焦点请求器。挂在哪由当前页的 [ContentEntryTarget] 决定：
     * 海报页挂第一张卡、搜索页挂输入框、设置页挂首按钮。
     *
     * 一个 FocusRequester 同一时刻只能挂在一个节点上——两处都挂时后挂的生效，
     * 前一个 requestFocus 会失败。所以不能让海报网格无条件占用它。
     */
    val contentEntry = FocusRequester()

    /** 把焦点交给当前页面对应的顶部菜单项；由 App 在组合时赋值 */
    var focusNavTab: () -> Unit = {}

    /**
     * 当前页的入口类型，由 App 在组合期同步更新（B-13-4：不再放在 SideEffect 里，
     * 避免换页首帧子组件读到上一页的值而多重组一次）。换页时 AppRoot 必然重组，
     * 子组件在本次组合里直接读到新值，因此不需要是可观察状态。
     */
    var contentEntryTarget: ContentEntryTarget = ContentEntryTarget.POSTER_FIRST

    /**
     * 当前页是否显示顶部菜单（[FocusRules.hasNavBar]）。
     *
     * 没有菜单的页面（合集/系列详情）首行按↑不能被 `focusNavTab()` 吞掉（B-07），
     * 由 [com.eleventv.tv.ui.components.TvPosterGrid] 据此决定是否拦截。
     */
    var hasNavBar: Boolean = true
}

val LocalNavFocus = staticCompositionLocalOf<NavFocusState?> { null }

/**
 * 把「按上键」的焦点交给当前页面对应的顶部菜单项。
 *
 * 挂在页面**第一行**的容器上（preview 先于子项收到事件，能盖过空间导航）。
 * 只有第一行该挂：更下面的行按上键应当先往上走一行，不能直接跳回菜单。
 *
 * 没提供 [LocalNavFocus] 时原样返回，按键继续走默认空间导航——详情页、对话框
 * 这些没有顶部菜单的地方也在用同一批组件。
 */
fun Modifier.upToNavTab(): Modifier = composed {
    val navFocus = LocalNavFocus.current ?: return@composed this
    onPreviewKeyEvent { e ->
        if (e.type == KeyEventType.KeyDown && e.key == Key.DirectionUp) {
            navFocus.focusNavTab()
            true
        } else {
            false
        }
    }
}
