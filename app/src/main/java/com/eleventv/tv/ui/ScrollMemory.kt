package com.eleventv.tv.ui

import androidx.compose.runtime.staticCompositionLocalOf

/**
 * 首页横向行的滚动位置记忆。
 *
 * ## 为什么需要它
 *
 * 导航是自维护的栈，切页面时内容树整体重建——`rememberLazyListState()` 随组合销毁，
 * 用户从设置页退回首页，每一行都回到第 1 张。规范 7.3 要求「页面滚动位置、列表选中项目
 * 和焦点状态需要合理保存」，光靠返回时恢复焦点（`focusId`）只覆盖「进详情再退回」这一条
 * 路径，从别的页面回来仍会跳回行首。
 *
 * 这份记忆挂在路由层（`AppRoot`）而不是页面里，它的生命周期与整个应用一致；
 * 行组件只负责在字段变化时写入、首次组合时读回。
 *
 * 纯数据类，不持有 Compose 状态：写入来自 `snapshotFlow` 的副作用，单元测试可直接调用。
 */
class RowScrollMemory {

    private val positions = HashMap<String, Entry>()

    /** 记住某一行停在哪 */
    fun save(rowId: String, index: Int, offset: Int) {
        positions[rowId] = Entry(index, offset)
    }

    /** 读回某一行上次停的位置；没记录过返回 null（调用方按 0 处理） */
    fun restore(rowId: String): Entry? = positions[rowId]

    /** 清空（换用户/恢复备份后不该沿用旧位置） */
    fun clear() = positions.clear()

    data class Entry(val index: Int, val offset: Int)
}

/**
 * 横向行滚动位置的作用域。
 *
 * 用 CompositionLocal 而不是层层传参：需要它的只有首页的行，但首页 → TvRowSection
 * 中间还隔着若干组合层；取不到时（其它页面、预览、单测）组件必须退回「从行首开始」，
 * 不能因为没提供就崩。
 */
val LocalRowScrollMemory = staticCompositionLocalOf<RowScrollMemory?> { null }
