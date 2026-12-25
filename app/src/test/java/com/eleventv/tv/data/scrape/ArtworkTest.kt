package com.eleventv.tv.data.scrape

import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.ArtworkKind
import com.eleventv.tv.data.model.ArtworkOption
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.applyArtworkChoice
import com.eleventv.tv.data.model.applyEpisodeStillChoice
import com.eleventv.tv.data.model.applyFranchisePosterChoice
import com.eleventv.tv.data.model.clearArtworkLocks
import com.eleventv.tv.data.model.clearedScrapeKeepingManualArtwork
import com.eleventv.tv.ui.components.ArtworkLoadFailures
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun `当前图片始终排最前且不重复`() {
        val options = listOf(
            ArtworkOption(url = "https://img/b.jpg"),
            ArtworkOption(url = "https://img/a.jpg"),
        )
        // 已在列表里：挪到最前，数量不变
        val moved = withCurrentArtwork("https://img/a.jpg", options)
        assertEquals(listOf("https://img/a.jpg", "https://img/b.jpg"), moved.map { it.url })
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

    @Test
    fun `单集剧照解析 stills 并输出 w780`() {
        val json = Http.json.parseToJsonElement(
            """
            {
              "stills": [
                {"file_path": "/still_a.jpg", "width": 1920, "height": 1080, "iso_639_1": null, "vote_average": 5.0, "vote_count": 3},
                {"file_path": "/still_b.jpg", "width": 1920, "height": 1080, "iso_639_1": "en", "vote_average": 8.0, "vote_count": 9},
                {"file_path": "", "width": 1920}
              ]
            }
            """.trimIndent(),
        ).jsonObject
        val options = parseArtworkImages(json, ArtworkKind.EPISODE_STILL, "zh")
        assertEquals(
            listOf(
                "https://image.tmdb.org/t/p/w780/still_a.jpg",
                "https://image.tmdb.org/t/p/w780/still_b.jpg",
            ),
            options.map { it.url },
        )
    }

    @Test
    fun `解析系列封面响应系列海报优先再各电影海报`() {
        val json = Http.json.parseToJsonElement(
            """
            {
              "poster_path": "/collection.jpg",
              "backdrop_path": "/collection_bg.jpg",
              "parts": [
                {"poster_path": "/p1.jpg"},
                {"poster_path": "/collection.jpg"},
                {"poster_path": "/p2.jpg"},
                {"poster_path": null}
              ]
            }
            """.trimIndent(),
        ).jsonObject
        val images = parseCollectionArtwork(json)
        assertEquals(
            listOf(
                "https://image.tmdb.org/t/p/w500/collection.jpg",
                "https://image.tmdb.org/t/p/w500/p1.jpg",
                "https://image.tmdb.org/t/p/w500/p2.jpg",
            ),
            images.posters.map { it.url },
        )
        assertEquals(
            "https://image.tmdb.org/t/p/w1280/collection_bg.jpg",
            images.backdrops.single().url,
        )
    }

    private fun mediaFile(
        id: String,
        episode: Int = 1,
        still: String? = null,
    ) = MediaFile(
        id = id,
        serverId = "s1",
        share = "media",
        path = "/tv/$id.mkv",
        fileName = "$id.mkv",
        seasonNumber = 1,
        episodeNumber = episode,
        stillUrl = still,
    )

    @Test
    fun `单集剧照选择只改目标集并锁定`() {
        val f1 = mediaFile("f1", episode = 1, still = "https://img/old1.jpg")
        val f2 = mediaFile("f2", episode = 2, still = "https://img/old2.jpg")
        val base = LibraryEntry(id = "e", kind = MediaKind.SERIES, rawTitle = "剧", files = listOf(f1, f2))

        val picked = applyEpisodeStillChoice(base, "f1", " https://img/new1.jpg ")
        val nf1 = picked.files.first { it.id == "f1" }
        assertEquals("https://img/new1.jpg", nf1.stillUrl)
        assertTrue(nf1.stillLocked)
        val nf2 = picked.files.first { it.id == "f2" }
        assertFalse(nf2.stillLocked)
        assertEquals("https://img/old2.jpg", nf2.stillUrl)

        val unlocked = applyEpisodeStillChoice(picked, "f1", "  ")
        assertFalse(unlocked.files.first { it.id == "f1" }.stillLocked)
        assertEquals("https://img/new1.jpg", unlocked.files.first { it.id == "f1" }.stillUrl)
        assertEquals("https://img/old2.jpg", unlocked.files.first { it.id == "f2" }.stillUrl)

        assertEquals(base, applyEpisodeStillChoice(base, "f1", "file:///still.jpg"))
        assertEquals(base, applyEpisodeStillChoice(base, "missing", "https://img/x.jpg"))
    }

    @Test
    fun `锁定的单集剧照不被自动刮削覆盖`() {
        val lockedFile = mediaFile("f1", episode = 1, still = "https://img/manual.jpg")
            .copy(stillLocked = true)
        assertEquals("https://img/manual.jpg", mergeEpisodeStillUrl(lockedFile, "https://img/tmdb.jpg"))

        val openFile = mediaFile("f2", episode = 2, still = "https://img/old.jpg")
        assertEquals("https://img/tmdb.jpg", mergeEpisodeStillUrl(openFile, "https://img/tmdb.jpg"))
        assertEquals("https://img/old.jpg", mergeEpisodeStillUrl(openFile, null))
    }

    @Test
    fun `系列封面选择同步全部同系列电影并支持解锁`() {
        val a = LibraryEntry(
            id = "a", kind = MediaKind.MOVIE, rawTitle = "A", franchise = "异形",
            addedAt = 10, posterUrl = "https://img/a.jpg",
        )
        val b = LibraryEntry(
            id = "b", kind = MediaKind.MOVIE, rawTitle = "B", franchise = " 异形 ",
            addedAt = 20, posterUrl = "https://img/b.jpg",
        )
        val other = LibraryEntry(
            id = "c", kind = MediaKind.MOVIE, rawTitle = "C", franchise = "Matrix",
            posterUrl = "https://img/c.jpg",
        )
        val series = LibraryEntry(id = "s", kind = MediaKind.SERIES, rawTitle = "S", franchise = "异形")
        val all = listOf(a, b, other, series)

        val changed = applyFranchisePosterChoice(all, "异形", "https://img/series.jpg")
        assertEquals(setOf("a", "b"), changed.keys)
        assertTrue(changed.values.all {
            it.franchisePosterUrl == "https://img/series.jpg" && it.franchisePosterLocked
        })

        val entries = all.map { changed[it.id] ?: it }
        val cleared = applyFranchisePosterChoice(entries, " 异形 ", null)
        assertEquals(setOf("a", "b"), cleared.keys)
        assertTrue(cleared.values.all { it.franchisePosterUrl == null && !it.franchisePosterLocked })

        assertTrue(applyFranchisePosterChoice(entries, "异形", "ftp://img/x.jpg").isEmpty())
        assertTrue(applyFranchisePosterChoice(entries, "  ", "https://img/x.jpg").isEmpty())
    }

    @Test
    fun `清图片锁同时清三类锁与系列封面锁并保留当前图片`() {
        val f = mediaFile("f1", episode = 1, still = "https://img/still.jpg").copy(stillLocked = true)
        val locked = LibraryEntry(
            id = "e",
            kind = MediaKind.SERIES,
            rawTitle = "剧",
            files = listOf(f),
            posterUrl = "https://img/poster.jpg",
            posterLocked = true,
            backdropUrl = "https://img/backdrop.jpg",
            backdropLocked = true,
            franchisePosterUrl = "https://img/franchise.jpg",
            franchisePosterLocked = true,
        )
        val cleared = locked.clearArtworkLocks()
        assertFalse(cleared.posterLocked)
        assertFalse(cleared.backdropLocked)
        assertFalse(cleared.files.single().stillLocked)
        assertFalse("系列封面锁也必须清掉（2.4.10 P2-1）", cleared.franchisePosterLocked)
        assertNull("旧系列封面 URL 一并清空，避免换系列串图", cleared.franchisePosterUrl)
        assertEquals("https://img/poster.jpg", cleared.posterUrl)
        assertEquals("https://img/backdrop.jpg", cleared.backdropUrl)
        assertEquals("https://img/still.jpg", cleared.files.single().stillUrl)
        // 没有任何锁时原样返回（不产生无谓 copy）
        val plain = locked.copy(
            posterLocked = false,
            backdropLocked = false,
            franchisePosterLocked = false,
            franchisePosterUrl = null,
            files = listOf(mediaFile("f2", episode = 1, still = "https://img/still.jpg")),
        )
        assertTrue(plain === plain.clearArtworkLocks())
    }

    @Test
    fun `Fanart 电影候选按语言与点赞排序并过滤非法地址`() {
        val json = Http.json.parseToJsonElement(
            """
            {
              "movieposter": [
                {"url": "https://assets.fanart.tv/movies/1/zh_low.jpg", "lang": "zh", "likes": "2"},
                {"url": "https://assets.fanart.tv/movies/1/zh_high.jpg", "lang": "zh", "likes": "9"},
                {"url": "https://assets.fanart.tv/movies/1/textless.jpg", "lang": "00", "likes": "5"},
                {"url": "https://assets.fanart.tv/movies/1/en.jpg", "lang": "en", "likes": "100"},
                {"url": "https://assets.fanart.tv/movies/1/zh_high.jpg", "lang": "zh", "likes": "1"},
                {"url": "ftp://bad/x.jpg", "lang": "zh", "likes": "99"},
                {"url": "https://assets.fanart.tv/movies/1/ja.jpg", "lang": "ja", "likes": "50"}
              ],
              "moviebackground": [
                {"url": "https://assets.fanart.tv/movies/1/bg_en.jpg", "lang": "en", "likes": "1"},
                {"url": "https://assets.fanart.tv/movies/1/bg_zh.jpg", "lang": "zh", "likes": "3"}
              ],
              "moviethumb": [
                {"url": "https://assets.fanart.tv/movies/1/thumb.jpg", "lang": "zh", "likes": "50"}
              ]
            }
            """.trimIndent(),
        ).jsonObject
        val images = parseFanartArtwork(json, isMovie = true, scrapeLanguage = "zh")
        assertEquals(
            listOf(
                "https://assets.fanart.tv/movies/1/zh_high.jpg",
                "https://assets.fanart.tv/movies/1/zh_low.jpg",
                "https://assets.fanart.tv/movies/1/textless.jpg",
                "https://assets.fanart.tv/movies/1/en.jpg",
                "https://assets.fanart.tv/movies/1/ja.jpg",
            ),
            images.posters.map { it.url },
        )
        assertNull(images.posters.first { it.url.endsWith("textless.jpg") }.language)
        assertEquals(
            listOf(
                "https://assets.fanart.tv/movies/1/bg_zh.jpg",
                "https://assets.fanart.tv/movies/1/bg_en.jpg",
            ),
            images.backdrops.map { it.url },
        )
    }

    @Test
    fun `Fanart 剧集候选取 tvposter 与两种背景图`() {
        val json = Http.json.parseToJsonElement(
            """
            {
              "movieposter": [{"url": "https://assets.fanart.tv/movies/ignored.jpg", "lang": "zh", "likes": "99"}],
              "tvposter": [
                {"url": "https://assets.fanart.tv/tv/2/zh.jpg", "lang": "zh", "likes": "1"},
                {"url": "https://assets.fanart.tv/tv/2/en.jpg", "lang": "en", "likes": "9"}
              ],
              "showbackground": [{"url": "https://assets.fanart.tv/tv/2/show.jpg", "lang": "zh", "likes": "2"}],
              "tvbackground": [{"url": "https://assets.fanart.tv/tv/2/old.jpg", "lang": "en", "likes": "99"}]
            }
            """.trimIndent(),
        ).jsonObject
        val images = parseFanartArtwork(json, isMovie = false, scrapeLanguage = "zh")
        assertEquals(
            listOf(
                "https://assets.fanart.tv/tv/2/zh.jpg",
                "https://assets.fanart.tv/tv/2/en.jpg",
            ),
            images.posters.map { it.url },
        )
        assertEquals(
            listOf(
                "https://assets.fanart.tv/tv/2/show.jpg",
                "https://assets.fanart.tv/tv/2/old.jpg",
            ),
            images.backdrops.map { it.url },
        )
    }

    @Test
    fun `Fanart 明文与缺协议地址规范为 https 后去重`() {
        val json = Http.json.parseToJsonElement(
            """
            {
              "movieposter": [
                {"url": " http://assets.fanart.tv/movies/3/a.jpg ", "lang": "zh", "likes": "5"},
                {"url": "https://assets.fanart.tv/movies/3/a.jpg", "lang": "zh", "likes": "1"},
                {"url": "assets.fanart.tv/movies/3/b.jpg", "lang": "en", "likes": "9"},
                {"url": "//assets.fanart.tv/movies/3/c.jpg", "lang": "en", "likes": "3"},
                {"url": "http://host:99999/x.jpg", "lang": "zh", "likes": "99"}
              ]
            }
            """.trimIndent(),
        ).jsonObject
        val images = parseFanartArtwork(json, isMovie = true, scrapeLanguage = "zh")
        assertEquals(
            listOf(
                "https://assets.fanart.tv/movies/3/a.jpg",
                "https://assets.fanart.tv/movies/3/b.jpg",
                "https://assets.fanart.tv/movies/3/c.jpg",
            ),
            images.posters.map { it.url },
        )
        assertNull(normalizeFanartUrl("ftp://assets.fanart.tv/x.jpg"))
        assertNull(normalizeFanartUrl(""))
        assertNull(normalizeFanartUrl(null))
    }

    @Test
    fun `Fanart 剧集缩略图并入背景图候选并去重`() {
        val json = Http.json.parseToJsonElement(
            """
            {
              "showbackground": [{"url": "https://assets.fanart.tv/tv/9/bg.jpg", "lang": "en", "likes": "10"}],
              "showthumbs": [
                {"url": "https://assets.fanart.tv/tv/9/thumb1.jpg", "lang": "en", "likes": "1"},
                {"url": "https://assets.fanart.tv/tv/9/bg.jpg", "lang": "zh", "likes": "99"}
              ],
              "tvthumb": [{"url": "https://assets.fanart.tv/tv/9/thumb2.jpg", "lang": "en", "likes": "5"}]
            }
            """.trimIndent(),
        ).jsonObject
        // 英文刮削：同级按 likes 降序，showbackground 与 showthumbs 的重复 bg.jpg 合并成一条，
        // 且 bg.jpg 的排序采用先见到的条目（showbackground 在前、likes=10）
        val images = parseFanartArtwork(json, isMovie = false, scrapeLanguage = "en")
        assertEquals(
            listOf(
                "https://assets.fanart.tv/tv/9/bg.jpg",
                "https://assets.fanart.tv/tv/9/thumb2.jpg",
                "https://assets.fanart.tv/tv/9/thumb1.jpg",
            ),
            images.backdrops.map { it.url },
        )
        assertTrue(images.posters.isEmpty())
    }

    @Test
    fun `合并候选对同一图片的 http 与 https 写法去重`() {
        val tmdb = listOf(
            ArtworkOption(url = "https://image.tmdb.org/t/p/w500/t1.jpg"),
            ArtworkOption(url = "http://assets.fanart.tv/x.jpg"),
        )
        val fanart = listOf(
            ArtworkOption(url = "https://assets.fanart.tv/x.jpg", language = "zh"),
            ArtworkOption(url = "https://assets.fanart.tv/y.jpg"),
        )
        assertEquals(
            listOf(
                "https://image.tmdb.org/t/p/w500/t1.jpg",
                "http://assets.fanart.tv/x.jpg",
                "https://assets.fanart.tv/y.jpg",
            ),
            mergeArtworkOptions(tmdb, fanart).map { it.url },
        )
        assertEquals("https://assets.fanart.tv/x.jpg", artworkDedupeKey("//ASSETS.fanart.tv/x.jpg"))
        assertEquals("https://assets.fanart.tv/x.jpg", artworkDedupeKey("HTTP://assets.fanart.tv/x.jpg"))
        assertEquals("https://assets.fanart.tv/x.jpg", artworkDedupeKey("https://assets.fanart.tv/x.jpg"))
        assertEquals("https://image.tmdb.org/t/p/w500/t1.jpg", artworkDedupeKey("https://image.tmdb.org/t/p/w500/t1.jpg"))
    }

    @Test
    fun `合并 TMDB 与 Fanart 候选保持顺序并按 URL 去重`() {
        val tmdb = listOf(
            ArtworkOption(url = "https://image.tmdb.org/t/p/w500/t1.jpg"),
            ArtworkOption(url = "https://img/shared.jpg"),
        )
        val fanart = listOf(
            ArtworkOption(url = "https://img/shared.jpg", language = "zh"),
            ArtworkOption(url = "https://assets.fanart.tv/f1.jpg"),
        )
        assertEquals(
            listOf(
                "https://image.tmdb.org/t/p/w500/t1.jpg",
                "https://img/shared.jpg",
                "https://assets.fanart.tv/f1.jpg",
            ),
            mergeArtworkOptions(tmdb, fanart).map { it.url },
        )
        assertEquals(tmdb, mergeArtworkOptions(tmdb, emptyList()))
        assertEquals(fanart, mergeArtworkOptions(emptyList(), fanart))
        assertEquals(emptyList<ArtworkOption>(), mergeArtworkOptions(emptyList(), emptyList()))
    }

    @Test
    fun `失败图片记录支持清除、重试与上限淘汰`() {
        ArtworkLoadFailures.clearAll()
        ArtworkLoadFailures.mark("https://assets.fanart.tv/a.jpg")
        assertTrue(ArtworkLoadFailures.contains("https://assets.fanart.tv/a.jpg"))
        ArtworkLoadFailures.clear("https://assets.fanart.tv/a.jpg")
        assertFalse(ArtworkLoadFailures.contains("https://assets.fanart.tv/a.jpg"))
        // 重复标记只保留一条，重试后再次失败应排到最新
        ArtworkLoadFailures.mark("https://assets.fanart.tv/b.jpg")
        ArtworkLoadFailures.mark("https://assets.fanart.tv/b.jpg")
        assertEquals(1, ArtworkLoadFailures.size())
        // 超过上限淘汰最早记录
        ArtworkLoadFailures.clearAll()
        for (i in 0 until ArtworkLoadFailures.MAX_FAILED_ARTWORK_URLS + 5) {
            ArtworkLoadFailures.mark("https://assets.fanart.tv/$i.jpg")
        }
        assertEquals(ArtworkLoadFailures.MAX_FAILED_ARTWORK_URLS, ArtworkLoadFailures.size())
        assertFalse(ArtworkLoadFailures.contains("https://assets.fanart.tv/0.jpg"))
        assertTrue(ArtworkLoadFailures.contains("https://assets.fanart.tv/${ArtworkLoadFailures.MAX_FAILED_ARTWORK_URLS + 4}.jpg"))
        ArtworkLoadFailures.clearAll()
        assertEquals(0, ArtworkLoadFailures.size())
    }

    @Test
    fun `失败图片记录超过 TTL 自动过期`() {
        // 2.4.10 审查 P2-4：失败记忆不再永久驻留，TTL 过期后视为未失败可重新加载
        ArtworkLoadFailures.clearAll()
        var now = 10_000L
        val oldClock = ArtworkLoadFailures.clock
        ArtworkLoadFailures.clock = { now }
        try {
            val url = "https://assets.fanart.tv/ttl.jpg"
            ArtworkLoadFailures.mark(url)
            assertTrue(ArtworkLoadFailures.contains(url))
            now += ArtworkLoadFailures.TTL_MS
            assertTrue("TTL 边界内仍视为失败", ArtworkLoadFailures.contains(url))
            now += 1L
            assertFalse("超过 TTL 后自动过期", ArtworkLoadFailures.contains(url))
            assertEquals("过期读取会顺手清理记录", 0, ArtworkLoadFailures.size())
        } finally {
            ArtworkLoadFailures.clock = oldClock
            ArtworkLoadFailures.clearAll()
        }
    }

    @Test
    fun `合并候选与当前图对 http 与 https 写法去重`() {
        // 2.4.10 审查 P3-15：primary 为空时也按 artworkDedupeKey 去重
        val extra = listOf(
            ArtworkOption(url = "http://assets.fanart.tv/x.jpg"),
            ArtworkOption(url = "https://assets.fanart.tv/x.jpg"),
            ArtworkOption(url = "https://assets.fanart.tv/y.jpg"),
        )
        assertEquals(
            listOf("http://assets.fanart.tv/x.jpg", "https://assets.fanart.tv/y.jpg"),
            mergeArtworkOptions(emptyList(), extra).map { it.url },
        )
        // withCurrentArtwork 遇到同一张图的 https 候选时不再各占一张卡
        val options = listOf(
            ArtworkOption(url = "https://image.tmdb.org/t/p/w500/t1.jpg"),
            ArtworkOption(url = "https://assets.fanart.tv/x.jpg", language = "zh"),
        )
        val current = withCurrentArtwork("http://assets.fanart.tv/x.jpg", options)
        assertEquals(
            listOf("https://assets.fanart.tv/x.jpg", "https://image.tmdb.org/t/p/w500/t1.jpg"),
            current.map { it.url },
        )
        assertEquals("zh", current.first().language)
    }

    @Test
    fun `Fanart 单集剧照兜底按点赞最多挑季缩略图与整剧横版图`() {
        val json = Http.json.parseToJsonElement(
            """
            {
              "seasonthumb": [
                {"url": "https://assets.fanart.tv/tv/5/s1_low.jpg", "lang": "zh", "likes": "3", "season": "1"},
                {"url": "https://assets.fanart.tv/tv/5/s1_high.jpg", "lang": "en", "likes": "40", "season": "1"},
                {"url": "https://assets.fanart.tv/tv/5/s2_only.jpg", "lang": "zh", "likes": "7", "season": "2"},
                {"url": "ftp://bad/s1.jpg", "lang": "zh", "likes": "999", "season": "1"},
                {"url": "https://assets.fanart.tv/tv/5/all.jpg", "lang": "zh", "likes": "500", "season": "all"}
              ],
              "tvthumb": [
                {"url": "http://assets.fanart.tv/tv/5/thumb_zh.jpg", "lang": "zh", "likes": "2"},
                {"url": "assets.fanart.tv/tv/5/thumb_en.jpg", "lang": "en", "likes": "8"}
              ],
              "showbackground": [
                {"url": "https://assets.fanart.tv/tv/5/bg_top.jpg", "lang": "zh", "likes": "50"}
              ]
            }
            """.trimIndent(),
        ).jsonObject
        val fb = parseFanartEpisodeFallback(json, scrapeLanguage = "zh")
        // 每季取点赞最高的（语言只做同赞 tie-break），不因 zh 优先选低赞图
        assertEquals("https://assets.fanart.tv/tv/5/s1_high.jpg", fb.pick(1))
        assertEquals("https://assets.fanart.tv/tv/5/s2_only.jpg", fb.pick(2))
        // 整剧横版取 tvthumb/showbackground 里点赞最高（50 > 8 > 2），http 与缺协议都规范成 https
        assertEquals("https://assets.fanart.tv/tv/5/bg_top.jpg", fb.pick(9))
        assertEquals("https://assets.fanart.tv/tv/5/bg_top.jpg", fb.showWide)
        assertNull(fb.bySeason[0])
    }

    @Test
    fun `Fanart 单集剧照兜底同赞按语言偏好与地址稳定排序`() {
        val json = Http.json.parseToJsonElement(
            """
            {
              "seasonthumb": [
                {"url": "https://assets.fanart.tv/tv/6/s1_en.jpg", "lang": "en", "likes": "10", "season": "1"},
                {"url": "https://assets.fanart.tv/tv/6/s1_zh.jpg", "lang": "zh", "likes": "10", "season": "1"}
              ]
            }
            """.trimIndent(),
        ).jsonObject
        assertEquals(
            "https://assets.fanart.tv/tv/6/s1_zh.jpg",
            parseFanartEpisodeFallback(json, scrapeLanguage = "zh").pick(1),
        )
        assertEquals(
            "https://assets.fanart.tv/tv/6/s1_en.jpg",
            parseFanartEpisodeFallback(json, scrapeLanguage = "en").pick(1),
        )
        // 无季图且无整剧横版图 → 返回空兜底，不抛异常
        val empty = parseFanartEpisodeFallback(
            Http.json.parseToJsonElement("{}").jsonObject,
            scrapeLanguage = "zh",
        )
        assertTrue(empty.bySeason.isEmpty())
        assertNull(empty.showWide)
        assertNull(empty.pick(1))
    }

    // ---------------- 2.4.19 刮削数据保护 ----------------

    @Test
    fun `清空刮削保留手动锁定的图片与锁并清掉自动数据`() {
        val lockedStill = mediaFile("f1", episode = 1, still = "https://img/manual-still.jpg")
            .copy(stillLocked = true, episodeTitle = "自动标题")
        val plainStill = mediaFile("f2", episode = 2, still = "https://img/auto-still.jpg")
        val entry = LibraryEntry(
            id = "e",
            kind = MediaKind.SERIES,
            rawTitle = "剧",
            title = "刮削标题",
            overview = "刮削简介",
            rating = 8.5,
            tmdbId = 123,
            imdbId = "tt123",
            franchise = "某系列",
            posterUrl = "https://img/manual-poster.jpg",
            posterLocked = true,
            backdropUrl = "https://img/manual-backdrop.jpg",
            backdropLocked = true,
            franchisePosterUrl = "https://img/manual-franchise.jpg",
            franchisePosterLocked = true,
            files = listOf(lockedStill, plainStill),
            scrapedAt = 100L,
            scrapeSource = "TMDB",
            matchUnlocked = true,
        )
        val cleared = entry.clearedScrapeKeepingManualArtwork()
        // 手动锁定的图片与锁保留
        assertEquals("https://img/manual-poster.jpg", cleared.posterUrl)
        assertTrue(cleared.posterLocked)
        assertEquals("https://img/manual-backdrop.jpg", cleared.backdropUrl)
        assertTrue(cleared.backdropLocked)
        assertEquals("https://img/manual-franchise.jpg", cleared.franchisePosterUrl)
        assertTrue(cleared.franchisePosterLocked)
        // 系列名随锁定封面一起保留，否则下次刮削会把「系列从无到有」当换系列清掉封面锁
        assertEquals("某系列", cleared.franchise)
        val f1 = cleared.files.first { it.id == "f1" }
        assertEquals("https://img/manual-still.jpg", f1.stillUrl)
        assertTrue(f1.stillLocked)
        assertNull(f1.episodeTitle)
        // 未锁定的剧照与自动元数据清空
        val f2 = cleared.files.first { it.id == "f2" }
        assertNull(f2.stillUrl)
        assertFalse(f2.stillLocked)
        assertNull(cleared.title)
        assertNull(cleared.overview)
        assertNull(cleared.rating)
        assertNull(cleared.tmdbId)
        assertNull(cleared.imdbId)
        assertEquals(0L, cleared.scrapedAt)
        assertNull(cleared.scrapeSource)
        assertFalse(cleared.matchUnlocked)
    }

    @Test
    fun `清空刮削不碰手动锁定匹配的条目且脏锁按未锁定处理`() {
        val lockedMatch = LibraryEntry(
            id = "e1",
            kind = MediaKind.MOVIE,
            rawTitle = "片",
            title = "锁定标题",
            matchLocked = true,
            posterLocked = true,
            posterUrl = "https://img/p.jpg",
        )
        assertEquals(lockedMatch, lockedMatch.clearedScrapeKeepingManualArtwork())

        // 锁在但 URL 为空的脏数据：清锁，不留下无图锁定
        val dirty = LibraryEntry(
            id = "e2",
            kind = MediaKind.MOVIE,
            rawTitle = "片",
            posterLocked = true,
            backdropLocked = true,
            franchisePosterLocked = true,
            files = listOf(mediaFile("f1").copy(stillLocked = true, stillUrl = null)),
        )
        val cleaned = dirty.clearedScrapeKeepingManualArtwork()
        assertFalse(cleaned.posterLocked)
        assertFalse(cleaned.backdropLocked)
        assertFalse(cleaned.franchisePosterLocked)
        assertFalse(cleaned.files.single().stillLocked)
    }

    @Test
    fun `同一作品判定按来源与身份字段`() {
        val series = LibraryEntry(
            id = "e",
            kind = MediaKind.SERIES,
            rawTitle = "剧",
            tmdbId = 100,
            imdbId = "tt100",
        )
        val tvHit = ScrapeHit(id = 100, title = "剧", mediaType = "tv")
        assertTrue(sameScrapedWork(series, tvHit))
        // 电影/剧集 id 撞号不能当同一部作品
        assertFalse(sameScrapedWork(series, ScrapeHit(id = 100, title = "剧", mediaType = "movie")))
        // imdb 兜底
        assertTrue(sameScrapedWork(series, ScrapeHit(id = 999, imdbId = "tt100", title = "剧", mediaType = "tv")))
        // 无身份信息保守返回 false
        assertFalse(sameScrapedWork(LibraryEntry(id = "x", kind = MediaKind.SERIES, rawTitle = "x"), tvHit))
        // Bangumi 按 bangumiId
        val anime = LibraryEntry(id = "a", kind = MediaKind.SERIES, rawTitle = "番", bangumiId = 42)
        assertTrue(sameScrapedWork(anime, ScrapeHit(id = 42, title = "番", source = "Bangumi")))
        assertFalse(sameScrapedWork(anime, ScrapeHit(id = 43, title = "番", source = "Bangumi")))
    }

    @Test
    fun `刮削结果身份变化判定只比较双方都有的字段`() {
        val entry = LibraryEntry(
            id = "e",
            kind = MediaKind.SERIES,
            rawTitle = "剧",
            tmdbId = 100,
            imdbId = "tt100",
            bangumiId = 7,
        )
        assertFalse(scrapedWorkChanged(entry, ScrapeResult(tmdbId = 100, imdbId = "tt100", bangumiId = 7)))
        assertTrue(scrapedWorkChanged(entry, ScrapeResult(tmdbId = 200)))
        assertTrue(scrapedWorkChanged(entry, ScrapeResult(imdbId = "tt200")))
        assertTrue(scrapedWorkChanged(entry, ScrapeResult(bangumiId = 8)))
        // 降级源/搜索兜底没有身份字段：无法判定换作品，不误清手动图片锁
        assertFalse(scrapedWorkChanged(entry, ScrapeResult(title = "只有标题")))
        assertFalse(scrapedWorkChanged(LibraryEntry(id = "n", kind = MediaKind.SERIES, rawTitle = "n"), ScrapeResult(tmdbId = 100)))
    }

    @Test
    fun `自动刮削同一作品保留手动图片锁 换作品才清锁并写入新图`() {
        val scraper = Scraper(AppSettings())
        val lockedStill = mediaFile("f1", episode = 1, still = "https://img/manual-still.jpg")
            .copy(stillLocked = true)
        val entry = LibraryEntry(
            id = "e",
            kind = MediaKind.SERIES,
            rawTitle = "剧",
            tmdbId = 100,
            posterUrl = "https://img/manual-poster.jpg",
            posterLocked = true,
            backdropUrl = "https://img/manual-backdrop.jpg",
            backdropLocked = true,
            files = listOf(lockedStill),
        )
        val fresh = ScrapeResult(
            title = "新标题",
            tmdbId = 100,
            posterUrl = "https://img/new-poster.jpg",
            backdropUrl = "https://img/new-backdrop.jpg",
            episodes = mapOf("1-1" to EpisodeScrape(stillUrl = "https://img/new-still.jpg")),
            fromDetail = true,
        )
        val same = scraper.applyResult(entry, fresh)
        assertEquals("https://img/manual-poster.jpg", same.posterUrl)
        assertTrue(same.posterLocked)
        assertEquals("https://img/manual-backdrop.jpg", same.backdropUrl)
        assertTrue(same.backdropLocked)
        assertEquals("https://img/manual-still.jpg", same.files.single().stillUrl)
        assertTrue(same.files.single().stillLocked)

        val other = scraper.applyResult(entry, fresh.copy(tmdbId = 200, title = "另一部"))
        assertEquals("https://img/new-poster.jpg", other.posterUrl)
        assertFalse("换作品后旧海报锁应清掉", other.posterLocked)
        assertEquals("https://img/new-backdrop.jpg", other.backdropUrl)
        assertFalse(other.backdropLocked)
        assertEquals("https://img/new-still.jpg", other.files.single().stillUrl)
        assertFalse(other.files.single().stillLocked)
    }
}
