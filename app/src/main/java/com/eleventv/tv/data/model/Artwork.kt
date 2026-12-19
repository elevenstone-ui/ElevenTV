package com.eleventv.tv.data.model

/**
 * 可手动更换并锁定的图片类型（2.4.1）。
 */
enum class ArtworkKind { POSTER, BACKDROP }

/**
 * 一张候选图片。
 *
 * URL 直接复用刮削源的图片地址（TMDB w500 / w1280，或已选的豆瓣海报），
 * 不下载到应用私有目录、不提供上传：只做「覆盖 URL + 锁定」。
 */
data class ArtworkOption(
    val url: String,
    val width: Int? = null,
    val height: Int? = null,
    val language: String? = null,
)

/** TMDB 图片接口一次返回的候选海报 / 背景图（2.4.1）。 */
data class ArtworkImages(
    val posters: List<ArtworkOption> = emptyList(),
    val backdrops: List<ArtworkOption> = emptyList(),
)

/**
 * 详情页「更换图片」弹窗的候选集（2.4.1）。
 *
 * 当前已选图片始终在列表最前；没有 TMDB id 时只含当前图片；
 * [fetchFailed] 区分「拉取候选失败（可重试）」与「确实没有更多候选」。
 */
data class ArtworkCandidates(
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val posterLocked: Boolean = false,
    val backdropLocked: Boolean = false,
    val posters: List<ArtworkOption> = emptyList(),
    val backdrops: List<ArtworkOption> = emptyList(),
    val fetchFailed: Boolean = false,
)

/**
 * 详情页「更换图片」选择后的条目变更（纯函数，2.4.1）：
 * - 传入 http(s) 图片地址：写回对应字段并置锁定，自动刮削 / NFO 导入不再覆盖；
 * - 传入 null / 空白：只解除锁定，保留当前图片，后续自动刮削可再更新它；
 * - 传入非 http(s) 地址：视为异常输入，不修改条目（避免把无效串写进库）。
 */
internal fun applyArtworkChoice(entry: LibraryEntry, kind: ArtworkKind, url: String?): LibraryEntry {
    val clean = url?.trim().orEmpty()
    val valid = clean.startsWith("http://") || clean.startsWith("https://")
    return when (kind) {
        ArtworkKind.POSTER -> when {
            clean.isEmpty() -> entry.copy(posterLocked = false)
            !valid -> entry
            else -> entry.copy(posterUrl = clean, posterLocked = true)
        }
        ArtworkKind.BACKDROP -> when {
            clean.isEmpty() -> entry.copy(backdropLocked = false)
            !valid -> entry
            else -> entry.copy(backdropUrl = clean, backdropLocked = true)
        }
    }
}
