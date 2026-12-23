package com.eleventv.tv.data.health

import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.scrape.ScrapeFailure
import java.util.Locale

/**
 * 媒体库健康分析（纯函数，2.4.0）。
 *
 * 只读聚合现有信号，不改任何条目、不发网络请求：
 * - 存储降级 / 上次扫描失败 / 扫描失败目录（来自 [ScanHealthRecord]）；
 * - 未刮削（有明确失败原因归 [LibraryHealthKind.SCRAPE_FAILED]，否则 [UNMATCHED]）；
 * - 手动锁定匹配的条目仍可提示缺图等完善项，但不会被当作未匹配/失败（尊重用户选择）；
 * - 缺海报/背景图、总集数或每季集数大于库里实际集数（疑似缺集）、未识别季/集号；
 * - 同名同年份多条（仅供参考，不做自动合并）。
 *
 * 对所有条目的诊断信息一起输出；UI 按严重级别分组展示。
 */
fun analyzeLibraryHealth(
    entries: List<LibraryEntry>,
    scrapeFailures: Map<String, ScrapeFailure>,
    scan: ScanHealthRecord,
    storageFault: Boolean,
): LibraryHealthReport {
    val issues = ArrayList<LibraryHealthIssue>()

    if (storageFault) {
        issues += LibraryHealthIssue(
            kind = LibraryHealthKind.STORAGE_FAULT,
            severity = HealthSeverity.CRITICAL,
            title = "storage",
        )
    }
    if (scan.at > 0L) {
        if (!scan.ok) {
            issues += LibraryHealthIssue(
                kind = LibraryHealthKind.SCAN_FAILED,
                severity = HealthSeverity.CRITICAL,
                title = "scan",
            )
        }
        for (path in scan.failedDirs) {
            issues += LibraryHealthIssue(
                kind = LibraryHealthKind.SCAN_FAILED_DIRS,
                severity = HealthSeverity.CRITICAL,
                title = path,
            )
        }
    }

    // 同名同年份重复候选：仅在标题非空且分组 >1 时给出 INFO 提示（不自动处理）。
    // 2.4.4（审查 #6）：每个条目的重复键只算一次，第二遍按索引复用，避免重复规范化。
    val duplicateGroups = HashMap<String, MutableList<LibraryEntry>>()
    val entryKeys = ArrayList<String?>(entries.size)
    for (entry in entries) {
        val key = duplicateKey(entry)
        entryKeys += key
        if (key != null) duplicateGroups.getOrPut(key) { ArrayList() } += entry
    }

    for (i in entries.indices) {
        val entry = entries[i]
        val title = entry.displayTitle
        if (!entry.scraped && !entry.matchLocked) {
            val failure = scrapeFailures[entry.id]
            if (failure != null) {
                issues += LibraryHealthIssue(
                    kind = LibraryHealthKind.SCRAPE_FAILED,
                    severity = HealthSeverity.CRITICAL,
                    entryId = entry.id,
                    title = title,
                    failureCategory = failure.category,
                )
            } else {
                issues += LibraryHealthIssue(
                    kind = LibraryHealthKind.UNMATCHED,
                    severity = HealthSeverity.CRITICAL,
                    entryId = entry.id,
                    title = title,
                )
            }
        }
        if (entry.matchUnlocked && !entry.matchLocked) {
            issues += LibraryHealthIssue(
                kind = LibraryHealthKind.WAITING_REMATCH,
                severity = HealthSeverity.SUGGESTION,
                entryId = entry.id,
                title = title,
            )
        }
        if (entry.scraped) {
            if (entry.posterUrl.isNullOrBlank()) {
                issues += LibraryHealthIssue(
                    kind = LibraryHealthKind.MISSING_POSTER,
                    severity = HealthSeverity.SUGGESTION,
                    entryId = entry.id,
                    title = title,
                )
            }
            if (entry.backdropUrl.isNullOrBlank()) {
                issues += LibraryHealthIssue(
                    kind = LibraryHealthKind.MISSING_BACKDROP,
                    severity = HealthSeverity.SUGGESTION,
                    entryId = entry.id,
                    title = title,
                )
            }
        }
        if (entry.kind != MediaKind.MOVIE) {
            episodeGapOf(entry)?.let { (expected, actual) ->
                issues += LibraryHealthIssue(
                    kind = LibraryHealthKind.EPISODE_GAP,
                    severity = HealthSeverity.SUGGESTION,
                    entryId = entry.id,
                    title = title,
                    missing = expected - actual,
                    expected = expected,
                    actual = actual,
                )
            }
            val unknown = entry.files.count { !it.seasonKnown || !it.episodeKnown }
            if (unknown > 0) {
                issues += LibraryHealthIssue(
                    kind = LibraryHealthKind.EPISODE_UNKNOWN,
                    severity = HealthSeverity.SUGGESTION,
                    entryId = entry.id,
                    title = title,
                    missing = unknown,
                    actual = unknown,
                )
            }
        }
        val key = entryKeys[i]
        if (key != null) {
            val groupSize = duplicateGroups[key]?.size ?: 1
            if (groupSize > 1) {
                issues += LibraryHealthIssue(
                    kind = LibraryHealthKind.DUPLICATE_CANDIDATE,
                    severity = HealthSeverity.INFO,
                    entryId = entry.id,
                    title = title,
                    missing = groupSize - 1,
                    actual = groupSize,
                )
            }
        }
    }

    issues.sortWith(
        compareBy<LibraryHealthIssue> { it.severity.ordinal }
            .thenBy { it.kind.ordinal }
            .thenBy { it.title.lowercase(Locale.ROOT) }
            .thenBy { it.entryId ?: "" },
    )
    return LibraryHealthReport(totalEntries = entries.size, issues = issues)
}

/** 合并空白用的预编译正则（2.4.4 / 审查 #6：不能每条目重复编译） */
private val WHITESPACE_REGEX = Regex("\\s+")

/** 同名（trim/小写/折叠空白）+ 同年份的保守重复提示键；标题为空不入组。 */
private fun duplicateKey(entry: LibraryEntry): String? {
    val name = WHITESPACE_REGEX.replace(entry.displayTitle.trim().lowercase(Locale.ROOT), " ")
    if (name.isEmpty()) return null
    return "$name|${entry.year ?: 0}"
}

/**
 * 季/集号的无碰撞打包键（2.4.4 / 审查 #6）：高位放季号、低 32 位放集号，
 * 取代 `season * 10_000 + episode`（单季集数 ≥ 10,000 时理论上会与其它季碰撞）。
 */
private fun episodeKey(season: Int, episode: Int): Long =
    (season.toLong() shl 32) or (episode.toLong() and 0xFFFF_FFFFL)

/**
 * 疑似缺集判定：优先按每季官方集数逐季核对（只计库里识别得出的集，避免重复文件虚高），
 * 无每季数据时退回全剧总集数 vs 去重集数。返回 (应有集数, 库内集数) 或 null（无需提示）。
 */
private fun episodeGapOf(entry: LibraryEntry): Pair<Int, Int>? {
    // 2.4.10 审查 P3-11：季/集号未知的文件只计入 EPISODE_UNKNOWN，不再按 0/未知集号算进
    // 「已有集数」（否则可能与真实集号碰撞、凭空多算 1 集而掩盖缺集）。
    val seasonCounts = entry.seasonEpisodeCounts.filterValues { it > 0 }
    if (seasonCounts.isNotEmpty()) {
        val seenBySeason = HashMap<Int, HashSet<Long>>()
        for (f in entry.files) {
            if (!f.seasonKnown || !f.episodeKnown) continue
            seenBySeason.getOrPut(f.seasonNumber) { HashSet() } += episodeKey(f.seasonNumber, f.episodeNumber)
        }
        var expected = 0
        var actual = 0
        for ((season, perSeason) in seasonCounts) {
            expected += perSeason
            actual += minOf(perSeason, seenBySeason[season]?.size ?: 0)
        }
        return if (expected > actual) expected to actual else null
    }
    val total = entry.totalEpisodes ?: 0
    if (total <= 0) return null
    val seen = HashSet<Long>()
    for (f in entry.files) {
        if (!f.seasonKnown || !f.episodeKnown) continue
        seen += episodeKey(f.seasonNumber, f.episodeNumber)
    }
    return if (total > seen.size) total to seen.size else null
}
