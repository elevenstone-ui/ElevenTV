package com.eleventv.tv.data.iptv

/**
 * 直播页预览栏「现在播 / 接下来」的选取逻辑。
 *
 * 纯逻辑（无 Compose / Android 依赖），JVM 单测直接喂节目表与「当前时间」断言结果。
 */
object EpgPreview {

    /** 某一时刻该频道「现在」与「接下来」的节目 */
    data class Pick(val now: EpgProgram?, val next: EpgProgram?)

    /**
     * 按 [tvgId] 在节目索引里找该频道的节目表。
     *
     * 精确匹配优先；真实源常见 `tvg-id="cctv1.cn"` 而 XMLTV 是 `channel id="cctv1"`（或者反过来、
     * 大小写不一致），匹配不上时依次回退：小写 → 去掉国别后缀（`.cn` 之类）→ 全表大小写不敏感
     * 比对（审查 P2-2）。
     */
    fun channelPrograms(epg: Map<String, List<EpgProgram>>, tvgId: String?): List<EpgProgram>? {
        val id = tvgId?.trim().orEmpty()
        if (id.isEmpty() || epg.isEmpty()) return null
        epg[id]?.let { return it }
        val lower = id.lowercase()
        epg[lower]?.let { return it }
        val stripped = lower.substringBeforeLast('.')
        if (stripped != lower && stripped.isNotEmpty()) {
            epg[stripped]?.let { return it }
        }
        for ((k, v) in epg) {
            val kl = k.lowercase()
            if (kl == lower || (stripped.isNotEmpty() && kl.substringBeforeLast('.') == stripped)) return v
        }
        return null
    }

    /**
     * 在按 [EpgProgram.startMillis] 升序排列的节目表里二分查找 [now] 时刻的「现在」与「接下来」。
     *
     * - now：满足 `start <= now < end` 的那条（没有就 null，比如两节目之间的空档）
     * - next：满足 `start > now` 的最早一条（**严格大于**：now 恰好等于 start 的那条算「现在」）
     *
     * 以前用 `firstOrNull` 线性扫（一个频道 7 天 × 几十条，每次重组都扫一遍），现改二分 O(log n)（审查 P1-2）。
     */
    fun pick(programs: List<EpgProgram>?, now: Long): Pick {
        if (programs.isNullOrEmpty()) return Pick(null, null)
        // 最后一个 start <= now 的下标
        var lo = 0
        var hi = programs.size - 1
        var idx = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (programs[mid].startMillis <= now) {
                idx = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        val nowProgram = if (idx >= 0) programs[idx].takeIf { now < it.endMillis } else null
        var nextProgram: EpgProgram? = null
        var j = idx + 1
        while (j < programs.size) {
            val p = programs[j]
            if (p.startMillis > now) {
                nextProgram = p
                break
            }
            j++
        }
        return Pick(nowProgram, nextProgram)
    }
}
