package com.eleventv.tv.data.webdav

import android.util.Base64
import android.util.Log
import android.util.Xml
import com.eleventv.tv.data.model.AppText
import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.model.TextId
import com.eleventv.tv.data.model.text
import com.eleventv.tv.data.storage.RemoteEntry
import com.eleventv.tv.data.storage.RemoteStorage
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** WebDAV 请求失败。区分「配置错了」与「网络抖了」：前者不该重试，后者值得再试一次 */
class DavException(
    message: String,
    cause: Throwable? = null,
    val retryable: Boolean = false,
    val notFound: Boolean = false,
    /**
     * 用户可见文案（[AppText]）。`message` 只留给日志：它短、技术向，
     * 不带「检查用户名与密码」这类给用户看的话。
     */
    val text: AppText? = null,
) : IOException(message, cause)

/** Basic 认证头；用户名为空表示匿名访问（不少 NAS 的 WebDAV 允许） */
fun SmbServer.davAuthHeader(): String? {
    if (username.isBlank()) return null
    val raw = "$username:$password".toByteArray(Charsets.UTF_8)
    return "Basic " + Base64.encodeToString(raw, Base64.NO_WRAP)
}

/** 播放端用：Media3 的 HttpDataSource 只需要这一组默认请求头 */
fun SmbServer.davRequestHeaders(): Map<String, String> =
    davAuthHeader()?.let { mapOf("Authorization" to it) } ?: emptyMap()

/**
 * 把「大小写写错的路径」修成服务器上真实存在的写法，修不出来返回 null。
 *
 * ## 为什么值得专门做一层
 *
 * WebDAV 的路径**区分大小写**，SMB **不区分**。用户在 Windows 上敲惯了
 * `\\nas\multimedia`，切到 WebDAV 时路径前缀自然还是小写，然后收到一个 404——
 * 和「这个共享根本不存在」一模一样的报错。而 SMB 那边一切正常，所以几乎没人
 * 会想到是大小写。这一层就是把「猜」变成「试」：原样不通就换大小写变体各试一次，
 * 哪个能列出目录就是它。
 *
 * 只修首段（共享名）与起始目录首段的**写法**，不改层级、不做模糊匹配；
 * 修完必须由调用方再用完整根目录列表验证一遍。
 */
fun SmbServer.davRepairCase(): SmbServer? {
    val base = basePath.trim('/')
    if (base.isBlank()) return null
    val first = base.substringBefore('/')
    if (first.isBlank()) return null

    val actual = probeShareCase(first) ?: return null
    var fixed = if (actual == first) this else copy(basePath = base.replaceFirst(first, actual))

    // 共享名通了，再看「起始目录」：列出真实子目录名，逐段纠正大小写
    val names = runCatching { WebDavStorage(fixed).use { it.list("") } }
        .getOrNull()
        ?.filter { it.isDirectory }
        ?.map { it.name }
        ?: return null

    val fixedRoots = roots.map { root ->
        val segs = root.path.split('/').filter { it.isNotBlank() }
        if (segs.isEmpty()) return@map root
        // 完全一致优先，其次是忽略大小写后唯一匹配的那个
        val real = names.firstOrNull { it == segs[0] }
            ?: names.firstOrNull { it.equals(segs[0], ignoreCase = true) }
            ?: return@map root
        if (real == segs[0]) root else root.copy(path = (listOf(real) + segs.drop(1)).joinToString("/"))
    }
    if (fixedRoots != roots) fixed = fixed.copy(mediaRoots = fixedRoots)

    return if (fixed == this) null else fixed
}

/** 依次试 `Media` / `media` / `MEDIA` 这类写法，返回第一个能列出目录的 */
private fun SmbServer.probeShareCase(wanted: String): String? {
    val candidates = listOf(
        wanted,
        wanted.lowercase(),
        wanted.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.lowercase() },
        wanted.uppercase(),
    ).distinct()
    for (candidate in candidates) {
        val reachable = runCatching {
            WebDavStorage(copy(basePath = candidate)).use { it.list("") }
        }.isSuccess
        if (reachable) return candidate
    }
    return null
}

/**
 * 404 的自诊断：把「到底哪一层错了」写进错误信息。
 *
 * 404 有四种完全不同的成因，只给一句「路径不存在」，用户只能反复改、反复试：
 *
 * 1. **共享名大小写不对**——WebDAV 的路径区分大小写，SMB 不区分。
 *    SMB 里 `\\nas\multimedia` 能进，WebDAV 里 `/multimedia` 未必存在（真名可能是 `Multimedia`）。
 *    这是从 SMB 切过来最容易踩的一个坑，而且报错完全一样。
 * 2. **共享没开 WebDAV 访问权**——威联通默认不勾，表现出来也是 404。
 * 3. **共享对，是「起始目录」写错了**——这种情况能列出真实子目录名，比任何文案都管用。
 * 4. 端口打到了别的东西上（那种一般是 405 或返回 HTML，走不到这里）。
 *
 * 只在「测试并保存」失败时调用，扫描路径上不做这些额外请求。
 */
fun SmbServer.davNotFoundHint(): AppText? {
    val base = basePath.trim('/')
    if (base.isBlank()) return null

    // 第一种：共享目录本身能列 → 错的只是「起始目录」。把真实子目录摊给用户
    val children = runCatching { WebDavStorage(this).use { it.list("") } }.getOrNull()
    if (children != null) {
        val dirs = children.filter { it.isDirectory }.map { it.name }.sorted()
        if (dirs.isEmpty()) return text(TextId.DAV_HINT_NO_SUBDIR, base)
        // 目录名用「列表连接符」拼（中文「、」/ 英文 ", "），不写死标点
        val head = AppText.Join(dirs.take(8).map { AppText.Raw(it) }, TextId.LIST_SEP)
        val shown = if (dirs.size > 8) {
            text(TextId.DAV_DIRS_MORE, head, dirs.size)
        } else {
            head
        }
        val wrong = roots.map { it.path }.filter { it.isNotBlank() && dirs.none { d -> d == it } }
        return if (wrong.isEmpty()) {
            text(TextId.DAV_HINT_DIRS_OK, base, shown)
        } else {
            text(
                TextId.DAV_HINT_DIRS_MISSING,
                base,
                AppText.Join(wrong.map { AppText.Raw(it) }, TextId.LIST_SEP),
                shown,
            )
        }
    }

    // 第二种：换大小写能通 → 就是名字写法的问题
    val first = base.substringBefore('/')
    val variants = listOf(
        first.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.lowercase() },
        first.lowercase(),
        first.uppercase(),
    ).distinct().filter { it != first }

    for (candidate in variants) {
        val probe = copy(basePath = base.replaceFirst(first, candidate))
        val ok = runCatching { WebDavStorage(probe).use { it.list("") } }.isSuccess
        if (ok) {
            return text(TextId.DAV_HINT_CASE, candidate)
        }
    }

    // 第三种：同名的都连不上 → 共享没开 WebDAV 访问权
    return text(TextId.DAV_HINT_QNAP, first)
}

/**
 * WebDAV 目录访问。
 *
 * ## 只需实现一件事：PROPFIND
 *
 * 播放不需要走这里——`DefaultHttpDataSource` 直接用 GET + Range 读文件，
 * 断线重连、跳转、`Content-Length` 处理全由 Media3 负责。这个类只服务于
 * 「扫描」和「选目录」两个动作，因此保持得足够薄。
 *
 * ## 为什么不用 PROPFIND 的 allprop
 *
 * `allprop` 会让服务器把所有属性都吐一遍（含 `supportedlock` 之类的长 XML），
 * 一部剧几千集时响应体积能到几 MB。只点名要四个属性。
 */
class WebDavStorage internal constructor(
    private val server: SmbServer,
    /**
     * 退避/熔断闸门：同一实例上的所有并发 `list()` 共用一份，Scanner 一次扫描创建一个
     * WebDavStorage，因此退避状态天然按「本次扫描 + 本服务器」隔离（2.2.32）。
     */
    private val gate: DavGate = DavGate(),
    /**
     * XML Pull 解析器工厂。默认走系统 `Xml.newPullParser()`；单测（JVM 上
     * `android.util.Xml` 是抛异常的桩）注入 kxml2 以覆盖流式 PROPFIND 解析闭环。
     */
    private val newXmlParser: () -> XmlPullParser = { Xml.newPullParser() },
) : RemoteStorage {

    constructor(server: SmbServer) : this(server, DavGate())

    override val label: String get() = server.baseUrl

    /**
     * 列目录（PROPFIND Depth:1）。
     *
     * 2.2.32：可重试失败（TLS 握手/连接/超时/5xx/断流）最多尝试 [MAX_ATTEMPTS] 次，
     * 两次尝试之间由共享 [gate] 做指数退避与熔断：NAS 过载期间请求会先等冷却窗口
     * 而不是瞬间把上百个目录判失败；明确的业务错误（401/403/404 等）不重试、
     * 同时视为「服务器可达」复位闸门。
     */
    override fun list(path: String): List<RemoteEntry> {
        val url = server.davUrl(path)
        var attempt = 0
        while (true) {
            // 退避/熔断/失败分类统一在 withGate 里处理；持续失败后的快速失败异常
            // 由 withGate 直接抛出（不可重试），不会进下面的重试分支
            try {
                return withGate { request(url, depth = 1) }
            } catch (e: DavException) {
                if (!e.retryable || attempt >= MAX_ATTEMPTS - 1) throw e
                attempt++
                runCatching { Log.w(TAG, "PROPFIND 重试（第 $attempt 次）：$url（${e.message?.take(80)}）") }
            } catch (e: IOException) {
                // 协程取消（runInterruptible 打断线程）不算 NAS 故障，不重试
                if (Thread.currentThread().isInterrupted) throw e
                if (attempt >= MAX_ATTEMPTS - 1) throw e
                attempt++
                runCatching { Log.w(TAG, "PROPFIND 重试（第 $attempt 次）：$url（${e.message?.take(80)}）") }
            }
        }
    }

    /**
     * 请求闸门包装：发请求前等退避/熔断冷却，按结果更新闸门状态。
     *
     * `list` / `read` / `write` 共用同一个 [gate]：目录列举与 NFO 读取（GET）在 NAS 过载时
     * 会一起暂停，避免一边退避一边还有成批 NFO 请求继续施压；NFO 读取失败不再无限重打。
     */
    private inline fun <T> withGate(block: () -> T): T {
        gate.awaitReadyBlocking()
        try {
            val result = block()
            gate.onSuccess()
            return result
        } catch (e: DavException) {
            if (Thread.currentThread().isInterrupted) {
                gate.onCancelled()
            } else if (e.retryable) {
                gate.onFailure(e.message ?: "DavException", e.text)
            } else {
                // 404/401/403 等明确响应：服务器可达，不带退避状态
                gate.onSuccess()
            }
            throw e
        } catch (e: IOException) {
            if (Thread.currentThread().isInterrupted) {
                gate.onCancelled()
            } else {
                gate.onFailure(e.message ?: "IOException", null)
            }
            throw e
        } catch (e: Throwable) {
            // P0-1：block() 抛出的未归类异常（XmlPullParserException / IllegalArgumentException 等）
            // 也必须更新闸门、归还探测位。否则熔断后的探测位会被永久占住，后续请求在
            // awaitReadyBlocking 的 50ms 轮询里无限自旋（扫描卡死）。先让闸门进入退避/复位，
            // 再把原异常原样上抛，不改变调用方看到的异常类型。
            if (Thread.currentThread().isInterrupted) {
                gate.onCancelled()
            } else {
                gate.onFailure(e.message ?: e.javaClass.simpleName, null)
            }
            throw e
        }
    }

    override fun read(path: String, maxBytes: Int): ByteArray = withGate {
        val url = server.davUrl(path)
        val response = call("GET", url, null, emptyMap())
        if (response.code !in 200..299) throw statusError("GET", response.code, url)
        if (response.body.size > maxBytes) {
            throw DavException(
                "GET body too large: ${response.body.size} > $maxBytes ${url.safeForLog()}",
                retryable = false,
                text = text(TextId.DAV_TOO_LARGE),
            )
        }
        response.body
    }

    override fun write(path: String, bytes: ByteArray) = withGate {
        val url = server.davUrl(path)
        val response = call(
            "PUT",
            url,
            bytes,
            mapOf("Content-Type" to "application/xml; charset=utf-8"),
        )
        if (response.code !in 200..299) throw statusError("PUT", response.code, url)
    }

    override fun close() = Unit

    /** GET / PUT 共用：带统一异常翻译与跳转跟随；返回原始响应，状态码由调用方判定 */
    private fun call(
        method: String,
        url: String,
        body: ByteArray?,
        extraHeaders: Map<String, String>,
        hop: Int = 0,
    ): DavResponse {
        val safeUrl = url.safeForLog()
        val headers = buildMap {
            put("User-Agent", USER_AGENT)
            server.davAuthHeader()?.let { put("Authorization", it) }
            putAll(extraHeaders)
        }
        val response = try {
            DavHttp.exchange(url, method, body, headers, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS, server.tlsFingerprint)
        } catch (e: DavException) {
            throw e
        } catch (e: javax.net.ssl.SSLHandshakeException) {
            // 打包自签证书的校验失败（证书/指纹/主机名不符）重试也没用，直接报错；
            // 其余 TLS 握手失败多是 NAS 过载/瞬时抖动，属可重试故障，交给退避重试
            throw DavException(
                "TLS handshake failed",
                e,
                retryable = !isCertificateError(e),
                text = text(TextId.DAV_SSL),
            )
        } catch (e: java.net.SocketTimeoutException) {
            throw DavException(
                "$method timeout ${READ_TIMEOUT_MS / 1000}s $safeUrl",
                e,
                retryable = true,
                text = text(TextId.DAV_TIMEOUT, READ_TIMEOUT_MS / 1000, safeUrl),
            )
        } catch (e: java.net.ConnectException) {
            throw DavException(
                "connect failed ${server.host}:${server.port}",
                e,
                retryable = true,
                text = text(TextId.DAV_CONNECT_FAILED, server.host, server.port),
            )
        } catch (e: java.net.UnknownHostException) {
            throw DavException(
                "DNS failed ${server.host}",
                e,
                text = text(TextId.DAV_DNS, server.host),
            )
        } catch (e: IOException) {
            throw DavException(
                "connection dropped: ${e.message} $safeUrl",
                e,
                retryable = true,
                text = text(TextId.DAV_INTERRUPTED, e.message ?: "", safeUrl),
            )
        }
        if (response.code in REDIRECTS && hop < 2) {
            val location = response.headers["location"]
            if (!location.isNullOrBlank()) {
                when (val next = DavRedirectPolicy.resolve(url, location)) {
                    is DavRedirectPolicy.Result.Follow ->
                        return call(method, next.url, body, extraHeaders, hop + 1)
                    is DavRedirectPolicy.Result.Unsafe -> throw unsafeRedirect(next.target)
                    DavRedirectPolicy.Result.Ignore -> Unit
                }
            }
        }
        return response
    }

    /** GET / PUT 非 2xx 时的报错：沿用 PROPFIND 那套按状态码分流的用户文案 */
    private fun statusError(method: String, code: Int, url: String): DavException {
        val safeUrl = url.safeForLog()
        return when (code) {
            303 -> DavException("$method 303 $safeUrl", text = text(TextId.DAV_303, safeUrl))
            401 -> DavException(
                "$method 401 $safeUrl",
                text = if (server.username.isBlank()) {
                    text(TextId.DAV_401_NO_USER, safeUrl)
                } else {
                    text(TextId.DAV_401, safeUrl)
                },
            )
            403 -> DavException(
                "$method 403 $safeUrl",
                text = if (server.basePath.isBlank()) {
                    text(TextId.DAV_403_ROOT)
                } else {
                    text(TextId.DAV_403_PATH, server.basePath)
                },
            )
            404 -> DavException(
                "$method 404 $safeUrl",
                notFound = true,
                text = text(TextId.DAV_404, text(TextId.DAV_PATH_HINT), safeUrl),
            )
            405 -> DavException("$method 405 $safeUrl", text = text(TextId.DAV_405, safeUrl))
            409 -> DavException("$method 409 $safeUrl", text = text(TextId.DAV_409, safeUrl))
            423 -> DavException("$method 423 $safeUrl", text = text(TextId.DAV_423, safeUrl))
            500, 502, 503, 504 -> DavException(
                "$method $code $safeUrl",
                retryable = true,
                text = text(TextId.DAV_5XX, code, safeUrl),
            )
            else -> {
                val desc = statusText(code)
                DavException(
                    "$method $code $safeUrl",
                    text = if (desc === AppText.None) {
                        text(TextId.DAV_OTHER_PLAIN, code, safeUrl)
                    } else {
                        text(TextId.DAV_OTHER, code, desc, safeUrl)
                    },
                )
            }
        }
    }

    // ---------------- HTTP ----------------

    /**
     * PROPFIND 一次请求：流式接收响应体并直接解析（2.2.35 / M3）。
     *
     * 旧实现由 [DavHttp.exchange] 把整份响应读进 `ByteArray` 再喂 `XmlPullParser`，
     * 大目录（几千集）会产生「整包字节 + 解析器缓冲」两份峰值；现在响应体经
     * [DavHttp.exchangeStream] 以 16MB 有界 InputStream 交给 [parse] 边收边解析。
     * 状态码分流、重定向跟随、重试分类与旧实现一致。
     */
    private fun request(url: String, depth: Int, hop: Int = 0): List<RemoteEntry> {
        // 所有报错文案统一用脱敏后的 URL，避免 query 里的 token 进 logcat / UI
        val safeUrl = url.safeForLog()
        val body = PROPFIND_BODY.toByteArray(Charsets.UTF_8)
        val headers = buildMap {
            put("Depth", depth.toString())
            put("Content-Type", "application/xml; charset=utf-8")
            put("Accept", "application/xml")
            put("User-Agent", USER_AGENT)
            server.davAuthHeader()?.let { put("Authorization", it) }
        }

        val outcome: PropfindOutcome = try {
            DavHttp.exchangeStream(
                url = url,
                method = "PROPFIND",
                body = body,
                headers = headers,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
                tlsFingerprint = server.tlsFingerprint,
            ) { code, respHeaders, stream ->
                // PROPFIND 不是 GET，Java 的自动跳转不会生效；补 `/` 或 http→https 的跳转得自己跟。
                // 判定顺序与旧实现一致：先看跳转，跟不了再按状态码分流。
                if (code in REDIRECTS && hop < 2) {
                    val location = respHeaders["location"]
                    if (!location.isNullOrBlank()) {
                        when (val next = DavRedirectPolicy.resolve(url, location)) {
                            is DavRedirectPolicy.Result.Follow ->
                                return@exchangeStream PropfindOutcome.Redirect(next.url)
                            is DavRedirectPolicy.Result.Unsafe -> throw unsafeRedirect(next.target)
                            DavRedirectPolicy.Result.Ignore -> Unit
                        }
                    }
                }
                checkPropfindStatus(code, url)
                PropfindOutcome.Entries(parse(stream, url))
            }
        } catch (e: DavException) {
            throw e
        } catch (e: javax.net.ssl.SSLHandshakeException) {
            throw DavException(
                "TLS handshake failed",
                e,
                retryable = !isCertificateError(e),
                text = text(TextId.DAV_SSL),
            )
        } catch (e: java.net.SocketTimeoutException) {
            throw DavException(
                "PROPFIND timeout ${READ_TIMEOUT_MS / 1000}s $safeUrl",
                e,
                retryable = true,
                text = text(TextId.DAV_TIMEOUT, READ_TIMEOUT_MS / 1000, safeUrl),
            )
        } catch (e: java.net.ConnectException) {
            throw DavException(
                "connect failed ${server.host}:${server.port}",
                e,
                retryable = true,
                text = text(TextId.DAV_CONNECT_FAILED, server.host, server.port),
            )
        } catch (e: java.net.UnknownHostException) {
            throw DavException(
                "DNS failed ${server.host}",
                e,
                text = text(TextId.DAV_DNS, server.host),
            )
        } catch (e: IOException) {
            // 服务器把连接掐了、或者返回了半截响应（含流式解析途中断流）。局域网抖动居多，值得重试
            throw DavException(
                "connection dropped: ${e.message} $safeUrl",
                e,
                retryable = true,
                text = text(TextId.DAV_INTERRUPTED, e.message ?: "", safeUrl),
            )
        }

        return when (outcome) {
            is PropfindOutcome.Redirect -> request(outcome.url, depth, hop + 1)
            is PropfindOutcome.Entries -> outcome.entries
        }
    }

    /** PROPFIND 流式请求的结果：要么跟随重定向，要么已经解析完条目 */
    private sealed interface PropfindOutcome {
        data class Redirect(val url: String) : PropfindOutcome
        data class Entries(val entries: List<RemoteEntry>) : PropfindOutcome
    }

    /**
     * PROPFIND 非 2xx 的报错分流（从旧 request() 原样搬出）。
     *
     * 报错必须带上真实请求的 URL：用户拿这一行直接粘到电脑浏览器里，
     * 就能把「App 参数错」和「NAS 没开 WebDAV / 端口不对」区分开，
     * 否则只能在电视上反复试，一次一条猜测。
     */
    private fun checkPropfindStatus(code: Int, url: String) {
        val safeUrl = url.safeForLog()
        when (code) {
            in 200..299 -> Unit
            // 303 语义要求改用 GET，不能继续用 PROPFIND 跟随；给明确提示而不是绕圈
            303 -> throw DavException(
                "PROPFIND 303 $safeUrl",
                text = text(TextId.DAV_303, safeUrl),
            )
            401 -> throw DavException(
                "PROPFIND 401 $safeUrl",
                text = if (server.username.isBlank()) {
                    text(TextId.DAV_401_NO_USER, safeUrl)
                } else {
                    text(TextId.DAV_401, safeUrl)
                },
            )
            403 -> throw DavException(
                "PROPFIND 403 $safeUrl",
                text = if (server.basePath.isBlank()) {
                    // 浏览器打开 `http://NAS:5005/` 看到 Forbidden 就是这个：服务是通的，
                    // 只是 NAS 一律不允许列出根目录。它不代表账号没权限。
                    text(TextId.DAV_403_ROOT)
                } else {
                    text(TextId.DAV_403_PATH, server.basePath)
                },
            )
            404 -> throw DavException(
                "PROPFIND 404 $safeUrl",
                notFound = true,
                text = text(TextId.DAV_404, text(TextId.DAV_PATH_HINT), safeUrl),
            )
            405 -> throw DavException(
                "PROPFIND 405 $safeUrl",
                text = text(TextId.DAV_405, safeUrl),
            )
            409 -> throw DavException(
                "PROPFIND 409 $safeUrl",
                text = text(TextId.DAV_409, safeUrl),
            )
            423 -> throw DavException(
                "PROPFIND 423 $safeUrl",
                text = text(TextId.DAV_423, safeUrl),
            )
            500, 502, 503, 504 -> throw DavException(
                "PROPFIND $code $safeUrl",
                retryable = true,
                text = text(TextId.DAV_5XX, code, safeUrl),
            )
            else -> {
                val desc = statusText(code)
                throw DavException(
                    "PROPFIND $code $safeUrl",
                    text = if (desc === AppText.None) {
                        text(TextId.DAV_OTHER_PLAIN, code, safeUrl)
                    } else {
                        text(TextId.DAV_OTHER, code, desc, safeUrl)
                    },
                )
            }
        }
    }

    /** 只给报错文案用的粗粒度状态描述，避免用户对着一个裸数字查文档 */
    private fun statusText(code: Int): AppText = when (code) {
        400 -> text(TextId.DAV_STATUS_400)
        405 -> text(TextId.DAV_STATUS_405)
        406 -> text(TextId.DAV_STATUS_406)
        408 -> text(TextId.DAV_STATUS_408)
        413 -> text(TextId.DAV_STATUS_413)
        414 -> text(TextId.DAV_STATUS_414)
        422 -> text(TextId.DAV_STATUS_422)
        429 -> text(TextId.DAV_STATUS_429)
        501 -> text(TextId.DAV_STATUS_501)
        507 -> text(TextId.DAV_STATUS_507)
        in 300..399 -> text(TextId.DAV_STATUS_REDIRECT)
        in 500..599 -> text(TextId.DAV_STATUS_SERVER_ERROR)
        else -> AppText.None
    }

    /**
     * TLS 异常是否属于证书/主机名校验失败（配置问题，重试无意义）：
     * OkHttp/JSSE 会把 [java.security.cert.CertificateException] 或
     * [javax.net.ssl.SSLPeerUnverifiedException] 包在握手异常的 cause 链里。
     */
    private fun isCertificateError(e: Throwable): Boolean {
        var t: Throwable? = e
        var depth = 0
        while (t != null && depth < 8) {
            if (t is java.security.cert.CertificateException ||
                t is javax.net.ssl.SSLPeerUnverifiedException
            ) {
                return true
            }
            t = t.cause
            depth++
        }
        return false
    }

    /** 报错文案用的 URL：保留 scheme/host/port/path，去掉可能含 token 的 query */
    private fun String.safeForLog(): String = runCatching {
        val u = URI(this)
        "${u.scheme}://${u.host}${if (u.port > 0) ":${u.port}" else ""}${u.rawPath.orEmpty()}"
    }.getOrDefault(substringBefore('?'))

    /** 不安全重定向统一报错：终止跟随，不把 Basic 凭据发给目标地址 */
    private fun unsafeRedirect(target: String): DavException {
        val safe = target.safeForLog()
        return DavException(
            "unsafe redirect blocked: $safe",
            text = text(TextId.DAV_REDIRECT_BLOCKED, safe),
        )
    }

    // ---------------- XML ----------------

    private fun parse(input: java.io.InputStream, requestUrl: String): List<RemoteEntry> {
        val selfPath = runCatching { URI(requestUrl).path.orEmpty().trimEnd('/') }.getOrDefault("")
        // href 编码形式未必与请求 URL 一致（绝对 URL / %20 vs 空格 / 末尾斜杠）。
        // 两种形态都比一次，避免把「目录自己」当成子项 —— 漏判会让 walk 一路递归到深度上限。
        val selfRawPath = runCatching { URI(requestUrl).rawPath.orEmpty().trimEnd('/') }.getOrDefault("")

        val out = ArrayList<RemoteEntry>()
        var href: String? = null
        var isDir = false
        var size = 0L
        var modified = 0L
        var created = 0L
        var inResponse = false

        // P0-1：畸形/截断的 PROPFIND 响应会让 XmlPullParser 抛 XmlPullParserException
        // （受检异常，不是 IOException）。不归类的话它会直接穿透 list() 与 withGate 的
        // 捕获分支；这里统一转成可重试的 DavException，由退避闸门与 list() 的重试接管。
        try {
            val parser = newXmlParser()
            // 开命名空间：各家 NAS 的前缀五花八门（`D:`、`d:`、`lp1:`、无前缀），
            // 关掉的话 `parser.name` 会带回前缀，逐个前缀去匹配是不可能的。
            // 打开后拿到的就是本地名（`resourcetype`）。
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            parser.setInput(input, null)

            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> when (parser.name.lowercase()) {
                        "response" -> {
                            inResponse = true
                            href = null
                            isDir = false
                            size = 0L
                            modified = 0L
                            created = 0L
                        }
                        "href" -> if (inResponse) href = parser.nextText().trim()
                        "collection" -> if (inResponse) isDir = true
                        "getcontentlength" -> if (inResponse) size = parser.nextText().trim().toLongOrNull() ?: 0L
                        "getlastmodified" -> if (inResponse) modified = parseHttpDate(parser.nextText().trim())
                        "creationdate" -> if (inResponse) created = parseIsoDate(parser.nextText().trim())
                    }
                    XmlPullParser.END_TAG -> if (parser.name.lowercase() == "response" && inResponse) {
                        inResponse = false
                        val link = href
                        if (link != null) {
                            val path = decodedPath(link, requestUrl)
                            // 第一项永远是目录自己（Depth:1 的语义），它不是「子项」
                            val normalized = path.trimEnd('/')
                            val linkRaw = runCatching { URI(link).rawPath.orEmpty().trimEnd('/') }
                                .getOrDefault("")
                            val isSelf = normalized == selfPath ||
                                (linkRaw.isNotEmpty() && linkRaw == selfRawPath)
                            val name = normalized.substringAfterLast('/')
                            if (!isSelf && name.isNotEmpty()) {
                                out += RemoteEntry(
                                    name = name,
                                    isDirectory = isDir || path.endsWith("/"),
                                    sizeBytes = size,
                                    modifiedAt = modified,
                                    createdAt = created,
                                )
                            }
                        }
                    }
                }
                event = parser.next()
            }
        } catch (e: XmlPullParserException) {
            throw DavException(
                "malformed PROPFIND XML: ${e.message} ${requestUrl.safeForLog()}",
                e,
                retryable = true,
                text = text(TextId.DAV_INTERRUPTED, e.message ?: "PROPFIND XML", requestUrl.safeForLog()),
            )
        }
        return out
    }

    /**
     * href → 解码后的路径。
     *
     * 服务器可能给三种形态：绝对 URL、绝对路径、相对名。统一成路径后再取末段当文件名。
     * 用 [URI.getPath] 而不是 `URLDecoder`：后者会把文件名里的 `+` 解码成空格，
     * `EP01+SP.mkv` 这类名字会直接对不上。
     */
    private fun decodedPath(href: String, requestUrl: String): String {
        val raw = runCatching { URI(href).path.orEmpty() }
            .getOrElse { runCatching { URLDecoder.decode(href, "UTF-8") }.getOrDefault(href) }
        return when {
            raw.isBlank() -> ""
            raw.startsWith("/") -> raw
            href.contains("://") -> raw
            else -> runCatching { URI(requestUrl).path.orEmpty().trimEnd('/') + "/" + raw }.getOrDefault(raw)
        }
    }

    /**
     * 解析 `getlastmodified`（RFC 1123 为主，另兼容两种常见变体）。
     *
     * 2.2.9：`SimpleDateFormat` 提到 [DATE_FORMATS] 里按线程复用。原来每个条目都新建
     * 3 个 `SimpleDateFormat`（外加 `TimeZone.getTimeZone` 查表），一个几千集的目录
     * 就是上万次对象创建；而 PROPFIND 的每个 `<response>` 都会走到这里。
     * `SimpleDateFormat` **不是线程安全的**，所以放 ThreadLocal 而不是 object 级常量。
     */
    private fun parseHttpDate(text: String): Long {
        if (text.isBlank()) return 0L
        // `ThreadLocal.get()` 是 Java 平台类型（可空），拿不到就当作「没有修改时间」：
        // 返回 0 只会让增量扫描判定「这层不可回放」，是安全方向
        val formats = DATE_FORMATS.get() ?: return 0L
        for (format in formats) {
            val value = runCatching { format.parse(text)?.time }.getOrNull()
            if (value != null) return value
        }
        return 0L
    }

    private fun parseIsoDate(text: String): Long {
        if (text.isBlank()) return 0L
        return runCatching { java.time.Instant.parse(text).toEpochMilli() }
            .getOrElse { parseHttpDate(text) }
    }

    private companion object {
        const val TAG = "ElevenTV"
        const val CONNECT_TIMEOUT_MS = 10_000
        const val READ_TIMEOUT_MS = 30_000
        const val USER_AGENT = "ElevenTV/2.1 (Android TV)"
        // 303 语义要求改用 GET，不能继续用 PROPFIND 跟随，故不列入自动跳转
        val REDIRECTS = setOf(301, 302, 307, 308)
        /** list() 的可重试失败最多尝试次数（含首次） */
        const val MAX_ATTEMPTS = 3

        val PROPFIND_BODY = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:">
              <d:prop>
                <d:resourcetype/>
                <d:getcontentlength/>
                <d:getlastmodified/>
                <d:creationdate/>
              </d:prop>
            </d:propfind>
        """.trimIndent()

        /**
         * [parseHttpDate] 用的三种日期格式，按线程各备一套。
         *
         * `SimpleDateFormat` 有内部可变状态，跨线程共用一个实例会解析出错误结果
         * （而且是偶发、不可复现的那种），所以必须 ThreadLocal。
         */
        val DATE_FORMATS: ThreadLocal<List<SimpleDateFormat>> = ThreadLocal.withInitial {
            listOf(
                "EEE, dd MMM yyyy HH:mm:ss zzz",
                "EEE, dd MMM yyyy HH:mm:ss Z",
                "yyyy-MM-dd'T'HH:mm:ss'Z'",
            ).map { pattern ->
                SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("GMT")
                    isLenient = false
                }
            }
        }
    }
}
