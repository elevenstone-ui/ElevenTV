package com.eleventv.tv.data.webdav

import java.lang.reflect.Proxy
import java.math.BigInteger
import java.security.Principal
import java.security.PublicKey
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSession
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * HTTPS 自签证书信任：指纹规范化、pin 兜底分支、证书异常识别。
 *
 * 这些用例覆盖的是「让用户能安全地连自签 NAS」的判定本身——算错哈希、截短指纹、
 * 放行不匹配的证书或过期证书都会静默削弱 TLS，因此全部固定成测试。
 */
class SslTrustTest {

    // ---------------- 指纹 ----------------

    @Test
    fun `SHA-256 已知向量`() {
        // FIPS 180-4 / NIST 示例：SHA-256("abc")
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            SslTrust.fingerprintOfEncoded("abc".toByteArray()),
        )
    }

    @Test
    fun `指纹规范化接受大写冒号和空白`() {
        val base = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val coloned = base.uppercase().chunked(2).joinToString(":")
        assertEquals(base, SslTrust.normalizeFingerprint(coloned))
        assertEquals(base, SslTrust.normalizeFingerprint("  ${coloned.lowercase()}  "))
        assertEquals(base, SslTrust.normalizeFingerprint(coloned.replace(":", " : ")))
    }

    @Test
    fun `指纹格式只接受完整的 64 位十六进制`() {
        val base = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        // 空、过短、过长、非十六进制都必须拒绝，绝不把残缺输入当 pin
        assertNull(SslTrust.normalizeFingerprint(""))
        assertNull(SslTrust.normalizeFingerprint(base.dropLast(1)))
        assertNull(SslTrust.normalizeFingerprint(base + "0"))
        assertNull(SslTrust.normalizeFingerprint(base.dropLast(1) + "g"))
        assertNull(SslTrust.normalizeFingerprint(base.replace('a', '/')))
    }

    @Test
    fun `界面展示格式为大写冒号分隔并可还原`() {
        val norm = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val shown = SslTrust.formatFingerprint(norm)
        assertTrue(shown.startsWith("BA:78:16:BF:"))
        assertEquals(32 * 3 - 1, shown.length)
        assertEquals(norm, SslTrust.normalizeFingerprint(shown))
    }

    // ---------------- PinnedTrustManager ----------------

    private val certDer = "abc".toByteArray()
    private val certFp = SslTrust.fingerprintOfEncoded(certDer)
    private val cert = FakeCert(certDer)

    private val systemPasses = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val systemRejects = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
            throw CertificateException("untrusted")
        }
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            throw CertificateException("untrusted")
        }
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    @Test
    fun `系统校验通过时不要求 pin`() {
        val tm = SslTrust.PinnedTrustManager(emptySet(), systemPasses)
        tm.checkServerTrusted(arrayOf(cert), "RSA")
    }

    @Test
    fun `系统校验失败但 pin 命中时放行`() {
        val tm = SslTrust.PinnedTrustManager(setOf(certFp), systemRejects)
        tm.checkServerTrusted(arrayOf(cert), "ECDHE_RSA")
    }

    @Test
    fun `pin 不匹配时保留系统校验异常`() {
        val tm = SslTrust.PinnedTrustManager(setOf("0".repeat(64)), systemRejects)
        try {
            tm.checkServerTrusted(arrayOf(cert), "ECDHE_RSA")
            fail("未受信任且指纹不匹配的证书不应通过")
        } catch (e: CertificateException) {
            assertEquals("untrusted", e.message)
        }
    }

    @Test
    fun `pin 命中也不能放行过期证书`() {
        // 自签证书一旦过期，即使指纹匹配也必须按证书有效期规则拒绝
        val expired = FakeCert(certDer, valid = false)
        val tm = SslTrust.PinnedTrustManager(setOf(certFp), systemRejects)
        try {
            tm.checkServerTrusted(arrayOf(expired), "ECDHE_RSA")
            fail("过期证书不应因 pin 命中而放行")
        } catch (e: CertificateExpiredException) {
            assertNotNull(e)
        }
    }

    @Test
    fun `空证书链按失败处理且不崩溃`() {
        val tm = SslTrust.PinnedTrustManager(setOf(certFp), systemRejects)
        try {
            tm.checkServerTrusted(emptyArray(), "ECDHE_RSA")
            fail("空链不应通过")
        } catch (e: CertificateException) {
            assertEquals("untrusted", e.message)
        }
    }

    @Test
    fun `每台服务器只信任自己配置的 pin（主机名不匹配时也只看本配置）`() {
        val session = Proxy.newProxyInstance(
            SSLSession::class.java.classLoader,
            arrayOf(SSLSession::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getPeerCertificates" -> arrayOf<X509Certificate>(cert)
                "getPeerCertificateChain" -> throw javax.net.ssl.SSLPeerUnverifiedException("use peerCertificates")
                "getCipherSuite" -> "TLS_AES_128_GCM_SHA256"
                "getProtocol" -> "TLSv1.3"
                else -> null
            }
        } as SSLSession

        // 这台服务器的配置只含 certFp：自签证书主机名不匹配也放行（自签 NAS 的常态）
        assertTrue(SslTrust.tlsConfig(setOf(certFp)).hostnameVerifier.verify("10.0.0.2", session))
        // 另一台服务器配置的是别的指纹：同一张证书必须被拒绝，信任集合不跨服务器合并
        assertFalse(
            SslTrust.tlsConfig(setOf("0".repeat(64))).hostnameVerifier.verify("10.0.0.2", session),
        )
        // 未配置 pin 时只接受系统校验通过的主机名
        assertFalse(SslTrust.tlsConfig(emptySet()).hostnameVerifier.verify("10.0.0.2", session))
    }

    // ---------------- 异常识别 ----------------

    @Test
    fun `识别证书类异常链`() {
        assertTrue(SslTrust.isCertificateFailure(CertificateException("bad")))
        assertTrue(
            SslTrust.isCertificateFailure(
                RuntimeException("wrap", CertPathValidatorException("chain")),
            ),
        )
        val handshake = SSLHandshakeException("Chain validation failed")
        assertTrue(SslTrust.isCertificateFailure(RuntimeException("wrap", handshake)))
    }

    @Test
    fun `TLS 协议失败不误判为证书问题`() {
        assertFalse(SslTrust.isCertificateFailure(SSLHandshakeException("Protocol version mismatch")))
        assertFalse(SslTrust.isCertificateFailure(java.io.IOException("connection reset")))
    }

    // ---------------- 探测 ----------------

    @Test
    fun `探测结果按有效期分类`() {
        // 边界与 X509Certificate.checkValidity 一致：now > notAfter 才算过期，
        // now < notBefore 才算尚未生效；相等时有效。
        val r = SslTrust.ProbeResult(certFp, notBefore = 1_000L, notAfter = 2_000L)
        assertFalse(r.isExpired(1_500L))
        assertFalse(r.isNotYetValid(1_500L))
        assertFalse(r.isExpired(2_000L))
        assertFalse(r.isNotYetValid(1_000L))
        assertTrue(r.isExpired(2_001L))
        assertTrue(r.isNotYetValid(999L))
    }

    @Test
    fun `探测无法握手的端口返回 null`() {
        // 拿到一个刚关闭的本地端口：连接被拒 → 探测失败返回 null（不抛异常）
        val port = java.net.ServerSocket(0).use { it.localPort }
        assertNull(SslTrust.probe("127.0.0.1", port, connectTimeoutMs = 300, readTimeoutMs = 300))
        // 非法参数快速返回
        assertNull(SslTrust.probe("", 5006))
        assertNull(SslTrust.probe("127.0.0.1", 0))
    }

    /** 最小 X509Certificate 替身：只实现信任判定用到的字段 */
    private class FakeCert(
        private val der: ByteArray,
        private val valid: Boolean = true,
    ) : X509Certificate() {
        override fun getEncoded(): ByteArray = der
        override fun checkValidity() {
            if (!valid) throw CertificateExpiredException()
        }
        override fun checkValidity(date: Date) = checkValidity()
        override fun verify(key: PublicKey) = Unit
        override fun verify(key: PublicKey, sigProvider: String) = Unit
        override fun toString(): String = "FakeCert"
        override fun getPublicKey(): PublicKey = throw UnsupportedOperationException()
        override fun getVersion(): Int = 3
        override fun getSerialNumber(): BigInteger = BigInteger.ONE
        override fun getIssuerDN(): Principal = X500Principal("CN=fake")
        override fun getSubjectDN(): Principal = X500Principal("CN=fake")
        override fun getNotBefore(): Date = Date(0)
        override fun getNotAfter(): Date = Date(Long.MAX_VALUE)
        override fun getTBSCertificate(): ByteArray = der
        override fun getSignature(): ByteArray = ByteArray(0)
        override fun getSigAlgName(): String = "SHA256withRSA"
        override fun getSigAlgOID(): String = "1.2.840.113549.1.1.11"
        override fun getSigAlgParams(): ByteArray? = null
        override fun getIssuerUniqueID(): BooleanArray? = null
        override fun getSubjectUniqueID(): BooleanArray? = null
        override fun getKeyUsage(): BooleanArray? = null
        override fun getBasicConstraints(): Int = -1
        override fun getCriticalExtensionOIDs(): Set<String>? = null
        override fun getNonCriticalExtensionOIDs(): Set<String>? = null
        override fun getExtensionValue(oid: String): ByteArray? = null
        override fun hasUnsupportedCriticalExtension(): Boolean = false
    }
}
