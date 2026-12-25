package com.eleventv.tv.ui

import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.MetaItem
import com.eleventv.tv.data.model.PlaybackRecord
import com.eleventv.tv.data.model.PosterBadge
import com.eleventv.tv.data.model.TitleSummary
import com.eleventv.tv.data.model.episodeSpan
import com.eleventv.tv.data.repo.continueFileFor
import com.eleventv.tv.data.repo.episodeLabel
import com.eleventv.tv.data.repo.toSummary

/**
 * 首页主视觉的内容快照。
 *
 * 字段全部来自 [LibraryEntry] 与它的播放记录，**没有一处是写死的演示数据**：
 * 标题、年份、类型、时长、评分、简介、背景图、4K/HDR/杜比角标都是刮削与扫描的真实结果。
 * 某一项读不到时就是 null，UI 侧据此少显示一段，不补位、不猜。
 */
data class HomeHero(
    val id: String,
    val title: String,
    /** 电影：年份 / 剧集：季集信息，按 [HomeFeed] 的口径拼成一行元信息 */
    val meta: List<MetaItem>,
    val overview: String?,
    val backdropUrl: String,
    val badges: List<PosterBadge>,
    /** 「继续观看」时的集号说明（如 `S1E3`）；从头播时为 null */
    val resumeEpisode: String?,
)

/**
 * 首页的内容组装规则（纯函数，无 Compose、无仓储依赖，单测可钉）。
 *
 * ## 为什么不在仓储里算
 *
 * `homeRows()` 负责「有哪几行、每行放哪些片」，是数据层的职责；主视觉与「最近添加」
 * 只在首页出现，且完全由已有列表推导，不涉及扫描、播放或持久化。放在 UI 层用纯函数
 * 组装，既不改数据层，也能单测——规范要求「不得使用虚构数据替代真实媒体库数据」，
 * 这一层就是那条边界：输入是真实库，输出是页面要展示的内容，没有兜底假数据。
 *
 * ## 主视觉怎么选
 *
 * 规则只有一条：**最近入库、且刮到了背景图的条目**，取前 [HERO_LIMIT] 名做轮播。
 *
 * - 必须有 `backdropUrl`：2:3 的海报铺不满 16:9 的主视觉，硬拉会把封面裁成一条；
 *   没有背景图时宁可不出主视觉（页面从「继续观看」开始），也不拿海报糊上去。
 * - 按 `addedAt` 倒序，同时刻按 id 兜底，保证同一份库每次渲染结果一致（避免
 *   焦点落点随重启漂移）。
 */
object HomeFeed {

    /** 「最近添加」默认取 12 条：横向一行在 960dp 画布上露出约 6.5 张，12 条足够翻一屏 */
    const val RECENT_LIMIT = 12

    /** 主视觉轮播取 6 条：遥控器左右翻页，6 条足够，再多就翻得累 */
    const val HERO_LIMIT = 6

    /**
     * 主视觉轮播的数据：**「继续观看」里最近看过的 6 条**（2.2 定版）。
     *
     * 与仓储「继续播放」行同一口径：有播放记录、进度 ≥ 10 秒、没看完（< 95%），
     * 按播放时间 [PlaybackRecord.updatedAt] 倒序取前 [limit] 条。必须有背景图——
     * 主视觉是满宽横图，2:3 海报铺上去会被裁成一条。
     *
     * 主视觉从「最近入库」改成「最近在看」，是因为首页第一屏该回答「我上次看到哪了」，
     * 而不是「库里新进了什么」。新入库交给下面的「最近添加」行。
     */
    fun continueHeroes(
        entries: List<LibraryEntry>,
        records: Map<String, PlaybackRecord>,
        limit: Int = HERO_LIMIT,
    ): List<HomeHero> = entries
        .asSequence()
        .mapNotNull { entry -> records[entry.id]?.let { record -> entry to record } }
        .filter { (entry, record) ->
            !record.finished &&
                record.positionMs >= 10_000L &&
                !entry.backdropUrl.isNullOrBlank()
        }
        .sortedWith(
            compareByDescending<Pair<LibraryEntry, PlaybackRecord>> { it.second.updatedAt }
                .thenBy { it.first.id },
        )
        .take(limit)
        .map { (entry, record) -> heroOf(entry, record) }
        .toList()

    /**
     * 主视觉轮播的多条候选（按最近入库）。
     *
     * 保留给「没有继续观看时」的兜底与单测；首页主入口现在用 [continueHeroes]。
     */
    fun heroes(
        entries: List<LibraryEntry>,
        records: Map<String, PlaybackRecord>,
        limit: Int = HERO_LIMIT,
    ): List<HomeHero> = entries
        .asSequence()
        .filter { !it.backdropUrl.isNullOrBlank() }
        .sortedWith(compareByDescending<LibraryEntry> { it.addedAt }.thenBy { it.id })
        .take(limit)
        .map { heroOf(it, records[it.id]) }
        .toList()

    fun hero(
        entries: List<LibraryEntry>,
        records: Map<String, PlaybackRecord>,
    ): HomeHero? = heroes(entries, records).firstOrNull()

    /**
     * 单条目的主视觉快照。
     *
     * 抽成公开函数是为了让「从详情页退回来、焦点回到主视觉」时按 entryId 精确匹配，
     * 不必再跑一遍选择规则（选择规则可能已经因为新入库而换了主角）。
     */
    fun heroOf(entry: LibraryEntry, record: PlaybackRecord?): HomeHero {
        val summary = entry.toSummary(record)
        return HomeHero(
            id = entry.id,
            title = entry.displayTitle,
            meta = metaOf(entry),
            overview = entry.overview?.takeIf { it.isNotBlank() },
            // 调用方保证非空；选择规则里已经过滤过
            backdropUrl = entry.backdropUrl.orEmpty(),
            badges = summary.badges.take(2),
            resumeEpisode = resumeEpisodeOf(entry, record),
        )
    }

    /**
     * 元信息行：年份 / 类型 / 时长（剧集用「共 N 季」替代时长）。
     *
     * 顺序固定，缺项直接跳过——不写「未知」，因为主视觉上多一个「未知」只是噪音，
     * 详情页才有必要逐项交代。评分单独画（金色），不混进这一行。
     */
    private fun metaOf(entry: LibraryEntry): List<MetaItem> = buildList {
        entry.year?.let { add(MetaItem.Text(it.toString())) }
        add(MetaItem.Kind(entry.kind))
        entry.genres.take(2).forEach { add(MetaItem.Text(it)) }
        // 2.4.18：第 0 季是特别篇，不算进「共 N 季」和「N 集」；2.4.19：一文件多集按范围累加
        val regularSeasons = SeasonDisplay.regular(entry.seasons)
        val regularFiles = entry.files
            .filter { !SeasonDisplay.isSpecials(it.seasonNumber) }
            .sumOf { it.episodeSpan }
        when {
            entry.kind == MediaKind.MOVIE -> entry.runtimeMin?.let { add(MetaItem.Minutes(it)) }
            regularSeasons.size > 1 -> add(MetaItem.Seasons(regularSeasons.size))
            regularFiles > 0 -> add(MetaItem.Episodes(regularFiles))
            else -> entry.files.sumOf { it.episodeSpan }.takeIf { it > 0 }
                ?.let { add(MetaItem.Episodes(it)) }
        }
    }

    /**
     * 续播说明：只有「看过一点、还没看完」才给集号。
     *
     * 判定口径与仓储的「继续播放」行一致（进度 ≥ 10 秒、未达完成阈值），
     * 否则会出现「主视觉说继续观看 S2E5」、下面继续观看行却没有这部片的分裂。
     */
    private fun resumeEpisodeOf(entry: LibraryEntry, record: PlaybackRecord?): String? {
        if (record == null || record.finished || record.positionMs < 10_000L) return null
        val file = entry.continueFileFor(record) ?: return null
        val label = file.episodeLabel(isMovie = entry.kind == MediaKind.MOVIE)
        return label.takeIf { it.isNotBlank() }
    }

    /**
     * 「最近添加」：跨类型按入库时间倒序。
     *
     * 与下面的电影/剧集行会有重叠，这是有意的——主流流媒体的首页也是「新片一栏 +
     * 分类各一栏」，用户先在最近添加里看到新入库的片，再按类型深挖。
     */
    /**
     * @param presorted 2.3.9：条目已由仓储在后台按「有文件 + addedAt 倒序 + id 升序」预排序
     *   （[com.eleventv.tv.data.repo.ElevenRepository.recentEntries]），此时跳过主线程的
     *   整库 filter + sort，直接截取前 [limit] 条。
     */
    fun recentlyAdded(
        entries: List<LibraryEntry>,
        records: Map<String, PlaybackRecord>,
        limit: Int = RECENT_LIMIT,
        presorted: Boolean = false,
    ): List<TitleSummary> = (
        if (presorted) {
            entries.asSequence().take(limit)
        } else {
            entries.asSequence()
                .filter { it.files.isNotEmpty() }
                .sortedWith(compareByDescending<LibraryEntry> { it.addedAt }.thenBy { it.id })
                .take(limit)
        }
        )
        .map { it.toSummary(records[it.id]) }
        .toList()
}
