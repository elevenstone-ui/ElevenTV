package com.eleventv.tv.data.repo

import com.eleventv.tv.data.model.Franchise
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaKind
import java.util.Locale

/**
 * 媒体库派生索引（2.3.9 / 审查 P2-6 表 P2-6：主线程整库排序/过滤）。
 *
 * ## 背景
 *
 * 首页行（`homeRows`）、类型页（`titlesOf`）、标签/演员海报墙（`titlesOfGenre` /
 * `titlesOfCast`）、系列页（`franchises` / `titlesOfFranchise`）原来都在 Compose 的
 * `remember(library) { repo.xxx() }` 里**主线程**现算：整库过滤 + 排序（O(N log N)），
 * 库大之后切页、刮削过程中的每次库更新都会掉帧。
 *
 * ## 做法
 *
 * [LocalRepository.publishLibrary] 发布新快照时（调用方都在 IO / Default 协程里）顺手构造
 * 一份 [LibraryDerived]，把所有「按维度分好桶、排好序」的结果算好；UI 查询于是退化成
 * 一次 Map 查表。结果顺序与旧实现逐项一致（同样是稳定排序 `sortedByDescending { addedAt }`、
 * 同样的大小写不敏感匹配、同样的大小写敏感的分组键），由 `LibraryDerivedTest` 钉住。
 *
 * 只在库快照变化时重建；播放进度变化不影响这些派生结果（`homeRows` 只在查表后按播放记录
 * 映射摘要，成本与条目数无关）。
 */
internal class LibraryDerived(private val entries: List<LibraryEntry>) {

    /** 按有效类型分桶，桶内按入库时间倒序（稳定排序，与旧 `titlesOf` 一致） */
    private val byKind: Map<MediaKind, List<LibraryEntry>> =
        entries.sortedByDescending { it.addedAt }.groupBy { it.effectiveKind }

    /** 首页类型行取前 [HOME_TOP] 条（旧 `homeRows` 的 `take(16)`） */
    val homeTopByKind: Map<MediaKind, List<LibraryEntry>> =
        byKind.mapValues { (_, list) -> list.take(HOME_TOP) }

    /**
     * 「最近添加」候选：有文件、按入库时间倒序、同刻按 id 升序。
     * 与旧 `HomeFeed.recentlyAdded` 的过滤/排序完全一致，UI 只需 `take(limit)`。
     */
    val recentEntries: List<LibraryEntry> =
        entries.filter { it.files.isNotEmpty() }
            .sortedWith(compareByDescending<LibraryEntry> { it.addedAt }.thenBy { it.id })

    /** 系列入口列表：与旧 `franchises()` 同规则（去空格后的非空名分组、海报取最近添加有图者、按名排序） */
    val franchises: List<Franchise> = entries
        .filter { it.kind == MediaKind.MOVIE }
        .mapNotNull { e ->
            val name = e.franchise?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            name to e
        }
        .groupBy({ it.first }, { it.second })
        .map { (name, list) ->
            // 手动锁定封面优先（2.4.2）：组内所有电影条目同步持有同一份，任一条目存活即可取到
            val lockedPoster = list
                .filter { it.franchisePosterLocked && !it.franchisePosterUrl.isNullOrBlank() }
                .sortedByDescending { it.addedAt }
                .firstOrNull()?.franchisePosterUrl
            Franchise(
                name = name,
                count = list.size,
                // 代表海报：锁定者优先；否则该系列里最近添加、且有海报的那一部
                posterUrl = lockedPoster ?: list.sortedByDescending { it.addedAt }
                    .firstOrNull { it.posterUrl != null }?.posterUrl,
                posterLocked = lockedPoster != null,
            )
        }
        .sortedBy { it.name }

    /**
     * 系列名（trim 后小写）→ 该系列电影，按 故事线序号 → 上映年 → 片名尾编号数值 → 片名字典序 排序。
     * 2.4.4（审查 #2）：分桶键与 [franchises] / [titlesOfFranchise] 统一先 trim 再小写，
     * 否则元数据里带首尾空格的系列在列表可见、点进去却查不到任何条目。
     */
    private val franchiseTitles: Map<String, List<LibraryEntry>> = run {
        val nullsLast = Comparator<LibraryEntry> { a, b ->
            val sa = a.storyLineNumber
            val sb = b.storyLineNumber
            when {
                sa == sb -> 0
                sa == null -> 1
                sb == null -> -1
                else -> sa.compareTo(sb)
            }
        }
        val yearLast = Comparator<LibraryEntry> { a, b ->
            when {
                a.year == b.year -> 0
                a.year == null -> 1
                b.year == null -> -1
                else -> a.year.compareTo(b.year)
            }
        }
        val comparator = nullsLast
            .thenComparing(yearLast)
            .thenComparing { a, b -> a.displayTitle.trailingNumber().compareTo(b.displayTitle.trailingNumber()) }
            .thenComparing(Comparator.comparing { e: LibraryEntry -> e.displayTitle })
        entries
            .filter { it.kind == MediaKind.MOVIE }
            .mapNotNull { e ->
                e.franchise?.trim()?.takeIf { it.isNotEmpty() }?.lowercase(Locale.ROOT)?.let { it to e }
            }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, list) -> list.sortedWith(comparator) }
    }

    /**
     * 类型标签（小写原串 + 是否电影）→ 条目，桶内按入库时间倒序。
     * 2.4.4（审查 #10）：按需构建（未浏览标签页不付排序/分桶成本）并固定 Locale.ROOT。
     */
    private val genreTitles: Map<Pair<String, Boolean>, List<LibraryEntry>> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val buckets = HashMap<Pair<String, Boolean>, MutableList<LibraryEntry>>()
        for (e in entries) {
            val isMovie = e.kind == MediaKind.MOVIE
            val seen = HashSet<String>()
            for (g in e.genres) {
                val lower = g.lowercase(Locale.ROOT)
                if (!seen.add(lower)) continue
                buckets.getOrPut(lower to isMovie) { ArrayList() } += e
            }
        }
        buckets.mapValues { (_, list) -> list.sortedByDescending { it.addedAt } }
    }

    /** 演员名（小写原串 + 是否电影）→ 条目，桶内按入库时间倒序；按需构建与 Locale.ROOT 同 [genreTitles] */
    private val castTitles: Map<Pair<String, Boolean>, List<LibraryEntry>> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val buckets = HashMap<Pair<String, Boolean>, MutableList<LibraryEntry>>()
        for (e in entries) {
            val isMovie = e.kind == MediaKind.MOVIE
            val seen = HashSet<String>()
            for (c in e.cast) {
                val lower = c.name.lowercase(Locale.ROOT)
                if (!seen.add(lower)) continue
                buckets.getOrPut(lower to isMovie) { ArrayList() } += e
            }
        }
        buckets.mapValues { (_, list) -> list.sortedByDescending { it.addedAt } }
    }

    fun titlesOf(kind: MediaKind): List<LibraryEntry> = byKind[kind].orEmpty()

    fun titlesOfGenre(genre: String, moviesOnly: Boolean): List<LibraryEntry> {
        val key = genre.trim()
        if (key.isEmpty()) return emptyList()
        return genreTitles[key.lowercase(Locale.ROOT) to moviesOnly].orEmpty()
    }

    fun titlesOfCast(name: String, moviesOnly: Boolean): List<LibraryEntry> {
        val key = name.trim()
        if (key.isEmpty()) return emptyList()
        return castTitles[key.lowercase(Locale.ROOT) to moviesOnly].orEmpty()
    }

    fun titlesOfFranchise(name: String): List<LibraryEntry> {
        val key = name.trim()
        if (key.isEmpty()) return emptyList()
        return franchiseTitles[key.lowercase(Locale.ROOT)].orEmpty()
    }

    private companion object {
        const val HOME_TOP = 16
    }
}
