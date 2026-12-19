package com.eleventv.tv.data.scrape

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
    val key = if (kind == ArtworkKind.POSTER) "posters" else "backdrops"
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
    val size = if (kind == ArtworkKind.POSTER) "w500" else "w1280"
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
 * 把当前已选图片补到候选列表最前（2.4.1）。
 *
 * 当前值可能来自豆瓣、NFO 或旧 TMDB 刮削而不在本次图片接口里；不补就会让用户
 * 打开弹窗看不到「当前用的是哪张」。已在列表里则原样返回，不产生重复卡。
 */
internal fun withCurrentArtwork(current: String?, options: List<ArtworkOption>): List<ArtworkOption> {
    val cur = current?.trim().orEmpty()
    if (cur.isEmpty()) return options
    if (options.any { it.url == cur }) return options
    return listOf(ArtworkOption(url = cur)) + options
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
