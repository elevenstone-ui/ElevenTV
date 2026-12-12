package com.eleventv.tv.ui

import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.PlaybackRecord
import com.eleventv.tv.data.model.PosterBadge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 首页内容组装的边界。
 *
 * 规范 3.1 要求主视觉「显示 4K / HDR / DV 等真实媒体信息」，并且不得用虚构数据替代真实库。
 * 这些用例把三条口径钉死：
 * 1. 主视觉只挑「有背景图」的真实条目，没有就整块不出；
 * 2. 元信息只写读得到的字段，缺项跳过而不是补「未知」；
 * 3. 续播集号与「继续观看」行同一口径（≥10 秒、未完成）。
 */
class HomeFeedTest {

    private fun file(
        id: String,
        season: Int = 1,
        episode: Int = 1,
        quality: String? = null,
    ) = MediaFile(
        id = id,
        serverId = "nas",
        share = "media",
        path = "/movie/$id.mkv",
        fileName = "$id.mkv",
        seasonNumber = season,
        episodeNumber = episode,
        quality = quality,
    )

    private fun entry(
        id: String,
        addedAt: Long,
        kind: MediaKind = MediaKind.MOVIE,
        backdrop: String? = null,
        title: String? = "片名-$id",
        year: Int? = 2020,
        genres: List<String> = emptyList(),
        runtimeMin: Int? = null,
        files: List<MediaFile> = listOf(file("$id-1")),
    ) = LibraryEntry(
        id = id,
        kind = kind,
        rawTitle = "原始-$id",
        year = year,
        files = files,
        addedAt = addedAt,
        title = title,
        overview = "简介-$id",
        posterUrl = "https://img/$id-poster.jpg",
        backdropUrl = backdrop,
        genres = genres,
        runtimeMin = runtimeMin,
    )

    @Test
    fun `主视觉挑最近入库且有背景图的条目`() {
        val entries = listOf(
            entry("old", addedAt = 100, backdrop = "https://img/old-b.jpg"),
            entry("newest-no-backdrop", addedAt = 300),
            entry("new", addedAt = 200, backdrop = "https://img/new-b.jpg"),
        )

        val hero = HomeFeed.hero(entries, emptyMap())

        assertEquals("new", hero?.id)
        assertEquals("https://img/new-b.jpg", hero?.backdropUrl)
    }

    @Test
    fun `没有背景图时不出主视觉而不是拿海报顶替`() {
        val entries = listOf(entry("a", addedAt = 1))
        assertNull(HomeFeed.hero(entries, emptyMap()))
    }

    @Test
    fun `同一入库时间按 id 兜底，结果稳定`() {
        val entries = listOf(
            entry("b", addedAt = 50, backdrop = "https://img/b.jpg"),
            entry("a", addedAt = 50, backdrop = "https://img/a.jpg"),
        )

        // 同一份库每次渲染必须挑同一个主角，否则焦点落点会随重启漂移
        assertEquals("a", HomeFeed.hero(entries, emptyMap())?.id)
        assertEquals("a", HomeFeed.hero(entries.reversed(), emptyMap())?.id)
    }

    @Test
    fun `元信息按年份类型类型标签时长排列且缺项跳过`() {
        val hero = HomeFeed.hero(
            listOf(
                entry(
                    "m",
                    addedAt = 1,
                    backdrop = "https://img/m.jpg",
                    year = 2019,
                    genres = listOf("科幻", "动作", "冒险"),
                    runtimeMin = 128,
                ),
            ),
            emptyMap(),
        )

        // 类型标签最多两个，多出来的进详情页
        assertEquals(listOf("2019", "电影", "科幻", "动作", "128 分钟"), hero?.meta)
    }

    @Test
    fun `年份缺失时元信息不写未知`() {
        val hero = HomeFeed.hero(
            listOf(entry("m", addedAt = 1, backdrop = "https://img/m.jpg", year = null)),
            emptyMap(),
        )
        assertEquals(listOf("电影"), hero?.meta)
        assertTrue(hero!!.meta.none { it.contains("未知") })
    }

    @Test
    fun `剧集主视觉用季数描述而不是时长`() {
        val files = listOf(file("s1e1", 1, 1), file("s1e2", 1, 2), file("s2e1", 2, 1))
        val hero = HomeFeed.hero(
            listOf(
                entry("tv", addedAt = 1, kind = MediaKind.SERIES, backdrop = "https://img/t.jpg", files = files),
            ),
            emptyMap(),
        )
        assertTrue(hero!!.meta.contains("共 2 季"))
        assertTrue(hero.meta.none { it.contains("分钟") })
    }

    @Test
    fun `看到一半才显示续播集号`() {
        val files = listOf(file("e1", 1, 1), file("e2", 1, 2), file("e3", 1, 3))
        val tv = entry("tv", addedAt = 1, kind = MediaKind.SERIES, backdrop = "https://img/t.jpg", files = files)

        val half = PlaybackRecord(entryId = "tv", fileId = "e2", positionMs = 60_000, durationMs = 100_000)
        assertEquals("E2", HomeFeed.hero(listOf(tv), mapOf("tv" to half))?.resumeEpisode)

        val barely = PlaybackRecord(entryId = "tv", fileId = "e2", positionMs = 3_000, durationMs = 100_000)
        assertNull(HomeFeed.hero(listOf(tv), mapOf("tv" to barely))?.resumeEpisode)

        val done = PlaybackRecord(entryId = "tv", fileId = "e3", positionMs = 99_000, durationMs = 100_000)
        assertNull(HomeFeed.hero(listOf(tv), mapOf("tv" to done))?.resumeEpisode)
    }

    @Test
    fun `电影续播不带集号`() {
        val movie = entry("m", addedAt = 1, backdrop = "https://img/m.jpg")
        val record = PlaybackRecord(entryId = "m", fileId = "m-1", positionMs = 60_000, durationMs = 100_000)
        assertNull(HomeFeed.hero(listOf(movie), mapOf("m" to record))?.resumeEpisode)
    }

    @Test
    fun `技术角标只来自真实文件规格且最多两个`() {
        val fourK = file("4k-1", quality = "4K")
        val withHdr = MediaFile(
            id = "hdr-1",
            serverId = "nas",
            share = "media",
            path = "/movie/hdr.mkv",
            fileName = "Movie.2020.HDR10.2160p.mkv",
            quality = "4K",
        )
        val hero = HomeFeed.hero(
            listOf(entry("x", addedAt = 1, backdrop = "https://img/x.jpg", files = listOf(fourK, withHdr))),
            emptyMap(),
        )
        assertTrue(hero!!.badges.contains(PosterBadge.UHD))
        assertTrue(hero.badges.size <= 2)

        val plain = HomeFeed.hero(
            listOf(entry("y", addedAt = 1, backdrop = "https://img/y.jpg", files = listOf(file("y-1")))),
            emptyMap(),
        )
        assertTrue(plain!!.badges.isEmpty())
    }

    @Test
    fun `最近添加按入库时间倒序截断并跳过没有文件的条目`() {
        val entries = listOf(
            entry("a", addedAt = 10),
            entry("b", addedAt = 30),
            entry("c", addedAt = 20),
            entry("empty", addedAt = 40, files = emptyList()),
        )

        val recent = HomeFeed.recentlyAdded(entries, emptyMap(), limit = 2)

        assertEquals(listOf("b", "c"), recent.map { it.id })
    }

    @Test
    fun `最近添加带上播放进度，卡片进度条才有数据`() {
        val entries = listOf(entry("a", addedAt = 10))
        val record = PlaybackRecord(entryId = "a", fileId = "a-1", positionMs = 30_000, durationMs = 100_000)

        val recent = HomeFeed.recentlyAdded(entries, mapOf("a" to record))

        assertEquals(0.3f, recent.single().progress)
    }
}
