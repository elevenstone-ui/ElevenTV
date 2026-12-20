package com.eleventv.tv.data.scrape

import com.eleventv.tv.data.model.ArtworkImages
import com.eleventv.tv.data.model.ArtworkKind
import com.eleventv.tv.data.model.ArtworkOption
import com.eleventv.tv.data.scrape.Http.arr
import com.eleventv.tv.data.scrape.Http.dbl
import com.eleventv.tv.data.scrape.Http.int
import com.eleventv.tv.data.scrape.Http.obj
import com.eleventv.tv.data.scrape.Http.str
import kotlinx.serialization.json.JsonObject
import java.util.Locale

/** 单个类型最多展示多少张候选（2.4.1）：24 张在电视弹窗里够挑，也不至于拉整页几百张。 */
internal const val MAX_ARTWORK_OPTIONS = 24

/** TMDB `/images` 数组条目（排序与去重前）。 */
internal data class ArtworkImageFile(
    val path: String,
    val width: Int?,
    val height: Int?,
    val language: String?,
    val voteAverage: Double,
    val voteCount: Int,
)

/**
 * 解析 TMDB `/movie/{id}/images` 或 `/tv/{id}/images` 响应（2.4.1）。
 *
 * 输出只保留 `file_path` 非空的条目；排序规则见 [orderArtworkImages]。
 */
internal fun parseArtworkImages(
    json: JsonObject,
    kind: ArtworkKind,
    scrapeLanguage: String,
    limit: Int = MAX_ARTWORK_OPTIONS,
): List<ArtworkOption> {
    val key = when (kind) {
        ArtworkKind.POSTER -> "posters"
        ArtworkKind.BACKDROP -> "backdrops"
        ArtworkKind.EPISODE_STILL -> "stills"
    }
    val files = json.arr(key).orEmpty().mapNotNull { el ->
        val o = el.obj() ?: return@mapNotNull null
        val path = o.str("file_path")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        ArtworkImageFile(
            path = path,
            width = o.int("width"),
            height = o.int("height"),
            language = o.str("iso_639_1")?.takeIf { it.isNotBlank() },
            voteAverage = o.dbl("vote_average") ?: 0.0,
            voteCount = o.int("vote_count") ?: 0,
        )
    }
    return orderArtworkImages(files, kind, scrapeLanguage, limit)
}

/**
 * 候选排序 + 去重 + 截断（2.4.1 纯函数）。
 *
 * 顺序：刮削语言匹配 → 无文字（textless）→ 英文 → 其它语种；同级按评分、票数、
 * 宽度降序，路径字典序兜底（保证结果稳定可测）。同路径只留排序最靠前的一张。
 * URL 档位：海报 w500、背景图 w1280（与刮削写回一致，列表卡另有 w342 收敛）。
 */
internal fun orderArtworkImages(
    files: List<ArtworkImageFile>,
    kind: ArtworkKind,
    scrapeLanguage: String,
    limit: Int = MAX_ARTWORK_OPTIONS,
): List<ArtworkOption> {
    if (limit <= 0) return emptyList()
    val preferred = preferredLanguagePrefix(scrapeLanguage)
    val size = when (kind) {
        ArtworkKind.POSTER -> "w500"
        ArtworkKind.BACKDROP -> "w1280"
        ArtworkKind.EPISODE_STILL -> "w780"
    }
    return files
        .filter { it.path.isNotBlank() }
        .sortedWith(
            compareBy<ArtworkImageFile> { languageRank(it.language, preferred) }
                .thenByDescending { it.voteAverage }
                .thenByDescending { it.voteCount }
                .thenByDescending { it.width ?: 0 }
                .thenBy { it.path },
        )
        .distinctBy { it.path }
        .take(limit)
        .map { f ->
            val path = if (f.path.startsWith("/")) f.path else "/${f.path}"
            ArtworkOption(
                url = "$IMAGE_BASE/$size$path",
                width = f.width,
                height = f.height,
                language = f.language,
            )
        }
}

/**
 * 解析 TMDB `/collection/{id}` 详情为系列封面候选（2.4.2 纯函数）。
 *
 * 顺序：系列自带 `poster_path` 第一，随后按 `parts` 顺序取各部电影的海报（同路径去重，
 * 最多 [limit] 张）；海报 w500。`backdrop_path` 一并解析为背景图 w1280（当前 UI 只展示
 * 封面，保留给后续系列详情头图使用）。
 */
internal fun parseCollectionArtwork(
    json: JsonObject,
    limit: Int = MAX_ARTWORK_OPTIONS,
): ArtworkImages {
    val posters = LinkedHashSet<String>()
    json.str("poster_path")?.takeIf { it.isNotBlank() }?.let { posters += it }
    json.arr("parts").orEmpty().forEach { part ->
        part.obj()?.str("poster_path")?.takeIf { it.isNotBlank() }?.let { posters += it }
    }
    val posterOptions = posters.take(limit).map { path ->
        val normalized = if (path.startsWith("/")) path else "/$path"
        ArtworkOption(url = "$IMAGE_BASE/w500$normalized")
    }
    val backdrops = json.str("backdrop_path")?.takeIf { it.isNotBlank() }?.let {
        val normalized = if (it.startsWith("/")) it else "/$it"
        listOf(ArtworkOption(url = "$IMAGE_BASE/w1280$normalized"))
    }.orEmpty()
    return ArtworkImages(posters = posterOptions, backdrops = backdrops)
}

/** Fanart 条目（排序前）：比 TMDB 多一个 likes，无尺寸/评分字段（2.4.3）。 */
internal data class FanartImageFile(
    val url: String,
    val language: String?,
    val likes: Int,
)

/**
 * 解析 Fanart `/movies/{id}` 或 `/tv/{id}` 响应中的海报/背景图（2.4.3 纯函数）。
 *
 * - 电影：`movieposter` → 海报，`moviebackground` → 背景图；
 * - 剧集：`tvposter` → 海报，`showbackground` 与旧 `tvbackground` 均收集 → 背景图；
 * - 语言顺序与 TMDB 候选一致（刮削语言 → 无文字/00/xx → 英文 → 其它），
 *   同级按 likes 降序、URL 字典序；同 URL 去重，各最多 [limit] 张；
 * - 只接受 http(s) URL；`lang` 为 00/xx 等无文字标记时输出 language=null。
 */
internal fun parseFanartArtwork(
    json: JsonObject,
    isMovie: Boolean,
    scrapeLanguage: String,
    limit: Int = MAX_ARTWORK_OPTIONS,
): ArtworkImages {
    val posterKeys = if (isMovie) listOf("movieposter") else listOf("tvposter")
    val backdropKeys = if (isMovie) {
        listOf("moviebackground")
    } else {
        listOf("showbackground", "tvbackground")
    }
    return ArtworkImages(
        posters = fanartOptions(json, posterKeys, scrapeLanguage, limit),
        backdrops = fanartOptions(json, backdropKeys, scrapeLanguage, limit),
    )
}

private fun fanartOptions(
    json: JsonObject,
    keys: List<String>,
    scrapeLanguage: String,
    limit: Int,
): List<ArtworkOption> {
    if (limit <= 0) return emptyList()
    val preferred = preferredLanguagePrefix(scrapeLanguage)
    val files = keys.flatMap { key ->
        json.arr(key).orEmpty().mapNotNull { el ->
            val o = el.obj() ?: return@mapNotNull null
            val url = o.str("url")?.trim()
                ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                ?: return@mapNotNull null
            FanartImageFile(
                url = url,
                language = o.str("lang")?.trim()?.takeIf { it.isNotEmpty() },
                likes = o.int("likes") ?: 0,
            )
        }
    }
    return files
        .sortedWith(
            compareBy<FanartImageFile> { fanartLanguageRank(it.language, preferred) }
                .thenByDescending { it.likes }
                .thenBy { it.url },
        )
        .distinctBy { it.url }
        .take(limit)
        .map { f ->
            ArtworkOption(
                url = f.url,
                language = f.language?.takeUnless(::isTextlessLanguage),
            )
        }
}

/**
 * 合并两个来源的候选（2.4.3 纯函数）：主来源（TMDB）在前，补充来源（Fanart）在后，
 * 按 URL 去重且不截断总数（各源已各自限制上限，合并后 Fanart 候选不会因 TMDB 满额被挤掉）。
 */
internal fun mergeArtworkOptions(
    primary: List<ArtworkOption>,
    extra: List<ArtworkOption>,
): List<ArtworkOption> {
    if (extra.isEmpty()) return primary
    if (primary.isEmpty()) return extra.distinctBy { it.url }
    val seen = HashSet<String>(primary.size + extra.size)
    val out = ArrayList<ArtworkOption>(primary.size + extra.size)
    for (o in primary) if (seen.add(o.url)) out += o
    for (o in extra) if (seen.add(o.url)) out += o
    return out
}

private fun isTextlessLanguage(language: String): Boolean {
    val l = language.trim().lowercase(Locale.ROOT)
    return l.isEmpty() || l == "00" || l == "xx" || l == "textless"
}

private fun fanartLanguageRank(language: String?, preferred: String): Int {
    val lang = language?.trim().orEmpty()
    return when {
        isTextlessLanguage(lang) -> 1
        preferred.isNotEmpty() && lang.startsWith(preferred, ignoreCase = true) -> 0
        lang.equals("en", ignoreCase = true) -> 2
        else -> 3
    }
}

/**
 * 把当前已选图片始终排到候选列表最前且不重复（2.4.1 / 2.4.2）。
 *
 * 当前值可能来自豆瓣、NFO 或旧 TMDB 刮削而不在本次图片接口里；不补就会让用户
 * 打开弹窗看不到「当前用的是哪张」。已在列表里则挪到最前（保留原尺寸/语言元数据），
 * 不在则补一张只有 URL 的卡，其它候选顺序不变。
 */
internal fun withCurrentArtwork(current: String?, options: List<ArtworkOption>): List<ArtworkOption> {
    val cur = current?.trim().orEmpty()
    if (cur.isEmpty()) return options
    val existing = options.firstOrNull { it.url == cur }
    return listOf(existing ?: ArtworkOption(url = cur)) + options.filterNot { it.url == cur }
}

private fun preferredLanguagePrefix(code: String): String = when {
    code.startsWith("zh", ignoreCase = true) -> "zh"
    code.startsWith("en", ignoreCase = true) -> "en"
    code.length >= 2 -> code.substring(0, 2).lowercase(Locale.ROOT)
    else -> ""
}

private fun languageRank(language: String?, preferred: String): Int = when {
    language.isNullOrBlank() -> 1
    preferred.isNotEmpty() && language.startsWith(preferred, ignoreCase = true) -> 0
    language.equals("en", ignoreCase = true) -> 2
    else -> 3
}
