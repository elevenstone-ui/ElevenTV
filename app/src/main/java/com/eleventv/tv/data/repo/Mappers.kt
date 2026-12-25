package com.eleventv.tv.data.repo

import com.eleventv.tv.data.model.ImageSet
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.MetaItem
import com.eleventv.tv.data.model.PlaybackHint
import com.eleventv.tv.data.model.PlaybackRecord
import com.eleventv.tv.data.model.PosterBadge
import com.eleventv.tv.data.model.RemoteImage
import com.eleventv.tv.data.model.TitleSummary
import com.eleventv.tv.data.model.episodeSpan
import com.eleventv.tv.data.scan.FilenameParser

/**
 * 本地实体 → 契约结构。
 *
 * 页面统一用 [TitleSummary] 渲染，不直接碰 [LibraryEntry]，
 * 这样以后换成真服务端下发数据时，UI 一行都不用改。
 */
fun LibraryEntry.toSummary(record: PlaybackRecord? = null): TitleSummary {
    val progressValue = record?.takeIf { it.positionMs > 0 }?.progress
    val currentFile = record?.let { rec -> files.firstOrNull { it.id == rec.fileId } }

    return TitleSummary(
        id = id,
        title = displayTitle,
        meta = subtitleMeta(),
        images = ImageSet(
            poster = posterUrl?.let { RemoteImage(it, 500, 750) },
            backdrop = backdropUrl?.let { RemoteImage(it, 1280, 720) },
        ),
        rating = rating,
        badges = badgeList(),
        progress = progressValue,
        kind = kind,
        // 筛选排序要用的三样，2.2.2 起一并透传：海报墙不该为了「按年份筛」再去反查实体
        year = year,
        addedAt = addedAt,
        genres = genres,
        // 口径与 PlaybackRecord.watched 一致（进度 ≥90% 或文件进过看过集合），
        // 不要在这里另写一套阈值，否则海报角标和「继续观看」行会打架
        watched = record?.watched == true,
        playback = record?.let {
            PlaybackHint(
                episodeId = it.fileId,
                season = currentFile?.seasonNumber,
                episode = currentFile?.episodeNumber,
                positionMs = it.positionMs,
                durationMs = it.durationMs,
            )
        },
    )
}

/**
 * 续播目标文件：上次看的那一集（[record.fileId]）；没有记录就取正片/第一集。
 *
 * 详情页的「继续播放」按钮与首页「继续播放」行的直连起播共用这条口径：
 * 首页不再进详情页，直接按这里的逻辑解析出目标文件起播，两者行为一致。
 */
fun LibraryEntry.continueFileFor(record: PlaybackRecord?): MediaFile? =
    record?.let { rec -> files.firstOrNull { it.id == rec.fileId } }
        ?: primaryFile
        ?: files.firstOrNull()

/**
 * 电影副标题给「年份 + 分钟」，剧集给「季集信息」。
 *
 * 只产出**语义项**（[MetaItem]），不拼任何语言的文案——拼法（「166 分钟」/「166 min」、
 * 「共 2 季」/「2 seasons」）由 UI 层按资源决定。2.2.8 之前这里直接返回中文 `String`，
 * 切英文界面后海报卡副标题仍是「2024 · 166 分钟」。
 *
 * 用 [LibraryEntry.kind] 而不是 effectiveKind：形态由扫描决定。
 */
private fun LibraryEntry.subtitleMeta(): List<MetaItem> {
    if (kind == MediaKind.MOVIE) {
        return buildList {
            year?.let { add(MetaItem.Text(it.toString())) }
            runtimeMin?.let { add(MetaItem.Minutes(it)) }
            add(MetaItem.Kind(MediaKind.MOVIE))
        }
    }
    // 2.4.18：第 0 季是特别篇，不算进「共 N 季」「第 N 季」和集数；只剩特别篇时退回集数
    val regularSeasons = seasons.filter { it > 0 }
    // 2.4.19：一文件多集按覆盖的集数累加，不是文件个数
    val regularEpisodes = files.filter { it.seasonNumber > 0 }.sumOf { it.episodeSpan }
    return when {
        // 只剩特别篇时用 Season(0) 表示，卡片按「特别篇 · N 集」显示
        regularSeasons.isEmpty() -> listOf(
            MetaItem.Season(0),
            MetaItem.Episodes(files.sumOf { it.episodeSpan }),
        )
        regularSeasons.size > 1 -> listOf(
            MetaItem.Seasons(regularSeasons.size),
            MetaItem.Episodes(regularEpisodes),
        )
        // 只下了最新一季（比如只有第 3 季）时，写死「第 1 季」是错的
        else -> listOf(
            MetaItem.Season(regularSeasons.first()),
            MetaItem.Episodes(regularEpisodes),
        )
    }
}

/**
 * 海报左上角角标：分辨率 + 动态范围，两者都有就并排显示。
 *
 * 动态范围取所有文件里最好的那个（DV > HDR10+ > HDR10 > HDR）：同一部剧各集基本同规格，
 * 取最大值不会误导，也不会因为 S1 是 SDR、S2 是 HDR 就一个角标都不给。
 * 具体画成什么（矢量标识还是文字）由卡片决定，这里只给语义。
 *
 * ## 为什么要缓存（2.2.9，P1-6）
 *
 * 这个函数对**每个文件**跑 [FilenameParser.dynamicRangeOf] / [FilenameParser.qualityOf]
 * 的正则。而 `homeRows` 是 `remember(library, playback)` 算出来的：播放中
 * `saveProgress` 每 15 秒更新一次 `_playback`，于是整个首页（数百条 × 每部若干集）
 * 每 15 秒把所有正则重跑一遍，滚动时还会与重组叠加。
 *
 * 缓存 key 由「条目标识 + 真正影响结果的那几样东西」派生（文件名集合、文件数、
 * quality、tags、形态），所以**文件一有变化（增删集、改名、刮削补 quality）立刻失效**，
 * 不依赖 `LibraryEntry` 的序列化结构——老 JSON 兼容性一点都不用动，
 * 也不用给实体加持久化字段（那才是真正的行为变更）。
 * 命中时只是一次 map 查找，代价可以忽略；结果 List 只读，共享安全。
 */
private fun LibraryEntry.badgeList(): List<PosterBadge> {
    val key = badgeKey()
    badgeCache[key]?.let { return it }
    val computed = computeBadgeList()
    // 条数上限只是防「长期运行 + 反复重建库」把 map 撑大：一旦超了就整表丢掉重来，
    // 反正下一轮会按需重算，正确性不受影响
    if (badgeCache.size >= BADGE_CACHE_MAX) badgeCache.clear()
    badgeCache[key] = computed
    return computed
}

/**
 * 缓存 key。
 *
 * `fileSig` 只串「文件名 + quality」而不是整份 `MediaFile`：角标只由这两者
 * （加 tags / 形态）决定，而 `MediaFile` 里还有 durationMs、episodeTitle 之类
 * 与角标无关、却会被播放与刮削反复改写的字段——把它们算进 key 等于让缓存永远不命中。
 * `String.hashCode()` 在 Java 里是缓存的，这里不会产生新的字符串分配。
 */
private fun LibraryEntry.badgeKey(): BadgeKey {
    var fileSig = 0
    for (f in files) {
        fileSig = fileSig * 31 + f.fileName.hashCode()
        fileSig = fileSig * 31 + (f.quality?.hashCode() ?: 0)
    }
    return BadgeKey(id, files.size, fileSig, tags.hashCode(), effectiveKind)
}

private data class BadgeKey(
    val id: String,
    val fileCount: Int,
    val fileSig: Int,
    val tagSig: Int,
    val kind: MediaKind,
)

/** 角标缓存：进程内共享，key 见 [badgeKey] */
private val badgeCache = java.util.concurrent.ConcurrentHashMap<BadgeKey, List<PosterBadge>>()

/** 缓存条数上限：超过就整表清空（见 [badgeList]） */
private const val BADGE_CACHE_MAX = 4096

private fun LibraryEntry.computeBadgeList(): List<PosterBadge> = buildList {
    val quality = files.mapNotNull { it.quality ?: FilenameParser.qualityOf(it.fileName) }
    if (quality.any { it == "4K" }) add(PosterBadge.UHD)

    val dynamic = files.mapNotNull { FilenameParser.dynamicRangeOf(it.fileName) }
        .minByOrNull { DYNAMIC_PRIORITY.indexOf(it).takeIf { i -> i >= 0 } ?: DYNAMIC_PRIORITY.size }
        ?: tags.firstOrNull { it.contains("HDR", ignoreCase = true) }?.let { "HDR" }

    when (dynamic) {
        "DV" -> add(PosterBadge.DOLBY_VISION)
        null -> Unit
        else -> add(PosterBadge.HDR)
    }

    // 动漫角标只在没有任何技术角标时出现：两个角标已经占满 120dp 的卡宽
    if (isEmpty() && effectiveKind == MediaKind.ANIME) add(PosterBadge.ANIME)
}

/** 动态范围优先级，越靠前越好 */
private val DYNAMIC_PRIORITY = listOf("DV", "HDR10+", "HDR10", "HDR")

/**
 * 纯集号角标（不含单集标题）：单季 `E3`，多季 `S2E3`。
 *
 * 播放页顶栏第一行已经把单集标题并排在剧名后面，第二行再走 [episodeLabel]
 * 会带出「E3 · 单集标题」，单集标题显示两遍。第二行只保留集号即可。
 * 集号格式与 [episodeLabel] 完全一致（`S${seasonNumber}E${episodeNumber}` 紧凑）。
 */
fun MediaFile.episodeNumberLabel(specialLabel: String): String {
    val range = episodeTo?.takeIf { it > episodeNumber }?.let { "-$it" }.orEmpty()
    return when {
        // 0 号是特别篇（specials）：不写 "E0"，写调用方传入的本地化「特别篇」文案
        // （英文 Special / 繁中 特別篇，来自资源 detail_special），多季时带季前缀。
        episodeNumber == 0 -> if (seasonNumber > 1) "S$seasonNumber $specialLabel" else specialLabel
        // 2.4.18：第 0 季（S00E01 这类）用 SP 前缀，和 episodeLabel 口径一致
        seasonNumber == 0 -> "SP$episodeNumber$range"
        else -> if (seasonNumber > 1) "S${seasonNumber}E$episodeNumber$range" else "E$episodeNumber$range"
    }
}

/**
 * 单集 → 选集卡片标题。
 *
 * 电影必须传 `isMovie = true`：`MediaFile` 的季/集号默认是 1，不传就会给电影
 * 打出「E1」这种集号角标（用户反馈过「电影怎么变成第 1 集了」）。
 */
fun MediaFile.episodeLabel(isMovie: Boolean = false): String {
    if (isMovie) return episodeTitle?.takeIf { it.isNotBlank() } ?: ""
    // 2.4.19：一文件多集写成范围（E1-2 / S1E1-2 / SP1-2）
    val range = episodeTo?.takeIf { it > episodeNumber }?.let { "-$it" }.orEmpty()
    val number = when {
        // 特别篇：紧凑写法 Sp（多季带季前缀），配单集标题
        episodeNumber == 0 -> if (seasonNumber > 1) "S${seasonNumber}Sp" else "Sp"
        // 2.4.18：第 0 季是特别篇（S00E01 这类），写成 SP1 而不是 E1，避免和正片混淆
        seasonNumber == 0 -> "SP$episodeNumber$range"
        seasonNumber > 1 -> "S${seasonNumber}E$episodeNumber$range"
        else -> "E$episodeNumber$range"
    }
    val title = episodeTitle?.takeIf { it.isNotBlank() }
    return if (title != null) "$number · $title" else number
}
