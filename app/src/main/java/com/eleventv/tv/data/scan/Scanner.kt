package com.eleventv.tv.data.scan

import android.util.Log
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.model.StorageProtocol
import com.eleventv.tv.data.local.LocalStorage
import com.eleventv.tv.data.nfs.NfsStorage
import com.eleventv.tv.data.smb.SmbPool
import com.eleventv.tv.data.smb.SmbStorage
import com.eleventv.tv.data.scrape.TmdbSource
import com.eleventv.tv.data.storage.RemoteEntry
import com.eleventv.tv.data.storage.RemoteStorage
import com.eleventv.tv.data.util.runBounded
import com.eleventv.tv.data.webdav.WebDavStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

/** 扫描进度 */
data class ScanProgress(
    val scanned: Int = 0,
    val found: Int = 0,
    val currentPath: String = "",
    /** 读不动的目录数：>0 说明这次结果是「不完整」的，必须告诉用户 */
    val failedDirs: Int = 0,
    /**
     * 因层级超过 [Scanner.MAX_DEPTH] 被跳过的目录数（2.2.9 新增）。
     *
     * 与 [failedDirs] 分开计数：超深目录是「主动放弃」，不是「读失败」，
     * 见 [ScanResult.skippedDeepDirs]。
     */
    val skippedDeepDirs: Int = 0,
)

/**
 * 扫描结果。
 *
 * 带回 [failedDirs] 是因为之前的 `walk` 用 `runCatching { ... }.getOrElse { return }` 吞掉了
 * 目录读取失败：NAS 权限变更或瞬时断连时，扫描会安静地少一批条目，任务栏还写「扫描完成：123 部」。
 * 用户以为片子没了，实际上是没读到。
 */
data class ScanResult(
    val entries: List<LibraryEntry> = emptyList(),
    val failedDirs: Int = 0,
    /**
     * 读不动的目录路径清单（带服务器名，形如 `「客厅NAS」/TV/进击的巨人`）。
     *
     * 之前只带 [failedDirs] 个数，用户看到「1 个目录读取失败」却不知是哪条路径，
     * 排查全靠 logcat。[failedDirs] 保留作计数（`== failedDirPaths.size`），清单供 UI 直接列出。
     */
    val failedDirPaths: List<String> = emptyList(),
    /**
     * 因层级超过 [MAX_DEPTH] 被跳过的目录数（2.2.9 新增）。
     *
     * 以前这类目录被算进 [failedDirs]，后果是双重的：`LocalRepository.scan()` 用
     * `failedDirs == 0` 决定要不要写增量快照，于是**库深超过 8 层时永远不写快照**
     * （增量扫描形同关闭，每次全量）；同时任务栏**永远**报「N 个目录读取失败，
     * 结果可能不完整」，真正的读失败淹没在这条噪声里没人看得见。
     *
     * 超深目录确实是「这部分片子没扫到」，所以它仍然要**出现在文案里**、也仍然让
     * 上一轮的条目被保留（见 `LocalRepository.scan()` 的增量合并分支），
     * 但它是**可预期的稳定状态**（层级不会自己变），不该阻止快照落盘。
     */
    val skippedDeepDirs: Int = 0,
    /** 被跳过的超深目录路径清单（格式同 [failedDirPaths]） */
    val skippedDeepDirPaths: List<String> = emptyList(),
    /** 本次扫描产生的新快照，调用方负责持久化；下次扫描时传入以跳过无变化的子树 */
    val newSnapshot: ScanSnapshot = ScanSnapshot(),
    /** 本次有多少个目录因指纹命中快照而跳过了子树遍历 */
    val skippedDirs: Int = 0,
    /**
     * 扫描时读到的 NFO 文本：key 与 `MediaFile.id` 同格式（`serverId|share|相对路径`）。
     *
     * 只在 [AppSettings.nfoImportEnabled] 开启时收集；目录读取失败的 NFO 自然不在表里。
     */
    val nfoByPath: Map<String, String> = emptyMap(),
)

/**
 * 媒体库扫描（SMB / WebDAV 共用）。
 *
 * 按服务器逐个走目录树，把视频文件解析成 [MediaFile]，再按剧名聚合成 [LibraryEntry]。
 * 只读目录，不改动 NAS 上任何文件。
 *
 * 目录访问抽象成 [RemoteStorage]：协议差异（握手、认证、列目录的请求形态）全部留在
 * 各自的实现里，这一层只管「遍历 + 解析 + 归并」。
 */
class Scanner internal constructor(
    private val pool: SmbPool,
    /**
     * 单测注入点（2.2.37）：按服务器提供 [RemoteStorage]，替代真实的 SMB/WebDAV/NFS
     * 访问，用来在 JVM 上验证 M2 并发上限与 M4 深层 TTL 回放的请求行为。
     * 生产路径为 null，走下方按协议构造的真实存储。
     */
    private val openStorage: ((SmbServer, ScanLimiter) -> RemoteStorage)?,
    /** 时钟注入（M4 TTL 过期判定用；默认系统时钟） */
    private val nowMs: () -> Long,
    /** 深层目录 TTL（M4）；单测可注入短窗口验证过期回落实扫 */
    private val deepTtlMs: Long,
) {

    /** 生产入口：真实协议存储 + 系统时钟 */
    constructor(pool: SmbPool) : this(pool, null, { System.currentTimeMillis() }, DEEP_REPLAY_TTL_MS)

    /** 一个文件连同它的解析结果：归并时两个键都要用（见 [groupEntries]） */
    private class Found(val file: MediaFile, val parsed: ParsedName)

    /**
     * 增量扫描的运行时状态：把「上一份快照 + 本轮新快照 + 命中计数」装在一起，
     * 让 [walk] 递归时能共享同一个可变 map，不必层层传参。
     *
     * @param enabled 是否启用增量（[AppSettings.incrementalScan] 且上一份快照版本匹配）
     * @param prev 上一份 [ScanSnapshot]（`enabled=false` 时为 null）
     * @param next 本轮要落盘的新快照目录表（每层 list 成功时写一条）
     * @param skippedDirs 因指纹命中而跳过整棵子树的目录数
     */
    private class SnapshotState(
        val enabled: Boolean,
        val prev: ScanSnapshot?,
        /** M4：是否允许深层 TTL 回放（增量扫描 + 用户开启深层复查 + 快照版本匹配） */
        val deepEnabled: Boolean = false,
        /** 本轮扫描统一的「现在」时间（M4：verifiedAt / stableRounds 判定用，避免逐目录漂移） */
        val now: Long = 0L,
        /** 2.3.10（F-30）：懒加载基线按需解码目录 files 列表；null = prev 已带完整 files */
        val loadFiles: ((String) -> List<ScanSnapshot.SnapFile>?)? = null,
        /** 2.4.10 审查 P3-1：批量按需解码（回放子树时一次加锁/一次查询） */
        val loadFilesBatch: ((Collection<String>) -> Map<String, List<ScanSnapshot.SnapFile>>?)? = null,
    ) {
        /** 目录遍历并发进行，所有共享集合都必须是线程安全的（P-02） */
        val next: MutableMap<String, ScanSnapshot.DirSnapshot> = ConcurrentHashMap()
        val skippedDirs: AtomicInteger = AtomicInteger(0)
    }

    /**
     * 候选视频文件：只记目录项，解析放到遍历全部结束之后。
     *
     * 因为「`01.mkv` 是不是第 1 集」这件事，单看一个文件永远定不了——
     * 必须知道同目录里还有 02、03… 才能确认它是分集而不是片名。
     */
    private class RawFile(
        val id: String,
        val serverId: String,
        val share: String,
        val relPath: String,
        val fileName: String,
        val sizeBytes: Long,
        val modifiedAt: Long,
        val kindOverride: MediaKind?,
    ) {
        /** 所在目录（文件直接放在根目录时为空串） */
        val dir: String get() = relPath.substringBeforeLast('/', "")

        /**
         * 目录的全局身份。
         *
         * 带上 serverId + share：两台 NAS 上都有 `剧集/Show/01.mkv` 时，
         * 按裸路径统计会让「A 服务器只有 1 个数字文件」被 B 服务器的兄弟文件凑够阈值。
         */
        val dirKey: String get() = "$serverId|$share|$dir"
    }

    suspend fun scan(
        servers: List<SmbServer>,
        settings: AppSettings,
        onProgress: (ScanProgress) -> Unit = {},
        /** 上一份扫描快照；`incrementalScan` 开时命中指纹的目录跳过子树遍历 */
        snapshot: ScanSnapshot? = null,
        /**
         * 增量回放时是否允许复用快照里已读过的 `.nfo`（P-01）。
         *
         * 只有上一轮媒体库非空时才能复用：恢复备份/清空媒体库后上一轮的条目没了，
         * 即使目录没变也必须重新读 NFO 把元数据灌回来。`clearScraped()` 会作废快照。
         */
        reuseNfo: Boolean = true,
        /**
         * 2.3.10（审查 四.4 / F-30）：`snapshot` 来自拆列懒加载时（目录 `filesDeferred=true`），
         * 回放到某目录前用它按需解码该目录的 `files` 列表；null = 快照已带完整 files
         * （回退模式 / 迁移后完整快照 / 单测直接构造）。
         */
        loadSnapshotFiles: ((String) -> List<ScanSnapshot.SnapFile>?)? = null,
        /**
         * 2.4.10 审查 P3-1：批量版 [loadSnapshotFiles]，回放整棵子树时一次加锁批量读取解码；
         * null 时退回逐个调用 [loadSnapshotFiles]。
         */
        loadSnapshotFilesBatch: ((Collection<String>) -> Map<String, List<ScanSnapshot.SnapFile>>?)? = null,
    ): ScanResult = withContext(Dispatchers.IO) {
        val minBytes = settings.minFileSizeMb.toLong() * 1024 * 1024
        // 影响「哪些文件被接受」的设置签名；与快照里的不一致就强制全量
        val settingsSig = settings.videoExtensions.sorted().joinToString(",") + "|" + settings.minFileSizeMb
        // 能否「回放命中」取决于上一份快照是否存在、版本与设置签名都对得上；
        // 但无论能否命中，本轮都要把各目录指纹写进新快照，供下次比对——
        // 所以 SnapshotState 恒创建，prev 仅在增量可用时带上。
        val canReplay = settings.incrementalScan && snapshot != null &&
            snapshot.version == ScanSnapshot.VERSION &&
            snapshot.settingsSig == settingsSig
        val snap = SnapshotState(
            enabled = canReplay,
            prev = if (canReplay) snapshot else null,
            deepEnabled = canReplay && settings.incrementalDeepScan,
            now = nowMs(),
            loadFiles = if (canReplay) loadSnapshotFiles else null,
            loadFilesBatch = if (canReplay) loadSnapshotFilesBatch else null,
        )
        // 扩展名只认设置里那一条：以前还叠了一个 FilenameParser.isVideoFile，
        // 于是用户新增 `strm` / `vob` 之类的扩展名永远不生效（白名单有两份，改一份没用）
        // 与内置白名单取并集：设置项目前只能看不能改（且旧库里的默认值比内置少
        // webm/m4v/divx），只认设置值会让这些文件突然扫不到
        val allowedExt = (settings.videoExtensions + FilenameParser.VIDEO_EXTENSIONS)
            .map { it.trim().lowercase().removePrefix(".") }
            .filter { it.isNotEmpty() }
            .toSet()
        val raw = ArrayList<RawFile>()
        val rawLock = Any()
        val foundCount = AtomicInteger(0)
        val seenIds = ConcurrentHashMap.newKeySet<String>()
        val failedDirPaths = Collections.synchronizedList(ArrayList<String>())
        // 超深被跳过的目录单独收集：它不该阻止快照落盘，见 ScanResult.skippedDeepDirs
        val skippedDeepPaths = Collections.synchronizedList(ArrayList<String>())
        val nfoByPath = ConcurrentHashMap<String, String>()
        // 2.2.37（M2）：多台服务器/多个根并发遍历，扫描计数全局共享；进度上报按时间节流，
        // 避免几台服务器同时跑时把 StateFlow 刷成上百次/秒。
        // 同时最多 SERVER_CONCURRENCY 台服务器在跑；单台内部并发仍由 per-server limiter
        // 控制（WebDAV 固定 1 路串行，避免压垮 NAS；SMB 3 路；NFS 2 路）。
        val scannedTotal = AtomicInteger(0)
        val lastReportedAt = AtomicLong(0L)
        val lastReportedPath = AtomicReference("")

        fun reportProgress(path: String, force: Boolean = false) {
            val nowMs = System.currentTimeMillis()
            val last = lastReportedAt.get()
            if (!force && nowMs - last < PROGRESS_MIN_INTERVAL_MS) return
            if (!force && !lastReportedAt.compareAndSet(last, nowMs)) return
            lastReportedAt.set(nowMs)
            if (path.isNotEmpty()) lastReportedPath.set(path)
            onProgress(
                ScanProgress(
                    scanned = scannedTotal.get(),
                    found = foundCount.get(),
                    currentPath = path.ifEmpty { lastReportedPath.get() },
                    failedDirs = failedDirPaths.size,
                    skippedDeepDirs = skippedDeepPaths.size,
                ),
            )
        }

        /** 单台服务器的整段遍历：自己的 NFO/文件回调闭包 + 该服务器专用的协议限流器 */
        suspend fun runServer(server: SmbServer): List<String> {
            val onNfo: ((String, String) -> Unit)? = if (settings.nfoImportEnabled) {
                { relPath, content ->
                    nfoByPath["${server.id}|${server.share}|$relPath"] = content
                }
            } else {
                null
            }

            val onFile: (RemoteEntry, String, MediaKind?) -> Unit = onFile@{ entry, relPath, kindOverride ->
                coroutineContext.ensureActive()

                // 只扫描视频文件：海报 jpg、元数据 nfo、字幕 srt 之类的附属文件
                // 在遍历回调入口就丢掉，连「已扫描 N」计数与进度路径都不参与。
                // 以前白名单只挡住了「入库」，这些文件仍被计数、还会把 currentPath
                // 显示成 xxx.jpg，看起来像在扫一堆图片，也把进度数字灌水。
                val ext = entry.name.substringAfterLast('.', "").lowercase()
                if (ext !in allowedExt) return@onFile

                val n = scannedTotal.incrementAndGet()
                val accepted = entry.sizeBytes <= 0 || entry.sizeBytes >= minBytes

                if (accepted) {
                    val id = "${server.id}|${server.share}|$relPath"
                    // 同一个文件可能被两个根目录都遍历到（比如根填了 /Video 又填了 /Video/Tv）
                    if (seenIds.add(id)) {
                        val rf = RawFile(
                            id = id,
                            serverId = server.id,
                            share = server.share,
                            relPath = relPath,
                            fileName = entry.name,
                            sizeBytes = entry.sizeBytes,
                            modifiedAt = if (entry.modifiedAt > 0) entry.modifiedAt else entry.createdAt,
                            kindOverride = kindOverride,
                        )
                        synchronized(rawLock) { raw += rf }
                        foundCount.incrementAndGet()
                    }
                }

                if (n % 25 == 0) reportProgress(relPath)
            }

            // 每个服务器按协议限并发。WebDAV 固定 1 路串行（2.2.33 真机对照实测，
            // 同一台群晖 NAS、同一份 332 部媒体库）：
            //   1 路：扫描 55 秒，0 个目录失败 / 0 个 NFO 失败，NAS 全程 5006 正常响应；
            //   上限 2（起始 1，成功 8 次后恢复到 2）：两轮分别 2 个 / 4 个目录失败、
            //     4 / 5 个 NFO 失败，扫描期间 NAS 整机不可达窗口 20–40 秒；
            //   上限 3 起始 2：更频繁的整机不可达与十余个目录失败（2.2.32 实测）。
            // NAS 的 Apache/TLS 处理能力扛不住 2 路以上并发 PROPFIND，因此不再恢复并发；
            // 仍走 AdaptiveLimiter，共享集合全部线程安全，语义与串行一致。
            // SMB 3 路（同一会话多路复用）；NFS 只有一条串行 RPC 连接，并发只会排队，
            // 保持 2 路让解析/落库与网络读叠一点即可。
            // 2.2.37（M2）：多台服务器并发时各台各有一份 limiter（=每台上限不变），
            // 因此 WebDAV 每台仍严格 1 路，多 NAS 之间可并行。
            val concurrency = when (server.protocol) {
                StorageProtocol.WEBDAV -> SCAN_CONCURRENCY_WEBDAV
                StorageProtocol.NFS -> SCAN_CONCURRENCY_NFS
                StorageProtocol.SMB -> SCAN_CONCURRENCY_SMB
                StorageProtocol.LOCAL -> SCAN_CONCURRENCY_LOCAL
            }
            val limiter: ScanLimiter = when (server.protocol) {
                StorageProtocol.WEBDAV -> AdaptiveLimiter(SCAN_CONCURRENCY_WEBDAV)
                StorageProtocol.SMB -> AdaptiveLimiter(SCAN_CONCURRENCY_SMB)
                StorageProtocol.NFS -> AdaptiveLimiter(SCAN_CONCURRENCY_NFS)
                StorageProtocol.LOCAL -> AdaptiveLimiter(SCAN_CONCURRENCY_LOCAL)
            }
            val injected = openStorage
            if (injected != null) {
                // 单测注入：按服务器给假存储；这里同样走 .use 关闭
                return injected.invoke(server, limiter).use { storage ->
                    walkRoots(
                        storage, server, onFile, snap, skippedDeepPaths, onNfo,
                        limiter, reuseNfo, concurrency,
                    )
                }
            }
            return when (server.protocol) {
                // SMB：每次 list/read 通过池取用连接（用完归还，不关闭），并发遍历各走各的调用
                StorageProtocol.SMB -> walkRoots(
                    PooledSmbStorage(pool, server), server, onFile, snap, skippedDeepPaths, onNfo,
                    limiter, reuseNfo, concurrency,
                )
                // WebDAV：一次性客户端，用完即弃——它没有需要复用的长连接
                StorageProtocol.WEBDAV -> WebDavStorage(server).use { dav ->
                    walkRoots(
                        dav, server, onFile, snap, skippedDeepPaths, onNfo,
                        limiter, reuseNfo, concurrency,
                    )
                }
                // NFS：一次扫描一条会话，结束时直接关连接（2.3.5 起不再发 UMNT）
                StorageProtocol.NFS -> NfsStorage(server).use { nfs ->
                    walkRoots(
                        nfs, server, onFile, snap, skippedDeepPaths, onNfo,
                        limiter, reuseNfo, concurrency,
                    )
                }
                // 本地 / USB：直接按绝对路径列目录（2.4.16），无连接可关
                StorageProtocol.LOCAL -> LocalStorage(server).use { local ->
                    walkRoots(
                        local, server, onFile, snap, skippedDeepPaths, onNfo,
                        limiter, reuseNfo, concurrency,
                    )
                }
            }
        }

        // 2.2.37（M2）：多台服务器并发（默认 2 台），总耗时由「各台之和」趋近「最慢的一台 + 次慢」；
        // 共享集合（raw/seenIds/failed/nfo/snap.next/计数）均已线程安全。
        runBounded(servers.filter { it.enabled }, SERVER_CONCURRENCY, Dispatchers.IO) { server ->
            val serverFailed = runServer(server)
            failedDirPaths += serverFailed.map { "${server.display} ${if (it.isBlank()) "/" else it}" }
        }
        // 收尾进度：路径沿用最后见到的那个，数值取全局累计
        reportProgress("", force = true)

        if (failedDirPaths.isNotEmpty()) {
            Log.w(TAG, "有 ${failedDirPaths.size} 个目录读取失败，本次扫描结果可能不完整：$failedDirPaths")
        }
        if (skippedDeepPaths.isNotEmpty()) {
            Log.w(TAG, "有 ${skippedDeepPaths.size} 个目录层级超过 $MAX_DEPTH 被跳过：$skippedDeepPaths")
        }

        // 第二遍：先把「哪些目录靠文件名里的连续数字当集号」统计出来，再解析。
        // 这一步不能省——`/剧集/Show/xxx01xxx.mkv` 这种命名，纯看一个文件
        // 无从判断 `01` 是第 1 集还是片名，于是每集都成了一条独立「电影」。
        // 并发遍历下 raw 的收集顺序不稳定：按 id 排序后再解析，保证归并/多数票结果确定。
        val rawFiles = synchronized(rawLock) { raw.sortedBy { it.id } }
        val numericDirs = numericEpisodeDirs(rawFiles)
        // 每个目录里有多少视频文件：≥2 说明是「合集/导演文件夹」，目录名不能当片名
        val videoCountByDir = rawFiles.groupingBy { it.dirKey }.eachCount()
        val found = ArrayList<Found>(rawFiles.size)
        for (r in rawFiles) {
            coroutineContext.ensureActive()
            val episodeFromDir = numericDirs[r.dirKey]?.get(r.id)
            val parsed = FilenameParser.parse(
                fileName = r.fileName,
                relPath = r.relPath,
                numericEpisode = episodeFromDir != null,
                numericEpisodeNumber = episodeFromDir,
                sameDirVideoFiles = videoCountByDir[r.dirKey] ?: 1,
            )
            found += Found(
                file = MediaFile(
                    id = r.id,
                    serverId = r.serverId,
                    share = r.share,
                    path = r.relPath,
                    fileName = r.fileName,
                    sizeBytes = r.sizeBytes,
                    modifiedAt = r.modifiedAt,
                    seasonNumber = parsed.season ?: 1,
                    episodeNumber = parsed.episode ?: 1,
                    episodeTo = parsed.episodeTo,
                    seasonKnown = parsed.season != null,
                    episodeKnown = parsed.episode != null,
                    kindOverride = r.kindOverride,
                    episodeTitle = parsed.episodeTitle,
                    quality = parsed.quality,
                    codec = parsed.codec,
                ),
                parsed = parsed,
            )
        }

        ScanResult(
            entries = groupEntries(found).sortedByDescending { it.addedAt },
            failedDirs = failedDirPaths.size,
            failedDirPaths = failedDirPaths,
            skippedDeepDirs = skippedDeepPaths.size,
            skippedDeepDirPaths = skippedDeepPaths,
            newSnapshot = ScanSnapshot(settingsSig = settingsSig, dirs = snap.next),
            skippedDirs = snap.skippedDirs.get(),
            nfoByPath = nfoByPath,
        )
    }

    /**
     * 遍历一个服务器的所有媒体库根。
     *
     * 一个服务器可以有多个根（Movie → 电影、Tv → 剧集），各根独立遍历；
     * 用户给根指定的类型随回调带出去，扫描器据此跳过「按文件名猜类型」。
     *
     * @return 读取失败的目录路径清单（裸相对路径，含递归下去的；空清单 = 全部读通）
     */
    private suspend fun walkRoots(
        storage: RemoteStorage,
        server: SmbServer,
        onFile: (RemoteEntry, String, MediaKind?) -> Unit,
        snap: SnapshotState? = null,
        /** 收集「层级超限被跳过」的目录（与读失败分开，见 [ScanResult.skippedDeepDirs]） */
        skippedDeep: MutableList<String> = ArrayList(),
        /** NFO 收集回调（相对路径, 文本）；null 表示未开启 NFO 导入 */
        onNfo: ((String, String) -> Unit)? = null,
        /** 并发限流器（同一服务器的所有目录共享） */
        limiter: ScanLimiter? = null,
        reuseNfo: Boolean = true,
        /** 每层子目录并发遍历的 worker 数（同时受 [limiter] 限流） */
        workers: Int = SCAN_CONCURRENCY_SMB,
    ): List<String> {
        val dirKeyPrefix = "${server.id}|${server.share}"
        // 2.2.37（M2）：一台服务器的多个媒体库根并发遍历（默认 2 路），各根 visited 独立，
        // 共享同一个 per-server limiter（并发总额仍受协议上限约束）；失败清单按根汇总。
        val failed = Collections.synchronizedList(ArrayList<String>())
        runBounded(server.roots, ROOT_CONCURRENCY, Dispatchers.IO) { root ->
            // visited 按根独立：两个根存在包含关系时（/Video 与 /Video/Tv），后一个根仍要
            // 按自己的 kindOverride 走一遍，否则类型覆写会丢。防环只针对「单个根内部的目录自引用」。
            val visited: MutableSet<String> = ConcurrentHashMap.newKeySet()
            val rootOnFile: (RemoteEntry, String) -> Unit = { entry, relPath ->
                onFile(entry, relPath, root.kind)
            }
            val firstFailed = walk(
                storage, root.path, 0, visited, rootOnFile, snap, dirKeyPrefix, skippedDeep, onNfo,
                limiter, reuseNfo, workers,
            )
            // 2.2.32：首轮失败的目录等一小段恢复时间后串行补扫一次，仍失败才上报
            val remaining = if (firstFailed.isEmpty()) {
                firstFailed
            } else {
                retryFailedDirs(
                    storage, root.path, firstFailed, rootOnFile, snap, dirKeyPrefix, skippedDeep,
                    onNfo, limiter, reuseNfo,
                )
            }
            synchronized(failed) { failed += remaining }
        }
        return failed.toList()
    }

    /**
     * 失败目录的二次遍历（2.2.32）。
     *
     * 瞬时故障（NAS 过载、TLS/连接抖动、Wi-Fi 瞬断）常导致首轮一小批目录失败；立刻计入失败
     * 会让界面报「N 个目录读取失败、结果可能不完整」，并触发增量合并保留旧条目。等一小段
     * 恢复时间后，对失败目录按原深度补扫一次（单 worker 串行，配合 WebDAV 的退避闸门），
     * 仍失败的才留在最终结果里。
     *
     * 必须用独立的 visited 集合：首轮失败路径已被记进原 visited，复用会让 walk 误判成
     * 「重复目录」直接返回空清单，把失败当成功。
     */
    private suspend fun retryFailedDirs(
        storage: RemoteStorage,
        rootPath: String,
        failedPaths: List<String>,
        onFile: (RemoteEntry, String) -> Unit,
        snap: SnapshotState?,
        dirKeyPrefix: String,
        skippedDeep: MutableList<String>,
        onNfo: ((String, String) -> Unit)?,
        limiter: ScanLimiter?,
        reuseNfo: Boolean,
    ): List<String> {
        val pending = failedPaths.distinct()
        if (pending.isEmpty()) return emptyList()
        // delay 可被协程取消即时打断，「停止扫描」不必等这段恢复时间
        delay(RETRY_PASS_DELAY_MS)
        val visited: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val stillFailed = ArrayList<String>()
        val rootDepth = pathSegments(rootPath)
        for (path in pending) {
            coroutineContext.ensureActive()
            // 还原首轮 walk 里该路径的深度：depth = 相对根的子段数，避免补扫时把
            // 「根本身带前缀」或「深层失败目录」算错层级（过深会被误当 MAX_DEPTH 跳过）
            val depth = (pathSegments(path) - rootDepth).coerceAtLeast(0)
            stillFailed += walk(
                storage, path, depth, visited, onFile, snap, dirKeyPrefix, skippedDeep, onNfo,
                limiter, reuseNfo,
                workers = 1,
            )
        }
        return stillFailed
    }

    /**
     * 深度优先遍历。深度上限 8，跳过 NAS 元数据目录。
     *
     * @return 读取失败的目录路径清单（含递归下去的；空清单 = 全部读通）
     */
    private suspend fun walk(
        storage: RemoteStorage,
        path: String,
        depth: Int,
        visited: MutableSet<String>,
        onFile: (RemoteEntry, String) -> Unit,
        snap: SnapshotState? = null,
        dirKeyPrefix: String = "",
        skippedDeep: MutableList<String> = ArrayList(),
        onNfo: ((String, String) -> Unit)? = null,
        limiter: ScanLimiter? = null,
        reuseNfo: Boolean = true,
        /** 子目录并行遍历的 worker 数（由 scan 按协议传入） */
        workers: Int = SCAN_CONCURRENCY_SMB,
    ): List<String> {
        if (depth > MAX_DEPTH) {
            // 超深目录必须让用户知道：返回空清单会让「零结果保护」和「失败目录增量合并」
            // 两条兜底都不触发，深层目录里的片子被静默丢弃，界面还写着「扫描完成」。
            // 带上路径，任务栏能直接告诉用户是这一层被跳了。
            //
            // 2.2.9：但它**不再计入 failedDirs**。以前两类混在一个计数里，`failedDirs == 0`
            // 是「写不写增量快照」的闸门，于是库深超过 8 层时每次扫描都「有失败」——
            // 快照永远不写（增量扫描形同关闭，每次全量）、任务栏永远报「结果可能不完整」，
            // 真正的读失败反而被这条固定噪声盖住。超深是**稳定的可预期状态**（层级不会
            // 自己变），与「这次没读到」性质不同，所以拆成 skippedDeepDirs 单独上报：
            // 文案照样说，上一轮的条目照样保留，只是不再阻止快照落盘。
            Log.w(TAG, "目录层级超过 $MAX_DEPTH，已跳过：$path")
            skippedDeep += path
            return emptyList()
        }
        // 服务器返回的 href 与请求 URL 编码形式不一致时，目录会把自己列成子项。
        // 不给环加一道闸，walk 会一路递归到深度上限并产生大量重复条目。
        if (!visited.add(path.trimEnd('/'))) {
            Log.w(TAG, "检测到重复目录路径，已跳过：$path")
            return emptyList()
        }
        // runInterruptible：协程取消时打断阻塞中的 WebDAV 请求（DavHttp 靠线程中断
        // cancel 底层 call），「停止扫描」不必再等最坏 connect+read 的 40 秒
        val items = try {
            val listed = if (limiter == null) {
                runInterruptible { storage.list(path) }
            } else {
                limiter.withPermit { runInterruptible { storage.list(path) } }
            }
            limiter?.onSuccess()
            listed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 取消与异常同时发生：以取消为准，别把被打断的目录记成「读取失败」
            coroutineContext.ensureActive()
            limiter?.onFailure()
            Log.w(TAG, "跳过目录 $path：${e.message}")
            return listOf(path)
        }

        // 单次遍历完成「过滤隐藏项 + 拆出文件签名 / 子目录 name·mtime」（P-05-4）：
        // 大目录下少 3 次临时集合分配。
        val visible = ArrayList<RemoteEntry>(items.size)
        val fileSigs = ArrayList<String>(items.size)
        val subDirMtimes = ArrayList<Pair<String, Long>>()
        for (it in items) {
            if (it.name.startsWith(".") || it.name.startsWith("@") || it.name.lowercase() in SKIP_DIRS) {
                continue
            }
            visible += it
            if (it.isDirectory) {
                subDirMtimes += it.name to it.modifiedAt
            } else {
                fileSigs += ScanSnapshot.fileSignature(it.name, it.sizeBytes, it.modifiedAt)
            }
        }
        val curFp = ScanSnapshot.fingerprint(fileSigs, subDirMtimes)

        val dirKey = dirKeyPrefix + "|" + (if (path.isBlank()) "" else path)

        // 增量模式：指纹命中（本目录直接内容 + 所有直接子目录的 name/mtime 都没变）。
        // 1) 直接子目录都是叶子 → 整棵子树原样回放，一层都不再 list（原有安全路径）；
        // 2) 否则若开启 M4 深层复查、当前深度 ≥ 1 且所有非叶子子目录都在 TTL 内完整校验过
        //    并连续多轮未变 → 整棵回放、不再往下 list（新片最迟 TTL 后/全量重扫时出现）。
        // 叶子规则来自目录 mtime 不向祖父传播：存在孙目录时必须继续向下 list 一层，
        // 否则往 Season 1 里新加一集时，上层目录指纹不变会整棵回放、永远发现不了新集（B-06）。
        val prev = if (snap != null && snap.enabled) snap.prev else null
        val prevDir = prev?.dirs?.get(dirKey)
        val fpMatched = prev != null && prevDir != null && prevDir.fingerprint == curFp
        if (snap != null && prev != null && prevDir != null && fpMatched) {
            // 2.3.10（F-30）：回放的 files 可能按需懒加载——先解析整棵子树；
            // 任何一层取不到（坏行/缺行）就放弃回放、落到下面正常实扫本目录，
            // 绝不输出空文件列表假装回放成功（那会丢片）。
            val replayed = when {
                // 叶子安全回放：父层指纹已含每个叶子子目录的 mtime，等价于本轮完整校验；
                // 刷新 verifiedAt 并累计连续未变轮次（M4），供上层将来做深层 TTL 判定
                subtreeReplayable(prev, dirKeyPrefix, path) -> replaySubtree(
                    snap, dirKeyPrefix, path, onFile, storage, onNfo, reuseNfo, limiter,
                    verifiedAtNow = snap.now, bumpStable = true,
                )
                // 深层 TTL 回放（M4）：本轮已实际列出当前目录（深度 ≥ DEEP_REPLAY_MIN_DEPTH），
                // 指纹命中且非叶子子目录都在 TTL 内且稳定多轮 → 整棵回放（保留旧 verifiedAt）
                snap.deepEnabled && deepSubtreeReplayable(
                    prev, dirKeyPrefix, path, depth, snap.now, deepTtlMs,
                ) -> replaySubtree(
                    snap, dirKeyPrefix, path, onFile, storage, onNfo, reuseNfo, limiter,
                    verifiedAtNow = null, bumpStable = true,
                )
                else -> false
            }
            if (replayed) {
                snap.skippedDirs.incrementAndGet()
                return emptyList()
            }
        }

        val failed = ArrayList<String>()
        val nfoFiles = ArrayList<ScanSnapshot.SnapFile>()
        val children = visible.filter { it.isDirectory }
        val files = visible.filter { !it.isDirectory }

        for (item in files) {
            val child = if (path.isBlank()) item.name else "$path/${item.name}"
            onFile(item, child)
            if (onNfo != null && item.name.endsWith(".nfo", ignoreCase = true) &&
                readNfo(storage, item, child, onNfo, limiter)) {
                nfoFiles += ScanSnapshot.SnapFile(item.name, item.sizeBytes, item.modifiedAt)
            }
        }

        if (children.isNotEmpty()) {
            // 子目录用固定数量 worker 并行遍历（审查 2.2.27 P2），避免宽目录按子目录数
            // 一次性创建协程；实际 I/O 仍由共享的 limiter 限流（P-02）。
            // 失败清单由各 worker 汇总，必须加锁——之前是在 awaitAll 后由父协程串行合并。
            runBounded(children.toList(), workers) { item ->
                val child = if (path.isBlank()) item.name else "$path/${item.name}"
                val sub = walk(
                    storage, child, depth + 1, visited, onFile, snap, dirKeyPrefix,
                    skippedDeep, onNfo, limiter, reuseNfo, workers,
                )
                synchronized(failed) { failed += sub }
            }
        }

        // 新快照在遍历结束后再写：nfoFiles 只记录「读取成功」的 .nfo，失败的下一轮会重试。
        // 并发下 next 是 ConcurrentHashMap，各目录写各自的 dirKey，不冲突。
        if (snap != null) {
            // M4：连续未变轮次 = 指纹与上一轮一致时 +1（封顶），变化/首次归零
            val prevStableRounds = prevDir?.stableRounds ?: 0
            val stableRounds = if (fpMatched) {
                minOf(ScanSnapshot.MAX_STABLE_ROUNDS, prevStableRounds + 1)
            } else {
                0
            }
            // M4：整棵子树「最近一次完整校验时间」。叶子目录即本轮；有子目录时取各子目录结果
            // 的最小值——某个子目录本轮读失败（没写快照）或只做了深层 TTL 回放（保留旧时间），
            // 都会把值拉回更早的时间，绝不虚报「整棵刚验证过」。
            val verifiedAt: Long = if (children.isEmpty()) {
                snap.now
            } else {
                var minChild = snap.now
                for (c in children) {
                    val childPath = if (path.isBlank()) c.name else "$path/${c.name}"
                    val childSnap = snap.next[dirKeyPrefix + "|" + childPath]
                    minChild = minOf(minChild, childSnap?.verifiedAt ?: 0L)
                }
                minChild
            }
            snap.next[dirKey] = ScanSnapshot.DirSnapshot(
                fingerprint = curFp,
                files = files.map { ScanSnapshot.SnapFile(it.name, it.sizeBytes, it.modifiedAt) },
                subDirs = children.map { ScanSnapshot.SnapDir(it.name, it.modifiedAt) },
                nfoFiles = nfoFiles,
                verifiedAt = verifiedAt,
                stableRounds = stableRounds,
            )
        }
        return failed
    }

    /** 读一个 `.nfo` 小文件；失败只记日志，绝不拖垮扫描。@return 是否成功读到并回调 */
    private suspend fun readNfo(
        storage: RemoteStorage,
        item: RemoteEntry,
        relPath: String,
        onNfo: ((String, String) -> Unit)?,
        limiter: ScanLimiter? = null,
    ): Boolean {
        if (onNfo == null) return false
        if (!item.name.endsWith(".nfo", ignoreCase = true)) return false
        if (item.sizeBytes > RemoteStorage.DEFAULT_READ_MAX_BYTES) {
            Log.w(TAG, "NFO 过大，已跳过：$relPath（${item.sizeBytes} 字节）")
            return false
        }
        val bytes = try {
            val read = if (limiter == null) {
                runInterruptible { storage.read(relPath) }
            } else {
                limiter.withPermit { runInterruptible { storage.read(relPath) } }
            }
            limiter?.onSuccess()
            read
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            coroutineContext.ensureActive()
            limiter?.onFailure()
            Log.w(TAG, "读取 NFO 失败 $relPath：${e.message}")
            return false
        }
        onNfo(relPath, bytes.toString(Charsets.UTF_8))
        return true
    }

    /**
     * 判断 [prev] 里以 [path] 为根的整棵子树是否「全程可回放」。
     *
     * 只有当所有直接子目录本身都是叶子（没有更深一层子目录）时，才能凭本目录指纹
     * （含子目录 name/mtime）断定整棵子树未变：目录 mtime 只在增删直接子项时更新，
     * 不会向祖父传播。只要存在孙目录，往更深层加文件不会改变上层目录的 mtime，
     * 必须继续向下 list 一层才能发现（B-06）。
     *
     * 另外每个子目录 mtime 必须 > 0：服务器不给目录 mtime 时无法判断内部是否变化，
     * 只能对该子树照旧全量 list。纯内存遍历 [prev]，不发网络请求。
     */
    private fun subtreeReplayable(prev: ScanSnapshot, dirKeyPrefix: String, path: String): Boolean =
        subtreeReplayableInSnapshot(prev, dirKeyPrefix, path)

    /**
     * 从 [snap.prev] 快照递归回放整棵子树：把快照里记下的文件逐个回放进 [onFile]，
     * 再对每个子目录递归回放，**全程不发起任何 `list` 请求**。
     * 同时把整棵子树的目录原样搬进 [snap].next，保证下一轮仍能比对、优化可持续。
     *
     * 只在 [walk] 的指纹命中分支调用——此时已证明本目录及所有直接子目录的 name/mtime 都没变，
     * 且直接子目录都是叶子，内部文件必然也没变，回放等价于重新扫一遍。
     *
     * NFO 复用（P-01）：指纹已覆盖本目录所有直接文件（含 `.nfo`）的 size/mtime，命中即
     * 说明 NFO 没变；若该 NFO 已在上一轮成功读过（记在 [ScanSnapshot.DirSnapshot.nfoFiles]），
     * 且上一轮媒体库非空（[reuseNfo]），就不再发起网络读取，由上层 `inheritScrape` 继承
     * 上一轮的 NFO 元数据。未记录过的（首次开启 NFO 导入）照旧读取并补记进新快照。
     *
     * @param snap  共享的 [SnapshotState]，prev 是上一份快照，next 是本轮要落盘的新快照
     * @param dirKeyPrefix `${serverId}|${share}`，与 [walk] 拼 dirKey 的前缀一致
     * @param path 当前目录相对路径（空串 = 共享根）
     * @param onFile 与 [walk] 同源的回调（已绑定本根的 kindOverride），保证回放与实扫归类一致
     */
    private suspend fun replaySubtree(
        snap: SnapshotState,
        dirKeyPrefix: String,
        path: String,
        onFile: (RemoteEntry, String) -> Unit,
        storage: RemoteStorage? = null,
        onNfo: ((String, String) -> Unit)? = null,
        reuseNfo: Boolean = true,
        /** 并发限流器：回放时补读 NFO 也要限流，否则多目录并发回放会突发 N 路读（审查 P1-16） */
        limiter: ScanLimiter? = null,
        /** M4：非空 = 本轮已完整校验（叶子安全回放），把回放出的快照 verifiedAt 刷成该时间 */
        verifiedAtNow: Long? = null,
        /** M4：累计连续未变轮次（被回放也算这轮未变） */
        bumpStable: Boolean = false,
    ): Boolean {
        val prev = snap.prev ?: return false
        // 2.3.10（F-30）：先按需把整棵子树的 files 解析齐（懒加载基线才需读存储）；
        // 全部成功才进入回放，任一层失败时尚未调用过 onFile，调用方安全退回实扫。
        val resolved = HashMap<String, ScanSnapshot.DirSnapshot>()
        if (!collectReplayDirs(snap, prev, dirKeyPrefix, path, resolved)) return false
        replayResolved(
            snap, resolved, dirKeyPrefix, path, onFile, storage, onNfo, reuseNfo, limiter,
            verifiedAtNow, bumpStable,
        )
        return true
    }

    /**
     * 2.3.10（F-30）：按需收集回放子树里每个目录的完整快照（把懒加载的 files 解出来）。
     * 只沿快照里的 [subDirs] 遍历（与回放同一棵树），全部成功才返回 true。
     *
     * 2.4.10 审查 P3-1：先收集全部懒加载目录键，再一次性批量读取 + 一次加锁解码；
     * 没有批量接口时退回逐目录读取。
     */
    private fun collectReplayDirs(
        snap: SnapshotState,
        prev: ScanSnapshot,
        dirKeyPrefix: String,
        path: String,
        out: MutableMap<String, ScanSnapshot.DirSnapshot>,
    ): Boolean {
        val pending = ArrayList<String>()
        if (!collectReplayKeys(prev, dirKeyPrefix, path, out, pending)) return false
        if (pending.isEmpty()) return true
        val batch = snap.loadFilesBatch?.invoke(pending)
        if (batch != null) {
            for (key in pending) {
                val base = out[key] ?: return false
                // 批量结果缺行/解码失败 → 放弃回放退回实扫
                val files = batch[key] ?: return false
                out[key] = base.copy(files = files).also { it.filesDeferred = false }
            }
            return true
        }
        for (key in pending) {
            val base = out[key] ?: return false
            val files = snap.loadFiles?.invoke(key) ?: return false
            out[key] = base.copy(files = files).also { it.filesDeferred = false }
        }
        return true
    }

    /** 沿快照子目录树收集目录项；files 懒加载的目录键放进 [pending] 待批量读取。 */
    private fun collectReplayKeys(
        prev: ScanSnapshot,
        dirKeyPrefix: String,
        path: String,
        out: MutableMap<String, ScanSnapshot.DirSnapshot>,
        pending: MutableList<String>,
    ): Boolean {
        val dirKey = dirKeyPrefix + "|" + (if (path.isBlank()) "" else path)
        val base = prev.dirs[dirKey] ?: return false
        out[dirKey] = base
        if (base.filesDeferred) pending += dirKey
        for (sd in base.subDirs) {
            val childPath = if (path.isBlank()) sd.name else "$path/${sd.name}"
            if (!collectReplayKeys(prev, dirKeyPrefix, childPath, out, pending)) return false
        }
        return true
    }

    /** 已解析出完整 files 的回放实现：逐个 onFile 并把整棵子树的完整快照搬进 next。 */
    private suspend fun replayResolved(
        snap: SnapshotState,
        resolved: Map<String, ScanSnapshot.DirSnapshot>,
        dirKeyPrefix: String,
        path: String,
        onFile: (RemoteEntry, String) -> Unit,
        storage: RemoteStorage? = null,
        onNfo: ((String, String) -> Unit)? = null,
        reuseNfo: Boolean = true,
        limiter: ScanLimiter? = null,
        verifiedAtNow: Long? = null,
        bumpStable: Boolean = false,
    ) {
        val dirKey = dirKeyPrefix + "|" + (if (path.isBlank()) "" else path)
        val snapDir = resolved[dirKey] ?: return
        var updatedNfo: ArrayList<ScanSnapshot.SnapFile>? = null
        for (f in snapDir.files) {
            val child = if (path.isBlank()) f.name else "$path/${f.name}"
            val entry = RemoteEntry(
                name = f.name,
                isDirectory = false,
                sizeBytes = f.sizeBytes,
                modifiedAt = f.modifiedAt,
            )
            onFile(entry, child)
            if (storage != null && onNfo != null && f.name.endsWith(".nfo", ignoreCase = true)) {
                val alreadyRead = reuseNfo && snapDir.nfoFiles.any {
                    it.name == f.name && it.sizeBytes == f.sizeBytes && it.modifiedAt == f.modifiedAt
                }
                if (!alreadyRead && readNfo(storage, entry, child, onNfo, limiter)) {
                    val list = updatedNfo
                        ?: ArrayList<ScanSnapshot.SnapFile>(snapDir.nfoFiles.size + 1).also { updatedNfo = it }
                    list += ScanSnapshot.SnapFile(f.name, f.sizeBytes, f.modifiedAt)
                }
            }
        }
        // 搬到 next，下一轮也能命中；本轮补读成功的 NFO 一并记上
        val mergedNfo = updatedNfo
        val base = if (verifiedAtNow != null || bumpStable) {
            snapDir.copy(
                verifiedAt = verifiedAtNow ?: snapDir.verifiedAt,
                stableRounds = if (bumpStable) {
                    minOf(ScanSnapshot.MAX_STABLE_ROUNDS, snapDir.stableRounds + 1)
                } else {
                    snapDir.stableRounds
                },
            )
        } else {
            snapDir
        }
        snap.next[dirKey] = if (mergedNfo != null) base.copy(nfoFiles = mergedNfo) else base
        for (sd in snapDir.subDirs) {
            replayResolved(
                snap,
                resolved,
                dirKeyPrefix,
                if (path.isBlank()) sd.name else "$path/${sd.name}",
                onFile,
                storage,
                onNfo,
                reuseNfo,
                limiter,
                verifiedAtNow,
                bumpStable,
            )
        }
    }

    /**
     * 找出「用 01/02/03 当集号」的目录。
     *
     * `/剧集/Show/01.mkv 02.mkv 03.mkv` 这种命名里，单看一个文件无法判断
     * `01` 是第 1 集还是片名；`TRAILING_NUM_EP` 还要求数字前有分隔符，
     * 纯数字文件名连它都进不去，于是 12 集变成 12 个独立「电影」条目。
     *
     * 放进目录上下文就有强信号：同一目录下有若干个短数字文件，
     * 几乎一定是一部剧的分集——电影不会按 01..12 编号并排摆放。
     * 只认 1~3 位数字，所以 `2012.mkv`、`1917.mkv`（片名就是年份）不会进来；
     * 也要求至少两个，`/电影/某片/1.mkv` 这种孤例不受影响。
     * 计数用 List 而不是 Set：`01.mkv` 与 `1.mkv` 归一化后都是第 1 集，
     * 去重会让「目录里明明有多个编号文件」的信号凭空消失（多版本压制的常见摆放）。
     *
     * 已知取舍：`/电影/诺兰合集/01.mkv 02.mkv` 这类「按序号摆放的电影合集」
     * 会被当成一部剧。相比「每个文件一条、海报墙全是数字标题」，
     * 这个方向的误判更容易被发现和手工整理。
     */
    /**
     * 判定「哪些目录是靠文件名里的连续数字当集号」，并给出**每个文件的集号**。
     *
     * 数字可以在文件名任意位置（`Show_01_xxx.mkv`、`xxx02xxx.mkv`），
     * 不再要求开头。判定用「同目录候选数字构成连续序列」这个强信号：
     * 至少 2 个不同的数字、且排序后是连续递增（允许同集多版本）。
     * 这样 `/电影/合集/01.mkv 02.mkv` 仍会误判成剧集 —— 这是既有取舍，
     * 但比「每个文件一条、海报墙全是数字标题」更容易发现。
     *
     * @return dirKey → (文件 id → 集号)
     */
    private fun numericEpisodeDirs(raw: List<RawFile>): Map<String, Map<String, Int>> =
        numericEpisodeDirMap(
            raw.map { NumericEpisodeCandidate(it.id, it.dirKey, it.fileName, it.kindOverride) }
        )

    /**
     * 把解析过的文件归并成条目。
     *
     * ## 为什么按 mergeKey 而不是 groupKey
     *
     * 同一部剧的不同季，目录与文件名写法经常不一致：
     * `/剧集/Show (2008)/Season 1/`、`/剧集/Show/第二季/`、`Show.2021.S03E01.mkv`。
     * 用原始标题 + 年份做键时，这些差异会把它拆成「Show」「Show 第二季」两条，
     * 详情页也只剩半部剧。mergeKey 是**归一化剧名**（去季号、年份、噪声、标点），
     * 只要归一化后同名就合成一条，详情页按季分组展示。
     *
     * ## 为什么还要再按「集号是否撞车」拆一次
     *
     * mergeKey 把年份也剥掉了，于是《The Office (2001)》与《The Office (2005)》归一化后
     * 同名，被合成一条——详情页出现两个 S01E01，刮削只能命中其中一部。
     * 判据是**集号集合是否相交**：同一部剧的不同季不会有两个 `S01E01`，两部同名剧则一定都有。
     * 这样「多季年份不同」（S1 是 2019、S3 是 2021）仍然合并，同名不同剧才拆开。
     */
    private fun groupEntries(found: List<Found>): List<LibraryEntry> {
        val buckets = LinkedHashMap<String, MutableList<Found>>()
        for (f in found) {
            buckets.getOrPut(f.parsed.mergeKey) { mutableListOf() } += f
        }

        val out = ArrayList<LibraryEntry>(buckets.size)
        for ((mergeKey, items) in buckets) {
            val parts = splitByIdentity(items)
            parts.forEach { part ->
                // id 只由「归一化剧名」决定，与文件数量、命名写法无关。
                // 以前取「文件最多的那个原始分组」的键，季数一变（删几集、加一季）
                // 就会翻转 → id 变化 → 播放记录与已刮削数据全部失联。
                // 只有在同名不同剧被拆开时，才追加年份区分。
                val idKey = if (parts.size == 1) {
                    mergeKey
                } else {
                    "$mergeKey|${part.year ?: UNKNOWN_YEAR}"
                }
                out += buildEntry(stableId(idKey), part.items)
            }
        }
        return out
    }

    /** 拆出来的一个簇 */
    private class Part(val items: List<Found>, val year: Int?)

    /**
     * 同名消歧：按年份分簇，再把「集号不冲突」的簇合回去。
     *
     * 步骤：
     * 1. 有年份的文件按年分簇；
     * 2. 没有年份的文件并入最大的那个簇（目录没写年份是常态，不该因此另立一条）；
     * 3. 合并集号集合不相交、或年份相差 ≤1 的簇——这一步把「同一部剧、不同季、年份不同」
     *    重新并回一条（一次遍历完成，见下方关于复杂度与等价性的说明）。
     */
    private fun splitByIdentity(items: List<Found>): List<Part> {
        val known = items.filter { it.parsed.year != null }
        if (known.isEmpty()) return listOf(Part(items, null))

        class Cluster(val year: Int, val files: MutableList<Found>, val eps: MutableSet<String>)

        // 整桶（整部剧）有没有任一文件写了季号。决定未知季号文件该不该兜底成 1 季：
        // 有已知季号时，未知季号文件不贡献键（否则会兜底成 1 季、跟真 S1 撞车被拆）；
        // 全桶都没季号时才退回全量参与，防止两部同名裸文件剧被误并。
        val bucketHasKnownSeason = items.any { it.parsed.seasonKnown }

        // 按年分簇。原来是对 year 直接做非空断言再 groupBy：`known` 上的 filter 已经
        // 保证了非空，但那个断言只在运行期兜底，编译期看不见这层保证——哪天上面的 filter
        // 被改松（比如「年份缺失也留下」），这里就会在扫描时抛 NPE 而不是编译失败。
        // 改成 mapNotNull 把判空写进数据流，编译器能跟着收窄，也不再需要那个断言。
        val clusters = known
            .mapNotNull { f -> f.parsed.year?.let { y -> y to f } }
            .groupBy({ it.first }, { it.second })
            .toSortedMap()
            .map { (year, list) -> Cluster(year, list.toMutableList(), epKeys(list, bucketHasKnownSeason)) }
            .toMutableList()

        items.filter { it.parsed.year == null }
            .takeIf { it.isNotEmpty() }
            ?.let { unknown ->
                clusters.maxByOrNull { it.files.size }?.let { cluster ->
                    cluster.files.addAll(unknown)
                    // 并入文件必须同时并入集号：下面判「是不是同一部剧」完全依赖 eps，
                    // 偏小的集合会让本该拆开的两部同名剧被判成「集号不撞」而错误合并。
                    cluster.eps.addAll(epKeys(unknown, bucketHasKnownSeason))
                }
            }

        // 合并「集号不相交」或「年份相差 ≤1」的簇。
        //
        // 原地推进，而不是「每合一次就从头再来一遍」：合并只改变 clusters[i] 的 eps
        // （只增不减），因此
        //   · 任何**不含 i** 的簇对，关系完全不变；
        //   · 含 i 且下标 m < i 的簇对，只可能从「可合」变成「不可合」（eps 变大后
        //     更不可能不相交），而它们在本轮已经判过为不可合。
        // 所以已判定为不可合的对无需复查，内层继续跑完即一次遍历到达与原实现相同的
        // 不动点——把原来「O(k) 次从头重扫 × O(k²) 次比较」的 O(k³) 降到 O(k²)。
        //
        // 注意没有改成并查集：这里的「可合并」关系不满足传递性（合并后 eps 变大会
        // 让后续对不再可合），并查集求出的连通分量会与原实现分簇不同，属于行为变更。
        var outer = 0
        while (outer < clusters.size) {
            var inner = outer + 1
            while (inner < clusters.size) {
                val a = clusters[outer]
                val b = clusters[inner]
                // 集号不撞 → 同一部剧的不同季（S1 与 S3 不会都有 E01）；
                // 年份差 ≤1 → 同一部剧的压制年/播出年误差，不该拆。
                // 两条都不满足才认定是「同名不同剧」（The Office 2001 / 2005）。
                // none 而不是 intersect：后者每比较一对簇就新建一个临时 Set，
                // 合并循环里会产生大量短命对象；判空语义完全一致。
                val disjoint = a.eps.none { it in b.eps }
                val closeYear = kotlin.math.abs(a.year - b.year) <= 1
                if (disjoint || closeYear) {
                    a.files += b.files
                    a.eps += b.eps
                    clusters.removeAt(inner)
                    // 不 inner++：这个位置换成了下一个簇，要继续和 a 比
                } else {
                    inner++
                }
            }
            outer++
        }

        return clusters.map { c ->
            Part(c.files, c.files.mapNotNull { it.parsed.year }.minOrNull())
        }
    }

    /** 集号集合：`季-集`。用于判断两个簇是不是同一部剧 */
    private fun epKeys(items: List<Found>, bucketHasKnownSeason: Boolean): MutableSet<String> =
        epKeySet(items.map { it.parsed }, bucketHasKnownSeason).toMutableSet()

    private fun buildEntry(id: String, items: List<Found>): LibraryEntry {
        val sorted = items.map { it.file }
            .sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }, { it.fileName }))

        // 形态 / 标题 / 年份取「多数票」，而不是「排序后的第一个文件」：
        // 一个 bucket 里混入特别篇、样片时，第一条未必代表整部剧（以前就是这么错的）。
        // 三张票原本各跑一次 groupingBy（三次全量遍历 + 三次临时 Map），合并为一次遍历。
        // 用 LinkedHashMap 保持插入顺序，平票时 maxByOrNull 的取值与 groupingBy 完全一致。
        val kindVotes = LinkedHashMap<MediaKind, Int>()
        val yearVotes = LinkedHashMap<Int, Int>()
        val titleVotes = LinkedHashMap<String, Int>()
        for (f in items) {
            val p = f.parsed
            kindVotes[p.kind] = (kindVotes[p.kind] ?: 0) + 1
            p.year?.let { y -> yearVotes[y] = (yearVotes[y] ?: 0) + 1 }
            if (p.title.isNotBlank()) titleVotes[p.title] = (titleVotes[p.title] ?: 0) + 1
        }
        val kind = sorted.firstNotNullOfOrNull { it.kindOverride }
            ?: kindVotes.maxByOrNull { it.value }?.key
            ?: MediaKind.SERIES
        val year = yearVotes.maxByOrNull { it.value }?.key
        val title = titleVotes.maxByOrNull { it.value }?.key ?: items.first().parsed.title

        return LibraryEntry(
            id = id,
            // 用户给根目录指定的类型优先于文件名推断（Movie 目录下的都按电影处理）
            kind = kind,
            rawTitle = title,
            year = year,
            files = sorted,
            addedAt = sorted.maxOf { it.modifiedAt },
        )
    }

    /** 稳定 id：同一部剧每次扫描得到同一个 id，播放记录才不会失联。 */
    private fun stableId(key: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(key.toByteArray())
        return buildString(16) {
            digest.take(8).forEach { b ->
                val v = b.toInt() and 0xFF
                append(HEX[v ushr 4])
                append(HEX[v and 0x0F])
            }
        }
    }

    companion object {
        private const val TAG = "ElevenTV"
        private const val MAX_DEPTH = 8
        private const val HEX = "0123456789abcdef"
        private const val UNKNOWN_YEAR = 0

        /**
         * 扫描遍历的并发上限（P-02）：WebDAV / SMB 保守，避免把 NAS 打满。
         *
         * WebDAV = 1（2.2.33 真机对照实测）：2 路（上限 2、起始 1）仍会让 NAS 整机不可达
         * 20–40 秒并丢 2–4 个目录；1 路串行 55 秒完成、0 失败、NAS 全程正常。
         */
        private const val SCAN_CONCURRENCY_WEBDAV = 1
        private const val SCAN_CONCURRENCY_SMB = 3
        private const val SCAN_CONCURRENCY_NFS = 2

        /** 本地存储：本机文件系统读取很快，4 路并发列目录即可（2.4.16） */
        private const val SCAN_CONCURRENCY_LOCAL = 4

        /** 失败目录补扫前的恢复等待（2.2.32） */
        private const val RETRY_PASS_DELAY_MS = 800L

        /** 多台服务器同时扫描的上限（2.2.37 / M2）：2 台已覆盖家用多 NAS，又不让低端盒子吃紧 */
        private const val SERVER_CONCURRENCY = 2

        /** 同一服务器多个媒体库根并发遍历数（M2）；仍共享 per-server limiter */
        private const val ROOT_CONCURRENCY = 2

        /** 进度上报最小间隔（毫秒）：多服务器并发时避免每秒刷几十次 StateFlow */
        private const val PROGRESS_MIN_INTERVAL_MS = 120L

        private val SKIP_DIRS = setOf(
            "#recycle", "\$recycle.bin", "recycle", "system volume information",
            "lost+found", ".git", "node_modules", "备份", "backup",
        )
    }
}

/**
 * 相对路径的层级数：`""` → 0，`"TV"` → 1，`"TV/Show"` → 2。
 *
 * 与 `walk` 的 depth 计算对齐：根路径按 0 层起步，每下一层 +1；补扫失败目录时用它
 * 由「根路径层级」与「失败路径层级」之差还原原深度。
 */
internal fun pathSegments(path: String): Int {
    val trimmed = path.trim('/')
    return if (trimmed.isEmpty()) 0 else trimmed.count { it == '/' } + 1
}

/** 深层目录 TTL 复查窗口（2.2.37 / M4）：24 小时内的重复扫描可跳过逐层 list */
internal const val DEEP_REPLAY_TTL_MS = 24 * 60 * 60 * 1000L

/** 深层 TTL 回放要求的「连续未变轮次」（M4）：至少连续两轮指纹一致才允许 TTL 跳过 */
internal const val DEEP_REPLAY_STABLE_ROUNDS = 2

/** 深层 TTL 回放的最小父目录深度（M4）：根（0）与直接子目录（1）每轮都实扫 */
internal const val DEEP_REPLAY_MIN_DEPTH = 1

/**
 * 深层 TTL 回放判定（2.2.37 / M4）。
 *
 * 在 [Scanner.walk] 已实际列出当前目录且指纹与上一轮一致后调用：判断能否不再向下 list
 * 直接整棵回放。与叶子安全回放（[subtreeReplayableInSnapshot]）不同，这里允许子目录
 * 还有更深层级，用「最近一次完整校验时间 + 连续未变轮次」换取少 list 一层，门槛从严：
 * - 当前目录 [depth] 必须 >= [minDepth]（默认 1）：根（0）与其直接子目录（1）永远实扫，
 *   保证每次扫描至少对根下两层实扫，新片最迟在 TTL 到期后的实扫或「全量重扫」时出现；
 * - 每个直接子目录必须在快照里且 mtime > 0（服务器不给目录 mtime 时不信任 TTL）；
 * - 叶子子目录由父层指纹里的 mtime 直接证明未变，无需 TTL；
 * - 非叶子子目录必须 verifiedAt > 0、距 [now] 未超 [ttlMs]（时钟回拨按过期算）、
 *   stableRounds >= [requiredStableRounds]（连续多轮未变）。
 */
internal fun deepSubtreeReplayable(
    prev: ScanSnapshot,
    dirKeyPrefix: String,
    path: String,
    depth: Int,
    now: Long,
    ttlMs: Long,
    minDepth: Int = DEEP_REPLAY_MIN_DEPTH,
    requiredStableRounds: Int = DEEP_REPLAY_STABLE_ROUNDS,
): Boolean {
    if (depth < minDepth) return false
    val dirKey = dirKeyPrefix + "|" + (if (path.isBlank()) "" else path)
    val cur = prev.dirs[dirKey] ?: return false
    for (sd in cur.subDirs) {
        if (sd.mtime <= 0) return false
        val childPath = if (path.isBlank()) sd.name else "$path/${sd.name}"
        val child = prev.dirs[dirKeyPrefix + "|" + childPath] ?: return false
        if (child.subDirs.isEmpty()) continue   // 叶子：父层指纹已含其 mtime，按叶子安全规则回放
        if (child.verifiedAt <= 0L || child.verifiedAt > now) return false
        if (now - child.verifiedAt > ttlMs) return false
        if (child.stableRounds < requiredStableRounds) return false
    }
    return true
}

/** 条目级归并时剥末尾季号数字尾巴用的正则（P-05-1：避免每次调用重复编译） */
private val TRAILING_SEASON_DIGITS = Regex("""[._\s-]*(\d{1,2})$""")

/**
 * 并发扫描时按需取用连接池的 SMB 适配器（P-02）。
 *
 * 原来整台服务器的遍历包在一个 `pool.with(server) { ... }` 里，无法在块内并发；
 * 这里每次 list/read 各自经池取用同一条连接（池按 key 复用，不会重复握手），
 * 让多个目录可以并行发起请求。
 */
private class PooledSmbStorage(
    private val pool: SmbPool,
    private val server: SmbServer,
) : RemoteStorage {

    override val label: String
        get() = "smb://${server.display}/${server.share}"

    override fun list(path: String): List<RemoteEntry> =
        pool.with(server) { conn -> SmbStorage(conn).list(path) }

    override fun read(path: String, maxBytes: Int): ByteArray =
        pool.with(server) { conn -> SmbStorage(conn).read(path, maxBytes) }

    override fun write(path: String, bytes: ByteArray) =
        pool.with(server) { conn -> SmbStorage(conn).write(path, bytes) }

    override fun close() = Unit
}

/**
 * [subtreeReplayable] 的纯逻辑实现：快照 [prev] 里以 [path] 为根的子树是否可整棵回放。
 *
 * 只有所有直接子目录都是叶子（没有更深一层子目录）才返回 true：目录 mtime 不会向
 * 祖父目录传播，存在孙目录时上层指纹证明不了内部未变，必须继续向下 list（B-06）。
 * 子目录缺 mtime（<= 0）或快照里没有该目录时也返回 false，退回正常遍历。
 */
internal fun subtreeReplayableInSnapshot(prev: ScanSnapshot, dirKeyPrefix: String, path: String): Boolean {
    val dirKey = dirKeyPrefix + "|" + (if (path.isBlank()) "" else path)
    val cur = prev.dirs[dirKey] ?: return false
    for (sd in cur.subDirs) {
        if (sd.mtime <= 0) return false
        val childPath = if (path.isBlank()) sd.name else "$path/${sd.name}"
        val child = prev.dirs[dirKeyPrefix + "|" + childPath] ?: return false
        // 直接子目录还有下一层子目录 → 本层指纹不足以证明整棵子树未变，必须向下 list
        if (child.subDirs.isNotEmpty()) return false
    }
    return true
}

/** [numericEpisodeDirMap] 的输入：一个候选视频文件的最小信息 */
internal class NumericEpisodeCandidate(
    val id: String,
    val dirKey: String,
    val fileName: String,
    val kindOverride: MediaKind? = null,
)

/**
 * 判定「哪些目录是靠文件名里的连续数字当集号」，并给出**每个文件的集号**。
 *
 * 数字可以在文件名任意位置（`Show_01_xxx.mkv`、`xxx02xxx.mkv`），
 * 不再要求开头。判定用「同目录候选数字构成连续序列」这个强信号：
 * 至少 2 个不同的数字、且排序后是连续递增（允许同集多版本）。
 * 这样 `/电影/合集/01.mkv 02.mkv` 仍会误判成剧集 —— 这是既有取舍，
 * 但比「每个文件一条、海报墙全是数字标题」更容易发现。
 *
 * 用户明确标成电影的根目录（[NumericEpisodeCandidate.kindOverride] == MOVIE）不参与：
 * 平铺电影目录里《Kill Bill 1.mkv》《Kill Bill 2.mkv》会被误判成剧集分集，
 * 再被 buildEntry 采纳 kindOverride=MOVIE 生成一条含多文件但类型为电影的条目，
 * 续集无处可播（B-11）。
 *
 * @return dirKey → (文件 id → 集号)
 */
internal fun numericEpisodeDirMap(
    candidates: List<NumericEpisodeCandidate>,
): Map<String, Map<String, Int>> {
    val byDir = HashMap<String, MutableList<Pair<NumericEpisodeCandidate, List<Int>>>>()
    for (r in candidates) {
        if (r.kindOverride == MediaKind.MOVIE) continue
        val nums = FilenameParser.episodeNumbersInName(r.fileName)
        if (nums.isEmpty()) continue
        byDir.getOrPut(r.dirKey) { ArrayList() } += r to nums
    }

    val out = HashMap<String, Map<String, Int>>()
    for ((dirKey, files) in byDir) {
        if (files.size < 2) continue

        // 每个文件只保留一个「能和邻居排成序列」的数字。
        // 多数文件只有一个候选；多个候选时取最小且 >=1 的那个（片名里
        // 的大数字通常是年份/分辨率残留，已被 episodeNumbersInName 剥掉）。
        val picked = files.map { (file, nums) -> file.id to nums.min() }
        val distinct = picked.map { it.second }.distinct().sorted()
        // 连续序列判据：≥2 个不同编号，且跨度不超过「编号个数 + 2」
        // （允许缺一两集，例如 01/02/04；跨度过大说明是片名数字，不是集号）
        if (distinct.size < 2) continue
        if (distinct.last() - distinct.first() > distinct.size + 2) continue
        out[dirKey] = picked.toMap()
    }
    return out
}

/**
 * 同名消歧用的集号键集合（`季-集`），从解析结果列表提取。
 *
 * ## 未知季不参与判定
 *
 * 没写季号的文件 [ParsedName.seasonKnown] 为 false，它的 season 是兜底值 1。
 * 若拿去参与撞车判定，同一部剧的 S5（没写季号）会与真 S1 撞出 `1-E` 交集，
 * 被误拆成两条（万物生灵 S1–S4 合并、S5 单独就是这个）。
 *
 * ## 兜底粒度是「整桶」而不是「本簇」
 *
 * 判断必须看 [bucketHasKnownSeason]（整个桶里有没有任何文件写了季号），
 * 不能按"传入的这一簇"判断：S5 按年份单独成簇时，本簇内全未知会误触发
 * 兜底、又生成 `1-E` 撞回真 S1——修复要按"整部剧"算才有用。
 * 整桶全都没写季号（两部同名老剧都只放裸文件）才退回全量参与，
 * 否则 eps 全空会让任何两个同名簇都判成「不撞」而错误合并。
 */
internal fun epKeySet(parsed: List<ParsedName>, bucketHasKnownSeason: Boolean): Set<String> {
    if (!bucketHasKnownSeason) {
        return parsed.flatMapTo(HashSet()) { p ->
            p.episode?.let { ep -> episodeRangeKeys(p.season.toString(), ep, p.episodeTo) }.orEmpty()
        }
    }
    return parsed.flatMapTo(HashSet()) { p ->
        if (p.seasonKnown) {
            p.episode?.let { ep -> episodeRangeKeys(p.season.toString(), ep, p.episodeTo) }.orEmpty()
        } else {
            emptyList()
        }
    }
}

/**
 * 一个文件（或解析结果）覆盖的集键集合（2.4.19）：一文件多集按范围展开，
 * 让同名消歧与防误合并的「集号撞车」判定知道 `E01-E02` 同时占了第 1、2 集。
 */
internal fun episodeRangeKeys(season: String, episode: Int, episodeTo: Int?): List<String> {
    val last = episodeTo?.takeIf { it > episode }?.coerceAtMost(episode + 100) ?: episode
    return (episode..last).map { "$season-$it" }
}

/**
 * 显示用的归一化剧名：[FilenameParser.normalizeForGroup] 的规则 + 末尾季号数字尾巴剥除。
 *
 * 条目级合并（[mergeEntries]）用它做「没有 TMDB id 时」的兜底判同：
 * 蓝色星球 / 蓝色星球2 / 蓝色星球 S2 归一化后同键，收拢到一条。
 *
 * [season] 非空时按「尾数字 == 季号」精确剥（文件名级，已在 normalizeForGroup 里做）；
 * 条目级兜底 [season] 传 null，这里对原始 [raw] 保守剥一次末尾 1–2 位数字尾巴，
 * 让 `蓝色星球2` 这种没刮到 TMDB 的前缀差异也能收拢。
 */
internal fun normalizeDisplayName(raw: String, season: Int? = null): String {
    if (season != null) return FilenameParser.normalizeForGroup(raw, season, seasonKnown = true)
    // 兜底：末尾带季号数字尾巴（蓝色星球2）→ 剥掉再归一化；剩余须有字母/汉字，避免把纯数字片名剥空
    TRAILING_SEASON_DIGITS.find(raw)?.let { m ->
        val rest = raw.substring(0, m.range.first).trim()
        if (rest.isNotEmpty() && rest.any { it.isLetterOrDigit() }) {
            return FilenameParser.normalizeForGroup(rest).ifBlank { raw.lowercase() }
        }
    }
    return FilenameParser.normalizeForGroup(raw).ifBlank { raw.lowercase() }
}

/**
 * 剧名兜底判同键（无 TMDB id 时用）。
 *
 * 用 [LibraryEntry.rawTitle]（扫描时算好、**不随刮削覆盖**）而不是 displayTitle：
 * 刮削后 displayTitle 已被 TMDB 名顶掉（蓝色星球2→「Oceans of Wonder」、正片→
 * 「Blue Planet II」，两个不同），拿它判同就并不上；rawTitle 始终保留原始前缀，
 * 归一化后 蓝色星球 / 蓝色星球2 同键，能把 TMDB 匹配分歧的条目也收拢。
 */
private fun groupKeyOf(e: LibraryEntry): String =
    normalizeDisplayName(e.rawTitle).ifBlank { e.displayTitle.lowercase() }

/** 条目级合并的稳定 id：顶层可访问（[Scanner] 类的 stableId 是 private，这里独立一份）。 */
internal fun stableIdForMerge(key: String): String {
    val digest = java.security.MessageDigest.getInstance("SHA-1").digest(key.toByteArray())
    return buildString(16) {
        digest.take(8).forEach { b ->
            val v = b.toInt() and 0xFF
            append(Integer.toHexString(v ushr 4))
            append(Integer.toHexString(v and 0x0F))
        }
    }
}

/**
 * 条目级强制合并（2.1.62 起）：同名不同写法的剧、刮到同一部 TMDB 作品的不同条目，
 * 收拢成一条。
 *
 * ## 判同顺序
 *
 * 1. **TMDB id 相同**：已识别为同一部作品的最硬证据（蓝色星球2 被刮成电影
 *    Oceans of Wonder、正片刮成 Blue Planet II 这种匹配分歧，id 不同 → 不进第 1 档，
 *    落到第 2 档靠剧名收拢）。
 * 2. **归一化剧名相同**（[normalizeDisplayName]：去季号、年份、尾数字）：
 *    没刮到 / 两季前缀不一致（蓝色星球 vs 蓝色星球2）都靠它并。
 *
 * ## 合并语义
 *
 * - 文件去重取并（同 id 文件只留一份）；
 * - 海报 / 简介 / 季数据取并（键冲突保留 updated 更新的）；
 * - 标题、年份、评分取 updated 侧（它 scrapedAt 更晚，匹配更可信）；
 * - 任一条被手动锁定（matchLocked）则合并结果也锁定：自动重刮会跳过，
 *   防止合并后又被「重新匹配」冲回去。
 *
 * 合并后条目 id 重算为「归一化键」的稳定哈希——播放记录靠 [LocalRepository]
 * 扫完后的 [remapPlayback] 按文件路径重新挂回，id 漂移不影响进度。
 */
fun mergeEntries(entries: List<LibraryEntry>): List<LibraryEntry> {
    if (entries.size <= 1) return entries
    val groups = LinkedHashMap<String, MutableList<LibraryEntry>>()
    // 2.4.17：剧集无 TMDB id 时的兜底分桶。
    // 同名条目可能其实是两部同名不同剧（The Office 2001 / 2005）：扫描阶段 splitByIdentity
    // 已按「集号撞车 + 年份差 > 1」把它们拆成两条，这里若只按归一化剧名并回去，等于白拆，
    // 刮削只剩一部、另一部的剧集和播放记录全被吞掉。所以每个归一化剧名下维护若干簇，
    // 逐条判断能不能合（判据与 splitByIdentity 一致：集号不撞车或年份差 ≤1 才算同一部剧）。
    val tvClusters = HashMap<String, MutableList<TvFallbackCluster>>()
    // 先按 (年份, id) 排序再分簇：输入顺序不影响分簇结果，拆出来的分组键与 id 才稳定
    val ordered = entries.sortedWith(compareBy({ it.year ?: Int.MAX_VALUE }, { it.id }))
    for (e in ordered) {
        // 电影与剧集的判同键不同：
        // 剧集允许「同名不同季」收拢（蓝色星球 / 蓝色星球2 同剧），所以只看 tmdbId 或归一化剧名。
        // 电影一旦只按这两者合并，续集就会被吞成一条：《电锯惊魂》(2004)、《电锯惊魂2》(2005)、
        // 《电锯惊魂3》(2006) 曾被刮成同一个 tmdbId，三个文件挤进一个条目、只留一个播放入口。
        // 所以电影键里再加「文件年份签名」——不同年份就是不同电影，宁可多一条也不合并。
        val key = if (e.kind == MediaKind.MOVIE) {
            val sig = movieYearSig(e)
            e.tmdbId?.let { "tmdb|$it|$sig" } ?: "title|${groupKeyOf(e)}|$sig"
        } else {
            val tmdbId = e.tmdbId
            if (tmdbId != null) {
                "tmdb|$tmdbId"
            } else {
                val base = "title|" + groupKeyOf(e)
                val clusters = tvClusters.getOrPut(base) { ArrayList() }
                val eps = entryEpisodeKeys(e)
                val year = e.year
                val target = clusters.firstOrNull { it.canMerge(eps, year) }
                if (target != null) {
                    target.eps.addAll(eps)
                    if (target.year == null) target.year = year
                    target.key
                } else {
                    val index = clusters.size
                    // 第一个簇沿用旧键（保持既有合并 id 不变）；拆出来的后续簇追加年份与序号，
                    // 保证同组不同簇 id 不同（否则 indexEntriesById 静默丢条、LazyColumn 撞 key 崩溃）
                    val clusterKey = if (index == 0) base else "$base|${year ?: 0}|$index"
                    clusters += TvFallbackCluster(clusterKey, eps.toMutableSet(), year)
                    clusterKey
                }
            }
        }
        groups.getOrPut(key) { ArrayList() } += e
    }
    val out = ArrayList<LibraryEntry>(groups.size)
    for ((key, grp) in groups) {
        if (grp.size == 1) {
            out += grp.single()
            continue
        }
        // 分组键必须一起传下去：合并后的 id 由它派生（见 mergeOneGroup）。
        // 以前这里写的是 `for ((_, grp) in groups)`，把唯一带区分因子的 key 丢掉了，
        // 于是 id 只能退回 groupKeyOf(updated)——那一步会把 tmdbId / 年份签名全抹掉，
        // 两个不同分组算出同一个 id（P0-1）。
        out += mergeOneGroup(key, grp)
    }
    return out.sortedByDescending { it.addedAt }
}

/** 剧集无 TMDB id 时的兜底簇：记录簇的集号集合与年份，判断下一条同名条目能不能并进来 */
private class TvFallbackCluster(
    val key: String,
    val eps: MutableSet<String>,
    var year: Int?,
) {
    /**
     * 与扫描阶段 splitByIdentity 同一判据：
     * - 集号集合不撞车 → 同一部剧的不同季，可合；
     * - 年份差 ≤ 1 或任一条没有年份 → 压制年/播出年误差，可合；
     * - 集号撞车且年份差 > 1 → 同名不同剧，拆开。
     */
    fun canMerge(otherEps: Set<String>, otherYear: Int?): Boolean {
        if (eps.isEmpty() || otherEps.isEmpty()) return true
        if (eps.none { it in otherEps }) return true
        val a = year
        val b = otherYear
        if (a == null || b == null) return true
        return kotlin.math.abs(a - b) <= 1
    }
}

/** 条目里可识别的「季-集」集合；集号没识别出来的文件不参与判断（空集合 = 不比集号） */
private fun entryEpisodeKeys(e: LibraryEntry): Set<String> =
    e.files.flatMapTo(HashSet()) { f ->
        if (!f.episodeKnown) return@flatMapTo emptyList()
        // 季号未识别时按第 1 季算，与扫描阶段 epKeySet 的兜底口径一致；
        // 一文件多集（2.4.19）按范围展开，防止 E01-E02 与别的剧的 E02 误合并
        val season = if (f.seasonKnown) f.seasonNumber else 1
        episodeRangeKeys(season.toString(), f.episodeNumber, f.episodeTo)
    }

/**
 * 电影条目的「文件年份签名」：按文件名解析出的年份去重排序。
 *
 * 作为电影合并键的一部分。同一部电影的重复拷贝年份一致（可以合并）；续集年份必然不同，
 * 即使被误刮成同一个 tmdbId 也不会被合并——宁可多一条可手动纠正的条目，
 * 也不能把三部电影塞进一条、只剩一个播放入口。
 *
 * 用文件名解析而不是 [LibraryEntry.year]：后者会被刮削结果覆盖成 TMDB 年份，
 * 误刮时三条会拿到同一个值，失去区分力。
 */
private fun movieYearSig(e: LibraryEntry): String {
    val years = e.files.mapNotNull { f ->
        runCatching { FilenameParser.parse(f.fileName, f.path).year }.getOrNull()
    }.distinct().sorted()
    return if (years.isNotEmpty()) years.joinToString(",") else (e.year ?: 0).toString()
}

/**
 * 多条同名条目 → 一条。updated 侧（scrapedAt 更大 / 相同取后者）作为主条目。
 *
 * @param groupKey 这一组在 [mergeEntries] 里的分组键。**id 必须由它派生**：
 *   分组键带区分因子（电影的年份签名、剧集的 tmdbId），而 `groupKeyOf` 会把它们抹掉。
 *   2.2.9 之前 id 用的是 `stableIdForMerge("merged|" + groupKeyOf(updated))`，于是
 *   《三体》国版(tmdb 111)/美版(tmdb 222) 合并后都变成 `merged|三体`，
 *   《电锯惊魂》(2004)/(2005) 各两份拷贝也撞成同一个 id——`indexEntriesById` 静默丢后一条，
 *   `LazyColumn(key = { it.id })` 直接抛 "Key ... was already used" 整页崩溃。
 *   用分组键就天然「同组必同 id、异组必异 id」，与分组判同的口径永远一致。
 */
private fun mergeOneGroup(groupKey: String, grp: List<LibraryEntry>): LibraryEntry {
    // 手动锁定过匹配的条目必须作为元数据主侧：同组里其它未锁定条目可能刮到了错配结果，
    // 若按 scrapedAt 选 updated，合并后虽然 matchLocked 还是 true，片名/海报却被错配那条覆盖了。
    val locked = grp.filter { it.matchLocked }.maxByOrNull { it.scrapedAt }
    val updated = locked ?: grp.maxByOrNull { it.scrapedAt } ?: grp.first()
    // 合并顺序固定为：base（最早）→ 其它 → updated（最后），保证季数据冲突时 updated 胜出
    val ordered = grp.filter { it.id != updated.id }.sortedBy { it.scrapedAt } + updated
    val base = ordered.first()
    // 按文件 id 合并（2.4.2）：同一集在组内多条出现时不再因剧照字段不同留下重复文件；
    // 手动锁定的单集剧照优先，其余字段沿用 updated（ordered 末尾）优先的旧语义。
    val filesById = LinkedHashMap<String, MediaFile>()
    for (e in ordered) {
        for (f in e.files) {
            val prev = filesById[f.id]
            filesById[f.id] = when {
                prev == null -> f
                prev.stillLocked && !prev.stillUrl.isNullOrBlank() -> f.copy(
                    stillUrl = prev.stillUrl,
                    stillLocked = true,
                )
                else -> f
            }
        }
    }
    val files = filesById.values
    val seasonOverviews = LinkedHashMap(base.seasonOverviews)
    val seasonPosters = LinkedHashMap(base.seasonPosters)
    val seasonCounts = LinkedHashMap(base.seasonEpisodeCounts)
    for (e in ordered.drop(1)) {
        for ((k, v) in e.seasonOverviews) seasonOverviews[k] = v
        for ((k, v) in e.seasonPosters) seasonPosters[k] = v
        for ((k, v) in e.seasonEpisodeCounts) seasonCounts[k] = v
    }
    val cast = LinkedHashSet<com.eleventv.tv.data.model.CastMember>()
    for (e in grp) cast += e.cast
    // 手动锁定的海报 / 背景图优先于组内其它条目（2.4.1）：与 matchLocked 同语义，
    // 合并后不能被后来刮到的另一套图覆盖；没有锁定条目则沿用 updated 优先的旧规则。
    val posterSource = grp.filter { it.posterLocked && !it.posterUrl.isNullOrBlank() }
        .maxByOrNull { it.scrapedAt }
    val backdropSource = grp.filter { it.backdropLocked && !it.backdropUrl.isNullOrBlank() }
        .maxByOrNull { it.scrapedAt }
    // 系列封面（2.4.2）：任一电影条目手动锁定封面则优先，且合并结果保留锁定
    // 2.4.10 审查 P2-1：只认与合并后系列名一致的条目，避免换系列后旧系列封面串到新系列
    val mergedFranchise = updated.franchise ?: base.franchise
    val mergedFranchiseKey = mergedFranchise?.trim()?.takeIf { it.isNotEmpty() }
    val franchisePosterSource = grp
        .filter {
            mergedFranchiseKey != null &&
                it.franchisePosterLocked &&
                !it.franchisePosterUrl.isNullOrBlank() &&
                it.franchise?.trim() == mergedFranchiseKey
        }
        .maxByOrNull { it.addedAt }
    val franchisePosterFallback = if (mergedFranchiseKey == null) {
        null
    } else {
        listOf(updated, base).firstOrNull {
            it.franchise?.trim() == mergedFranchiseKey && !it.franchisePosterUrl.isNullOrBlank()
        }?.franchisePosterUrl
    }
    return base.copy(
        id = stableIdForMerge("merged|$groupKey"),
        rawTitle = base.rawTitle,
        title = updated.title ?: base.title,
        originalTitle = updated.originalTitle ?: base.originalTitle,
        year = updated.year ?: base.year,
        files = files.toList().sortedWith(
            compareBy({ it.seasonNumber }, { it.episodeNumber }, { it.fileName })
        ),
        addedAt = grp.minOf { it.addedAt },
        overview = updated.overview ?: base.overview,
        rating = updated.rating ?: base.rating,
        // updated 已按「锁定优先、否则 scrapedAt 最新」选出；手动锁定过图片的优先级更高
        posterUrl = posterSource?.posterUrl ?: updated.posterUrl ?: base.posterUrl,
        backdropUrl = backdropSource?.backdropUrl ?: updated.backdropUrl ?: base.backdropUrl,
        posterLocked = posterSource != null,
        backdropLocked = backdropSource != null,
        genres = (updated.genres + base.genres).distinct(),
        tags = (updated.tags + base.tags).distinct(),
        // 同名但 character/profileUrl/personId 不同的演员（一条来自 NFO、一条来自 TMDB）
        // 会被 data class 集合同时保留，详情页 items(key = { it.name }) 撞 key 直接崩。
        // 按名字去重并按 TMDB 上限截断（B-03）。
        cast = cast.distinctBy { it.name }.take(TmdbSource.MAX_CAST),
        runtimeMin = updated.runtimeMin ?: base.runtimeMin,
        tmdbId = updated.tmdbId ?: base.tmdbId,
        imdbId = updated.imdbId ?: base.imdbId,
        doubanId = updated.doubanId ?: base.doubanId,
        seasonOverviews = seasonOverviews,
        seasonPosters = seasonPosters,
        scrapedAt = grp.maxOf { it.scrapedAt },
        scrapeSource = updated.scrapeSource ?: base.scrapeSource,
        totalEpisodes = updated.totalEpisodes ?: base.totalEpisodes,
        seasonEpisodeCounts = seasonCounts,
        franchise = mergedFranchise,
        franchisePosterUrl = franchisePosterSource?.franchisePosterUrl ?: franchisePosterFallback,
        franchisePosterLocked = franchisePosterSource != null,
        matchLocked = grp.any { it.matchLocked },
        // 组内只要有一条锁定，解除标记就不算数（锁定优先）；否则任一解锁过就保留待重刮
        matchUnlocked = grp.none { it.matchLocked } && grp.any { it.matchUnlocked },
        nfoImported = grp.any { it.nfoImported },
    )
}
