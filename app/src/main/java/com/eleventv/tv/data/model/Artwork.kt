package com.eleventv.tv.data.model

/**
 * 可手动更换并锁定的图片类型（2.4.1）。
 */
enum class ArtworkKind { POSTER, BACKDROP, EPISODE_STILL }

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

/** 单集剧照候选（2.4.2）：同一套「候选 + 当前值 + 锁定」语义，但归属单个 [MediaFile]。 */
data class StillCandidates(
    val currentUrl: String? = null,
    val locked: Boolean = false,
    val options: List<ArtworkOption> = emptyList(),
    val fetchFailed: Boolean = false,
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
        // 单集剧照走 [applyEpisodeStillChoice]（需 fileId），这里不处理
        ArtworkKind.EPISODE_STILL -> entry
    }
}

/**
 * 单集剧照选择（纯函数，2.4.2）：非空 http(s) 地址写回对应文件并置 [MediaFile.stillLocked]；
 * 空白只清锁保留当前剧照；非法地址或不存在的文件不改动条目。
 */
internal fun applyEpisodeStillChoice(entry: LibraryEntry, fileId: String, url: String?): LibraryEntry {
    val clean = url?.trim().orEmpty()
    val valid = clean.startsWith("http://") || clean.startsWith("https://")
    if (clean.isNotEmpty() && !valid) return entry
    if (entry.files.none { it.id == fileId }) return entry
    var changed = false
    val files = entry.files.map { f ->
        if (f.id != fileId) return@map f
        val next = if (clean.isEmpty()) {
            f.copy(stillLocked = false)
        } else {
            f.copy(stillUrl = clean, stillLocked = true)
        }
        if (next != f) changed = true
        next
    }
    return if (changed) entry.copy(files = files) else entry
}

/**
 * 系列封面选择（纯函数，2.4.2）：把同一系列（[LibraryEntry.franchise] trim 后与
 * [franchiseName] 相同）的**所有电影条目**同步成选定封面并锁定，任一条目重扫/删除仍有
 * 其它条目持有；url 为空白时清空封面并解锁，回到「系列内最近添加有海报者」默认；
 * 非法地址不修改。返回 id → 更新后条目（无变化返回空表）。
 */
internal fun applyFranchisePosterChoice(
    entries: List<LibraryEntry>,
    franchiseName: String,
    url: String?,
): Map<String, LibraryEntry> {
    val clean = url?.trim().orEmpty()
    val valid = clean.startsWith("http://") || clean.startsWith("https://")
    if (clean.isNotEmpty() && !valid) return emptyMap()
    val target = franchiseName.trim()
    if (target.isEmpty()) return emptyMap()
    val out = LinkedHashMap<String, LibraryEntry>()
    for (entry in entries) {
        if (entry.kind != MediaKind.MOVIE || entry.franchise?.trim() != target) continue
        val next = if (clean.isEmpty()) {
            entry.copy(franchisePosterUrl = null, franchisePosterLocked = false)
        } else {
            entry.copy(franchisePosterUrl = clean, franchisePosterLocked = true)
        }
        if (next != entry) out[entry.id] = next
    }
    return out
}

/**
 * 清掉条目上所有手动图片锁（海报 / 背景图 / 全部单集剧照 / 系列封面），保留海报、背景图与
 * 单集剧照的当前 URL（2.4.2）。用于换作品（重新匹配、解除匹配锁定）与「解除匹配」回到自动
 * 刮削：旧作品的手选图不再适用。
 *
 * 2.4.10 审查 P2-1：系列封面属于「作品所属系列」的图片，换作品后旧系列的封面 URL 与锁
 * 一并清掉，否则重新匹配到另一个系列时旧封面会被当成新系列的锁定封面沿用（跨系列串图）。
 */
internal fun LibraryEntry.clearArtworkLocks(): LibraryEntry {
    val stillLocked = files.any { it.stillLocked }
    val franchiseDirty = franchisePosterLocked || franchisePosterUrl != null
    if (!posterLocked && !backdropLocked && !stillLocked && !franchiseDirty) return this
    return copy(
        posterLocked = false,
        backdropLocked = false,
        franchisePosterUrl = null,
        franchisePosterLocked = false,
        files = if (stillLocked) files.map { if (it.stillLocked) it.copy(stillLocked = false) else it } else files,
    )
}


/**
 * 清空自动刮削结果（2.4.19 纯函数），用于「清空刮削数据」。
 *
 * - 手动锁定匹配（[LibraryEntry.matchLocked]）的条目整条原样保留：用户亲手纠正的匹配
 *   不能被一次清空抹掉；
 * - 其余条目清掉自动刮削写入的元数据，但**保留用户手动锁定的图片**（海报 / 背景图 /
 *   单集剧照 / 系列封面）及其锁标记——手动图片锁是用户明确的选择，不该被「清空刮削」
 *   顺手清掉。锁在但 URL 为空的脏数据按未锁定处理（清锁）；
 * - 系列封面被锁定时连同 `franchise` 系列名一起保留：否则下次刮削会把「系列从无到有」
 *   当成换系列，反过来把刚保留的锁定封面清掉（锁定失去意义）；
 * - 未锁定的图片 URL、身份字段、系列归属等仍按原语义清空。
 */
internal fun LibraryEntry.clearedScrapeKeepingManualArtwork(): LibraryEntry {
    if (matchLocked) return this
    val keepPoster = posterLocked && !posterUrl.isNullOrBlank()
    val keepBackdrop = backdropLocked && !backdropUrl.isNullOrBlank()
    val keepFranchise = franchisePosterLocked && !franchisePosterUrl.isNullOrBlank()
    return copy(
        title = null,
        originalTitle = null,
        overview = null,
        rating = null,
        posterUrl = if (keepPoster) posterUrl else null,
        backdropUrl = if (keepBackdrop) backdropUrl else null,
        genres = emptyList(),
        tags = emptyList(),
        cast = emptyList(),
        seasonOverviews = emptyMap(),
        seasonPosters = emptyMap(),
        files = files.map { f ->
            val keepStill = f.stillLocked && !f.stillUrl.isNullOrBlank()
            f.copy(
                episodeTitle = null,
                episodeOverview = null,
                stillUrl = if (keepStill) f.stillUrl else null,
                stillLocked = keepStill,
                rating = null,
            )
        },
        scrapedAt = 0L,
        scrapeSource = null,
        nfoImported = false,
        matchUnlocked = false,
        posterLocked = keepPoster,
        backdropLocked = keepBackdrop,
        franchisePosterUrl = if (keepFranchise) franchisePosterUrl else null,
        franchisePosterLocked = keepFranchise,
        tmdbId = null,
        imdbId = null,
        doubanId = null,
        bangumiId = null,
        franchise = if (keepFranchise) franchise else null,
        totalEpisodes = null,
        seasonEpisodeCounts = emptyMap(),
        runtimeMin = null,
    )
}
