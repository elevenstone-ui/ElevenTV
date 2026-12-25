package com.eleventv.tv.data.scrape

import android.util.Log
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.ArtworkCandidates
import com.eleventv.tv.data.model.ArtworkOption
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.StillCandidates
import com.eleventv.tv.data.model.clearArtworkLocks
import com.eleventv.tv.data.model.scrapeInChinese
import com.eleventv.tv.data.model.AppText
import com.eleventv.tv.data.model.TextId
import com.eleventv.tv.data.model.text
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.scan.FilenameParser
import com.eleventv.tv.data.util.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.ConcurrentHashMap

/**
 * 刮削编排。
 *
 * 顺序：TMDB（结构主源）→ 豆瓣（中文补充）→ fanart.tv（背景图补充）。
 *
 * ## 为什么 TMDB 必须是主源
 *
 * 只有它同时提供「季简介 + 单集简介 + 单集剧照 + 单集评分」。豆瓣与 IMDb 只能补
 * 标题与评分；fanart 只补图。所以 TMDB 失败时才降级到豆瓣单源（此时没有分集元数据，
 * 分集标题回落到文件名）。
 *
 * ## 为什么要有「搜索词阶梯 + 候选重试」
 *
 * 一次搜索没命中有很多种原因：文件名带的年份是单集年、媒体类型被判错、标题里混着
 * 季号、TMDB 命中但详情接口抖了一下。任何一条都足以让整部剧刮成空白。
 * 所以这里逐级退化：换搜索词 → 换候选 → 详情失败用搜索结果兜底。
 * 宁可少几个字段，也不要整条空着——海报和评分是用户第一眼看到的。
 *
 * ## 为什么每个源都吞异常
 *
 * 刮削是「尽力而为」：一条刮不到不该让整次批量刮削中断，也不该弹错误给用户。
 */
class Scraper(private val settings: AppSettings) {

    /** 本次刮削的失败原因（entryId → 结构化原因），供任务栏汇总与「未命中清单」展示 */
    val failures = ConcurrentHashMap<String, ScrapeFailure>()

    suspend fun scrape(entry: LibraryEntry): LibraryEntry {
        if (!settings.scrapeEnabled) return entry
        // 用户手动纠正过匹配并锁定的条目，自动刮削（全量/单条）一律跳过，
        // 否则一次「重新刮削」就把刚纠正的错配又覆盖回去。
        // 想重刮就先在详情页解除锁定。
        if (entry.matchLocked) {
            Log.i(TAG, "跳过自动刮削：${entry.displayTitle} 已手动锁定匹配")
            return entry
        }

        val queries = searchQueries(entry)
        if (queries.isEmpty()) {
            failures[entry.id] = ScrapeFailure.NoTitle
            return entry
        }

        val seasons = if (entry.kind == MediaKind.MOVIE) {
            emptyList()
        } else {
            entry.seasons.ifEmpty { listOf(1) }
        }

        var reason: ScrapeFailure? = null

        for (query in queries) {
            val outcome = runCatchingCancellable {
                TmdbSource.search(query, entry.year, entry.kind, settings)
            }.getOrNull() ?: SearchOutcome(
                hits = emptyList(), requestFailed = true, error = text(TextId.TMDB_REQUEST_ERROR),
            )
            val hits = outcome.hits

            if (hits.isEmpty()) {
                // 判据来自「本次搜索是否请求失败」，不再是 TmdbSource.lastError()。
                // 那个全局字段会被并发协程的 2xx 冲成 null，401/429/连不上因此
                // 全被误报成「检查网络」，整库失败时用户根本不知道该修什么。
                reason = if (outcome.requestFailed) {
                    ScrapeFailure.RequestFailed(outcome.error)
                } else {
                    ScrapeFailure.NotFound(query)
                }
                // 网络层问题换搜索词也没用，别把每个搜索词都拖一个超时
                if (outcome.requestFailed) break
                continue
            }

            val ranked = rankHits(hits, query, entry.year, entry.kind)

            // 候选重试：第一个候选的详情失败（下架、接口抖动、id 失效）不代表整条没救
            for (hit in ranked.take(3)) {
                // 用 detailOutcome 拿「本次」的失败原因（2.2.9，P2-6）。
                // 以前这里读的是全局 TmdbSource.lastError()：那是 3 个并发刮削协程
                // 共享的字段，任意一条别的条目成功/失败都会把它改写，
                // 于是清单里 71 条全是别人的原因、或者「数据源未给出原因」。
                // 本文件上面（搜索那段）早就论证过同一个问题，详情这条路当时漏了。
                val detail = runCatchingCancellable {
                    TmdbSource.detailOutcome(hit, entry.kind, settings, seasons)
                }.getOrNull() ?: TmdbSource.DetailOutcome(null, text(TextId.TMDB_REQUEST_ERROR))
                if (detail.result != null) {
                    var result = enrich(entry, detail.result, query, isMovie = hit.mediaType == "movie")
                    // 2.4.16：动漫条目在 TMDB 命中后再查 Bangumi，用其中文标题/简介/分集标题覆盖；
                    // 只对看起来是动漫的条目发请求，普通影视库不会多出 Bangumi 请求
                    if (settings.bangumiScrapeEnabled && looksLikeAnime(entry)) {
                        val bgm = runCatchingCancellable {
                            BangumiSource.searchAndFetch(queries, entry, settings)
                        }.getOrNull()
                        if (bgm != null) {
                            Log.i(TAG, "Bangumi 命中动漫条目：${entry.displayTitle} → ${bgm.title}")
                            result = mergeAnimeResults(result, bgm, settings.scrapeInChinese)
                        }
                    }
                    return applyResult(entry, result)
                }
                // 把数据源记录的原因带上（429 / 401 / 连不上 / 解析失败）。
                // 只写片名的话，清单里 71 条全是「详情拉取失败」，仍然分不出
                // 「配额耗尽」和「接口抖动」，只能继续靠猜。
                reason = ScrapeFailure.DetailFailed(hit.title, detail.error)
            }

            // 详情全失败：用搜索结果自带的海报/评分/年份兜底，别让整条空着
            val fallback = fromHit(ranked.first())
            if (fallback.posterUrl != null || fallback.rating != null) {
                Log.i(TAG, "详情失败，改用搜索结果兜底：$query → ${ranked.first().title}")
                return applyResult(entry, fallback)
            }

            // 这个搜索词命中了却拿不到可用字段，不代表换个词也拿不到。
            // 以前直接 break，等于把「命中但无海报」当成整条放弃，连豆瓣降级都不给机会。
            reason = ScrapeFailure.NoPosterOrScore(ranked.first().title)
            continue
        }

        failures[entry.id] = reason ?: ScrapeFailure.Unknown

        // 2.4.16：开了 Bangumi 时，TMDB 完全没命中先试 Bangumi（动漫条目命中率高、有分集标题）
        if (settings.bangumiScrapeEnabled) {
            val bgm = runCatchingCancellable {
                BangumiSource.searchAndFetch(queries, entry, settings)
            }.getOrNull()
            if (bgm != null) {
                Log.i(TAG, "TMDB 未命中，改用 Bangumi：${queries.firstOrNull()} → ${bgm.title}")
                failures.remove(entry.id)
                return applyResult(entry, bgm)
            }
        }

        // TMDB 完全没救时才降级豆瓣：它只能给中文标题/简介/评分，没有分集元数据
        val doubanQuery = queries.first()
        Log.i(TAG, "TMDB 未命中（$reason），改用豆瓣：$doubanQuery")
        val douban = runCatchingCancellable { DoubanSource.searchAndFetch(doubanQuery, entry.year) }.getOrNull()
        return when {
            douban == null -> entry
            // 中文刮削：豆瓣就是我们要的文案源，整份结果照用
            settings.scrapeInChinese -> {
                failures.remove(entry.id)
                applyResult(entry, douban)
            }
            // 非中文刮削：豆瓣的标题、简介、类型、演员全是中文，写进去就是「选了英文却拿到
            // 中文片名」。这条降级路径只在 TMDB 完全不可用时才走到，此时唯一还值得拿的是
            // 一张能加载的海报（国内 img*.doubanio.com 可达）——而且只有用户明确开了
            // preferDoubanPoster 才拿。其余字段一律不写，条目保持文件名推断的原样，
            // 与「两个源都没命中」的结果一致。
            settings.preferDoubanPoster && !douban.posterUrl.isNullOrBlank() -> {
                failures.remove(entry.id)
                applyResult(entry, ScrapeResult(posterUrl = douban.posterUrl, source = douban.source))
            }
            else -> entry
        }
    }

    /**
     * 手动纠正匹配：把条目锁定到用户手选的候选上（方案 B）。
     *
     * 自动 [scrape] 在搜索词阶梯 + rank 里挑错了同名条目时，重刮只会再选一遍
     * 同样的错。这里直接把用户点选的那条 hit 拉详情、写回条目并打上
     * [LibraryEntry.matchLocked]，后续自动刮削会跳过。
     * 拉详情失败时仍保留「标题/年份/海报/评分」兜底 + 锁定，让用户的手选不被丢。
     */
    suspend fun lockTo(entry: LibraryEntry, hit: ScrapeHit): LibraryEntry {
        // 2.4.19：重新锁定到同一部作品时保留用户手选的海报/背景图/剧照/系列封面锁；
        // 只有改选到另一部作品才清掉旧图片锁（避免新作品的图片写不回来）
        val keepArtwork = sameScrapedWork(entry, hit)
        // 2.4.16：Bangumi 候选直接拉 Bangumi 详情写回；切到 Bangumi 时清掉旧 TMDB/IMDb 身份，
        // 避免「当前匹配」标记与图片候选仍指向上一部作品
        if (hit.source == "Bangumi") {
            val detail = runCatchingCancellable {
                BangumiSource.detail(hit.id, entry, settings)
            }.getOrNull()
            val result = detail ?: fromHit(hit)
            val base = (if (keepArtwork) entry else entry.clearArtworkLocks())
                .copy(tmdbId = null, imdbId = null)
            return applyResult(base, result).copy(matchLocked = true, matchUnlocked = false)
        }
        // 季数按**候选的媒体类型**决定，不按条目 kind：条目可能被解析成 MOVIE
        // （比如圣诞特别集没季号、被当成独立电影），用户手挑了 tv 端点的候选，
        // 若仍传空季数就拉不到分集元数据（2026-11-25 万物生灵圣诞特别集）。
        val isTvHit = hit.mediaType == "tv"
        val seasons = if (!isTvHit) {
            emptyList()
        } else {
            entry.seasons.ifEmpty { listOf(1) }
        }
        val query = searchQueries(entry).firstOrNull() ?: entry.rawTitle
        val isMovieHit = hit.mediaType == "movie"
        val detail = runCatchingCancellable {
            TmdbSource.detail(hit, if (isMovieHit) MediaKind.MOVIE else MediaKind.SERIES, settings, seasons)
        }.getOrNull()

        val result = if (detail != null) {
            // Fanart 端点按**候选的媒体类型**选，不按条目 kind（B-13-3）：
            // 跨类型纠正匹配时（条目被解析成电影、用户手挑了剧集候选）端点不能错配
            enrich(entry, detail, query, isMovie = isMovieHit)
        } else {
            // 详情拉不下来（下架 / 429 / 抖动）：用搜索结果自带的字段兜底，
            // 宁可少字段也不要让用户手选的正确条目丢成空白
            fromHit(hit)
        }

        // 改选到另一部作品：旧作品的手动海报/背景图/单集剧照锁不再适用，先全部清掉，
        // 让新候选带来的图片写回（与解除匹配锁定时同一语义）。
        val base = (if (keepArtwork) entry else entry.clearArtworkLocks())
            .copy(bangumiId = null)
        return applyResult(base, result).copy(matchLocked = true, matchUnlocked = false)
    }

    /**
     * 拉取某条目的匹配候选（供详情页「纠正匹配」弹窗）。
     *
     * 复用 [scrape] 的搜索词阶梯与 [rank]（含方案 A 的媒体类型 / 年份强校验），
     * 只是把候选摊开让用户挑，而不是自动取 top 3。
     *
     * **全阶梯合并**（2026-11-25 起）：以前只要某一级 query 有命中就立刻返回，
     * 同名剧（《三体》国版/美版、「The Boys」同名四条）的正主被锁死在第一级
     * 的 6 条里，用户根本挑不到。现在把所有阶梯的命中合并、按 TMDB id 去重
     * （先出现的阶梯靠前，即「最准的词」的排序优先），当前自动匹配到的那条
     * 放最后（用户大概率正是要避开它）。
     * @return 候选列表（已按相关性排序，最多 [limit] 条）；拉不到返回空列表。
     */
    suspend fun searchCandidates(entry: LibraryEntry, limit: Int = 10): List<ScrapeHit> {
        if (!settings.scrapeEnabled) return emptyList()
        // 去重键带 mediaType：TMDB 的电影 id 与剧集 id 是两套独立编号，只按 id 去重
        // 会把同号的另一部作品吞掉
        val seen = LinkedHashSet<String>()
        val merged = mutableListOf<ScrapeHit>()
        for (query in searchQueries(entry)) {
            val outcome = runCatchingCancellable {
                TmdbSource.search(query, entry.year, entry.kind, settings)
            }.getOrNull() ?: continue
            if (outcome.requestFailed || outcome.hits.isEmpty()) continue
            for (hit in rankHits(outcome.hits, query, entry.year, entry.kind)) {
                if (seen.add(hitKey(hit))) merged.add(hit)
            }
        }
        // 2.4.16：Bangumi 候选并入（按 source+mediaType+id 去重；TMDB 候选在前）
        // 只对看起来是动漫或已由 Bangumi 匹配过的条目发请求，普通影视不白花 7 次 POST；
        // 其他条目想手动挑 Bangumi 候选，可以用详情页的关键词搜索（searchHits 也含 Bangumi）
        if (settings.bangumiScrapeEnabled && (looksLikeAnime(entry) || entry.bangumiId != null)) {
            for (query in searchQueries(entry)) {
                val outcome = runCatchingCancellable {
                    BangumiSource.searchOutcome(query, entry.kind)
                }.getOrNull() ?: continue
                if (outcome.requestFailed || outcome.hits.isEmpty()) continue
                for (hit in rankHits(outcome.hits, query, entry.year, entry.kind)) {
                    if (seen.add(hitKey(hit))) merged.add(hit)
                }
            }
        }
        return orderCandidates(merged, entry.tmdbId, limit, currentBangumiId = entry.bangumiId)
    }

    /**
     * 拉取当前条目的候选海报 / 背景图（2.4.1「更换图片」弹窗）。
     *
     * 仅查询 TMDB 图片接口，不改写任何条目、不保存图片文件；当前已选图片始终补到列表最前。
     * 条目没有 TMDB id（未刮削 / 仅豆瓣匹配）时不发请求，只返回当前图片；
     * 请求失败返回 [ArtworkCandidates.fetchFailed] = true，由弹窗提示重试。
     */
    suspend fun artworkCandidates(entry: LibraryEntry): ArtworkCandidates {
        val base = ArtworkCandidates(
            posterUrl = entry.posterUrl,
            backdropUrl = entry.backdropUrl,
            posterLocked = entry.posterLocked,
            backdropLocked = entry.backdropLocked,
            posters = withCurrentArtwork(entry.posterUrl, emptyList()),
            backdrops = withCurrentArtwork(entry.backdropUrl, emptyList()),
        )
        val tmdbId = entry.tmdbId ?: return base
        val isMovie = entry.kind == MediaKind.MOVIE
        val fanartKey = settings.fanartApiKey.ifBlank { com.eleventv.tv.BuildConfig.FANART_API_KEY }
        // TMDB 与 Fanart 并行拉取（2.4.3）：Fanart 可选（无 key 不发请求、失败静默忽略），
        // 两源候选按 TMDB 在前、Fanart 在后按 URL 去重合并；任一源有图就不算整体失败。
        val (tmdb, fanart) = coroutineScope {
            val tmdbDeferred = async(Dispatchers.IO) {
                runCatchingCancellable { TmdbSource.images(tmdbId, isMovie, settings) }.getOrNull()
            }
            val fanartDeferred = if (fanartKey.isNotBlank()) {
                async(Dispatchers.IO) {
                    runCatchingCancellable {
                        FanartSource.images(tmdbId, isMovie, fanartKey, settings.scrapeLanguage)
                    }.getOrNull()
                }
            } else {
                null
            }
            tmdbDeferred.await() to fanartDeferred?.await()
        }
        val posters = mergeArtworkOptions(tmdb?.posters.orEmpty(), fanart?.posters.orEmpty())
        val backdrops = mergeArtworkOptions(tmdb?.backdrops.orEmpty(), fanart?.backdrops.orEmpty())
        val fanartHasArt = fanart != null &&
            (fanart.posters.isNotEmpty() || fanart.backdrops.isNotEmpty())
        return base.copy(
            posters = withCurrentArtwork(entry.posterUrl, posters),
            backdrops = withCurrentArtwork(entry.backdropUrl, backdrops),
            fetchFailed = tmdb == null && !fanartHasArt,
        )
    }

    /**
     * 拉取某个单集的候选剧照（2.4.2）：当前剧照始终排最前。
     *
     * 没有 TMDB id、季/集号未识别时不发请求（只返回当前剧照）；
     * 拉取失败返回 [StillCandidates.fetchFailed] = true 供弹窗重试。
     */
    suspend fun episodeStillCandidates(entry: LibraryEntry, file: MediaFile): StillCandidates {
        val base = StillCandidates(
            currentUrl = file.stillUrl,
            locked = file.stillLocked,
            options = withCurrentArtwork(file.stillUrl, emptyList()),
        )
        val tmdbId = entry.tmdbId ?: return base
        if (!file.seasonKnown || !file.episodeKnown) return base
        val fetched = runCatchingCancellable {
            TmdbSource.episodeImages(tmdbId, file.seasonNumber, file.episodeNumber, settings)
        }.getOrNull() ?: return base.copy(fetchFailed = true)
        return base.copy(options = withCurrentArtwork(file.stillUrl, fetched))
    }

    /**
     * 拉取系列封面候选（2.4.2）：TMDB 系列海报（若有）+ 系列内各电影已有海报，
     * 按 URL 去重；第二项返回 true 表示 TMDB 系列接口失败（调用方仅在没有任何候选时提示重试）。
     */
    suspend fun franchisePosterOptions(
        name: String,
        memberPosters: List<String>,
    ): Pair<List<ArtworkOption>, Boolean> {
        val fetched = runCatchingCancellable {
            TmdbSource.collectionImages(name, settings)
        }.getOrNull()
        val merged = LinkedHashMap<String, ArtworkOption>()
        fetched?.posters?.forEach { merged.putIfAbsent(it.url, it) }
        for (raw in memberPosters) {
            val clean = raw.trim()
            if (clean.isNotEmpty()) merged.putIfAbsent(clean, ArtworkOption(url = clean))
        }
        return merged.values.toList() to (fetched == null)
    }

    /**
     * 自由关键词搜索（重新匹配弹窗的搜索框）。
     *
     * 搜索词阶梯是**从文件名现算**的，覆盖不了中英跨语言的情况——
     * 「三体」的文件名里不会有 "Three-Body"，自动阶梯永远搜不到美版；
     * 手输关键词是唯一能救的通道。
     *
     * 双端点搜索（2026-11-25 起）：条目被解析成 MOVIE（比如圣诞特别集没季号、
     * 被当成了独立电影），但 TMDB 里实际是 tv 端点的特别集。如果只搜 movie
     * 端点必然 0 命中。两端都搜、按 TMDB id 去重合并，rank 按条目 kind 排。
     */
    suspend fun searchHits(entry: LibraryEntry, keyword: String, limit: Int = 10): List<ScrapeHit> {
        if (!settings.scrapeEnabled) return emptyList()
        val keyword = keyword.trim()
        if (keyword.length < 2) return emptyList()
        val wantedMovie = entry.kind == MediaKind.MOVIE
        // 两端都搜：条目 kind 决定的主端点 + 反端点兜底
        val primary = runCatchingCancellable {
            TmdbSource.search(keyword, null, entry.kind, settings)
        }.getOrNull()
        val swapped = runCatchingCancellable {
            TmdbSource.search(keyword, null, if (wantedMovie) MediaKind.SERIES else MediaKind.MOVIE, settings)
        }.getOrNull()
        val seen = LinkedHashSet<String>()
        val merged = mutableListOf<ScrapeHit>()
        // 主端点结果放前面（kind 一致优先）
        (primary?.hits.orEmpty() + swapped?.hits.orEmpty()).forEach { hit ->
            if (seen.add(hitKey(hit))) merged.add(hit)
        }
        if (settings.bangumiScrapeEnabled) {
            val bgm = runCatchingCancellable {
                BangumiSource.searchOutcome(keyword, entry.kind)
            }.getOrNull()
            bgm?.hits.orEmpty().forEach { hit ->
                if (seen.add(hitKey(hit))) merged.add(hit)
            }
        }
        val ranked = rankHits(merged, keyword, entry.year, entry.kind)
        return ranked.take(limit)
    }

    /**
     * 搜索词阶梯。
     *
     * 七级退化，命中率优先但每一级都可能赔上错配，顺序不能乱：
     * 1) 清洗版（去分辨率/编码/发布组/季号/年份/片源标记，最准，也是豆瓣降级用的词）；
     * 2) 主片名（截到第一个年份或片源标记之前，救 `片名.2026.AMZN.KyoGo` 这类）；
     * 3) 原始标题；
     * 4) 标题里的中文段——中英混排成「中文 英文原名」时，中文段单独就能搜到；
     * 5) 剧集尾集号（`Shingeki no Kyojin 67` → `Shingeki no Kyojin`，仅 SERIES）；
     * 6) 括号内标题段（`[压制组][Kimetsu no Yaiba][30]` → `Kimetsu no Yaiba`，
     *    整串关在方括号里的动漫命名）；
     * 7) 目录名（从文件路径现算，只在前面全落空时兜底；散放/容器/季目录时无此级）。
     *
     * 中文段是**整段连续中文**而非「最长的那个单词」：以前取最长单词，于是
     * `The Lord of the Rings` 会被切成 `Rings`（搜到 2017 年那部恐怖片）、
     * `The Office` 切成 `Office`。命中率是上去了，错配也跟着上来了。
     */
    private fun searchQueries(entry: LibraryEntry): List<String> {
        val raw = entry.rawTitle.ifBlank {
            entry.files.firstOrNull()?.fileName?.substringBeforeLast('.') ?: ""
        }.trim()
        if (raw.isBlank()) return emptyList()

        val out = LinkedHashSet<String>()
        cleanQuery(raw).takeIf { it.length >= 2 && it != raw }?.let { out += it }
        // 主片名：NAS 命名常把「年份 + 片源 + 压制组」一股脑跟在片名后面，
        // 例如 `Resident.Evil.2026.AMZN.KyoGo` → cleanQuery 剥掉年份后仍带着
        // AMZN / KyoGo，TMDB 短语搜整串必然 0 命中，豆瓣也搜不到 → 成片失败。
        // 截到第一个年份或片源标记之前，只留「Resident Evil」再搜一次。
        // 这是**额外一级**，前面的清洗版与后面的原始标题都照旧，不会让任一命名变差。
        primaryTitle(raw)
            .takeIf { it.length >= 3 && it.any { c -> c.isLetter() } && it !in out }
            ?.let { out += it }
        out += raw
        CJK_RUN.findAll(raw).maxByOrNull { it.value.length }?.value
            ?.takeIf { it.length >= 2 && it != raw }
            ?.let { out += it }
        // 剧集标题尾巴挂集号：`Shingeki no Kyojin 67`（数字集号目录统计失败时
        // rawTitle 会带着集号）搜 `search/tv` 必然 0 命中。剥掉结尾数字再搜一次。
        // 只剥「1–3 位 + 前置分隔」，Blade Runner 2049 这类 4 位年份不受影响；
        // 电影不参与（它的尾部数字多是年份）。
        if (entry.kind != MediaKind.MOVIE) {
            TRAILING_EP.replace(raw.trim(), "")
                .trim(' ', '-', '.', '_', '·')
                .takeIf { it.length >= 3 && it.any { c -> c.isLetter() } && it !in out }
                ?.let { out += it }
        }
        // 括号内标题段：动漫「[压制组][片名][集号][规格]」整串关在方括号里，
        // 清洗版会把所有括号段一起剥掉、干净词落空。专挑「含空格的多词段」当标题
        // （`[Kimetsu no Yaiba]` → Kimetsu no Yaiba）；压制组（BeanSub&FZSD 含 &）、
        // 纯数字集号、1080P/x264.AAC 这类无空格规格段都不会被选中，误伤面极小。
        bracketTitle(raw)
            ?.takeIf { it.length >= 4 && it !in out }
            ?.let { out += it }
        // 目录名候选必须放最后：
        // 1) queries.first() 是豆瓣降级用的搜索词，必须是上面最干净的清洗版；
        // 2) 不少 NAS 的「每片一文件夹」目录名本身就是完整压制串
        //    （Black.Panther.2018.2160p.UHD.BluRay.x265-EMERALD），剥完仍带压制组名，
        //    比文件名还脏。放第 0 位会把豆瓣降级直接喂成 0 命中。
        // 只在其它词都落空时才拿它兜底；rawTitle 是扫描时算好的，这里从路径现算，
        // 不依赖重新扫描。散放/容器/季目录返回 null，自然回落。
        entry.files.firstOrNull()?.path
            ?.let { FilenameParser.directoryTitle(it, entry.files.size) }
            ?.takeIf { it.length >= 2 && it.any { c -> c.isLetter() } }
            ?.let { out += it }

        return out.toList()
    }

    /**
     * 从「[压制组][片名][集号][规格]」这类整串关在方括号里的命名里，挑出最可能是
     * 片名的那一格。判据：含空格的多词段（`[Kimetsu no Yaiba]` → Kimetsu no Yaiba），
     * 压制组（BeanSub&FZSD 带 &、无空格）、纯数字集号（[30]）、规格（[1080P]/[x264.AAC]）
     * 都不含空格，被天然排除。普通命名没有方括号时返回 null，零额外搜索请求。
     */
    private fun bracketTitle(raw: String): String? =
        BRACKET_SEG.findAll(raw)
            .map { it.value.substring(1, it.value.length - 1).trim() } // 剥掉首尾括号
            .filter { seg -> seg.contains(' ') && seg.any { c -> c.isLetter() } }
            .maxByOrNull { it.length }
            ?.takeIf { it.length >= 4 }

    /** 截到第一个年份/片源标记之前的主片名（压制组名无法穷举，靠截断兜住） */
    private fun primaryTitle(raw: String): String {
        val cutAt = (YEAR_TOKEN.findAll(raw) + SOURCE_TAG.findAll(raw))
            .minOfOrNull { it.range.first } ?: return ""
        return cleanQuery(raw.substring(0, cutAt))
    }

    private fun cleanQuery(raw: String): String =
        FilenameParser.cleanTitle(raw)
            .replace(YEAR_TOKEN, " ")
            .replace(SEASON_TOKEN, " ")
            .replace(SOURCE_TAG, " ")
            .replace(WHITESPACE_RUN, " ")
            .trim(' ', '-', '.', '_', '·')

    /** 标题里是否含 CJK 汉字（用于判断「当前标题是英文，需要补中文」）。 */
    private fun String?.hasCjk(): Boolean =
        this != null && any { it in '\u4e00'..'\u9fff' }

    /** 详情拿到后补齐中文标题/简介与背景图。两个补充源互不依赖，并行发起。 */
    private suspend fun enrich(
        entry: LibraryEntry,
        detail: ScrapeResult,
        query: String,
        /** 候选的媒体类型是否为电影；Fanart 的端点按它选，不能用 entry.kind 顶替（B-13-3） */
        isMovie: Boolean = entry.kind == MediaKind.MOVIE,
    ): ScrapeResult =
        coroutineScope {
            var result = detail

            // 中文缺失时用豆瓣补标题 / 简介；开了 preferDoubanPoster 时还要拿豆瓣海报——
            // 国内部分网络对 image.tmdb.org 做 SNI 阻断（DNS 正常但 TLS 握手被掐），
            // TMDB 海报 URL 明明写进库却全加载不出来，而豆瓣图片 CDN 实测可达。
            // 2026-11-25：TMDB 标题是英文（或没有中文译名）时也走豆瓣补中文名——
            // 以前只有「简介空 / 标题==原名」才查豆瓣，一部有英文名的英剧简介齐全时
            // 就永远停在 TMDB 的英文名上。
            //
            // 2.2.11 起这一整套「补中文」只在**中文刮削**时成立（见 AppSettings.scrapeLanguage）：
            // 选了英文刮削的人要的就是 TMDB `en-US` 给的原名与英文简介，再拿豆瓣的中文文案
            // 盖上去等于设置失效。非中文刮削时豆瓣只剩「给一张能加载的海报」这一个用途——
            // preferDoubanPoster 解决的是图片 CDN 可达性，与文案语言无关，所以照旧生效。
            val zh = settings.scrapeInChinese
            val preferZh = zh && settings.preferChineseTitle
            val missingCjkTitle = preferZh && !result.title.hasCjk()
            val needDouban = if (zh) {
                result.overview.isNullOrBlank() ||
                    result.title == result.originalTitle ||
                    missingCjkTitle ||
                    settings.preferDoubanPoster
            } else {
                // 非中文刮削：**只有**「要豆瓣海报」这一个理由成立。
                // 别因为 overview 为空就去豆瓣捞一条中文简介回来，也别因为
                // 「标题==原名」就去补——那两条判据的产物都是中文。
                settings.preferDoubanPoster
            }
            val douban = if (needDouban) {
                async(Dispatchers.IO) {
                    runCatchingCancellable { DoubanSource.searchAndFetch(query, entry.year) }.getOrNull()
                }
            } else null

            val fanartKey = settings.fanartApiKey.ifBlank { com.eleventv.tv.BuildConfig.FANART_API_KEY }
            // 背景图缺失时用 fanart
            val fanart = if (result.backdropUrl.isNullOrBlank() && settings.scrapeBackdrop) {
                result.tmdbId?.let { id ->
                    async(Dispatchers.IO) {
                        runCatchingCancellable {
                            FanartSource.backdrop(id, isMovie, fanartKey)
                        }.getOrNull()
                    }
                }
            } else null

            // 2.4.9：单集剧照兜底——TMDB 没有 still_path 的集用 Fanart 点赞最多的季缩略图
            // （seasonthumb）/ 整剧横版图兜底。只在「剧集 + 有 key + 库里确实有未锁定且缺剧照
            // 的集」时才发请求，没有缺口就不打扰 Fanart；失败静默忽略，不影响 TMDB 剧照。
            val needStillFallback = !isMovie && fanartKey.isNotBlank() &&
                entry.files.any { it.seasonKnown && !it.stillLocked && it.stillUrl.isNullOrBlank() }
            val fanartStills = if (needStillFallback) {
                result.tmdbId?.let { id ->
                    async(Dispatchers.IO) {
                        runCatchingCancellable {
                            FanartSource.episodeFallback(id, fanartKey, settings.scrapeLanguage)
                        }.getOrNull()
                    }
                }
            } else null

            douban?.await()?.let { db ->
                // 中文简介只在中文刮削时兜底。英文刮削下宁可简介空着（applyResult 会保留
                // 上一次刮到的值），也不要一条中文简介混进英文元数据里。
                if (zh && result.overview.isNullOrBlank() && !db.overview.isNullOrBlank()) {
                    result = result.copy(overview = db.overview)
                }
                if (result.rating == null) result = result.copy(rating = db.rating)
                // 只在「当前标题没有中文」时用豆瓣中文名顶掉：TMDB 已给出官方中文译名
                // （按设置的刮削语言，中文时是 zh-CN）时，豆瓣的旧译名/别名不该覆盖它
                // （用户报过「显示英文名」，修的是缺中文时补中文，不是把有中文的条目换成
                // 另一套中文）。preferZh 已经含「中文刮削」这个前提，英文刮削时不会走这里。
                if (db.title != null && preferZh && !result.title.hasCjk()) {
                    result = result.copy(title = db.title)
                }
                // 豆瓣海报优先：TMDB 的 image.tmdb.org 在国内可能被 SNI 阻断，
                // 明明写进库却加载不出来。豆瓣 img*.doubanio.com 实测可达，
                // 这里直接覆盖（applyResult 是「只填空」，靠它补不上已有值）。
                // 关掉开关、或豆瓣没搜到时，保留 TMDB 海报走反代/直连。
                if (settings.preferDoubanPoster && !db.posterUrl.isNullOrBlank()) {
                    result = result.copy(posterUrl = db.posterUrl)
                }
            }

            // 评分缺失不再用 IMDb 兜底：suggestion 接口没有评分字段，之前把
            // 「热度排名 rank/10」当分数展示是假数据；等有可靠评分源再接回来

            fanart?.await()?.let { result = result.copy(backdropUrl = it) }
            fanartStills?.await()?.let { fb ->
                if (fb.bySeason.isNotEmpty() || fb.showWide != null) {
                    result = result.copy(episodeStillFallback = fb)
                }
            }
            result
        }

    /** 详情接口失败时的兜底：搜索结果里本来就有标题、年份、海报、均分。 */
    private fun fromHit(hit: ScrapeHit): ScrapeResult = if (hit.source == "Bangumi") {
        ScrapeResult(
            title = hit.title,
            originalTitle = hit.originalTitle,
            year = hit.year,
            rating = hit.voteAverage?.takeIf { it > 0 },
            posterUrl = hit.posterUrl,
            bangumiId = hit.id,
            source = "Bangumi",
        )
    } else ScrapeResult(
        title = hit.title,
        originalTitle = hit.originalTitle,
        year = hit.year,
        rating = hit.voteAverage?.takeIf { it > 0 },
        posterUrl = hit.posterUrl,
        tmdbId = hit.id,
        imdbId = hit.imdbId,
        source = "TMDB",
    )

    /** 把刮削结果写回条目：只填空，不覆盖已有值（手改过的元数据不该被冲掉）。 */
    internal fun applyResult(entry: LibraryEntry, r: ScrapeResult): LibraryEntry {
        // 详情结果才按「严格语言」写回：TMDB 在当前语言下没给某段文案就是空着，
        // 绝不回填上次（可能是另一种语言的）旧文案——「英文刮削后季简介还残留中文」
        // 的根因就是旧的 `ifEmpty { entry.seasonOverviews }` 回填。搜索兜底/豆瓣降级
        // 没带本地化字段，仍沿用「只填空」，否则一次详情抖动就会把已有简介抹掉。
        val strict = r.fromDetail
        // 2.4.19：自动重刮 / 解除锁定后匹配到了另一部作品时，旧作品的手动图片锁不再适用，
        // 先清掉锁与旧系列封面，让新作品的图片能写回来；同一部作品则保留手动图片锁。
        val base = if (scrapedWorkChanged(entry, r)) entry.clearArtworkLocks() else entry
        val (posterUrl, backdropUrl) = mergeArtworkUrls(base, r, settings.scrapePoster, settings.scrapeBackdrop)
        val files = base.files.map { file ->
            val scraped = r.episodes["${file.seasonNumber}-${file.episodeNumber}"]
            // 2.4.9：TMDB 没给剧照时用 Fanart 点赞最多的季缩略 / 整剧横版图兜底
            // （手动锁定的剧照仍优先，见 mergeEpisodeStillUrl）
            val stillUrl = mergeEpisodeStillUrl(
                file,
                scraped?.stillUrl ?: r.episodeStillFallback?.pick(file.seasonNumber),
            )
            // 2.4.10 审查 P2-5：单集剧照与分集简介是两个独立功能，关闭「分集简介」时
            // 仍要写回剧照（否则 Fanart 兜底请求白做、TMDB 剧照也永远补不上）。
            if (!settings.scrapeEpisodeOverview) {
                return@map if (stillUrl != file.stillUrl) file.copy(stillUrl = stillUrl) else file
            }
            // 严格模式下，本次成功拉到的季里没有这一集 = TMDB 在该语言下没给，旧文案一并清掉；
            // 季请求失败/被季数上限截断时（不在 fetchedSeasons）才保留旧值。
            val seasonFetched = strict && file.seasonNumber in r.fetchedSeasons
            if (scraped == null && !seasonFetched) {
                // 没有分集元数据可写，但 Fanart 兜底剧照仍可补上
                return@map if (stillUrl != file.stillUrl) file.copy(stillUrl = stillUrl) else file
            }
            file.copy(
                episodeTitle = mergeLocalizedText(file.episodeTitle, scraped?.title, strict),
                episodeOverview = mergeLocalizedText(file.episodeOverview, scraped?.overview, strict),
                stillUrl = stillUrl,
                rating = scraped?.rating ?: file.rating,
            )
        }

        val nextFranchise = if (strict) r.franchise else r.franchise ?: base.franchise
        // 2.4.10 审查 P2-1：换系列（如重新匹配到另一部作品）时旧系列封面不再适用，
        // 清掉 URL 与锁；降级源（r.franchise == null）不误清。
        val freshFranchise = r.franchise?.trim()?.takeIf { it.isNotEmpty() }
        val franchiseChanged = freshFranchise != null && freshFranchise != base.franchise?.trim()

        return base.copy(
            title = mergeLocalizedText(base.title, r.title, strict),
            originalTitle = r.originalTitle ?: base.originalTitle,
            // 年份以刮削结果为准：扫描只能从文件名/目录名猜，`Blade Runner 2049` 会被猜成
            // 2049、目录写错年份更是常事。以前用 `entry.year ?: r.year`，于是这些错误年份
            // 永远覆盖不掉，详情页一直显示错的。
            year = r.year ?: base.year,
            overview = mergeLocalizedText(base.overview, r.overview, strict),
            rating = r.rating ?: base.rating,
            posterUrl = posterUrl,
            backdropUrl = backdropUrl,
            // 类型名/演员角色名/系列名都是 TMDB 按 language 返回的本地化文案：
            // 严格模式下本次没给就是空，别把旧语言的名字留下来混排。
            genres = if (strict) r.genres else r.genres.ifEmpty { base.genres },
            tags = r.tags.ifEmpty { base.tags },
            cast = if (strict) r.cast else r.cast.ifEmpty { base.cast },
            runtimeMin = r.runtimeMin ?: base.runtimeMin,
            tmdbId = r.tmdbId ?: base.tmdbId,
            imdbId = r.imdbId ?: base.imdbId,
            doubanId = r.doubanId ?: base.doubanId,
            bangumiId = r.bangumiId ?: base.bangumiId,
            // 总集数：TMDB 给得出，豆瓣常常给不出；拿不到时保留上一次刮削到的值，
            // 别因为一次豆瓣降级就把已经显示的「共 N 集」抹掉。
            totalEpisodes = r.totalEpisodes ?: base.totalEpisodes,
            // 系列名：仅 TMDB 电影详情给得出（belongs_to_collection）。没给到就保留旧值，
            // 与 totalEpisodes 同语义；「系列」分类页按这个字段分组。
            franchise = nextFranchise,
            franchisePosterUrl = if (franchiseChanged) null else base.franchisePosterUrl,
            franchisePosterLocked = if (franchiseChanged) false else base.franchisePosterLocked,
            // 每季集数：同 totalEpisodes 的语义——本次刮到就覆盖，没刮到（豆瓣源、或两季级
            // 开关都关导致没请求季详情）就保留上一次的值，不抹掉已有的按季统计。
            // 用 Map 的 `+`（右侧优先）合并：entry 旧值补缺，r 新值覆盖。
            seasonEpisodeCounts = base.seasonEpisodeCounts + r.seasonEpisodeCounts,
            seasonOverviews = if (settings.scrapeSeasonOverview) {
                mergeSeasonOverviews(base.seasonOverviews, r.seasonOverviews, r.fetchedSeasons, strict)
            } else {
                base.seasonOverviews
            },
            seasonPosters = r.seasonPosters.ifEmpty { base.seasonPosters },
            files = files,
            scrapedAt = System.currentTimeMillis(),
            scrapeSource = r.source,
            // 联网刮削成功即接管元数据：之前从 NFO 读进来的标记要清掉，
            // 否则详情页仍显示来源 NFO、后续自动刮削也会继续跳过它
            nfoImported = false,
            // 已重新匹配成功，不再需要自动刮削补做
            matchUnlocked = false,
        )
    }

    private companion object {
        const val TAG = "ElevenTV"

        private val YEAR_TOKEN = Regex("""(?<![0-9])(?:19|20)\d{2}(?![0-9])""")
        private val SEASON_TOKEN = Regex(
            """(?i)(第\s*[0-9一二三四五六七八九十]+\s*[季部]|season\s*\d{1,2}|complete|合集)""",
        )

        /**
         * 片源/流媒体平台标记。只列不会出现在片名里的明确缩写，且要求词边界。
         * 压制组名（KyoGo、RARBG 之类）无法穷举，交给 [primaryTitle] 的截断处理。
         * 注意：这些词只用于「生成搜索词」，绝不参与 mergeKey / stableId。
         */
        private val SOURCE_TAG = Regex(
            """(?i)\b(amzn|amazon|nf|netflix|dsnp|dsny|hmax|hbomax|atvp|atvplus|""" +
                """pcok|peacock|hulu|stan|crav|bili|iqiyi|youku|tencent|""" +
                """web-?dl|webrip|bdrip|brrip|bluray|blu-ray|remux|hdtv|dvdrip|hdrip)\b""",
        )

        /** 标题里的连续中文段，用于「中文 + 英文原名」这种命名的退化搜索 */
        private val CJK_RUN = Regex("""[\u4e00-\u9fff·]{2,}""")

        /**
         * 剧集标题尾巴上挂着的集号：`Shingeki no Kyojin 67`、`X 1x02`。
         * 只吃「结尾 1–3 位数字」且前面有分隔；`Blade Runner 2049` 的 2049 是 4 位，
         * 不会被误当集号剥掉。仅 SERIES 使用（电影标题尾部数字多为年份，不能剥）。
         */
        private val TRAILING_EP = Regex("""\s+[._-]*\d{1,3}$""")

        /** 方括号里的单个分段（不跨括号）：`[Kimetsu no Yaiba]` 取 `Kimetsu no Yaiba` */
        private val BRACKET_SEG = Regex("""[（(\[【][^（）(\)\]】]+[）)\]】]""")

        /** 连续空白（P-05-2：提为常量，避免每次 cleanQuery 重复编译） */
        private val WHITESPACE_RUN = Regex("""\s+""")
    }
}

/**
 * 候选 hit 是否就是条目当前匹配的那部作品（2.4.19 纯函数）。
 *
 * 用于「重新锁定」与「自动重刮到另一部作品」时决定是否保留手动图片锁：
 * - Bangumi 候选按 bangumiId 比对；
 * - TMDB 候选优先按 tmdbId（要求媒体类型与条目类型一致，避免电影/剧集 id 撞号），
 *   没有 tmdbId 时再按 imdbId 比对；
 * - 条目尚无任何身份信息时返回 false（保守清锁，与原行为一致）。
 */
internal fun sameScrapedWork(entry: LibraryEntry, hit: ScrapeHit): Boolean {
    if (hit.source == "Bangumi") {
        return entry.bangumiId != null && entry.bangumiId == hit.id
    }
    val hitIsTv = hit.mediaType == "tv"
    val kindMatches = if (hitIsTv) {
        entry.effectiveKind == MediaKind.SERIES
    } else {
        entry.effectiveKind == MediaKind.MOVIE
    }
    if (kindMatches && entry.tmdbId != null && entry.tmdbId == hit.id) return true
    val hitImdb = hit.imdbId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    return entry.imdbId == hitImdb
}

/**
 * 刮削结果 r 是否把条目指向了另一部作品（2.4.19 纯函数）：只比较双方都有的身份字段，
 * 任一侧缺失视为「无法判定换作品」（不误清手动图片锁）。
 */
internal fun scrapedWorkChanged(entry: LibraryEntry, r: ScrapeResult): Boolean {
    fun differs(old: Int?, fresh: Int?): Boolean = old != null && fresh != null && old != fresh
    fun differsText(old: String?, fresh: String?): Boolean {
        val a = old?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val b = fresh?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return a != b
    }
    return differs(entry.tmdbId, r.tmdbId) ||
        differs(entry.bangumiId, r.bangumiId) ||
        differsText(entry.imdbId, r.imdbId)
}

/**
 * 刮削写回时海报 / 背景图的取值（2.4.1 纯函数）：
 * - 手动锁定（[LibraryEntry.posterLocked] / [LibraryEntry.backdropLocked]）时保留当前值，
 *   即使本次强制重刮拿到了新图片也不覆盖；
 * - 未锁定仍按原有开关与「只填空」语义：新值优先，拿不到保留旧值。
 */
internal fun mergeArtworkUrls(
    entry: LibraryEntry,
    result: ScrapeResult,
    scrapePoster: Boolean,
    scrapeBackdrop: Boolean,
): Pair<String?, String?> {
    val poster = when {
        entry.posterLocked -> entry.posterUrl
        scrapePoster -> result.posterUrl ?: entry.posterUrl
        else -> entry.posterUrl
    }
    val backdrop = when {
        entry.backdropLocked -> entry.backdropUrl
        scrapeBackdrop -> result.backdropUrl ?: entry.backdropUrl
        else -> entry.backdropUrl
    }
    return poster to backdrop
}

/**
 * 单集剧照写回取值（2.4.2 纯函数）：手动锁定 [MediaFile.stillLocked] 时保留当前剧照，
 * 即使本次强制重刮拿到新剧照也不覆盖；未锁定沿用「新值优先、空则保留旧值」。
 */
internal fun mergeEpisodeStillUrl(file: MediaFile, freshStillUrl: String?): String? =
    if (file.stillLocked) file.stillUrl else freshStillUrl ?: file.stillUrl

/**
 * 本地化文本（片名/简介/单集标题/单集简介）的写回规则。
 *
 * - `strict = true`（本次结果是 TMDB 详情）：**严格按当前刮削语言**——新值为空就是空，
 *   绝不回填旧语言文本，否则英文刮削后旧中文简介会残留成中英混排；
 * - `strict = false`（搜索兜底/豆瓣降级）：保持「只填空」语义，没带本地化字段的结果
 *   不能把已有简介清掉。
 *
 * 空白串一律视为「没有」：TMDB 经常用 `""` 表示缺翻译，不能让它盖掉旧值或留在库里。
 */
internal fun mergeLocalizedText(previous: String?, fresh: String?, strict: Boolean): String? {
    val cleanFresh = fresh?.takeIf { it.isNotBlank() }
    return if (strict) cleanFresh else cleanFresh ?: previous
}

/**
 * 季简介合并规则。
 *
 * - `strict = false`：新结果非空才覆盖，否则沿用旧值（与原逻辑一致）；
 * - `strict = true`：本次**成功拉到**的季以新结果为准——TMDB 在该语言下没给就是空着；
 *   请求失败或被季数上限截断的季（不在 [fetchedSeasons] 里）保留旧值，
 *   避免一次网络抖动把整部剧的季简介清空。
 */
internal fun mergeSeasonOverviews(
    previous: Map<Int, String>,
    fresh: Map<Int, String>,
    fetchedSeasons: Set<Int>,
    strict: Boolean,
): Map<Int, String> {
    if (!strict) return fresh.ifEmpty { previous }
    val merged = LinkedHashMap<Int, String>()
    for ((season, text) in previous) {
        if (season !in fetchedSeasons) merged[season] = text
    }
    merged.putAll(fresh)
    return merged
}

/**
 * 条目看起来像动漫（2.4.16，Bangumi 源自动启用判据）。
 *
 * 三条任一成立即可：标题/路径含日文假名（平假名/片假名）；路径或文件名带「动画 / 动漫 /
 * 番剧 / 新番 / Anime」目录或关键词；字幕组式的连续方括号命名（`[组][片名][01]`）。
 * 这是「宁可多查一次 Bangumi，也别漏掉动漫」的宽松判据——Bangumi 只收动画条目，
 * 误判的普通影视在 Bangumi 搜索基本 0 命中，不会覆盖 TMDB 结果。
 */
internal fun looksLikeAnime(entry: LibraryEntry): Boolean {
    val texts = buildList {
        add(entry.rawTitle)
        entry.files.take(8).forEach { add(it.fileName); add(it.path) }
    }
    if (texts.any { s -> s.any { it in '\u3040'..'\u30ff' } }) return true
    if (texts.any { s -> ANIME_KEYWORDS.any { kw -> s.contains(kw, ignoreCase = true) } }) return true
    return texts.any { FANSUB_BRACKET.containsMatchIn(it) }
}

private val ANIME_KEYWORDS = listOf("动画", "动漫", "番剧", "新番", "Anime")

/** 字幕组命名：行首连续两组方括号（`[BeanSub][Shingeki no Kyojin][01]`） */
private val FANSUB_BRACKET = Regex("""^\s*[\[【][^\]】]+[\]】]\s*[\[【][^\]】]+[\]】]""")

/**
 * 动漫条目同时命中 TMDB 与 Bangumi 时的合并（2.4.16）。
 *
 * 中文刮削：Bangumi 的标题 / 简介 / 评分 / 海报 / 分集标题 / 标签优先（它对动漫的
 * 中文文案更准），TMDB 补背景图、演员、系列、TMDB id、单集剧照等它没有的字段；
 * 非中文刮削：保持 TMDB 结果不动（Bangumi 没有英文文案，混进来只会中英混杂）。
 */
internal fun mergeAnimeResults(tmdb: ScrapeResult, bgm: ScrapeResult, zh: Boolean): ScrapeResult {
    if (!zh) return tmdb
    val episodes = LinkedHashMap<String, EpisodeScrape>()
    for (key in tmdb.episodes.keys + bgm.episodes.keys) {
        val t = tmdb.episodes[key]
        val b = bgm.episodes[key]
        episodes[key] = when {
            t == null -> b ?: continue
            b == null -> t
            else -> EpisodeScrape(
                title = b.title?.takeIf { it.isNotBlank() } ?: t.title,
                overview = b.overview?.takeIf { it.isNotBlank() } ?: t.overview,
                stillUrl = t.stillUrl,
                rating = t.rating,
            )
        }
    }
    return bgm.copy(
        title = bgm.title?.takeIf { it.isNotBlank() } ?: tmdb.title,
        originalTitle = bgm.originalTitle?.takeIf { it.isNotBlank() } ?: tmdb.originalTitle,
        year = bgm.year ?: tmdb.year,
        overview = bgm.overview?.takeIf { it.isNotBlank() } ?: tmdb.overview,
        rating = bgm.rating ?: tmdb.rating,
        posterUrl = bgm.posterUrl?.takeIf { it.isNotBlank() } ?: tmdb.posterUrl,
        totalEpisodes = bgm.totalEpisodes ?: tmdb.totalEpisodes,
        tmdbId = tmdb.tmdbId ?: bgm.tmdbId,
        imdbId = tmdb.imdbId ?: bgm.imdbId,
        backdropUrl = tmdb.backdropUrl ?: bgm.backdropUrl,
        genres = bgm.genres.ifEmpty { tmdb.genres },
        tags = bgm.tags.ifEmpty { tmdb.tags },
        cast = tmdb.cast.ifEmpty { bgm.cast },
        runtimeMin = tmdb.runtimeMin ?: bgm.runtimeMin,
        franchise = tmdb.franchise ?: bgm.franchise,
        seasonOverviews = tmdb.seasonOverviews + bgm.seasonOverviews,
        seasonPosters = tmdb.seasonPosters + bgm.seasonPosters,
        seasonEpisodeCounts = tmdb.seasonEpisodeCounts + bgm.seasonEpisodeCounts,
        episodes = episodes,
        fetchedSeasons = tmdb.fetchedSeasons + bgm.fetchedSeasons,
        episodeStillFallback = tmdb.episodeStillFallback ?: bgm.episodeStillFallback,
        source = "Bangumi",
    )
}
