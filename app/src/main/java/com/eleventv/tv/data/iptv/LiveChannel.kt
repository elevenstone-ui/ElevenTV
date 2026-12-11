package com.eleventv.tv.data.iptv

import kotlinx.serialization.Serializable

/**
 * 一个直播频道。
 *
 * 来自 M3U 播放列表（`#EXTINF` 行 + 流 URL）。[id] 由台名与流 URL 的稳定哈希算出，
 * 同一频道每次拉取得到同一个 id，「最近看的台」这类记录才不会失联。
 *
 * 与本地媒体库的 [com.eleventv.tv.data.model.LibraryEntry] 刻意分开：直播流没有
 * 文件、没有季集、没有刮削元数据，塞进 `LibraryEntry` 会让那一堆字段全部悬空。
 */
@Serializable
data class LiveChannel(
    /** 形如 `sha1(name|url)`，全局稳定 */
    val id: String,
    /** 台名，来自 `#EXTINF` 逗号后或 `tvg-name` */
    val name: String,
    /** 台标图（`tvg-logo`），可能为空 */
    val logo: String = "",
    /** 频道分组（`group-title`），可能为空；国内/全球两栏靠它或源 URL 区分 */
    val group: String = "",
    /** 语言（`tvg-language`），可能为空 */
    val language: String = "",
    /** 直播流 URL（多为 HLS `.m3u8`） */
    val url: String,
)
