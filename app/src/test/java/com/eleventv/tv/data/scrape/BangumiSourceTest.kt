package com.eleventv.tv.data.scrape

import com.eleventv.tv.data.model.CastMember
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Bangumi 动漫刮削源（2.4.16）纯解析 / 匹配 / 合并回归。 */
class BangumiSourceTest {

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private fun file(season: Int, ep: Int, name: String = "S${season}E$ep.mkv") = MediaFile(
        id = "srv|share|$name",
        serverId = "srv",
        share = "share",
        path = name,
        fileName = name,
        seasonNumber = season,
        episodeNumber = ep,
    )

    private fun entry(
        title: String = "进击的巨人",
        kind: MediaKind = MediaKind.SERIES,
        files: List<MediaFile> = listOf(file(1, 1)),
        year: Int? = 2013,
    ) = LibraryEntry(id = "e1", kind = kind, rawTitle = title, year = year, files = files)

    private fun hit(
        id: Int,
        title: String,
        source: String = "TMDB",
        mediaType: String = "tv",
    ) = ScrapeHit(id = id, title = title, mediaType = mediaType, source = source)

    // ---------------- 搜索解析 ----------------

    @Test
    fun `parseSearchHits 优先中文名并保留原名与年份评分`() {
        val data = json(
            """
            {"data":[
              {"id":12,"name":"進撃の巨人","name_cn":"进击的巨人","date":"2013-04-07",
               "images":{"large":"http://lain.bgm.tv/pic/cover/l/a.jpg","common":"https://c.jpg"},
               "rating":{"score":8.7,"total":12345}},
              {"id":13,"name":"Only EN","name_cn":"","air_date":"2020-01-01",
               "images":{"medium":"https://m.jpg"},"rating":{"score":0,"total":3}},
              {"id":14,"name":""}
            ],"total":3}
            """.trimIndent(),
        )
        val hits = BangumiSource.parseSearchHits(data, MediaKind.SERIES)
        assertEquals(2, hits.size)
        val first = hits[0]
        assertEquals(12, first.id)
        assertEquals("进击的巨人", first.title)
        assertEquals("進撃の巨人", first.originalTitle)
        assertEquals(2013, first.year)
        assertEquals("https://lain.bgm.tv/pic/cover/l/a.jpg", first.posterUrl)
        assertEquals(8.7, first.voteAverage!!, 0.0001)
        assertEquals(12345.0, first.popularity, 0.0001)
        assertEquals("Bangumi", first.source)
        assertEquals("tv", first.mediaType)

        val second = hits[1]
        assertEquals("Only EN", second.title)
        assertNull(second.originalTitle)
        assertEquals(2020, second.year)
        assertNull(second.voteAverage)
        assertEquals("https://m.jpg", second.posterUrl)
        assertEquals(3.0, second.popularity, 0.0001)
    }

    @Test
    fun `parseSearchHits 电影条目 mediaType 为 movie 且无数据返回空`() {
        val data = json("""{"data":[{"id":1,"name":"千と千尋の神隠し","name_cn":"千与千寻"}]}""")
        val hits = BangumiSource.parseSearchHits(data, MediaKind.MOVIE)
        assertEquals("movie", hits.single().mediaType)
        assertTrue(BangumiSource.parseSearchHits(null, MediaKind.MOVIE).isEmpty())
        assertTrue(BangumiSource.parseSearchHits(json("""{"data":[]}"""), MediaKind.SERIES).isEmpty())
    }

    // ---------------- 详情解析 ----------------

    private val subjectJson = """
        {"id":12,"name":"進撃の巨人","name_cn":"进击的巨人","summary":" 人类对抗巨人 ",
         "date":"2013-04-07","eps":25,"rating":{"score":8.7,"total":100},
         "images":{"large":"https://img/l.jpg"},
         "tags":[{"name":"热血","count":100},{"name":"奇幻","count":50},
                 {"name":"热血","count":10},{"name":"漫画改","count":30},
                 {"name":"战争","count":20}]}
    """.trimIndent()

    private val episodesJson = """
        [
          {"id":1,"type":0,"name":"二千年後の君へ","name_cn":"致两千年后的你","sort":1,"ep":1,"summary":"第一集简介"},
          {"id":2,"type":0,"name":"その日","name_cn":"","sort":2,"ep":2,"summary":" "}
        ]
    """.trimIndent()

    @Test
    fun `parseSubject 中文刮削写全中文标题简介标签与分集`() {
        val r = BangumiSource.parseSubject(
            json(subjectJson).jsonObject,
            json(episodesJson),
            entry(),
            zh = true,
        )!!
        assertEquals("进击的巨人", r.title)
        assertEquals("進撃の巨人", r.originalTitle)
        assertEquals("人类对抗巨人", r.overview)
        assertEquals(2013, r.year)
        assertEquals(8.7, r.rating!!, 0.0001)
        assertEquals("https://img/l.jpg", r.posterUrl)
        assertEquals(listOf("热血", "奇幻", "漫画改", "战争"), r.genres)
        assertEquals(listOf("热血", "奇幻", "漫画改", "战争"), r.tags)
        assertEquals(25, r.totalEpisodes)
        assertEquals(mapOf(1 to "人类对抗巨人"), r.seasonOverviews)
        assertEquals(mapOf(1 to 2), r.seasonEpisodeCounts)
        assertEquals(setOf(1), r.fetchedSeasons)
        assertEquals("1-1", r.episodes.keys.first())
        assertEquals("致两千年后的你", r.episodes.getValue("1-1").title)
        assertEquals("第一集简介", r.episodes.getValue("1-1").overview)
        assertEquals("その日", r.episodes.getValue("1-2").title)
        assertNull(r.episodes.getValue("1-2").overview)
        assertEquals(12, r.bangumiId)
        assertTrue(r.fromDetail)
        assertEquals("Bangumi", r.source)
    }

    @Test
    fun `parseSubject 非中文刮削不写中文简介与标签`() {
        val r = BangumiSource.parseSubject(
            json(subjectJson).jsonObject,
            json(episodesJson),
            entry(),
            zh = false,
        )!!
        assertEquals("進撃の巨人", r.title)
        assertEquals("进击的巨人", r.originalTitle)
        assertNull(r.overview)
        assertTrue(r.tags.isEmpty())
        assertTrue(r.genres.isEmpty())
        assertTrue(r.seasonOverviews.isEmpty())
        assertEquals("二千年後の君へ", r.episodes.getValue("1-1").title)
        assertNull(r.episodes.getValue("1-1").overview)
        assertEquals("その日", r.episodes.getValue("1-2").title)
    }

    @Test
    fun `parseSubject 电影不生成分集映射`() {
        val r = BangumiSource.parseSubject(
            json(subjectJson).jsonObject,
            json(episodesJson),
            entry(kind = MediaKind.MOVIE),
            zh = true,
        )!!
        assertTrue(r.episodes.isEmpty())
        assertTrue(r.seasonEpisodeCounts.isEmpty())
    }

    @Test
    fun `parseSubject 缺 id 或标题返回 null`() {
        assertNull(
            BangumiSource.parseSubject(
                json("""{"name":"x"}""").jsonObject,
                null,
                entry(),
                zh = true,
            ),
        )
        assertNull(
            BangumiSource.parseSubject(
                json("""{"id":1,"name":"","name_cn":""}""").jsonObject,
                null,
                entry(),
                zh = true,
            ),
        )
    }

    @Test
    fun `parseEpisodes 支持 sort 小数与 ep 兜底并跳过无效集`() {
        val eps = json(
            """
            [
              {"sort":1.5,"ep":1,"name":"A","name_cn":"甲"},
              {"ep":3,"name":"B"},
              {"name":"C"},
              {"sort":4,"name":"","name_cn":""}
            ]
            """.trimIndent(),
        )
        val map = BangumiSource.parseEpisodes(eps, season = 2, zh = true)
        assertEquals(setOf("2-1", "2-3", "2-4"), map.keys)
        assertEquals("甲", map.getValue("2-1").title)
        assertEquals("B", map.getValue("2-3").title)
        assertNull(map.getValue("2-4").title)
        assertTrue(BangumiSource.parseEpisodes(null, 1, true).isEmpty())
    }

    // ---------------- 选季 / 标签 / 图片 / 年份 ----------------

    @Test
    fun `chooseSeason 单季直接用第一季`() {
        assertEquals(1, BangumiSource.chooseSeason(entry(), 25))
        assertEquals(1, BangumiSource.chooseSeason(entry(files = emptyList()), 12))
    }

    @Test
    fun `chooseSeason 多季按集数或最大集号匹配`() {
        val files = (1..12).map { file(1, it) } + (1..25).map { file(2, it) }
        val multi = entry(files = files)
        assertEquals(2, BangumiSource.chooseSeason(multi, 25))
        assertEquals(1, BangumiSource.chooseSeason(multi, 12))
        // 集数不一致但最大集号一致
        val sparse = entry(files = listOf(file(1, 1), file(2, 1), file(2, 2), file(2, 10)))
        assertEquals(2, BangumiSource.chooseSeason(sparse, 10))
        // 都对不上时回落到第一季
        assertEquals(1, BangumiSource.chooseSeason(multi, 99))
        assertEquals(1, BangumiSource.chooseSeason(multi, null))
    }

    @Test
    fun `parseTags 去重并截断`() {
        val subject = json(subjectJson).jsonObject
        assertEquals(listOf("热血", "奇幻"), BangumiSource.parseTags(subject, limit = 2))
        assertTrue(BangumiSource.parseTags(subject, limit = 0).isEmpty())
        assertTrue(BangumiSource.parseTags(json("""{"id":1}""").jsonObject, 3).isEmpty())
    }

    @Test
    fun `pickImage 按优先级取图并把 http 升为 https`() {
        val images = json("""{"large":"http://x/l.jpg","common":"https://x/c.jpg"}""").jsonObject
        assertEquals("https://x/l.jpg", BangumiSource.pickImage(images))
        val noLarge = json("""{"large":"","small":"https://x/s.jpg"}""").jsonObject
        assertEquals("https://x/s.jpg", BangumiSource.pickImage(noLarge))
        val grid = json("""{"grid":"http://x/g.jpg"}""").jsonObject
        assertEquals("https://x/g.jpg", BangumiSource.pickImage(grid))
        assertNull(BangumiSource.pickImage(json("""{"large":""}""").jsonObject))
        assertNull(BangumiSource.pickImage(null))
    }

    @Test
    fun `yearOf 解析常见日期格式`() {
        assertEquals(2013, BangumiSource.yearOf("2013-04-07"))
        assertEquals(2013, BangumiSource.yearOf("2013年4月7日"))
        assertNull(BangumiSource.yearOf("未知"))
        assertNull(BangumiSource.yearOf(""))
        assertNull(BangumiSource.yearOf(null))
    }

    // ---------------- 动漫识别与合并 ----------------

    @Test
    fun `looksLikeAnime 识别假名关键词与字幕组命名`() {
        assertTrue(looksLikeAnime(entry(title = "進撃の巨人")))
        assertTrue(looksLikeAnime(entry(title = "进击的巨人 动画")))
        assertTrue(looksLikeAnime(entry(title = "某番", files = listOf(file(1, 1, "[BeanSub][Shingeki no Kyojin][01].mkv")))))
        assertTrue(looksLikeAnime(entry(title = "My Anime Show")))
        assertFalse(looksLikeAnime(entry(title = "The Godfather", files = listOf(file(1, 1, "The.Godfather.1972.mkv")))))
    }

    @Test
    fun `mergeAnimeResults 中文刮削时 Bangumi 文案优先并保留 TMDB 补充字段`() {
        val tmdb = ScrapeResult(
            title = "Attack on Titan",
            overview = "TMDB overview",
            tmdbId = 1429,
            imdbId = "tt2560140",
            backdropUrl = "https://backdrop.jpg",
            genres = listOf("Action"),
            tags = listOf("t1"),
            cast = listOf(CastMember("A")),
            runtimeMin = 24,
            seasonOverviews = mapOf(1 to "tmdb s1"),
            seasonPosters = mapOf(1 to "https://poster.jpg"),
            seasonEpisodeCounts = mapOf(1 to 25),
            episodes = mapOf(
                "1-1" to EpisodeScrape(title = "TMDB Ep1", overview = "tmdb ep", stillUrl = "https://still.jpg", rating = 8.0),
                "1-2" to EpisodeScrape(title = "TMDB Ep2"),
            ),
            fetchedSeasons = setOf(1),
            source = "TMDB",
        )
        val bgm = ScrapeResult(
            title = "进击的巨人",
            overview = "BGM 简介",
            rating = 8.7,
            posterUrl = "https://bgm.jpg",
            genres = listOf("热血"),
            tags = listOf("热血", "奇幻"),
            bangumiId = 12,
            totalEpisodes = 25,
            seasonOverviews = mapOf(1 to "bgm s1"),
            seasonEpisodeCounts = mapOf(1 to 25),
            episodes = mapOf("1-1" to EpisodeScrape(title = "致两千年后的你", overview = "bgm ep")),
            fetchedSeasons = setOf(1),
            fromDetail = true,
            source = "Bangumi",
        )
        val merged = mergeAnimeResults(tmdb, bgm, zh = true)
        assertEquals("进击的巨人", merged.title)
        assertEquals("BGM 简介", merged.overview)
        assertEquals(12, merged.bangumiId)
        assertEquals(1429, merged.tmdbId)
        assertEquals("tt2560140", merged.imdbId)
        assertEquals("https://backdrop.jpg", merged.backdropUrl)
        assertEquals(listOf("热血"), merged.genres)
        assertEquals(listOf("热血", "奇幻"), merged.tags)
        assertEquals(listOf(CastMember("A")), merged.cast)
        assertEquals(24, merged.runtimeMin)
        assertEquals("bgm s1", merged.seasonOverviews.getValue(1))
        assertEquals("https://poster.jpg", merged.seasonPosters.getValue(1))
        assertEquals(25, merged.seasonEpisodeCounts.getValue(1))
        assertEquals(setOf(1), merged.fetchedSeasons)
        assertEquals("Bangumi", merged.source)
        val ep1 = merged.episodes.getValue("1-1")
        assertEquals("致两千年后的你", ep1.title)
        assertEquals("bgm ep", ep1.overview)
        assertEquals("https://still.jpg", ep1.stillUrl)
        assertEquals(8.0, ep1.rating!!, 0.0001)
        assertEquals("TMDB Ep2", merged.episodes.getValue("1-2").title)
    }

    @Test
    fun `mergeAnimeResults 非中文刮削保持 TMDB 结果不变`() {
        val tmdb = ScrapeResult(title = "Attack on Titan", tmdbId = 1429, source = "TMDB")
        val bgm = ScrapeResult(title = "进击的巨人", bangumiId = 12, source = "Bangumi")
        assertEquals(tmdb, mergeAnimeResults(tmdb, bgm, zh = false))
    }

    // ---------------- 候选排序 / 去重带 source ----------------

    @Test
    fun `hitKey 按来源与媒体类型区分同号候选`() {
        val tmdb = hit(10, "A", source = "TMDB")
        val bgmTv = hit(10, "B", source = "Bangumi", mediaType = "tv")
        val bgmMovie = hit(10, "C", source = "Bangumi", mediaType = "movie")
        assertEquals("TMDB:tv:10", hitKey(tmdb))
        assertEquals("Bangumi:tv:10", hitKey(bgmTv))
        assertEquals(3, setOf(hitKey(tmdb), hitKey(bgmTv), hitKey(bgmMovie)).size)
    }

    @Test
    fun `orderCandidates 按来源分别比对当前匹配`() {
        val tmdb10 = hit(10, "A", source = "TMDB")
        val bgm10 = hit(10, "B", source = "Bangumi")
        val bgm12 = hit(12, "C", source = "Bangumi")
        val hits = listOf(tmdb10, bgm10, bgm12)
        // 合并条目同时有 tmdbId 与 bangumiId：两条当前匹配一起挪到最后
        assertEquals(
            listOf("Bangumi:tv:10", "TMDB:tv:10", "Bangumi:tv:12"),
            orderCandidates(hits, currentTmdbId = 10, limit = 10, currentBangumiId = 12)
                .map { hitKey(it) },
        )
        // 只有 Bangumi 当前匹配（没有 tmdbId）时不会误把 TMDB 10 当当前匹配
        assertEquals(
            listOf("TMDB:tv:10", "Bangumi:tv:10", "Bangumi:tv:12"),
            orderCandidates(hits, currentTmdbId = null, limit = 10, currentBangumiId = 12)
                .map { hitKey(it) },
        )
        // 当前是 TMDB 10：把 TMDB 10 挪到最后
        assertEquals(
            listOf("Bangumi:tv:10", "Bangumi:tv:12", "TMDB:tv:10"),
            orderCandidates(hits, currentTmdbId = 10, limit = 10, currentBangumiId = null)
                .map { hitKey(it) },
        )
        // 只有 Bangumi 候选且 currentBangumiId 为空：不误标当前匹配
        assertEquals(
            listOf("Bangumi:tv:10", "Bangumi:tv:12"),
            orderCandidates(listOf(bgm10, bgm12), currentTmdbId = 10, limit = 10)
                .map { hitKey(it) },
        )
    }
}
