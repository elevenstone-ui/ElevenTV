package com.eleventv.tv.data.model

import kotlinx.serialization.Serializable

/**
 * 结构化元信息项：模型只表达「有哪些信息、数值多少」，不带任何语言。
 *
 * 展示名由 UI 层按 [MediaKind.labelRes] 等资源拼接——纯数据层的函数（无 Context）
 * 产出的文案最容易漏在三语迁移里（2.2.8 之前 `Mappers.subtitleText` 与
 * `HomeFeed.metaOf` 都直接拼中文，切英文后界面仍显示「128 分钟 / 共 2 季」）。
 *
 * 从 `ui.HomeFeed` 下沉到数据层：首页主视觉（[HomeHero]）与海报卡副标题
 * （[TitleSummary.meta]）共用同一份语义契约。
 */
@Serializable
sealed interface MetaItem {
    /** 原样显示的文本：年份、刮削语言下的类型词 */
    data class Text(val value: String) : MetaItem

    /** 内容类型，展示名走 `kind_*` 资源 */
    data class Kind(val kind: MediaKind) : MetaItem

    /** 电影时长（分钟） */
    data class Minutes(val value: Int) : MetaItem

    /** 多季剧集的季数（「共 N 季」） */
    data class Seasons(val value: Int) : MetaItem

    /** 单季剧集所在的季号（「第 N 季」） */
    data class Season(val value: Int) : MetaItem

    /** 在库里的集数 */
    data class Episodes(val value: Int) : MetaItem
}
