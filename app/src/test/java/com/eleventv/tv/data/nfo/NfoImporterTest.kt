package com.eleventv.tv.data.nfo

import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** NFO 应用规则：文件定位、字段覆盖、标记与排序。 */
class NfoImporterTest {

    private fun file(path: String, season: Int = 1, episode: Int = 1) = MediaFile(
        id = "s1|media|$path",
        serverId = "s1",
        share = "media",
        path = path,
        fileName = path.substringAfterLast('/'),
        seasonNumber = season,
        episodeNumber = episode,
    )

    private fun entry(
        kind: MediaKind,
        files: List<MediaFile>,
        title: String = "原始标题",
    ) = LibraryEntry(
        id = "e1",
        kind = kind,
        rawTitle = title,
        files = files,
        addedAt = 1L,
    )

    private val movieNfo = """
        <movie>
          <title>NFO 片名</title>
          <year>2019</year>
          <plot>NFO 简介</plot>
          <rating>7.5</rating>
          <genre>科幻</genre>
          <uniqueid type="tmdb">100</uniqueid>
        </movie>
    """.trimIndent()

    @Test
    fun `单文件电影优先使用 movie_nfo`() {
        val f = file("电影/流浪地球/流浪地球.mkv")
        val entries = listOf(entry(MediaKind.MOVIE, listOf(f)))
        val out = NfoImporter.apply(
            entries,
            mapOf(
                "s1|media|电影/流浪地球/movie.nfo" to movieNfo,
                "s1|media|电影/流浪地球/流浪地球.nfo" to "<movie><title>同名 NFO</title></movie>",
            ),
            now = 1234L,
        ).single()
        assertEquals("NFO 片名", out.title)
        assertEquals(2019, out.year)
        assertEquals("NFO 简介", out.overview)
        assertEquals(7.5, out.rating!!, 0.0001)
        assertEquals(listOf("科幻"), out.genres)
        assertEquals(100, out.tmdbId)
        assertTrue(out.nfoImported)
        assertEquals("NFO", out.scrapeSource)
        assertEquals(1234L, out.scrapedAt)
        assertTrue(out.scraped)
    }

    @Test
    fun `单文件电影没有 movie_nfo 时回落到同名 NFO`() {
        val f = file("电影/流浪地球.mkv")
        val out = NfoImporter.apply(
            listOf(entry(MediaKind.MOVIE, listOf(f))),
            mapOf("s1|media|电影/流浪地球.nfo" to movieNfo),
            now = 1L,
        ).single()
        assertEquals("NFO 片名", out.title)
        assertTrue(out.nfoImported)
    }

    @Test
    fun `多文件电影逐个读同名 NFO`() {
        val f1 = file("电影/流浪地球/cd1.mkv")
        val f2 = file("电影/流浪地球/cd2.mkv")
        val out = NfoImporter.apply(
            listOf(entry(MediaKind.MOVIE, listOf(f1, f2))),
            mapOf(
                "s1|media|电影/流浪地球/cd1.nfo" to "<movie><title>版本一</title></movie>",
                "s1|media|电影/流浪地球/cd2.nfo" to "<movie><title>版本二</title></movie>",
            ),
            now = 1L,
        ).single()
        // 多文件电影取第一个命中的同名 NFO
        assertEquals("版本一", out.title)
        assertTrue(out.nfoImported)
    }

    @Test
    fun `剧集从上层目录找 tvshow_nfo 并应用单集 NFO`() {
        val f1 = file("剧集/三体/Season 1/01.mkv", season = 1, episode = 1)
        val f2 = file("剧集/三体/Season 1/02.mkv", season = 1, episode = 2)
        val out = NfoImporter.apply(
            listOf(entry(MediaKind.SERIES, listOf(f2, f1))),
            mapOf(
                "s1|media|剧集/三体/tvshow.nfo" to
                    "<tvshow><title>三体</title><year>2023</year><plot>剧集简介</plot></tvshow>",
                "s1|media|剧集/三体/Season 1/01.nfo" to
                    "<episodedetails><title>科学边界</title><plot>第一集简介</plot></episodedetails>",
                "s1|media|剧集/三体/Season 1/02.nfo" to
                    "<episodedetails><title>射手和农场主</title><season>1</season><episode>2</episode></episodedetails>",
            ),
            now = 9L,
        ).single()
        assertEquals("三体", out.title)
        assertEquals(2023, out.year)
        assertEquals("剧集简介", out.overview)
        assertTrue(out.nfoImported)
        assertEquals("科学边界", out.files.first { it.fileName == "01.mkv" }.episodeTitle)
        assertEquals("第一集简介", out.files.first { it.fileName == "01.mkv" }.episodeOverview)
        assertEquals("射手和农场主", out.files.first { it.fileName == "02.mkv" }.episodeTitle)
    }

    @Test
    fun `单集 NFO 的季集号会覆盖并重新排序`() {
        val f1 = file("剧集/Show/01.mkv", season = 1, episode = 1)
        val f2 = file("剧集/Show/02.mkv", season = 1, episode = 2)
        val out = NfoImporter.apply(
            listOf(entry(MediaKind.SERIES, listOf(f1, f2))),
            mapOf(
                "s1|media|剧集/Show/01.nfo" to
                    "<episodedetails><title>第二集</title><season>1</season><episode>2</episode></episodedetails>",
                "s1|media|剧集/Show/02.nfo" to
                    "<episodedetails><title>第一集</title><season>1</season><episode>1</episode></episodedetails>",
            ),
            now = 1L,
        ).single()
        assertEquals(listOf("第一集", "第二集"), out.files.map { it.episodeTitle })
        assertEquals(listOf(1, 2), out.files.map { it.episodeNumber })
        assertTrue(out.nfoImported)
    }

    @Test
    fun `没有任何 NFO 时条目原样返回`() {
        val e = entry(MediaKind.MOVIE, listOf(file("电影/某片.mkv")))
        val out = NfoImporter.apply(listOf(e), mapOf("s1|media|电影/别的.nfo" to movieNfo), now = 1L).single()
        assertEquals(e, out)
        assertFalse(out.nfoImported)
        assertNull(out.title)
        assertEquals(0L, out.scrapedAt)
    }

    @Test
    fun `手动锁定匹配的条目不应用 NFO`() {
        val f = file("电影/某片.mkv")
        val locked = entry(MediaKind.MOVIE, listOf(f)).copy(
            title = "手动锁定的片名",
            tmdbId = 888,
            matchLocked = true,
            scrapedAt = 5L,
        )
        val out = NfoImporter.apply(
            listOf(locked),
            mapOf("s1|media|电影/某片.nfo" to movieNfo),
            now = 9L,
        ).single()
        assertEquals(locked, out)
        assertEquals("手动锁定的片名", out.title)
        assertEquals(888, out.tmdbId)
        assertFalse(out.nfoImported)
    }

    @Test
    fun `NFO 里缺失的字段不覆盖已有值`() {
        val f = file("电影/某片.mkv")
        val existing = entry(MediaKind.MOVIE, listOf(f)).copy(
            title = "已有片名",
            overview = "已有简介",
        )
        val out = NfoImporter.apply(
            listOf(existing),
            mapOf("s1|media|电影/某片.nfo" to "<movie><title>新片名</title></movie>"),
            now = 1L,
        ).single()
        assertEquals("新片名", out.title)
        assertEquals("已有简介", out.overview)
    }

    @Test
    fun `空 NFO 不打已导入标记也不计入已刮削`() {
        // 审查 P1-14：<movie/> 解析出全空 meta，以前也会打 nfoImported + scrapedAt，
        // 把条目永久挡在自动刮削之外。没有实际字段变化就不该打标。
        val f = file("电影/空NFO/某片.mkv")
        val original = entry(MediaKind.MOVIE, listOf(f))
        val out = NfoImporter.apply(
            listOf(original),
            mapOf("s1|media|电影/空NFO/某片.nfo" to "<movie/>"),
            now = 1234L,
        ).single()
        assertEquals(original, out)
        assertFalse(out.nfoImported)
        assertFalse(out.scraped)
        assertNull(out.scrapeSource)
    }

    @Test
    fun `只有注释的 NFO 不打已导入标记`() {
        val f = file("电影/注释NFO/某片.mkv")
        val original = entry(MediaKind.MOVIE, listOf(f))
        val out = NfoImporter.apply(
            listOf(original),
            mapOf("s1|media|电影/注释NFO/某片.nfo" to "<!-- 只有注释 -->"),
            now = 1234L,
        ).single()
        assertEquals(original, out)
        assertFalse(out.nfoImported)
    }

    @Test
    fun `空 episodedetails 不改动文件也不打标`() {
        val f = file("剧/空集NFO/Show/S01E01.mkv", season = 1, episode = 1)
        val original = entry(MediaKind.SERIES, listOf(f))
        val out = NfoImporter.apply(
            listOf(original),
            mapOf("s1|media|剧/空集NFO/Show/S01E01.nfo" to "<episodedetails/>"),
            now = 1234L,
        ).single()
        assertEquals(original, out)
        assertFalse(out.nfoImported)
    }

    @Test
    fun `NFO 读到季集号时标记为已知`() {
        // 审查 P2-4：扫描没识别出季集的文件是占位 1/1（known=false），
        // NFO 里明确写了 <season>/<episode> 后应转为已知，导出时才能原样写回去
        val f = file("剧/Show/unknown.mkv").copy(seasonKnown = false, episodeKnown = false)
        val original = entry(MediaKind.SERIES, listOf(f))
        val nfo = "<episodedetails><title>第 2 集</title><season>2</season><episode>3</episode></episodedetails>"
        val out = NfoImporter.apply(
            listOf(original),
            mapOf("s1|media|剧/Show/unknown.nfo" to nfo),
            now = 9L,
        ).single()
        val outFile = out.files.single()
        assertEquals(2, outFile.seasonNumber)
        assertEquals(3, outFile.episodeNumber)
        assertTrue(outFile.seasonKnown)
        assertTrue(outFile.episodeKnown)
        assertTrue(out.nfoImported)
    }

    @Test
    fun `手动锁定的海报和背景图不被 NFO 覆盖`() {
        val f = file("电影/流浪地球/流浪地球.mkv")
        val locked = entry(MediaKind.MOVIE, listOf(f)).copy(
            posterUrl = "https://img/manual-poster.jpg",
            posterLocked = true,
            backdropUrl = null,
            backdropLocked = false,
        )
        val nfo = """
            <movie>
              <title>NFO 片名</title>
              <poster>https://img/nfo-poster.jpg</poster>
              <fanart><thumb>https://img/nfo-bg.jpg</thumb></fanart>
            </movie>
        """.trimIndent()
        val out = NfoImporter.apply(
            listOf(locked),
            mapOf("s1|media|电影/流浪地球/movie.nfo" to nfo),
            now = 5L,
        ).single()
        assertEquals("https://img/manual-poster.jpg", out.posterUrl)
        assertTrue(out.posterLocked)
        // 背景图未锁定：NFO 可以补上
        assertEquals("https://img/nfo-bg.jpg", out.backdropUrl)
    }

    @Test
    fun `手动锁定的单集剧照不被 NFO 覆盖`() {
        val f = file("剧集/Show/01.mkv", season = 1, episode = 1).copy(
            stillUrl = "https://img/manual-still.jpg",
            stillLocked = true,
        )
        val original = entry(MediaKind.SERIES, listOf(f))
        val nfo = "<episodedetails><title>第一集</title><thumb>https://img/nfo-still.jpg</thumb></episodedetails>"
        val out = NfoImporter.apply(
            listOf(original),
            mapOf("s1|media|剧集/Show/01.nfo" to nfo),
            now = 1L,
        ).single()
        val lockedFile = out.files.single()
        assertEquals("https://img/manual-still.jpg", lockedFile.stillUrl)
        assertTrue(lockedFile.stillLocked)
        assertEquals("第一集", lockedFile.episodeTitle)

        val open = entry(MediaKind.SERIES, listOf(file("剧集/Show/01.mkv", season = 1, episode = 1)))
        val out2 = NfoImporter.apply(
            listOf(open),
            mapOf("s1|media|剧集/Show/01.nfo" to nfo),
            now = 2L,
        ).single().files.single()
        assertEquals("https://img/nfo-still.jpg", out2.stillUrl)
    }
}
