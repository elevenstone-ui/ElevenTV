package com.eleventv.tv.ui

import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.Row

/**
 * 首页栏目（2.4.18）：哪些类型行显示、按什么顺序显示。
 *
 * 首页的「主视觉（继续观看）」和「最近添加」不参与这里的开关与排序——它们回答的是
 * 「上次看到哪」和「库里新进了什么」，对所有用户都成立；能自定义的只有下面的
 * 电影 / 剧集 / 动漫 / 综艺四个类型行。
 *
 * 设置里存的是 [keyOf] 生成的小写名字（和 `homeRows()` 里的行 id 一致），
 * 空列表表示默认顺序 / 全部显示，老配置不需要迁移。全部逻辑是纯函数，单测可钉。
 */
object HomeLayout {

    /** 首页类型行的默认顺序：电影 → 剧集 → 动漫 → 综艺 */
    val ALL_KINDS: List<MediaKind> = listOf(
        MediaKind.MOVIE,
        MediaKind.SERIES,
        MediaKind.ANIME,
        MediaKind.VARIETY,
    )

    fun keyOf(kind: MediaKind): String = kind.name.lowercase()

    /**
     * 解析保存的顺序：认识的类型按保存顺序排，漏掉的（老配置、手动改坏、将来新增的类型）
     * 按默认顺序补在后面，保证四个栏目一个不少。
     */
    fun orderedKinds(order: List<String>): List<MediaKind> {
        val known = order.mapNotNull { key -> ALL_KINDS.firstOrNull { keyOf(it) == key } }.distinct()
        return known + ALL_KINDS.filterNot { it in known }
    }

    /** 实际显示的栏目顺序：按 [orderedKinds]，去掉 [hidden] 里的。 */
    fun visibleKinds(order: List<String>, hidden: List<String>): List<MediaKind> {
        val hiddenSet = hidden.toSet()
        return orderedKinds(order).filterNot { keyOf(it) in hiddenSet }
    }

    /**
     * 把设置应用到 `homeRows()` 的结果上：非类型行（最近添加等）原样保留在最前，
     * 类型行按 [visibleKinds] 重排并去掉隐藏的。
     *
     * 用 `associateBy` 按 kind 查行，不依赖行 id 的字符串拼法。
     */
    fun apply(rows: List<Row>, order: List<String>, hidden: List<String>): List<Row> {
        val others = rows.filter { it.kind == null }
        val byKind = rows.mapNotNull { row -> row.kind?.let { it to row } }.toMap()
        return others + visibleKinds(order, hidden).mapNotNull { byKind[it] }
    }

    /** 打开 / 关掉一个栏目，返回新的隐藏列表。 */
    fun setVisible(hidden: List<String>, kind: MediaKind, visible: Boolean): List<String> {
        val key = keyOf(kind)
        val rest = hidden.filterNot { it == key }
        return if (visible) rest else rest + key
    }

    /**
     * 在当前**可见**顺序里把 [kind] 上移 / 下移 [delta] 位，返回新的完整顺序。
     *
     * 隐藏的栏目不挡路：只和相邻的可见栏目交换位置，隐藏项在完整顺序里的位置保持不动，
     * 这样重新打开隐藏栏目时它还在原来的地方。到头（或 delta 为 0）原样返回。
     */
    fun move(order: List<String>, hidden: List<String>, kind: MediaKind, delta: Int): List<String> {
        val full = orderedKinds(order).toMutableList()
        val keys = full.map { keyOf(it) }
        if (delta == 0) return keys
        val hiddenSet = hidden.toSet()
        val visible = full.filterNot { keyOf(it) in hiddenSet }
        val fromVisible = visible.indexOf(kind)
        if (fromVisible < 0) return keys
        val toVisible = (fromVisible + delta).coerceIn(0, visible.lastIndex)
        if (toVisible == fromVisible) return keys
        val from = full.indexOf(kind)
        val to = full.indexOf(visible[toVisible])
        if (from < 0 || to < 0) return keys
        val swapped = full[from]
        full[from] = full[to]
        full[to] = swapped
        return full.map { keyOf(it) }
    }
}
