package com.eleventv.tv.data.iptv

/**
 * 直播栏目。
 *
 * [FAVORITES] 是纯本地数据：用户在国内/全球里点星收藏的频道，存 [com.eleventv.tv.data.repo.ElevenRepository]
 * 的直播收藏状态流里，不进任何 M3U 源、不参与拉取/缓存。
 * 其余两个栏目各用独立的源 URL（`AppSettings.liveDomesticUrl` / `liveWorldUrl`），
 * 拉取、缓存、解析彼此独立，天然就是两栏，不用靠 group-title 去猜归属。
 */
enum class IptvTab {
    /** 收藏：用户手动点星加入的频道（本地持久化，不拉远端源） */
    FAVORITES,

    /** 国内频道，默认源是 iptv-org 的 cn.m3u */
    DOMESTIC,

    /** 全球频道，默认源是 iptv-org 全量 index.m3u */
    WORLD;

    val label: String
        get() = when (this) {
            FAVORITES -> "收藏"
            DOMESTIC -> "国内"
            WORLD -> "全球"
        }
}
