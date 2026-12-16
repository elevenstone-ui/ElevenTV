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
                chain.proceed(req)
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
