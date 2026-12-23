package com.eleventv.tv.data.scrape

import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.scrapeInChinese
import com.eleventv.tv.data.model.TextId
import com.eleventv.tv.data.model.text
import com.eleventv.tv.data.scrape.Http.arr
import com.eleventv.tv.data.scrape.Http.dbl
import com.eleventv.tv.data.scrape.Http.int
import com.eleventv.tv.data.scrape.Http.obj
import com.eleventv.tv.data.scrape.Http.str
import com.eleventv.tv.data.util.runCatchingCancellable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Bangumi（bgm.tv）动漫刮削源（2.4.16）。
 *
 * 为什么单独接一个源：TMDB 对日本/国产动画的收录经常缺中文标题、中文简介与分集中文标题，
 * 冷门番、国漫甚至完全搜不到；Bangumi 的条目结构天然按「一部动画 = 一个 subject」组织，
 * 有中文名、中文简介、评分、封面与逐集标题，对动漫条目的匹配质量明显更好。
 *
 * 只查 `type = [2]`（动画）的条目；接口不需要 API Key，但要求带自定义 User-Agent。
 * 刮削是尽力而为：任何请求失败都返回 null，由上层决定是否降级到豆瓣或保留旧值。
 */
object BangumiSource {

    /** Bangumi API 要求带可识别的 User-Agent（默认 OkHttp UA 会被拒绝） */
    const val USER_AGENT = "ElevenTV/2.4.16 (https://github.com/elevenstone-ui/ElevenTV)"

    private const val API = "https://api.bgm.tv"

    /** 动画 subject 类型（Bangumi 类型枚举：1 书籍 / 2 动画 / 3 音乐 / 4 游戏 / 6 三次元） */
    private const val TYPE_ANIME = 2

    private val headers = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "application/json",
        "Content-Type" to "application/json",
    )

    /** 一次 Bangumi 搜索：把「请求失败」和「0 命中」分开，与 TMDB 搜索的语义一致 */
    suspend fun searchOutcome(keyword: String, kind: MediaKind, limit: Int = 10): SearchOutcome {
        val body = """{"keyword":${JsonPrimitive(keyword)},"filter":{"type":[$TYPE_ANIME]}}"""
        val (code, text) = Http.postWithStatus(
            "$API/v0/search/subjects?limit=$limit&offset=0",
            body,
            headers,
        )
        if (code !in 200..299) {
            return SearchOutcome(emptyList(), true, text(TextId.BANGUMI_REQUEST_ERROR))
        }
        val json = text?.let { runCatching { Http.json.parseToJsonElement(it) }.getOrNull() }
        return SearchOutcome(parseSearchHits(json, kind), false, null)
    }

    /**
     * 按搜索词阶梯找最匹配的一部并拉详情。
     *
     * 第一级命中就返回（阶梯顺序与 TMDB 相同：清洗版 → 主片名 → 原名 → 中文段 → 目录名），
     * 每个词取 rankHits 的前两条候选拉详情；详情失败时退回搜索结果自带字段，宁可少字段
     * 也不要整条空白。网络失败直接放弃，不把每个词都拖一个超时。
     */
    suspend fun searchAndFetch(
        queries: List<String>,
        entry: LibraryEntry,
        settings: AppSettings,
    ): ScrapeResult? {
        for (query in queries) {
            val outcome = runCatchingCancellable { searchOutcome(query, entry.kind) }.getOrNull()
                ?: continue
            if (outcome.requestFailed) return null
            if (outcome.hits.isEmpty()) continue
            val ranked = rankHits(outcome.hits, query, entry.year, entry.kind)
            for (hit in ranked.take(2)) {
                val detail = runCatchingCancellable { detail(hit.id, entry, settings) }.getOrNull()
                if (detail != null) return detail
            }
            val hit = ranked.first()
            return ScrapeResult(
                title = hit.title,
                originalTitle = hit.originalTitle,
                year = hit.year,
                rating = hit.voteAverage,
                posterUrl = hit.posterUrl,
                bangumiId = hit.id,
                source = "Bangumi",
            )
        }
        return null
    }

    /** 拉取 subject 详情与分集列表；请求失败返回 null */
    suspend fun detail(
        subjectId: Int,
        entry: LibraryEntry,
        settings: AppSettings,
    ): ScrapeResult? {
        val subject = Http.getJson("$API/v0/subjects/$subjectId", headers)?.obj() ?: return null
        val episodes = runCatchingCancellable { fetchEpisodes(subjectId) }.getOrNull()
        return parseSubject(subject, episodes, entry, settings.scrapeInChinese)
    }

    /** 拉全部正片分集（type=0），按 100 条分页，最多 5 页（500 集）避免超长番拖死刮削 */
    private suspend fun fetchEpisodes(subjectId: Int): JsonElement? {
        val all = mutableListOf<JsonElement>()
        var offset = 0
        var total: Int? = null
        repeat(5) {
            val page = Http.getJson(
                "$API/v0/episodes?subject_id=$subjectId&type=0&limit=100&offset=$offset",
                headers,
            )?.obj() ?: return if (all.isEmpty()) null else JsonArray(all)
            val data = page.arr("data") ?: return if (all.isEmpty()) null else JsonArray(all)
            if (data.isEmpty()) return JsonArray(all)
            all.addAll(data)
            total = page.int("total") ?: total
            offset += data.size
            if (data.size < 100) return JsonArray(all)
            if (total != null && offset >= total) return JsonArray(all)
        }
        return JsonArray(all)
    }

    /** 网络诊断用探活：实际发一次搜索 POST，确认接口可用且返回可解析（2xx + data 数组） */
    suspend fun probe(): Pair<Boolean, Int> {
        val (code, text) = Http.postWithStatus(
            "$API/v0/search/subjects?limit=1&offset=0",
            """{"keyword":"进击的巨人","filter":{"type":[$TYPE_ANIME]}}""",
            headers,
        )
        val parsed = text?.let { runCatching { Http.json.parseToJsonElement(it) }.getOrNull() }
        val ok = code in 200..299 && parsed?.obj()?.arr("data") != null
        return ok to code
    }

    // ---------------- 纯解析函数（JVM 单测直接构造 JSON 验证） ----------------

    internal fun parseSearchHits(json: JsonElement?, kind: MediaKind): List<ScrapeHit> {
        val data = json?.obj()?.arr("data") ?: return emptyList()
        val mediaType = if (kind == MediaKind.MOVIE) "movie" else "tv"
        return data.mapNotNull { el ->
            val o = el.obj() ?: return@mapNotNull null
            val id = o.int("id") ?: return@mapNotNull null
            val name = o.str("name")?.trim().orEmpty()
            val nameCn = o.str("name_cn")?.trim().orEmpty()
            val title = nameCn.ifBlank { name }
            if (title.isBlank()) return@mapNotNull null
            val date = o.str("date") ?: o.str("air_date")
            val ratingObj = o.obj("rating")
            val score = ratingObj?.dbl("score")?.takeIf { it > 0 }
            val total = ratingObj?.int("total")?.toDouble() ?: 0.0
            ScrapeHit(
                id = id,
                title = title,
                originalTitle = name.takeIf { it.isNotBlank() && it != title },
                year = yearOf(date),
                posterUrl = pickImage(o.obj("images")),
                voteAverage = score,
                mediaType = mediaType,
                popularity = total,
                source = "Bangumi",
            )
        }
    }

    internal fun parseSubject(
        subject: JsonObject,
        episodes: JsonElement?,
        entry: LibraryEntry,
        zh: Boolean,
    ): ScrapeResult? {
        val id = subject.int("id") ?: return null
        val name = subject.str("name")?.trim().orEmpty()
        val nameCn = subject.str("name_cn")?.trim().orEmpty()
        val title = if (zh) nameCn.ifBlank { name } else name.ifBlank { nameCn }
        if (title.isBlank()) return null
        val summary = subject.str("summary")?.trim()?.takeIf { it.isNotBlank() }
        val date = subject.str("date") ?: subject.str("air_date")
        val rating = subject.obj("rating")?.dbl("score")?.takeIf { it > 0 }
        val epsCount = subject.int("eps")?.takeIf { it > 0 }
            ?: subject.int("total_episodes")?.takeIf { it > 0 }
            ?: episodes?.arr()?.size?.takeIf { it > 0 }
        val season = chooseSeason(entry, epsCount)
        val episodeMap = if (entry.kind == MediaKind.MOVIE) {
            emptyMap()
        } else {
            parseEpisodes(episodes, season, zh)
        }
        val tags = if (zh) parseTags(subject, limit = 8) else emptyList()
        return ScrapeResult(
            title = title,
            originalTitle = if (zh) {
                name.takeIf { it.isNotBlank() && it != title }
            } else {
                nameCn.takeIf { it.isNotBlank() && it != title }
            },
            year = yearOf(date),
            // 英文刮削不写 Bangumi 的中文简介（与 TMDB 英文结果保持语言一致）
            overview = if (zh) summary else null,
            rating = rating,
            posterUrl = pickImage(subject.obj("images")),
            genres = tags.take(4),
            tags = tags,
            totalEpisodes = epsCount,
            seasonOverviews = if (zh && summary != null) mapOf(season to summary) else emptyMap(),
            seasonEpisodeCounts = if (episodeMap.isNotEmpty()) mapOf(season to episodeMap.size) else emptyMap(),
            episodes = episodeMap,
            fetchedSeasons = if (episodes != null) setOf(season) else emptySet(),
            bangumiId = id,
            fromDetail = true,
            source = "Bangumi",
        )
    }

    internal fun parseEpisodes(
        episodes: JsonElement?,
        season: Int,
        zh: Boolean,
    ): Map<String, EpisodeScrape> {
        val data = episodes?.arr() ?: return emptyMap()
        val out = LinkedHashMap<String, EpisodeScrape>()
        for (el in data) {
            val o = el.obj() ?: continue
            val sort = o.dbl("sort")?.toInt()?.takeIf { it > 0 } ?: o.int("ep")?.takeIf { it > 0 }
                ?: continue
            val name = o.str("name")?.trim().orEmpty()
            val nameCn = o.str("name_cn")?.trim().orEmpty()
            val title = if (zh) nameCn.ifBlank { name } else name.ifBlank { nameCn }
            val overview = if (zh) {
                o.str("summary")?.trim()?.takeIf { it.isNotBlank() }
            } else {
                null
            }
            out["$season-$sort"] = EpisodeScrape(
                title = title.takeIf { it.isNotBlank() },
                overview = overview,
            )
        }
        return out
    }

    /**
     * 多季条目选哪一季来对应这个 Bangumi subject。
     *
     * Bangumi 每个 subject 只对应一季（第 2 季是另一个 subject）；单季条目直接用该季。
     * 多季条目里优先找「库里集数 / 最大集号」与 subject 总集数一致的那季，否则用第一季。
     */
    internal fun chooseSeason(entry: LibraryEntry, epsCount: Int?): Int {
        val seasons = entry.seasons.ifEmpty { listOf(1) }
        if (seasons.size <= 1) return seasons.first()
        if (epsCount != null && epsCount > 0) {
            val bySeason = entry.files.groupBy { it.seasonNumber }
            seasons.firstOrNull { s -> bySeason[s]?.size == epsCount }?.let { return it }
            seasons.firstOrNull { s ->
                (bySeason[s]?.maxOfOrNull { it.episodeNumber } ?: 0) == epsCount
            }?.let { return it }
        }
        return seasons.first()
    }

    internal fun parseTags(subject: JsonObject, limit: Int): List<String> {
        if (limit <= 0) return emptyList()
        val tags = subject.arr("tags") ?: return emptyList()
        return tags.mapNotNull { el -> el.obj()?.str("name")?.trim()?.takeIf { it.isNotBlank() } }
            .distinct()
            .take(limit)
    }

    internal fun pickImage(images: JsonObject?): String? {
        if (images == null) return null
        for (key in listOf("large", "common", "medium", "small", "grid")) {
            val raw = images.str(key)?.trim().orEmpty()
            if (raw.startsWith("https://")) return raw
            if (raw.startsWith("http://")) return "https://" + raw.removePrefix("http://")
        }
        return null
    }

    /** 从 `2013-04-07` / `2013年4月7日` 这类日期里取年份 */
    internal fun yearOf(date: String?): Int? {
        if (date.isNullOrBlank()) return null
        return Regex("""(?:19|20)\d{2}""").find(date)?.value?.toIntOrNull()
    }
}
