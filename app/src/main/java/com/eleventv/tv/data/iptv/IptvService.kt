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
 */
class IptvService(
    private val store: JsonStore,
    /** 一次条件请求：返回 [Http.ResponseMeta]（含状态码 / ETag / Last-Modified / 响应体） */
    private val fetch: suspend (url: String, headers: Map<String, String>) -> Http.ResponseMeta,
) {

    /**
     * 拉取并解析某源的频道列表。
     *
     * 带缓存校验头发起请求：命中 304 走缓存文本；2xx 用新文本并写缓存；其它（网络失败 /
     * 5xx）回落到缓存文本。任何一条路径都保证返回一份尽量可用的频道列表。
     *
     * 同一 URL 的整个「读缓存 → 网络请求 → 写缓存」按源串行化：旧实现只在 `saveCache()`
     * 内部加锁，两个并发刷新可能 B 先写新列表、较慢的 A 再把旧列表覆盖回去
     * （审查 2.2.27 P2）。不同 URL 仍可并行，最终整表写入由 [cacheMutex] 保护。
     */
    suspend fun refresh(url: String): IptvResult = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext IptvResult(channels = emptyList(), error = ERR_BAD_URL)
        withSourceLock(url) { refreshLocked(url) }
    }

    /** 已持有该源锁的刷新主体 */
    private suspend fun refreshLocked(url: String): IptvResult {
        val cache = loadCache()
        val cached = cache[url]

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
     * 缓存「读整表 → 改一项 → 写回整表」的互斥闸门。
     *
     * 多源自定义源上线后，[refresh] 会被并发调用（内置源 + N 个自定义源同时拉）。
     * 每个调用都从磁盘读回整张表再整张写回，若不加锁就是典型的丢失更新：
     * 四个源各自基于同一份旧快照写回，磁盘上最后只剩最后一个源那一条，
     * 其余源的 ETag 与原文全丢——第二天这些源会退化成全量重下，网络失败时也
     * 拿不到缓存兜底。所以「重读 + 改 + 写」必须在同一把锁内完成。
     */
    private val cacheMutex = Mutex()

    /**
     * 整表缓存的内存副本（进程内只读一次磁盘）。
     *
     * 每次 refresh 的「读缓存 → 写缓存」都要用整表；旧实现每次都从磁盘反序列化
     * 最多 8 份、单份可达 2MB 的 M3U，纯浪费。写盘成功后同步更新副本；备份恢复等
     * 外部改写磁盘的场景由 [invalidate] 显式失效。
     */
    @Volatile
    private var cacheMemo: Map<String, CacheEntry>? = null

    private fun loadCache(): Map<String, CacheEntry> =
        cacheMemo ?: store.read(MAP_SERIALIZER, emptyMap()).also { cacheMemo = it }

    /**
     * 丢弃进程内缓存副本与解析结果。
     *
     * 备份恢复会改写 `iptv_cache.json`，必须让下一次 refresh 重新读盘；
     * 不失效的话会继续用恢复前的整表，并把恢复回来的内容覆盖掉。
     */
    fun invalidate() {
        cacheMemo = null
        synchronized(parseLock) { parsedCache.clear() }
    }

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
     * 把某个源的原文与校验头写进缓存。
     *
     * 锁内**重新读一次**磁盘（不是用调用方手里的旧快照），因此并发写多个源不会互相覆盖。
     * 代价是每个源多一次整表读，但这是正确性的必要条件，且每源每次刷新只发生一次。
     */
    private suspend fun saveCache(
        url: String,
        etag: String?,
        lastModified: String?,
        text: String,
    ) = cacheMutex.withLock {
        val next = loadCache().toMutableMap().apply {
            put(url, CacheEntry(url, etag.orEmpty(), lastModified.orEmpty(), text, System.currentTimeMillis()))
            // 条目上限：用户在设置里可以加任意多个自定义源，而单条 world 源原文就有 2MB。
            // 不设上限的话 iptv_cache.json 会无限膨胀，每次刷新都要整表反序列化。
            // 淘汰「最久没抓过」的源；刚写入的这条 fetchedAt 最新，不会被自己挤掉。
            if (size > MAX_CACHED_SOURCES) {
                entries.sortedBy { it.value.fetchedAt }
                    .take(size - MAX_CACHED_SOURCES)
                    .forEach { remove(it.key) }
            }
        }
        if (store.write(MAP_SERIALIZER, next)) {
            cacheMemo = next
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

        private val MAP_SERIALIZER = MapSerializer(
            String.serializer(),
            CacheEntry.serializer(),
        )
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
