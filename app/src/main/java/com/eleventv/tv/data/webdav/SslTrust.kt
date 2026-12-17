package com.eleventv.tv.data.webdav

import java.net.InetSocketAddress
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * WebDAV HTTPS 的证书信任（自签证书 / TOFU 指纹信任）。
 *
 * ## 为什么需要它
 *
 * 局域网的 NAS（群晖、威联通、Unraid、TrueNAS）开 HTTPS 基本都用自签证书：系统
 * 信任库永远校验不过，而旧逻辑只给了「改用 HTTP」这一条路——等于让用户把密码
 * 明文送上网线。这里把「自签」变成可选但**需要用户确认一次指纹**的路径：
 *
 * 1. 首次连接失败时，[probe] 只做 TLS 握手读出服务器证书（不发任何 HTTP 请求，
 *    也就不会把用户名密码带出去），算出叶子证书的 SHA-256 指纹交给界面展示；
 * 2. 用户确认后，把规范化后的 64 位十六进制指纹保存到 `SmbServer.tlsFingerprint`；
 * 3. 之后的扫描 / 播放只放行「系统信任校验通过」或「叶子证书指纹与 pin 完全一致」
 *    两种情况；证书换了一张（指纹变了）或 pin 没填时，照常走系统校验并失败；
 * 4. 重定向仍由 [DavRedirectPolicy] 限制为同主机、不降级，pin 不会跨主机生效。
 *
 * ## 为什么不用 OkHttp 的 CertificatePinner
 *
 * `CertificatePinner` 只会在**证书链校验通过之后**再比对 pin。自签证书在系统
 * 校验那步就已经失败了，`CertificatePinner` 根本走不到；所以这里必须自己实现
 * `X509TrustManager`：先交给系统校验，失败后才用叶子证书指纹作为显式信任锚。
 * pin 命中时仍检查证书有效期，避免「信任过一次就永远接受过期证书」。
 */
object SslTrust {

    private const val FP_HEX_LEN = 64
    private const val HEX = "0123456789abcdef"

    /**
     * 平台默认的 `SSLSocketFactory` / `HostnameVerifier`。
     *
     * **必须在任何 `setDefault*` 之前取**：`object` 首次访问时按声明顺序初始化这些
     * 属性；之后 [syncPlaybackPins] 才会覆盖全局默认值，回退时靠这里保存的原件恢复。
     */
    private val platformSocketFactory: SSLSocketFactory = HttpsURLConnection.getDefaultSSLSocketFactory()
    private val platformHostnameVerifier: HostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()

    /** 当前已安装到 `HttpsURLConnection` 全局默认值的 pin 集合；null = 还没同步过 */
    @Volatile
    private var playbackPins: Set<String>? = null

    /**
     * 规范化用户输入 / 旧数据里的 SHA-256 指纹。
     *
     * 接受大小写、冒号分隔、首尾空白（界面复制出来常见的 `AB:CD:...`），统一成
     * 64 位小写十六进制。任何不符合的输入返回 null——绝不把「写错的指纹」当成 pin
     * 存下来，否则用户以为信任了证书、实际上永远匹配不上（或者更糟：截短后匹配到
     * 别的东西）。注意这里不做前缀匹配，指纹必须完整。
     */
    fun normalizeFingerprint(raw: String): String? {
        val hex = buildString(raw.length) {
            for (ch in raw) {
                if (ch == ':' || ch.isWhitespace()) continue
                append(ch)
            }
        }.lowercase()
        if (hex.length != FP_HEX_LEN) return null
        if (hex.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
        return hex
    }

    /** 界面展示用：`AB:CD:EF:...` 大写冒号分隔（与证书工具显示习惯一致） */
    fun formatFingerprint(normalized: String): String =
        normalized.uppercase().chunked(2).joinToString(":")

    /** 叶子证书的 SHA-256 指纹（小写 64 位十六进制） */
    fun fingerprintOf(certificate: X509Certificate): String = fingerprintOfEncoded(certificate.encoded)

    /** 对 DER 编码字节求 SHA-256；单独拆出来方便用已知向量做单测 */
    internal fun fingerprintOfEncoded(der: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(der)
        val out = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            out.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return out.toString()
    }

    /**
     * 判断异常链是否属于「证书 / 主机名校验失败」。
     *
     * 播放器拿到的只有 `PlaybackException` 包着的 `HttpDataSourceException`，要沿
     * cause 链找；自签证书在 JSSE / Conscrypt / OkHttp 下的包装层数与异常类都不同：
     * - Android Conscrypt：`SSLHandshakeException("Chain validation failed")` 的 cause
     *   常是 `CertPathValidatorException` 或 `CertificateException`；
     * - 桌面 JSSE：`SSLHandshakeException("PKIX path building failed")` 的 cause 是
     *   `SunCertPathBuilderException`（`CertPathBuilderException` 的子类）；
     * - 主机名不匹配：`SSLPeerUnverifiedException`。
     * 所以既看类型，也看 `SSLHandshakeException` 本身的文案关键词；仅当确实像证书
     * 问题时才给「去设置里信任证书」的提示，避免把 TLS 版本不匹配也误报成证书错。
     */
    fun isCertificateFailure(error: Throwable, maxDepth: Int = 16): Boolean {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth <= maxDepth) {
            when (cur) {
                is CertificateException,
                is CertPathValidatorException,
                is CertPathBuilderException,
                is SSLPeerUnverifiedException,
                -> return true

                is SSLHandshakeException -> {
                    val msg = cur.message?.lowercase().orEmpty()
                    if ("certificate" in msg || "certpath" in msg || "pkix" in msg ||
                        "trust" in msg || "anchor" in msg || "chain" in msg ||
                        "hostname" in msg || "not verified" in msg
                    ) {
                        return true
                    }
                }
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    /**
     * TLS 探测结果：叶子证书指纹 + 有效期。
     *
     * 只带指纹不够：QTS 等 NAS 出厂自签证书常见「指纹没变但有效期已过」，此时让用户
     * 点「信任此证书并重试」永远不会成功（[PinnedTrustManager] 对 pin 命中的证书仍执行
     * 有效期校验），界面必须在展示指纹前先判断有效期并给出可行动的报错。
     */
    data class ProbeResult(
        val fingerprint: String,
        /** 生效时间（epoch 毫秒） */
        val notBefore: Long,
        /** 过期时间（epoch 毫秒） */
        val notAfter: Long,
    ) {
        fun isExpired(now: Long = System.currentTimeMillis()): Boolean = now > notAfter
        fun isNotYetValid(now: Long = System.currentTimeMillis()): Boolean = now < notBefore
    }

    /**
     * 只做 TLS 握手，读出服务器叶子证书的指纹与有效期。
     *
     * 不发送任何 HTTP 请求，所以探测本身不会泄露凭据；用于「测试连接」失败时
     * 判断是不可信的（未过期）自签证书还是已过期/未生效证书并展示对应提示。
     * 握手失败（端口不是 HTTPS、TLS 版本不兼容等）返回 null，调用方回退到普通报错文案。
     */
    fun probeResult(
        host: String,
        port: Int,
        connectTimeoutMs: Int = 5_000,
        readTimeoutMs: Int = 5_000,
    ): ProbeResult? {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty() || port !in 1..65535) return null
        var socket: SSLSocket? = null
        return try {
            val ctx = SSLContext.getInstance("TLS")
            // 探测只为取证书信息，不验证链；真正的信任校验在 PinnedTrustManager 里。
            ctx.init(null, arrayOf<X509TrustManager>(TrustAllManager), null)
            val ssl = ctx.socketFactory.createSocket() as SSLSocket
            socket = ssl
            // 与真实 HTTPS 客户端一致：域名主机名带上 SNI，按 vhost 返回证书的 NAS
            // 才会给出正确那张；IP 字面量不发 SNI（RFC 6066 禁止）。
            if (cleanHost.any { it.isLetter() } && !cleanHost.contains(':')) {
                runCatching {
                    val params = ssl.sslParameters
                    params.serverNames = listOf(SNIHostName(cleanHost))
                    ssl.sslParameters = params
                }
            }
            ssl.connect(InetSocketAddress(cleanHost, port), connectTimeoutMs)
            ssl.soTimeout = readTimeoutMs
            ssl.startHandshake()
            val leaf = ssl.session.peerCertificates.firstOrNull() as? X509Certificate
            leaf?.let {
                ProbeResult(
                    fingerprint = fingerprintOf(it),
                    notBefore = it.notBefore.time,
                    notAfter = it.notAfter.time,
                )
            }
        } catch (e: Exception) {
            null
        } finally {
            runCatching { socket?.close() }
        }
    }

    /**
     * 只做 TLS 握手，读出服务器叶子证书的 SHA-256 指纹（[probeResult] 的简化返回）。
     *
     * 不发送任何 HTTP 请求，所以探测本身不会泄露凭据；握手失败返回 null。
     */
    fun probe(
        host: String,
        port: Int,
        connectTimeoutMs: Int = 5_000,
        readTimeoutMs: Int = 5_000,
    ): String? = probeResult(host, port, connectTimeoutMs, readTimeoutMs)?.fingerprint

    /**
     * 给 OkHttp / `HttpsURLConnection` 用的 TLS 配置。
     *
     * [pins] 为空时等价于平台默认校验（[PinnedTrustManager] 只是转发系统信任管理器）；
     * 非空时在系统校验失败后按叶子证书指纹放行，且主机名不匹配只在 pin 命中时放行
     * （NAS 自签证书的 CN/SAN 常常是 `nas.local` 而用户填的是 IP，这是自签场景的常态）。
     */
    internal data class TlsConfig(
        val socketFactory: SSLSocketFactory,
        val trustManager: X509TrustManager,
        val hostnameVerifier: HostnameVerifier,
    )

    internal fun tlsConfig(pins: Set<String>): TlsConfig {
        val tm = PinnedTrustManager(pins)
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf<X509TrustManager>(tm), null)
        return TlsConfig(
            socketFactory = ctx.socketFactory,
            trustManager = tm,
            hostnameVerifier = pinnedHostnameVerifier(pins),
        )
    }

    /**
     * 同步播放链路（Media3 的 `DefaultHttpDataSource` 走 `HttpsURLConnection`）的全局
     * 信任配置。
     *
     * Media3 的数据源没有注入自定义 `SSLSocketFactory` 的公开入口，只能通过
     * `HttpsURLConnection` 的进程级默认值让已 pin 的 NAS 证书在播放时也通过校验。
     * 没有 pin 时把平台原始默认值还原，不改变任何普通 HTTPS 站点的行为。
     *
     * 调用点在服务器列表每次加载 / 增删 / 改 pin 之后（`LocalRepository`）。
     */
    @Synchronized
    fun syncPlaybackPins(fingerprints: Collection<String>) {
        val pins = fingerprints.mapNotNull { normalizeFingerprint(it) }.toSet()
        val previous = playbackPins
        if (previous == pins) return
        if (pins.isEmpty()) {
            // 首次就没有 pin：一个全局默认值都不要碰
            if (previous != null) {
                HttpsURLConnection.setDefaultSSLSocketFactory(platformSocketFactory)
                HttpsURLConnection.setDefaultHostnameVerifier(platformHostnameVerifier)
            }
            playbackPins = pins
            return
        }
        val config = tlsConfig(pins)
        HttpsURLConnection.setDefaultSSLSocketFactory(config.socketFactory)
        HttpsURLConnection.setDefaultHostnameVerifier(config.hostnameVerifier)
        playbackPins = pins
    }

    private fun pinnedHostnameVerifier(pins: Set<String>): HostnameVerifier = HostnameVerifier { hostname, session ->
        // 先用平台默认校验（系统 CA 证书按正常主机名规则放行）。
        val platformOk = runCatching { platformHostnameVerifier.verify(hostname, session) }.getOrDefault(false)
        if (platformOk) return@HostnameVerifier true
        // 主机名校验失败时，只有「这张叶子证书就是用户 pin 过的那张」才放行：
        // 自签证书 CN 与 IP 不一致是常态，而指纹一致本身就代表证书身份一致。
        val leaf = runCatching {
            session.peerCertificates.firstOrNull() as? X509Certificate
        }.getOrNull() ?: return@HostnameVerifier false
        fingerprintOf(leaf) in pins
    }

    /**
     * 先走系统信任校验，失败后再按叶子证书指纹（显式信任锚）放行。
     *
     * 测试构造时允许注入 [system] 假实现，验证三种分支（系统通过 / pin 命中 / 都不通过）。
     */
    internal class PinnedTrustManager(
        private val pins: Set<String>,
        private val system: X509TrustManager = platformTrustManager(),
    ) : X509TrustManager {

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            try {
                system.checkServerTrusted(chain, authType)
                return
            } catch (e: CertificateException) {
                val leaf = chain.firstOrNull() ?: throw e
                if (fingerprintOf(leaf) !in pins) throw e
                // pin 命中只代表「就是这张证书」；有效期仍要按正常规则检查，
                // 不能让一次信任永久接受过期证书。
                leaf.checkValidity()
            }
        }

        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
            system.checkClientTrusted(chain, authType)
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers
    }

    private fun platformTrustManager(): X509TrustManager {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        return factory.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
            ?: error("系统没有可用的 X509TrustManager")
    }

    private object TrustAllManager : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
