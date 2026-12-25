package com.eleventv.tv.data.repo

import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.MetaItem
import com.eleventv.tv.data.model.episodeSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EpisodeLabelTest {

    private fun file(season: Int, episode: Int, title: String? = null) = MediaFile(
        id = "f-$season-$episode",
        serverId = "s",
        share = "share",
        path = "p",
        fileName = "f.mkv",
        seasonNumber = season,
        episodeNumber = episode,
        episodeTitle = title,
    )

    @Test
    fun 特别篇第0季用SP前缀() {
        assertEquals("SP1", file(0, 1).episodeLabel())
        assertEquals("SP12", file(0, 12).episodeLabel())
        assertEquals("SP3 · 番外", file(0, 3, "番外").episodeLabel())
    }

    @Test
    fun 零号集仍是Sp() {
        assertEquals("Sp", file(1, 0).episodeLabel())
        assertEquals("S2Sp", file(2, 0).episodeLabel())
    }

    @Test
    fun 普通季保持原样() {
        assertEquals("E3", file(1, 3).episodeLabel())
        assertEquals("S2E3", file(2, 3).episodeLabel())
        assertEquals("E3 · 标题", file(1, 3, "标题").episodeLabel())
    }

    @Test
    fun 电影用单集标题() {
        assertEquals("", file(1, 1).episodeLabel(isMovie = true))
        assertEquals("正片", file(1, 1, "正片").episodeLabel(isMovie = true))
    }

    @Test
    fun 顶栏集号第0季用SP前缀() {
        assertEquals("SP1", file(0, 1).episodeNumberLabel("特别篇"))
        assertEquals("特别篇", file(1, 0).episodeNumberLabel("特别篇"))
        assertEquals("E3", file(1, 3).episodeNumberLabel("特别篇"))
        assertEquals("S2E3", file(2, 3).episodeNumberLabel("特别篇"))
    }

    @Test
    fun 卡片副标题的季数与集数不算特别篇() {
        val twoSeasons = LibraryEntry(
            id = "tv1",
            kind = MediaKind.SERIES,
            rawTitle = "x",
            files = listOf(file(0, 1), file(1, 1), file(2, 1)),
        )
        val meta1 = twoSeasons.toSummary(null).meta
        assertTrue(meta1.any { it is MetaItem.Seasons && it.value == 2 })

        val singlePlusSpecials = LibraryEntry(
            id = "tv2",
            kind = MediaKind.SERIES,
            rawTitle = "y",
            files = listOf(file(0, 1), file(1, 1), file(1, 2), file(1, 3)),
        )
        val meta2 = singlePlusSpecials.toSummary(null).meta
        assertTrue(meta2.any { it is MetaItem.Season && it.value == 1 })
        assertTrue(meta2.any { it is MetaItem.Episodes && it.value == 3 })

        // 只有特别篇的条目：季标成 Season(0)（卡片按「特别篇 · N 集」显示）
        val specialsOnly = LibraryEntry(
            id = "tv3",
            kind = MediaKind.SERIES,
            rawTitle = "z",
            files = listOf(file(0, 1), file(0, 2)),
        )
        val meta3 = specialsOnly.toSummary(null).meta
        assertTrue(meta3.any { it is MetaItem.Season && it.value == 0 })
        assertTrue(meta3.any { it is MetaItem.Episodes && it.value == 2 })
    }

    @Test
    fun 主文件优先正片而不是特别篇() {
        val entry = LibraryEntry(
            id = "tv",
            kind = MediaKind.SERIES,
            rawTitle = "x",
            files = listOf(file(0, 1), file(1, 1), file(1, 2)),
        )
        assertEquals("f-1-1", entry.primaryFile?.id)
        // 只有特别篇时仍然选得到（取集号最小的）
        val specialsOnly = LibraryEntry(
            id = "tv2",
            kind = MediaKind.SERIES,
            rawTitle = "y",
            files = listOf(file(0, 2), file(0, 1)),
        )
        assertEquals("f-0-1", specialsOnly.primaryFile?.id)
    }

    @Test
    fun 多集文件标签带范围() {
        assertEquals("E1-2", file(1, 1).copy(episodeTo = 2).episodeLabel())
        assertEquals("S2E3-4", file(2, 3).copy(episodeTo = 4).episodeLabel())
        assertEquals("SP1-2", file(0, 1).copy(episodeTo = 2).episodeLabel())
        assertEquals("E1-2 · 标题", file(1, 1, "标题").copy(episodeTo = 2).episodeLabel())
        // 终点不大于起点不显示范围
        assertEquals("E5", file(1, 5).copy(episodeTo = 5).episodeLabel())
        // 0 号集保持 Sp 不带范围
        assertEquals("Sp", file(1, 0).copy(episodeTo = 1).episodeLabel())
    }

    @Test
    fun 顶栏集号多集文件带范围() {
        assertEquals("E1-2", file(1, 1).copy(episodeTo = 2).episodeNumberLabel("特别篇"))
        assertEquals("S2E3-4", file(2, 3).copy(episodeTo = 4).episodeNumberLabel("特别篇"))
        assertEquals("SP1-2", file(0, 1).copy(episodeTo = 2).episodeNumberLabel("特别篇"))
    }

    @Test
    fun 一文件多集按覆盖集数计数() {
        val multi = file(1, 1).copy(episodeTo = 2)
        assertEquals(2, multi.episodeSpan)
        assertEquals(1, file(1, 1).episodeSpan)
        assertEquals(1, file(1, 1).copy(episodeTo = 1).episodeSpan)
        val entry = LibraryEntry(
            id = "tv",
            kind = MediaKind.SERIES,
            rawTitle = "x",
            files = listOf(multi, file(1, 3)),
        )
        assertEquals(3, entry.episodeCount)
        val meta = entry.toSummary(null).meta
        assertTrue(meta.any { it is MetaItem.Season && it.value == 1 })
        assertTrue("S01E01-E02 + E03 应算 3 集", meta.any { it is MetaItem.Episodes && it.value == 3 })
    }
}
