package com.eleventv.tv.data.iptv

import com.eleventv.tv.data.scrape.Http
import com.eleventv.tv.data.store.JsonStore
import com.eleventv.tv.data.util.PerfStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/**
 * EPG（XMLTV 节目单）抓取与缓存。
 *
 * 和 [IptvService]（M3U 频道列表）同构：给一个 XMLTV 源 URL，拉下来、用 [XmltvParser] 解析成
 * 「tvgId → 节目列表」，并用 HTTP 条件请求（`If-None-Match` / `If-Modified-Since`）管好
 * 「自动更新但不白烧流量」——服务端没变就 304，复用本地缓存索引。拉取失败时回落到
 * 缓存索引，让用户至少还能看上次抓到的节目单，而不是整片「暂无节目单」。
 *
 * ## 与 [IptvService] 的差别
 *
 * - 单一源（一个 [com.eleventv.tv.data.model.AppSettings.epgUrl]），缓存按 URL 归属：
 *   用户换源后不再带旧源的校验头、也不会回落展示旧源的节目（审查 P1-3）。
 * - 响应体**流式解析**（[Http.getWithMetaParsed]），整份 XML 不进内存（审查 P0-4）；
 *   缓存只存「解析后的节目索引（按 tvgId 聚合）+ URL + 校验头 + 抓取时间」。
 * - 缓存按时间窗裁剪（`[now-1h, now+24h]`）、简介截断，避免 epg_cache.json 无限膨胀（审查 P1-6）。
 * - 2xx 但内容为空 / 解析不出节目时**不覆盖旧缓存**，按失败回落（审查 P0-2）。
 * - 内部用 [Mutex] 串行化「读缓存 → 抓取 → 写缓存」，并发刷新不会互相覆盖（审查 P1-7）。
 *
 * ## 为什么把 fetch 抽成参数注入
 *
 * [EpgService] 不碰 OkHttp：抓取由调用方（[com.eleventv.tv.data.repo.LocalRepository]）传入
 * [Http.getWithMetaParsed]。好处是「拉取 + 缓存 + 解析 + 索引」整条逻辑都能在 JVM 单测里用假的
 * fetch 钉住——不用起真机、不碰真网（和 [IptvService] 同一个套路）。
 */
class EpgService(
    private val store: JsonStore,
    /** 当前时间（可注入，方便单测钉住裁剪窗口） */
    private val now: () -> Long = System::currentTimeMillis,
    /** 一次条件请求：返回 [Http.ParsedMeta]（含状态码 / ETag / Last-Modified / 流式解析结果） */
    private val fetch: suspend (url: String, headers: Map<String, String>) -> Http.ParsedMeta<Map<String, List<EpgProgram>>>,
) {

    private val mutex = Mutex()

    /**
     * 拉取并解析 XMLTV 节目单。
     *
     * 带缓存校验头发起请求：命中 304 走缓存里的节目索引；2xx 解析新 XML（流式）并写缓存；
     * 其它（网络失败 / 5xx / 2xx 但内容坏）回落到缓存索引。任何一条路径都尽量返回一份可用节目单。
     */
    suspend fun refresh(url: String): EpgResult = withContext(Dispatchers.IO) {
        val target = url.trim()
        if (!isHttpUrl(target)) return@withContext EpgResult(error = ERR_BAD_URL)

        mutex.withLock {
            val cache = loadCache()
            // 缓存归属：换了 EPG 源之后，旧源的校验头与节目都不能再用（审查 P1-3）
            val sameSource = cache.url == target && cache.fetchedAt > 0L
            val headers = if (sameSource) {
                buildMap {
                    cache.etag.takeIf { it.isNotEmpty() }?.let { put("If-None-Match", it) }
                    cache.lastModified.takeIf { it.isNotEmpty() }?.let { put("If-Modified-Since", it) }
                }
            } else {
                emptyMap()
            }

            val meta = try {
                fetch(target, headers)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 注入的 fetch 理论上不该抛（Http 内部已吞成 code=0），兜底按网络失败处理
                Http.ParsedMeta(code = 0)
            }

            // 304：服务端没变，复用缓存索引
            if (meta.code == 304) {
                return@withLock if (sameSource) {
                    EpgResult(
                        programsByChannel = cache.programs,
                        stale = false,
                        fetchedAt = cache.fetchedAt,
                    )
                } else {
                    // 没发条件头却收到 304：服务端异常，没有数据可展示
                    EpgResult(error = ERR_EMPTY)
                }
            }

            val parsed = meta.value
            // 只有「真的解析出了节目」才算 2xx 有效内容；解析结果为空（空体 / 非 XML / 没有 programme）
            // 一律走下面的 ERR_BAD_CONTENT 分支，绝不能拿空表覆盖旧缓存（审查 P0-2）
            if (meta.code in 200..299 && parsed != null && parsed.isNotEmpty()) {
                val kept = trimWindow(parsed, now())
                if (kept.isNotEmpty()) {
                    // 2.3.9（审查 P2-6 表 P2-4）：节目与校验头都没变时不整表重写缓存。
                    // 有些 EPG 源不支持条件请求（每次都是 200 全量），旧实现每次刷新都把
                    // 数 MB 的 epg_cache.json 整表序列化 + fsync 一遍；内容相同直接沿用
                    // 原缓存文件与 fetchedAt，省掉这次无意义的写放大。
                    val newEtag = meta.etag.orEmpty()
                    val newLastModified = meta.lastModified.orEmpty()
                    if (sameSource &&
                        kept == cache.programs &&
                        newEtag == cache.etag &&
                        newLastModified == cache.lastModified
                    ) {
                        PerfStats.add(KEY_CACHE_SKIPPED, 1L)
                        return@withLock EpgResult(
                            programsByChannel = cache.programs,
                            stale = false,
                            fetchedAt = cache.fetchedAt,
                        )
                    }
                    val fetchedAt = now()
                    saveCache(target, meta.etag, meta.lastModified, kept, fetchedAt)
                    PerfStats.add(KEY_CACHE_WRITES, 1L)
                    return@withLock EpgResult(
                        programsByChannel = kept,
                        stale = false,
                        fetchedAt = fetchedAt,
                    )
                }
                // 解析出节目但全部落在时间窗之外（源里只有过期节目）：不算成功数据，
                // 但不覆盖旧缓存；有旧缓存就继续用它
                return@withLock if (sameSource) {
                    EpgResult(cache.programs, stale = true, fetchedAt = cache.fetchedAt, error = ERR_EMPTY)
                } else {
                    EpgResult(error = ERR_EMPTY)
                }
            }

            // 2xx 但空体 / 非 XML / 解析不出节目：绝不能拿空表覆盖旧缓存（审查 P0-2）
            if (meta.code in 200..299) {
                return@withLock if (sameSource) {
                    EpgResult(cache.programs, stale = true, fetchedAt = cache.fetchedAt, error = ERR_BAD_CONTENT)
                } else {
                    EpgResult(error = ERR_BAD_CONTENT)
                }
            }

            // 拉取失败（网络错 / 5xx）：回落同源缓存索引（若有），标记 stale
            if (sameSource) {
                return@withLock EpgResult(
                    programsByChannel = cache.programs,
                    stale = true,
                    fetchedAt = cache.fetchedAt,
                    error = ERR_NETWORK,
                )
            }
            EpgResult(error = ERR_NETWORK)
        }
    }

    /**
     * 只读磁盘缓存、不联网：冷启动时先把上次缓存发布出去，进直播页不至于先闪「暂无节目单」。
     *
     * @param expectedUrl 当前设置的 EPG 源；与缓存里记录的 URL 不一致时返回 null（换过源）
     */
    fun cached(expectedUrl: String): EpgResult? {
        val target = expectedUrl.trim()
        if (!isHttpUrl(target)) return null
        val cache = loadCache()
        if (cache.fetchedAt <= 0L || cache.url != target || cache.programs.isEmpty()) return null
        return EpgResult(
            programsByChannel = cache.programs,
            stale = false,
            fetchedAt = cache.fetchedAt,
        )
    }

    /**
     * 缓存读写（单源一份）。
     *
     * 2.3.9（审查 P2-6 表 P2-4）：读取改走 [JsonStore.readStream] 流式解码，不再
     * `file.readText()` 整串读入，降低 EPG 缓存数 MB 时的冷启动峰值内存；
     * 写入仍由 [JsonStore.write] 流式编码，且内容未变时[refresh]会跳过整表重写。
     */
    private fun loadCache(): CacheEntry = store.readStream(SERIALIZER, CacheEntry())

    private fun saveCache(
        url: String,
        etag: String?,
        lastModified: String?,
        programs: Map<String, List<EpgProgram>>,
        fetchedAt: Long,
    ) {
        store.write(
            SERIALIZER,
            CacheEntry(url, etag.orEmpty(), lastModified.orEmpty(), programs, fetchedAt),
        )
    }

    /** 只保留「还没结束太久的」与「24 小时内开播的」节目：XMLTV 常含前后 7 天，全存缓存太大 */
    private fun trimWindow(
        programs: Map<String, List<EpgProgram>>,
        now: Long,
    ): Map<String, List<EpgProgram>> {
        val minEnd = now - KEEP_PAST_MS
        val maxStart = now + KEEP_FUTURE_MS
        val out = LinkedHashMap<String, List<EpgProgram>>(programs.size)
        for ((ch, list) in programs) {
            val kept = list.filter { it.endMillis > minEnd && it.startMillis < maxStart }
            if (kept.isNotEmpty()) out[ch] = kept
        }
        return out
    }

    /** 只接受 http/https：用户填错 scheme 时不发请求，直接按「地址不对」返回 */
    private fun isHttpUrl(url: String): Boolean {
        val lower = url.lowercase()
        val prefix = when {
            lower.startsWith("https://") -> "https://"
            lower.startsWith("http://") -> "http://"
            else -> return false
        }
        return url.substring(prefix.length).isNotBlank()
    }

    /** 某个 EPG 源的缓存条目：解析后的节目索引 + 来源 URL + 校验头 + 抓取时间。 */
    @Serializable
    data class CacheEntry(
        val url: String = "",
        val etag: String = "",
        val lastModified: String = "",
        val programs: Map<String, List<EpgProgram>> = emptyMap(),
        val fetchedAt: Long = 0L,
    )

    companion object {
        const val ERR_NETWORK = -1
        const val ERR_BAD_URL = -2

        /** 2xx 但内容是空体 / 非 XML / 解析不出节目 */
        const val ERR_BAD_CONTENT = -3

        /** 没有可展示的数据（304 无缓存、节目全在时间窗外） */
        const val ERR_EMPTY = -4

        /** 缓存保留窗口：已结束超过 1 小时的丢掉 */
        private const val KEEP_PAST_MS = 60L * 60 * 1000

        /** 缓存保留窗口：24 小时后才开播的丢掉 */
        private const val KEEP_FUTURE_MS = 24L * 60 * 60 * 1000

        /** PerfStats 计数键（2.3.9）：EPG 缓存跳过无变化重写 / 实际重写次数 */
        private const val KEY_CACHE_SKIPPED = "epg.cache.skipped"
        private const val KEY_CACHE_WRITES = "epg.cache.writes"

        private val SERIALIZER = CacheEntry.serializer()
    }
}
