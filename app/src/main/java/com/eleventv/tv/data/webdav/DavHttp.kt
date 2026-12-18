package com.eleventv.tv.data.webdav

import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLHandshakeException

/** 一次 HTTP 响应。头名统一小写，避免 `Content-Length` / `content-length` 两种写法各查一遍 */
internal class DavResponse(
    val code: Int,
    val headers: Map<String, String>,
    val body: ByteArray,
)

/**
 * WebDAV 的 PROPFIND 传输层。
 *
 * ## 为什么换成 OkHttp
 *
 * 旧实现在裸 Socket 上一次连接一个请求 + `Connection: close`。扫描目录树时每个目录
 * 都要重新 TCP 握手（HTTPS 还各做一次 TLS 握手），几百个目录就是几百次串行 RTT，
 * 这是 WebDAV 扫描慢的主因。旧文件注释里「本项目缓存里没有 OkHttp，手写更划算」的前提
 * 并不成立：`app/build.gradle.kts` 已声明 `implementation(libs.okhttp)`，
 * `data/scrape/Http.kt` 也一直在用它。此处复用项目已有依赖，不新增任何依赖或技术栈。
 *
 * ## 对外契约保持不变
 *
 * - [exchange] 的签名、[DavResponse] 结构、响应头名小写约定原样保留；
 * - 关闭自动重定向与自动重试：跳转仍由 [WebDavStorage.request] 按 Location 自己跟，
 *   重试仍由 [WebDavStorage.list] 按 `retryable` 判定，避免双层重试改变行为；
 * - 显式 `Accept-Encoding: identity`：旧实现不发该头，服务器按未压缩返回；
 *   不关掉 OkHttp 的自动 gzip 会让响应体语义悄悄变化；
 * - 把 OkHttp 包在 cause 链里的具体 IO 异常解包后原样抛出，
 *   保证 [WebDavStorage.request] 里那串按异常类型区分的排障文案继续命中。
 *
 * 顺带去掉了逐字节 `readLine`、chunked / EOF 三套手写解析与它们的中间拷贝。
 */
internal object DavHttp {

    /** 单次响应体上限。几千集的目录 PROPFIND 也就几 MB，16MB 足够且不至于在低端盒子 OOM */
    private const val MAX_BODY_BYTES = 16 * 1024 * 1024

    private val connectionPool = ConnectionPool()

    private val baseClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(connectionPool)
        .followRedirects(false)
        .followSslRedirects(false)
        /*
         * 打开 OkHttp 自带的连接失败重试（默认就是 true，这里显式写出来）。
         *
         * 2.1.91 的电视实测：334 个目录 **每个**都在第一次 PROPFIND 时报
         * `unexpected end of stream`，靠 WebDavStorage 的 200ms 退避重试才成功——
         * 也就是每次扫描的请求数翻倍、还多付 334 次 200ms。
         *
         * 成因是连接池里那条连接的对方已经关了（Apache 的 KeepAlive），OkHttp 复用时
         * 才在半路发现。以前设成 false 是想避免非幂等请求被重发，但这里只有 PROPFIND
         * 和一次读接口的 GET，两者都幂等，交给 OkHttp 在新连接上重试一次即可；
         * 它同时会把这根坏连接从池里摘掉，下一请求就不会再撞。
         */
        .retryOnConnectionFailure(true)
        .build()

    private val xmlMediaType = "application/xml; charset=utf-8".toMediaType()

    /**
     * 按指纹缓存的 TLS 客户端。
     *
     * 每台服务器有自己的 pin；同一 pin 的重复请求必须复用同一个客户端，否则每次
     * `PROPFIND` 都重新建 `SSLContext`/连接池，扫描目录树时会退回到「每目录重握手」。
     * 2.2.35（M3）：`getOrPut` 换成 `computeIfAbsent`，并发下同一 pin 只构建一次。
     */
    private val tlsClients = java.util.concurrent.ConcurrentHashMap<String, OkHttpClient>()

    /**
     * 请求客户端缓存键（2.2.35 / M3）：归一化后的证书指纹 + 这通请求要用的两个超时。
     * `pin == null` 表示只信系统 CA（[baseClient]）。
     */
    private data class ClientKey(
        val pin: String?,
        val connectTimeoutMs: Int,
        val readTimeoutMs: Int,
    )

    /**
     * 按 (指纹, connect/read 超时) 缓存的客户端。
     *
     * 2.2.35（M3）：原来 [exchange] / [playbackClient] 每次都 `newBuilder().build()` 一个
     * 新 `OkHttpClient`。虽然共享连接池与 Dispatcher，但每次仍要复制整套配置、拦截器链
     * 与超时调度引用；项目里超时组合只有少数几组固定值（扫描 10s/30s、播放 15s/30s 等），
     * 按值缓存后每组只构建一次。
     *
     * 两张表分开：exchange 关闭重定向并带总超时 callTimeout；播放链路跟随同协议重定向、
     * 不设总超时（长连接流式读），规则不同不能混用同一个实例。
     */
    private val exchangeClients =
        java.util.concurrent.ConcurrentHashMap<ClientKey, OkHttpClient>()
    private val playbackClients =
        java.util.concurrent.ConcurrentHashMap<ClientKey, OkHttpClient>()

    private fun normalizedPin(tlsFingerprint: String?): String? =
        tlsFingerprint?.let { SslTrust.normalizeFingerprint(it) }

    private fun tlsBaseClient(tlsFingerprint: String?): OkHttpClient {
        val pin = normalizedPin(tlsFingerprint) ?: return baseClient
        return tlsClients.computeIfAbsent(pin) {
            val tls = SslTrust.tlsConfig(setOf(pin))
            baseClient.newBuilder()
                .sslSocketFactory(tls.socketFactory, tls.trustManager)
                .hostnameVerifier(tls.hostnameVerifier)
                .build()
        }
    }

    /**
     * [exchange] / [exchangeStream] 用的客户端：关闭自动重定向、带总超时兜底。
     *
     * readTimeout 只管「两次读之间的间隙」，不约束整通请求的总时长：NAS 以极慢速度
     * 吐 PROPFIND 响应时它会一直续命，扫描/播放就挂死在这一步。这里按调用方给的
     * 超时兜住总时长——正常目录远到不了这个上限，只在「假活」时才触发。
     *
     * 2.2.9：从 `connect + read*4` 收到 `connect + read`。原来的 4 倍余量在
     * WebDavStorage 的 10s/30s 下等于 **130 秒**：一个假活目录就能把整次扫描按住
     * 两分多钟，`list()` 失败还会再重试一次；用户点「停止扫描」后，被取消的协程
     * 也要等当前请求自己跑完才退出。40 秒仍然给慢 NAS 留了充分余量
     * （正常局域网 PROPFIND 是几十到几百毫秒），超出这个量级基本就是假活。
     */
    internal fun exchangeClient(
        tlsFingerprint: String?,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): OkHttpClient {
        val key = ClientKey(normalizedPin(tlsFingerprint), connectTimeoutMs, readTimeoutMs)
        return exchangeClients.computeIfAbsent(key) {
            tlsBaseClient(tlsFingerprint).newBuilder()
                .connectTimeout(connectTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .readTimeout(readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .callTimeout(
                    connectTimeoutMs.toLong() + readTimeoutMs.toLong(),
                    TimeUnit.MILLISECONDS,
                )
                .build()
        }
    }

    /** 仅单测观测：两张客户端缓存当前条目数，用于断言同参数复用、不同超时各建一份 */
    internal fun cachedClientCountForTest(): Int = exchangeClients.size + playbackClients.size

    /**
     * 播放链路用的 OkHttp 客户端（审查 2.2.27 P2）。
     *
     * 用法与 [exchange] 不同：Media3 播放器需要跟随同协议重定向、长连接读流、且超时/连接池
     * 复用规则与 PROPFIND 不同。这里从 [tlsBaseClient] 派生，**只使用该服务器自己的 pin**
     * 配置 TLS——不再把全部 NAS 指纹合并进 `HttpsURLConnection` 进程级默认值。
     * 同一 pin 的连接池仍共享；[baseClient] 关闭跨协议重定向，与 Media3 默认行为一致。
     * 2.2.35（M3）：按 (pin, connectTimeoutMs, readTimeoutMs) 缓存实例，不再每次请求重建。
     */
    internal fun playbackClient(
        tlsFingerprint: String?,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): OkHttpClient {
        val key = ClientKey(normalizedPin(tlsFingerprint), connectTimeoutMs, readTimeoutMs)
        return playbackClients.computeIfAbsent(key) {
            tlsBaseClient(tlsFingerprint).newBuilder()
                .followRedirects(true)
                .followSslRedirects(false)
                .connectTimeout(connectTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .readTimeout(readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .build()
        }
    }

    /**
     * 发一次 WebDAV 请求。
     *
     * ## 可取消（2.2.20）
     *
     * 2.2.9 起这里一直是阻塞的 `execute()`，协程取消**中断不了**在途请求：点「停止扫描」
     * 后最坏要等满 `connect + read`（40s，`list()` 再重试一次就是 80s）。
     *
     * 现在改为 `enqueue + CountDownLatch`：调用线程在 latch 上等；需要取消的调用方
     * （`Scanner` 的目录遍历 / NFO 读取）在外部套 `runInterruptible`，协程取消会打断
     * 等待线程 → 这里捕获 [InterruptedException]，立即 `call.cancel()` 让底层连接关闭，
     * 并抛 [InterruptedIOException] 尽快退出。方法签名仍是同步的，`RemoteStorage`
     * 接口与 `SmbPool.with` 的阻塞调用链一行不用改。
     *
     * 取消后晚到的响应在回调里直接 close，避免泄漏连接；正常路径仍原样返回
     * [DavResponse] 并保留 [unwrap] 的异常解包语义。
     */
    fun exchange(
        url: String,
        method: String,
        body: ByteArray?,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        /**
         * WebDAV 服务器显式信任的叶子证书 SHA-256 指纹（空 / null = 只信系统 CA）。
         *
         * 自签 HTTPS NAS 在系统校验那步就失败，必须在 TLS 层就放行，而不是像 OkHttp
         * 的 `CertificatePinner` 那样等系统校验通过之后再比对；见 [SslTrust]。
         * 只有与 WebDavStorage 同源的请求才会带非空值，普通 HTTP 调用保持默认客户端。
         */
        tlsFingerprint: String? = null,
    ): DavResponse {
        // 2.2.35（M3）：按 (pin, 超时) 复用缓存客户端（共享 ConnectionPool / Dispatcher），
        // 不再每次请求 newBuilder().build()；同一目录树里的连续请求仍复用已建立的连接。
        val client = exchangeClient(tlsFingerprint, connectTimeoutMs, readTimeoutMs)

        val builder = Request.Builder().url(url)
        for ((k, v) in headers) builder.header(k, v)
        if (!headers.keys.any { it.equals("Accept-Encoding", ignoreCase = true) }) {
            builder.header("Accept-Encoding", "identity")
        }
        builder.method(method, body?.toRequestBody(xmlMediaType))

        return try {
            executeInterruptible(client, builder.build()).use { resp ->
                val merged = mergeHeaders(resp)
                // 响应体读取必须**带边界**：以前是 `resp.body?.bytes()` 先整个读进内存、
                // 再判 `bytes.size > MAX_BODY_BYTES`——上限检查发生在分配完之后，
                // 服务器返回 200MB 的 PROPFIND 时低端盒子直接 OOM，
                // 而 MAX_BODY_BYTES 的注释恰恰写着「不至于在低端盒子 OOM」（P1-10）。
                val bytes = resp.body?.let { readBounded(it) } ?: ByteArray(0)
                DavResponse(resp.code, merged, bytes)
            }
        } catch (e: IOException) {
            throw unwrap(e)
        }
    }

    /**
     * 流式版本的 [exchange]（2.2.35 / M3）：响应体不先读进 ByteArray，而是以有界
     * [java.io.InputStream] 交给 [onBody] 边收边解析（PROPFIND 大目录不再整包 + 解析器
     * 两份占用）。
     *
     * 与 [exchange] 保持同一套语义：
     * - 同样走 `enqueue + latch`，等待阶段被中断（协程取消）立即 `call.cancel()`；
     * - 响应头同名逗号拼接、头名小写；未显式带 `Accept-Encoding` 时补 `identity`；
     * - 响应体受 [maxBodyBytes] 约束：`Content-Length` 超限在进回调前就抛错，未知长度
     *   （chunked）边读边计数，超过上限立刻抛错；线程被中断时下一次 read 抛
     *   [InterruptedIOException]，[onBody] 退出后流被关闭（未读完的连接不会回池）；
     * - [onBody] 正常返回或抛异常都会关闭响应；[IOException] 与网络异常一样先经
     *   [unwrap] 解包再抛出，保证调用方按异常类型分流的文案继续生效。
     *
     * 注意：调用方只能在 [onBody] 内消费响应体，回调返回后流与响应均已关闭。
     */
    fun <T> exchangeStream(
        url: String,
        method: String,
        body: ByteArray?,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        tlsFingerprint: String? = null,
        maxBodyBytes: Int = MAX_BODY_BYTES,
        onBody: (code: Int, headers: Map<String, String>, body: java.io.InputStream) -> T,
    ): T {
        val client = exchangeClient(tlsFingerprint, connectTimeoutMs, readTimeoutMs)
        val builder = Request.Builder().url(url)
        for ((k, v) in headers) builder.header(k, v)
        if (!headers.keys.any { it.equals("Accept-Encoding", ignoreCase = true) }) {
            builder.header("Accept-Encoding", "identity")
        }
        builder.method(method, body?.toRequestBody(xmlMediaType))
        return try {
            executeInterruptible(client, builder.build()).use { resp ->
                val merged = mergeHeaders(resp)
                val rawBody = resp.body
                val declared = rawBody?.contentLength() ?: 0L
                if (declared > maxBodyBytes) {
                    throw IOException(
                        "响应体过大：Content-Length $declared 超过上限 ${maxBodyBytes / 1024 / 1024}MB",
                    )
                }
                val stream: java.io.InputStream = if (rawBody == null) {
                    java.io.ByteArrayInputStream(ByteArray(0))
                } else {
                    BoundedInputStream(rawBody.byteStream(), maxBodyBytes)
                }
                stream.use { onBody(resp.code, merged, it) }
            }
        } catch (e: IOException) {
            throw unwrap(e)
        }
    }

    /** 响应头归一化：头名统一小写；同名头按规范逗号拼接（与旧实现 readHeaders 一致） */
    private fun mergeHeaders(resp: Response): Map<String, String> {
        val merged = LinkedHashMap<String, String>(resp.headers.size)
        for (i in 0 until resp.headers.size) {
            val name = resp.headers.name(i).lowercase()
            val value = resp.headers.value(i)
            merged[name] = merged[name]?.let { "$it, $value" } ?: value
        }
        return merged
    }

    /**
     * 流式响应的有界输入流（2.2.35 / M3）。
     *
     * 读到的字节总数超过 [maxBytes] 立即抛错；线程被中断（`runInterruptible` 取消协程）
     * 时在下一次 read 抛 [InterruptedIOException]，让解析尽快退出并关闭连接。
     */
    private class BoundedInputStream(
        private val source: java.io.InputStream,
        private val maxBytes: Int,
    ) : java.io.InputStream() {
        private var total = 0

        private fun counted(n: Int): Int {
            if (n > 0) {
                total += n
                if (total > maxBytes) {
                    throw IOException("响应体过大，超过 ${maxBytes / 1024 / 1024}MB")
                }
            }
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedIOException("WebDAV 请求已取消")
            }
            return n
        }

        override fun read(): Int {
            val b = source.read()
            if (b >= 0) counted(1)
            return b
        }

        override fun read(b: ByteArray): Int = counted(source.read(b))

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = source.read(b, off, len)
            if (n > 0) {
                total += n
                if (total > maxBytes) {
                    throw IOException("响应体过大，超过 ${maxBytes / 1024 / 1024}MB")
                }
            }
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedIOException("WebDAV 请求已取消")
            }
            return n
        }

        override fun skip(n: Long): Long = source.skip(n)

        override fun available(): Int = source.available()

        override fun close() = source.close()
    }

    /**
     * 异步发出、同步等待（可被线程中断取消）。
     *
     * 等待期间被中断（协程取消走 `runInterruptible` 打断线程）→ `call.cancel()` +
     * 抛 [InterruptedIOException]；取消与响应回调并发时靠 [delivered] 定归属：
     * 谁把 [delivered] 从 false 翻到 true 谁负责消费/关闭响应，另一方直接放弃。
     */
    private fun executeInterruptible(client: OkHttpClient, request: Request): Response {
        val call = client.newCall(request)
        val latch = CountDownLatch(1)
        val deliveredResponse = AtomicReference<Response?>(null)
        val failure = AtomicReference<IOException?>(null)
        val delivered = AtomicBoolean(false)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                failure.set(e)
                latch.countDown()
            }

            override fun onResponse(call: Call, response: Response) {
                deliveredResponse.set(response)
                if (!delivered.compareAndSet(false, true)) {
                    // 已取消 / 已被放弃：晚到的响应直接关掉，否则占住一条连接
                    deliveredResponse.getAndSet(null)?.let { runCatching { it.close() } }
                }
                latch.countDown()
            }
        })
        try {
            latch.await()
        } catch (e: InterruptedException) {
            call.cancel()
            // 无论回调有没有把响应塞进来都抢下所有权：getAndSet(null) 只有一方拿得到非空值，
            // 另一方（onResponse）会看到 delivered=true 并自行 close，不会重复关也不会漏关
            delivered.set(true)
            deliveredResponse.getAndSet(null)?.let { runCatching { it.close() } }
            Thread.currentThread().interrupt()
            throw InterruptedIOException("WebDAV 请求已取消")
        }
        deliveredResponse.get()?.let { return it }
        throw failure.get() ?: IOException("WebDAV 请求失败")
    }

    /**
     * 带上限读取响应体：先看 `Content-Length`，再按「缓冲里攒够多少」判定，
     * 全程不会因为服务端谎报/不报长度而无限吃内存。
     *
     * `source.request(n)` 的语义是「保证缓冲里有 n 字节，不够就去读」——它不会把整个响应
     * 读进来，也不会在不足 n 字节时抛异常（到 EOF 就返回 false）。所以：
     * - 能攒够 `MAX + 1` 字节 → 响应体确实超限，抛错；
     * - 攒不够 → 已经读到 EOF，缓冲里就是全部内容（且必然 ≤ MAX）。
     */
    private fun readBounded(body: okhttp3.ResponseBody): ByteArray {
        val declared = body.contentLength()
        if (declared > MAX_BODY_BYTES) {
            throw IOException(
                "响应体过大：Content-Length $declared 超过上限 ${MAX_BODY_BYTES / 1024 / 1024}MB",
            )
        }
        val source = body.source()
        // 有 Content-Length 时按声明大小精确分配一次并分块读满：不再像旧实现那样先让
        // Okio Buffer 攒满整段再 readByteArray() 复制一次，峰值内存减半。
        if (declared >= 0) {
            val out = ByteArray(declared.toInt())
            var offset = 0
            while (offset < out.size) {
                val n = source.read(out, offset, out.size - offset)
                if (n < 0) break
                offset += n
            }
            return if (offset == out.size) out else out.copyOf(offset)
        }
        // 长度未知（chunked）：边读边限长，超过上限立刻中断，不把整个响应攒进 Buffer
        val out = java.io.ByteArrayOutputStream(32 * 1024)
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = source.read(buf, 0, buf.size)
            if (n < 0) break
            total += n
            if (total > MAX_BODY_BYTES) {
                throw IOException("响应体过大，超过 ${MAX_BODY_BYTES / 1024 / 1024}MB")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /**
     * OkHttp 会把底层异常包在 cause 链里。调用方按
     * SSLHandshakeException / SocketTimeoutException / ConnectException / UnknownHostException
     * 分别给出排障文案，这里解包后原样抛出，保证那套文案继续生效。
     */
    private fun unwrap(e: IOException): IOException {
        var t: Throwable? = e.cause
        var depth = 0
        while (t != null && depth < 8) {
            if (t is SSLHandshakeException || t is SocketTimeoutException ||
                t is ConnectException || t is UnknownHostException
            ) {
                return t
            }
            t = t.cause
            depth++
        }
        return e
    }
}
