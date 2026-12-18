package com.eleventv.tv.data.iptv

import com.eleventv.tv.data.scrape.Http
import com.eleventv.tv.data.store.JsonStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File
import java.security.MessageDigest

/**
 * 直播源抓取与缓存。
 *
 * 职责单一：给一个 M3U 源 URL，把它拉下来、解析成频道列表，并管好「自动更新但不白烧流量」
 * 这件事——用 HTTP 条件请求（`If-None-Match` / `If-Modified-Since`），服务端没变就回 304，
 * 直接复用本地缓存的文本，不重下载、不重解析。拉取失败时回落到缓存文本，让用户至少还能看
 * 上次抓到的那些台，而不是整片空白。
 *
 * ## 为什么把 fetch 抽成参数注入
 *
 * [IptvService] 本身不碰 OkHttp：抓取由调用方（`LocalRepository`）传入，注入的是
 * [Http.getWithMeta]。好处是「拉取 + 缓存 + 解析」整条逻辑都能在 JVM 单测里用假的
 * fetch 钉住——不用起真机、不碰真网，和 [SearchMatcher] 注入拼音 mapping 是同一个套路。
 *
 * ## 按源存储（2.2.36 / 性能优化规划 M1）
 *
 * 旧实现把 8 个源的原始 M3U 全塞进一张 `iptv_cache.json`：任一源更新都要整表序列化
 * （每条源原文可达 2MB，合计十几 MB）+ fsync，冷启动首次刷新也要反序列化整表。
 * 现在运行期改为：
 * - `iptv/<sha256(url)>.json`：每个源一个独立 [CacheEntry] 文件（原文 + ETag/Last-Modified
 *   + fetchedAt），刷新某源只读写它自己那份（写字节从「全部源之和」降到「单源」）；
 * - `iptv_index.json`：小索引（url → 文件名 / fetchedAt + 旧文件的 size/mtime 指纹），
 *   用来找文件、按最近抓取时间淘汰超额源、判断旧缓存是否被外部改写；
 * - 旧 `iptv_cache.json`（[legacyStore]）保留为备份兼容载体：首次加载或备份恢复
 *   （[invalidate] 后）会把其中的整表迁进分文件布局并保留旧文件；导出备份前由
 *   [exportLegacySnapshot] 把所有源重新合成一份最新整表写回它，所以备份包格式、
 *   以及「旧版本升级/回滚」的恢复链路都不需要改变（备份里永远只有旧文件名）。
 *
 * 任何单源文件损坏/缺失只按该源「无缓存」处理，不影响其它源。
 */
class IptvService(
    /** 旧整表 `iptv_cache.json`：迁移来源、备份导出快照与降级兼容载体 */
    private val legacyStore: JsonStore,
    /** 数据目录（`eleventv/`）：分源文件放 `iptv/`、索引是 `iptv_index.json` */
    private val storageDir: File,
    /** 一次条件请求：返回 [Http.ResponseMeta]（含状态码 / ETag / Last-Modified / 响应体） */
    private val fetch: suspend (url: String, headers: Map<String, String>) -> Http.ResponseMeta,
) {

    private val sourcesDir = File(storageDir, SOURCES_DIR_NAME)
    private val indexStore = JsonStore(File(storageDir, INDEX_FILE_NAME))

    /**
     * 拉取并解析某源的频道列表。
     *
     * 带缓存校验头发起请求：命中 304 走缓存文本；2xx 用新文本并写缓存；其它（网络失败 /
     * 5xx）回落到缓存文本。任何一条路径都保证返回一份尽量可用的频道列表。
     *
     * 同一 URL 的整个「读缓存 → 网络请求 → 写缓存」按源串行化：旧实现只在 `saveCache()`
     * 内部加锁，两个并发刷新可能 B 先写新列表、较慢的 A 再把旧列表覆盖回去
     * （审查 2.2.27 P2）。不同 URL 仍可并行，写入由 [cacheMutex] 串行。
     */
    suspend fun refresh(url: String): IptvResult = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext IptvResult(channels = emptyList(), error = ERR_BAD_URL)
        withSourceLock(url) { refreshLocked(url) }
    }

    /** 已持有该源锁的刷新主体 */
    private suspend fun refreshLocked(url: String): IptvResult {
        // 只读这一个源的缓存文件（不再每次反序列化整张表）
        val cached = entryFor(url)

        val headers = buildMap {
            cached?.etag?.takeIf { it.isNotEmpty() }?.let { put("If-None-Match", it) }
            cached?.lastModified?.takeIf { it.isNotEmpty() }?.let { put("If-Modified-Since", it) }
        }

        // fetch 的异常契约：非取消异常一律按「网络失败」处理，有缓存就回落，
        // 不让注入实现（或未来替换的 HTTP 层）把原始异常抛给 UI 层。
        val meta = try {
            fetch(url, headers)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return networkFallback(url, cached)
        }

        // 304：服务端没变，复用缓存文本
        if (meta.code == 304 && cached != null && cached.text.isNotEmpty()) {
            val cachedChannels = parseCached(url, cached.text)
            return IptvResult(
                channels = cachedChannels,
                stale = false,
                fetchedAt = cached.fetchedAt,
                // 缓存文本解析不出频道也要报错，不能返回 0 让 UI 当成「成功空表」静默展示
                error = if (cachedChannels.isEmpty()) ERR_EMPTY else 0,
            )
        }

        // 2xx：新文本，写缓存。orEmpty 兜底空串，非 2xx 时 body 本就是 null。
        val freshText = meta.body.orEmpty()
        if (meta.code in 200..299) {
            val parsed = parseCached(url, freshText)
            if (parsed.isNotEmpty()) {
                saveCache(url, meta.etag, meta.lastModified, freshText)
                return IptvResult(
                    channels = parsed,
                    stale = false,
                    fetchedAt = System.currentTimeMillis(),
                )
            }
            // 2xx 但一个频道都解析不出来（典型：源站挂了返回 HTML 错误页 / 空列表 M3U）：
            // 绝不能写缓存——否则上一份好源被垃圾内容覆盖，下次失败回落时也拿不到台；
            // 有旧缓存就回落（stale），没有就报 ERR_EMPTY，让页面显示「拉取失败」而不是空列表。
            val fallback = cached?.text?.takeIf { it.isNotEmpty() }?.let { parseCached(url, it) }.orEmpty()
            return IptvResult(
                channels = fallback,
                stale = fallback.isNotEmpty(),
                fetchedAt = if (fallback.isNotEmpty()) cached?.fetchedAt ?: 0L else 0L,
                error = ERR_EMPTY,
            )
        }

        // 304 但本地没有可复用文本（首次请求就带上校验头之类的边缘场景）：没有数据可展示
        if (meta.code == 304) {
            return IptvResult(channels = emptyList(), stale = false, error = ERR_EMPTY)
        }

        // 拉取失败（网络错 / 5xx）：回落缓存文本（若有），标记 stale，错误统一记为网络失败
        return networkFallback(url, cached)
    }

    /** 网络失败（含 fetch 抛异常）：有可用缓存文本就回落并标 stale，没有就报网络失败 */
    private fun networkFallback(url: String, cached: CacheEntry?): IptvResult =
        if (cached != null && cached.text.isNotEmpty()) {
            IptvResult(
                channels = parseCached(url, cached.text),
                stale = true,
                fetchedAt = cached.fetchedAt,
                error = ERR_NETWORK,
            )
        } else {
            IptvResult(
                channels = emptyList(),
                stale = false,
                fetchedAt = 0L,
                error = ERR_NETWORK,
            )
        }

    // ---------------- 分源缓存（2.2.36 / M1） ----------------

    /**
     * 索引与迁移的状态锁（阻塞锁，只做小文件 IO 与目录操作，调用方都在 IO 线程）。
     *
     * 锁顺序固定为 `cacheMutex → stateLock`：写路径先拿协程互斥锁再进状态锁；
     * 读路径（[entryFor]）只进状态锁；[invalidate] 只进状态锁。不会反向持有。
     */
    private val stateLock = Any()

    /** 索引内存副本；null = 尚未加载（下次访问触发加载/迁移/回迁） */
    @Volatile
    private var indexMemo: IptvIndex? = null

    /**
     * 备份恢复后置位：下次加载必须把旧 `iptv_cache.json` 重新迁进分文件布局
     * （恢复只替换该文件，分文件目录还是恢复前的旧数据，必须以恢复回来的整表为准）。
     */
    @Volatile
    private var restorePending: Boolean = false

    /**
     * 确保索引已加载，并在需要时执行迁移 / 恢复回迁。
     *
     * 迁移触发条件：
     * 1. [restorePending]：备份恢复后强制以 `iptv_cache.json`（若存在）为准重装分源文件；
     * 2. 索引缺失/版本不符且旧整表存在：首次升级后第一次访问；
     * 3. 索引记录的旧文件 (size, mtime) 指纹与磁盘不一致：降级回旧版本写回过
     *    `iptv_cache.json`，再次升级时旧整表更新、必须以它为准。
     *
     * 恢复时旧整表不存在 → 清空分源文件与索引（备份里没有直播缓存，不能留着恢复前的）。
     */
    private fun ensureIndex(): IptvIndex {
        synchronized(stateLock) {
            if (!restorePending) indexMemo?.let { return it }
            val legacyFile = legacyStore.path
            val disk = if (indexStore.path.exists()) {
                indexStore.read(INDEX_SERIALIZER, IptvIndex())
            } else {
                null
            }
            val diskValid = disk != null && disk.version == INDEX_VERSION
            val legacyExists = legacyFile.exists()
            val legacySize = if (legacyExists) legacyFile.length() else -1L
            val legacyMtime = if (legacyExists) legacyFile.lastModified() else -1L
            val result: IptvIndex = when {
                restorePending && !legacyExists -> clearSourcesLocked()
                restorePending -> migrateFromLegacyLocked(legacyFile, legacySize, legacyMtime)
                !diskValid -> if (legacyExists) {
                    migrateFromLegacyLocked(legacyFile, legacySize, legacyMtime)
                } else {
                    IptvIndex()
                }
                disk.legacySize != legacySize || disk.legacyMtime != legacyMtime -> {
                    if (legacyExists) {
                        migrateFromLegacyLocked(legacyFile, legacySize, legacyMtime)
                    } else {
                        // 旧整表被外部删了：分源文件仍是唯一数据，只更新指纹
                        val next = disk.copy(legacySize = -1L, legacyMtime = -1L)
                        indexStore.write(INDEX_SERIALIZER, next)
                        next
                    }
                }
                else -> disk
            }
            restorePending = false
            indexMemo = result
            return result
        }
    }

    /**
     * 把旧整表迁移/恢复回迁进分源布局（幂等）。
     *
     * - 按上限淘汰最久未抓的源（旧实现写入时已裁过，这里兜底老文件超额）；
     * - 写每个源文件后清掉「索引里已不存在」的旧 `.json`，保证恢复备份后不会残留恢复前的源；
     * - 旧 `iptv_cache.json` 原样保留（只读备份，不在这里删改）；
     * - 记录旧文件 (size, mtime) 指纹到索引，后续启动不再重复迁移。
     */
    private fun migrateFromLegacyLocked(legacyFile: File, legacySize: Long, legacyMtime: Long): IptvIndex {
        val legacyMap = legacyStore.read(MAP_SERIALIZER, emptyMap())
        val kept = if (legacyMap.size > MAX_CACHED_SOURCES) {
            legacyMap.entries.sortedBy { it.value.fetchedAt }
                .takeLast(MAX_CACHED_SOURCES)
                .associate { it.key to it.value }
        } else {
            legacyMap
        }
        sourcesDir.mkdirs()
        val sources = LinkedHashMap<String, IndexEntry>()
        for ((url, raw) in kept) {
            if (url.isBlank()) continue
            if (raw.url.isNotBlank() && raw.url != url) continue
            val fileName = sourceFileName(url)
            val entry = raw.copy(url = url)
            if (JsonStore(File(sourcesDir, fileName)).write(ENTRY_SERIALIZER, entry)) {
                sources[url] = IndexEntry(fileName, entry.fetchedAt)
            }
        }
        deleteUnindexedFilesLocked(sources.values.mapTo(HashSet()) { it.file })
        val index = IptvIndex(
            version = INDEX_VERSION,
            legacySize = legacySize,
            legacyMtime = legacyMtime,
            sources = sources,
        )
        indexStore.write(INDEX_SERIALIZER, index)
        return index
    }

    /** 恢复的备份里没有旧整表：删除全部分源文件并写空索引 */
    private fun clearSourcesLocked(): IptvIndex {
        deleteUnindexedFilesLocked(emptySet())
        val index = IptvIndex(version = INDEX_VERSION)
        indexStore.write(INDEX_SERIALIZER, index)
        return index
    }

    /** 删掉分源目录里不在 [keep] 中的 `.json`（只清数据文件，不碰 `.bak`/`.corrupt` 留证） */
    private fun deleteUnindexedFilesLocked(keep: Set<String>) {
        runCatching {
            sourcesDir.listFiles { f ->
                f != null && f.isFile && f.name.endsWith(".json") && f.name !in keep
            }?.forEach { it.delete() }
        }
    }

    /**
     * 读某源缓存：查索引 → 读那一个源文件。
     *
     * 文件缺失/损坏/与 url 不符一律按「该源无缓存」返回 null（下次刷新重下即可），
     * 绝不让单源坏文件影响别的源或整个刷新。
     */
    private fun entryFor(url: String): CacheEntry? {
        val meta = ensureIndex().sources[url] ?: return null
        if (!SOURCE_FILE_REGEX.matches(meta.file)) return null
        val file = File(sourcesDir, meta.file)
        if (!file.exists()) return null
        val entry = runCatching { JsonStore(file).read(ENTRY_SERIALIZER, CacheEntry()) }.getOrNull() ?: return null
        return if (entry.url == url && entry.text.isNotEmpty()) entry else null
    }

    /** 仅单测/诊断：某源当前缓存条目（不触发网络，不修改任何文件） */
    internal fun cachedEntry(url: String): CacheEntry? = entryFor(url)

    /** 仅单测/诊断：当前有缓存记录的源 URL 集合 */
    internal fun cachedUrls(): Set<String> = ensureIndex().sources.keys.toSet()

    /**
     * 丢弃进程内索引与解析结果。
     *
     * 备份恢复会改写 `iptv_cache.json`，必须让下一次访问重新装载；
     * 同时置 [restorePending] 让下次装载以恢复回来的旧整表为准重装分源文件
     * （否则恢复前的分源文件/索引会把恢复值顶掉）。
     */
    fun invalidate() {
        synchronized(stateLock) {
            indexMemo = null
            restorePending = true
        }
        synchronized(parseLock) { parsedCache.clear() }
    }

    /**
     * 导出备份前把所有源合并成一份最新整表写回旧 `iptv_cache.json`（备份兼容，2.2.36）。
     *
     * 备份包只含旧白名单文件（不含 `iptv/` 与索引）：导出前物化一次，旧版本可直接恢复
     * 新备份，新版本恢复旧/新备份都统一走 [ensureIndex] 的旧整表迁移。只在导出备份时
     * 调一次（低频操作），日常刷新不再触碰整表。写完同步更新索引里的旧文件指纹，
     * 避免下次启动把这次导出的整表误判成「旧版本写回」而重复迁移。
     */
    suspend fun exportLegacySnapshot(): Boolean = cacheMutex.withLock {
        val index = ensureIndex()
        val snapshot = LinkedHashMap<String, CacheEntry>()
        for ((url, meta) in index.sources) {
            if (!SOURCE_FILE_REGEX.matches(meta.file)) continue
            val file = File(sourcesDir, meta.file)
            if (!file.exists()) continue
            val entry = runCatching {
                JsonStore(file).read(ENTRY_SERIALIZER, CacheEntry())
            }.getOrNull() ?: continue
            if (entry.url == url && entry.text.isNotEmpty()) snapshot[url] = entry
        }
        if (!legacyStore.write(MAP_SERIALIZER, snapshot)) return@withLock false
        val legacyFile = legacyStore.path
        val next = index.copy(
            legacySize = legacyFile.length(),
            legacyMtime = legacyFile.lastModified(),
        )
        if (indexStore.write(INDEX_SERIALIZER, next)) {
            synchronized(stateLock) { indexMemo = next }
        }
        true
    }

    /**
     * 按 URL 的刷新锁（引用计数）：同一源的「读缓存 → 拉取 → 写缓存」必须串行，
     * 不同源并行。引用计数归零即移出锁表，避免用户反复增删源时锁对象无限积累。
     */
    private class SourceLock {
        val mutex = Mutex()
        var waiters = 0
    }

    private val lockGuard = Any()
    private val sourceLocks = HashMap<String, SourceLock>()

    private suspend fun <T> withSourceLock(url: String, block: suspend () -> T): T {
        val lock = synchronized(lockGuard) {
            sourceLocks.getOrPut(url) { SourceLock() }.also { it.waiters++ }
        }
        try {
            return lock.mutex.withLock { block() }
        } finally {
            synchronized(lockGuard) {
                lock.waiters--
                if (lock.waiters <= 0) sourceLocks.remove(url, lock)
            }
        }
    }

    /**
     * 写入缓存的互斥闸门：串行化「写源文件 → 改索引 → 淘汰删文件」与备份导出快照。
     *
     * 2.2.36 起每个源写各自的文件，不同源不再互相覆盖；这把锁保护的是共享的索引
     * （并发刷新不同源同时改 `sources` 映射会丢失更新），以及淘汰时删文件不与
     * 其它源的写入/导出交错。
     */
    private val cacheMutex = Mutex()

    /**
     * 解析结果缓存：304 / 网络失败回落时直接复用上次解析出的频道列表，避免对同一份
     * 2MB 原文反复跑 [M3UParser.parseM3U]。按 URL + 原文内容判定命中，原文被新内容替换
     * 后自然重解析；上限与缓存源数一致，防无限积累。
     */
    private val parseLock = Any()
    private val parsedCache = HashMap<String, ParsedCacheEntry>()

    private data class ParsedCacheEntry(val text: String, val channels: List<LiveChannel>)

    private fun parseCached(url: String, text: String): List<LiveChannel> {
        synchronized(parseLock) {
            val hit = parsedCache[url]
            if (hit != null && hit.text == text) return hit.channels
        }
        val channels = M3UParser.parseM3U(text)
        synchronized(parseLock) {
            if (parsedCache.size >= MAX_CACHED_SOURCES) parsedCache.clear()
            parsedCache[url] = ParsedCacheEntry(text, channels)
        }
        return channels
    }

    /**
     * 把某个源的原文与校验头写进缓存：只写它自己的 `iptv/<sha256>.json` + 更新索引。
     *
     * 写源文件失败 → 什么都不更新（保持「写成功才算缓存」的语义）。
     * 索引写成功后再删被淘汰源的旧文件；淘汰顺序仍是「最久没抓过的先出」。
     */
    private suspend fun saveCache(
        url: String,
        etag: String?,
        lastModified: String?,
        text: String,
    ) = cacheMutex.withLock {
        val index = ensureIndex()
        val now = System.currentTimeMillis()
        val fileName = sourceFileName(url)
        val entry = CacheEntry(url, etag.orEmpty(), lastModified.orEmpty(), text, now)
        sourcesDir.mkdirs()
        if (!JsonStore(File(sourcesDir, fileName)).write(ENTRY_SERIALIZER, entry)) {
            return@withLock
        }
        val merged = LinkedHashMap(index.sources)
        merged[url] = IndexEntry(fileName, now)
        // 条目上限：用户在设置里可以加任意多个自定义源，而单条 world 源原文就有 2MB。
        // 不设上限的话分源目录会无限膨胀、冷启动索引也一路变大。
        // 淘汰「最久没抓过」的源；刚写入的这条 fetchedAt 最新，不会被自己挤掉。
        val evicted = if (merged.size > MAX_CACHED_SOURCES) {
            merged.entries.sortedBy { it.value.fetchedAt }
                .take(merged.size - MAX_CACHED_SOURCES)
                .map { it.key }
        } else {
            emptyList()
        }
        evicted.forEach { merged.remove(it) }
        val next = index.copy(version = INDEX_VERSION, sources = merged)
        if (indexStore.write(INDEX_SERIALIZER, next)) {
            synchronized(stateLock) { indexMemo = next }
            // 索引已不再引用被淘汰源的原文：删掉对应文件，避免目录无限增长
            for (old in evicted) {
                val meta = index.sources[old] ?: continue
                if (meta.file != fileName && SOURCE_FILE_REGEX.matches(meta.file)) {
                    runCatching { File(sourcesDir, meta.file).delete() }
                }
            }
        }
    }

    /** 某个源的缓存条目：原文 + 校验头 + 抓取时间。 */
    @Serializable
    data class CacheEntry(
        val url: String = "",
        val etag: String = "",
        val lastModified: String = "",
        val text: String = "",
        val fetchedAt: Long = 0L,
    )

    /** 索引里某个源的元信息：分源文件名 + 抓取时间（用于排序淘汰，不用读 2MB 原文） */
    @Serializable
    data class IndexEntry(
        val file: String = "",
        val fetchedAt: Long = 0L,
    )

    /** `iptv_index.json` 结构：分源索引 + 旧整表的 (size, mtime) 指纹 */
    @Serializable
    data class IptvIndex(
        val version: Int = INDEX_VERSION,
        val legacySize: Long = -1L,
        val legacyMtime: Long = -1L,
        val sources: Map<String, IndexEntry> = emptyMap(),
    )

    companion object {
        const val ERR_NETWORK = -1
        const val ERR_BAD_URL = -2

        /** 响应里没有可用频道（空内容 / 解析不出频道 / 304 但本地无缓存） */
        const val ERR_EMPTY = -3

        /**
         * 缓存里最多保留多少个源。
         *
         * 内置 2 个（国内/全球）+ 用户自定义若干，正常使用远用不到 8 个；
         * 设上限纯粹是为了防「反复试源、每试一个就留一份 2MB 原文」把存储吃满。
         */
        const val MAX_CACHED_SOURCES = 8

        /** 分源存储版本（索引格式变更时递增，触发从旧整表重新迁移） */
        private const val INDEX_VERSION = 2
        private const val SOURCES_DIR_NAME = "iptv"
        private const val INDEX_FILE_NAME = "iptv_index.json"

        /** 分源文件名：64 位小写十六进制 + `.json`；读索引时按它校验，防越界路径 */
        private val SOURCE_FILE_REGEX = Regex("^[0-9a-f]{64}\\.json$")

        private val ENTRY_SERIALIZER = CacheEntry.serializer()
        private val INDEX_SERIALIZER = IptvIndex.serializer()

        /** 旧 `iptv_cache.json` 的整表格式：url → CacheEntry（迁移读取与导出快照共用） */
        private val MAP_SERIALIZER = MapSerializer(
            String.serializer(),
            CacheEntry.serializer(),
        )

        /** 源 URL → 稳定的分源文件名（SHA-256 十六进制） */
        private fun sourceFileName(url: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
            val hex = CharArray(digest.size * 2)
            val digits = "0123456789abcdef"
            for ((i, b) in digest.withIndex()) {
                val v = b.toInt() and 0xFF
                hex[i * 2] = digits[v ushr 4]
                hex[i * 2 + 1] = digits[v and 0x0F]
            }
            return String(hex) + ".json"
        }
    }
}

/** 一次 [IptvService.refresh] 的结果：频道列表 + 是否走缓存 + 是否拉取失败 + 状态码。 */
data class IptvResult(
    val channels: List<LiveChannel>,
    /** true = 本次没拉到新数据、用的是上次缓存（UI 可提示「直播源可能过期」） */
    val stale: Boolean = false,
    /** 这份频道数据的抓取时间（毫秒），0 = 从未成功抓取 */
    val fetchedAt: Long = 0L,
    /** 拉取失败时的状态码 / 错误码；0 = 正常 */
    val error: Int = 0,
)
