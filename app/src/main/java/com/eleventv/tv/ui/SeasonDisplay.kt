package com.eleventv.tv.ui

/**
 * 特别篇（第 0 季）与集号角标的展示规则（2.4.18）。
 *
 * 刮削源（TMDB）把特别篇放在第 0 季，集号从 1 开始（S00E01）。以前详情页把它当成
 * 「第 0 季」排在季标签最前面、集号显示成 `S0E01`，和正片混在一起还看不出是特别篇。
 * 这里统一成：季标签叫「特别篇」并排最后，集号用 `SP01`（SP 本身就说明不是正片，
 * 不再带季前缀）。
 */
object SeasonDisplay {

    /** 季标签顺序：特别篇（第 0 季）排最后，其余按季号升序 */
    fun ordered(seasons: List<Int>): List<Int> =
        seasons.distinct().sortedBy { if (it == 0) Int.MAX_VALUE else it }

    fun isSpecials(season: Int): Boolean = season == 0

    /** 正片季（排除第 0 季特别篇）：算「共 N 季」「第 N 季」时不能把特别篇算进去 */
    fun regular(seasons: List<Int>): List<Int> = seasons.filterNot { it == 0 }

    /**
     * 集号角标：特别篇（第 0 季）用 `SP01`；0 号集（特别篇但季号未知或已标季）
     * 沿用 `Sp` / `S2Sp`；单季 `E03`，多季 `S2E03`。
     *
     * 2.4.19：一文件多集（[episodeTo] > [episodeNumber]）写成范围，如 `E01-02`、
     * `S1E01-02`、`SP01-02`。
     */
    fun episodeBadge(
        seasonNumber: Int,
        episodeNumber: Int,
        seasonCount: Int,
        episodeTo: Int? = null,
    ): String {
        val last = episodeTo?.takeIf { it > episodeNumber }
        if (seasonNumber == 0) {
            val head = if (episodeNumber <= 0) "SP" else "SP" + episodeNumber.toString().padStart(2, '0')
            return if (last != null) "$head-${last.toString().padStart(2, '0')}" else head
        }
        if (episodeNumber == 0) {
            return if (seasonCount > 1 || seasonNumber > 1) "S${seasonNumber}Sp" else "Sp"
        }
        val ep = episodeNumber.toString().padStart(2, '0')
        val range = if (last != null) "-${last.toString().padStart(2, '0')}" else ""
        return if (seasonCount > 1 || seasonNumber > 1) {
            "S${seasonNumber}E$ep$range"
        } else {
            "E$ep$range"
        }
    }
}
