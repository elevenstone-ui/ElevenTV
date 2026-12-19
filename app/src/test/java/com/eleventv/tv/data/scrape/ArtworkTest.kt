package com.eleventv.tv.data.scrape

import com.eleventv.tv.data.model.ArtworkKind
import com.eleventv.tv.data.model.ArtworkOption
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.applyArtworkChoice
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 手动更换海报/背景图（2.4.1）：候选解析排序、当前图补位、选择锁定与写回保护。 */
class ArtworkTest {

    private fun file(
        path: String,
        lang: String? = null,
        vote: Double = 0.0,
        count: Int = 0,
        width: Int? = 500,
    ) = ArtworkImageFile(
        path = path,
        width = width,
        height = null,
        language = lang,
        voteAverage = vote,
        voteCount = count,
    )

    @Test
    fun `候选按语言优先级与评分排序`() {
        val files = listOf(
            file("/en.jpg", lang = "en", vote = 8.0),
            file("/textless.jpg", lang = null, vote = 5.0),
            file("/zh_low.jpg", lang = "zh", vote = 6.0),
            file("/zh_high.jpg", lang = "zh", vote = 9.0),
            file("/ja.jpg", lang = "ja", vote = 9.8),
        )
        val ordered = orderArtworkImages(files, ArtworkKind.POSTER, "zh")
        assertEquals(
            listOf(
                "https://image.tmdb.org/t/p/w500/zh_high.jpg",
                "https://image.tmdb.org/t/p/w500/zh_low.jpg",
                "https://image.tmdb.org/t/p/w500/textless.jpg",
                "https://image.tmdb.org/t/p/w500/en.jpg",
                "https://image.tmdb.org/t/p/w500/ja.jpg",
            ),
            ordered.map { it.url },
        )
        // 英文刮削：英文图升到最前，无文字次之，中文/日文靠后
        val enOrdered = orderArtworkImages(files, ArtworkKind.POSTER, "en")
        assertEquals(
            listOf("en.jpg", "textless.jpg", "ja.jpg", "zh_high.jpg", "zh_low.jpg"),
            enOrdered.map { it.url.substringAfterLast('/') },
        )
    }

    @Test
    fun `背景图用 w1280 档位且同级按票数与宽度排序`() {
        val files = listOf(
            file("bg_low.jpg", lang = "zh", vote = 8.0, count = 2, width = 1280),
            file("bg_high.jpg", lang = "zh", vote = 8.0, count = 9, width = 1920),
            file("bg_wide.jpg", lang = "zh", vote = 8.0, count = 9, width = 2560),
        )
        val ordered = orderArtworkImages(files, ArtworkKind.BACKDROP, "zh")
        assertEquals(
            listOf(
                "https://image.tmdb.org/t/p/w1280/bg_wide.jpg",
                "https://image.tmdb.org/t/p/w1280/bg_high.jpg",
                "https://image.tmdb.org/t/p/w1280/bg_low.jpg",
            ),
            ordered.map { it.url },
        )
        assertEquals(2560, ordered.first().width)
    }

    @Test
    fun `同路径去重且超过上限截断`() {
        val files = listOf(
            file("/dup.jpg", vote = 3.0),
            file("/dup.jpg", vote = 9.0),
            file("/b.jpg", vote = 5.0),
            file("/c.jpg", vote = 1.0),
        )
        val ordered = orderArtworkImages(files, ArtworkKind.POSTER, "zh", limit = 2)
        assertEquals(
            listOf(
                "https://image.tmdb.org/t/p/w500/dup.jpg",
                "https://image.tmdb.org/t/p/w500/b.jpg",
            ),
            ordered.map { it.url },
        )
        assertTrue(orderArtworkImages(files, ArtworkKind.POSTER, "zh", limit = 0).isEmpty())
    }

    @Test
    fun `解析 TMDB 图片响应并忽略缺少路径的条目`() {
        val json = Http.json.parseToJsonElement(
            """
            {
              "posters": [
                {"file_path": "/zh.jpg", "width": 1000, "height": 1500, "iso_639_1": "zh", "vote_average": 7.5, "vote_count": 20},
                {"file_path": "", "iso_639_1": "en"},
                {"width": 500, "iso_639_1": "en"},
                {"file_path": "/en.jpg", "iso_639_1": "en", "vote_average": 6.0}
              ],
              "backdrops": [
                {"file_path": "/bg.jpg", "width": 1920, "height": 1080, "iso_639_1": null}
              ]
            }
            """.trimIndent(),
        ).jsonObject
        val posters = parseArtworkImages(json, ArtworkKind.POSTER, "zh")
        assertEquals(2, posters.size)
        assertEquals("https://image.tmdb.org/t/p/w500/zh.jpg", posters[0].url)
        assertEquals(1000, posters[0].width)
        assertEquals("zh", posters[0].language)
        assertEquals("https://image.tmdb.org/t/p/w500/en.jpg", posters[1].url)
        val backdrops = parseArtworkImages(json, ArtworkKind.BACKDROP, "zh")
        assertEquals("https://image.tmdb.org/t/p/w1280/bg.jpg", backdrops.single().url)
    }

    @Test
    fun `当前图片不在候选中时补到最前且不重复`() {
        val options = listOf(
            ArtworkOption(url = "https://img/b.jpg"),
            ArtworkOption(url = "https://img/a.jpg"),
        )
        // 已在列表里：顺序与数量都不变
        assertEquals(options, withCurrentArtwork("https://img/a.jpg", options))
        // 不在列表里（豆瓣/NFO/旧刮削）：补到最前
        val withCurrent = withCurrentArtwork("https://img/douban.jpg", options)
        assertEquals("https://img/douban.jpg", withCurrent.first().url)
        assertEquals(3, withCurrent.size)
        // 空白当前值不补空卡
        assertEquals(options, withCurrentArtwork("  ", options))
        assertEquals(emptyList<ArtworkOption>(), withCurrentArtwork(null, emptyList()))
    }

    private fun entry() = LibraryEntry(
        id = "e1",
        kind = MediaKind.MOVIE,
        rawTitle = "片名",
        posterUrl = "https://img/old-poster.jpg",
        backdropUrl = "https://img/old-backdrop.jpg",
    )

    @Test
    fun `选择图片写入地址并锁定对应类型`() {
        val posterPicked = applyArtworkChoice(entry(), ArtworkKind.POSTER, " https://img/new-poster.jpg ")
        assertEquals("https://img/new-poster.jpg", posterPicked.posterUrl)
        assertTrue(posterPicked.posterLocked)
        assertFalse(posterPicked.backdropLocked)
        assertEquals("https://img/old-backdrop.jpg", posterPicked.backdropUrl)

        val backdropPicked = applyArtworkChoice(posterPicked, ArtworkKind.BACKDROP, "https://img/new-bg.jpg")
        assertEquals("https://img/new-bg.jpg", backdropPicked.backdropUrl)
        assertTrue(backdropPicked.backdropLocked)
        assertTrue(backdropPicked.posterLocked)
        assertEquals("https://img/new-poster.jpg", backdropPicked.posterUrl)
    }

    @Test
    fun `解除锁定只清标记保留当前图片`() {
        val locked = entry().copy(
            posterUrl = "https://img/new-poster.jpg",
            posterLocked = true,
            backdropUrl = "https://img/new-bg.jpg",
            backdropLocked = true,
        )
        val unlockedPoster = applyArtworkChoice(locked, ArtworkKind.POSTER, null)
        assertFalse(unlockedPoster.posterLocked)
        assertEquals("https://img/new-poster.jpg", unlockedPoster.posterUrl)
        assertTrue(unlockedPoster.backdropLocked)
        assertEquals("https://img/new-bg.jpg", unlockedPoster.backdropUrl)

        val blankUnlock = applyArtworkChoice(locked, ArtworkKind.BACKDROP, "   ")
        assertFalse(blankUnlock.backdropLocked)
        assertEquals("https://img/new-bg.jpg", blankUnlock.backdropUrl)
    }

    @Test
    fun `非 http 地址不写入也不改锁`() {
        val base = entry()
        assertEquals(base, applyArtworkChoice(base, ArtworkKind.POSTER, "file:///sdcard/poster.jpg"))
        assertEquals(base, applyArtworkChoice(base, ArtworkKind.POSTER, "not-a-url"))
        val locked = base.copy(posterLocked = true)
        assertEquals(locked, applyArtworkChoice(locked, ArtworkKind.POSTER, "javascript:alert(1)"))
    }

    @Test
    fun `手动锁定的图片不被自动刮削覆盖`() {
        val locked = entry().copy(posterLocked = true, backdropLocked = true)
        val result = ScrapeResult(
            posterUrl = "https://img/tmdb-poster.jpg",
            backdropUrl = "https://img/tmdb-bg.jpg",
        )
        val (poster, backdrop) = mergeArtworkUrls(locked, result, scrapePoster = true, scrapeBackdrop = true)
        assertEquals("https://img/old-poster.jpg", poster)
        assertEquals("https://img/old-backdrop.jpg", backdrop)

        // 只锁海报：背景图仍可被新结果覆盖
        val onlyPoster = entry().copy(posterLocked = true)
        val (poster2, backdrop2) = mergeArtworkUrls(onlyPoster, result, true, true)
        assertEquals("https://img/old-poster.jpg", poster2)
        assertEquals("https://img/tmdb-bg.jpg", backdrop2)
    }

    @Test
    fun `未锁定时沿用开关与只填空语义`() {
        val base = entry()
        val result = ScrapeResult(
            posterUrl = "https://img/tmdb-poster.jpg",
            backdropUrl = null,
        )
        val (p1, b1) = mergeArtworkUrls(base, result, scrapePoster = true, scrapeBackdrop = true)
        assertEquals("https://img/tmdb-poster.jpg", p1)
        assertEquals("https://img/old-backdrop.jpg", b1)
        val (p2, b2) = mergeArtworkUrls(base, result, scrapePoster = false, scrapeBackdrop = true)
        assertEquals("https://img/old-poster.jpg", p2)
        assertEquals("https://img/old-backdrop.jpg", b2)
        // 新结果为空时保留旧值
        val (p3, _) = mergeArtworkUrls(base, ScrapeResult(), scrapePoster = true, scrapeBackdrop = true)
        assertEquals("https://img/old-poster.jpg", p3)
    }
}
