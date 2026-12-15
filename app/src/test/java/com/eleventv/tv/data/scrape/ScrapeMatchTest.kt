package com.eleventv.tv.data.scrape

import com.eleventv.tv.data.model.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 刮削候选排序 / 去重 / 重新匹配顺序的纯逻辑回归。 */
class ScrapeMatchTest {

    private fun hit(
        id: Int,
        title: String,
        originalTitle: String? = null,
        year: Int? = null,
        mediaType: String = "movie",
        popularity: Double = 0.0,
    ) = ScrapeHit(
        id = id,
        title = title,
        originalTitle = originalTitle,
        year = year,
        mediaType = mediaType,
        popularity = popularity,
    )

    @Test
    fun `标题完全相等且年份吻合的候选排最前`() {
        val wrongYear = hit(1, "The Witches", year = 1990, popularity = 90.0)
        val rightYear = hit(2, "The Witches", year = 2020, popularity = 10.0)
        val ranked = rankHits(listOf(wrongYear, rightYear), "The Witches", 2020, MediaKind.MOVIE)
        assertEquals(listOf(2, 1), ranked.map { it.id })
    }

    @Test
    fun `媒体类型不一致的同名候选被降到后面`() {
        val tv = hit(1, "生化危机", year = 2022, mediaType = "tv", popularity = 100.0)
        val movie = hit(2, "生化危机", year = 2002, mediaType = "movie", popularity = 1.0)
        val ranked = rankHits(listOf(tv, movie), "生化危机", 2002, MediaKind.MOVIE)
        assertEquals(2, ranked.first().id)
    }

    @Test
    fun `所有候选类型都不一致时仍保留候选不硬过滤`() {
        val tv1 = hit(1, "三体", year = 2023, mediaType = "tv", popularity = 10.0)
        val tv2 = hit(2, "三体", year = 2024, mediaType = "tv", popularity = 5.0)
        val ranked = rankHits(listOf(tv1, tv2), "三体", null, MediaKind.MOVIE)
        assertEquals(listOf(1, 2), ranked.map { it.id })
    }

    @Test
    fun `原名完全相等与标题完全相等同等优先`() {
        val other = hit(1, "The Wandering Earth II: Making Of", year = 2023, popularity = 100.0)
        val wanted = hit(2, "流浪地球2", originalTitle = "The Wandering Earth II", year = 2023, popularity = 1.0)
        val ranked = rankHits(listOf(other, wanted), "The Wandering Earth II", 2023, MediaKind.MOVIE)
        assertEquals(2, ranked.first().id)
    }

    @Test
    fun `原名包含搜索词也加分`() {
        val hitByOriginal = hit(1, "某中文名", originalTitle = "Three-Body Problem", popularity = 1.0)
        val unrelated = hit(2, "Other Show", popularity = 50.0)
        val ranked = rankHits(listOf(unrelated, hitByOriginal), "Three-Body", null, MediaKind.SERIES)
        assertEquals(1, ranked.first().id)
    }

    @Test
    fun `重新匹配候选把当前匹配挪到最后且不误标`() {
        val hits = listOf(hit(1, "A"), hit(2, "B"), hit(3, "C"))
        // 当前匹配是 2 → 移到末尾
        assertEquals(listOf(1, 3, 2), orderCandidates(hits, currentTmdbId = 2, limit = 10).map { it.id })
        // 当前匹配不在候选里 → 保持原顺序，不把最后一条误当当前匹配
        assertEquals(listOf(1, 2, 3), orderCandidates(hits, currentTmdbId = 99, limit = 10).map { it.id })
        // 没有 tmdbId（如仅豆瓣匹配）同样保持原顺序
        assertEquals(listOf(1, 2, 3), orderCandidates(hits, currentTmdbId = null, limit = 10).map { it.id })
    }

    @Test
    fun `候选顺序受数量上限约束`() {
        val hits = (1..12).map { hit(it, "T$it") }
        val out = orderCandidates(hits, currentTmdbId = 5, limit = 10)
        assertEquals(10, out.size)
        assertTrue(out.none { it.id == 5 })
    }

    @Test
    fun `去重键区分电影与剧集的同号 id`() {
        assertTrue(hitKey(hit(100, "A", mediaType = "movie")) != hitKey(hit(100, "A", mediaType = "tv")))
    }
}
