package com.eleventv.tv.data.nfo

import com.eleventv.tv.data.model.CastMember
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** NFO 写出：字段齐全、空字段省略、XML 正确转义，并能被解析器读回。 */
class NfoWriterTest {

    private val file = MediaFile(
        id = "s1|media|电影/流浪地球.mkv",
        serverId = "s1",
        share = "media",
        path = "电影/流浪地球.mkv",
        fileName = "流浪地球.mkv",
        seasonNumber = 1,
        episodeNumber = 1,
        episodeTitle = "第一集",
        episodeOverview = "本集简介",
        rating = 8.2,
        stillUrl = "https://img/still.jpg",
    )

    private val movie = LibraryEntry(
        id = "e1",
        kind = MediaKind.MOVIE,
        rawTitle = "流浪地球",
        year = 2019,
        files = listOf(file),
        title = "流浪地球 & 地球",
        originalTitle = "The Wandering Earth",
        overview = "简介 <含标签>",
        rating = 7.9,
        posterUrl = "https://img/poster.jpg",
        backdropUrl = "https://img/backdrop.jpg",
        genres = listOf("科幻", "灾难"),
        cast = listOf(CastMember("吴京", "刘培强", "https://img/a.jpg")),
        runtimeMin = 125,
        tmdbId = 535167,
        imdbId = "tt7605074",
        doubanId = "26266893",
        franchise = "流浪地球系列",
        scrapedAt = 1L,
    )

    @Test
    fun `电影 NFO 写出后能被解析器读回`() {
        val xml = NfoWriter.movie(movie)
        assertTrue(xml.startsWith("<?xml"))
        assertTrue(xml.contains("<movie>"))
        val meta = (NfoParser.parse(xml) as ParsedNfo.Movie).meta
        assertEquals("流浪地球 & 地球", meta.title)
        assertEquals("The Wandering Earth", meta.originalTitle)
        assertEquals(2019, meta.year)
        assertEquals("简介 <含标签>", meta.overview)
        assertEquals(7.9, meta.rating!!, 0.0001)
        assertEquals(125, meta.runtimeMin)
        assertEquals(listOf("科幻", "灾难"), meta.genres)
        assertEquals("吴京", meta.cast.single().name)
        assertEquals("刘培强", meta.cast.single().character)
        assertEquals("https://img/poster.jpg", meta.posterUrl)
        assertEquals("https://img/backdrop.jpg", meta.backdropUrl)
        assertEquals("流浪地球系列", meta.franchise)
        assertEquals(535167, meta.tmdbId)
        assertEquals("tt7605074", meta.imdbId)
        assertEquals("26266893", meta.doubanId)
    }

    @Test
    fun `剧集 NFO 与单集 NFO 写出正确根标签`() {
        val show = movie.copy(kind = MediaKind.SERIES)
        val showXml = NfoWriter.tvShow(show)
        assertTrue(showXml.contains("<tvshow>"))
        assertTrue((NfoParser.parse(showXml) as ParsedNfo.TvShow).meta.title == "流浪地球 & 地球")

        val epXml = NfoWriter.episode(show, file)
        assertTrue(epXml.contains("<episodedetails>"))
        val ep = (NfoParser.parse(epXml) as ParsedNfo.Episode).episode
        assertEquals("第一集", ep.title)
        assertEquals("本集简介", ep.overview)
        assertEquals(8.2, ep.rating!!, 0.0001)
        assertEquals("https://img/still.jpg", ep.stillUrl)
        assertEquals(1, ep.season)
        assertEquals(1, ep.episode)
    }

    @Test
    fun `空字段省略且空条目只写标题`() {
        val bare = LibraryEntry(
            id = "e2",
            kind = MediaKind.MOVIE,
            rawTitle = "只有文件名",
            files = listOf(file),
        )
        val xml = NfoWriter.movie(bare)
        assertTrue(xml.contains("<title>只有文件名</title>"))
        assertFalse(xml.contains("<plot>"))
        assertFalse(xml.contains("<rating>"))
        assertFalse(xml.contains("<uniqueid"))
        assertFalse(xml.contains("<actor>"))
    }

    @Test
    fun `未识别季集号不写进单集 NFO`() {
        val show = movie.copy(kind = MediaKind.SERIES)
        val unknown = file.copy(seasonNumber = 1, episodeNumber = 1, seasonKnown = false, episodeKnown = false)
        val xml = NfoWriter.episode(show, unknown)
        assertFalse("未识别季号不应写成占位 1", xml.contains("<season>"))
        assertFalse("未识别集号不应写成占位 1", xml.contains("<episode>"))

        // 只识别了集号（例如文件名里有 E04 但没写季号）：只写 episode
        val epOnly = file.copy(seasonNumber = 1, episodeNumber = 4, seasonKnown = false, episodeKnown = true)
        val xml2 = NfoWriter.episode(show, epOnly)
        assertFalse(xml2.contains("<season>"))
        assertTrue(xml2.contains("<episode>4</episode>"))
    }

    @Test
    fun `转义 XML 特殊字符并去掉非法控制字符`() {
        assertEquals("a &amp; b &lt;c&gt; &quot;d&quot; &apos;e&apos;", NfoWriter.esc("a & b <c> \"d\" 'e'"))
        assertEquals("ab", NfoWriter.esc("a\u0001b"))
        assertEquals("第一行\n第二行", NfoWriter.esc("第一行\n第二行"))
    }
}
