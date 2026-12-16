package com.eleventv.tv.data.iptv

import com.eleventv.tv.data.scrape.Http
import com.eleventv.tv.data.store.JsonStore
import kotlinx.coroutines.runBlocking
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * EPG（XMLTV）抓取 + 缓存的 JVM 单测。
 *
 * 把 [EpgService] 的 fetch 注入成可控假函数，钉住 2xx 建缓存、304 复用缓存、
 * 网络失败回落缓存、空 URL 这几条关键分支——不用起真机、不碰真网（同 [IptvServiceTest]）。
 * 缓存落盘用指向临时目录的真实 [JsonStore]。
 */
class EpgServiceTest {

    private val sampleEpg = """
        <?xml version="1.0"?>
        <tv>
          <programme start="20261216080000 +0800" stop="20261216090000 +0800" channel="cctv1">
            <title lang="zh">朝闻天下</title>
            <desc lang="zh">每日早间新闻</desc>
            <category lang="zh">新闻</category>
          </programme>
          <programme start="20261216090000 +0800" stop="20261216100000 +0800" channel="cctv1">
            <title lang="zh">新闻袋袋领</title>
          </programme>
        </tv>
    """.trimIndent()

    @Before
    fun setUp() {
        // 每个用例各自建临时文件，避免相互污染
    }

    private fun tmpStore(name: String): JsonStore =
        JsonStore(File(System.getProperty("java.io.tmpdir"), "eleventv_epg_${name}_${System.nanoTime()}.json"))

    @Test
    fun `first fetch returns parsed programmes grouped by channel`() = runBlocking {
        val service = EpgService(tmpStore("first")) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "etag-1", lastModified = "2026-12-09", body = sampleEpg)
        }
        val result = service.refresh("https://x/epg.xml")
        assertEquals(2, result.programsByChannel["cctv1"]?.size)
        assertEquals("朝闻天下", result.programsByChannel["cctv1"]!!.first().title)
        assertEquals(0, result.error)
        assertEquals(false, result.stale)
        assertTrue(result.fetchedAt > 0)
    }

    @Test
    fun `not modified reuses cached programmes`() = runBlocking {
        val store = tmpStore("304")
        EpgService(store) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "abc", lastModified = "L", body = sampleEpg)
        }.refresh("https://x/epg.xml")

        val notModified = EpgService(store) { _, _ ->
            Http.ResponseMeta(code = 304)
        }
        val r = notModified.refresh("https://x/epg.xml")
        assertEquals(2, r.programsByChannel["cctv1"]?.size)
        assertEquals(false, r.stale)
        assertEquals(0, r.error)
    }

    @Test
    fun `not modified without cache falls back to empty`() = runBlocking {
        val notModified = EpgService(tmpStore("304b")) { _, _ ->
            Http.ResponseMeta(code = 304)
        }
        val r = notModified.refresh("https://x/epg.xml")
        assertTrue(r.programsByChannel.isEmpty())
        assertEquals(false, r.stale)
    }

    @Test
    fun `network failure falls back to cache`() = runBlocking {
        val store = tmpStore("fb")
        EpgService(store) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "e", lastModified = "L", body = sampleEpg)
        }.refresh("https://x/epg.xml")

        val failed = EpgService(store) { _, _ ->
            Http.ResponseMeta(code = 0)
        }
        val r = failed.refresh("https://x/epg.xml")
        assertEquals(2, r.programsByChannel["cctv1"]?.size)
        assertEquals(true, r.stale)
        assertEquals(EpgService.ERR_NETWORK, r.error)
    }

    @Test
    fun `network failure without cache returns empty`() = runBlocking {
        val service = EpgService(tmpStore("none")) { _, _ ->
            Http.ResponseMeta(code = 0)
        }
        val r = service.refresh("https://x/epg.xml")
        assertTrue(r.programsByChannel.isEmpty())
        assertEquals(EpgService.ERR_NETWORK, r.error)
    }

    @Test
    fun `blank url gives bad url error`() = runBlocking {
        val service = EpgService(tmpStore("blank")) { _, _ ->
            Http.ResponseMeta(code = 200, body = sampleEpg)
        }
        val r = service.refresh("   ")
        assertTrue(r.programsByChannel.isEmpty())
        assertEquals(EpgService.ERR_BAD_URL, r.error)
    }

    @Test
    fun `conditional headers are sent when cache exists`() = runBlocking {
        val store = tmpStore("hdr")
        EpgService(store) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "abc", lastModified = "Thu, 9 Dec 2026 00:00:00 GMT", body = sampleEpg)
        }.refresh("https://x/epg.xml")

        var seen: Map<String, String> = emptyMap()
        EpgService(store) { _, headers ->
            seen = headers
            Http.ResponseMeta(code = 200, etag = "abc", lastModified = "Thu, 9 Dec 2026 00:00:00 GMT", body = sampleEpg)
        }.refresh("https://x/epg.xml")

        assertEquals("abc", seen["If-None-Match"])
        assertEquals("Thu, 9 Dec 2026 00:00:00 GMT", seen["If-Modified-Since"])
    }
}
