package com.eleventv.tv.data.repo

import com.eleventv.tv.data.health.LibraryHealthReport
import com.eleventv.tv.data.health.PlayerFailureReport
import com.eleventv.tv.data.health.StorageHealthData
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.ArtworkCandidates
import com.eleventv.tv.data.model.ArtworkKind
import com.eleventv.tv.data.model.StillCandidates
import com.eleventv.tv.data.model.AppText
import com.eleventv.tv.data.model.JobState
import com.eleventv.tv.data.model.Franchise
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.LibrarySnapshot
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.PlaybackRecord
import com.eleventv.tv.data.model.ThroughputSample
import com.eleventv.tv.data.model.TrackPref
import com.eleventv.tv.data.model.Row
import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.iptv.EpgProgram
import com.eleventv.tv.data.iptv.EpgResult
import com.eleventv.tv.data.iptv.IptvResult
import com.eleventv.tv.data.iptv.LiveChannel
import com.eleventv.tv.data.iptv.IptvTab
import com.eleventv.tv.data.scrape.ScrapeFailure
import com.eleventv.tv.data.scrape.ScrapeHit
import com.eleventv.tv.data.smb.SmbEntry
import kotlinx.coroutines.flow.StateFlow

/**
 * 数据层接口。
 *
 * 页面只依赖这个接口，不认识 SMB、TMDB 或 JSON 文件——换成别的数据源只需要换实现。
 */
interface ElevenRepository {

    // ---- 状态 ----

    val servers: StateFlow<List<SmbServer>>
    val settings: StateFlow<AppSettings>
    val library: StateFlow<LibrarySnapshot>
    val playback: StateFlow<List<PlaybackRecord>>
    val scanJob: StateFlow<JobState>
    val scrapeJob: StateFlow<JobState>

    /**
     * 媒体库存储是否异常（2.3.8 / 审查 P2-5）：SQLite 打不开或持续写入失败已降级到
     * 旧 JSON 存储时为 true，设置页「媒体库状态」据此提示用户。
     */
    val libraryStorageFault: StateFlow<Boolean>

    /**
     * 上一轮刮削里每条失败的「人话原因」（entryId → 原因），成功条目不在表里。
     * 只存在内存、不落盘：给设置页「未命中清单」逐条显示，避免只报一个 top 原因
     * 时把 429、详情失败、搜不到混在一起看不出分布。
     */
    val scrapeFailures: StateFlow<Map<String, ScrapeFailure>>

    /**
     * 媒体库健康报告（2.4.0）：按当前条目、刮削失败原因、上次扫描目录失败与存储降级状态
     * 派生的问题汇总（纯内存计算、不发网络请求、不自动修改任何条目）。
     */
    val libraryHealth: StateFlow<LibraryHealthReport>

    /** NAS 健康缓存（2.4.0）：上次扫描摘要 + 每台服务器最近连接/测速状态 */
    val storageHealth: StateFlow<StorageHealthData>

    /** 最近一次播放故障诊断报告（2.4.0，本地持久化，不含凭证/完整 URL） */
    val playerFailure: StateFlow<PlayerFailureReport?>

    /**
     * 本地配置是否已载入完成。
     *
     * 启动时 servers 一开始是空列表，如果不区分「尚未载入」与「确实没服务器」，
     * 界面会先闪一下「添加服务器」引导再跳回首页。
     */
    val ready: StateFlow<Boolean>

    /** 启动时载入本地配置与上次的媒体库快照 */
    suspend fun init()

    // ---- 服务器 ----

    /**
     * 测试连接。
     *
     * @param countHealth 是否把本次结果计入 NAS 健康缓存的 okCount/failCount（2.4.10 审查 P3-3）：
     *   页面打开时的自动探活传 false（只更新 lastCheckAt/lastOk/latency，不把「打开健康页次数」
     *   当成健康度）；用户主动「检测」保持默认 true。
     */
    suspend fun testServer(server: SmbServer, countHealth: Boolean = true): Result<SmbServer>

    /**
     * 测速：挑一个足够大的真实文件下载一段（默认 ~16MB），算出吞吐量。
     *
     * 放在 [testServer] 后面独立暴露而不是塞进它的返回值里：测速要额外读 16MB 数据，
     * 失败（没有够大的文件 / 读到一半断流）不该把本来就成功的连通性测试拖成失败。
     * 测不出时返回 [ThroughputSample?] null，调用方显示「未能测出速度」。
     */
    suspend fun measureThroughput(server: SmbServer): ThroughputSample?

    /** 浏览目录，用于添加服务器时选择根路径 */
    suspend fun browse(server: SmbServer, path: String): Result<List<SmbEntry>>

    suspend fun saveServer(server: SmbServer)
    suspend fun deleteServer(id: String)

    /** 调整媒体来源的显示顺序（2.4.17）：[delta] 为 -1 上移 / +1 下移 */
    suspend fun moveServer(id: String, delta: Int)

    // ---- 设置 ----

    suspend fun updateSettings(transform: (AppSettings) -> AppSettings)

    // ---- 扫描 / 刮削 ----

    /**
     * 扫描媒体库。
     *
     * @param forceFull true = 忽略增量快照整库全量重扫（M4 的显式全量入口：深层 TTL 复查
     *   可能把新片推迟到 TTL 到期才出现，用户想立刻核对时用这个）
     */
    suspend fun scan(forceFull: Boolean = false)
    suspend fun scrapeAll(force: Boolean = false)
    suspend fun scrapeOne(entryId: String)
    suspend fun clearScraped()

    /**
     * 把媒体库里的元数据导出成 Kodi / Jellyfin / Emby 风格的 NFO 写回 NAS。
     *
     * 电影写 `movie.nfo`（多版本逐个 `<文件名>.nfo`），剧集写 `tvshow.nfo` + 每集
     * `<文件名>.nfo`。只导出已刮削的条目，避免用只有文件名的空壳覆盖 NAS 上整理好的信息。
     * 返回一段用户可见的结果文案（成功/失败文件数）。
     */
    suspend fun exportNfo(): AppText

    /**
     * 手动纠正匹配：把某条目锁定到指定候选（[hit]）上。
     *
     * 自动刮削选错同名片/剧时，重刮只会再选一遍同样的错。用户从候选里挑了
     * 正确那条，就写回条目并置 [LibraryEntry.matchLocked] = true，后续全量/单条
     * 自动刮削跳过此条，纠正不会被冲掉。
     * 返回更新后的条目；条目不存在或 [hit] 为 null 时原样返回 null。
     */
    suspend fun lockMatch(entryId: String, hit: ScrapeHit?): LibraryEntry?

    /** 拉取某条目当前可用的匹配候选（已按相关性排序），供详情页「重新匹配」弹窗挑选。 */
    suspend fun matchCandidates(entryId: String): List<ScrapeHit>

    /**
     * 自由关键词搜索候选：搜索词阶梯是文件名现算的，覆盖不了中英跨语言
     * （「三体」搜不到 "Three-Body"），手输关键词是唯一兜底通道。
     */
    suspend fun searchHits(entryId: String, keyword: String): List<ScrapeHit>

    /** 解除手动匹配锁定：[entryId] 重新回到自动刮削的管辖；连带清掉图片锁，接受自动刮削的新图。 */
    suspend fun unlockMatch(entryId: String)

    // ---- 图片手动选择与锁定（2.4.1） ----

    /**
     * 拉取某条目可选的候选海报 / 背景图（当前已选图片始终在最前），供详情页「更换图片」弹窗。
     *
     * 只查询刮削源的图片列表，不下载/上传图片、不改写条目；失败时 [ArtworkCandidates.fetchFailed] 为 true。
     */
    suspend fun artworkCandidates(entryId: String): ArtworkCandidates

    /**
     * 手动选择并锁定某类图片（[kind]：海报 / 背景图）。
     *
     * - [url] 为 http(s) 地址：写回条目并锁定，后续自动刮削 / NFO 导入不再覆盖该类图片；
     * - [url] 为 null / 空白：只解除该类图片锁定（保留当前图片），让自动刮削以后可更新它。
     * 返回更新后的条目；条目不存在或地址非法时返回当前条目（不存在返回 null）。
     */
    suspend fun chooseArtwork(entryId: String, kind: ArtworkKind, url: String?): LibraryEntry?

    /**
     * 拉取某条目某个单集的候选剧照（2.4.2），当前剧照排最前。
     * 没有 TMDB id / 季集号未识别时只返回当前剧照；失败时 [StillCandidates.fetchFailed] = true。
     */
    suspend fun episodeStillCandidates(entryId: String, fileId: String): StillCandidates

    /**
     * 手动选择并锁定某单集剧照（2.4.2）：[url] 为 http(s) 地址时写回该文件并锁定，
     * 后续自动刮削 / NFO 导入 / 扫描合并不再覆盖这张剧照；[url] 为空白时只解除锁定并保留当前剧照。
     * 返回更新后的条目；文件不存在或地址非法时原样返回（条目不存在返回 null）。
     */
    suspend fun chooseEpisodeStill(entryId: String, fileId: String, url: String?): LibraryEntry?

    /**
     * 拉取某系列（「系列」页的系列名）的候选封面（2.4.2）：当前封面最前，随后是 TMDB 系列封面
     * 与系列内各部电影已有海报。返回的 [ArtworkCandidates.posterLocked] 表示当前封面是否手动锁定。
     */
    suspend fun franchiseCandidates(name: String): ArtworkCandidates

    /**
     * 手动选择并锁定某系列封面（2.4.2）：同步写入该系列全部电影条目；[url] 为空白时清空并解锁，
     * 回到「系列内最近添加且有海报的电影」默认。返回是否实际更新了条目。
     */
    suspend fun chooseFranchisePoster(name: String, url: String?): Boolean

    // ---- 查询 ----

    /** 首页行：继续播放 + 五个类型行，空行自动隐藏 */
    fun homeRows(): List<Row>

    /** 分类页：某类型的全部条目 */
    fun titlesOf(kind: MediaKind): List<LibraryEntry>

    /**
     * 同一类型标签的全部条目。
     *
     * [moviesOnly] 把电影与剧集分开：用户点详情页里的「科幻」想看的是「还有哪些科幻**片**」，
     * 把 5 部电影和 30 部剧混在一个海报墙里，等于把筛选当成了噪音。
     */
    fun titlesOfGenre(genre: String, moviesOnly: Boolean): List<LibraryEntry>

    /** 同一艺人参演的全部条目，同样按电影 / 剧集分组 */
    fun titlesOfCast(name: String, moviesOnly: Boolean): List<LibraryEntry>

    /**
     * 库里所有电影系列（按 [LibraryEntry.franchise] 分组），供「系列」分类页展示入口。
     *
     * 只有带 franchise 的条目会出现（即 TMDB 刮削到 belongs_to_collection 的电影）；
     * 没有系列时返回空列表，分类页显示空态。按系列名不区分大小写去重，再按名称排序。
     */
    fun franchises(): List<Franchise>

    /** 某系列（[name]）下的全部电影，按最近添加排序 */
    fun titlesOfFranchise(name: String): List<LibraryEntry>

    /**
     * 「最近添加」候选（2.3.9）：有文件，按入库时间倒序、同刻按 id 升序。
     * 仓储在后台预排序好，UI 只需截取前 N 条，避免主线程整库排序。
     */
    fun recentEntries(): List<LibraryEntry>

    fun entry(id: String): LibraryEntry?

    fun recordOf(entryId: String): PlaybackRecord?

    /** 该条目上次看到哪一集 */
    fun resumeFile(entryId: String): MediaFile?

    // ---- 播放记录 ----

    /**
     * 保存播放进度。
     *
     * @param durable 2.3.9：true（默认）= 整表写 `playback.json` 并清增量日志（暂停 / 退出 /
     *   播完 / 换集等关键点）；false = 只追加一行增量日志、不 fsync（播放中 15 秒周期的兜底）。
     */
    fun saveProgress(
        entryId: String,
        file: MediaFile,
        positionMs: Long,
        durationMs: Long,
        durable: Boolean = true,
    )

    /**
     * 手动标记某一集 / 影片为已看或未看（2.4.15）。
     *
     * 与播放进度共用 [PlaybackRecord]：
     * - 标已看：把文件记进 `watchedFiles`；若它正是当前记录文件，进度同步置满（不再续播）；
     * - 标未看：从 `watchedFiles` 移除；若它是当前记录文件，进度归零，若也没有其它已看
     *   记录则整条记录删除（「继续观看」随之消失）。
     */
    fun setWatched(entryId: String, file: MediaFile, watched: Boolean)

    /**
     * 记录最近一次播放故障诊断（2.4.0）：写入本地报告并更新对应服务器的最近异常时间。
     * 由 [com.eleventv.tv.ui.player.PlayerState] 在出错/自动恢复时调用。
     */
    fun reportPlaybackFailure(report: PlayerFailureReport)

    /** 该文件上次记住的音轨 / 字幕选择（没有则 null） */
    fun trackPrefOf(fileId: String): TrackPref?

    /**
     * 记住该文件的音轨 / 字幕选择，下次打开同一文件时恢复。
     *
     * 标签为 null 表示「没记住过这一项」；[subtitleOff] 是用户主动关字幕的显式标记
     * （区别于「没记住过」——后者下次还要走自动选轨）。
     */
    fun saveTrackPref(
        fileId: String,
        audioLabel: String?,
        subtitleLabel: String?,
        subtitleOff: Boolean,
        subtitleDelayMs: Int = 0,
    )

    // ---- 直播（IPTV） ----

    /**
     * 某直播栏目的频道列表，随 [refreshIptv] 刷新。
     *
     * 两个栏目（[IptvTab.DOMESTIC] / [IptvTab.WORLD]）各用独立源，状态流分开存。
     * 直播流没有「进度」「下一集」，频道是临时拉取的，不参与媒体库持久化。
     */
    val iptvDomestic: StateFlow<List<LiveChannel>>
    val iptvWorld: StateFlow<List<LiveChannel>>

    /**
     * 用户收藏的直播频道（本地持久化，不依赖远端 M3U 源）。
     * 收藏的是 [LiveChannel] 快照，源里对应台被下架后仍可起播。
     */
    val liveFavorites: StateFlow<List<LiveChannel>>

    /** 拉取并解析某栏目源的最新频道列表，刷新对应状态流。 */
    suspend fun refreshIptv(tab: IptvTab): IptvResult

    /**
     * 切换某频道的收藏状态，返回切换后是否处于「已收藏」。
     * 已收藏则移除，未收藏则追加。
     */
    suspend fun toggleLiveFavorite(channel: LiveChannel): Boolean

    /** 某频道是否已收藏。 */
    fun isLiveFavorite(id: String): Boolean

    /**
     * 频道 id → 是否有信号（true 有 / false 无）。
     *
     * 只有**探测出结果**的频道才有 key；未探到的 id 不在表里，UI 视为「暂按可用显示」。
     * 探测是后台渐进进行的，所以这张表会随时间不断补齐——
     * 列表因此表现为「先全显示，探到失效的逐个消失」。
     */
    val liveProbe: StateFlow<Map<String, Boolean>>

    /** 启动一批后台信号探测（单飞：会取消上一批）。频道列表刷新后调用。 */
    fun startProbe(channels: List<LiveChannel>)

    /** 停掉正在跑的探测（离开直播页时调用，避免后台空转）。 */
    fun stopProbe()

    // ---- EPG 节目单（XMLTV） ----

    /**
     * EPG 节目单：tvgId → 该频道所有节目（按开始时间升序）。
     *
     * 随 [refreshEpg] 刷新。没填 EPG 源或拉取失败且无缓存时是空表，
     * 直播页据此显示「暂无节目单」，不画虚构节目。
     */
    val epgPrograms: StateFlow<Map<String, List<EpgProgram>>>

    /**
     * 最近一次 EPG 刷新结果：除了节目表，还带 [EpgResult.stale] / [EpgResult.error]，
     * 直播页据此提示「正在使用缓存节目单 / 节目单拉取失败」。
     * 冷启动 init 时若磁盘有同源缓存会先发布一份 fetchedAt > 0 的结果。
     */
    val epgResult: StateFlow<EpgResult>

    /**
     * 拉取并解析全局 EPG 源（[com.eleventv.tv.data.model.AppSettings.epgUrl]），刷新 [epgPrograms]。
     *
     * 空 URL 直接清空并返回；带条件请求（304 复用缓存）与失败回落缓存，同 M3U 源。
     */
    suspend fun refreshEpg(): EpgResult

    // ---- 数据备份 / 恢复 ----

    /** 现有备份 zip（名字、大小、时间戳），按最新在前 */
    fun listBackups(): List<com.eleventv.tv.data.store.BackupFile>

    /**
     * 导出一份本机数据备份。
     * [stamp] 由 UI 生成（形如 `20261211-134500`），只作文件名，不能含 `:` `/` 等非法字符。
     */
    suspend fun exportBackup(stamp: String): com.eleventv.tv.data.store.ExportResult

    /** 只读校验一份备份（清单格式 + 每个文件 sha256），不写任何数据 */
    fun inspectBackup(name: String): com.eleventv.tv.data.store.InspectResult

    /** 校验并恢复一份备份；导入前自动留 `.preimport` 快照，失败逐文件回滚 */
    suspend fun restoreBackup(name: String): com.eleventv.tv.data.store.RestoreResult

    /** 删除一份备份 zip；只处理备份目录内符合命名约定的普通文件 */
    fun deleteBackup(name: String): com.eleventv.tv.data.store.DeleteResult

    /** 备份 zip 在磁盘上的绝对路径，供 UI 提示用户用 adb 取放 */
    fun backupDir(): String
}
