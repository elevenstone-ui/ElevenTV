package com.eleventv.tv.ui

import com.eleventv.tv.data.model.PosterBadge
import com.eleventv.tv.data.model.TitleSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [LibraryFilters] 的筛选与排序单测。规则碎，全靠这里钉住。 */
class LibraryFiltersTest {

    private fun item(
        id: String,
        title: String = id,
        year: Int? = null,
        addedAt: Long = 0,
        rating: Double? = null,
        genres: List<String> = emptyList(),
        badges: List<PosterBadge> = emptyList(),
        watched: Boolean = false,
    ) = TitleSummary(
        id = id,
        title = title,
        year = year,
        addedAt = addedAt,
        rating = rating,
        genres = genres,
        badges = badges,
        watched = watched,
    )

    // ---- 观看状态 ----

    @Test
    fun `未观看筛掉看过的`() {
        val items = listOf(item("a", watched = true), item("b", watched = false))
        val out = LibraryFilters.apply(items, LibraryQuery(watch = WatchFilter.Unwatched))
        assertEquals(listOf("b"), out.map { it.id })
    }

    @Test
    fun `已观看只留看过的`() {
        val items = listOf(item("a", watched = true), item("b", watched = false))
        val out = LibraryFilters.apply(items, LibraryQuery(watch = WatchFilter.Watched))
        assertEquals(listOf("a"), out.map { it.id })
    }

    @Test
    fun `全部不过滤观看状态`() {
        val items = listOf(item("a", watched = true), item("b", watched = false))
        val out = LibraryFilters.apply(items, LibraryQuery(watch = WatchFilter.All))
        assertEquals(2, out.size)
    }

    // ---- 规格 ----

    @Test
    fun `4K 只留带 UHD 角标的`() {
        val items = listOf(
            item("uhd", badges = listOf(PosterBadge.UHD)),
            item("hd", badges = emptyList()),
        )
        val out = LibraryFilters.apply(items, LibraryQuery(spec = SpecFilter.Uhd))
        assertEquals(listOf("uhd"), out.map { it.id })
    }

    @Test
    fun `HDR 筛选把杜比视界也算进来`() {
        val items = listOf(
            item("hdr", badges = listOf(PosterBadge.HDR)),
            item("dv", badges = listOf(PosterBadge.DOLBY_VISION)),
            item("sdr", badges = emptyList()),
        )
        val out = LibraryFilters.apply(items, LibraryQuery(spec = SpecFilter.Hdr))
        assertEquals(listOf("dv", "hdr"), out.map { it.id }.sorted())
    }

    // ---- 年份与类型 ----

    @Test
    fun `按年份筛选`() {
        val items = listOf(item("a", year = 2024), item("b", year = 2023))
        val out = LibraryFilters.apply(items, LibraryQuery(year = 2024))
        assertEquals(listOf("a"), out.map { it.id })
    }

    @Test
    fun `年份为 null 时不限年份`() {
        val items = listOf(item("a", year = 2024), item("b", year = null))
        val out = LibraryFilters.apply(items, LibraryQuery(year = null))
        assertEquals(2, out.size)
    }

    @Test
    fun `按类型筛选命中其中一个标签`() {
        val items = listOf(
            item("a", genres = listOf("科幻", "冒险")),
            item("b", genres = listOf("剧情")),
        )
        val out = LibraryFilters.apply(items, LibraryQuery(genre = "科幻"))
        assertEquals(listOf("a"), out.map { it.id })
    }

    @Test
    fun `多个条件同时生效`() {
        val items = listOf(
            item("hit", year = 2024, genres = listOf("科幻"), badges = listOf(PosterBadge.UHD)),
            item("wrongYear", year = 2023, genres = listOf("科幻"), badges = listOf(PosterBadge.UHD)),
            item("noBadge", year = 2024, genres = listOf("科幻")),
            item("watched", year = 2024, genres = listOf("科幻"), badges = listOf(PosterBadge.UHD), watched = true),
        )
        val out = LibraryFilters.apply(
            items,
            LibraryQuery(watch = WatchFilter.Unwatched, spec = SpecFilter.Uhd, year = 2024, genre = "科幻"),
        )
        assertEquals(listOf("hit"), out.map { it.id })
    }

    // ---- 排序 ----

    @Test
    fun `默认按添加时间倒序`() {
        val items = listOf(item("old", addedAt = 100), item("new", addedAt = 300), item("mid", addedAt = 200))
        val out = LibraryFilters.apply(items, LibraryQuery())
        assertEquals(listOf("new", "mid", "old"), out.map { it.id })
    }

    @Test
    fun `添加时间相同时按 id 兜底保证顺序稳定`() {
        val items = listOf(item("b", addedAt = 100), item("a", addedAt = 100))
        val out = LibraryFilters.apply(items, LibraryQuery())
        assertEquals(listOf("a", "b"), out.map { it.id })
    }

    @Test
    fun `按名称排序走拼音而不是 Unicode 码位`() {
        val items = listOf(
            item("c", title = "长江图"),
            item("a", title = "阿凡达"),
            item("b", title = "变形金刚"),
        )
        val out = LibraryFilters.apply(items, LibraryQuery(sort = TitleSort.TitleAsc))
        // 拼音序：a(阿) < b(变) < c(长)
        assertEquals(listOf("a", "b", "c"), out.map { it.id })
    }

    @Test
    fun `按评分倒序把没评分的排在最后`() {
        val items = listOf(
            item("none", rating = null, addedAt = 900),
            item("low", rating = 6.0),
            item("high", rating = 9.0),
        )
        val out = LibraryFilters.apply(items, LibraryQuery(sort = TitleSort.RatingDesc))
        assertEquals(listOf("high", "low", "none"), out.map { it.id })
    }

    @Test
    fun `评分相同时新品在前`() {
        val items = listOf(
            item("old", rating = 8.0, addedAt = 100),
            item("new", rating = 8.0, addedAt = 200),
        )
        val out = LibraryFilters.apply(items, LibraryQuery(sort = TitleSort.RatingDesc))
        assertEquals(listOf("new", "old"), out.map { it.id })
    }

    @Test
    fun `筛选后排序仍然生效`() {
        val items = listOf(
            item("b", rating = 7.0, watched = false),
            item("a", rating = 9.0, watched = false),
            item("z", rating = 10.0, watched = true),
        )
        val out = LibraryFilters.apply(
            items,
            LibraryQuery(watch = WatchFilter.Unwatched, sort = TitleSort.RatingDesc),
        )
        assertEquals(listOf("a", "b"), out.map { it.id })
    }

    // ---- 候选列表 ----

    @Test
    fun `年份去重后倒序且跳过没有年份的条目`() {
        val items = listOf(item("a", year = 2023), item("b", year = 2024), item("c", year = 2023), item("d"))
        assertEquals(listOf(2024, 2023), LibraryFilters.years(items))
    }

    @Test
    fun `类型按出现次数倒序`() {
        val items = listOf(
            item("a", genres = listOf("剧情", "科幻")),
            item("b", genres = listOf("剧情")),
            item("c", genres = listOf("剧情", "西部")),
        )
        assertEquals(listOf("剧情", "科幻", "西部"), LibraryFilters.genres(items))
    }

    // ---- 状态查询 ----

    @Test
    fun `没有条件时 hasFilter 为假`() {
        assertFalse(LibraryQuery().hasFilter)
        // 只换排序不算筛选
        assertFalse(LibraryQuery(sort = TitleSort.TitleAsc).hasFilter)
    }

    @Test
    fun `任一条件生效时 hasFilter 为真`() {
        assertTrue(LibraryQuery(watch = WatchFilter.Watched).hasFilter)
        assertTrue(LibraryQuery(spec = SpecFilter.Uhd).hasFilter)
        assertTrue(LibraryQuery(year = 2024).hasFilter)
        assertTrue(LibraryQuery(genre = "科幻").hasFilter)
    }
}
