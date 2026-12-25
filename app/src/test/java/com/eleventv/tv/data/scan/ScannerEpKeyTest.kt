package com.eleventv.tv.data.scan

import com.eleventv.tv.data.model.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [epKeySet] 的回归用例：同名消歧时「没写季号」的文件不能参与撞车判定。
 *
 * 背景：万物生灵 S1–S4 目录有季号、S5 目录没写季号（season 兜底成 1）。
 * S5 若按年份单独成簇，旧逻辑在"本簇内"判断全未知就兜底成 `1-E`，
 * 跟真 S1 的 `1-E` 撞车 → 被拆成两条。修复后按「整桶（整部剧）」判断。
 */
class ScannerEpKeyTest {

    private fun parsed(
        season: Int,
        episode: Int,
        seasonKnown: Boolean,
        episodeTo: Int? = null,
    ) = ParsedName(
        title = "万物生灵",
        year = 2016,
        kind = MediaKind.SERIES,
        season = season,
        episode = episode,
        episodeTitle = null,
        quality = null,
        mergeKey = "series|万物生灵|show",
        seasonKnown = seasonKnown,
        episodeTo = episodeTo,
    )

    @Test
    fun `整桶有已知季号时 没写季号的 S5 文件不参与撞车判定`() {
        // 模拟 S5 单独成簇（年份不同），桶里 S1–S4 写过季号 → bucketHasKnownSeason = true
        val s5e1 = parsed(season = 1, episode = 1, seasonKnown = false) // S5 没写季号，兜底 1
        val s5e2 = parsed(season = 1, episode = 2, seasonKnown = false)
        val keys = epKeySet(listOf(s5e1, s5e2), bucketHasKnownSeason = true)
        // 未知季号文件不贡献键，S5 这一簇的 eps 为空 → 与真 S1–S4 不相交 → 合并
        assertEquals(emptySet<String>(), keys)
    }

    @Test
    fun `整桶全都没写季号时退回全量参与`() {
        // 两部同名老剧都只放裸文件（都没写季号）：不能因为 eps 全空就判成不撞
        val a = parsed(season = 1, episode = 1, seasonKnown = false)
        val b = parsed(season = 1, episode = 1, seasonKnown = false)
        val keys = epKeySet(listOf(a, b), bucketHasKnownSeason = false)
        assertEquals(setOf("1-1"), keys)
    }

    @Test
    fun `写了季号的文件正常贡献键`() {
        val s1 = parsed(season = 1, episode = 1, seasonKnown = true)
        val s5 = parsed(season = 5, episode = 1, seasonKnown = true)
        val keys = epKeySet(listOf(s1, s5), bucketHasKnownSeason = true)
        assertTrue("1-1" in keys)
        assertTrue("5-1" in keys)
    }

    @Test
    fun `一文件多集按范围展开集键`() {
        val multi = parsed(season = 1, episode = 1, seasonKnown = true, episodeTo = 3)
        val keys = epKeySet(listOf(multi), bucketHasKnownSeason = true)
        assertEquals(setOf("1-1", "1-2", "1-3"), keys)
    }

    @Test
    fun `范围展开有上限且终点不大于起点时只算起始集`() {
        assertEquals(listOf("1-5"), episodeRangeKeys("1", 5, 5))
        assertEquals(listOf("1-5"), episodeRangeKeys("1", 5, 3))
        // 跨度上限 100（防御异常文件名导致超大集合）
        assertEquals(101, episodeRangeKeys("1", 1, 500).size)
        assertEquals("1-101", episodeRangeKeys("1", 1, 500).last())
    }
}
