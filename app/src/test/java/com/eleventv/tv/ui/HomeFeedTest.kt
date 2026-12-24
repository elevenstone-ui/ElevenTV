package com.eleventv.tv.ui

import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.MetaItem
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
    fun `主视觉用继续观看数据 按播放时间取最新6条`() {
        val entries = (1..8).map { i -> entry("e$i", addedAt = i.toLong(), backdrop = "https://img/e$i.jpg") }
        val records = (1..8).associate { i ->
            "e$i" to PlaybackRecord(
                entryId = "e$i",
                fileId = "e$i-1",
                positionMs = 60_000,
                durationMs = 100_000,
                updatedAt = i.toLong() * 1000,
            )
        }

        val heroes = HomeFeed.continueHeroes(entries, records)

        assertEquals(6, heroes.size)
        // 按 updatedAt 倒序，取最新 6 条
        assertEquals(listOf("e8", "e7", "e6", "e5", "e4", "e3"), heroes.map { it.id })
    }

    @Test
    fun `继续观看为空 已看完 或没有背景图 都不进主视觉`() {
        val watched = PlaybackRecord(entryId = "a", fileId = "a-1", positionMs = 60_000, durationMs = 100_000)
        val a = entry("a", addedAt = 1, backdrop = "https://img/a.jpg")

        // 没有播放记录
        assertTrue(HomeFeed.continueHeroes(listOf(a), emptyMap()).isEmpty())
        // 已看完
        val done = PlaybackRecord(entryId = "a", fileId = "a-1", positionMs = 99_000, durationMs = 100_000)
        assertTrue(HomeFeed.continueHeroes(listOf(a), mapOf("a" to done)).isEmpty())
        // 没有背景图
        val noBg = entry("b", addedAt = 2)
        val bRecord = PlaybackRecord(entryId = "b", fileId = "b-1", positionMs = 60_000, durationMs = 100_000)
        assertTrue(HomeFeed.continueHeroes(listOf(noBg), mapOf("b" to bRecord)).isEmpty())
        // 有记录、有背景图 → 命中
        assertEquals(listOf("a"), HomeFeed.continueHeroes(listOf(a), mapOf("a" to watched)).map { it.id })
    }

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
    fun `主视觉轮播按入库倒序取前 N 条且跳过无背景图`() {
        val entries = listOf(
            entry("c", addedAt = 300, backdrop = "https://img/c.jpg"),
            entry("no-bg", addedAt = 250), // 没背景图，不占名额
            entry("b", addedAt = 200, backdrop = "https://img/b.jpg"),
            entry("a", addedAt = 100, backdrop = "https://img/a.jpg"),
        )

        val heroes = HomeFeed.heroes(entries, emptyMap(), limit = 2)

        assertEquals(listOf("c", "b"), heroes.map { it.id })
    }

    @Test
    fun `主视觉轮播为空时首页整块不出`() {
        assertTrue(HomeFeed.heroes(emptyList(), emptyMap()).isEmpty())
        assertTrue(HomeFeed.heroes(listOf(entry("a", addedAt = 1)), emptyMap()).isEmpty())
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
        assertEquals(
            listOf(
                MetaItem.Text("2019"),
                MetaItem.Kind(MediaKind.MOVIE),
                MetaItem.Text("科幻"),
                MetaItem.Text("动作"),
                MetaItem.Minutes(128),
            ),
            hero?.meta,
        )
    }

    @Test
    fun `年份缺失时元信息不写未知`() {
        val hero = HomeFeed.hero(
            listOf(entry("m", addedAt = 1, backdrop = "https://img/m.jpg", year = null)),
            emptyMap(),
        )
        assertEquals(listOf(MetaItem.Kind(MediaKind.MOVIE)), hero?.meta)
        assertTrue(hero!!.meta.none { it is MetaItem.Text && it.value.contains("未知") })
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
        assertTrue(hero!!.meta.any { it is MetaItem.Seasons && it.value == 2 })
        assertTrue(hero.meta.none { it is MetaItem.Minutes })
    }

    @Test
    fun `特别篇不算进共几季`() {
        val files = listOf(
            file("s0e1", 0, 1),
            file("s1e1", 1, 1),
            file("s2e1", 2, 1),
        )
        val hero = HomeFeed.hero(
            listOf(
                entry("tv", addedAt = 1, kind = MediaKind.SERIES, backdrop = "https://img/t.jpg", files = files),
            ),
            emptyMap(),
        )
        assertTrue(hero!!.meta.any { it is MetaItem.Seasons && it.value == 2 })
        assertTrue(hero.meta.none { it is MetaItem.Seasons && it.value == 3 })
    }

    @Test
    fun `单季加特别篇只算正片集数`() {
        val files = listOf(
            file("s0e1", 0, 1),
            file("s0e2", 0, 2),
            file("s1e1", 1, 1),
            file("s1e2", 1, 2),
            file("s1e3", 1, 3),
        )
        val hero = HomeFeed.hero(
            listOf(
                entry("tv", addedAt = 1, kind = MediaKind.SERIES, backdrop = "https://img/t.jpg", files = files),
            ),
            emptyMap(),
        )
        assertTrue(hero!!.meta.none { it is MetaItem.Seasons })
        assertTrue(hero.meta.any { it is MetaItem.Episodes && it.value == 3 })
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
    fun `presorted 最近添加与完整排序结果一致`() {
        // 2.3.9：仓储在后台预排序后 UI 传 presorted=true，结果必须与主线程完整排序完全一致
        val entries = listOf(
            entry("b", addedAt = 10),
            entry("a", addedAt = 10),
            entry("c", addedAt = 30),
            entry("empty", addedAt = 40, files = emptyList()),
            entry("d", addedAt = 20),
        )
        val full = HomeFeed.recentlyAdded(entries, emptyMap(), limit = 3)
        val sorted = entries
            .filter { it.files.isNotEmpty() }
            .sortedWith(compareByDescending<LibraryEntry> { it.addedAt }.thenBy { it.id })
        val presorted = HomeFeed.recentlyAdded(sorted, emptyMap(), limit = 3, presorted = true)
        assertEquals(full.map { it.id }, presorted.map { it.id })
        assertEquals(listOf("c", "d", "a"), presorted.map { it.id })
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
