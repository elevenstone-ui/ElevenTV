package com.eleventv.tv.data.scrape

import android.util.Base64
import android.util.Log
import com.eleventv.tv.BuildConfig
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.ArtworkImages
import com.eleventv.tv.data.model.ArtworkKind
import com.eleventv.tv.data.model.ArtworkOption
import com.eleventv.tv.data.model.scrapeInChinese
import com.eleventv.tv.data.model.AppText
import com.eleventv.tv.data.model.TextId
import com.eleventv.tv.data.model.text
import com.eleventv.tv.data.model.CastMember
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.scrape.Http.arr
import com.eleventv.tv.data.scrape.Http.dbl
import com.eleventv.tv.data.scrape.Http.int
import com.eleventv.tv.data.scrape.Http.obj
import com.eleventv.tv.data.scrape.Http.str
import kotlinx.serialization.json.JsonObject

/** 一条刮削到的元数据。 */
data class ScrapeResult(
    val title: String? = null,
    val originalTitle: String? = null,
    val year: Int? = null,
    val overview: String? = null,
    val rating: Double? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val genres: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    /** 参演艺人（按演职员表顺序，最多 [TmdbSource.MAX_CAST] 人） */
    val cast: List<CastMember> = emptyList(),
    val runtimeMin: Int? = null,
    val tmdbId: Int? = null,
    val imdbId: String? = null,
    val doubanId: String? = null,
    /** Bangumi 条目 id（2.4.16）；null = 本次结果不来自 Bangumi */
    val bangumiId: Int? = null,
    /** 季号 → 季简介 */
    val seasonOverviews: Map<Int, String> = emptyMap(),
    val seasonPosters: Map<Int, String> = emptyMap(),
    /** "季-集" → 单集信息 */
    val episodes: Map<String, EpisodeScrape> = emptyMap(),
    /** 全剧总集数（TMDB 的 number_of_episodes，剧集才有）；null = 该源没给出，UI 只显示库里集数 */
    val totalEpisodes: Int? = null,
    /** 每季总集数（seasonNumber → 该季 episodes 数组长度）；多季剧按季显示集数用 */
    val seasonEpisodeCounts: Map<Int, Int> = emptyMap(),
    /** 所属系列名（电影）：TMDB belongs_to_collection.name，「系列」分类按它分组 */
    val franchise: String? = null,
    /**
     * 本次结果来自 TMDB 详情接口（不是搜索结果兜底，也不是豆瓣降级）。
     *
     * 写回时只有详情结果才有资格按「严格语言」覆盖旧文案：兜底结果没带本地化字段，
     * 拿它去清空等于一次详情抖动就把已有简介全抹掉。
     */
    val fromDetail: Boolean = false,
    /**
     * 本次详情成功拉取到季详情的季号集合。
     *
     * 严格语言写回时用它区分两种「没有季简介」：季在集合里 = TMDB 在该语言下确实没给
     * （清空旧值）；不在集合里 = 季请求失败/被季数上限截断（保留旧值，别因网络抖动丢数据）。
     */
    val fetchedSeasons: Set<Int> = emptySet(),
    /** Fanart 单集剧照兜底（2.4.9）：TMDB 没给 still_path 的集用它按季 / 整剧补剧照 */
    val episodeStillFallback: FanartEpisodeFallback? = null,
    val source: String = "",
)

data class EpisodeScrape(
    val title: String? = null,
    val overview: String? = null,
    val stillUrl: String? = null,
    val rating: Double? = null,
)

/**
 * 一次 TMDB 搜索的结果：必须把「一条都没搜到」和「请求本身失败」分开。
 *
 * 以前两者都返回 emptyList，上层只能读全局 lastErrorText 区分，而那是 3 个并发
 * 协程共享的字段，任意一次 2xx 都会把它清空 —— 401/429/连不上被误报成「检查网络」，
 * 整库刮削失败时用户看不出到底该换 Key、等限流还是查网络。
 */
data class SearchOutcome(
    val hits: List<ScrapeHit>,
    val requestFailed: Boolean,
    val error: AppText?,
)

/** 搜索命中的候选 */
data class ScrapeHit(
    val id: Int,
    val imdbId: String? = null,
    val title: String,
    val originalTitle: String? = null,
    val year: Int? = null,
    val posterUrl: String? = null,
    val voteAverage: Double? = null,
    val mediaType: String = "movie",
    val popularity: Double = 0.0,
    /** 候选来源："TMDB"（默认）或 "Bangumi"；不同源 id 各自编号，去重/当前匹配都要带它 */
    val source: String = "TMDB",
)

internal const val IMAGE_BASE = "https://image.tmdb.org/t/p"

/**
 * TMDB（主源）。
 *
 * 提供：标题 / 原名 / 年份 / 简介 / 评分 / 海报 / 背景图 / 类型 / 片长 /
 * 季简介 / 季海报 / 单集标题 / 单集简介 / 单集剧照 / 单集评分。
 *
 * ## 认证
 *
 * 支持两种凭证：v3 `api_key`（查询参数）与 v4 Read Access Token（`Authorization: Bearer`）。
 * Token 必须**结构判定**（三段式 + 首段能解出 JSON 且含 `alg`），不能只看前缀——
 * 用户填进来的可能根本不是 JWT，那种情况必须回落 v3，否则一律 401。
 *
 * ## 域名（2026-10-28 实测结论）
 *
 * `api.themoviedb.org` 在大陆网络被 DNS 投毒，且**国内公共 DoH 的应答同样被污染**
 * （阿里 DoH 实测返回 Facebook 段伪造 IP）。官方备用域名 `api.tmdb.org` 走同一套
 * 服务与凭证，各 DoH 应答干净、直连可用（带真实 Key 实测 /search/movie 200），
 * 所以 API 一律先走 api.tmdb.org；网络层失败时再试 themoviedb.org 兜底。
 */
object TmdbSource {

    private val BASES = listOf(
        "https://api.tmdb.org/3",
        "https://api.themoviedb.org/3",
    )

    /**
     * 刮削语言 → TMDB 的 `language` 参数。
     *
     * 设置里存的是与界面语言同一套写法（`zh` / `zh-TW` / `en`），TMDB 要的是带地区的
     * BCP-47（`zh-CN` / `zh-TW` / `en-US`），两边不是一回事，所以在这一层翻译。
     *
     * 未知值一律回落 `zh-CN`：这是 2.2.10 及以前写死的值，也是老设置（没有
     * `scrapeLanguage` 字段时走默认 `zh`）该拿到的结果。宁可回落，也不要拼出一个
     * TMDB 不认的 language 把整库刮削打成英文原名的空白结果。
     */
    private fun tmdbLanguage(code: String): String = when (code) {
        "zh" -> "zh-CN"
        "zh-TW" -> "zh-TW"
        "en" -> "en-US"
        else -> "zh-CN"
    }

    /** 最近一次 TMDB 请求失败的human-readable原因（供任务栏与网络诊断展示） */
    @Volatile
    private var lastErrorText: AppText? = null

    fun lastError(): AppText? = lastErrorText

    /**
     * 是否至少有一把可用凭证。
     *
     * 源码里已不再内置备用 Key（外发源码包等于把凭证一起发出去），只能由
     * local.properties 注入或用户在设置页填写。没凭证时 tmdbGet 连请求都不发，
     * 整库刮削会白跑一遍再报「检查网络」——用户根本看不出真正该做什么。
     * 批量开始前用它做一次前置自检，直接给出可行动的提示。
     */
    fun hasCredentials(settings: AppSettings): Boolean = creds(settings).isNotEmpty()

    private fun isJwt(token: String): Boolean {
        val parts = token.split('.')
        if (parts.size != 3 || parts.any { it.isEmpty() }) return false
        return runCatching {
            val normalized = parts[0].replace('-', '+').replace('_', '/')
            val header = String(Base64.decode(normalized, Base64.DEFAULT), Charsets.UTF_8)
            header.trimStart().startsWith("{") && header.contains("\"alg\"")
        }.getOrDefault(false)
    }

    // ---- 凭证池（照搬 1.7.6 的 TmdbKeys：用户凭证优先，内置备用兜底，401/429 自动轮换） ----

    private class Cred(val value: String, val bearer: Boolean)

    /*
     * 这里曾经内置了 2 个 TMDB v3 Key + 1 个 v4 Read Token 当「备用凭证」。
     *
     * 已全部删除：源码里带 Key 等于把凭证随源码一起发出去（本项目的源码包就会外传），
     * 而凭证一泄露，轻则被别人用尽配额，重则整个账号被封。
     * 需要备用凭证时请通过 local.properties 的 `tmdb.apiKey` / `tmdb.readToken` 注入
     * （build.gradle.kts 会写进 BuildConfig），或让用户自己在设置页填写。
     */

    /**
     * 凭证的冷却表：value → 可再次使用的时间点。
     *
     * 以前 401 会把凭证塞进 `dead` 集合，而且是**进程级永久**的：用户在设置里把 Key 改对
     * 之后，只要进程还活着，这份 Key 就再也用不上了（甚至同一个 Key 改回正确值也一样），
     * 表现为「明明填对了还是刮不到」，必须杀进程重开。
     * 现在 401 也走冷却（30 分钟），429 冷却 60 秒——都是「过一会儿再试」的语义。
     */
    private val blockedUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * 连续 429 的退避状态。
     *
     * 429 有两种：每分钟的短限流（等 60s 就好）和免费 Key 的当日配额耗尽
     * （当天再怎么等都没用）。响应头没透传出来，没法可靠区分，所以不猜类型，
     * 只做指数退避：连续 429 退避 60s → 2min → 8min → 30min 封顶；
     * 冷却期内所有请求直接短路、不再发网络请求，避免 3 个并发协程整晚对着 429 空转。
     * 任意一次 2xx 立即把计数归零，短限流因此能自动恢复。
     */
    private val consecutive429 = java.util.concurrent.atomic.AtomicInteger(0)
    private val rateLimitUntil = java.util.concurrent.atomic.AtomicLong(0L)

    private fun creds(settings: AppSettings): List<Cred> {
        val list = mutableListOf<Cred>()
        // trim() 不能省：从网页复制粘贴 Key 常带首尾空格或换行，不去掉就是
        // "&api_key= abc" → 稳定 401，而设置页仍然显示「已配置」，极难自查。
        val token = settings.tmdbReadToken.trim().ifBlank { BuildConfig.TMDB_READ_TOKEN.trim() }
        if (token.isNotBlank() && isJwt(token)) list += Cred(token, bearer = true)
        val key = settings.tmdbApiKey.trim().ifBlank { BuildConfig.TMDB_API_KEY.trim() }
        if (key.isNotBlank()) list += Cred(key, bearer = false)
        return list.distinctBy { it.value }
    }

    /** 判断某凭证当前是否可用（未拉黑、不在限流冷却期）。 */
    private fun usable(c: Cred): Boolean =
        (blockedUntil[c.value] ?: 0L) <= System.currentTimeMillis()

    /**
     * 发一次 TMDB GET：凭证按池序尝试；网络层失败时换备用域名再试一轮。
     *
     * - **401**：凭证当前不可用，冷却 30 分钟后可再用，同时换下一个凭证；
     * - **429**：临时限流，冷却 60 秒后换下一个；
     * - **网络失败（code 0）**：换凭证解决不了网络问题——先试下一个域名
     *   （api.tmdb.org 主用 / api.themoviedb.org 兜底），两个都断才失败；
     * - 其他非 2xx：记录后直接失败（多半是参数或服务端问题）。
     */
    private suspend fun tmdbGet(
        path: String,
        params: List<Pair<String, String>> = emptyList(),
        settings: AppSettings,
    ): JsonObject? {
        val outcome = tmdbGetOutcome(path, params, settings)
        // 全局字段只为**诊断/设置页**保留（probe / probeSearch 读它），
        // 与改动前完全一致：失败时写入本次原因，成功时不碰它。
        // 批量刮削**不允许**读它——那是 3 个并发协程共享的字段（见 [tmdbGetOutcome]）。
        if (outcome.error != null) lastErrorText = outcome.error
        return outcome.json
    }

    /**
     * 一次 TMDB 请求的结果：body + **本次**失败原因（2.2.9，P2-6）。
     *
     * 为什么不继续用 [lastErrorText]：那是进程级共享的 `@Volatile` 字段，
     * 3 个并发刮削协程会互相覆盖——A 的 401 刚写进去，B 一次 2xx 就把它清掉，
     * 于是「详情拉取失败」的原因永远显示成别人的、或者干脆是「数据源未给出原因」。
     * 本文件上面几行（搜索那段）已经论证过同一个问题并改成了局部结果，
     * 详情这条路当时漏了。
     */
    data class TmdbOutcome(val json: JsonObject?, val error: AppText?)

    private suspend fun tmdbGetOutcome(
        path: String,
        params: List<Pair<String, String>> = emptyList(),
        settings: AppSettings,
    ): TmdbOutcome {
        val all = creds(settings)
        if (all.isEmpty()) {
            return TmdbOutcome(null, text(TextId.TMDB_NO_CRED))
        }

        // 连续 429 的退避窗口内直接短路：不发请求，也不消耗配额。
        val until = rateLimitUntil.get()
        if (System.currentTimeMillis() < until) {
            val waitMin = ((until - System.currentTimeMillis()) / 60_000L).coerceAtLeast(1)
            return TmdbOutcome(null, text(TextId.TMDB_RATE_LIMITED, waitMin))
        }

        var lastReason: AppText? = null

        for (base in BASES) {
            var networkFail = false

            // 全都处于冷却时仍然兜底试一遍：宁可多一次 401，也不要「静默地一条都不试」
            for (cred in all.filter { usable(it) }.ifEmpty { all }) {
                val url = buildString {
                    append(base).append(path)
                    // 语言取自设置（2.2.11 起可配）。以前写死 zh-CN，英文用户永远只能拿到
                    // 中文片名；改成参数之后，所有 TMDB 请求（搜索 / 详情 / 季 / 探活）都走这里，
                    // 一处改动全局生效——不要在别处再拼一次 language。
                    append("?language=").append(tmdbLanguage(settings.scrapeLanguage))
                    for ((k, v) in params) append('&').append(k).append('=').append(v)
                    if (!cred.bearer) append("&api_key=").append(cred.value)
                }
                val headers = if (cred.bearer) {
                    mapOf("Authorization" to "Bearer ${cred.value}", "Accept" to "application/json")
                } else {
                    mapOf("Accept" to "application/json")
                }

                val (code, body) = Http.getWithStatus(url, headers)
                when {
                    code in 200..299 -> {
                        // 拿到一次正常响应就说明凭证可用、也没被限流，退避立即归零
                        consecutive429.set(0)
                        rateLimitUntil.set(0L)
                        val parsed = body?.let {
                            runCatching { Http.json.parseToJsonElement(it) }.getOrNull()
                        }
                        val obj = parsed?.obj()
                        return if (obj != null) {
                            TmdbOutcome(obj, null)
                        } else {
                            // 2xx 但 body 不是 JSON 对象（空响应、被劫持的 HTML 等）也是失败。
                            // 以前只写局部变量 lastReason，直接 return 绕过了末尾的赋值，
                            // 于是失败原因永远为 null，整库刮削只报「检查网络」。
                            TmdbOutcome(null, text(TextId.TMDB_BAD_BODY, code))
                        }
                    }

                    code == 401 -> {
                        blockedUntil[cred.value] = System.currentTimeMillis() + AUTH_COOLDOWN_MS
                        lastReason = text(TextId.TMDB_BAD_CRED)
                    }

                    code == 429 -> {
                        // 指数退避：60s → 2min → 8min → 30min 封顶。不猜是短限流还是
                        // 日配额耗尽，成功路径的 2xx 会把计数归零，短限流自动恢复。
                        val n = consecutive429.incrementAndGet().coerceAtMost(4)
                        val backoff = arrayOf(60_000L, 120_000L, 480_000L, 1_800_000L)[n - 1]
                        rateLimitUntil.set(System.currentTimeMillis() + backoff)
                        blockedUntil[cred.value] = System.currentTimeMillis() + backoff
                        lastReason = text(TextId.TMDB_RATE_LIMITED, backoff / 60_000L)
                    }

                    code == 0 -> {
                        // 网络层失败：换凭证无意义，换下一个域名试试
                        networkFail = true
                        lastReason = text(TextId.TMDB_UNREACHABLE)
                        break
                    }

                    else -> {
                        return TmdbOutcome(null, text(TextId.TMDB_HTTP, code))
                    }
                }
            }

            // 凭证原因失败（401/429 耗尽）换域名也没用，直接结束；只有网络断才换域名
            if (!networkFail) {
                return TmdbOutcome(null, lastReason ?: text(TextId.TMDB_NO_USABLE_CRED))
            }
        }

        return TmdbOutcome(null, lastReason ?: text(TextId.TMDB_NO_USABLE_CRED))
    }

    /**
     * 搜索。用 1.7.6 验证过的**分类端点**（search/movie、search/tv），
     * 不用 search/multi——multi 混入人物条目且年份参数行为不一致。
     * 动漫/综艺/纪录片在 TMDB 里都是 tv。
     *
     * ## 年份必须当「偏好」而不是「过滤」（2026-10-28 实测结论）
     *
     * TMDB 的 `year` / `first_air_date_year` 是**精确相等**过滤，不是「相近」：
     * - 《绝命毒师》带 `first_air_date_year=2008`（首播年）→ 1 条；带 `2013`（单集年）→ **0 条**；
     * - 《Inception》带 `year=2010` → 3 条；带 `2011`（差一年）→ **0 条**。
     *
     * 而剧集文件名里的年份基本都是单集播出年或压制年，跟首播年基本不可能一致，
     * 所以把年份当过滤条件会让**大部分剧集 0 命中**——这就是「部分能刮、大部分失败」的主因。
     *
     * 现在的顺序：带年份求精确 → 空了去年份重搜 → 还空就换端点（媒体类型判错时）。
     * 换端点的结果必须标题强匹配才采信，否则「三体」会在电影端点命中「我们的身体」。
     */
    suspend fun search(query: String, year: Int?, kind: MediaKind, settings: AppSettings): SearchOutcome {
        val wantedMovie = kind == MediaKind.MOVIE

        // 1) 带年份精确搜索：命中则最准（电影尤其如此）
        if (year != null) {
            // 「连不上 / 401 / 429」不是「没搜到」，继续退化只会把同一个超时再等两遍。
            // 判据用 searchOnce 返回的本次结果（hits == null 即请求本身失败），不再读全局
            // lastErrorText：那是进程级共享字段，并发下可能取到别的协程的错误（B-13-3）。
            val exact = searchOnce(query, year, wantedMovie, settings)
            val exactHits = exact.hits ?: return failed(exact.error)
            if (exactHits.isNotEmpty()) return SearchOutcome(exactHits, false, null)
        }

        // 2) 去掉年份重搜：这一步救回绝大多数剧集
        val loose = searchOnce(query, null, wantedMovie, settings)
        val looseHits = loose.hits ?: return failed(loose.error)
        if (looseHits.isNotEmpty()) return SearchOutcome(looseHits, false, null)

        // 3) 换端点：电影放进剧集库、剧集被当成电影都属于常见误判
        val swapped = searchOnce(query, null, !wantedMovie, settings)
        val swappedHits = swapped.hits ?: return failed(swapped.error)
        return SearchOutcome(swappedHits.filter { it.strongMatch(query) }, false, null)
    }

    private fun failed(reason: AppText?): SearchOutcome = SearchOutcome(
        hits = emptyList(),
        requestFailed = true,
        error = reason ?: text(TextId.TMDB_REQUEST_FAILED),
    )

    /** 标题强匹配（忽略空格与标点）：仅用于「换端点」这种高风险兜底。 */
    private fun ScrapeHit.strongMatch(query: String): Boolean {
        val q = query.squash()
        if (q.length < 2) return false
        val t = title.squash()
        val o = originalTitle?.squash().orEmpty()
        if (t == q || o == q) return true
        if (t.length >= 2 && t.contains(q)) return true
        return o.length >= 2 && o.contains(q)
    }

    private fun String.squash(): String =
        lowercase().replace(SQUASH_REGEX, "")

    /** 单次搜索请求的结果：hits 为 null 表示请求本身失败，error 是**本次**失败原因 */
    private data class SearchOnceOutcome(val hits: List<ScrapeHit>?, val error: AppText?)

    /**
     * 单次搜索请求；`year` 为 null 时不带年份参数。
     *
     * @return [SearchOnceOutcome.hits] 命中列表（可能为空 = 确实没搜到）；
     *   **null 表示请求本身失败**（未配置凭证 / 连不上 / 401 / 429 / 5xx），
     *   失败原因随本次结果返回，调用方据此决定要不要继续退化搜索（B-13-3）
     */
    private suspend fun searchOnce(
        query: String,
        year: Int?,
        isMovie: Boolean,
        settings: AppSettings,
    ): SearchOnceOutcome {
        val params = buildList {
            add("query" to query.enc())
            add("include_adult" to "false")
            if (year != null) {
                add(if (isMovie) "year" to "$year" else "first_air_date_year" to "$year")
            }
        }
        val outcome = tmdbGetOutcome(if (isMovie) "/search/movie" else "/search/tv", params, settings)
        // 全局字段仍按原样写，仅供诊断/设置页探活使用；search 本身不再读它
        if (outcome.error != null) lastErrorText = outcome.error
        val body = outcome.json ?: return SearchOnceOutcome(null, outcome.error)

        val hits = body.arr("results").orEmpty().mapNotNull { item ->
            val o = item.obj() ?: return@mapNotNull null
            ScrapeHit(
                id = o.int("id") ?: return@mapNotNull null,
                title = o.str("title") ?: o.str("name") ?: return@mapNotNull null,
                originalTitle = o.str("original_title") ?: o.str("original_name"),
                year = (o.str("release_date") ?: o.str("first_air_date"))?.take(4)?.toIntOrNull(),
                posterUrl = o.str("poster_path")?.let { "$IMAGE_BASE/w342$it" },
                voteAverage = o.dbl("vote_average"),
                mediaType = if (isMovie) "movie" else "tv",
                popularity = o.dbl("popularity") ?: 0.0,
            )
        }.sortedByDescending { it.popularity }
        return SearchOnceOutcome(hits, null)
    }

    /** 按 id 取详情；剧集会补齐季简介与单集信息。 */
    /**
     * 从别名/翻译里捞中文片名。
     *
     * TMDB 的中文翻译有一类「只翻了简介、没翻标题」的条目（剧集区尤其多）：此时
     * 中文 `language`（`zh-CN`，2.2.11 起由设置决定，见 [tmdbLanguage]）的 `name` 会回落
     * `original_name`（英文），但同一响应里的 `alternative_titles` 往往还留着 CN/TW/HK 的
     * 中文别名。先按港台大陆顺序取别名，再退到 `translations` 的 zh* 标题——都没有才保持原名。
     *
     * **只在中文刮削时调用**：英文刮削下把英文片名换成中文别名，等于把用户选的英文元数据
     * 又盖回中文，白选一场。调用点在 [detailOutcome]。
     */
    private fun chineseAlias(o: JsonObject, isTv: Boolean): String? {
        // movie 的键是 titles、tv 的是 results；两个都试，免得 TMDB 改结构后整段失效
        val alt = o.obj("alternative_titles")
        val alts = (
            alt?.arr(if (isTv) "results" else "titles")
                ?: alt?.arr("titles")
                ?: alt?.arr("results")
            ).orEmpty().mapNotNull { it.obj() }
        val regionRank = listOf("CN", "TW", "HK")
        val byRegion = alts.asSequence()
            .mapNotNull { e ->
                val t = e.str("title")?.takeIf { it.hasHan() } ?: return@mapNotNull null
                (e.str("iso_3166_1") ?: "") to t
            }
            // 大陆译名优先，其次港台；不在列表里的地区排最后
            .minByOrNull { (region, _) -> regionRank.indexOf(region).let { if (it < 0) 99 else it } }
            ?.second
        if (byRegion != null) return byRegion

        val trs = o.obj("translations")?.arr("translations").orEmpty().mapNotNull { it.obj() }
        return trs.asSequence()
            .filter { it.str("iso_639_1")?.startsWith("zh") == true }
            .mapNotNull { tr ->
                tr.obj("data")?.let { d -> (d.str("name") ?: d.str("title"))?.takeIf { it.hasHan() } }
            }
            .firstOrNull()
    }

    /** 是否含汉字。片假名/韩文不算——那类原名同样需要补中文名。 */
    private fun String?.hasHan(): Boolean =
        this != null && any { it in '\u4e00'..'\u9fff' }

    /**
     * 拉详情。失败返回 null。
     *
     * 2.2.9 起内部改走 [detailOutcome]：需要**失败原因**的调用方（批量刮削的未命中清单）
     * 用那个版本，别去读全局 [lastError]——见 [TmdbOutcome] 的注释（P2-6）。
     */
    suspend fun detail(hit: ScrapeHit, kind: MediaKind, settings: AppSettings, seasons: List<Int>): ScrapeResult? =
        detailOutcome(hit, kind, settings, seasons).result

    /** 一次详情拉取的结果：正文 + **本次**失败原因 */
    data class DetailOutcome(val result: ScrapeResult?, val error: AppText?)

    suspend fun detailOutcome(
        hit: ScrapeHit,
        kind: MediaKind,
        settings: AppSettings,
        seasons: List<Int>,
    ): DetailOutcome {
        val isTv = hit.mediaType == "tv"
        val path = if (isTv) "/tv/${hit.id}" else "/movie/${hit.id}"
        // credits 走 append_to_response 一起取：多一次请求就要多一次握手，
        // 整库刮削时这一跳的代价比多解析几十行 JSON 大得多。
        // alternative_titles / translations 一并带上：TMDB 中文翻译常「只翻简介、没翻标题」，
        // 中文名只能从别名/翻译里捞（见 chineseAlias），单独请求又是 331 次握手。
        val outcome = tmdbGetOutcome(
            path,
            listOf("append_to_response" to "external_ids,credits,alternative_titles,translations"),
            settings,
        )
        val o = outcome.json ?: return DetailOutcome(null, outcome.error)

        val genres = o.arr("genres").orEmpty().mapNotNull { it.obj()?.str("name") }
        val cast = o.obj("credits")?.arr("cast").orEmpty()
            .mapNotNull { it.obj() }
            .mapNotNull { c ->
                val name = c.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                CastMember(
                    name = name,
                    character = c.str("character")?.takeIf { it.isNotBlank() },
                    // w185 是 TMDB 的头像档位，96dp 圆卡在 1080p 电视上足够
                    profileUrl = c.str("profile_path")?.let { "$IMAGE_BASE/w185$it" },
                    personId = c.int("id"),
                )
            }
            .distinctBy { it.name }
            .take(MAX_CAST)
        val tags = buildList {
            o.obj("external_ids")?.str("imdb_id")?.let { add("IMDb $it") }
            o.dbl("vote_average")?.takeIf { it > 0 }?.let { add("TMDB ${oneDecimal(it)}") }
        }

        // 中文优先：TMDB 可能只翻了简介没翻标题，name 于是回落英文原名。
        // 这种条目用别名/翻译里的中文补上，避免「海报是中文、片名是英文」。
        // 2.2.11 起只在**中文刮削**时补：选了英文刮削的人要的就是 `en-US` 给的原名，
        // 再拿中文别名盖回去等于让设置失效（这条路径与 preferChineseTitle 无关，
        // 它是「TMDB 中文翻译缺失」的补丁，不是「偏好中文」的开关）。
        val apiTitle = o.str("name") ?: o.str("title")
        val displayTitle = if (apiTitle.hasHan() || !settings.scrapeInChinese) {
            apiTitle
        } else {
            chineseAlias(o, isTv) ?: apiTitle
        }

        var result = ScrapeResult(
            title = displayTitle,
            originalTitle = o.str("original_name") ?: o.str("original_title"),
            year = (o.str("first_air_date") ?: o.str("release_date"))?.take(4)?.toIntOrNull(),
            overview = o.str("overview"),
            rating = o.dbl("vote_average")?.takeIf { it > 0 },
            posterUrl = o.str("poster_path")?.let { "$IMAGE_BASE/w500$it" },
            backdropUrl = o.str("backdrop_path")?.let { "$IMAGE_BASE/w1280$it" },
            genres = genres,
            tags = tags,
            cast = cast,
            runtimeMin = o.int("runtime") ?: o.arr("episode_run_time").orEmpty()
                .firstOrNull()?.let { runCatching { it.toString().toInt() }.getOrNull() },
            tmdbId = hit.id,
            imdbId = o.obj("external_ids")?.str("imdb_id"),
            // 全剧已播出总集数（TMDB /tv/{id} 的 number_of_episodes）。
            // 详情页用它给出「共 N 集 · 库里 M 集」，让用户一眼看出缺多少集。
            // 电影没有这个字段，保持 null。
            totalEpisodes = if (isTv) o.int("number_of_episodes")?.takeIf { it > 0 } else null,
            // 系列名：TMDB 电影详情的 belongs_to_collection.name。
            // 独立电影没有这个字段（null）；「系列」分类页靠它归组。
            franchise = if (isTv) null else o.obj("belongs_to_collection")?.str("name"),
            // 标记为详情结果：写回时本地化文本字段可严格按本次刮削语言覆盖（空即空）
            fromDetail = true,
            source = "TMDB",
        )

        // 季详情是「一季一次请求」，10 季的剧就是 10 次；两个季级开关都关掉时必须一次都不发，
        // 否则「刮削单集简介」关着也照发，一部剧白等十几秒
        val wantSeasonOverview = settings.scrapeSeasonOverview
        val wantEpisodes = settings.scrapeEpisodeOverview
        if (isTv && seasons.isNotEmpty() && (wantSeasonOverview || wantEpisodes)) {
            val overviews = LinkedHashMap<Int, String>()
            val posters = LinkedHashMap<Int, String>()
            val episodes = LinkedHashMap<String, EpisodeScrape>()
            // 每季总集数：季详情的 episodes 数组长度，和季简介/单集共用这一次请求，不额外发请求
            val seasonCounts = LinkedHashMap<Int, Int>()
            // 成功拿到响应的季：用于区分「TMDB 在该语言下没填简介」与「季请求失败」
            val fetchedSeasons = LinkedHashSet<Int>()

            for (season in seasons.take(MAX_SEASON_REQUESTS)) {
                val seasonJson = fetchSeason(hit.id, season, settings) ?: continue
                fetchedSeasons += season
                val episodeCount = seasonJson.arr("episodes").orEmpty().size
                if (episodeCount > 0) seasonCounts[season] = episodeCount
                if (wantSeasonOverview) {
                    seasonJson.str("overview")?.takeIf { it.isNotBlank() }?.let { overviews[season] = it }
                    seasonJson.str("poster_path")?.let { posters[season] = "$IMAGE_BASE/w342$it" }
                }
                if (!wantEpisodes) continue
                seasonJson.arr("episodes").orEmpty().forEach { epItem ->
                    val ep = epItem.obj() ?: return@forEach
                    val number = ep.int("episode_number") ?: return@forEach
                    episodes["$season-$number"] = EpisodeScrape(
                        title = ep.str("name"),
                        overview = ep.str("overview"),
                        stillUrl = ep.str("still_path")?.let { "$IMAGE_BASE/w300$it" },
                        rating = ep.dbl("vote_average")?.takeIf { it > 0 },
                    )
                }
            }

            // number_of_episodes 对在播剧/部分剧常为 0 或缺失（豆瓣的 episodes_count 也多数拿不到），
            // 会让详情页「共 N 集」整个消失、只剩「库里 M 集」。这里用上面已抓到的每季集数求和兜底
            // ——季详情本来就逐季拉了 episodes 数组，免费拿到长度，不用额外发请求。
            val totalEpisodes = result.totalEpisodes
                ?: seasonCounts.values.sum().takeIf { it > 0 }
            result = result.copy(
                seasonOverviews = overviews,
                seasonPosters = posters,
                episodes = episodes,
                seasonEpisodeCounts = seasonCounts,
                totalEpisodes = totalEpisodes,
                fetchedSeasons = fetchedSeasons,
            )
        }

        return DetailOutcome(result, null)
    }

    /**
     * 拉取条目的候选海报 / 背景图列表（2.4.1 手动换图）。
     *
     * TMDB `/movie/{id}/images` 或 `/tv/{id}/images`：海报取 w500、背景图取 w1280；
     * 语言优先（中文刮削排中文图在前，其次无文字，再英文，其它语种靠后），同级按评分/票数。
     * 请求失败或没有凭证时返回 null（调用方据此给出可重试提示）。
     */
    suspend fun images(tmdbId: Int, isMovie: Boolean, settings: AppSettings): ArtworkImages? {
        val path = if (isMovie) "/movie/$tmdbId/images" else "/tv/$tmdbId/images"
        val json = tmdbGet(path, settings = settings) ?: return null
        return ArtworkImages(
            posters = parseArtworkImages(json, ArtworkKind.POSTER, settings.scrapeLanguage),
            backdrops = parseArtworkImages(json, ArtworkKind.BACKDROP, settings.scrapeLanguage),
        )
    }

    /**
     * 拉取单集候选剧照（2.4.2）：TMDB `/tv/{id}/season/{season}/episode/{episode}/images`
     * 的 `stills` 数组（w780，语言优先/评分票数排序，最多 24 张）。
     * 请求失败或没有凭证时返回 null。
     */
    suspend fun episodeImages(
        tmdbId: Int,
        season: Int,
        episode: Int,
        settings: AppSettings,
    ): List<ArtworkOption>? {
        val json = tmdbGet(
            "/tv/$tmdbId/season/$season/episode/$episode/images",
            settings = settings,
        ) ?: return null
        return parseArtworkImages(json, ArtworkKind.EPISODE_STILL, settings.scrapeLanguage)
    }

    /**
     * 拉取系列（TMDB Collection）封面候选（2.4.2）：先 `/search/collection` 按名称找系列
     * （优先名称忽略大小写完全匹配的，否则取第一条），再 `/collection/{id}` 取系列海报 +
     * 各部电影海报。搜索/详情任一失败返回 null（调用方回落到系列内电影海报）。
     */
    suspend fun collectionImages(name: String, settings: AppSettings): ArtworkImages? {
        val query = name.trim()
        if (query.isEmpty()) return null
        val search = tmdbGet(
            "/search/collection",
            listOf("query" to query.enc()),
            settings,
        ) ?: return null
        val results = search.arr("results").orEmpty().mapNotNull { it.obj() }
        val best = results.firstOrNull {
            it.str("name")?.trim()?.equals(query, ignoreCase = true) == true
        } ?: results.firstOrNull() ?: return null
        val id = best.int("id") ?: return null
        val detail = tmdbGet("/collection/$id", settings = settings) ?: return null
        return parseCollectionArtwork(detail)
    }

    private suspend fun fetchSeason(
        tvId: Int,
        season: Int,
        settings: AppSettings,
    ): JsonObject? {
        return tmdbGet("/tv/$tvId/season/$season", settings = settings)
    }

    private fun String.enc(): String =
        java.net.URLEncoder.encode(this, "UTF-8")

    /** 网络诊断用：实发一次 /configuration。成功返回 null，失败返回原因。 */
    suspend fun probe(settings: AppSettings): AppText? {
        // 诊断是单发、无并发，先清掉上一次批量刮削残留的旧原因；
        // 批量路径故意不清空（并发下会把真实失败冲成 null），语义各管各的。
        lastErrorText = null
        tmdbGet("/configuration", settings = settings) ?: return lastErrorText ?: text(TextId.TMDB_REQUEST_FAILED)
        return null
    }

    /**
     * 网络诊断用：调用刮削第一步真正执行的 [search]（含三级退化阶梯），
     * 用固定片名 Inception 实测。
     *
     * `/configuration` 探活通过只能说明凭证有效、api.tmdb.org 链路通，
     * 证明不了 search 能返回条目、也证明不了批量不会 429。这里不另造一个
     * 近似请求，而是直接跑真实链路的同一个函数（同凭证池、同域名轮换、
     * 同限流冷却、同年份过滤），结论才和批量刮削等价。
     *
     * @return (是否成功拿到命中, 人话结论)
     */
    suspend fun probeSearch(settings: AppSettings): Pair<Boolean, AppText> {
        lastErrorText = null
        val outcome = search("Inception", 2010, MediaKind.MOVIE, settings)
        return when {
            outcome.requestFailed -> false to (outcome.error ?: text(TextId.TMDB_REQUEST_FAILED))
            outcome.hits.isEmpty() -> false to text(TextId.TMDB_PROBE_ZERO_HITS)
            else -> true to text(TextId.TMDB_PROBE_HITS, outcome.hits.size)
        }
    }

    private fun oneDecimal(v: Double): String =
        ((kotlin.math.round(v * 10.0) / 10.0)).toString()

    /**
     * 最多保留多少位演员。
     *
     * 剧集的 credits 是整部剧的聚合名单，动辄上百人；详情页只做「一眼认出熟脸」，
     * 12 位足够，再多横滑几十张卡反而找不到人。
     */
    const val MAX_CAST = 12

    /** 一部剧最多请求多少季的详情：迷你剧 1 季，长番几十季，10 季以上基本是动漫长番 */
    private const val MAX_SEASON_REQUESTS = 12

    /** 401 的冷却时长：凭证「看起来」无效往往有时效性（限流、服务端抖动），不该永久封杀 */
    private const val AUTH_COOLDOWN_MS = 30 * 60 * 1000L

}

/**
 * 豆瓣（中文补充源）。
 *
 * TMDB 的中文简介经常是空的或机翻，豆瓣能补上中文标题与简介。
 * 只做「搜到就用」，搜不到静默跳过——豆瓣没有稳定公开 API，被限流是常态。
 */
object DoubanSource {

    /** 诊断与请求共用的一组浏览器头。 */
    val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0 Safari/537.36",
        "Referer" to "https://movie.douban.com/",
        "Accept" to "application/json, text/plain, */*",
    )

    suspend fun searchAndFetch(title: String, year: Int?): ScrapeResult? {
        val query = java.net.URLEncoder.encode(title, "UTF-8")
        val suggestions = Http.getJson(
            "https://movie.douban.com/j/subject_suggest?q=$query",
            headers,
        )?.arr() ?: return null

        // 年份是「偏好」不是「门槛」。
        //
        // 旧实现用 firstOrNull 扫到第一个年份匹配的候选就取，全不匹配则整条放弃：
        // 电影文件名的年份常是压制年/误读（FilenameParser 取的是「最后一个 19xx/20xx」），
        // 与豆瓣实际条目差几年时，豆瓣 suggest 明明有正确条目，却被这条门砍成 null，
        // 中英文电影成片刮不到，剧集（TMDB 主源命中率高、少走豆瓣）独善其身。
        //
        // 现在：先找「年份差值最小」的候选（等差值时保留 suggest 原顺序 = 相关度序）；
        // 没有任何候选带年份、或本身没传年份，就退回 suggest 的第一位。
        // 宁可用最像的，不整条空着。
        val candidates = suggestions.mapNotNull { it.obj() }
        val best = if (year != null) {
            val minDistance = candidates
                .mapNotNull { item ->
                    item.str("year")?.toIntOrNull()?.let { y -> kotlin.math.abs(y - year) }
                }
                .minOrNull()
            if (minDistance != null) {
                candidates.firstOrNull { item ->
                    val itemYear = item.str("year")?.toIntOrNull()
                    itemYear != null && kotlin.math.abs(itemYear - year) == minDistance
                }
            } else null
        } else null
        val chosen = best ?: candidates.firstOrNull() ?: return null

        val id = chosen.str("id") ?: return null
        val abstract = Http.getJson(
            "https://movie.douban.com/j/subject_abstract?subject_id=$id",
            headers,
        )?.obj()?.obj("subject")

        val rating = abstract?.obj("rating")?.dbl("value")?.takeIf { it > 0 }

        return ScrapeResult(
            title = chosen.str("title"),
            originalTitle = chosen.str("sub_title")?.takeIf { it.isNotBlank() },
            year = chosen.str("year")?.toIntOrNull(),
            overview = abstract?.str("intro")?.takeIf { it.isNotBlank() },
            rating = rating,
            posterUrl = chosen.str("img")?.takeIf { it.startsWith("http") },
            doubanId = id,
            // subject_abstract 多数剧集不返回集数；某些条目带 episodes_count，
            // 有则顺手补上「共 N 集」，没有就让 UI 只显示库里集数。
            totalEpisodes = abstract?.int("episodes_count")?.takeIf { it > 0 },
            source = "豆瓣",
        )
    }
}

/**
 * fanart.tv（高清背景图补充源）。
 *
 * 需要单独申请 api key；未配置时整段跳过。
 */
object FanartSource {

    suspend fun backdrop(tmdbId: Int, isMovie: Boolean, apiKey: String?): String? {
        if (apiKey.isNullOrBlank()) return null
        val type = if (isMovie) "movies" else "tv"
        val body = Http.getJson("https://webservice.fanart.tv/v3/$type/$tmdbId?api_key=${apiKey.orEmpty()}")
            ?.obj() ?: return null

        val keys = if (isMovie) listOf("moviebackground", "movieposter") else listOf("showbackground", "tvbackground")
        for (key in keys) {
            val raw = body.arr(key).orEmpty().firstNotNullOfOrNull { it.obj()?.str("url")?.trim()?.takeIf(String::isNotBlank) }
            // 2.4.5：写回前同样规范化（http→https），避免把会被系统拦截的明文地址存进媒体库
            val url = normalizeFanartUrl(raw) ?: continue
            Log.i(TAG, "fanart 命中 $key")
            return url
        }
        return null
    }

    /**
     * 拉取 Fanart 的全部可用海报/背景图（2.4.3 手动候选并入）。
     *
     * 电影取 `movieposter`/`moviebackground`，剧集取 `tvposter`/`showbackground`
     * （`tvbackground` 兜底）；语言优先/点赞排序、去重、各最多 24 张见
     * [parseFanartArtwork]。没有 key 或请求失败返回 null（调用方静默忽略，不影响 TMDB 候选）。
     */
    suspend fun images(
        tmdbId: Int,
        isMovie: Boolean,
        apiKey: String?,
        scrapeLanguage: String?,
    ): ArtworkImages? {
        if (apiKey.isNullOrBlank()) return null
        val type = if (isMovie) "movies" else "tv"
        val body = Http.getJson("https://webservice.fanart.tv/v3/$type/$tmdbId?api_key=${apiKey.orEmpty()}")
            ?.obj() ?: run {
                // 2.4.5：Fanart 接口不可达/失败记一行日志，便于区分「没配置」与「网络被重置」
                Log.w(TAG, "fanart 候选拉取失败（网络/接口不可达）：$type/$tmdbId")
                return null
            }
        val images = parseFanartArtwork(body, isMovie, scrapeLanguage.orEmpty())
        if (images.posters.isEmpty() && images.backdrops.isEmpty()) {
            Log.i(TAG, "fanart 无可用候选：$type/$tmdbId")
        }
        return images
    }

    /**
     * 拉取 Fanart 的单集剧照兜底图集（2.4.9）：仅剧集，解析见 [parseFanartEpisodeFallback]。
     *
     * 按点赞最多挑出每季的 seasonthumb 与整剧横版图（tvthumb/showbackground），
     * 给 TMDB 没有剧照的单集补图。没有 key 或请求失败返回 null（调用方静默忽略，
     * 不影响 TMDB 剧照）。请求失败记一行日志，便于区分「没配置」与「网络/接口不可达」。
     */
    suspend fun episodeFallback(
        tmdbId: Int,
        apiKey: String?,
        scrapeLanguage: String?,
    ): FanartEpisodeFallback? {
        if (apiKey.isNullOrBlank()) return null
        val body = Http.getJson("https://webservice.fanart.tv/v3/tv/$tmdbId?api_key=${apiKey.orEmpty()}")
            ?.obj() ?: run {
                Log.w(TAG, "fanart 单集剧照兜底拉取失败（网络/接口不可达）：tv/$tmdbId")
                return null
            }
        val fallback = parseFanartEpisodeFallback(body, scrapeLanguage.orEmpty())
        if (fallback.bySeason.isEmpty() && fallback.showWide == null) {
            Log.i(TAG, "fanart 无可用单集剧照兜底图：tv/$tmdbId")
        }
        return fallback
    }
    private const val TAG = "ElevenTV"
}

/**
 * 标题归一化用的正则（2.3.9 / 审查 P2-7）：原先每次 [TmdbSource] 匹配都 `Regex(...)`
 * 重新编译一遍；匹配是搜索热路径（每条结果 × 每次查询），预编译成常量避免重复构造与解析。
 */
private val SQUASH_REGEX = Regex("""[\s._\-:：·'’!！?？,，]""")
