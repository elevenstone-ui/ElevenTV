package com.eleventv.tv.data.scrape

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.Reader
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 刮削用的 HTTP 客户端。
 *
 * ## 网络现实（2026-10-28 在用户真实网络用 curl 逐项实测的结论）
 *
 * - `api.themoviedb.org`：**国内 DoH 也全线投毒**——阿里 DoH 返回 31.13.76.65（Facebook 段）、
 *   360 DoH 返回 202.160.130.117、系统 DNS 返回 199.59.149.234（Twitter 段），全是 GFW 注入的
 *   伪造 IP。DoH 是加密的没错，但国内公共 DoH 服务商自己在出口做了过滤，答案本身就是假的。
 *   这就是「DoH 显示解析成功、TMDB API 却连不上」的根因。
 * - `api.tmdb.org`：TMDB **官方备用 API 域名**（与 themoviedb.org 同一套服务、同一套凭证）。
 *   实测阿里 / 腾讯 / 360 DoH 与系统 DNS 返回完全一致的真实 CloudFront IP，直连
 *   `/3/search/movie` 带真实 Key 200 / 0.9s。**TMDB API 一律走这个域名**。
 * - `image.tmdb.org`：CNAME 到 bunny CDN，各 DoH 应答干净（海报 CDN 实测正常）。
 *
 * DoH 解析逻辑沿用 1.7.6 的骨架（按序试端点、失败回落系统 DNS + 60 秒熔断），
 * 但**新增投毒识别**：应答 IP 落在已知伪造段（Facebook / Twitter / Dropbox 等 GFW 固定
 * 注入池）时视为该端点被污染，换下一个端点重试——不再「首个应答无条件采信」。
 */
object Http {

    /** 普通接口响应体上限（16MB，沿用旧 DavHttp 口径）；超过即视为失败，避免 OOM */
    const val MAX_BODY_BYTES = 16L * 1024 * 1024

    /** EPG 流式下载上限：XMLTV 可以很大，但不能无限 */
    const val MAX_STREAM_BYTES = 256L * 1024 * 1024

    /** 常规请求整通总超时（与 buildClient 的 callTimeout 一致） */
    private const val DEFAULT_CALL_TIMEOUT_MS = 60_000L

    /** EPG 大文件下载的整通总超时：60 秒拉不完几十 MB 的 XMLTV，以前每拉必超时 */
    const val EPG_CALL_TIMEOUT_MS = 10 * 60 * 1000L

    private val dohHosts = setOf("api.tmdb.org", "api.themoviedb.org", "image.tmdb.org")

    /**
     * 图片/刮削素材域名（2.4.5 图片加载诊断）：这些域名直连失败时只在 logcat 留一行
     * 「图片加载失败 host=… 原因…」，并把域名记进 [imageHostFailures] 供设置页诊断。
     *
     * `assets.fanart.tv` 是 Fanart 候选/背景图 CDN，国内经常被重置或不可达；TMDB 图片域名在
     * 「图片反代前缀」配置后会被拦截器改成反代地址（host 不再是 image.tmdb.org），
     * 但仍把原始域名一并记入，方便判断是反代坏了还是源站坏了。
     */
    private val artworkHosts = setOf(
        "image.tmdb.org",
        "assets.fanart.tv",
        "webservice.fanart.tv",
        "fanart.tv",
        "img1.doubanio.com",
        "img2.doubanio.com",
        "img3.doubanio.com",
        "img9.doubanio.com",
    )

    /** 最近一次图片/素材域名加载失败（host → 原因）；用于设置页「图片加载诊断」展示。 */
    @Volatile
    var imageHostFailures: Map<String, String> = emptyMap()
        private set

    /**
     * 2.4.10 审查 P3-10：拦截器运行在 OkHttp 分发线程上会并发更新失败表，
     * copy-on-write 的「读 → 新建 Map → 写回」必须串行，否则后写覆盖先写会丢记录。
     */
    private val imageHostFailuresLock = Any()

    /** 2.4.5：最近一次图片加载**成功**的时间（毫秒）；0 = 本次进程还没有成功加载过任何图片。 */
    @Volatile
    var lastImageSuccessAt: Long = 0L
        private set

    /** 记录一次图片域名加载失败（纯内存，最多保留 8 条，避免无限增长）。 */
    private fun recordImageHostFailure(host: String, reason: String) {
        val key = host.lowercase()
        if (key !in artworkHosts) return
        synchronized(imageHostFailuresLock) {
            val next = LinkedHashMap<String, String>(imageHostFailures)
            // 同一 host 只保留最近一次原因，并按最近更新顺序排列
            next.remove(key)
            next[key] = reason.take(120)
            while (next.size > 8) next.remove(next.keys.first())
            imageHostFailures = next
        }
    }

    /** 记录一次图片域名加载成功（清掉该 host 的失败记录，避免旧失败一直挂在诊断里）。 */
    private fun clearImageHostFailure(host: String) {
        val key = host.lowercase()
        synchronized(imageHostFailuresLock) {
            if (key !in imageHostFailures) return
            val next = LinkedHashMap(imageHostFailures)
            next.remove(key)
            imageHostFailures = next
        }
    }

    /**
     * 2.4.5：某个图片域名在本机最近一次探测/加载中「整站不可达」后，多快跳过再次尝试。
     *
     * 背景：Fanart 图片 CDN（`assets.fanart.tv`）在部分网络下 TCP 可连、TLS 握手被重置，
     * 每张候选图都会走一遍 `DoH 超时 + connectTimeout(15s) + retryOnConnectionFailure`
     * 的最坏路径（真机实测 0.2s~10s 不等）。弹窗一次要并发拉 10~20 张，全部失败会让
     * 「拉取候选」耗时从 1 秒涨到 20 秒以上，用户以为卡死。
     *
     * 规则：某个 host 连续 [HOST_UNREACHABLE_THRESHOLD] 次加载失败后，进入 [HOST_DOWN_BACKOFF_MS]
     * 的本地退避期，期间该 host 的请求直接失败（不发起网络请求），退避结束后再试一次：
     * 成功则清除，失败则重新计时。纯内存，不落盘，进程重启即清空。
     */
    private val hostDownUntil = ConcurrentHashMap<String, Long>()
    private val hostFailStreak = ConcurrentHashMap<String, Int>()
    private const val HOST_UNREACHABLE_THRESHOLD = 4
    private const val HOST_DOWN_BACKOFF_MS = 2 * 60 * 1000L

    /**
     * 2.4.10：区分「调用方取消」与真正的网络失败。
     *
     * Coil 在列表滚动/切页时会主动 cancel 图片请求，OkHttp 抛 `IOException("Canceled")`
     * 或 `SocketException("Socket closed")`——这不是域名不可达，旧逻辑把它计入连续失败，
     * 滚动几下就能把 `assets.fanart.tv` 误拉黑 10 分钟（真机 02:59 连续 6 次 Canceled 触发）。
     */
    internal fun isImageLoadCancellation(e: Exception): Boolean {
        if (e is CancellationException) return true
        val msg = e.message ?: return false
        return msg.equals("Canceled", ignoreCase = true) ||
            msg.equals("Socket closed", ignoreCase = true) ||
            msg.contains("canceled", ignoreCase = true)
    }

    /**
     * 2.4.13：HTTP 状态码是否计入「整站不可达」退避。
     *
     * 4xx 是单张图的问题（图被删、防盗链 403/418、路径错 404），5xx 是上游或反代
     * 的瞬时抖动（502/503/504）——都只进诊断记录，不把整个域名拉黑。旧逻辑把
     * 反代偶发 502 计入退避，4 次后整个反代 host 被跳过 2 分钟，所有图片一起挂掉。
     * 只有连接级异常（DNS 失败/连接被拒/超时/TLS 重置）才说明整站不可达。
     */
    @Suppress("UNUSED_PARAMETER")
    internal fun shouldBackoffOnHttpStatus(code: Int): Boolean = false

    /**
     * 2.4.13：请求异常是否计入域名退避。
     *
     * 调用方取消不算；反代模式下只有连接级异常（IOException 链）才说明反代不可达，
     * 其他异常只记诊断。直连源域名沿用原行为（非取消除外都计数）。
     */
    internal fun shouldBackoffOnException(e: Exception, proxied: Boolean): Boolean {
        if (isImageLoadCancellation(e)) return false
        return !proxied || isConnectionLevelFailure(e)
    }

    /** 异常链上是否包含连接级 IOException（UnknownHost / Connect / SocketTimeout / SSL / Socket 等）。 */
    internal fun isConnectionLevelFailure(e: Exception): Boolean {
        var t: Throwable? = e
        var depth = 0
        while (t != null && depth < 8) {
            if (t is java.io.IOException) return true
            t = t.cause
            depth++
        }
        return false
    }

    /** 该 host 是否处于「整站不可达」退避期（期间请求直接失败，不再发网络请求）。 */
    fun isImageHostDown(host: String): Boolean {
        if (!imageHostBackoffEnabled) return false
        val key = host.lowercase()
        val until = hostDownUntil[key] ?: return false
        if (now() < until) return true
        hostDownUntil.remove(key)
        hostFailStreak.remove(key)
        return false
    }

    private fun now(): Long = nowMsForTest?.invoke() ?: System.currentTimeMillis()

    /** 供单测/诊断：清空退避状态（不涉及网络）。 */
    internal fun resetImageHostBackoff() {
        hostDownUntil.clear()
        hostFailStreak.clear()
    }

    /** 供单测：模拟一次图片域名失败（走与拦截器相同的计数/退避路径，不发起网络）。 */
    internal fun noteImageHostFailureForTest(host: String) = noteImageHostFailure(host)

    /** 供单测：模拟一次图片域名成功（清除失败计数与退避）。 */
    internal fun noteImageHostSuccessForTest(host: String) = noteImageHostSuccess(host)


    /** 供单测：通过为 false 时禁用「连续失败后退避」逻辑，不影响生产行为。 */
    @Volatile
    internal var imageHostBackoffEnabled: Boolean = true

    /** 供单测：按当前时间判断 host 是否在退避期（可注入时钟的等价实现走 [nowMsForTest]）。 */
    @Volatile
    internal var nowMsForTest: (() -> Long)? = null

    private fun noteImageHostSuccess(host: String) {
        val key = host.lowercase()
        hostFailStreak.remove(key)
        hostDownUntil.remove(key)
    }

    private fun noteImageHostFailure(host: String) {
        if (!imageHostBackoffEnabled) return
        val key = host.lowercase()
        val streak = (hostFailStreak[key] ?: 0) + 1
        hostFailStreak[key] = streak
        if (streak >= HOST_UNREACHABLE_THRESHOLD) {
            hostDownUntil[key] = now() + HOST_DOWN_BACKOFF_MS
            logW("图片域名连续 $streak 次失败，$HOST_DOWN_BACKOFF_MS ms 内跳过：$host")
        }
    }

    /** TMDB 官方图片前缀，重写时按它识别 */
    private const val IMAGE_PREFIX = "https://image.tmdb.org/t/p"

    /** 与 DoubanSource.headers 一致：豆瓣图片 CDN 对裸请求返回 418 */
    private const val BROWSER_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/120.0 Safari/537.36"

    /**
     * 图片 CDN 反代前缀，由 [com.eleventv.tv.ElevenApp] 在设置变化时同步。
     *
     * 放在网络层而不是「拼 URL 时替换」：媒体库里已经存了几百个完整的
     * image.tmdb.org URL（海报/背景/演员头像/季海报/剧照），在生成处替换
     * 意味着用户必须全库重刮才能生效。拦截器对所有请求统一重写，
     * 老数据、Coil 异步加载、诊断探测全部覆盖，清空设置即可回滚。
     */
    @Volatile
    var imageBaseUrl: String = ""
        set(value) {
            field = value.trim().trimEnd('/')
        }

    /**
     * Fanart 图片 CDN（`assets.fanart.tv`）反代前缀（2.4.6），由设置变化时同步。
     *
     * 背景：`assets.fanart.tv` 在国内常被 TLS 重置（TCP 可连、握手即断），Fanart 候选只能
     * 显示占位。把该域名的图片请求改写到用户自建/公共的反代地址即可拉通。
     * 前缀里必须包含 `assets.fanart.tv`（例如 `https://fanart.example.com/assets.fanart.tv`
     * 或 `https://wsrv.nl/?url=assets.fanart.tv`），因为 Fanart 返回的是绝对 URL，
     * 拦截器只替换域名部分：`prefix + 原 URL 去掉 "https://assets.fanart.tv"`。
     *
     * 注意：公共图片网关（wsrv.nl 等）只用于加载图片，刮削后的推库不会发往它们
     * （见 [ImageCacheSync.endpointFrom]）。
     */
    @Volatile
    var fanartImageBaseUrl: String = ""
        set(value) {
            field = value.trim().trimEnd('/')
        }

    /** Fanart 图片 CDN 前缀（拦截器改写用） */
    private const val FANART_IMAGE_HOST = "assets.fanart.tv"

    /**
     * 把 `https://assets.fanart.tv/xxx` 改写到 Fanart 反代前缀（2.4.6 纯函数，可单测）。
     *
     * 前缀约定：`前缀里带原域名`。改写结果 = 前缀 + 原 URL 去掉 `https://assets.fanart.tv`。
     * 例：
     * - 前缀 `https://fanart.example.com/assets.fanart.tv` + `/fanart/x.jpg`
     *   → `https://fanart.example.com/assets.fanart.tv/fanart/x.jpg`
     * - 前缀 `https://wsrv.nl/?url=assets.fanart.tv` + `/fanart/x.jpg`
     *   → `https://wsrv.nl/?url=assets.fanart.tv/fanart/x.jpg`（wsrv 的 ?url= 形式）
     * 前缀为空、前缀不含 `assets.fanart.tv`（无法确定怎么拼）、或改写后不是合法 URL → null
     * （调用方保留原请求直连，绝不拼出一个坏地址把图弄挂）。
     */
    internal fun rewriteFanartImageUrl(url: String, fanartBase: String): String? {
        val base = fanartBase.trim().trimEnd('/')
        if (base.isEmpty()) return null
        val lowerBase = base.lowercase()
        if (!lowerBase.contains(FANART_IMAGE_HOST)) return null
        val prefix = "https://" + FANART_IMAGE_HOST
        val lowerUrl = url.lowercase()
        if (!lowerUrl.startsWith(prefix)) return null
        val path = url.substring(prefix.length).removePrefix("/")
        val candidate = base + "/" + path
        // 校验：能被 OkHttp 解析（非法地址不进入请求，避免崩溃）
        return runCatching { candidate.toHttpUrlOrNull() }.getOrNull()?.toString()
    }

    /** 与 1.7.6 完全一致的端点列表：注意 doh.pub 用 /resolve（JSON API 路径）。 */
    private val dohEndpoints = listOf(
        "https://dns.alidns.com/resolve",
        "https://doh.pub/resolve",
        "https://doh.360.cn/resolve",
    )

    /**
     * GFW DNS 注入使用的固定伪造 IP 段（多为 Facebook / Twitter / Dropbox 的地址）。
     *
     * 依据：1.7.6 DohDns 注释里记录的历史投毒样本（108.160.169.185、199.59.150.40、
     * 108.160.165.139）+ 本次实测（31.13.76.65、162.125.83.1、199.59.149.234、202.160.130.117）。
     * 正常 CDN IP 几乎不可能落进这些段，误判风险极低。
     */
    private val poisonRanges = listOf(
        "31.13.0.0/16",       // Facebook
        "66.220.144.0/20",    // Facebook
        "69.63.176.0/20",     // Facebook
        "69.171.224.0/19",    // Facebook
        "129.134.0.0/17",     // Facebook
        "157.240.0.0/16",     // Facebook
        "173.252.64.0/18",    // Facebook
        "179.60.192.0/22",    // Facebook
        "185.60.216.0/22",    // Facebook
        "204.15.20.0/22",     // Facebook
        "199.59.148.0/22",    // Twitter
        "104.244.40.0/21",    // Twitter
        "192.133.76.0/22",    // Twitter
        "209.237.192.0/19",   // Twitter
        "162.125.0.0/16",     // Dropbox
        "108.160.160.0/20",   // Dropbox
    ).map { cidr ->
        val (addr, prefix) = cidr.split('/')
        val base = InetAddress.getByName(addr).address
        Triple(base, prefix.toInt(), cidr)
    }

    /** 判断某 IP 是否落在已知伪造段内。 */
    private fun isPoisoned(ip: InetAddress): Boolean {
        val bytes = ip.address
        // 投毒样本目前只有 IPv4 段；IPv6 应答一律放行。
        // 这不是「IPv6 一定干净」，而是没有可核验的实测样本前不做猜测。
        if (bytes.size != 4) return false
        for ((base, prefix, _) in poisonRanges) {
            var fullMatch = true
            val bits = prefix
            var i = 0
            while (i * 8 < bits) {
                val mask = if ((i + 1) * 8 <= bits) 0xFF else (0xFF shl (8 - bits % 8)) and 0xFF
                if ((bytes[i].toInt() and mask) != (base[i].toInt() and mask)) {
                    fullMatch = false
                    break
                }
                i++
            }
            if (fullMatch) return true
        }
        return false
    }

    private val cache = ConcurrentHashMap<String, Pair<List<InetAddress>, Long>>()
    private val failureUntil = ConcurrentHashMap<String, Long>()

    /** 查询 DoH 本身的客户端：固定走系统 DNS + 短超时，避免自我递归。 */
    private val dohClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(Dns.SYSTEM)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .build()
    }

    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private fun buildClient(): OkHttpClient =
        OkHttpClient.Builder()
            .dns(DohDns)
            // 图片层统一处理：见 [imageBaseUrl]。必须挂在网络拦截器之前的
            // 应用拦截器里，才能同时覆盖 Coil 的异步图片请求与诊断探测。
            .addInterceptor(Interceptor { chain ->
                val original = chain.request()
                val url = original.url.toString()
                var req = original

                // 豆瓣图片 CDN 会拦裸请求（418）：OkHttp 默认 UA 不是浏览器，
                // 也不带 Referer。补上这两个头，豆瓣海报才显示得出来。
                if (original.url.host.endsWith("doubanio.com")) {
                    req = req.newBuilder()
                        .header("User-Agent", BROWSER_UA)
                        .header("Referer", "https://movie.douban.com/")
                        .build()
                }

                // TMDB 图片 CDN 反代：SNI 阻断时换前缀，已入库的旧 URL 也生效。
                val base = imageBaseUrl
                if (base.isNotBlank() && url.startsWith(IMAGE_PREFIX)) {
                    req = runCatching {
                        req.newBuilder()
                            .url(base + url.removePrefix(IMAGE_PREFIX))
                            .build()
                    }.getOrElse {
                        // 前缀填错了也不能让整张图挂掉：退回原始请求
                        Log.w(TAG, "图片反代前缀无效，使用官方直连：$base")
                        req
                    }
                }
                // 2.4.6：Fanart 图片 CDN 反代（assets.fanart.tv 常被 TLS 重置）。
                // 只改写 https://assets.fanart.tv/... 开头的请求；前缀同样必须带原域名，
                // 这样 `https://wsrv.nl/?url=assets.fanart.tv` 这类公共图片网关也能直接用。
                if (req.url.host.equals(FANART_IMAGE_HOST, ignoreCase = true)) {
                    val fbase = fanartImageBaseUrl
                    if (fbase.isNotBlank()) {
                        val rewritten = rewriteFanartImageUrl(url, fbase)
                        if (rewritten != null) {
                            req = runCatching { req.newBuilder().url(rewritten).build() }.getOrElse {
                                Log.w(TAG, "Fanart 图片反代前缀无效，使用直连：$fbase")
                                req
                            }
                        }
                    }
                }
                // 2.4.5：图片/素材域名请求打一行可定位的诊断日志（成功/失败都记），
                // 出问题时 logcat 里能直接看到是哪个 host、哪类原因（SSL/超时/HTTP 状态）。
                val sourceHost = original.url.host.lowercase()
                val tracked = sourceHost in artworkHosts
                // 2.4.10：请求被改写到反代（host 变了）时，TV 只和反代通信；上游偶发 502 是
                // 单图问题，不能把整个源域名拉黑（否则一次抖动就全站图片 10 分钟不可用）。
                val proxied = !req.url.host.equals(sourceHost, ignoreCase = true)
                // 2.4.10 审查 P2-2：反代不可达（NAS 离线 / 域名解析失败）时必须快速失败，
                // 否则弹窗里每张候选图都要等满 15s 连接超时。退避按「实际连接的 host」建：
                // 未改写 = 源域名；改写到反代 = 反代 host，源域名与反代互不污染。
                val actualHost = req.url.host.lowercase()
                val backoffHost = if (proxied) actualHost else sourceHost
                // 2.4.5：该域名已判定「整站不可达」（连续失败后进入退避期）→ 直接失败，
                // 不发起网络请求：避免每次打开图片弹窗都按「每张候选 15 秒连接超时」再等一遍。
                if (tracked && isImageHostDown(backoffHost)) {
                    throw IOException("Host is down (backoff): $backoffHost")
                }
                val startedNs = if (tracked) System.nanoTime() else 0L
                try {
                    val resp = chain.proceed(req)
                    if (tracked) {
                        val costMs = (System.nanoTime() - startedNs) / 1_000_000L
                        if (resp.isSuccessful) {
                            clearImageHostFailure(sourceHost)
                            noteImageHostSuccess(sourceHost)
                            if (proxied) noteImageHostSuccess(actualHost)
                            lastImageSuccessAt = System.currentTimeMillis()
                        } else {
                            // 2.4.13：4xx/5xx 只记诊断，不触发整站退避（见 shouldBackoffOnHttpStatus）
                            recordImageHostFailure(sourceHost, "HTTP ${resp.code}")
                            if (shouldBackoffOnHttpStatus(resp.code)) noteImageHostFailure(backoffHost)
                            val via = if (proxied) " via=$actualHost" else ""
                            logW("图片加载失败 host=$sourceHost$via HTTP ${resp.code} (${costMs}ms) ${url.redact()}")
                        }
                    }
                    resp
                } catch (e: Exception) {
                    if (tracked && !isImageLoadCancellation(e)) {
                        val costMs = (System.nanoTime() - startedNs) / 1_000_000L
                        recordImageHostFailure(sourceHost, e.javaClass.simpleName + ": " + (e.message ?: ""))
                        // 2.4.13：反代模式只有连接级异常计入退避，其他异常只记诊断
                        if (shouldBackoffOnException(e, proxied)) noteImageHostFailure(backoffHost)
                        val via = if (proxied) " via=$actualHost" else ""
                        logW("图片加载失败 host=$sourceHost$via ${e.javaClass.simpleName}: ${e.message?.take(120)} (${costMs}ms) ${url.redact()}")
                    }
                    throw e
                }
            })
            // DoH 首次解析 + TLS + 弱网下 8s 连接超时经常不够
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            // readTimeout 约束的是「两次 socket 读之间的间隙」，不是总时长：
            // 一个每 19 秒吐 1 个字节的源永远不会触发它，resp.body?.string() 会无限等，
            // 于是直播页永久停在「刷新中…」、刷新按钮永久禁用（只能杀进程）。
            // callTimeout 从「整通请求」维度兜底，与逐次读超时互补。
            .callTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

    @Volatile
    private var _client: OkHttpClient? = null

    /** 业务客户端：TMDB / 豆瓣 / fanart / 海报都走它。 */
    val client: OkHttpClient
        get() = _client ?: synchronized(this) {
            _client ?: buildClient().also { _client = it }
        }

    /**
     * 可取消的 GET。
     *
     * 为什么不能用 `execute()`：它是阻塞调用，协程取消**中断不了**它。直播页切栏目时
     * `refreshJob.cancel()` 之后，被取消的请求仍会把 IO 线程占满 `connect 15s + read 20s`，
     * 来回切几次就积压多条僵尸请求，且 world 源那 2MB 响应体照样被完整读完。
     *
     * `enqueue` + [suspendCancellableCoroutine] 把回调式 HTTP 桥接成可取消的挂起函数：
     * 取消时立刻 `call.cancel()` 断开 socket，[withContext] 得以在当前挂起点抛
     * `CancellationException` 退出。
     */
    private suspend fun executeCancellable(
        request: Request,
        on: OkHttpClient = client,
    ): Response =
        suspendCancellableCoroutine { cont ->
            val call = on.newCall(request)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    // 取消后到达的响应直接关掉，否则 body 会泄漏一条连接
                    if (cont.isActive) cont.resume(response) else runCatching { response.close() }
                }
            })
        }

    /** 按需切换总超时：共享连接池与拦截器，仅换 callTimeout；与默认一致时直接返回共享 client。 */
    private fun clientWithTimeout(timeoutMs: Long): OkHttpClient =
        if (timeoutMs == DEFAULT_CALL_TIMEOUT_MS) {
            client
        } else {
            client.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
        }

    /** Log 在 JVM 单测里是未实现的桩（直接调用会抛）：记日志失败不能盖掉真正的网络异常 */
    private fun logW(msg: String) {
        runCatching { Log.w(TAG, msg) }
    }

    /**
     * 有界读取响应体：超过 [maxBytes] 返回 null。
     *
     * 以前直接 `body.string()`，一个超大响应（EPG / 用户填的野源 / 被劫持的链接）能把
     * 2GB 内存的电视直接 OOM（审查 P1-10）。先看 Content-Length 快速拒绝，再按
     * `maxBytes + 1` 探测真实长度——别信服务端一定给正确的长度。
     */
    private fun readBoundedText(body: ResponseBody, maxBytes: Long = MAX_BODY_BYTES): String? {
        val declared = body.contentLength()
        if (declared > maxBytes) return null
        val source = body.source()
        source.request(maxBytes + 1)
        if (source.buffer.size > maxBytes) return null
        val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        return source.buffer.readString(charset)
    }

    /**
     * 发起 GET，返回 `状态码 to 响应体`；异常时状态码为 0（供凭证轮换与网络诊断区分失败类型）。
     *
     * URL 校验必须在 try 之内：`Request.Builder().url()` 对非法地址抛 IllegalArgumentException，
     * 放到外面的话用户在设置页填错一个地址就能把调用方协程直接崩掉（审查 P0-3）。
     */
    suspend fun getWithStatus(
        url: String,
        headers: Map<String, String> = emptyMap(),
    ): Pair<Int, String?> = withContext(Dispatchers.IO) {
        try {
            val builder = Request.Builder().url(url).get()
            headers.forEach { (k, v) -> builder.header(k, v) }
            executeCancellable(builder.build()).use { resp ->
                val body = resp.body ?: return@use resp.code to null
                val text = readBoundedText(body)
                if (text == null) {
                    logW("响应体超过 ${MAX_BODY_BYTES} 字节上限，已放弃：${url.redact()}")
                    0 to null
                } else {
                    resp.code to text
                }
            }
        } catch (e: CancellationException) {
            // 取消必须继续上抛：吞掉会让外层以为「请求失败了」，继续走回落缓存的逻辑
            throw e
        } catch (e: Exception) {
            logW("请求失败 ${url.redact()}：${e.message}")
            0 to null
        }
    }

    /**
     * 发起 POST（JSON 请求体），返回 `状态码 to 响应体`；异常时状态码为 0。
     *
     * 与 [getWithStatus] 同一套可取消执行、有界读取与日志脱敏；Bangumi 的搜索接口只收
     * POST JSON（v0 `/search/subjects`），GET 带关键词会 404。
     */
    suspend fun postWithStatus(
        url: String,
        jsonBody: String,
        headers: Map<String, String> = emptyMap(),
    ): Pair<Int, String?> = withContext(Dispatchers.IO) {
        try {
            val body = jsonBody.toRequestBody("application/json; charset=utf-8".toMediaType())
            val builder = Request.Builder().url(url).post(body)
            headers.forEach { (k, v) -> builder.header(k, v) }
            executeCancellable(builder.build()).use { resp ->
                val respBody = resp.body ?: return@use resp.code to null
                val text = readBoundedText(respBody)
                if (text == null) {
                    logW("响应体超过 ${MAX_BODY_BYTES} 字节上限，已放弃：${url.redact()}")
                    0 to null
                } else {
                    resp.code to text
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logW("请求失败 ${url.redact()}：${e.message}")
            0 to null
        }
    }

    /** 一次 GET 的响应元信息：状态码 + 条件请求要用的缓存校验头 + 响应体。 */
    data class ResponseMeta(
        val code: Int,
        /** 响应头 ETag，没有则 null */
        val etag: String? = null,
        /** 响应头 Last-Modified，没有则 null */
        val lastModified: String? = null,
        /** 仅 2xx 时有值；304 与失败都是 null */
        val body: String? = null,
    )

    /**
     * 发起 GET 并带回缓存校验头（直播源 M3U 的 304 条件请求用）。
     *
     * 与 [getWithStatus] 的区别：那里只要状态码与体，这里额外取出
     * ETag / Last-Modified——下次请求带着 If-None-Match / If-Modified-Since，
     * 服务端没变就回 304，省掉重复下载与重复解析。
     *
     * @param callTimeoutMs 整通请求的总超时；大文件（如 M3U）可传更长
     */
    suspend fun getWithMeta(
        url: String,
        headers: Map<String, String> = emptyMap(),
        callTimeoutMs: Long = DEFAULT_CALL_TIMEOUT_MS,
    ): ResponseMeta = withContext(Dispatchers.IO) {
        try {
            val builder = Request.Builder().url(url).get()
            headers.forEach { (k, v) -> builder.header(k, v) }
            executeCancellable(builder.build(), clientWithTimeout(callTimeoutMs)).use { resp ->
                val body = resp.body
                val text = if (resp.code in 200..299 && body != null) readBoundedText(body) else null
                if (resp.code in 200..299 && body != null && text == null) {
                    logW("响应体超过 ${MAX_BODY_BYTES} 字节上限，已放弃：${url.redact()}")
                    return@use ResponseMeta(code = 0)
                }
                ResponseMeta(
                    code = resp.code,
                    etag = resp.header("ETag")?.removeSurrounding("\""),
                    lastModified = resp.header("Last-Modified"),
                    body = text,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logW("请求失败 ${url.redact()}：${e.message}")
            ResponseMeta(code = 0)
        }
    }

    /** 流式解析的响应元信息：[value] 仅 2xx 且解析成功时有值。 */
    data class ParsedMeta<T>(
        val code: Int,
        val etag: String? = null,
        val lastModified: String? = null,
        val value: T? = null,
    )

    /**
     * 流式 GET：2xx 时把响应体交给 [parse] 边读边解析，整份 body 不进内存（EPG 用）。
     *
     * 与 [getWithMeta] 的区别：那个把响应体整份读成 String，XMLTV 动辄几十上百 MB，
     * 2GB 内存的电视扛不住，而且 60 秒总超时在大文件上必然失败（审查 P0-4）。
     * 这里按 [maxBytes] 硬限（超出即判失败，不会返回半截解析结果）、总超时默认 10 分钟。
     * 解析抛异常 / 超过上限一律返回 code = 0，调用方按「拉取失败」回落缓存。
     */
    suspend fun <T> getWithMetaParsed(
        url: String,
        headers: Map<String, String> = emptyMap(),
        callTimeoutMs: Long = EPG_CALL_TIMEOUT_MS,
        maxBytes: Long = MAX_STREAM_BYTES,
        parse: (Reader) -> T,
    ): ParsedMeta<T> = withContext(Dispatchers.IO) {
        try {
            val builder = Request.Builder().url(url).get()
            headers.forEach { (k, v) -> builder.header(k, v) }
            executeCancellable(builder.build(), clientWithTimeout(callTimeoutMs)).use { resp ->
                val etag = resp.header("ETag")?.removeSurrounding("\"")
                val lastModified = resp.header("Last-Modified")
                if (resp.code !in 200..299) return@use ParsedMeta(resp.code, etag, lastModified)
                val body = resp.body ?: return@use ParsedMeta<T>(0)
                if (body.contentLength() > maxBytes) {
                    logW("响应体超过 $maxBytes 字节上限，已放弃：${url.redact()}")
                    return@use ParsedMeta<T>(0)
                }
                val bounded = BoundedInputStream(body.byteStream(), maxBytes)
                val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                val value = InputStreamReader(bounded, charset).use { reader -> parse(reader) }
                if (bounded.overflowed) {
                    logW("响应体超过 $maxBytes 字节上限，已放弃：${url.redact()}")
                    ParsedMeta<T>(0)
                } else {
                    ParsedMeta(resp.code, etag, lastModified, value)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logW("请求失败 ${url.redact()}：${e.message}")
            ParsedMeta<T>(0)
        }
    }

    /** 超过上限就置 [overflowed] 并抛 IOException 打断解析；由调用方事后检查 [overflowed] 丢弃半截结果。 */
    private class BoundedInputStream(
        private val input: InputStream,
        private val maxBytes: Long,
    ) : InputStream() {
        var overflowed: Boolean = false
            private set
        private var count = 0L

        override fun read(): Int {
            val b = input.read()
            if (b >= 0 && ++count > maxBytes) fail()
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = input.read(b, off, len)
            if (n > 0) {
                count += n
                if (count > maxBytes) fail()
            }
            return n
        }

        private fun fail(): Nothing {
            overflowed = true
            throw IOException("响应体超过 $maxBytes 字节上限")
        }

        override fun close() = input.close()
    }

    /** 发起 GET，返回响应体；非 2xx 返回 null 并记日志（刮削是尽力而为，不该抛到 UI）。 */
    suspend fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
    ): String? {
        val (code, body) = getWithStatus(url, headers)
        if (code in 200..299) return body
        if (code != 0) Log.w(TAG, "HTTP $code ${url.redact()}")
        return null
    }

    suspend fun getJson(url: String, headers: Map<String, String> = emptyMap()): JsonElement? =
        get(url, headers)?.let { body ->
            runCatching { json.parseToJsonElement(body) }.getOrNull()
        }

    // ---- 取值小工具：刮削接口字段高度可选，用 JsonElement 手取比定义上百个 data class 稳 ----

    /**
     * 打日志前把凭证抹掉。
     *
     * `tmdbGet` 把 `api_key` 拼在 URL 上，直接打印等于把凭证写进 logcat——部分电视会
     * 持久化日志，截图求助时也会一起泄露。这里只保留「路径 + 参数名」。
     */
    private fun String.redact(): String = REDACT.replace(this) { m ->
        m.groupValues[1] + "***"
    }

    private val REDACT = Regex("""(api_key=|Authorization[=: ]\s*Bearer\s+)([^&\s]+)""", RegexOption.IGNORE_CASE)

    /** 供网络诊断用：返回某域名经 DoH/系统 DNS 解析出的首个 IP，失败返回 null。 */
    fun resolveHost(host: String): String? =
        runCatching { DohDns.lookup(host).firstOrNull()?.hostAddress }.getOrNull()

    fun JsonElement?.obj(): JsonObject? = runCatching { this?.jsonObject }.getOrNull()

    fun JsonElement?.arr(): JsonArray? = runCatching { this?.jsonArray }.getOrNull()

    fun JsonObject?.str(key: String): String? =
        runCatching { this?.get(key)?.jsonPrimitive?.content }.getOrNull()
            ?.takeIf { it.isNotBlank() && it != "null" }

    fun JsonObject?.int(key: String): Int? =
        runCatching { this?.get(key)?.jsonPrimitive?.intOrNull }.getOrNull()

    fun JsonObject?.dbl(key: String): Double? =
        runCatching { this?.get(key)?.jsonPrimitive?.doubleOrNull }.getOrNull()

    fun JsonObject?.bool(key: String): Boolean? =
        runCatching { this?.get(key)?.jsonPrimitive?.content?.toBooleanStrictOrNull() }.getOrNull()

    fun JsonObject?.obj(key: String): JsonObject? = this?.get(key).obj()

    fun JsonObject?.arr(key: String): JsonArray? = this?.get(key).arr()

    private const val TAG = "ElevenTV"

    /** 带缓存、熔断与投毒识别的 DoH 解析器（骨架沿用 1.7.6 DohDns） */
    private object DohDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val host = hostname.lowercase()
            if (host !in dohHosts) return Dns.SYSTEM.lookup(hostname)

            // 缓存命中优先于熔断是刻意的：只要手里还有一份刚验证过的干净应答，
            // 就该继续用它，不该因为「上一次查询失败」把有效结果也丢掉。
            // 熔断只拦「发起新的 DoH 查询」这一步。
            cache[host]?.let { (addresses, expireAt) ->
                if (System.currentTimeMillis() < expireAt) return addresses
            }

            // 熔断期内不再尝试 DoH：上次已证明它此刻不可用，直接走系统 DNS
            val now = System.currentTimeMillis()
            if ((failureUntil[host] ?: 0L) > now) return Dns.SYSTEM.lookup(hostname)

            // 按序试端点，但**首个应答不再无条件采信**：含伪造 IP 的应答整批丢弃，
            // 换下一个端点。全部端点都被污染时回落系统 DNS（行为退化为 1.7.6）。
            for (endpoint in dohEndpoints) {
                val answers = queryEndpoint(endpoint, host)
                val clean = answers.filter { !isPoisoned(it) }
                if (answers.isNotEmpty() && clean.size < answers.size) {
                    Log.w(
                        TAG,
                        "DoH 应答含伪造 IP（$endpoint）：$host → " +
                            answers.filter { isPoisoned(it) }.joinToString { it.hostAddress ?: "?" } +
                            "，已剔除",
                    )
                }
                if (clean.isNotEmpty()) {
                    cache[host] = clean to (now + CACHE_MS)
                    failureUntil.remove(host)
                    Log.i(
                        TAG,
                        "DoH 解析 $host → ${clean.joinToString { it.hostAddress ?: "?" }} ($endpoint)",
                    )
                    return clean
                }
            }

            failureUntil[host] = now + BACKOFF_MS
            Log.w(TAG, "DoH 全部端点失败或被污染，60 秒内改用系统 DNS：$host")
            return Dns.SYSTEM.lookup(hostname)
        }

        private fun queryEndpoint(endpoint: String, host: String): List<InetAddress> = runCatching {
            val request = Request.Builder()
                .url("$endpoint?name=$host&type=A")
                .header("Accept", "application/dns-json")
                .build()
            dohClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList<InetAddress>()
                parseAnswers(resp.body?.string().orEmpty())
            }
        }.getOrElse { emptyList() }

        private fun parseAnswers(body: String): List<InetAddress> {
            val root = runCatching { json.parseToJsonElement(body) }.getOrNull()?.obj() ?: return emptyList()
            return root.arr("Answer").orEmpty().mapNotNull { item ->
                val o = item.obj() ?: return@mapNotNull null
                // 只取 A 记录（type 1）；CNAME 由服务端顺带给出最终 A 记录，无需再追
                if (o.int("type") != 1) return@mapNotNull null
                o.str("data")?.let { ip -> runCatching { InetAddress.getByName(ip) }.getOrNull() }
            }.distinctBy { it.hostAddress }
        }

        private const val CACHE_MS = 10 * 60 * 1000L
        private const val BACKOFF_MS = 60_000L
    }
}
