package com.eleventv.tv.data.scrape

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 网络层的 JVM 单测：只覆盖不需要真网的路径——非法 URL 不再抛异常（审查 P0-3），
 * 以及流式解析入口对非法 URL 同样按 code = 0 处理（审查 P0-4）。
 */
class HttpTest {

    private val badUrls = listOf(
        "",
        "not a url",
        "abc",
        "ftp://example.com/epg.xml",
        "file:///sdcard/epg.xml",
        "http://exa mple.com/epg.xml",
    )

    @Test
    fun `malformed url returns code zero instead of throwing`() = runBlocking {
        for (url in badUrls) {
            val (code, body) = Http.getWithStatus(url)
            assertEquals("getWithStatus($url) 应返回 0", 0, code)
            assertNull(body)

            val meta = Http.getWithMeta(url)
            assertEquals("getWithMeta($url) 应返回 code=0", 0, meta.code)
            assertNull(meta.body)
        }
    }

    @Test
    fun `getWithMetaParsed on malformed url returns code zero`() = runBlocking {
        for (url in badUrls) {
            val parsed = Http.getWithMetaParsed(url) { reader -> reader.readText() }
            assertEquals("getWithMetaParsed($url) 应返回 code=0", 0, parsed.code)
            assertNull(parsed.value)
        }
    }

    @Test
    fun `limits and epg timeout are configured as expected`() {
        // 默认 60s 拉不完几十 MB 的 XMLTV（审查 P0-4）；普通响应体有 16MB 上限（审查 P1-10）
        assertEquals(true, Http.EPG_CALL_TIMEOUT_MS >= 5 * 60 * 1000L)
        assertEquals(16L * 1024 * 1024, Http.MAX_BODY_BYTES)
        assertEquals(true, Http.MAX_STREAM_BYTES > Http.MAX_BODY_BYTES)
    }

    @Test
    fun `图片域名连续失败后进入退避并在到期后自动恢复`() {
        Http.resetImageHostBackoff()
        Http.nowMsForTest = { 1_000_000L }
        try {
            val host = "assets.fanart.tv"
            assertFalse(Http.isImageHostDown(host))
            // 2.4.10：前三次失败不触发退避（阈值 3 → 4，容忍瞬时重置抖动）
            Http.noteImageHostFailureForTest(host)
            Http.noteImageHostFailureForTest(host)
            Http.noteImageHostFailureForTest(host)
            assertFalse(Http.isImageHostDown(host))
            // 第四次失败 → 进入 2 分钟退避期
            Http.noteImageHostFailureForTest(host)
            assertTrue(Http.isImageHostDown(host))
            // 退避期内时钟前移 1 分 59 秒仍在退避
            Http.nowMsForTest = { 1_000_000L + 119_000L }
            assertTrue(Http.isImageHostDown(host))
            // 到期后自动恢复
            Http.nowMsForTest = { 1_000_000L + 2 * 60 * 1000L }
            assertFalse(Http.isImageHostDown(host))
            // 恢复后再次失败只算 1 次，不会立即退避
            Http.noteImageHostFailureForTest(host)
            assertFalse(Http.isImageHostDown(host))
        } finally {
            Http.nowMsForTest = null
            Http.resetImageHostBackoff()
        }
    }

    @Test
    fun `图片域名成功后立即清除失败计数与退避`() {
        Http.resetImageHostBackoff()
        Http.nowMsForTest = { 2_000_000L }
        try {
            val host = "assets.fanart.tv"
            repeat(4) { Http.noteImageHostFailureForTest(host) }
            assertTrue(Http.isImageHostDown(host))
            Http.noteImageHostSuccessForTest(host)
            assertFalse(Http.isImageHostDown(host))
            // 成功后再失败 3 次也不退避（计数已清）
            repeat(3) { Http.noteImageHostFailureForTest(host) }
            assertFalse(Http.isImageHostDown(host))
        } finally {
            Http.nowMsForTest = null
            Http.resetImageHostBackoff()
        }
    }

    @Test
    fun `反代 host 独立退避不影响源域名`() {
        // 2.4.10 审查 P2-2：改写到反代后按实际连接 host 退避，源域名与反代互不污染
        Http.resetImageHostBackoff()
        Http.nowMsForTest = { 3_000_000L }
        try {
            val proxyHost = "nas.example.com"
            repeat(4) { Http.noteImageHostFailureForTest(proxyHost) }
            assertTrue("反代 host 连续失败达到阈值后进入退避", Http.isImageHostDown(proxyHost))
            assertFalse("源域名不应被反代失败拉黑", Http.isImageHostDown("image.tmdb.org"))
            Http.noteImageHostSuccessForTest(proxyHost)
            assertFalse("反代恢复后立即解除退避", Http.isImageHostDown(proxyHost))
        } finally {
            Http.nowMsForTest = null
            Http.resetImageHostBackoff()
        }
    }

    @Test
    fun `调用方取消图片请求不算域名失败`() {
        // 2.4.10：Coil 滚动/切页 cancel 抛出的 Canceled / Socket closed 不计入域名退避
        assertTrue(Http.isImageLoadCancellation(java.io.IOException("Canceled")))
        assertTrue(Http.isImageLoadCancellation(java.net.SocketException("Socket closed")))
        assertTrue(Http.isImageLoadCancellation(java.io.IOException("Call canceled by client")))
        // 真正的网络错误仍按失败计数
        assertFalse(Http.isImageLoadCancellation(java.io.IOException("Connection reset by peer")))
        assertFalse(Http.isImageLoadCancellation(java.net.SocketTimeoutException("timeout")))
        assertFalse(Http.isImageLoadCancellation(java.io.IOException("Host is down (backoff): image.tmdb.org")))
    }

    @Test
    fun `HTTP 状态码与连接异常分级计入退避`() {
        // 2.4.13：4xx/5xx 都是单次请求问题（图被删 / 防盗链 / 反代偶发 502），
        // 只记诊断，不把整个域名拉黑 2 分钟
        for (code in listOf(400, 401, 403, 404, 418, 429, 500, 502, 503, 504)) {
            assertFalse("HTTP $code 不应触发域名退避", Http.shouldBackoffOnHttpStatus(code))
        }
        // 调用方取消（Coil 滚动/切页）不算失败
        assertFalse(
            Http.shouldBackoffOnException(java.io.IOException("Canceled"), proxied = true),
        )
        assertFalse(
            Http.shouldBackoffOnException(java.net.SocketException("Socket closed"), proxied = false),
        )
        // 反代模式：连接级 IOException 才说明反代不可达，计入退避
        assertTrue(
            Http.shouldBackoffOnException(java.net.UnknownHostException("nas.example.com"), proxied = true),
        )
        assertTrue(
            Http.shouldBackoffOnException(java.net.ConnectException("Connection refused"), proxied = true),
        )
        assertTrue(
            Http.shouldBackoffOnException(java.net.SocketTimeoutException("timeout"), proxied = true),
        )
        // 反代模式：非 IO 异常只记诊断，不触发整站退避
        assertFalse(
            Http.shouldBackoffOnException(IllegalStateException("unexpected"), proxied = true),
        )
        // 直连源域名沿用原行为：非取消除外都计数
        assertTrue(
            Http.shouldBackoffOnException(IllegalStateException("unexpected"), proxied = false),
        )
    }

    @Test
    fun `Fanart 图片反代改写按前缀拼地址并拒绝无效前缀`() {
        // 前缀里带原域名 → 前缀 + 路径
        assertEquals(
            "https://fanart.example.com/assets.fanart.tv/fanart/westworld-xx.jpg",
            Http.rewriteFanartImageUrl(
                "https://assets.fanart.tv/fanart/westworld-xx.jpg",
                "https://fanart.example.com/assets.fanart.tv",
            ),
        )
        // 前缀末尾带斜杠也能正确拼接
        assertEquals(
            "https://fanart.example.com/assets.fanart.tv/fanart/a.jpg",
            Http.rewriteFanartImageUrl(
                "https://assets.fanart.tv/fanart/a.jpg",
                "https://fanart.example.com/assets.fanart.tv/",
            ),
        )
        // wsrv 公共图片网关写法
        assertEquals(
            "https://wsrv.nl/?url=assets.fanart.tv/fanart/a.jpg",
            Http.rewriteFanartImageUrl(
                "https://assets.fanart.tv/fanart/a.jpg",
                "https://wsrv.nl/?url=assets.fanart.tv",
            ),
        )
        // 空 / 无效前缀（不含原域名）→ null，保持直连
        assertNull(Http.rewriteFanartImageUrl("https://assets.fanart.tv/fanart/a.jpg", ""))
        assertNull(Http.rewriteFanartImageUrl("https://assets.fanart.tv/fanart/a.jpg", "https://fanart.example.com"))
        // 非该域名地址不改写
        assertNull(
            Http.rewriteFanartImageUrl(
                "https://image.tmdb.org/t/p/w500/a.jpg",
                "https://fanart.example.com/assets.fanart.tv",
            ),
        )
    }
}
