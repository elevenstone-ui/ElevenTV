package com.eleventv.tv.data.scan

import android.util.Log
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.model.StorageProtocol
import com.eleventv.tv.data.smb.SmbPool
import com.eleventv.tv.data.smb.SmbStorage
import com.eleventv.tv.data.storage.RemoteEntry
import com.eleventv.tv.data.storage.RemoteStorage
import com.eleventv.tv.data.webdav.WebDavStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.security.MessageDigest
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
class Scanner(private val pool: SmbPool) {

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
    ) {
        val next: MutableMap<String, ScanSnapshot.DirSnapshot> = HashMap()
        var skippedDirs: Int = 0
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
        val snap = SnapshotState(enabled = canReplay, prev = if (canReplay) snapshot else null)
        // 扩展名只认设置里那一条：以前还叠了一个 FilenameParser.isVideoFile，
        // 于是用户新增 `strm` / `vob` 之类的扩展名永远不生效（白名单有两份，改一份没用）
        // 与内置白名单取并集：设置项目前只能看不能改（且旧库里的默认值比内置少
        // webm/m4v/divx），只认设置值会让这些文件突然扫不到
        val allowedExt = (settings.videoExtensions + FilenameParser.VIDEO_EXTENSIONS)
            .map { it.trim().lowercase().removePrefix(".") }
            .filter { it.isNotEmpty() }
            .toSet()
        val raw = ArrayList<RawFile>()
        val seenIds = HashSet<String>()
        val failedDirPaths = ArrayList<String>()
        // 超深被跳过的目录单独收集：它不该阻止快照落盘，见 ScanResult.skippedDeepDirs
        val skippedDeepPaths = ArrayList<String>()
        val nfoByPath = HashMap<String, String>()
        var scanned = 0

        for (server in servers.filter { it.enabled }) {
            val counter = intArrayOf(0)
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

                counter[0]++
                val accepted = entry.sizeBytes <= 0 || entry.sizeBytes >= minBytes

                if (accepted) {
                    val id = "${server.id}|${server.share}|$relPath"
                    // 同一个文件可能被两个根目录都遍历到（比如根填了 /Video 又填了 /Video/Tv）
                    if (seenIds.add(id)) {
                        raw += RawFile(
                            id = id,
                            serverId = server.id,
                            share = server.share,
                            relPath = relPath,
                            fileName = entry.name,
                            sizeBytes = entry.sizeBytes,
                            modifiedAt = if (entry.modifiedAt > 0) entry.modifiedAt else entry.createdAt,
                            kindOverride = kindOverride,
                        )
                    }
                }

                if (counter[0] % 25 == 0) {
                    onProgress(
                        ScanProgress(
                            scanned = scanned + counter[0],
                            found = raw.size,
                            currentPath = relPath,
                            failedDirs = failedDirPaths.size,
                            skippedDeepDirs = skippedDeepPaths.size,
                        ),
                    )
                }
            }

            val serverFailed = when (server.protocol) {
                // SMB：连接由池管理，用完归还（不关闭）
                StorageProtocol.SMB -> pool.with(server) { conn ->
                    walkRoots(SmbStorage(conn), server, onFile, snap, skippedDeepPaths, onNfo)
                }
                // WebDAV：一次性客户端，用完即弃——它没有需要复用的长连接
                StorageProtocol.WEBDAV -> WebDavStorage(server).use { dav ->
                    walkRoots(dav, server, onFile, snap, skippedDeepPaths, onNfo)
                }
            }
            failedDirPaths += serverFailed.map { "${server.display} ${if (it.isBlank()) "/" else it}" }

            scanned += counter[0]
            onProgress(ScanProgress(scanned, raw.size, server.display, failedDirPaths.size, skippedDeepPaths.size))
        }

        if (failedDirPaths.isNotEmpty()) {
            Log.w(TAG, "有 ${failedDirPaths.size} 个目录读取失败，本次扫描结果可能不完整：$failedDirPaths")
        }
        if (skippedDeepPaths.isNotEmpty()) {
            Log.w(TAG, "有 ${skippedDeepPaths.size} 个目录层级超过 $MAX_DEPTH 被跳过：$skippedDeepPaths")
        }

        // 第二遍：先把「哪些目录靠文件名里的连续数字当集号」统计出来，再解析。
        // 这一步不能省——`/剧集/Show/xxx01xxx.mkv` 这种命名，纯看一个文件
        // 无从判断 `01` 是第 1 集还是片名，于是每集都成了一条独立「电影」。
        val numericDirs = numericEpisodeDirs(raw)
        // 每个目录里有多少视频文件：≥2 说明是「合集/导演文件夹」，目录名不能当片名
        val videoCountByDir = raw.groupingBy { it.dirKey }.eachCount()
        val found = ArrayList<Found>(raw.size)
        for (r in raw) {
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
            skippedDirs = snap.skippedDirs,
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
    private fun walkRoots(
        storage: RemoteStorage,
        server: SmbServer,
        onFile: (RemoteEntry, String, MediaKind?) -> Unit,
        snap: SnapshotState? = null,
        /** 收集「层级超限被跳过」的目录（与读失败分开，见 [ScanResult.skippedDeepDirs]） */
        skippedDeep: MutableList<String> = ArrayList(),
        /** NFO 收集回调（相对路径, 文本）；null 表示未开启 NFO 导入 */
        onNfo: ((String, String) -> Unit)? = null,
    ): List<String> {
        val dirKeyPrefix = "${server.id}|${server.share}"
        val failed = ArrayList<String>()
        for (root in server.roots) {
            // visited 按根独立：两个根存在包含关系时（/Video 与 /Video/Tv），后一个根仍要
            // 按自己的 kindOverride 走一遍，否则类型覆写会丢。防环只针对「单个根内部的目录自引用」。
            val visited = HashSet<String>()
            val rootOnFile: (RemoteEntry, String) -> Unit = { entry, relPath ->
                onFile(entry, relPath, root.kind)
            }
            failed += walk(
                storage, root.path, 0, visited, rootOnFile, snap, dirKeyPrefix, skippedDeep, onNfo,
            )
        }
        return failed
    }

    /**
     * 深度优先遍历。深度上限 8，跳过 NAS 元数据目录。
     *
     * @return 读取失败的目录路径清单（含递归下去的；空清单 = 全部读通）
     */
    private fun walk(
        storage: RemoteStorage,
        path: String,
        depth: Int,
        visited: MutableSet<String>,
        onFile: (RemoteEntry, String) -> Unit,
        snap: SnapshotState? = null,
        dirKeyPrefix: String = "",
        skippedDeep: MutableList<String> = ArrayList(),
        onNfo: ((String, String) -> Unit)? = null,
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
        val items = runCatching { storage.list(path) }.getOrElse { e ->
            Log.w(TAG, "跳过目录 $path：${e.message}")
            return listOf(path)
        }

        // 过滤掉跳过的目录/隐藏文件，只保留有效项（与旧行为一致）
        val visible = items.filter {
            !it.name.startsWith(".") &&
            !it.name.startsWith("@") &&
            it.name.lowercase() !in SKIP_DIRS
        }

        // 当前层的指纹素材：可直接接受的视频文件 + 子目录 name/mtime
        val fileSigs = visible.filter { !it.isDirectory }
            .map { ScanSnapshot.fileSignature(it.name, it.sizeBytes, it.modifiedAt) }
        val subDirMtimes = visible.filter { it.isDirectory }
            .map { it.name to it.modifiedAt }
        val curFp = ScanSnapshot.fingerprint(fileSigs, subDirMtimes)

        val dirKey = dirKeyPrefix + "|" + (if (path.isBlank()) "" else path)

        // 增量模式：指纹命中（本目录直接内容 + 所有子目录的 name/mtime 都没变）
        // 且子目录 mtime 都可用（>0，能证明「内部没动」）→ 整棵子树原样回放，一层都不再 list。
        // 这是「库里没加新片时近零网络」的核心路径。
        if (snap != null) {
            if (snap.enabled) {
                val prev = snap.prev
                val prevDir = prev?.dirs?.get(dirKey)
                // 指纹相等（本目录直接内容没变）+ 整棵子树都可靠（每层子目录 mtime 都可信、
                // 且都还在快照里）→ 回放整棵子树，一层都不 list。
                if (prev != null && prevDir != null && prevDir.fingerprint == curFp &&
                    subtreeReplayable(prev, dirKeyPrefix, path)) {
                    snap.skippedDirs++
                    replaySubtree(snap, dirKeyPrefix, path, onFile, storage, onNfo)
                    return emptyList()
                }
            }
            // 未命中 / 增量不可用（首次扫描）→ 全量走，并把当前目录写进新快照供下次比对
            snap.next[dirKey] = ScanSnapshot.DirSnapshot(
                fingerprint = curFp,
                files = visible.filter { !it.isDirectory }.map {
                    ScanSnapshot.SnapFile(it.name, it.sizeBytes, it.modifiedAt)
                },
                subDirs = visible.filter { it.isDirectory }.map {
                    ScanSnapshot.SnapDir(it.name, it.modifiedAt)
                },
            )
        }

        val failed = ArrayList<String>()
        for (item in visible) {
            val child = if (path.isBlank()) item.name else "$path/${item.name}"
            if (item.isDirectory) {
                failed += walk(
                    storage, child, depth + 1, visited, onFile, snap, dirKeyPrefix, skippedDeep, onNfo,
                )
            } else {
                onFile(item, child)
                readNfo(storage, item, child, onNfo)
            }
        }
        return failed
    }

    /** 读一个 `.nfo` 小文件；失败只记日志，绝不拖垮扫描 */
    private fun readNfo(
        storage: RemoteStorage,
        item: RemoteEntry,
        relPath: String,
        onNfo: ((String, String) -> Unit)?,
    ) {
        if (onNfo == null) return
        if (!item.name.endsWith(".nfo", ignoreCase = true)) return
        if (item.sizeBytes > RemoteStorage.DEFAULT_READ_MAX_BYTES) {
            Log.w(TAG, "NFO 过大，已跳过：$relPath（${item.sizeBytes} 字节）")
            return
        }
        val bytes = runCatching { storage.read(relPath) }.getOrElse { e ->
            Log.w(TAG, "读取 NFO 失败 $relPath：${e.message}")
            return
        }
        onNfo(relPath, bytes.toString(Charsets.UTF_8))
    }

    /**
     * 判断 [prev] 里以 [path] 为根的整棵子树是否「全程可回放」：
     * 每个目录的每个子目录 mtime 都必须 > 0。
     *
     * 之所以要 DFS 到叶子：某目录的子目录 mtime==0（服务器不给目录 mtime）时，
     * 无法凭父目录指纹判断「它内部有没有变」，只能对该子树照旧全量 list，
     * 否则会漏扫新片。任一层出现 mtime==0，整棵子树都不走回放（安全优先于省）。
     * 纯内存遍历 [prev]，不发网络请求。
     */
    private fun subtreeReplayable(prev: ScanSnapshot, dirKeyPrefix: String, path: String): Boolean {
        val dirKey = dirKeyPrefix + "|" + (if (path.isBlank()) "" else path)
        val cur = prev.dirs[dirKey] ?: return false
        for (sd in cur.subDirs) {
            if (sd.mtime <= 0) return false
            val childPath = if (path.isBlank()) sd.name else "$path/${sd.name}"
            if (!subtreeReplayable(prev, dirKeyPrefix, childPath)) return false
        }
        return true
    }

    /**
     * 从 [snap.prev] 快照递归回放整棵子树：把快照里记下的文件逐个回放进 [onFile]，
     * 再对每个子目录递归回放，**全程不发起任何 `list` 请求**。
     * 同时把整棵子树的目录原样搬进 [snap].next，保证下一轮仍能比对、优化可持续。
     *
     * 只在 [walk] 的指纹命中分支调用——此时已证明本目录及所有子目录的 name/mtime 都没变，
     * 内部文件必然也没变，回放等价于重新扫一遍。这是「库里没加新片时近零网络」的实现。
     *
     * @param snap  共享的 [SnapshotState]，prev 是上一份快照，next 是本轮要落盘的新快照
     * @param dirKeyPrefix `${serverId}|${share}`，与 [walk] 拼 dirKey 的前缀一致
     * @param path 当前目录相对路径（空串 = 共享根）
     * @param onFile 与 [walk] 同源的回调（已绑定本根的 kindOverride），保证回放与实扫归类一致
     */
    private fun replaySubtree(
        snap: SnapshotState,
        dirKeyPrefix: String,
        path: String,
        onFile: (RemoteEntry, String) -> Unit,
        storage: RemoteStorage? = null,
        onNfo: ((String, String) -> Unit)? = null,
    ) {
        val prev = snap.prev ?: return
        val dirKey = dirKeyPrefix + "|" + (if (path.isBlank()) "" else path)
        val snapDir = prev.dirs[dirKey] ?: return
        // 搬到 next，下一轮也能命中
        snap.next[dirKey] = snapDir
        for (f in snapDir.files) {
            val child = if (path.isBlank()) f.name else "$path/${f.name}"
            val entry = RemoteEntry(
                name = f.name,
                isDirectory = false,
                sizeBytes = f.sizeBytes,
                modifiedAt = f.modifiedAt,
            )
            onFile(entry, child)
            // 增量回放不重新列目录，但 NFO 内容不在快照里：仍需按需读一次
            if (storage != null) readNfo(storage, entry, child, onNfo)
        }
        for (sd in snapDir.subDirs) {
            replaySubtree(
                snap,
                dirKeyPrefix,
                if (path.isBlank()) sd.name else "$path/${sd.name}",
                onFile,
                storage,
                onNfo,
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
    private fun numericEpisodeDirs(raw: List<RawFile>): Map<String, Map<String, Int>> {
        val byDir = HashMap<String, MutableList<Pair<RawFile, List<Int>>>>()
        for (r in raw) {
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

        private val SKIP_DIRS = setOf(
            "#recycle", "\$recycle.bin", "recycle", "system volume information",
            "lost+found", ".git", "node_modules", "备份", "backup",
        )
    }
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
        return parsed.mapNotNullTo(HashSet()) { p ->
            p.episode?.let { ep -> "${p.season}-$ep" }
        }
    }
    return parsed.mapNotNullTo(HashSet()) { p ->
        if (p.seasonKnown) p.episode?.let { ep -> "${p.season}-$ep" } else null
    }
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
    Regex("""[._\s-]*(\d{1,2})$""").find(raw)?.let { m ->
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
    for (e in entries) {
        // 电影与剧集的判同键不同：
        // 剧集允许「同名不同季」收拢（蓝色星球 / 蓝色星球2 同剧），所以只看 tmdbId 或归一化剧名。
        // 电影一旦只按这两者合并，续集就会被吞成一条：《电锯惊魂》(2004)、《电锯惊魂2》(2005)、
        // 《电锯惊魂3》(2006) 曾被刮成同一个 tmdbId，三个文件挤进一个条目、只留一个播放入口。
        // 所以电影键里再加「文件年份签名」——不同年份就是不同电影，宁可多一条也不合并。
        val key = if (e.kind == MediaKind.MOVIE) {
            val sig = movieYearSig(e)
            e.tmdbId?.let { "tmdb|$it|$sig" } ?: "title|${groupKeyOf(e)}|$sig"
        } else {
            e.tmdbId?.let { "tmdb|$it" } ?: "title|" + groupKeyOf(e)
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
    val files = LinkedHashSet<MediaFile>()
    for (e in grp) files += e.files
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
        // updated 已按「锁定优先、否则 scrapedAt 最新」选出，图片直接取它的
        posterUrl = updated.posterUrl ?: base.posterUrl,
        backdropUrl = updated.backdropUrl ?: base.backdropUrl,
        genres = (updated.genres + base.genres).distinct(),
        tags = (updated.tags + base.tags).distinct(),
        cast = cast.toList(),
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
        franchise = updated.franchise ?: base.franchise,
        matchLocked = grp.any { it.matchLocked },
        // 组内只要有一条锁定，解除标记就不算数（锁定优先）；否则任一解锁过就保留待重刮
        matchUnlocked = grp.none { it.matchLocked } && grp.any { it.matchUnlocked },
        nfoImported = grp.any { it.nfoImported },
    )
}
