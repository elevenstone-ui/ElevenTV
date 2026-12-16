package com.eleventv.tv.data.scrape

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
