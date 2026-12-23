package com.eleventv.tv.data.scrape

import com.eleventv.tv.data.model.MediaKind

/**
 * 刮削候选的纯排序 / 去重逻辑（不依赖网络，JVM 单测直接构造 ScrapeHit 验证）。
 *
 * 排序：标题完全相等 > 媒体类型一致 > 年份接近 > 标题包含 > 热度。
 *
 * 年份接近必须排在热度前面：清洗掉年份后「Blade Runner 2049」会退化成
 * 「Blade Runner」，只按热度会挑回 1982 年那部。
 *
 * 媒体类型与年份是「强校验」（方案 A）：同名不同部是错配的最大来源
 * （《生化危机》2002 电影 vs 同名剧集、两部不同的《燃烧》）。候选的 mediaType
 * 与被刮条目 kind 不一致时强降权——同名剧在电影/剧集端点混搜时就会靠这一层排掉。
 * 例外：所有候选都类型不一致时不硬过滤（kind 本身可能判错，
 * 比如「把电影放进剧集目录」），只降权，保证还有候选可用。
 */
internal fun rankHits(
    hits: List<ScrapeHit>,
    query: String,
    year: Int?,
    kind: MediaKind,
): List<ScrapeHit> {
    val q = query.squash()
    val wantTv = kind != MediaKind.MOVIE
    val typeOk = { h: ScrapeHit -> (h.mediaType == "tv") == wantTv }
    val allTypeMismatch = hits.none { typeOk(it) }
    return hits.sortedWith(
        compareByDescending<ScrapeHit> { it.title.squash() == q || it.originalTitle?.squash() == q }
            .thenByDescending { h -> !allTypeMismatch && typeOk(h) }
            .thenByDescending { h -> yearAffinity(h, year, wantTv) }
            .thenByDescending { h -> h.containsTitle(q) }
            .thenByDescending { it.popularity },
    )
}

/**
 * 重新匹配候选的最终顺序：把**当前条目实际匹配到的那条**（[currentTmdbId]）挪到最后，
 * 方便用户直接避开它；当前匹配不在候选里时保持原排序，不再误把第一名当「当前匹配」。
 */
internal fun orderCandidates(
    hits: List<ScrapeHit>,
    currentTmdbId: Int?,
    limit: Int,
    /** 当前条目由 Bangumi 匹配时的 subject id（2.4.16）；null = 当前不是 Bangumi 匹配 */
    currentBangumiId: Int? = null,
): List<ScrapeHit> {
    if (hits.isEmpty()) return emptyList()
    // 不同源的 id 各自编号：Bangumi 的 100 与 TMDB 的 100 是两部不同的作品，
    // 必须按 source 分别比对，否则会把另一源的候选误标成「当前匹配」。
    // 合并了 Bangumi 文案的条目同时有 tmdbId 与 bangumiId，两条都算当前匹配，一起挪到最后。
    val isCurrent = { hit: ScrapeHit ->
        if (hit.source == "Bangumi") hit.id == currentBangumiId else hit.id == currentTmdbId
    }
    val ordered = if (hits.none(isCurrent)) hits else hits.filterNot(isCurrent) + hits.filter(isCurrent)
    return ordered.take(limit)
}

/** 候选唯一键：不同源、电影/剧集各有独立编号，必须带 source + mediaType 一起判重 */
internal fun hitKey(hit: ScrapeHit): String = "${hit.source}:${hit.mediaType}:${hit.id}"

/**
 * 年份亲密度（0..3）：
 * - 没传年份、或候选没年份 = 中性 1，不罚也不奖；
 * - 电影：上映年份稳定，偏差 ≥2 年几乎必是同名错配 → 直接 0；
 * - 剧集：文件名里的年份多为单集播出年/压制年，与首播年差几年是正常的，
 *   4 年内不罚，4~8 年降一档，8 年以上按错配处理。
 */
private fun yearAffinity(hit: ScrapeHit, year: Int?, wantTv: Boolean): Int {
    if (year == null || hit.year == null) return 1
    val diff = kotlin.math.abs(hit.year - year)
    return when {
        diff == 0 -> 3
        !wantTv && diff <= 1 -> 2
        wantTv && diff <= 4 -> 2
        wantTv && diff <= 8 -> 1
        else -> 0
    }
}

/** 标题或原名包含搜索词（中英混排时中文在 title、英文在 originalTitle 都算命中） */
private fun ScrapeHit.containsTitle(q: String): Boolean {
    if (q.isEmpty()) return false
    val t = title.squash()
    val o = originalTitle?.squash().orEmpty()
    return t.contains(q) || q.contains(t) ||
        (o.isNotEmpty() && (o.contains(q) || q.contains(o)))
}

private fun String.squash(): String =
    lowercase().replace(Regex("""[\s._\-:：·'’!！?？,，—–/／]"""), "")
