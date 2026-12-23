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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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

private val ARTWORK_URL_WHITESPACE = Regex("""\s+""")

/**
 * 规范化 Fanart 候选地址（2.4.5 图片不展示修复）：
 * - 去首尾空白；`//host/path` 补 `https:`；
 * - `http://` 升级为 `https://`：Fanart 素材 CDN（assets.fanart.tv）同时提供两种协议，
 *   但明文 http 在 Android 9+ 默认被 cleartext 策略拦截（targetSdk 36），Coil 会
 *   直接抛 `Cleartext HTTP traffic not permitted` → 候选卡只剩占位底色；
 * - `assets.fanart.tv/...` 缺协议（老数据/第三方响应）补 `https://`；
 * - 接受后才把 URL 解析校验一遍（非法地址返回 null，避免 `AsyncImage` 加载时异常）。
 *
 * 非 Fanart 地址（如 TMDB 相对路径）不在这里处理，由各自解析器负责。
 */
internal fun normalizeFanartUrl(raw: String?): String? {
    var url = raw?.trim().orEmpty()
    if (url.isEmpty()) return null
    if (url.startsWith("//")) url = "https:$url"
    // 仅在 URL 含空白（作者误做成「http://bad host」这种坏地址）时先剔除；正常地址不动原文
    if (url.any(Char::isWhitespace)) url = url.replace(ARTWORK_URL_WHITESPACE, "")
    val lower = url.lowercase(Locale.ROOT)
    when {
        lower.startsWith("http://") -> url = "https://" + url.substring("http://".length)
        lower.startsWith("https://") -> Unit
        lower.startsWith("assets.fanart.tv/") || lower.startsWith("fanart.tv/") -> url = "https://$url"
        else -> return null
    }
    // 校验：必须带主机名且解析器认可（OkHttp 规则与 Coil 一致）
    return url.takeIf { it.toHttpUrlOrNull() != null }
}

/**
 * 合并候选时对「同一张图的不同写法」也去重（2.4.5）。
 *
 * Coil / 网络层对 URL 按原文区分：`http://` 与 `https://`、`//host/x.jpg` 与
 * `https://host/x.jpg` 在用户眼里是同一张候选，同时出现会出现两张一样的卡（其中一张
 * 哪怕规范化过也可能因来源不同重复）。去重键：协议统一为 https（TMDB 反代前缀是
 * 完整 https 地址，不会误伤），主机名小写，其余路径保持原样。
 */
internal fun artworkDedupeKey(url: String): String {
    val trimmed = url.trim()
    if (trimmed.isEmpty()) return ""
    var u = trimmed
    if (u.startsWith("//")) {
        u = "https:$u"
    } else if (u.startsWith("http://", ignoreCase = true)) {
        u = "https://" + u.substring("http://".length)
    }
    val schemeEnd = u.indexOf("://")
    if (schemeEnd < 0) return u
    val prefix = u.substring(0, schemeEnd + 3).lowercase(Locale.ROOT)
    val rest = u.substring(schemeEnd + 3)
    val hostEnd = rest.indexOf('/')
    if (hostEnd < 0) return prefix + rest.lowercase(Locale.ROOT)
    return prefix + rest.substring(0, hostEnd).lowercase(Locale.ROOT) + rest.substring(hostEnd)
}

/**
 * 解析 Fanart `/movies/{id}` 或 `/tv/{id}` 响应中的海报/背景图（2.4.3 纯函数）。
 *
 * 字段映射（2.4.5 修正为 Fanart API 实际字段名）：
 * - 电影：`movieposter` → 海报，`moviebackground` → 背景图；
 * - 剧集：`tvposter` → 海报；背景图取 `showbackground` 与旧 `tvbackground`；
 *   另把 `showthumbs` / `tvthumb`（16:9 横版缩略图）也并入背景图候选——Fanart 不少
 *   剧集没有 showbackground 但有 showthumb，继续丢掉会让背景图页只剩 TMDB 候选或空；
 * - 语言顺序与 TMDB 候选一致（刮削语言 → 无文字/00/xx → 英文 → 其它），
 *   同级按 likes 降序、URL 字典序；同 URL 去重，各最多 [limit] 张；
 * - URL 先经 [normalizeFanartUrl] 规范（http→https、补协议），非法地址丢弃；
 *   `lang` 为 00/xx 等无文字标记时输出 language=null。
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
        listOf("showbackground", "tvbackground", "showthumbs", "tvthumb")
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
            val url = normalizeFanartUrl(o.str("url")) ?: return@mapNotNull null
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
 * Fanart 单集剧照兜底图集（2.4.9）。
 *
 * TMDB 部分剧集（日漫尤甚）的单集没有 still_path，详情页只能用整剧背景图占位。
 * Fanart 的 `tv/{id}` 没有 per-episode 字段，但提供 `seasonthumb`（带 season 的季缩略图）
 * 与 `tvthumb` / `showbackground`（整剧 16:9 横版图）——这里按「点赞最多」挑图：
 * 本季 seasonthumb 优先，没有则用整剧横版图兜底，给缺剧照的单集补一张横版图。
 *
 * [bySeason]：季号 → 该季点赞最多的 seasonthumb；
 * [showWide]：整剧点赞最多的 tvthumb / showbackground。
 */
data class FanartEpisodeFallback(
    val bySeason: Map<Int, String>,
    val showWide: String?,
) {
    /** 取某季的单集兜底图：本季 seasonthumb 优先，没有则回落到整剧横版图。 */
    fun pick(seasonNumber: Int): String? = bySeason[seasonNumber] ?: showWide
}

/**
 * 解析 Fanart `/tv/{id}` 响应为单集剧照兜底图集（2.4.9 纯函数）。
 *
 * 排序规则：**likes 降序优先**（用户指定「用点赞最多的」），同赞时刮削语言优先，
 * 再按 URL 字典序（保证结果稳定可测）。URL 经 [normalizeFanartUrl] 规范化，非法丢弃；
 * `seasonthumb` 的 `season` 非正整数（如 "all"）丢弃。
 */
internal fun parseFanartEpisodeFallback(
    json: JsonObject,
    scrapeLanguage: String = "",
): FanartEpisodeFallback {
    val preferred = preferredLanguagePrefix(scrapeLanguage)
    val bestOrder = compareByDescending<FanartImageFile> { it.likes }
        .thenBy { fanartLanguageRank(it.language, preferred) }
        .thenBy { it.url }
    fun toFile(o: JsonObject): FanartImageFile? {
        val url = normalizeFanartUrl(o.str("url")) ?: return null
        return FanartImageFile(
            url = url,
            language = o.str("lang")?.trim()?.takeIf { it.isNotEmpty() },
            likes = o.int("likes") ?: 0,
        )
    }
    val bySeason = LinkedHashMap<Int, FanartImageFile>()
    for (el in json.arr("seasonthumb").orEmpty()) {
        val o = el.obj() ?: continue
        val season = o.int("season") ?: continue
        if (season <= 0) continue
        val file = toFile(o) ?: continue
        val cur = bySeason[season]
        if (cur == null || bestOrder.compare(file, cur) < 0) bySeason[season] = file
    }
    val show = listOf("tvthumb", "showbackground").flatMap { key ->
        json.arr(key).orEmpty().mapNotNull { it.obj()?.let(::toFile) }
    }.minWithOrNull(bestOrder)
    return FanartEpisodeFallback(
        bySeason = bySeason.mapValues { it.value.url },
        showWide = show?.url,
    )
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
    val seenUrls = HashSet<String>(primary.size + extra.size)
    val seenKeys = HashSet<String>(primary.size + extra.size)
    val out = ArrayList<ArtworkOption>(primary.size + extra.size)
    fun add(o: ArtworkOption) {
        // 原文完全相同 → 去重；同一张图的 http/https、主机名大小写写法 → 也去重
        // （见 [artworkDedupeKey]），避免弹窗里出现两张一样的候选卡。
        val key = artworkDedupeKey(o.url)
        if (!seenUrls.add(o.url)) return
        if (key.isNotEmpty() && !seenKeys.add(key)) return
        out += o
    }
    for (o in primary) add(o)
    for (o in extra) add(o)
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
    // 2.4.10 审查 P3-15：按 artworkDedupeKey 判重，http:// 与 https:// 写法不同但同一张图
    // 不再各占一张卡；命中时优先保留列表里已有候选的完整元数据
    val curKey = artworkDedupeKey(cur)
    val existing = options.firstOrNull { it.url == cur }
        ?: options.firstOrNull { artworkDedupeKey(it.url) == curKey }
    val rest = options.filterNot { o ->
        o === existing || o.url == cur || (curKey.isNotEmpty() && artworkDedupeKey(o.url) == curKey)
    }
    return listOf(existing ?: ArtworkOption(url = cur)) + rest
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
