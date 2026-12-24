package com.eleventv.tv.data.repo

import android.util.Log
import com.eleventv.tv.BuildConfig
import com.eleventv.tv.data.health.LibraryHealthReport
import com.eleventv.tv.data.health.PlaybackFailureKind
import com.eleventv.tv.data.health.PlayerFailureReport
import com.eleventv.tv.data.health.ScanHealthRecord
import com.eleventv.tv.data.health.StorageHealthData
import com.eleventv.tv.data.health.analyzeLibraryHealth
import com.eleventv.tv.data.health.applyServerTest
import com.eleventv.tv.data.health.applyServerThroughput
import com.eleventv.tv.data.health.sanitizeDiagnosticText
import com.eleventv.tv.data.health.upsertServerHealth
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.ArtworkCandidates
import com.eleventv.tv.data.model.ArtworkKind
import com.eleventv.tv.data.model.ArtworkOption
import com.eleventv.tv.data.model.StillCandidates
import com.eleventv.tv.data.model.applyEpisodeStillChoice
import com.eleventv.tv.data.model.applyFranchisePosterChoice
import com.eleventv.tv.data.model.clearArtworkLocks
import com.eleventv.tv.data.model.applyArtworkChoice
import com.eleventv.tv.data.model.AppText
import com.eleventv.tv.data.model.CardType
import com.eleventv.tv.data.model.JobState
import com.eleventv.tv.data.model.Franchise
import com.eleventv.tv.data.model.JobStatus
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.LibrarySnapshot
import com.eleventv.tv.data.model.TextId
import com.eleventv.tv.data.model.countText
import com.eleventv.tv.data.model.indexEntriesById
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.PlaybackRecord
import com.eleventv.tv.data.model.Row
import com.eleventv.tv.data.model.TrackPref
import com.eleventv.tv.data.model.ThroughputSample
import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.model.StorageProtocol
import com.eleventv.tv.data.model.text
import com.eleventv.tv.data.model.userText
import com.eleventv.tv.data.nfo.NfoImporter
import com.eleventv.tv.data.nfo.NfoWriter
import com.eleventv.tv.data.local.LocalPaths
import com.eleventv.tv.data.local.LocalStorage
import com.eleventv.tv.data.nfs.NfsStorage
import com.eleventv.tv.data.scan.Scanner
import com.eleventv.tv.data.scan.needsPeriodicFullCheck
import com.eleventv.tv.data.scan.FilenameParser
import com.eleventv.tv.data.scan.mergeEntries
import com.eleventv.tv.data.smb.SmbStorage
import com.eleventv.tv.data.iptv.EpgProgram
import com.eleventv.tv.data.iptv.EpgResult
import com.eleventv.tv.data.iptv.EpgService
import com.eleventv.tv.data.iptv.XmltvParser
import com.eleventv.tv.data.iptv.IptvResult
import com.eleventv.tv.data.iptv.IptvService
import com.eleventv.tv.data.iptv.IptvTab
import com.eleventv.tv.data.iptv.LiveChannel
import com.eleventv.tv.data.iptv.LiveProbe
import com.eleventv.tv.data.iptv.LiveProbeService
import com.eleventv.tv.data.scrape.Http
import com.eleventv.tv.data.scrape.ImageCacheSync
import com.eleventv.tv.data.scrape.ScrapeHit
import com.eleventv.tv.data.scrape.ScrapeFailure
import com.eleventv.tv.data.scrape.Scraper
import com.eleventv.tv.data.scrape.text
import com.eleventv.tv.data.scrape.TmdbSource
import com.eleventv.tv.data.util.PerfStats
import com.eleventv.tv.data.util.runBounded
import com.eleventv.tv.data.scrape.withCurrentArtwork
import com.eleventv.tv.data.util.runCatchingCancellable
import com.eleventv.tv.data.smb.SmbEntry
import com.eleventv.tv.data.smb.SmbFile
import com.eleventv.tv.data.smb.SmbPool
import com.eleventv.tv.data.webdav.DavHttp
import com.eleventv.tv.data.webdav.DavResponse
import com.eleventv.tv.data.webdav.davRequestHeaders
import com.eleventv.tv.data.store.BackupManager
import com.eleventv.tv.data.store.PlayerFailureStore
import com.eleventv.tv.data.store.StorageHealthStore
import com.eleventv.tv.data.store.ExportResult
import com.eleventv.tv.data.store.JsonStore
import com.eleventv.tv.data.store.LibraryExportSnapshot
import com.eleventv.tv.data.store.LibraryStore
import com.eleventv.tv.data.store.ScanIndexStore
import com.eleventv.tv.data.store.SaveGate
import com.eleventv.tv.data.store.SecretBox
import com.eleventv.tv.data.webdav.DavException
import com.eleventv.tv.data.webdav.davNotFoundHint
import com.eleventv.tv.data.webdav.davRepairCase
import com.eleventv.tv.data.webdav.WebDavStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 本地实现：SMB 扫描 + 四源刮削 + 本地 JSON 持久化。
 *
 * 没有服务端，所有数据都在本机 `filesDir/eleventv/` 下，不上传任何内容
 * （刮削时只把片名发给数据源）。
 */
class LocalRepository(
    filesDir: File,
    private val scope: CoroutineScope,
    backupDir: File = File(filesDir, "eleventv-backup"),
) : ElevenRepository {

    private val dir = File(filesDir, "eleventv").apply { mkdirs() }
    private val backupManager = BackupManager(dir, backupDir)
    private val serverStore = JsonStore(File(dir, "servers.json"))
    private val settingsStore = JsonStore(File(dir, "settings.json"))
    /**
     * 媒体库存储（2.3.0 / L1）：SQLite(WAL) + 旧 `library.json` 迁移源/只读副本。
     * 打不开或迁移失败时 [LibraryStore] 自动回退到旧 JsonStore，读写语义不变。
     */
    private val libraryStore = LibraryStore(dir)
    private val playbackStore = JsonStore(File(dir, "playback.json"))

    /**
     * 播放进度增量日志（2.3.9 / 审查 P2-6 表 P2-5）：播放中每 15 秒只追加一行、不 fsync；
     * 整表落盘成功后清空，启动时重放到 playback.json 之上。见 [PlaybackJournal]。
     */
    private val playbackJournal = PlaybackJournal(File(dir, "playback.wal"))

    /** 保护「追加增量日志 / 整表落盘并清日志」整段，避免清空时丢掉刚追加的行 */
    private val playbackWalLock = Any()
    private val trackPrefStore = JsonStore(File(dir, "track_prefs.json"))
    private val iptvCacheStore = JsonStore(File(dir, "iptv_cache.json"))
    private val epgCacheStore = JsonStore(File(dir, "epg_cache.json"))
    private val liveFavoritesStore = JsonStore(File(dir, "live_favorites.json"))
    private val liveProbeStore = JsonStore(File(dir, "live_probe.json"))
    // 2.3.1 / L3：扫描索引从整表 scan_snapshot.json 升级为 SQLite 按目录增量写。
    // 旧 JSON 作为迁移源由 ScanIndexStore 内部处理，保留只读副本一个版本。
    private val scanIndexStore = ScanIndexStore(dir)

    /** 2.4.0：NAS 健康/扫描摘要缓存与最近播放故障报告（均只作本地诊断，不进备份） */
    private val storageHealthStore = StorageHealthStore(File(dir, "storage_health.json"))
    private val playerFailureStore = PlayerFailureStore(File(dir, "player_failure.json"))
    private val healthLock = Any()
    private val playerFailureLock = Any()
    private var playerFailureJob: Job? = null

    /** 2.4.10 审查 P3-2：健康缓存写盘单飞 + 脏标记，避免每次变化都排队一个持锁 fsync 协程 */
    private var storageHealthWriteJob: Job? = null
    private var storageHealthDirty = false

    private val serversSerializer = ListSerializer(SmbServer.serializer())
    private val playbackSerializer = ListSerializer(PlaybackRecord.serializer())
    private val trackPrefSerializer = ListSerializer(TrackPref.serializer())
    private val liveFavoritesSerializer = ListSerializer(LiveChannel.serializer())

    private val pool = SmbPool()

    private val _servers = MutableStateFlow<List<SmbServer>>(emptyList())
    private val _settings = MutableStateFlow(AppSettings())
    private val _library = MutableStateFlow(LibrarySnapshot())

    /**
     * 媒体库 id 索引，与 [_library] 同步换。
     *
     * 只在 [publishLibrary] 里更新，保证「UI 看到的新快照」和「点查用的索引」同源。
     * `@Volatile`：发布发生在 IO 协程，点查可能来自主线程。
     */
    @Volatile
    private var libraryIndex: Map<String, LibraryEntry> = emptyMap()

    /**
     * 媒体库派生索引（2.3.9 / 审查 P2-6 表 P2-6）：在 [publishLibrary]（后台线程）里先算好
     * 分类/系列/标签/演员的筛选与排序结果，UI 查询只查表，不在主线程整库排序过滤。
     */
    @Volatile
    private var derivedLibrary: LibraryDerived = LibraryDerived(emptyList())
    private val _playback = MutableStateFlow<List<PlaybackRecord>>(emptyList())
    private val _trackPrefs = MutableStateFlow<List<TrackPref>>(emptyList())
    private val _scanJob = MutableStateFlow(JobState())

    /** 2.3.8（审查 P2-5）：媒体库存储异常/降级状态，来自 [LibraryStore.isStorageFault] */
    private val _libraryStorageFault = MutableStateFlow(false)
    private val _scrapeJob = MutableStateFlow(JobState())
    private val _scrapeFailures = MutableStateFlow<Map<String, ScrapeFailure>>(emptyMap())
    private val _libraryHealth = MutableStateFlow(LibraryHealthReport())
    private val _storageHealth = MutableStateFlow(StorageHealthData())
    private val _playerFailure = MutableStateFlow<PlayerFailureReport?>(null)
    private val _ready = MutableStateFlow(false)
    private val _iptvDomestic = MutableStateFlow<List<LiveChannel>>(emptyList())
    private val _iptvWorld = MutableStateFlow<List<LiveChannel>>(emptyList())
    private val _liveFavorites = MutableStateFlow<List<LiveChannel>>(emptyList())
    /** 频道 id → 是否有信号；只在探测出结果后才有 key，未探到的 id 不出现（UI 视为「暂按可用显示」） */
    private val _liveProbe = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    /** EPG 节目单：tvgId → 该频道所有节目（按开始时间升序），随 [refreshEpg] 刷新 */
    private val _epgPrograms = MutableStateFlow<Map<String, List<EpgProgram>>>(emptyMap())
    /** EPG 最近一次刷新结果（stale / error 供直播页提示，不只是一个节目表） */
    private val _epgResult = MutableStateFlow(EpgResult())

    /**
     * 直播源抓取服务。缓存按源分文件存（2.2.36 / M1：`iptv/<sha256(url)>.json` + 小索引
     * `iptv_index.json`，刷新单源只写它自己那份），抓取走 [Http.getWithMeta]（带条件请求），
     * 服务端没变就 304 复用缓存文本。[iptvCacheStore] 是旧整表 `iptv_cache.json`：
     * 首次加载/恢复时迁移来源，导出备份前由 [IptvService.exportLegacySnapshot] 写回最新快照，
     * 让备份包继续只含旧文件名、旧版本也能恢复。
     */
    private val iptvService = IptvService(iptvCacheStore, dir) { url, headers ->
        Http.getWithMeta(url, headers)
    }

    /**
     * EPG（XMLTV 节目单）抓取服务。缓存文件 [epgCacheStore] 存「解析后的节目索引 + 来源 URL + ETag/Last-Modified」，
     * 抓取走 [Http.getWithMetaParsed]（条件请求 + 流式解析，整份 XML 不进内存，超时按大文件放宽），
     * 服务端没变就 304 复用缓存索引。单源一份，内部自带互斥锁。
     */
    private val epgService = EpgService(epgCacheStore) { url, headers ->
        Http.getWithMetaParsed(url, headers, callTimeoutMs = Http.EPG_CALL_TIMEOUT_MS) { reader ->
            XmltvParser.parse(reader)
        }
    }

    /**
     * 直播信号探测编排。探测函数注入 [LiveProbe.isAlive]，缓存按频道 id 存 [liveProbeStore]。
     * 缓存 6 小时：进直播页不会每次对上千台重发请求。
     */
    private val liveProbeService = LiveProbeService(
        store = liveProbeStore,
        probe = { url -> LiveProbe.isAlive(url) },
        // 2.2.34（S4）：探测期间只追加 live_probe.wal，结束时合并回 live_probe.json 并清空。
        // 运行时文件，不进备份清单；异常退出后由 cached() 重放，恢复备份时随 invalidate 清掉。
        walFile = File(dir, "live_probe.wal"),
    )

    /** 当前在跑的探测 Job；重开页面/切栏目时先取消旧的，保证同一时刻只有一批在探 */
    private var probeJob: kotlinx.coroutines.Job? = null

    /**
     * 探测代际（B-04）：每次 startProbe/stopProbe 自增。
     *
     * `cancel()` 是协作式取消，旧 Job 的 `finally { flush() }` 仍可能在下一批启动后
     * 才执行；靠代际号让旧 Job 的所有写回（UI 表与缓存文件）自动失效。
     */
    @Volatile
    private var probeGeneration: Int = 0

    override val servers: StateFlow<List<SmbServer>> = _servers.asStateFlow()
    override val settings: StateFlow<AppSettings> = _settings.asStateFlow()
    override val library: StateFlow<LibrarySnapshot> = _library.asStateFlow()
    override val playback: StateFlow<List<PlaybackRecord>> = _playback.asStateFlow()
    override val scanJob: StateFlow<JobState> = _scanJob.asStateFlow()
    override val scrapeJob: StateFlow<JobState> = _scrapeJob.asStateFlow()
    override val libraryStorageFault: StateFlow<Boolean> = _libraryStorageFault.asStateFlow()
    override val scrapeFailures: StateFlow<Map<String, ScrapeFailure>> = _scrapeFailures.asStateFlow()
    override val libraryHealth: StateFlow<LibraryHealthReport> = _libraryHealth.asStateFlow()
    override val storageHealth: StateFlow<StorageHealthData> = _storageHealth.asStateFlow()
    override val playerFailure: StateFlow<PlayerFailureReport?> = _playerFailure.asStateFlow()
    override val ready: StateFlow<Boolean> = _ready.asStateFlow()
    override val iptvDomestic: StateFlow<List<LiveChannel>> = _iptvDomestic.asStateFlow()
    override val iptvWorld: StateFlow<List<LiveChannel>> = _iptvWorld.asStateFlow()
    override val liveFavorites: StateFlow<List<LiveChannel>> = _liveFavorites.asStateFlow()
    override val liveProbe: StateFlow<Map<String, Boolean>> = _liveProbe.asStateFlow()
    override val epgPrograms: StateFlow<Map<String, List<EpgProgram>>> = _epgPrograms.asStateFlow()
    override val epgResult: StateFlow<EpgResult> = _epgResult.asStateFlow()

    private val scanMutex = Mutex()
    private val scrapeMutex = Mutex()

    /** 串行化「导出快照 → 上传 NAS → 删临时文件」，避免并发刮削触发多次重叠上传（2.4.7 / S4） */
    private val imageCacheSyncMutex = Mutex()
    private val imageSyncLock = Any()
    private var imageSyncJob: Job? = null

    /** 最近一次成功推给 NAS 的库快照 md5：内容没变就不重复上传/触发预热（2.4.8） */
    @Volatile
    private var imageSyncDigest: String? = null

    /** 刮削中途落盘节流：SAVE_BATCH 条 + SAVE_MIN_INTERVAL_MS 时间窗双阈值（2.2.30 / S1） */
    private val scrapePacer = ScrapePacer(SAVE_BATCH, SAVE_MIN_INTERVAL_MS)

    /**
     * 刮削进度发射节流（2.3.9 / 审查 P2-6 表 P2-3）：旧实现每完成一条就写一次
     * `_scrapeJob.value`，上千条库会逐条发射 StateFlow 触发整页重组上千次。
     * 按 [SCRAPE_PROGRESS_MIN_INTERVAL_MS] 合并发射，最终 Done/Failed 仍无条件写一次。
     */
    private val scrapeProgressThrottle = ProgressEmitThrottle(SCRAPE_PROGRESS_MIN_INTERVAL_MS)
    private val settingsMutex = Mutex()
    /** EPG 刷新互斥：串行化「读缓存 → 抓取 → 写缓存」，并发刷新不会互相覆盖（审查 P1-7） */
    private val epgMutex = Mutex()
    /** 收藏落盘互斥：CAS 之后写「此刻的最新值」，避免并发落盘顺序倒置写回旧列表（审查 P1-15） */
    private val liveFavoritesMutex = Mutex()
    /** ready 提前放行后，UI 若已改过收藏，后台补读旧文件不得覆盖 */
    @Volatile
    private var liveFavoritesDirty = false
    /** EPG 刷新代际：只有最新一次刷新能写回状态流，旧请求晚到也不覆盖新结果 */
    private val epgGeneration = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * 保护 [_servers] 的「读 → 改 → 写回 → 落盘」整段（2.2.9 新增）。
     *
     * `saveServer` / `deleteServer` / `markServersScanned` 三者都是这个形状，而它们
     * 会被不同协程触发：扫描收尾打时间戳（`markServersScanned`）与用户在设置页
     * 「保存服务器」/「删除服务器」完全可能同时发生。后写者整份覆盖前者，于是
     * 「新加的服务器不见了」或「lastScanAt 丢了」——用户只能看到「刚加的 NAS 又没了」。
     * 设置那边早就有 [settingsMutex] 兜住同一类问题，服务器列表一直漏着。
     *
     * 用 [Mutex] 而不是 `_servers.update {}`：这三处都是「改完还要按同一份新值落盘」，
     * 只做 CAS 会让「谁去写盘、写哪一份」变得不确定。持有锁期间做 IO 与
     * [updateSettings] 的做法一致，且服务器列表变更频率极低。
     */
    private val serversMutex = Mutex()

    /** 两个文件的落盘闸门：同一份文件永远只有一个协程在写，旧快照不会覆盖新快照 */
    private val libraryGate = SaveGate()
    private val trackPrefGate = SaveGate()

    /**
     * Keystore 被重置、密文解不开的服务器 id。
     *
     * 这些条目在内存里保留原始密文，落盘时也原样写回，直到用户重新填写密码。
     * 否则「解密失败 → 空串 → seal 跳过空串 → 明文落盘」会把原密文永久覆盖。
     */
    private val passwordNeedsRefill =
        java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    /** 只保护「取快照 + 领版本号」这一步，不参与 IO */
    private val saveLock = Any()

    override suspend fun init() {
        withContext(Dispatchers.IO) {
            // 重新载入（冷启动 / 备份恢复）时先清空上一轮的待重填集合：恢复后的条目可能
            // 已经能用新 Keystore 解开，残留的旧 id 会让 persistServers() 把内存里的
            // 明文密码直接写盘（B-05）。
            // 上次备份恢复若在提交中途被杀，先把数据目录按恢复日志拉回导入前状态，
            // 再读取各 store；否则会把半套新数据读进内存（审查 2.2.27 P1）。
            backupManager.recoverInterruptedRestore()
            passwordNeedsRefill.clear()
            liveFavoritesDirty = false
            // 落盘时加密了 SMB 密码（见 SecretBox）；内存里保持明文，连接时要用。
            // 解不开的条目保留原始密文并登记，避免被空串回写覆盖（见 BUG-07）。
            _servers.value = serverStore.read(serversSerializer, emptyList()).map { stored ->
                val plain = SecretBox.tryOpen(stored.password)
                if (plain == null) {
                    passwordNeedsRefill += stored.id
                    Log.w(TAG, "服务器「${stored.name}」的密码解不开（Keystore 可能被重置），保留原密文待重填")
                    stored
                } else {
                    stored.copy(password = plain)
                }
            }
            _settings.value = settingsStore.read(AppSettings.serializer(), defaultSettings())
            _storageHealth.value = storageHealthStore.read()
            _playerFailure.value = playerFailureStore.read()
            publishLibrary(libraryStore.readAll())
            syncLibraryStorageFault()
            _playback.value = playbackJournal.load(
                playbackStore.read(playbackSerializer, emptyList()),
            )
            _trackPrefs.value = trackPrefStore.read(trackPrefSerializer, emptyList())
            // 首屏（首页海报墙 / 设置 / 播放记录）到这里已经齐了，立即放行启动层。
            //
            // 直播收藏与 EPG 缓存不是首屏数据：尤其 EPG 缓存是整份 XMLTV 解析后的
            // 节目索引，大的源有几十 MB，以前压着 ready 一起读，冷启动要多停在
            // 品牌页上等它；现在交给后台协程补，进直播页前通常已经就绪。
            _ready.value = true
            Log.i(TAG, "已载入 ${_servers.value.size} 个服务器、${_library.value.entries.size} 个条目")
            loadDeferredCaches()
        }
    }

    /**
     * ready 之后后台补读非首屏缓存：直播收藏与 EPG 节目单。
     *
     * 两处都带并发保护：ready 提前放行后，用户可能在补读完成前就点了收藏 / 刷新 EPG，
     * 旧文件内容绝不能反过来覆盖新状态。
     */
    private fun loadDeferredCaches() {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val saved = liveFavoritesStore.read(liveFavoritesSerializer, emptyList())
                liveFavoritesMutex.withLock {
                    if (!liveFavoritesDirty) _liveFavorites.value = saved
                }
            }.onFailure { Log.w(TAG, "读取直播收藏失败：${it.message}") }

            runCatching {
                val generation = epgGeneration.get()
                val url = _settings.value.epgUrl
                val cachedEpg = epgService.cached(url)
                epgMutex.withLock {
                    if (epgGeneration.get() == generation && _settings.value.epgUrl == url) {
                        _epgPrograms.value = cachedEpg?.programsByChannel ?: emptyMap()
                        _epgResult.value = cachedEpg ?: EpgResult()
                    }
                }
            }.onFailure { Log.w(TAG, "读取 EPG 缓存失败：${it.message}") }
        }
    }

    /**
     * 播放器数据源用的连接池。
     *
     * 必须与扫描共用同一个池：播放中的连接带着活动句柄，池会跳过回收；
     * 另起一个池等于让 ExoPlayer 独占一条连接，扫描时又要重建一次握手。
     */
    val smb: SmbPool get() = pool

    /** 播放器按 serverId 找回配置，拿到 host/端口/凭证 */
    fun serverOf(serverId: String): SmbServer? =
        _servers.value.firstOrNull { it.id == serverId }

    /** 构造期凭证来自 BuildConfig，用户填过则以用户为准 */
    private fun defaultSettings() = AppSettings(
        tmdbApiKey = BuildConfig.TMDB_API_KEY,
        tmdbReadToken = BuildConfig.TMDB_READ_TOKEN,
        fanartApiKey = BuildConfig.FANART_API_KEY,
    )

    /** 落盘前把密码加密：`servers.json` 被 root 或备份工具读走时拿不到明文 */
    private fun persistServers() {
        serverStore.write(
            serversSerializer,
            _servers.value.map { srv ->
                // 待重填的条目内存里仍是原始密文，原样写回，不做二次 seal、也不写空串
                if (srv.id in passwordNeedsRefill) srv else srv.copy(password = SecretBox.seal(srv.password))
            },
        )
    }

    // ---------------- 服务器 ----------------

    /**
     * 测试连接。
     *
     * 返回的**不一定是传进来的那台服务器**：WebDAV 的路径区分大小写，404 时会自动
     * 换大小写再试，试通了就把修好的那份返回给调用方保存。调用方要保存返回值，
     * 而不是自己手里那份原始参数，否则「测试通过」与「实际存下的配置」会不一致。
     */
    override suspend fun testServer(server: SmbServer, countHealth: Boolean): Result<SmbServer> = withContext(Dispatchers.IO) {
        val startedNs = System.nanoTime()
        val result = testServerNetwork(server)
        val elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
        val now = System.currentTimeMillis()
        val ok = result.isSuccess
        val error = result.exceptionOrNull()?.let { sanitizedErrorSummary(it) } ?: ""
        upsertServerRecord(server.id) { rec ->
            applyServerTest(rec, server.id, now, ok, elapsedMs, error, count = countHealth)
        }
        result
    }

    /** 实际执行连接测试（2.4.0 拆出，外层统一记录耗时与健康缓存）。 */
    private suspend fun testServerNetwork(server: SmbServer): Result<SmbServer> = withContext(Dispatchers.IO) {
        runCatching {
            when (server.protocol) {
                // 每个媒体库根目录都要实际列一次：某个根填错了当场暴露，不留到扫描时才发现
                StorageProtocol.SMB -> {
                    server.roots.forEach { root ->
                        pool.with(server) { conn ->
                            val items = conn.list(root.path)
                            Log.i(TAG, "连接成功：${server.display}/${server.share} 根「${root.path}」${items.size} 项")
                        }
                    }
                    server
                }

                StorageProtocol.WEBDAV -> {
                    try {
                        listDavRoots(server)
                        server
                    } catch (e: DavException) {
                        if (!e.notFound) throw e
                        // 从 SMB 切过来最常见的坑：SMB 不区分大小写，WebDAV 区分
                        val fixed = server.davRepairCase()
                        if (fixed == null) {
                            throw e.withHint(server.davNotFoundHint())
                        }
                        // 修完必须整根再验一遍：只是「某一段碰巧能列」不算通
                        try {
                            listDavRoots(fixed)
                        } catch (again: DavException) {
                            if (!again.notFound) throw again
                            throw again.withHint(fixed.davNotFoundHint())
                        }
                        Log.i(TAG, "已按服务器实际写法修正路径：${server.basePath} → ${fixed.basePath}")
                        fixed
                    }
                }

                // NFS：连一次 rpcbind/mountd/nfsd，逐根列一遍导出内容
                StorageProtocol.NFS -> {
                    NfsStorage(server).use { nfs ->
                        server.roots.forEach { root ->
                            val items = nfs.list(root.path)
                            Log.i(TAG, "连接成功：${server.nfsUrl} 根「${root.path}」${items.size} 项")
                        }
                    }
                    server
                }

                // 本地 / USB：确认根目录存在且可读，逐根列一遍（2.4.16）
                StorageProtocol.LOCAL -> {
                    val base = LocalPaths.resolve(server.localRootPath, "")
                    if (!base.isDirectory) throw java.io.IOException("目录不存在或不是文件夹：${base.path}")
                    LocalStorage(server).use { local ->
                        server.roots.forEach { root ->
                            val items = local.list(root.path)
                            Log.i(TAG, "连接成功：本地 ${base.path} 根「${root.path}」${items.size} 项")
                        }
                    }
                    server
                }
            }
        }
    }

    private fun listDavRoots(server: SmbServer) = WebDavStorage(server).use { dav ->
        server.roots.forEach { root ->
            val items = dav.list(root.path)
            Log.i(TAG, "连接成功：${server.baseUrl} 根「${root.path}」${items.size} 项")
        }
    }

    // 测速时挑的文件下限与读取量。8MB 足够摊平首包抖动；太大会让用户干等好几秒，
    // 设置页点一下「测试」不该变成跑一次完整带宽测试。常量在类尾的 companion 里。

    override suspend fun measureThroughput(server: SmbServer): ThroughputSample? =
        withContext(Dispatchers.IO) {
            val sample = runCatching {
                when (server.protocol) {
                    StorageProtocol.SMB -> measureSmbThroughput(server)
                    StorageProtocol.WEBDAV -> measureDavThroughput(server)
                    StorageProtocol.NFS -> measureNfsThroughput(server)
                    StorageProtocol.LOCAL -> measureLocalThroughput(server)
                }
            }.onFailure { Log.w(TAG, "测速失败（不影响连通性结论）：${it.message}") }
                .getOrNull()
            if (sample != null) {
                upsertServerRecord(server.id) { rec ->
                    applyServerThroughput(
                        existing = rec,
                        serverId = server.id,
                        now = System.currentTimeMillis(),
                        mbPerSec = sample.mbPerSec,
                        bytesRead = sample.bytesRead,
                        elapsedMs = sample.elapsedMs,
                    )
                }
            }
            sample
        }

    /** 挑一个够大的视频文件，从 0 顺序读 [SPEED_SAMPLE_BYTES]，按耗时算 MB/s。 */
    private fun measureSmbThroughput(server: SmbServer): ThroughputSample? {
        val target = pickSpeedFileSmb(server) ?: return null
        val bytes = ByteArray(SPEED_SAMPLE_BYTES.toInt())
        return pool.with(server) { conn ->
            conn.open(target.first).use { file ->
                val start = System.nanoTime()
                var read = 0L
                var got = 0L
                while (read < SPEED_SAMPLE_BYTES) {
                    val n = file.read(read, bytes, 0, bytes.size)
                    if (n <= 0) break
                    read += n
                    got += n
                }
                val elapsedMs = (System.nanoTime() - start) / 1_000_000L
                if (got <= 0 || elapsedMs <= 0) return@use null
                ThroughputSample(
                    mbPerSec = got / 1_000_000.0 / (elapsedMs / 1000.0),
                    bytesRead = got,
                    elapsedMs = elapsedMs,
                    samplePath = target.first,
                )
            }
        }
    }

    private fun measureDavThroughput(server: SmbServer): ThroughputSample? {
        val target = pickSpeedFileDav(server) ?: return null
        val url = server.davUrl(target.first)
        val range = "0-${SPEED_SAMPLE_BYTES - 1}"
        val headers = buildMap {
            putAll(server.davRequestHeaders())
            put("Range", "bytes=$range")
            put("User-Agent", "ElevenTV/2.0")
        }
        val start = System.nanoTime()
        val resp = DavHttp.exchange(url, "GET", null, headers, 15_000, 30_000, server.tlsFingerprint)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
        if (resp.body.isEmpty() || elapsedMs <= 0) return null
        return ThroughputSample(
            mbPerSec = resp.body.size / 1_000_000.0 / (elapsedMs / 1000.0),
            bytesRead = resp.body.size.toLong(),
            elapsedMs = elapsedMs,
            samplePath = target.first,
        )
    }

    /**
     * 找一个 ≥ 测速量的视频文件，返回（共享内相对路径, 大小）。
     *
     * 根目录经常是分类目录（`/影视`、`/media`），一层 list 到的全是文件夹、没有
     * 视频文件。所以 BFS 向下探最多 [SPEED_MAX_DEPTH] 层，每层限 [SPEED_MAX_LISTED]
     * 个目录项（防止某个巨型目录把测试拖成几十秒）；每层就挑到够大的立刻返回，
     * 不必遍历全库——测速只取一段样本，不用找到"最大"的那个。
     */
    private fun pickSpeedFileSmb(server: SmbServer): Pair<String, Long>? {
        return pool.with(server) { conn ->
            bfsSpeedFile(server.roots.map { it.path }) { dir ->
                conn.list(dir).map { SpeedItem(it.name, it.isDirectory, it.sizeBytes) }
            }
        }
    }

    private fun pickSpeedFileDav(server: SmbServer): Pair<String, Long>? {
        return WebDavStorage(server).use { dav ->
            bfsSpeedFile(server.roots.map { it.path }) { dir ->
                dav.list(dir).map { SpeedItem(it.name, it.isDirectory, it.sizeBytes) }
            }
        }
    }

    private fun pickSpeedFileNfs(server: SmbServer): Pair<String, Long>? {
        return NfsStorage(server).use { nfs ->
            bfsSpeedFile(server.roots.map { it.path }) { dir ->
                nfs.list(dir).map { SpeedItem(it.name, it.isDirectory, it.sizeBytes) }
            }
        }
    }

    private fun pickSpeedFileLocal(server: SmbServer): Pair<String, Long>? {
        return LocalStorage(server).use { local ->
            bfsSpeedFile(server.roots.map { it.path }) { dir ->
                local.list(dir).map { SpeedItem(it.name, it.isDirectory, it.sizeBytes) }
            }
        }
    }

    /** 本地 / USB 测速：BFS 挑一个视频文件，顺序读满样本量算 MB/s（2.4.16） */
    private fun measureLocalThroughput(server: SmbServer): ThroughputSample? {
        val target = pickSpeedFileLocal(server) ?: return null
        val file = LocalPaths.resolve(server.localRootPath, target.first)
        if (!file.isFile) return null
        val bytes = ByteArray(SPEED_SAMPLE_BYTES.toInt())
        return runCatching {
            file.inputStream().use { input ->
                val start = System.nanoTime()
                var got = 0L
                while (got < SPEED_SAMPLE_BYTES) {
                    val n = input.read(bytes, 0, minOf(bytes.size.toLong(), SPEED_SAMPLE_BYTES - got).toInt())
                    if (n <= 0) break
                    got += n
                }
                val elapsedMs = (System.nanoTime() - start) / 1_000_000L
                if (got <= 0 || elapsedMs <= 0) return null
                ThroughputSample(
                    mbPerSec = got / 1_000_000.0 / (elapsedMs / 1000.0),
                    bytesRead = got,
                    elapsedMs = elapsedMs,
                    samplePath = target.first,
                )
            }
        }.getOrNull()
    }

    /** NFS 测速：同一会话里先 BFS 挑文件，再按 READ 分块读满样本量 */
    private fun measureNfsThroughput(server: SmbServer): ThroughputSample? {
        val target = pickSpeedFileNfs(server) ?: return null
        val bytes = ByteArray(SPEED_SAMPLE_BYTES.toInt())
        return NfsStorage(server).use { nfs ->
            nfs.open(target.first).use { file ->
                val start = System.nanoTime()
                var read = 0L
                var got = 0L
                while (read < SPEED_SAMPLE_BYTES) {
                    val n = file.read(read, bytes, 0, bytes.size)
                    if (n <= 0) break
                    read += n
                    got += n
                }
                val elapsedMs = (System.nanoTime() - start) / 1_000_000L
                if (got <= 0 || elapsedMs <= 0) return@use null
                ThroughputSample(
                    mbPerSec = got / 1_000_000.0 / (elapsedMs / 1000.0),
                    bytesRead = got,
                    elapsedMs = elapsedMs,
                    samplePath = target.first,
                )
            }
        }
    }

    /**
     * 泛型 BFS：[listDir] 把某目录列成 [SpeedItem]，向下探找第一个够大的视频文件。
     * 用 [kotlin.collections.ArrayDeque] 当队列；每层只处理前 [SPEED_MAX_LISTED] 项，
     * 保证"点一下测试"不会跑成全库扫描。
     */
    private fun bfsSpeedFile(
        rootPaths: List<String>,
        listDir: (String) -> List<SpeedItem>,
    ): Pair<String, Long>? {
        // 队列元素：(当前目录, 深度)；0 = 根
        val queue = ArrayDeque<Pair<String, Int>>()
        rootPaths.forEach { queue.addLast(it to 0) }
        while (queue.isNotEmpty()) {
            val (dir, depth) = queue.removeFirst()
            val items = runCatching { listDir(dir) }.getOrNull() ?: continue
            // 本层里的视频文件。
            // 门槛故意放得很松：很多 WebDAV 服务器（QNAP / Synology）的 PROPFIND
            // 不返回 getcontentlength，列目录拿到的 sizeBytes 全是 0。若按 8MB 硬门槛，
            // 这些共享会「一个都选不出」→ 测速永远显示「没有足够大的文件」。
            // 所以 size==0（未知）的文件照样放行；已知 < 1MB 的残片才排除。
            // 真正"够不够长"交给读取端：读不到 8MB 就按实际读到的算，够用即可。
            val candidates = items.filter {
                !it.isDirectory &&
                    it.name.substringAfterLast('.', "").lowercase() in FilenameParser.VIDEO_EXTENSIONS &&
                    (it.sizeBytes == 0L || it.sizeBytes >= SPEED_MIN_FILE_BYTES)
            }
            if (candidates.isNotEmpty()) {
                // size 未知的（全 0）时 maxBy 无所谓，取任意一条能读的路径即可
                val top = candidates.maxBy { it.sizeBytes }
                return joinPath(dir, top.name) to top.sizeBytes
            }
            // 没有合适文件且还能再下探：把子目录入队（每层只取前 N 个，控制请求数）
            if (depth < SPEED_MAX_DEPTH - 1) {
                items.filter { it.isDirectory }.take(SPEED_MAX_LISTED)
                    .forEach { queue.addLast(joinPath(dir, it.name) to (depth + 1)) }
            }
        }
        return null
    }

    /** 列目录用的最小公共结构：BFS 只需要这三个字段，SMB 与 WebDAV 的列目录结果都映射到它 */
    private data class SpeedItem(
        val name: String,
        val isDirectory: Boolean,
        val sizeBytes: Long,
    )

    /** 拼接共享内相对路径：根路径可能为空（共享根直接放文件），避免多出一个斜杠 */
    private fun joinPath(dir: String, name: String): String {
        val base = dir.trim('/')
        return if (base.isEmpty()) name else "$base/$name"
    }

    override suspend fun browse(server: SmbServer, path: String): Result<List<SmbEntry>> =
        withContext(Dispatchers.IO) {
            runCatching {
                when (server.protocol) {
                    StorageProtocol.SMB -> pool.with(server) { conn -> conn.list(path) }
                    // 引导页的目录选择对三种协议共用：统一成 SmbEntry（只是字段容器）
                    StorageProtocol.WEBDAV -> WebDavStorage(server).use { dav ->
                        dav.list(path).map {
                            SmbEntry(
                                name = it.name,
                                isDirectory = it.isDirectory,
                                sizeBytes = it.sizeBytes,
                                modifiedAt = it.modifiedAt,
                                createdAt = it.createdAt,
                            )
                        }
                    }
                    StorageProtocol.NFS -> NfsStorage(server).use { nfs ->
                        nfs.list(path).map {
                            SmbEntry(
                                name = it.name,
                                isDirectory = it.isDirectory,
                                sizeBytes = it.sizeBytes,
                                modifiedAt = it.modifiedAt,
                                createdAt = it.createdAt,
                            )
                        }
                    }
                    StorageProtocol.LOCAL -> LocalStorage(server).use { local ->
                        local.list(path).map {
                            SmbEntry(
                                name = it.name,
                                isDirectory = it.isDirectory,
                                sizeBytes = it.sizeBytes,
                                modifiedAt = it.modifiedAt,
                                createdAt = it.createdAt,
                            )
                        }
                    }
                }
            }
        }

    override suspend fun saveServer(server: SmbServer) = withContext(Dispatchers.IO) {
        serversMutex.withLock {
            // 2.4.17：保留用户排好的顺序——编辑已有条目原位替换，新增追加到末尾，
            // 不再按名称重排（否则「上移/下移」刚调好，一编辑就被打回字母序）
            _servers.value = upsertServerOrder(_servers.value, server)
            // 用户重新保存过该服务器（通常就是来重填密码的），原密文可以安全替换
            passwordNeedsRefill -= server.id
            persistServers()
        }
        // 连接参数可能变了，旧连接作废
        pool.invalidate(server.id)
    }

    override suspend fun moveServer(id: String, delta: Int) = withContext(Dispatchers.IO) {
        serversMutex.withLock {
            val next = moveServerOrder(_servers.value, id, delta)
            if (next === _servers.value) return@withLock
            _servers.value = next
            persistServers()
        }
    }

    override suspend fun deleteServer(id: String) = withContext(Dispatchers.IO) {
        // 下面会不可逆地裁剪媒体库与播放记录，先各留一份备份（与 scan() 一致）
        libraryStore.backup()
        playbackStore.backup()
        trackPrefStore.backup()
        // 服务器列表的读-改-写整段进锁：扫描收尾的 markServersScanned 可能正在打时间戳，
        // 两边各自「读旧值、算新值、赋值」会让先写的那个人的改动凭空消失
        serversMutex.withLock {
            passwordNeedsRefill -= id
            _servers.value = _servers.value.filterNot { it.id == id }
            persistServers()
        }

        // 该服务器的条目一并下架，否则首页会出现点不开的幽灵卡片。
        //
        // 注意是「裁剪文件」而不是「整条过滤」：同一个条目可能同时有 A、B 两台服务器的
        // 文件（同一部剧分两次下载/两台 NAS 各放几季）。以前只要有一个文件在别的服务器上
        // 就整条保留，于是那些指向已删服务器的集还留在详情页里，点播放必然「找不到文件」。
        val remaining = _library.value.entries.mapNotNull { entry ->
            val kept = entry.files.filterNot { it.serverId == id }
            when {
                kept.isEmpty() -> null                       // 整条都属于这台服务器
                kept.size == entry.files.size -> entry        // 与这台服务器无关
                else -> entry.copy(files = kept)
            }
        }

        // 被裁掉的文件对应的播放记录也要清：entryId 还在，但 fileId 已经不存在了，
        // 详情页会显示「继续观看」却找不到那一集
        val aliveEntryIds = remaining.mapTo(HashSet()) { it.id }
        val aliveFileIds = remaining.flatMapTo(HashSet()) { e -> e.files.map { it.id } }

        publishLibrary(remaining)
        // P1-1：必须走 update{}（CAS）。删服务器时播放器/设置页可能正在并发写进度或轨道偏好，
        // 「读 value → 过滤 → 直接赋值」会把期间写入的新记录整份覆盖掉。
        _playback.update { list ->
            list.filter { rec -> rec.entryId in aliveEntryIds && rec.fileId in aliveFileIds }
        }
        _trackPrefs.update { list -> list.filter { it.fileId in aliveFileIds } }
        saveLibrary()
        savePlayback()
        saveTrackPrefs()
        updateStorageHealth { data ->
            data.copy(servers = data.servers.filterNot { it.serverId == id })
        }
        pool.invalidate(id)
    }

    // ---------------- 设置 ----------------

    /**
     * 改设置。
     *
     * 整段（读 → 变换 → 写盘）必须串行：设置页和播放器都会改设置（切换解码器、字幕样式），
     * 并发时「读-改-写」会丢更新，还会出现「旧快照后写盘」把新值盖回去。
     * 设置改动频率极低，用互斥锁的代价可以忽略。
     */
    override suspend fun updateSettings(transform: (AppSettings) -> AppSettings) {
        withContext(Dispatchers.IO) {
            settingsMutex.withLock {
                val next = transform(_settings.value)
                _settings.value = next
                settingsStore.write(AppSettings.serializer(), next)
            }
        }
    }

    // ---------------- 扫描 ----------------

    override suspend fun scan(forceFull: Boolean) {
        if (!scanMutex.tryLock()) return
        try {
            val startedAt = System.currentTimeMillis()
            val servers = _servers.value
            if (servers.isEmpty()) {
                _scanJob.value = JobState(JobStatus.Failed, error = text(TextId.SCAN_NO_SERVER))
                return
            }
            // 2.1.89 起服务器可以单独停用（同一台 NAS 只留 SMB 或只留 WebDAV）。
            // 扫描是「整表重建」：全部停用时 Scanner 一个目录都不遍历，结果就是空库，
            // 写盘会把媒体库和刮削结果一起抹掉。这里必须中止，而不是让它「成功」清空。
            if (servers.none { it.enabled }) {
                _scanJob.value = JobState(
                    JobStatus.Failed,
                    error = text(TextId.SCAN_ALL_DISABLED),
                )
                return
            }

            _scanJob.value = JobState(JobStatus.Running, text(TextId.SCAN_CONNECTING))
            val previous = _library.value.entries
            // 用「共享文件」而不是 id 来认领上一轮的刮削结果：文件路径是稳定的，
            // 而 id 依赖归并结果（季数、命名写法一变，历史实现算出的 id 就会漂移）
            val previousByFile = HashMap<String, LibraryEntry>()
            for (old in previous) for (f in old.files) previousByFile[f.id] = old
            // 按 id 建索引：下面每个新条目都要回查旧条目，线性扫整库是 O(F×P)
            val previousById = previous.associateBy { it.id }

            // 增量扫描：读上一份目录树索引（命中指纹的目录本轮不再 list）。
            // 2.3.1 / L3：SQLite 按目录增量写；索引作废（版本不符/损坏）或距上次全检超过
            // 7 天时强制全量——M4 的深层 TTL 会让稳定子树长期不刷新 verifiedAt，定期全检
            // 是防漏扫的最后一道兜底。forceFull（全量重扫入口）同样跳过增量。
            val nowMs = System.currentTimeMillis()
            val loaded = if (forceFull) null else runCatching { scanIndexStore.load() }.getOrNull()
            val periodicDue = loaded != null && needsPeriodicFullCheck(
                scanIndexStore.lastFullCheckAt(),
                nowMs,
            )
            val isFullCheck = forceFull || loaded == null || !loaded.usable || periodicDue
            val oldSnapshot = if (isFullCheck) null else loaded.snapshot
            val onScanProgress: (com.eleventv.tv.data.scan.ScanProgress) -> Unit = { p ->
                _scanJob.value = JobState(
                    status = JobStatus.Running,
                    message = text(TextId.SCAN_PROGRESS_PATH, p.currentPath.takeLast(48)),
                    current = p.scanned,
                    total = 0,
                )
            }
            val result = Scanner(pool).scan(
                servers,
                _settings.value,
                onScanProgress,
                oldSnapshot,
                // 上一轮媒体库为空（首次扫描 / 恢复备份后）时不能复用快照里的 NFO 读取记录：
                // 没有旧条目可以继承元数据，必须重新读一遍 NFO 才能导入（P-01）
                reuseNfo = previous.isNotEmpty(),
                // 2.3.10（F-30）：SQLite 索引拆列后 files 懒解码，回放到某目录时才按需读该行
                loadSnapshotFiles = if (isFullCheck) null else loaded.loadFiles,
                // 2.4.10 审查 P3-1：回放整棵子树时批量读取解码，避免每目录一次查询/加锁
                loadSnapshotFilesBatch = if (isFullCheck) null else loaded.loadFilesBatch,
            )
            // 扫描是整表重建；刮削结果必须继承下来，否则每扫一次海报就全掉，
            // 又得重刮——网络不稳时就会永远停在「只刮到一部分」的状态
            val inherited = result.entries.map { entry ->
                // 一个 bucket 可能同时与多条旧条目有交集（归并规则变了），取交集最多的那条
                val oldId = entry.files.mapNotNull { previousByFile[it.id] }
                    .groupingBy { it.id }.eachCount()
                    .maxByOrNull { it.value }?.key
                entry.inheritScrape(oldId?.let { previousById[it] })
            }
            // 本地 NFO 导入：NFO 里有的字段覆盖继承来的旧值，并标记为已刮削。
            // 放在 inheritScrape 之后：重新扫描时 NFO 优先于上一轮刮削结果。
            val fresh = if (_settings.value.nfoImportEnabled && result.nfoByPath.isNotEmpty()) {
                NfoImporter.apply(inherited, result.nfoByPath, System.currentTimeMillis())
            } else {
                inherited
            }

            // 到这里为止，「整库重建」还是不可逆的：下面一写盘，上一份媒体库（含全部
            // 刮削结果）就没了。所以先做两件事。
            //
            // 1) 整库清零时不动旧库。启动时会自动扫一次（autoScanOnStart），
            //    NAS 没连上 / 共享名填错 / 权限变了的时候，扫描会「成功」地返回 0 条，
            //    于是在启动瞬间把用户攒了几百部的库覆盖成空——重启一次库就空了，
            //    正是这个原因。读不到东西该报错，不该当成「用户把片子删光了」。
            // 首次扫描（previous 为空）时也必须拦住：NAS 临时不可达会把库写成空的，
            // 界面却显示「扫描完成：0 部」，用户分不清是失败还是真的没片子。
            if (fresh.isEmpty()) {
                _scanJob.value = JobState(
                    status = JobStatus.Failed,
                    error = AppText.Join(
                        buildList {
                            add(text(TextId.SCAN_EMPTY_BASE))
                            if (result.failedDirs > 0) {
                                add(countText(TextId.SCAN_EMPTY_FAILED_DIRS, result.failedDirs))
                            }
                            add(
                                if (previous.isNotEmpty()) {
                                    text(TextId.SCAN_EMPTY_KEPT)
                                } else {
                                    text(TextId.SCAN_EMPTY_NO_KEPT)
                                },
                            )
                            add(text(TextId.SCAN_EMPTY_TAIL))
                        },
                    ),
                    details = result.failedDirPaths,
                )
                updateStorageHealth { data ->
                    data.copy(
                        scan = ScanHealthRecord(
                            at = System.currentTimeMillis(),
                            ok = false,
                            failedDirs = result.failedDirPaths,
                            skippedDeepDirs = result.skippedDeepDirs,
                            entryCount = previous.size,
                        ),
                    )
                }
                return
            }

            // 2) 有目录读失败时做增量合并：这次没见到的旧条目原样留着。
            //    「网络抖一下，库里少一半」和「真的删了几部片」在扫描结果里长得一模一样，
            //    而前者是可恢复的、后者下次干净扫描就能收敛——所以宁可多留一次。
            //
            //    2.2.9：层级超限被跳过的目录（skippedDeepDirs）也走这条分支。它们里面的
            //    片子这次确实没扫到，若照常整表重建，这些条目会凭空从库里消失；
            //    这与「读失败」的后果一样，只是原因不同（一个是网络，一个是库太深）。
            //    注意两者的**后续影响**不同：超深不该阻止快照落盘（见下面的写快照分支）。
            val entries = if (result.failedDirs > 0 || result.skippedDeepDirs > 0) {
                val seen = fresh.flatMapTo(HashSet()) { e -> e.files.map { it.id } }
                // fresh.none { it.id == old.id } 是 O(F×P)，换成一次建索引的 O(1) 查找
                val freshIds = fresh.mapTo(HashSet()) { it.id }
                val kept = previous.filter { old ->
                    old.id !in freshIds && old.files.none { it.id in seen }
                }
                if (kept.isNotEmpty()) {
                    Log.w(
                        TAG,
                        "${result.failedDirs} 个目录读取失败、${result.skippedDeepDirs} 个目录层级超限，" +
                            "保留 ${kept.size} 条上次扫描的条目",
                    )
                }
                (fresh + kept).sortedByDescending { it.addedAt }
            } else {
                fresh
            }

            // 强制合并：扫描阶段按文件名归一化分桶，同名不同写法（蓝色星球 vs 蓝色星球2、
            // 前缀带不带季号）会被拆成多条。这里按「同 TMDB id 优先、归一化剧名兜底」
            // 把同一部剧收拢回一条，再走 remapPlayback 把播放记录按文件路径挂回。
            val mergedEntries = mergeEntries(entries)

            // 2.3.10（审查 四.2 / F-29）：只在媒体库内容真的会变化时才整库备份。
            // 旧逻辑每轮扫描开头无条件 checkpoint + 复制整库，无变更扫描也有固定 IO；
            // 破坏性操作（删除服务器、清刮削等）各自在改数据前仍有独立备份。
            if (libraryContentChanged(previous, mergedEntries)) libraryStore.backup()
            publishLibrary(mergedEntries)
            // 三份落盘各拿一个 Job，置 Done 之前 join 一次（见 saveLibrary 的注释）。
            // 只 join 自己发起的这三个：remapPlayback / remapTrackPrefs 内部按需触发的
            // 那几笔走同一个 SaveGate 与同一份最新快照，这里最后这笔一定会把它们覆盖掉，
            // 版本号闸门保证「磁盘上不会留下更旧的一份」。
            val saves = ArrayList<Job>(3)
            saves += saveLibrary()
            remapPlayback(mergedEntries)
            remapTrackPrefs(mergedEntries)
            saves += savePlayback()
            saves += saveTrackPrefs()
            // 代价是几十毫秒；换来「Done 即已持久化」，杀进程不再丢整表重建的结果
            saves.joinAll()

            val scraped = mergedEntries.count { it.scraped }
            val nfoCount = mergedEntries.count { it.nfoImported }
            _scanJob.value = JobState(
                status = JobStatus.Done,
                message = AppText.Join(
                    buildList {
                        // 条数必须取合并后的：mergeEntries 会把「同名多季 / 同一部剧的多个版本」
                        // 收成一条，用合并前的 entries.size 报总数，就和界面「已识别条目」
                        // （= library.entries.size）对不上，看着像扫描丢了片子（实测 349 vs 338）
                        add(text(TextId.SCAN_DONE_BASE, mergedEntries.size, scraped))
                        if (nfoCount > 0) {
                            add(text(TextId.SCAN_DONE_NFO, nfoCount))
                        }
                        // 目录读失败必须说出来：以前静默跳过，用户只看到「片子少了」
                        if (result.failedDirs > 0) {
                            add(countText(TextId.SCAN_DONE_FAILED_DIRS, result.failedDirs))
                        }
                        // 层级超限单独报，且措辞不同：这是「库比 App 能翻的层数深」，不是故障。
                        // 以前混进上面那句里，库深 >8 的用户每次扫描都看到「结果可能不完整」，
                        // 真出故障时反而看不出区别。
                        if (result.skippedDeepDirs > 0) {
                            add(countText(TextId.SCAN_DONE_DEEP_DIRS, result.skippedDeepDirs))
                        }
                        add(
                            text(
                                TextId.SCAN_DONE_ELAPSED,
                                (System.currentTimeMillis() - startedAt) / 1000,
                            ),
                        )
                    },
                ),
                details = result.failedDirPaths,
            )

            // 存下本轮的目录指纹快照，供下次增量扫描比对。
            // 只在「没有目录读取失败」时写：快照代表「此刻的完整目录树」，
            // 一旦有失败目录（网络抖、权限变更），结果不完整，写进去会让下次
            // 误判这些目录「没变」而漏扫新片——宁可让下次全量，不拿残缺快照冒险。
            //
            // 2.2.9：层级超限被跳过的目录**不**阻止写快照。它们的子树本来就没被遍历过，
            // 快照里压根没有那些目录的条目，下次扫描会照旧走到同一层再跳过——
            // 既不漏扫，也不会把「库太深」这件事固化成「每次全量」。
            if (result.failedDirs == 0) {
                // 2.3.1 / L3：按目录增量写；只有本轮是全检（forceFull / 首次 / 索引作废 /
                // 定期到期）才刷新「上次全检时间」，增量轮不动它，保证 7 天调度不被增量轮重置。
                scanIndexStore.write(
                    result.newSnapshot,
                    fullCheckAt = if (isFullCheck) System.currentTimeMillis() else null,
                )
            }
            // 2.4.0：记录最近扫描摘要（失败目录/层级跳过/条目数）供健康中心与 NAS 面板展示；
            // 即使有目录失败也记录 —— 它正是「需要处理的问题」，下次成功扫描再覆盖。
            updateStorageHealth { data ->
                data.copy(
                    scan = ScanHealthRecord(
                        at = System.currentTimeMillis(),
                        ok = result.failedDirs == 0,
                        failedDirs = result.failedDirPaths,
                        skippedDeepDirs = result.skippedDeepDirs,
                        entryCount = mergedEntries.size,
                    ),
                )
            }

            // 扫描成功，给所有启用的服务器打上「最近扫描」时间戳。
            // 放在 Done 之后：失败分支（fresh 空 / 目录全失败）不会走到这里，
            // 那些「没真正扫到内容」的轮次不该更新这个时间。
            markServersScanned()

            // 判据用 mergedEntries 而不是合并前的 entries（2.2.9）：合并后的列表才是
            // 真正入库的那份，和上面「扫描完成：N 部」的口径也一致。合并前为空而合并后
            // 非空虽不可能，但反过来（合并前非空、合并后也非空）只是巧合地一致——
            // 这里统一成同一份数据，避免以后改归并规则时又出现两个口径。
            if (_settings.value.autoScrapeAfterScan && mergedEntries.isNotEmpty()) {
                scrapeAll(force = false)
            }
        } catch (e: CancellationException) {
            // 用户点「停止扫描」触发的取消不是失败：置 Idle 而不是 Failed，
            // 否则首页空库分支会把「扫描失败」四个字甩给用户，像出了故障。
            // 这里也不写盘（取消发生在 backup/saveLibrary 之前），媒体库保持不变。
            _scanJob.value = JobState(JobStatus.Idle, message = text(TextId.SCAN_STOPPED))
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "扫描失败", e)
            updateStorageHealth { data ->
                data.copy(
                    scan = ScanHealthRecord(
                        at = System.currentTimeMillis(),
                        ok = false,
                        entryCount = _library.value.entries.size,
                    ),
                )
            }
            _scanJob.value = JobState(
                JobStatus.Failed,
                error = e.userText() ?: e.message?.let { AppText.Raw(it) } ?: text(TextId.SCAN_FAILED),
            )
        } finally {
            scanMutex.unlock()
        }
    }

    /**
     * 扫描成功后，给所有启用的服务器打上「最近扫描」时间戳。
     *
     * 只更新 [SmbServer.lastScanAt]，不动其它字段；停用的服务器不参与扫描，时间戳也不动。
     * 写盘复用 [persistServers]（含密码 seal 逻辑），保证和手动保存服务器的路径一致。
     */
    private suspend fun markServersScanned() = withContext(Dispatchers.IO) {
        serversMutex.withLock {
            val now = System.currentTimeMillis()
            val marked = _servers.value.map { server ->
                if (server.enabled && server.lastScanAt != now) server.copy(lastScanAt = now) else server
            }
            if (marked != _servers.value) {
                _servers.value = marked
                    persistServers()
            }
        }
    }

    // ---------------- 刮削 ----------------

    /**
     * 刮削收尾后把最新 `library.db` 推给图片反代（NAS），触发缓存预热（2.4.7）。
     *
     * 只在用户配了自建反代前缀时启用；官方直连 / 空配置直接跳过。全程 fire-and-forget：
     * 取一致快照走 [LibraryStore.exportSnapshot]（内部 checkpoint，不会读到写一半的 WAL），
     * 上传失败只记日志，绝不影响刮削结果。快照是临时文件，上传后删除。
     *
     * 2.4.8 增强：
     * - **防抖**：连续重刮多条时，5 秒窗口内只跑最后一次（取消上一次待执行的 job）；
     * - **内容去重**：快照 md5 与上次成功上传相同则跳过（避免无变化的重复上传+预热）；
     * - **端点回退**：只配了 Fanart 反代前缀（[AppSettings.fanartImageBaseUrl]）时也能推；
     * - **令牌**：配置了 [AppSettings.imageSyncToken] 时带 `X-Sync-Token` 头。
     */
    private fun notifyImageCacheAfterScrape() {
        val settings = _settings.value
        val endpoint = ImageCacheSync.endpointFrom(settings.imageBaseUrl)
            ?: ImageCacheSync.endpointFrom(settings.fanartImageBaseUrl)
            ?: return
        val token = settings.imageSyncToken
        synchronized(imageSyncLock) {
            imageSyncJob?.cancel()
            imageSyncJob = scope.launch(Dispatchers.IO) {
                runCatching {
                    delay(IMAGE_SYNC_DEBOUNCE_MS)
                    imageCacheSyncMutex.withLock {
                        when (val snap = libraryStore.exportSnapshot()) {
                            is LibraryExportSnapshot.Ready -> {
                                try {
                                    val digest = ImageCacheSync.digestOf(snap.file)
                                    if (digest != null && digest == imageSyncDigest) {
                                        Log.i(TAG, "图片缓存同步：库内容未变，跳过上传")
                                    } else if (ImageCacheSync.upload(endpoint, snap.file, token = token)) {
                                        if (digest != null) imageSyncDigest = digest
                                    }
                                } finally {
                                    runCatching { snap.file.delete() }
                                }
                            }
                            else -> Unit
                        }
                    }
                }.onFailure { Log.w(TAG, "图片缓存同步失败：${it.message}") }
            }
        }
    }

    override suspend fun scrapeAll(force: Boolean) {
        if (!scrapeMutex.tryLock()) return
        try {
            // 每轮开始先清掉上一轮的原因，避免清单里混着已经刮成功的旧条目
            _scrapeFailures.value = emptyMap()
            refreshLibraryHealth()
            // 前置自检：源码包不再内置 TMDB 凭证，没填 Key 时 tmdbGet 连请求都不发，
            // 整库空跑一遍只会报「检查网络」。这里直接给出可行动的提示。
            if (!TmdbSource.hasCredentials(_settings.value)) {
                _scrapeJob.value = JobState(
                    JobStatus.Failed,
                    error = text(TextId.SCRAPE_NO_KEY),
                )
                return
            }

            // 手动锁定匹配的条目跳过：它们的元数据由用户决定，force 也不该覆盖；
            // 解除锁定后的条目（matchUnlocked）即使已 scraped 也要重新纳入自动匹配
            val targets = _library.value.entries
                .filter { (force || !it.scraped || it.matchUnlocked) && !it.matchLocked }
            if (targets.isEmpty()) {
                _scrapeJob.value = JobState(JobStatus.Done, text(TextId.SCRAPE_ALL_DONE))
                return
            }

            _scrapeJob.value = JobState(JobStatus.Running, text(TextId.SCRAPE_PREPARING), 0, targets.size)
            val scraper = Scraper(_settings.value)
            val done = AtomicInteger(0)
            val merged = ConcurrentHashMap<String, LibraryEntry>()
            // 成功判据用「时间戳是否被本次刷新」。不能看 `it.scraped`（= scrapedAt > 0）：
            // force 刮削的目标本来就全都刮过一遍，于是成功数恒等于总数——断网时界面也报
            // 「成功 200/200」，401/429 的失败原因分支永远进不去。
            val startedAt = System.currentTimeMillis()
            val perfBefore = PerfStats.snapshot()
            val perfStartedNs = System.nanoTime()
            scrapePacer.reset()
            scrapeProgressThrottle.reset()

            // 固定 MAX_SCRAPE_CONCURRENCY 个 worker 领取任务，不再对全部目标预先
            // `map { async {} }` 造几千个协程（审查 2.2.27 P2）。runBounded 在每条
            // 开工前 ensureActive，取消后不再领取新条目。
            runBounded(targets, MAX_SCRAPE_CONCURRENCY, Dispatchers.IO) { entry ->
                val result = runCatchingCancellable { scraper.scrape(entry) }
                    .getOrElse { entry }
                merged[entry.id] = result
                val n = done.incrementAndGet()
                // 2.3.9：进度按时间窗节流发射（首条立即放行），避免上千条逐条重组；
                // 循环结束后的 Done / Failed 状态不受此处节流影响。
                if (scrapeProgressThrottle.due(n)) {
                    _scrapeJob.value = JobState(
                        status = JobStatus.Running,
                        message = text(TextId.SCRAPE_PROGRESS, result.displayTitle),
                        current = n,
                        total = targets.size,
                    )
                }
                // 批量落盘：整库 JSON 序列化 + fsync 很贵，按「每 SAVE_BATCH 条 + 至少间隔
                // SAVE_MIN_INTERVAL_MS」双阈值节流（2.2.30 / S1），避免 2,000 条库重刮时
                // 上百次全表重写；结束时仍有 mergeAndSave 无条件兜底，不会丢尾部结果。
                if (scrapePacer.due(n)) mergeAndSave(merged)
            }

            mergeAndSave(merged)
            // 强制合并：刮削刚写回的 TMDB id 让「已识别为同一部作品」的条目可以按 id 收拢
            // （前缀不一致的蓝色星球 / 蓝色星球2 此时已各有 tmdbId，id 相同则并、不同则靠剧名兜底）。
            // 全库过一遍再落盘，并把播放记录按文件路径重新挂回（合并后条目 id 会变）。
            val fullMerged = mergeEntries(_library.value.entries)
            // 与 mergeAndSave 共用同一把 saveLock：避免批量落盘的「映射旧值」把刚合并的快照覆盖回去
            synchronized(saveLock) { publishLibrary(fullMerged) }
            saveLibrary()
            remapPlayback(fullMerged)
            remapTrackPrefs(fullMerged)
            // 只有 applyResult 会刷新 scrapedAt，而它只在「真的拿到了元数据」时被调用；
            // 所有失败路径都原样返回 entry，时间戳保持上一轮的值
            val success = merged.values.count { it.scrapedAt >= startedAt }
            // 失败原因一律从「每条自己的 failures」聚合，不再读 TmdbSource.lastError()。
            // 后者是 3 个并发协程共享的字段，任意一次 2xx 都会把它清成 null，
            // 于是全军覆没时只剩「检查网络」这种没有指向的兜底话术。
            val reasons = targets.mapNotNull { scraper.failures[it.id] }
            // 逐条原因留给「未命中清单」显示：汇总只报 top 类别，看不出 429 /
            // 详情失败 / 搜不到 各自占多少，排障时一直靠猜
            _scrapeFailures.value = scraper.failures.toMap()
            refreshLibraryHealth()
            // 真实失败数 = 目标数 − 成功数。不能用 top.value 当失败数：
            // reason 里带着片名（「TMDB 搜不到「xxx」」），每部片自成一组，
            // top.value 恒为 1 —— 209 条失败会被显示成「未命中 1 条」。
            val failed = (targets.size - success).coerceAtLeast(0)
            // 按「原因类别」分组，把片名等动态部分抹掉，才能统计出最主要的那类问题
            val top = reasons.groupingBy { it.category }.eachCount()
                .maxByOrNull { it.value }
            _scrapeJob.value = if (success == 0) {
                JobState(
                    JobStatus.Failed,
                    error = if (top != null) {
                        text(TextId.SCRAPE_NONE_OK_TOP, failed, top.key.text())
                    } else {
                        text(TextId.SCRAPE_NONE_OK, failed)
                    },
                )
            } else {
                JobState(
                    JobStatus.Done,
                    message = AppText.Join(
                        buildList {
                            add(text(TextId.SCRAPE_DONE, success, targets.size))
                            if (failed > 0) {
                                add(text(TextId.SCRAPE_DONE_FAILED, failed))
                                if (top != null) add(text(TextId.SCRAPE_DONE_TOP, top.key.text()))
                            }
                            add(
                                text(
                                    TextId.SCAN_DONE_ELAPSED,
                                    (System.currentTimeMillis() - startedAt) / 1000,
                                ),
                            )
                        },
                    ),
                )
            }
            val elapsedMs = (System.nanoTime() - perfStartedNs) / 1_000_000L
            PerfStats.recordTask("scrape", elapsedMs)
            PerfStats.logDelta("scrape targets=${targets.size} elapsedMs=$elapsedMs", perfBefore)
            // 2.4.8：全部失败时不推库（库内容没变，推了只会白跑一轮预热）
            if (success > 0) notifyImageCacheAfterScrape()
        } catch (e: CancellationException) {
            _scrapeJob.value = JobState(JobStatus.Failed, error = text(TextId.SCRAPE_CANCELLED))
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "刮削失败", e)
            _scrapeJob.value = JobState(
                JobStatus.Failed,
                error = e.userText() ?: e.message?.let { AppText.Raw(it) } ?: text(TextId.SCRAPE_FAILED),
            )
        } finally {
            scrapeMutex.unlock()
        }
    }

    override suspend fun scrapeOne(entryId: String) = withContext(Dispatchers.IO) {
        // 与批量刮削互斥：否则批量结束时的全表合并会用旧快照覆盖这里刚写回的结果（B-12）
        scrapeMutex.withLock { scrapeOneLocked(entryId) }
    }

    /** 已持有 [scrapeMutex] 的单条刮削实现（[unlockMatch] 与 [scrapeOne] 共用，避免重入死锁） */
    private suspend fun scrapeOneLocked(entryId: String) {
        val entry = entry(entryId) ?: return
        val scraper = Scraper(_settings.value)
        val result = runCatchingCancellable { scraper.scrape(entry) }.getOrElse { entry }
        // 单条重刮也要同步清单里的原因：成功了就抹掉，失败了换成新的
        _scrapeFailures.update { old ->
            val next = old.toMutableMap()
            val reason = scraper.failures[entryId]
            if (reason == null) next.remove(entryId) else next[entryId] = reason
            next
        }
        // 2.4.10 审查 P2-6：刮削失败（result === entry）只刷新失败原因与健康报告，
        // 不再重建整库派生索引、不触发无效保存；成功时 mergeAndSave 内部会刷新健康报告
        if (result == entry) {
            refreshLibraryHealth()
            return
        }
        mergeAndSave(mapOf(entryId to result))
        // 2.4.8：单条刮削失败时 result === entry（元数据没变），不推库
        notifyImageCacheAfterScrape()
    }

    override suspend fun clearScraped() = withContext(Dispatchers.IO) {
        scrapeMutex.withLock {
            val cleared = _library.value.entries.map { entry ->
                // 手动锁定过匹配的条目是用户亲手纠正的结果，不清：一旦清空，重新刮削
                // 只会又刮回那个错配，用户白纠正一次
                if (entry.matchLocked) entry else entry.copy(
                    title = null, originalTitle = null, overview = null, rating = null,
                    posterUrl = null, backdropUrl = null, genres = emptyList(), tags = emptyList(),
                    cast = emptyList(),
                    seasonOverviews = emptyMap(), seasonPosters = emptyMap(),
                    files = entry.files.map {
                        it.copy(
                            episodeTitle = null, episodeOverview = null,
                            stillUrl = null, stillLocked = false, rating = null,
                        )
                    },
                    scrapedAt = 0L, scrapeSource = null,
                    // 清除后不再算「NFO 导入」：下次扫描会按磁盘上的 NFO 重新导入
                    nfoImported = false,
                    matchUnlocked = false,
                    // 图片锁也一并清掉（2.4.1 / 2.4.2）：清空刮削结果后不应再留着手动图片锁定
                    posterLocked = false,
                    backdropLocked = false,
                    franchisePosterUrl = null,
                    franchisePosterLocked = false,
                    // 身份与聚合字段一并清空：否则「系列」页仍残留旧系列、重新匹配弹窗
                    // 仍把旧 tmdbId 标成「当前匹配」（B-12）
                    tmdbId = null, imdbId = null, doubanId = null, bangumiId = null,
                    franchise = null, totalEpisodes = null, seasonEpisodeCounts = emptyMap(),
                    runtimeMin = null,
                )
            }
            publishLibrary(cleared)
            saveLibrary()
            // 下次扫描必须重新读磁盘上的 NFO：清空上面的 NFO 元数据后，若增量索引仍记着
            // 「这些 NFO 已读过」，回放会跳过读取导致 NFO 永远导不回来（P-01）。作废索引
            // 让下一轮全量扫一次，之后重新建立增量基线。
            runCatching { scanIndexStore.invalidate() }
                .onFailure { Log.w(TAG, "清空刮削后作废扫描索引失败：${it.message}") }
            _scrapeFailures.value = emptyMap()
            refreshLibraryHealth()
            _scrapeJob.value = JobState(JobStatus.Idle, text(TextId.SCRAPE_CLEARED))
        }
    }

    /**
     * 把媒体库里的元数据导出成 NFO 写回 NAS。
     *
     * 只导出已刮削的条目：未刮削的条目只有文件名，写出去会在下次扫描时被当成 NFO
     * 导入结果（scraped 标记 + nfoImported），反而挡住联网刮削。
     *
     * 命名与导入规则对齐：
     * - 电影：独占一个目录的单文件写 `movie.nfo`，平铺目录 / 多版本写 `<文件名>.nfo`；
     * - 剧集：在所有分集目录的共同上层目录写 `tvshow.nfo`（该目录只有这一部剧时），
     *   每集写 `<文件名>.nfo`。
     */
    override suspend fun exportNfo(): AppText = withContext(Dispatchers.IO) {
        // 与扫描 / 刮削互斥（审查 P1-13）：否则导出期间库被改，写出的 NFO 可能是旧元数据；
        // 更糟的是写出的旧 NFO 会被下一轮扫描的 NfoImporter 读回，覆盖刚刮削的新结果。
        scanMutex.withLock {
            scrapeMutex.withLock {
                exportNfoLocked()
            }
        }
    }

    /** 已持有 [scanMutex] 与 [scrapeMutex] 的 NFO 导出实现 */
    private suspend fun exportNfoLocked(): AppText {
        val allEntries = _library.value.entries
        val exportable = allEntries.filter { it.scraped && it.files.isNotEmpty() }
        if (exportable.isEmpty()) return text(TextId.NFO_EXPORT_NOTHING)

        // 目录 → 视频文件数 / 归属条目：避免平铺目录里多部影片互相覆盖 movie.nfo / tvshow.nfo
        val videosByDir = HashMap<String, Int>()
        val ownersByDir = HashMap<String, MutableSet<String>>()
        for (e in allEntries) {
            for (f in e.files) {
                val key = dirKeyOf(f)
                videosByDir[key] = (videosByDir[key] ?: 0) + 1
                ownersByDir.getOrPut(key) { HashSet() } += e.id
            }
        }

        val writes = LinkedHashMap<String, LinkedHashMap<String, ByteArray>>()
        fun add(serverId: String, path: String, content: String) {
            writes.getOrPut(serverId) { LinkedHashMap() }[path] = content.toByteArray(Charsets.UTF_8)
        }

        for (entry in exportable) {
            if (entry.kind == MediaKind.MOVIE) {
                val content = NfoWriter.movie(entry)
                if (entry.files.size == 1) {
                    val f = entry.files.first()
                    val dir = dirOf(f.path)
                    val onlyHere = videosByDir[dirKeyOf(f)] == 1
                    val name = if (onlyHere) "movie.nfo" else stemOf(f.fileName) + ".nfo"
                    add(f.serverId, joinPath(dir, name), content)
                } else {
                    for (f in entry.files) {
                        add(f.serverId, joinPath(dirOf(f.path), stemOf(f.fileName) + ".nfo"), content)
                    }
                }
            } else {
                // 按 (serverId, share) 分组分别计算公共上层目录：同一部剧的文件可能
                // 分散在 SMB 与 WebDAV 两个条目里，跨共享算出的公共目录没有意义（B-02）。
                for ((shareKey, files) in entry.files.groupBy { it.serverId to it.share }) {
                    val (serverId, share) = shareKey
                    val showDir = commonDirOf(files.map { dirOf(it.path) })
                    // 归属判断必须看 showDir 及其**所有下层目录**的归属条目：分季存放时
                    // `TV/剧名` 本身没有直接视频文件，ownersByDir[showDirKey] 恒为 null，
                    // 只看直接 key 会导致所有多季剧集永远导不出 tvshow.nfo（B-02）。
                    val owners = nfoShowDirOwners(ownersByDir, serverId, share, showDir)
                    if (owners.isNotEmpty() && owners.all { it == entry.id }) {
                        add(serverId, joinPath(showDir, "tvshow.nfo"), NfoWriter.tvShow(entry))
                    }
                }
                for (f in entry.files) {
                    add(
                        f.serverId,
                        joinPath(dirOf(f.path), stemOf(f.fileName) + ".nfo"),
                        NfoWriter.episode(entry, f),
                    )
                }
            }
        }

        val serversById = _servers.value.associateBy { it.id }
        val ok = AtomicInteger(0)
        val failed = AtomicInteger(0)
        // 有限并发写出（P-02）：每个文件一次 PUT/写请求，串行时整库导出耗时随文件数线性增长。
        // 用固定 NFO_EXPORT_CONCURRENCY 个 worker（审查 2.2.27 P2），不再对每组文件
        // 批量预创建协程；计数用原子变量，单台服务器失败不影响其它文件继续写。
        for ((serverId, files) in writes) {
            val server = serversById[serverId]
            if (server == null) {
                failed.addAndGet(files.size)
                Log.w(TAG, "NFO 导出找不到服务器：$serverId")
                continue
            }
            val entries = files.toList()
            when (server.protocol) {
                StorageProtocol.SMB -> runBounded(entries, NFO_EXPORT_CONCURRENCY) { (path, bytes) ->
                    runCatching {
                        pool.with(server) { conn -> SmbStorage(conn).write(path, bytes) }
                    }.onSuccess {
                        ok.incrementAndGet()
                    }.onFailure { e ->
                        failed.incrementAndGet()
                        Log.w(TAG, "NFO 写入失败：${server.display} $path：${e.message}")
                    }
                }
                StorageProtocol.WEBDAV -> WebDavStorage(server).use { dav ->
                    runBounded(entries, NFO_EXPORT_CONCURRENCY) { (path, bytes) ->
                        runCatching { dav.write(path, bytes) }
                            .onSuccess { ok.incrementAndGet() }
                            .onFailure { e ->
                                failed.incrementAndGet()
                                Log.w(TAG, "NFO 写入失败：${server.display} $path：${e.message}")
                            }
                    }
                }
                StorageProtocol.NFS -> NfsStorage(server).use { nfs ->
                    runBounded(entries, NFO_EXPORT_CONCURRENCY) { (path, bytes) ->
                        runCatching { nfs.write(path, bytes) }
                            .onSuccess { ok.incrementAndGet() }
                            .onFailure { e ->
                                failed.incrementAndGet()
                                Log.w(TAG, "NFO 写入失败：${server.display} $path：${e.message}")
                            }
                    }
                }
                StorageProtocol.LOCAL -> LocalStorage(server).use { local ->
                    runBounded(entries, NFO_EXPORT_CONCURRENCY) { (path, bytes) ->
                        runCatching { local.write(path, bytes) }
                            .onSuccess { ok.incrementAndGet() }
                            .onFailure { e ->
                                failed.incrementAndGet()
                                Log.w(TAG, "NFO 写入失败：${server.display} $path：${e.message}")
                            }
                    }
                }
            }
        }
        return AppText.Join(
            buildList {
                add(text(TextId.NFO_EXPORT_DONE, ok.get()))
                if (failed.get() > 0) add(text(TextId.NFO_EXPORT_FAILED, failed.get()))
            },
        )
    }

    override suspend fun lockMatch(entryId: String, hit: ScrapeHit?): LibraryEntry? =
        withContext(Dispatchers.IO) {
            // 与批量刮削互斥，避免批量收尾用旧条目快照覆盖刚锁定的匹配（B-12）
            scrapeMutex.withLock {
                val entry = entry(entryId) ?: return@withLock null
                if (hit == null) {
                    // 没有候选可选（比如网络诊断全挂）：解除旧的匹配锁定并回到自动刮削；
                    // 图片锁一并清掉（2.4.1 / 2.4.2 含单集剧照）：回到自动接管后新图片也要能写回来
                    val unlocked = entry.copy(matchLocked = false, matchUnlocked = true).clearArtworkLocks()
                    mergeAndSave(mapOf(unlocked.id to unlocked))
                    return@withLock unlocked
                }
                val scraper = Scraper(_settings.value)
                val result = runCatchingCancellable { scraper.lockTo(entry, hit) }.getOrElse {
                    // 详情拉不下来也保留锁定意图，不让自动刮削再把它冲掉；
                    // 改选了另一部作品，旧图片锁不再适用
                    entry.copy(matchLocked = true, matchUnlocked = false).clearArtworkLocks()
                }
                mergeAndSave(mapOf(result.id to result))
                result
            }
        }

    override suspend fun unlockMatch(entryId: String) = withContext(Dispatchers.IO) {
        scrapeMutex.withLock {
            val entry = entry(entryId) ?: return@withLock
            // 保留现有海报/简介，只把「待自动重刮」标上：下次「刮削未刮削」会重新纳入它；
            // 图片锁一并清掉（2.4.1 / 2.4.2 含单集剧照）：回到自动匹配意味着接受自动刮削的新图片
            val unlocked = entry.copy(matchLocked = false, matchUnlocked = true).clearArtworkLocks()
            mergeAndSave(mapOf(unlocked.id to unlocked))
            // 立刻按自动规则重刮一次；失败时 matchUnlocked 仍在，下次批量刮削会再试
            scrapeOneLocked(entryId)
        }
    }

    override suspend fun artworkCandidates(entryId: String): ArtworkCandidates =
        withContext(Dispatchers.IO) {
            val entry = entry(entryId) ?: return@withContext ArtworkCandidates()
            runCatchingCancellable {
                Scraper(_settings.value).artworkCandidates(entry)
            }.getOrElse {
                // 兜底：Scraper 内部已捕获普通异常；这里防御意外失败，仍把当前值交给弹窗重试
                ArtworkCandidates(
                    posterUrl = entry.posterUrl,
                    backdropUrl = entry.backdropUrl,
                    posterLocked = entry.posterLocked,
                    backdropLocked = entry.backdropLocked,
                    posters = listOfNotNull(entry.posterUrl?.takeIf { it.isNotBlank() }?.let { ArtworkOption(it) }),
                    backdrops = listOfNotNull(entry.backdropUrl?.takeIf { it.isNotBlank() }?.let { ArtworkOption(it) }),
                    fetchFailed = true,
                )
            }
        }

    override suspend fun chooseArtwork(entryId: String, kind: ArtworkKind, url: String?): LibraryEntry? =
        withContext(Dispatchers.IO) {
            // 与批量刮削互斥：避免批量收尾用旧快照覆盖刚选定的图片锁（同 lockMatch）
            scrapeMutex.withLock {
                val entry = entry(entryId) ?: return@withLock null
                val next = applyArtworkChoice(entry, kind, url)
                if (next == entry) return@withLock entry
                mergeAndSave(mapOf(next.id to next))
                next
            }
        }

    override suspend fun episodeStillCandidates(entryId: String, fileId: String): StillCandidates =
        withContext(Dispatchers.IO) {
            val entry = entry(entryId) ?: return@withContext StillCandidates()
            val file = entry.files.firstOrNull { it.id == fileId } ?: return@withContext StillCandidates()
            runCatchingCancellable {
                Scraper(_settings.value).episodeStillCandidates(entry, file)
            }.getOrElse {
                StillCandidates(
                    currentUrl = file.stillUrl,
                    locked = file.stillLocked,
                    options = withCurrentArtwork(file.stillUrl, emptyList()),
                    fetchFailed = true,
                )
            }
        }

    override suspend fun chooseEpisodeStill(entryId: String, fileId: String, url: String?): LibraryEntry? =
        withContext(Dispatchers.IO) {
            scrapeMutex.withLock {
                val entry = entry(entryId) ?: return@withLock null
                val next = applyEpisodeStillChoice(entry, fileId, url)
                if (next == entry) return@withLock entry
                mergeAndSave(mapOf(next.id to next))
                next
            }
        }

    override suspend fun franchiseCandidates(name: String): ArtworkCandidates =
        withContext(Dispatchers.IO) {
            val target = name.trim()
            if (target.isEmpty()) return@withContext ArtworkCandidates()
            val snapshot = _library.value.entries
            val group = snapshot.filter {
                it.kind == MediaKind.MOVIE && it.franchise?.trim() == target
            }
            if (group.isEmpty()) return@withContext ArtworkCandidates()
            // 2.4.10 审查 P3-15：只排一次序，复用结果取锁定封面 / 回退封面 / 成员海报
            val byAdded = group.sortedByDescending { it.addedAt }
            val locked = byAdded.firstOrNull {
                it.franchisePosterLocked && !it.franchisePosterUrl.isNullOrBlank()
            }
            val fallback = byAdded.firstOrNull { !it.posterUrl.isNullOrBlank() }?.posterUrl
            val current = locked?.franchisePosterUrl ?: fallback
            val memberPosters = byAdded.mapNotNull { it.posterUrl?.takeIf { url -> url.isNotBlank() } }
            val (options, remoteFailed) = runCatchingCancellable {
                Scraper(_settings.value).franchisePosterOptions(target, memberPosters)
            }.getOrElse { emptyList<ArtworkOption>() to true }
            val merged = withCurrentArtwork(current, options)
            ArtworkCandidates(
                posterUrl = current,
                posterLocked = locked != null,
                posters = merged,
                fetchFailed = remoteFailed && merged.isEmpty(),
            )
        }

    override suspend fun chooseFranchisePoster(name: String, url: String?): Boolean =
        withContext(Dispatchers.IO) {
            scrapeMutex.withLock {
                val changed = applyFranchisePosterChoice(_library.value.entries, name, url)
                if (changed.isEmpty()) return@withLock false
                mergeAndSave(changed)
                true
            }
        }

    override suspend fun matchCandidates(entryId: String): List<ScrapeHit> = withContext(Dispatchers.IO) {
        val entry = entry(entryId) ?: return@withContext emptyList()
        Scraper(_settings.value).searchCandidates(entry)
    }

    override suspend fun searchHits(entryId: String, keyword: String): List<ScrapeHit> =
        withContext(Dispatchers.IO) {
            val entry = entry(entryId)
                ?: return@withContext emptyList()
            Scraper(_settings.value).searchHits(entry, keyword)
        }

    private fun mergeAndSave(merged: Map<String, LibraryEntry>) {
        if (merged.isEmpty()) return
        // 索引必须与快照同步更新：entry(id) 走 libraryIndex，漏更新会让 lockMatch /
        // scrapeOne 之后立刻调用 matchCandidates / searchHits 仍读到旧条目（旧 tmdbId、旧标题）
        //
        // 不再对整表 sortedByDescending { addedAt }：刮削只改元数据、不改入库时间，
        // 整表重排在批量落盘时每 20 条跑一次纯属浪费（P-04）；列表顺序沿用当前快照。
        synchronized(saveLock) {
            val current = _library.value.entries
            val next = current.map { merged[it.id] ?: it }
            // 2.4.10 审查 P2-6：合并内容与当前快照完全一致时跳过派生索引重建与落盘
            if (next == current) return
            publishLibrary(next)
        }
        saveLibrary()
    }

    /**
     * 把播放记录挂回「当前这条 id」上。
     *
     * 条目 id 由归一化剧名算出，正常情况下扫一百次都不变；但归并规则收敛（同名不同剧被拆开）
     * 或用户改了目录名时确实会变。文件路径是稳定的，所以按 fileId 找归属最可靠——
     * 找不到归属且条目也没了，说明文件真的不在库里了，这条记录才作废。
     */
    private fun remapPlayback(entries: List<LibraryEntry>) {
        // P1-1：必须走 update{}（CAS）。本方法在扫描收尾的 IO 协程里跑，而播放器 ticker 的
        // saveProgress（主线程）随时可能并发写入新进度；「读 value → 算 next → 直接赋值」会
        // 把这段窗口里的进度与 watchedFiles 累积整份覆盖掉（续播回退 / 已观看标记消失）。
        var changed = false
        _playback.update { current ->
            val next = remapPlaybackRecords(current, entries)
            changed = next != current
            next
        }
        if (changed) savePlayback()
    }

    /** 轨道偏好只按 fileId 存：文件没了偏好跟着作废，条目 id 变化不影响它。 */
    private fun remapTrackPrefs(entries: List<LibraryEntry>) {
        // 同 remapPlayback：CAS 更新，避免覆盖并发写入的新偏好。
        var changed = false
        _trackPrefs.update { current ->
            val next = remapTrackPrefsList(current, entries)
            changed = next != current
            next
        }
        if (changed) saveTrackPrefs()
    }

    /**
     * 把上一轮同一 id 条目的刮削结果继承到新条目上。
     *
     * 扫描只回答「有哪些文件」，标题/海报/评分来自网络。不继承的话每次扫描都会把
     * 已刮削的结果清空再重刮——网络抖动或有几条搜不到时，用户看到的就是
     * 「一部分有海报、一部分没有」反复横跳。
     */
    private fun LibraryEntry.inheritScrape(old: LibraryEntry?): LibraryEntry {
        if (old == null || !old.scraped) return this
        val oldFiles = old.files.associateBy { it.id }
        return copy(
            title = old.title,
            originalTitle = old.originalTitle,
            overview = old.overview,
            rating = old.rating,
            posterUrl = old.posterUrl,
            backdropUrl = old.backdropUrl,
            genres = old.genres,
            tags = old.tags,
            cast = old.cast,
            runtimeMin = old.runtimeMin,
            tmdbId = old.tmdbId,
            imdbId = old.imdbId,
            doubanId = old.doubanId,
            bangumiId = old.bangumiId,
            seasonOverviews = old.seasonOverviews,
            seasonPosters = old.seasonPosters,
            scrapedAt = old.scrapedAt,
            // 上一轮来源是 NFO 时先清空来源名：本轮重新读到 NFO 会重新写上 "NFO"；
            // 读不到（NFO 被删）就只保留旧元数据，来源不再挂着 NFO
            scrapeSource = if (old.nfoImported) null else old.scrapeSource,
            // 系列名/总集数/每季集数也是刮削产物，必须一并继承。
            // 之前漏了这四项：autoScanOnStart 每次启动都重扫一遍，扫描只重建文件列表，
            // 于是 franchise 被清成 null（「系列」页整页空）、totalEpisodes/每季集数退化，
            // 手动匹配的 matchLocked 也被清掉 → 下次自动刮削又把错配刮回来。
            franchise = old.franchise,
            // 系列封面（2.4.2）：扫描继承同样保留，否则启动自动扫描会把系列页封面冲回默认
            franchisePosterUrl = old.franchisePosterUrl,
            franchisePosterLocked = old.franchisePosterLocked,
            totalEpisodes = old.totalEpisodes,
            seasonEpisodeCounts = old.seasonEpisodeCounts,
            matchLocked = old.matchLocked,
            matchUnlocked = old.matchUnlocked,
            // 手动锁定的图片同样继承（2.4.1 / 2.4.2 含单集剧照）：不继承的话每次启动自动扫描都会把手选图冲掉
            posterLocked = old.posterLocked,
            backdropLocked = old.backdropLocked,
            // NFO 标记不继承：每轮扫描都会重新读取磁盘上的 NFO 并重新打标。
            // 这样 NFO 被删掉后条目能回到「未从 NFO 导入」，不会被一直误判。
            nfoImported = false,
            // 文件列表是这次重新枚举的，只把文件级的刮削信息按 id 贴回去
            files = files.map { f ->
                val o = oldFiles[f.id] ?: return@map f
                f.copy(
                    episodeTitle = o.episodeTitle,
                    episodeOverview = o.episodeOverview,
                    stillUrl = o.stillUrl,
                    stillLocked = o.stillLocked,
                    rating = o.rating,
                )
            },
        )
    }

    /**
     * 落库。
     *
     * 必须经 [SaveGate]：`scrapeAll` 有 3 个并发 worker，按节流节奏调 `mergeAndSave`，
     * 每次都会起一个独立的写盘任务。若它们各自 `write`，后拿到锁的那个未必是更新的快照
     * ——协程 A 取到 30 条的旧快照、B 取到 55 条的新快照，B 先写、A 后写，磁盘上就只剩
     * 30 条。用户看到的现象是「刮了一晚上，重启少一半海报」。
     *
     * 2.2.9 起返回 [Job]：调用方**需要**「返回即已存盘」时可以 `join()`。扫描收尾必须这么做
     * （见 [scan]）——以前这里是 fire-and-forget，`scan()` 不等写盘就把状态置成 Done，
     * 用户看到「扫描完成」立刻按 Home 杀进程，整表重建的库根本没落盘，
     * 下次启动回到旧库（而旧库已被 [JsonStore.backup] 覆盖过一次）。
     * 日常的刮削/进度保存仍然忽略返回值：那些是高频写，等它没有意义（下一笔就补上了）。
     */
    private fun saveLibrary(): Job {
        // 取快照和领版本号必须在同一个临界区里：先取快照、后领号的话，
        // 中间可能插进另一份更新的快照并拿到更小的号，于是「旧数据带着更大的版本号」
        // 写进去，把新的覆盖掉
        val (entries, version) = synchronized(saveLock) {
            _library.value.entries to libraryGate.next()
        }
        return scope.launch(Dispatchers.IO) {
            // 返回 false 只代表「这次真的写失败了」，磁盘上仍是旧内容；版本号没推进，
            // 下一次任意保存都会把最新整份快照补上。这里留痕，便于从日志看出重启回退的根因。
            val ok = libraryGate.write(version) { libraryStore.writeAll(entries) }
            syncLibraryStorageFault()
            if (!ok) Log.w(TAG, "媒体库落盘失败（版本 $version），下次保存会重试")
        }
    }

    /** 2.3.8（审查 P2-5）：把 LibraryStore 的存储异常状态同步给界面 */
    private fun syncLibraryStorageFault() {
        val fault = libraryStore.isStorageFault()
        if (_libraryStorageFault.value != fault) {
            _libraryStorageFault.value = fault
            refreshLibraryHealth()
        }
    }

    /**
     * 整表落盘 `playback.json` 并清空增量日志（2.3.9）。
     *
     * 与旧实现相比改为在 [playbackWalLock] 内取「内存最新快照 → 写盘 → 清日志」：
     * 增量日志的追加也走同一把锁，因此不会出现「清日志把刚追加的新进度清掉」。
     * 整表落盘只在关键点（暂停 / 退出 / 播完 / 换集 / 删除服务器等）发生，频率很低。
     */
    private fun savePlayback(): Job = scope.launch(Dispatchers.IO) {
        synchronized(playbackWalLock) {
            val list = _playback.value
            val ok = playbackStore.write(playbackSerializer, list)
            if (ok) {
                playbackJournal.clear()
            } else {
                Log.w(TAG, "播放记录落盘失败，下次保存会重试（增量日志保留）")
            }
        }
    }

    /** 追加一条播放进度增量日志（durable = false 的周期兜底路径）；失败回退整表落盘 */
    private fun appendPlaybackWal(record: PlaybackRecord?) {
        if (record == null) return
        synchronized(playbackWalLock) {
            if (!playbackJournal.append(record)) {
                Log.w(TAG, "播放进度增量日志追加失败，回退整表落盘")
                savePlayback()
            }
        }
    }

    private fun saveTrackPrefs(): Job {
        val (list, version) = synchronized(saveLock) {
            _trackPrefs.value to trackPrefGate.next()
        }
        return scope.launch(Dispatchers.IO) {
            val ok = trackPrefGate.write(version) { trackPrefStore.write(trackPrefSerializer, list) }
            if (!ok) Log.w(TAG, "音轨偏好落盘失败（版本 $version），下次保存会重试")
        }
    }

    // ---------------- 查询 ----------------

    // 2.3.9（审查 P2-6 表 P2-6）：以下查询全部改为读 [derivedLibrary]（发布快照时在后台
    // 线程预计算好的分桶/排序结果），不再在 UI 组合阶段（主线程）对整库 filter + sort。
    // 结果顺序与旧实现逐项一致，由 LibraryDerivedTest 钉住。

    override fun homeRows(): List<Row> {
        val records = _playback.value.associateBy { it.entryId }
        val rows = ArrayList<Row>()

        // 「继续播放」不再由这里产出：2.2 定版把它升格成首页主视觉轮播（`HomeFeed.continueHeroes`）。
        // 类型行直接取预排序桶的前 16 条，只把这一小批映射成摘要。
        for (kind in HOME_KINDS) {
            val items = derivedLibrary.homeTopByKind[kind]
                ?.map { it.toSummary(records[it.id]) }
                .orEmpty()
            if (items.isNotEmpty()) {
                rows += Row(
                    id = kind.name.lowercase(),
                    title = kind.label,
                    cardType = CardType.Poster,
                    items = items,
                    kind = kind,
                )
            }
        }

        return rows
    }

    override fun titlesOf(kind: MediaKind): List<LibraryEntry> = derivedLibrary.titlesOf(kind)

    override fun titlesOfGenre(genre: String, moviesOnly: Boolean): List<LibraryEntry> =
        derivedLibrary.titlesOfGenre(genre, moviesOnly)

    override fun titlesOfCast(name: String, moviesOnly: Boolean): List<LibraryEntry> =
        derivedLibrary.titlesOfCast(name, moviesOnly)

    override fun franchises(): List<Franchise> = derivedLibrary.franchises

    override fun titlesOfFranchise(name: String): List<LibraryEntry> =
        derivedLibrary.titlesOfFranchise(name)

    override fun recentEntries(): List<LibraryEntry> = derivedLibrary.recentEntries

    /**
     * 发布一份新的媒体库快照。
     *
     * 索引**先**于 StateFlow 更新：UI 收到通知后立刻点查（详情页、续播）时，
     * 索引已经是新的，不会出现「列表里有、点进去找不到」的一瞬。
     */
    private fun publishLibrary(entries: List<LibraryEntry>) {
        libraryIndex = indexEntriesById(entries)
        // 2.3.9：派生索引与快照一起换，保证 UI 拿到的列表与 entry() 点查同源
        derivedLibrary = LibraryDerived(entries)
        _library.value = LibrarySnapshot(entries)
        refreshLibraryHealth()
    }

    /** 2.4.0：按当前条目 / 刮削失败 / 扫描摘要 / 存储降级状态重算媒体库健康报告（纯内存，不写盘）。 */
    private fun refreshLibraryHealth() {
        _libraryHealth.value = analyzeLibraryHealth(
            entries = _library.value.entries,
            scrapeFailures = _scrapeFailures.value,
            scan = _storageHealth.value.scan,
            storageFault = _libraryStorageFault.value,
        )
    }

    /**
     * 2.4.0：更新 NAS 健康/扫描摘要缓存。内存 StateFlow 立即更新，磁盘写放到 IO 协程，
     * 连续写时始终落盘最新快照（诊断数据允许丢最近一次，不阻塞主线程/扫描收尾）。
     *
     * 2.4.10 审查 P3-2：改为单飞 + 脏标记——同一时刻只跑一个写盘协程，写盘时在锁外取快照
     * （[JsonStore] 自带写锁），避免连续更新排队多个 fsync 且长时间持有 [healthLock]。
     */
    private fun updateStorageHealth(transform: (StorageHealthData) -> StorageHealthData) {
        val changed = synchronized(healthLock) {
            val next = transform(_storageHealth.value)
            if (next == _storageHealth.value) {
                false
            } else {
                _storageHealth.value = next
                true
            }
        }
        if (!changed) return
        refreshLibraryHealth()
        synchronized(healthLock) {
            storageHealthDirty = true
            if (storageHealthWriteJob?.isActive == true) return
            storageHealthWriteJob = scope.launch(Dispatchers.IO) {
                while (true) {
                    val snapshot = synchronized(healthLock) {
                        if (!storageHealthDirty) {
                            storageHealthWriteJob = null
                            return@launch
                        }
                        storageHealthDirty = false
                        _storageHealth.value
                    }
                    runCatching { storageHealthStore.write(snapshot) }
                        .onFailure { Log.w(TAG, "写入存储健康缓存失败：${it.message}") }
                }
            }
        }
    }

    private fun upsertServerRecord(serverId: String, update: (com.eleventv.tv.data.health.ServerHealthRecord?) -> com.eleventv.tv.data.health.ServerHealthRecord) {
        updateStorageHealth { data ->
            data.copy(
                servers = upsertServerHealth(data.servers, update(data.recordOf(serverId))),
            )
        }
    }

    /** 从异常链取一条脱敏摘要，供 NAS 健康/播放故障报告展示。 */
    private fun sanitizedErrorSummary(t: Throwable?): String {
        if (t == null) return ""
        var cur: Throwable? = t
        var depth = 0
        var best = ""
        while (cur != null && depth < 8) {
            val m = cur.message?.trim()
            if (!m.isNullOrEmpty() && m != "Source error" && m != "Unexpected error") best = m
            cur = cur.cause
            depth++
        }
        return sanitizeDiagnosticText(best.ifEmpty { t.javaClass.simpleName })
    }

    override fun reportPlaybackFailure(report: PlayerFailureReport) {
        val cleaned = report.copy(detail = sanitizeDiagnosticText(report.detail))
        _playerFailure.value = cleaned
        synchronized(playerFailureLock) {
            playerFailureJob?.cancel()
            playerFailureJob = scope.launch(Dispatchers.IO) {
                runCatching { playerFailureStore.write(cleaned) }
                    .onFailure { Log.w(TAG, "写入播放故障报告失败：${it.message}") }
                if (cleaned.serverId.isNotEmpty()) {
                    val now = cleaned.at
                    val serverRelated = cleaned.kind == PlaybackFailureKind.TRANSIENT_NETWORK ||
                        cleaned.kind == PlaybackFailureKind.TLS_TRUST ||
                        cleaned.kind == PlaybackFailureKind.NOT_FOUND
                    if (serverRelated) {
                        upsertServerRecord(cleaned.serverId) { rec ->
                            val base = rec ?: com.eleventv.tv.data.health.ServerHealthRecord(serverId = cleaned.serverId)
                            base.copy(lastFailAt = now, lastError = cleaned.detail)
                        }
                    }
                }
            }
        }
    }

    override fun entry(id: String): LibraryEntry? = libraryIndex[id]

    override fun recordOf(entryId: String): PlaybackRecord? =
        _playback.value.firstOrNull { it.entryId == entryId }

    override fun resumeFile(entryId: String): MediaFile? {
        val entry = entry(entryId) ?: return null
        val record = recordOf(entryId) ?: return entry.primaryFile
        return entry.files.firstOrNull { it.id == record.fileId } ?: entry.primaryFile
    }

    override fun saveProgress(
        entryId: String,
        file: MediaFile,
        positionMs: Long,
        durationMs: Long,
        durable: Boolean,
    ) {
        // durationMs 允许为 0：TS / m2ts / 部分 ISO 没有容器时长，此时仍要保存位置，
        // 否则续播与「继续播放」行对这类片源完全失效。
        // PlaybackRecord.progress / finished 已按 duration<=0 兜底为 0 / false。
        if (positionMs <= 0L) return
        val now = System.currentTimeMillis()
        // 必须是 update{}（CAS 循环）而不是 `_playback.value = f(_playback.value)`：
        // 本方法既被播放器 ticker（主线程）调，也被 onPause / 退出（可能另一线程）调，
        // `remapPlayback` 还会在 IO 协程里整份写 _playback。两次并发「读-改-写」会互相覆盖，
        // 丢掉其中一条记录（甚至丢掉 watchedFiles 的累积）。
        // 同文件的 toggleLiveFavorite 早就改成了 CAS，这里一直漏着。
        // 变换体抽成 [playbackWithProgress] 纯函数，便于单测钉住「并发写不丢记录」。
        var updated: PlaybackRecord? = null
        _playback.update { current ->
            val next = playbackWithProgress(current, entryId, file, positionMs, durationMs, now)
            updated = next.lastOrNull()
            next
        }
        if (durable) {
            savePlayback()
        } else {
            // 2.3.9：播放中 15 秒周期的兜底只追加一行增量日志（不 fsync），不再整表重写
            appendPlaybackWal(updated)
        }
    }

    override fun setWatched(entryId: String, file: MediaFile, watched: Boolean) {
        val now = System.currentTimeMillis()
        _playback.update { current ->
            playbackWithManualWatched(current, entryId, file, watched, now)
        }
        savePlayback()
    }

    override fun trackPrefOf(fileId: String): TrackPref? =
        _trackPrefs.value.lastOrNull { it.fileId == fileId }

    override fun saveTrackPref(
        fileId: String,
        audioLabel: String?,
        subtitleLabel: String?,
        subtitleOff: Boolean,
        subtitleDelayMs: Int,
    ) {
        // 同一文件只留一条：新的选择直接覆盖旧的。
        // 同样走 update{}：音轨/字幕选择会在切轨时连发几次，读-改-写会互相覆盖。
        val pref = TrackPref(
            fileId = fileId,
            audioLabel = audioLabel,
            subtitleLabel = subtitleLabel,
            subtitleOff = subtitleOff,
            subtitleDelayMs = subtitleDelayMs,
            updatedAt = System.currentTimeMillis(),
        )
        _trackPrefs.update { current -> current.filterNot { it.fileId == fileId } + pref }
        saveTrackPrefs()
    }

    // ---- 直播（IPTV） ----

    override suspend fun refreshIptv(tab: IptvTab): IptvResult {
        // 收藏是纯本地栏目：不拉远端源，直接返回当前收藏列表。UI 切到收藏栏时
        // 仍走 refreshIptv，这里短路掉，避免把收藏当 M3U 源去抓。
        if (tab == IptvTab.FAVORITES) {
            return IptvResult(channels = _liveFavorites.value)
        }
        val settings = _settings.value
        // 内置源 + 该栏目的自定义源，一起拉、按频道 id 合并去重。
        // 空 URL 过滤掉（设置里清空过源的情况）：IptvService 对空串直接返回 ERR_BAD_URL，
        // 但仍会占一个并发位、白跑一次，这里干脆不发。
        val urls = buildList {
            val builtin = when (tab) {
                IptvTab.DOMESTIC -> settings.liveDomesticUrl
                IptvTab.WORLD -> settings.liveWorldUrl
                IptvTab.FAVORITES -> ""
            }
            if (builtin.isNotBlank()) add(builtin)
            settings.liveCustomSources
                .asSequence()
                .filter { it.domestic == (tab == IptvTab.DOMESTIC) }
                .map { it.url.trim() }
                .filter { it.isNotBlank() }
                .forEach { add(it) }
            // 内置源与自定义源地址相同时只拉一次：否则同一份 M3U 会被下载两遍、
            // 解析两遍，频道还会在合并时被同一 id 去重，纯属白烧流量。
        }.distinct()

        if (urls.isEmpty()) {
            // 没有可用源：清空对应栏目并如实报错，UI 显示「源拉取失败 / 换源」
            when (tab) {
                IptvTab.DOMESTIC -> _iptvDomestic.value = emptyList()
                IptvTab.WORLD -> _iptvWorld.value = emptyList()
                IptvTab.FAVORITES -> {}
            }
            return IptvResult(channels = emptyList(), error = IptvService.ERR_BAD_URL)
        }

        // 多源并发拉取：各源彼此独立，串行拉会让「内置 + 3 个自定义源」白等 4 倍时间。
        // 单源失败不影响其它源——能拉到一个源就有内容可看。
        val results: List<IptvResult> = coroutineScope {
            urls.map { url -> async { iptvService.refresh(url) } }.awaitAll()
        }

        val merged = LinkedHashMap<String, LiveChannel>()
        var anyStale = false
        var lastOkFetchedAt = 0L
        for (r in results) {
            if (r.stale) anyStale = true
            if (r.fetchedAt > lastOkFetchedAt) lastOkFetchedAt = r.fetchedAt
            for (c in r.channels) merged.putIfAbsent(c.id, c)
        }
        val channels = merged.values.toList()

        when (tab) {
            IptvTab.DOMESTIC -> _iptvDomestic.value = channels
            IptvTab.WORLD -> _iptvWorld.value = channels
            IptvTab.FAVORITES -> {}
        }

        // 一个频道都没拉到时必须带错误码：以前只在「全都报错」时置 ERR_NETWORK，
        // 某源 304 无缓存 / 2xx 却是 HTML 错误页时 anyOk=true 会把错误吞成 0，
        // UI 就把「拉取失败」静默显示成「这个源里没有频道」。单源错误优先透传
        // （网络失败 / 空内容），都报成功却空表则记 ERR_EMPTY。
        val error = if (channels.isNotEmpty()) {
            0
        } else {
            results.firstOrNull { it.error != 0 }?.error ?: IptvService.ERR_EMPTY
        }
        return IptvResult(
            channels = channels,
            stale = anyStale,
            fetchedAt = lastOkFetchedAt,
            error = error,
        )
    }

    /**
     * 拉取并解析 EPG（XMLTV 节目单），刷新 [epgPrograms] 状态流。
     *
     * EPG 是全局单源（[AppSettings.epgUrl]），不按栏目分。空 URL（用户没填）直接清空
     * 节目单并返回，UI 会显示「暂无节目单」。拉取失败时 [EpgService] 内部会回落缓存，
     * 这里照样把结果写进状态流——缓存还在就有节目可看，没有就空表。
     */
    override suspend fun refreshEpg(): EpgResult {
        val url = _settings.value.epgUrl.trim()
        // 每次刷新领一个代际号：并发刷新时（进页自动拉 + 用户点刷新）只有最新那次能写回状态流
        val generation = epgGeneration.incrementAndGet()
        if (url.isEmpty()) {
            _epgPrograms.value = emptyMap()
            _epgResult.value = EpgResult()
            return EpgResult()
        }
        return epgMutex.withLock {
            val r = epgService.refresh(url)
            if (generation == epgGeneration.get()) {
                _epgPrograms.value = r.programsByChannel
                _epgResult.value = r
            }
            r
        }
    }

    /**
     * 切换某频道的收藏状态：已收藏则移除，未收藏则追加到末尾。
     *
     * 收藏存的是 [LiveChannel] 快照（自带 name/logo/url），按 [LiveChannel.id] 去重。
     * 这样即便 M3U 源里某个台被下架，收藏的频道仍能靠快照直接起播。
     */
    override suspend fun toggleLiveFavorite(channel: LiveChannel): Boolean = liveFavoritesMutex.withLock {
        liveFavoritesDirty = true
        // 用 compareAndSet 循环做原子 CAS：「读 value → 算新值 → 写回」不是原子的，
        // 快速连点时两次调用若都基于同一旧值会互相覆盖（一次加、一次删各算各的，
        // 最终态取决于谁后写）。CAS 失败（期间有别的写入）就重读重试，保证不丢操作。
        var current = _liveFavorites.value
        var next: List<LiveChannel>
        do {
            next = if (current.any { it.id == channel.id }) {
                current.filter { it.id != channel.id }
            } else {
                current + channel
            }
            if (_liveFavorites.compareAndSet(current, next)) break
            current = _liveFavorites.value
        } while (true)

        // 落盘失败不影响内存态（下次启动会丢这一个收藏，但 App 不崩）。
        // 在互斥锁内写「此刻的最新值」：以前 CAS 之后各自写自己算出的 next，
        // 并发时落盘顺序一倒就写回旧列表，重启后丢收藏（审查 P1-15）。
        withContext(Dispatchers.IO) {
            liveFavoritesStore.write(liveFavoritesSerializer, _liveFavorites.value)
        }
        _liveFavorites.value.any { it.id == channel.id }
    }

    override fun isLiveFavorite(id: String): Boolean = _liveFavorites.value.any { it.id == id }

    /**
     * 后台对这批频道做信号探测，结果渐进写进 [liveProbe]。
     *
     * 单飞：先取消上一批（重开页面 / 切栏目都会调），避免两批探测同时改同一张表、
     * 也避免用户离开直播页后旧任务还在后台空转。
     * 探测本身有 6 小时缓存，重复进入页面不会重探新鲜结果。
     */
    override fun startProbe(channels: List<LiveChannel>) {
        val prevJob = probeJob
        prevJob?.cancel()
        val generation = ++probeGeneration
        if (channels.isEmpty()) {
            probeJob = null
            return
        }
        // 丢掉不属于当前栏目的历史结果：这张表整场会话只增不减，world 源上万台、
        // 反复切源后会一直膨胀（每次 flush 还要整表复制），而旧栏目的结果再也用不上。
        // 收藏栏不探测，那一栏的 id 自然不在 channels 里，会被一并裁掉——收藏栏本来
        // 也不过按信号过滤。
        val ids = channels.mapTo(HashSet(channels.size.coerceAtMost(16_384))) { it.id }
        _liveProbe.update { old -> old.filterKeys { it in ids } }

        probeJob = scope.launch {
            // 等旧 Job 彻底结束再开始新一批：避免两批同时读写 live_probe.json（B-04）。
            // 旧 Job 的 UI 写回另有代际校验，即使等待期间被取消也不会污染新栏目。
            prevJob?.join()
            if (generation != probeGeneration) return@launch
            // 探测结果动辄上千条：逐条 update 会让直播页对全表重过滤 + 整页重组上千次，
            // 上千台的栏目在探测期间会明显卡顿。这里攒成小批（最长 ~250ms 刷一次）再推给 UI，
            // 观感上仍是「随探随从列表消失」，但重组次数从「上千次」降到「几十次」。
            val pendingProbe = HashMap<String, Boolean>()
            val lastEmit = java.util.concurrent.atomic.AtomicLong(0L)
            fun flush() {
                // 旧代际（已被取消/被新栏目取代）的 Job 不允许再写回 UI 表
                if (generation != probeGeneration) return
                val delta = synchronized(pendingProbe) {
                    if (pendingProbe.isEmpty()) return
                    pendingProbe.toMap().also { pendingProbe.clear() }
                }
                _liveProbe.update { it + delta }
            }
            try {
                liveProbeService.run(channels) { id, alive ->
                    if (generation != probeGeneration) return@run
                    // 多协程并发回调：pending/emit 都要同步；update 本身是原子 CAS
                    synchronized(pendingProbe) { pendingProbe[id] = alive }
                    val now = System.currentTimeMillis()
                    if (now - lastEmit.get() >= PROBE_UI_THROTTLE_MS) {
                        lastEmit.set(now)
                        flush()
                    }
                }
            } finally {
                // 正常结束 / 被取消都补一次，别把最后一批结果留在内存里
                flush()
            }
        }
    }

    /** 停掉正在跑的探测（离开直播页时调，别再后台空转烧流量） */
    override fun stopProbe() {
        probeGeneration++
        probeJob?.cancel()
        probeJob = null
    }

    // ---- 数据备份 / 恢复 ----

    override fun listBackups() = backupManager.listBackups()

    override suspend fun exportBackup(stamp: String): ExportResult = withContext(Dispatchers.IO) {
        // 导出前把内存里的最新状态落盘：刮削/播放进度可能在内存里还没写进 JSON，
        // 直接打包会导出一份"旧"数据。用 updateSettings 的 transform 只刷新 settings 不够，
        // 这里显式 flush 关键文件（实现见下方 flushForBackup）。
        flushForBackup()
        // 直播源缓存平时按源分文件存（iptv/ + 索引，不进备份白名单）：导出前合并成一份
        // 最新整表写回 iptv_cache.json，备份包仍只含旧文件名，恢复链路对新旧版本都通。
        runCatching { iptvService.exportLegacySnapshot() }
        // 2.3.0（L1 / 备份 v2）：媒体库在 SQLite 里，先 checkpoint 并复制一份一致快照给
        // 备份（包内条目名 library.db）；旧 JSON 回退模式仍按 library.json 导出。
        when (val snapshot = libraryStore.exportSnapshot()) {
            is LibraryExportSnapshot.Failed ->
                ExportResult.Failure(text(TextId.BACKUP_EXPORT_FAILED))
            // 2.3.6（审查 P2-2）：LegacyJson 回退模式必须显式指定打包 library.json，
            // 不能被磁盘上残留的损坏/陈旧 library.db 顶替（恢复时还会删掉 json 导致丢库）。
            is LibraryExportSnapshot.LegacyJson -> backupManager.export(
                stamp,
                mapOf(BackupManager.LIBRARY_JSON to snapshot.file),
            )
            is LibraryExportSnapshot.Ready -> try {
                backupManager.export(stamp, mapOf(BackupManager.LIBRARY_DB to snapshot.file))
            } finally {
                snapshot.file.delete()
            }
        }
    }

    override fun inspectBackup(name: String) = backupManager.inspect(name)

    /**
     * 恢复后必须重新 init()：内存里的 StateFlow 还是导入前的旧数据，
     * 不重载的话界面看到的仍是旧库，直到用户重启应用。
     *
     * init() 重读 6 个 StateFlow，但备份还含两个非 StateFlow 的文件：
     * - iptv_cache.json：IptvService 有进程内索引/解析缓存，且运行期数据在分源文件里；
     *   恢复后要显式失效，让下一次访问按恢复回来的旧整表重新装填分源文件（并清掉
     *   恢复前残留的旧源），否则会继续用恢复前的缓存；
     * - live_probe.json：LiveProbeService 有进程内 memo + 内存 _liveProbe，
     *   不失效的话直播页仍按恢复前那份探测结果跑失效台逻辑。这里显式清掉
     *   （连 live_probe.wal 增量日志一起清，避免恢复前的旧日志重放回来顶掉恢复值）。
     */
    override suspend fun restoreBackup(name: String) = withContext(Dispatchers.IO) {
        // P1-3：与扫描 / 刮削互斥。恢复期间若有扫描或刮削在跑，它们收尾时的
        // publishLibrary + saveLibrary 会在 restore 之后把恢复回来的媒体库覆盖掉（甚至写回
        // 磁盘），表现为「恢复后设置是新的、媒体库还是旧的/混合的」。这里等它们结束再恢复。
        // 锁顺序与 exportNfo 一致：scanMutex → scrapeMutex；scan() 内部对 scrapeMutex 只
        // 用 tryLock，不会反向阻塞。
        scanMutex.withLock {
            scrapeMutex.withLock {
                // 2.3.0（L1）：恢复会替换 library.db 或写回 library.json 触发重新迁移。
                // 先关掉 SQLite 连接（连接关闭时 WAL 自动 checkpoint/清理），避免旧连接继续
                // 指向已被替换的文件；恢复成功后的 init() -> readAll() 会按恢复内容重新打开/迁移。
                libraryStore.close()
                // 2.3.1 / L3：独立 scan_index.db 连接也在恢复前关掉，避免旧连接指向残留文件。
                scanIndexStore.close()
                val result = backupManager.restore(name)
                if (result is com.eleventv.tv.data.store.RestoreResult.Success) {
                    // 2.3.9：备份不含 playback.wal，恢复前残留的增量日志绝不能重放到恢复回来的
                    // playback.json 之上（否则旧进度会顶掉备份里的进度）；init() 重读前先清掉。
                    runCatching { synchronized(playbackWalLock) { playbackJournal.clear() } }
                    // 备份不含扫描索引：恢复后旧索引可能与恢复出来的库/服务器组合错位
                    // （下一轮增量扫描按旧索引回放文件列表）。作废它，强制下一轮全量重建。
                    runCatching { scanIndexStore.invalidate() }
                        .onFailure { Log.w(TAG, "恢复备份后作废扫描索引失败：${it.message}") }
                    init()
                    iptvService.invalidate()
                    liveProbeService.invalidate()
                    _liveProbe.value = emptyMap()
                }
                syncLibraryStorageFault()
                result
            }
        }
    }

    override fun backupDir(): String = backupManager.dir().absolutePath

    override fun deleteBackup(name: String) = backupManager.delete(name)

    /**
     * 导出前把"还没落盘"的内存状态写回 JSON。
     * 刮削每 SAVE_BATCH 条才写一次、播放记录也有闸门延迟，直接打包可能漏掉最后几笔。
     * 这里按当前内存快照整份重写，不经过闸门——导出是低频操作，不会和常规写入打架。
     */
    private fun flushForBackup() {
        runCatching { serverStore.write(serversSerializer, _servers.value.map { srv ->
            // 内存里是明文密码，落盘必须重新加密（同 saveServer 的路径）
            if (srv.id in passwordNeedsRefill) srv else srv.copy(password = SecretBox.seal(srv.password))
        }) }
        runCatching { settingsStore.write(com.eleventv.tv.data.model.AppSettings.serializer(), _settings.value) }
        runCatching { libraryStore.writeAll(_library.value.entries) }
        syncLibraryStorageFault()
        // 2.3.9：导出前把增量日志收进整表，备份包里的 playback.json 始终是最新完整快照
        runCatching {
            synchronized(playbackWalLock) {
                if (playbackStore.write(playbackSerializer, _playback.value)) playbackJournal.clear()
            }
        }
        runCatching { trackPrefStore.write(trackPrefSerializer, _trackPrefs.value) }
        runCatching { liveFavoritesStore.write(liveFavoritesSerializer, _liveFavorites.value) }
    }

    private companion object {
        const val TAG = "ElevenTV"
        /** 探测结果推给 UI 的最小间隔：攒批减少重组，又不至于让失效台「半天不消失」 */
        const val PROBE_UI_THROTTLE_MS = 250L
        const val MAX_SCRAPE_CONCURRENCY = 3
        /** NFO 导出并发（P-02）：每个文件一次写请求，4 路足够缩短耗时又不至于压垮 NAS */
        const val NFO_EXPORT_CONCURRENCY = 4
        /** 刮削期间批量落盘间隔（条）；结束时另有一次无条件兜底写 */
        const val SAVE_BATCH = 100

        /** 刮削进度推给 UI 的最小间隔（2.3.9）：200ms 足够「实时」又不至于逐条重组 */
        const val SCRAPE_PROGRESS_MIN_INTERVAL_MS = 200L

        /**
         * 刮削中途两次落盘之间的最小时间窗：即使条数到了 SAVE_BATCH，距上次落盘不足这个
         * 间隔也先攒着，避免网络很快（或命中缓存重刮）时退化成高频整表写。
         */
        const val SAVE_MIN_INTERVAL_MS = 10_000L

        /** 刮削后推库的防抖窗口：连续重刮多条合并成一次上传+预热（2.4.8） */
        const val IMAGE_SYNC_DEBOUNCE_MS = 5_000L

        /** 测速读取量：8MB 够摊平首包抖动；太大会让用户干等好几秒 */
        const val SPEED_SAMPLE_BYTES = 8L * 1024 * 1024
        /** 参与测速的文件下限，低于这个量的文件读不出稳定带宽 */
        const val SPEED_MIN_FILE_BYTES = SPEED_SAMPLE_BYTES
        /** BFS 向下探的最深层数（0=根，1=根下子目录…）：够深但不至于跑成全库扫描 */
        const val SPEED_MAX_DEPTH = 4
        /** 每层最多处理的目录项：防巨型目录把「点一下测试」拖成几十秒 */
        const val SPEED_MAX_LISTED = 50

        // 纪录片分类已移除：扫描仍可能标 DOCUMENTARY，但 effectiveKind 把它们归入
        // 「剧集」，首页与导航不再给「纪录片」留行/入口。
        val HOME_KINDS = listOf(
            MediaKind.MOVIE,
            MediaKind.SERIES,
            MediaKind.ANIME,
            MediaKind.VARIETY,
        )
    }
}

/**
 * 扫描前后媒体库内容是否有变化（2.3.10 / 审查 四.2 / F-29）：按 id 比较条目内容，
 * 忽略仅顺序变化（顺序只影响展示、重扫可恢复，不值得为此复制整库）。
 */
internal fun libraryContentChanged(before: List<LibraryEntry>, after: List<LibraryEntry>): Boolean {
    if (before.size != after.size) return true
    val beforeById = HashMap<String, LibraryEntry>(before.size * 2)
    for (e in before) beforeById[e.id] = e
    for (e in after) if (beforeById[e.id] != e) return true
    return false
}

/**
 * 取片名尾部编号的数值，供「系列」内排序用（异形→异形2→异形3→异形4）。
 *
 * 末尾无数字（就是系列第一部，如「异形」「哈利波特」）返回 0，天然排在任何
 * 带编号的续作前面。按**数值**比而非字典序，避免「10」排在「2」前面。
 */
private fun dirOf(path: String): String = path.substringBeforeLast('/', "")

/**
 * 计算「[serverId]/[share] 下 [showDir] 这棵子树里所有视频文件的归属条目集合」（B-02）。
 *
 * 分季存放的剧集（`TV/剧名/Season 1`、`TV/剧名/Season 2`）在 `TV/剧名` 这层没有直接
 * 视频文件，只看 `ownersByDir[showDirKey]` 会恒为 null。这里合并 `showDir` 自身与
 * 所有以 `showDir/` 为前缀的下层目录的归属条目：只有集合恰好是当前这一条时，
 * 才认为该目录是这部剧独占的、可以安全写 `tvshow.nfo`。
 *
 * 纯函数，供 `exportNfo()` 调用，JVM 单测可直接覆盖。
 */
internal fun nfoShowDirOwners(
    ownersByDir: Map<String, Set<String>>,
    serverId: String,
    share: String,
    showDir: String,
): Set<String> {
    val base = "$serverId|$share|"
    val dirKey = base + showDir
    val prefix = if (showDir.isEmpty()) base else "$base$showDir/"
    val out = HashSet<String>()
    for ((key, owners) in ownersByDir) {
        if (key == dirKey || key.startsWith(prefix)) out += owners
    }
    return out
}

private fun stemOf(fileName: String): String = fileName.substringBeforeLast('.', fileName)

private fun dirKeyOf(file: MediaFile): String = "${file.serverId}|${file.share}|${dirOf(file.path)}"

/** 多个目录的共同上层目录（按路径分段比较；没有共同层时返回空串 = 根） */
private fun commonDirOf(dirs: List<String>): String {
    if (dirs.isEmpty()) return ""
    val split = dirs.map { it.trim('/').split('/').filter { s -> s.isNotEmpty() } }
    var common = split.first()
    for (parts in split.drop(1)) {
        var i = 0
        while (i < common.size && i < parts.size && common[i] == parts[i]) i++
        common = common.take(i)
    }
    return common.joinToString("/")
}

internal fun String.trailingNumber(): Int {
    val m = TRAILING_NUMBER_REGEX.find(this) ?: return 0
    return m.value.toIntOrNull() ?: 0
}

private val TRAILING_NUMBER_REGEX = Regex("\\d+$")

/**
 * 「把一次播放进度合并进播放记录列表」的纯函数——[LocalRepository.saveProgress] 里
 * `_playback.update { }` 的变换体。
 *
 * ## 为什么抽出来
 *
 * 这个变换有两条容易写错的约束，都只能在并发下才暴露：
 * 1. `previousWatched` 与返回值必须**取自同一份快照**。原实现读了两次
 *    `_playback.value`（先取 watchedFiles、再 filterNot 拼新列表），两次之间若有
 *    并发写（换集、另一路 saveProgress、remapPlayback），累积的「已看」就丢了；
 * 2. 整体必须是 `update {}` 的 CAS 循环，不能 `value = f(value)`。
 *
 * 抽成纯函数后，单测可以直接用多个线程对同一个 `MutableStateFlow` 跑 `update`，
 * 断言「N 条不同条目的进度并发写入后一条都不少」——这正是 P1-1 要钉住的行为。
 *
 * @param current 变换前的整份播放记录（由 `update` 传入，调用方不得再读第二遍 StateFlow）
 * @param now 记录时间戳，由调用方传入而不是在这里取：便于单测断言
 */
internal fun playbackWithProgress(
    current: List<PlaybackRecord>,
    entryId: String,
    file: MediaFile,
    positionMs: Long,
    durationMs: Long,
    now: Long,
): List<PlaybackRecord> {
    val clampedPosition = if (durationMs > 0L) positionMs.coerceAtMost(durationMs) else positionMs
    val progress = if (durationMs > 0L) {
        clampedPosition.toFloat() / durationMs
    } else {
        0f
    }
    // 「看过哪些集」要累积：这条记录本身只存最后播放的那一个文件，
    // 不累积的话换集之后上一集的「已观看」标记就没了
    val previousWatched = current.firstOrNull { it.entryId == entryId }?.watchedFiles.orEmpty()
    val record = PlaybackRecord(
        entryId = entryId,
        fileId = file.id,
        positionMs = clampedPosition,
        durationMs = durationMs,
        updatedAt = now,
        watchedFiles = PlaybackRecord.mergeWatched(previousWatched, file.id, progress),
    )
    // 同一条目只留最新那条记录（filterNot + 追加 = 「替换或插入」），
    // 其它条目的记录原样保留——这正是并发下最容易被整体覆盖掉的部分
    return current.filterNot { it.entryId == entryId } + record
}

/**
 * 手动标记已看 / 未看（2.4.15）的纯变换。
 *
 * 与 [playbackWithProgress] 一样必须是 `_playback.update {}` 的变换体：播放器 ticker
 * 可能同时在写进度，读-改-写会互相覆盖。
 *
 * 语义：
 * - 标已看：把文件并入 `watchedFiles`。当前记录文件被标记时进度置满（下次从头播）；
 *   标记别的文件时保留当前播放记录的位置与进度（不抢「继续播放」），只更新已看集合。
 * - 标未看：从 `watchedFiles` 移除。当前记录文件被取消时进度归零；若已看集合也空了，
 *   整条记录移除，避免「继续观看」留一条 0% 的僵尸记录。
 */
internal fun playbackWithManualWatched(
    current: List<PlaybackRecord>,
    entryId: String,
    file: MediaFile,
    watched: Boolean,
    now: Long,
): List<PlaybackRecord> {
    val existing = current.firstOrNull { it.entryId == entryId }
    val baseWatched = existing?.watchedFiles.orEmpty()

    if (watched) {
        val watchedFiles = if (file.id in baseWatched) baseWatched else baseWatched + file.id
        val rec = when {
            existing == null -> {
                val dur = file.durationMs.takeIf { it > 0L } ?: 1L
                PlaybackRecord(
                    entryId = entryId,
                    fileId = file.id,
                    positionMs = dur,
                    durationMs = dur,
                    updatedAt = now,
                    watchedFiles = watchedFiles,
                )
            }
            existing.fileId != file.id ->
                existing.copy(watchedFiles = watchedFiles, updatedAt = now)
            else -> {
                val dur = existing.durationMs.takeIf { it > 0L }
                    ?: file.durationMs.takeIf { it > 0L }
                    ?: 1L
                existing.copy(
                    positionMs = dur,
                    durationMs = dur,
                    watchedFiles = watchedFiles,
                    updatedAt = now,
                )
            }
        }
        return current.filterNot { it.entryId == entryId } + rec
    }

    if (existing == null) return current
    val watchedFiles = baseWatched - file.id
    val rec = if (existing.fileId == file.id) {
        if (watchedFiles.isEmpty()) null
        else existing.copy(
            positionMs = 0L,
            durationMs = 0L,
            watchedFiles = watchedFiles,
            updatedAt = now,
        )
    } else {
        if (watchedFiles == baseWatched) existing
        else existing.copy(watchedFiles = watchedFiles, updatedAt = now)
    }
    return if (rec == null) current.filterNot { it.entryId == entryId }
    else current.filterNot { it.entryId == entryId } + rec
}

/**
 * 「扫描后把播放记录按文件路径挂回当前条目 id」的纯函数（P1-1）——
 * [LocalRepository.remapPlayback] 里 `_playback.update { }` 的变换体。
 *
 * 抽成纯函数的理由与 [playbackWithProgress] 相同：这段逻辑只能在并发下暴露问题。
 * 旧实现是「读 `_playback.value` → 算 next → 直接赋值」，扫描收尾（IO 协程）与播放器
 * ticker 的 `saveProgress`（主线程）并发时，期间写入的新进度 / `watchedFiles` 会被旧快照
 * 整份覆盖。改成 `update {}` 后，变换体每次拿到的是 CAS 循环里的最新列表。
 *
 * 归属规则：
 * - 文件还在（`owner[fileId]` 有值）→ 挂到它当前所属条目的 id 上；
 * - 文件这次没读到（目录临时不可用）但条目还在 → 原样保留，下次扫描再对；
 * - 条目与文件都不在 → 丢弃。
 */
internal fun remapPlaybackRecords(
    current: List<PlaybackRecord>,
    entries: List<LibraryEntry>,
): List<PlaybackRecord> {
    val owner = HashMap<String, String>()
    for (e in entries) for (f in e.files) owner[f.id] = e.id
    val entryIds = entries.mapTo(HashSet()) { it.id }
    return current.mapNotNull { rec ->
        val newEntryId = owner[rec.fileId]
        when {
            newEntryId != null && newEntryId != rec.entryId -> rec.copy(entryId = newEntryId)
            newEntryId != null -> rec
            rec.entryId in entryIds -> rec
            else -> null
        }
    }
}

/**
 * 「扫描后裁掉已不存在文件的轨道偏好」的纯函数（P1-1）——
 * [LocalRepository.remapTrackPrefs] 里 `_trackPrefs.update { }` 的变换体。
 */
internal fun remapTrackPrefsList(
    current: List<TrackPref>,
    entries: List<LibraryEntry>,
): List<TrackPref> {
    val aliveFileIds = entries.flatMapTo(HashSet()) { e -> e.files.map { it.id } }
    return current.filter { it.fileId in aliveFileIds }
}

/**
 * 把 404 的自诊断提示挂到异常上：日志里保留原文，界面显示「原因 + 提示」。
 *
 * 提示本身也是 [AppText]（里面带真实子目录名、大小写修正建议），
 * 所以不能在这里拼成字符串——拼了就只剩中文。
 */
private fun DavException.withHint(hint: AppText?): DavException = DavException(
    message.orEmpty(),
    this,
    retryable = retryable,
    notFound = notFound,
    text = if (text == null) hint else AppText.Join(listOfNotNull(text, hint)),
)
