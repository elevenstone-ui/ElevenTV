package com.eleventv.tv.data.iptv

import com.eleventv.tv.data.scrape.Http
import com.eleventv.tv.data.store.JsonStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/**
 * EPG（XMLTV 节目单）抓取与缓存。
 *
 * 和 [IptvService]（M3U 频道列表）同构：给一个 XMLTV 源 URL，拉下来、用 [XmltvParser] 解析成
 * 「tvgId → 节目列表」，并用 HTTP 条件请求（`If-None-Match` / `If-Modified-Since`）管好
 * 「自动更新但不白烧流量」——服务端没变就 304，复用本地缓存原文不重下。拉取失败时回落到
 * 缓存原文，让用户至少还能看上次抓到的节目单，而不是整片「暂无节目单」。
 *
 * ## 与 [IptvService] 的差别
 *
 * - 单一源（一个 [com.eleventv.tv.data.model.AppSettings.epgUrl]），不需要多源并发与「读-改-写」
 *   互斥锁；缓存是**整个源一份**，直接整表写回。
 * - XMLTV 文件比 M3U 大得多（几百 MB 量级）。原文不长期占内存：`refresh` 解析完即丢弃原文，
 *   缓存只存「解析后的节目索引」（按 tvgId 聚合）+ 校验头 + 抓取时间，而不是 2MB 的 XML 原文。
 *   这样 `epg_cache.json` 体积平稳，冷启动 / 304 复用都轻。
 *
 * ## 为什么把 fetch 抽成参数注入
 *
 * [EpgService] 不碰 OkHttp：抓取由调用方（[com.eleventv.tv.data.repo.LocalRepository]）传入
 * [Http.getWithMeta]。好处是「拉取 + 缓存 + 解析 + 索引」整条逻辑都能在 JVM 单测里用假的
 * fetch 钉住——不用起真机、不碰真网（和 [IptvService] 同一个套路）。
 */
class EpgService(
    private val store: JsonStore,
    /** 一次条件请求：返回 [Http.ResponseMeta]（含状态码 / ETag / Last-Modified / 响应体） */
    private val fetch: suspend (url: String, headers: Map<String, String>) -> Http.ResponseMeta,
) {

    /**
     * 拉取并解析 XMLTV 节目单。
     *
     * 带缓存校验头发起请求：命中 304 走缓存里的节目索引；2xx 解析新 XML 并写缓存；
     * 其它（网络失败 / 5xx）回落到缓存索引。任何一条路径都尽量返回一份可用节目单。
     */
    suspend fun refresh(url: String): EpgResult = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext EpgResult(error = ERR_BAD_URL)

        val cache = loadCache()
        val hasCache = cache.fetchedAt > 0L

        val headers = buildMap {
            cache.etag.takeIf { it.isNotEmpty() }?.let { put("If-None-Match", it) }
            cache.lastModified.takeIf { it.isNotEmpty() }?.let { put("If-Modified-Since", it) }
        }

        val meta = fetch(url, headers)

        // 304：服务端没变，复用缓存索引（没有真缓存时就是空表，等价于「无数据」）
        if (meta.code == 304 && hasCache) {
            return@withContext EpgResult(
                programsByChannel = cache.programs,
                stale = false,
                fetchedAt = cache.fetchedAt,
            )
        }

        // 2xx：解析新 XML，写缓存。orEmpty 兜底空串，非 2xx 时 body 本就是 null。
        val freshText = meta.body.orEmpty()
        if (meta.code in 200..299) {
            val parsed = XmltvParser.parse(freshText)
            saveCache(meta.etag, meta.lastModified, parsed)
            return@withContext EpgResult(
                programsByChannel = parsed,
                stale = false,
                fetchedAt = System.currentTimeMillis(),
            )
        }

        // 304 但本地没有缓存（首次请求就带校验头之类的边缘场景）：没有数据可展示
        if (meta.code == 304) {
            return@withContext EpgResult()
        }

        // 拉取失败（网络错 / 5xx）：回落缓存索引（若有），标记 stale
        if (hasCache) {
            return@withContext EpgResult(
                programsByChannel = cache.programs,
                stale = true,
                fetchedAt = cache.fetchedAt,
                error = ERR_NETWORK,
            )
        }

        return@withContext EpgResult(error = ERR_NETWORK)
    }

    /** 缓存整表读写（单源一份，直接整表写回，不需要多源互斥锁）。无缓存时返回全默认空条目。 */
    private fun loadCache(): CacheEntry = store.read(SERIALIZER, CacheEntry())

    private fun saveCache(etag: String?, lastModified: String?, programs: Map<String, List<EpgProgram>>) {
        store.write(
            SERIALIZER,
            CacheEntry(etag.orEmpty(), lastModified.orEmpty(), programs, System.currentTimeMillis()),
        )
    }

    /** 某个 EPG 源的缓存条目：解析后的节目索引 + 校验头 + 抓取时间。 */
    @Serializable
    data class CacheEntry(
        val etag: String = "",
        val lastModified: String = "",
        val programs: Map<String, List<EpgProgram>> = emptyMap(),
        val fetchedAt: Long = 0L,
    )

    companion object {
        const val ERR_NETWORK = -1
        const val ERR_BAD_URL = -2

        private val SERIALIZER = CacheEntry.serializer()
    }
}
