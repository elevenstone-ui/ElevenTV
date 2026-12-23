package com.eleventv.tv.data.health

import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.scrape.ScrapeFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 媒体库健康中心分析器纯逻辑单测（2.4.0）。 */
class LibraryHealthTest {

    private fun file(
        id: String,
        season: Int = 1,
        episode: Int = 1,
        seasonKnown: Boolean = true,
        episodeKnown: Boolean = true,
    ) = MediaFile(
        id = id,
        serverId = "srv",
        share = "/media",
        path = "TV/show/S${season}E${episode}.mkv",
        fileName = "S${season}E${episode}.mkv",
        seasonNumber = season,
        episodeNumber = episode,
        seasonKnown = seasonKnown,
        episodeKnown = episodeKnown,
    )

    private fun entry(
        id: String,
        title: String,
        kind: MediaKind = MediaKind.MOVIE,
        scraped: Boolean = true,
        poster: String? = "p.jpg",
        backdrop: String? = "b.jpg",
        year: Int? = 2020,
        files: List<MediaFile> = listOf(file("$id-f")),
        totalEpisodes: Int? = null,
        seasonCounts: Map<Int, Int> = emptyMap(),
        matchLocked: Boolean = false,
        matchUnlocked: Boolean = false,
    ) = LibraryEntry(
        id = id,
        kind = kind,
        rawTitle = title,
        year = year,
        files = files,
        title = if (scraped) title else null,
        posterUrl = if (scraped) poster else null,
        backdropUrl = if (scraped) backdrop else null,
        scrapedAt = if (scraped) 1_000L else 0L,
        totalEpisodes = totalEpisodes,
        seasonEpisodeCounts = seasonCounts,
        matchLocked = matchLocked,
        matchUnlocked = matchUnlocked,
    )

    private val cleanScan = ScanHealthRecord(at = 1_000L, ok = true, entryCount = 1)

    @Test
    fun `健康条目无任何问题`() {
        val report = analyzeLibraryHealth(
            entries = listOf(entry("1", "Healthy Movie")),
            scrapeFailures = emptyMap(),
            scan = cleanScan,
            storageFault = false,
        )
        assertEquals(1, report.totalEntries)
        assertTrue("不应有问题，实际: ${report.issues}", report.isHealthy)
        assertEquals(0, report.criticalCount)
    }

    @Test
    fun `未匹配与刮削失败分类且手动锁定不报未匹配`() {
        val entries = listOf(
            entry("u1", "No Match", scraped = false),
            entry("u2", "Network Fail", scraped = false),
            entry("u3", "Locked No Scrape", scraped = false, matchLocked = true),
        )
        val failures = mapOf(
            "u2" to ScrapeFailure.RequestFailed(null),
        )
        val report = analyzeLibraryHealth(entries, failures, cleanScan, storageFault = false)
        val unmatched = report.issues.filter { it.kind == LibraryHealthKind.UNMATCHED }
        assertEquals(listOf("u1"), unmatched.map { it.entryId })
        val failed = report.issues.filter { it.kind == LibraryHealthKind.SCRAPE_FAILED }
        assertEquals(listOf("u2"), failed.map { it.entryId })
        assertEquals(com.eleventv.tv.data.scrape.FailureCategory.NETWORK, failed.single().failureCategory)
        assertTrue("全部为严重问题", report.issues.all { it.severity == HealthSeverity.CRITICAL })
        // 未刮削的条目不重复报缺海报/缺背景（避免同一问题刷两屏）
        assertTrue(report.issues.none { it.kind == LibraryHealthKind.MISSING_POSTER })
    }

    @Test
    fun `已刮削条目缺海报缺背景与等待重新匹配`() {
        val entries = listOf(
            entry("a", "Missing Art", poster = null, backdrop = null),
            entry("b", "Waiting Rematch", matchUnlocked = true),
        )
        val report = analyzeLibraryHealth(entries, emptyMap(), cleanScan, false)
        val kinds = report.issues.map { it.kind }
        assertTrue(LibraryHealthKind.MISSING_POSTER in kinds)
        assertTrue(LibraryHealthKind.MISSING_BACKDROP in kinds)
        assertTrue(LibraryHealthKind.WAITING_REMATCH in kinds)
        assertTrue(report.issues.all { it.severity == HealthSeverity.SUGGESTION })
    }

    @Test
    fun `疑似缺集按每季集数核对且封顶不虚报`() {
        // 两季各 3 集，库里 S1 只有 2 集、S2 有 3 集（重复文件不虚高）→ 应有 6 实有 5
        val files = listOf(
            file("a1", 1, 1), file("a2", 1, 2), file("a2dup", 1, 2),
            file("b1", 2, 1), file("b2", 2, 2), file("b3", 2, 3),
        )
        val gap = entry(
            "gap", "Short Series", kind = MediaKind.SERIES, files = files,
            totalEpisodes = 6, seasonCounts = mapOf(1 to 3, 2 to 3),
        )
        val report = analyzeLibraryHealth(listOf(gap), emptyMap(), cleanScan, false)
        val issue = report.issues.single { it.kind == LibraryHealthKind.EPISODE_GAP }
        assertEquals(6, issue.expected)
        assertEquals(5, issue.actual)
        assertEquals(1, issue.missing)
        assertEquals("gap", issue.entryId)
    }

    @Test
    fun `无每季数据时退回总集数与去重集数`() {
        val files = listOf(file("e1", 1, 1), file("e2", 1, 2), file("e3", 2, 1))
        val item = entry(
            "tot", "Total Only", kind = MediaKind.SERIES, files = files,
            totalEpisodes = 10,
        )
        val report = analyzeLibraryHealth(listOf(item), emptyMap(), cleanScan, false)
        val issue = report.issues.single { it.kind == LibraryHealthKind.EPISODE_GAP }
        assertEquals(10, issue.expected)
        assertEquals(3, issue.actual)
        assertEquals(7, issue.missing)
        // 电影不参与缺集/季集号判定
        val movie = entry("mov", "Movie", kind = MediaKind.MOVIE, totalEpisodes = 10)
        assertTrue(
            analyzeLibraryHealth(listOf(movie), emptyMap(), cleanScan, false)
                .issues.none { it.kind == LibraryHealthKind.EPISODE_GAP || it.kind == LibraryHealthKind.EPISODE_UNKNOWN },
        )
    }

    @Test
    fun `季集号未知的文件不计入已有集数不掩盖缺集`() {
        // 2.4.10 审查 P3-11：未知季/集号文件只报 EPISODE_UNKNOWN，不参与缺集口径
        val unknownEp = MediaFile(
            id = "u-ep",
            serverId = "srv",
            share = "/media",
            path = "TV/show/unknown.mkv",
            fileName = "unknown.mkv",
            seasonNumber = 1,
            episodeNumber = 2,
            seasonKnown = true,
            episodeKnown = false,
        )
        val item = entry(
            "tot",
            "Total Only",
            kind = MediaKind.SERIES,
            files = listOf(file("e1", 1, 1), unknownEp),
            totalEpisodes = 2,
        )
        val report = analyzeLibraryHealth(listOf(item), emptyMap(), cleanScan, false)
        val gap = report.issues.single { it.kind == LibraryHealthKind.EPISODE_GAP }
        assertEquals(2, gap.expected)
        assertEquals("未知集号文件不算已有集数", 1, gap.actual)
        assertTrue(report.issues.any { it.kind == LibraryHealthKind.EPISODE_UNKNOWN })
    }

    @Test
    fun `未识别季集号只对非电影计数`() {
        val unknown = entry(
            "unk", "Unnumbered", kind = MediaKind.SERIES,
            files = listOf(
                file("u1", seasonKnown = false),
                file("u2", episodeKnown = false),
                file("u3"),
            ),
            totalEpisodes = null,
        )
        val report = analyzeLibraryHealth(listOf(unknown), emptyMap(), cleanScan, false)
        val issue = report.issues.single { it.kind == LibraryHealthKind.EPISODE_UNKNOWN }
        assertEquals(2, issue.missing)
        assertTrue(issue.severity == HealthSeverity.SUGGESTION)
    }

    @Test
    fun `同名同年份多条仅作参考提示`() {
        val report = analyzeLibraryHealth(
            listOf(
                entry("1", "Duplicated", year = 2021),
                entry("2", " duplicated ", year = 2021),
                entry("3", "Duplicated", year = 2022),
            ),
            emptyMap(),
            cleanScan,
            false,
        )
        val dup = report.issues.filter { it.kind == LibraryHealthKind.DUPLICATE_CANDIDATE }
        assertEquals(setOf("1", "2"), dup.map { it.entryId }.toSet())
        assertTrue(dup.all { it.severity == HealthSeverity.INFO })
        assertEquals(1, dup.first().missing)
    }

    @Test
    fun `存储降级与扫描失败目录均为严重问题`() {
        val scan = ScanHealthRecord(
            at = 5_000L,
            ok = false,
            failedDirs = listOf("nas /TV/Game", "nas /Movie/Avatar"),
            skippedDeepDirs = 2,
            entryCount = 10,
        )
        val report = analyzeLibraryHealth(emptyList(), emptyMap(), scan, storageFault = true)
        val kinds = report.issues.map { it.kind }
        assertTrue(LibraryHealthKind.STORAGE_FAULT in kinds)
        assertTrue(LibraryHealthKind.SCAN_FAILED in kinds)
        assertEquals(2, report.countOf(LibraryHealthKind.SCAN_FAILED_DIRS))
        assertTrue(report.issues.all { it.severity == HealthSeverity.CRITICAL })
        // 排序稳定：严重问题在最前
        assertEquals(
            report.issues,
            report.issues.sortedWith(compareBy({ it.severity.ordinal }, { it.kind.ordinal })),
        )
    }

    @Test
    fun `扫描失败时即使没有目录清单也加总项`() {
        val scan = ScanHealthRecord(at = 5_000L, ok = false, failedDirs = emptyList(), entryCount = 2)
        val report = analyzeLibraryHealth(emptyList(), emptyMap(), scan, false)
        assertTrue(LibraryHealthKind.SCAN_FAILED in report.issues.map { it.kind })
        assertFalse(LibraryHealthKind.SCAN_FAILED_DIRS in report.issues.map { it.kind })
    }

    /** 2.4.4（审查 #6）：单季集数 ≥ 10,000 时跨季键不再碰撞，不能把两集误算成一集 */
    @Test
    fun `大集号跨季不会因集键碰撞误判缺集`() {
        val files = listOf(file("a", season = 1, episode = 10_001), file("b", season = 2, episode = 1))
        val item = entry(
            "big",
            "Big",
            kind = MediaKind.SERIES,
            files = files,
            totalEpisodes = 2,
        )
        val report = analyzeLibraryHealth(listOf(item), emptyMap(), cleanScan, false)
        assertTrue(
            "两集应分别计数，不应报缺集：${report.issues}",
            report.issues.none { it.kind == LibraryHealthKind.EPISODE_GAP },
        )
    }
}
