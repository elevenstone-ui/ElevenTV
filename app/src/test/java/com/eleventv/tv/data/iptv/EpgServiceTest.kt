package com.eleventv.tv.data.iptv

import com.eleventv.tv.data.scrape.Http
import com.eleventv.tv.data.store.JsonStore
import com.eleventv.tv.data.util.PerfStats
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * EPG（XMLTV）抓取 + 缓存的 JVM 单测。
 *
 * 把 [EpgService] 的 fetch 注入成可控假函数，钉住 2xx 建缓存、304 复用缓存、
 * 网络失败回落缓存、空 URL / 非 http 地址、空内容不覆盖旧缓存、换源不沿用旧缓存、
 * 时间窗裁剪、并发串行化这几条关键分支——不用起真机、不碰真网（同 [IptvServiceTest]）。
 * 缓存落盘用指向临时目录的真实 [JsonStore]，时钟注入固定值。
 */
class EpgServiceTest {

    /** 固定「当前时间」（整秒，便于 DVB 时间戳来回换算不失真） */
    private val now = 1_800_000_000_000L

    private fun dvb(ms: Long): String {
        val dt = LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneOffset.ofHours(8))
        return DateTimeFormatter.ofPattern("yyyyMMddHHmmss").format(dt) + " +0800"
    }

    /** 两条节目：一条正在播（[-1h, +1h]），一条紧接着（[+1h, +2h]） */
    private fun sampleEpg(): String = """
        <?xml version="1.0"?>
        <tv>
          <programme start="${dvb(now - 3600_000)}" stop="${dvb(now + 3600_000)}" channel="cctv1">
            <title lang="zh">朝闻天下</title>
            <desc lang="zh">每日早间新闻</desc>
            <category lang="zh">新闻</category>
          </programme>
          <programme start="${dvb(now + 3600_000)}" stop="${dvb(now + 7200_000)}" channel="cctv1">
            <title lang="zh">新闻袋袋领</title>
          </programme>
        </tv>
    """.trimIndent()

    private fun ok(
        xml: String,
        etag: String? = "etag-1",
        lastModified: String? = "2026-12-09",
    ) = Http.ParsedMeta(
        code = 200,
        etag = etag,
        lastModified = lastModified,
        value = XmltvParser.parse(xml),
    )

    private fun tmpStore(name: String): JsonStore =
        JsonStore(File(System.getProperty("java.io.tmpdir"), "eleventv_epg_${name}_${System.nanoTime()}.json"))

    private fun service(
        store: JsonStore,
        fetch: suspend (String, Map<String, String>) -> Http.ParsedMeta<Map<String, List<EpgProgram>>>,
    ): EpgService = EpgService(store, now = { now }, fetch = fetch)

    @Test
    fun `first fetch returns parsed programmes grouped by channel`() = runBlocking {
        val service = service(tmpStore("first")) { _, _ -> ok(sampleEpg()) }
        val result = service.refresh("https://x/epg.xml")
        assertEquals(2, result.programsByChannel["cctv1"]?.size)
        assertEquals("朝闻天下", result.programsByChannel["cctv1"]!!.first().title)
        assertEquals(0, result.error)
        assertEquals(false, result.stale)
        assertEquals(now, result.fetchedAt)
    }

    @Test
    fun `not modified reuses cached programmes`() = runBlocking {
        val store = tmpStore("304")
        service(store) { _, _ -> ok(sampleEpg(), etag = "abc", lastModified = "L") }
            .refresh("https://x/epg.xml")

        val notModified = service(store) { _, _ -> Http.ParsedMeta(code = 304) }
        val r = notModified.refresh("https://x/epg.xml")
        assertEquals(2, r.programsByChannel["cctv1"]?.size)
        assertEquals(false, r.stale)
        assertEquals(0, r.error)
    }

    @Test
    fun `not modified without cache falls back to empty`() = runBlocking {
        val notModified = service(tmpStore("304b")) { _, _ -> Http.ParsedMeta(code = 304) }
        val r = notModified.refresh("https://x/epg.xml")
        assertTrue(r.programsByChannel.isEmpty())
        assertEquals(false, r.stale)
        assertEquals(EpgService.ERR_EMPTY, r.error)
    }

    @Test
    fun `network failure falls back to cache`() = runBlocking {
        val store = tmpStore("fb")
        service(store) { _, _ -> ok(sampleEpg(), etag = "e", lastModified = "L") }
            .refresh("https://x/epg.xml")

        val failed = service(store) { _, _ -> Http.ParsedMeta(code = 0) }
        val r = failed.refresh("https://x/epg.xml")
        assertEquals(2, r.programsByChannel["cctv1"]?.size)
        assertEquals(true, r.stale)
        assertEquals(EpgService.ERR_NETWORK, r.error)
    }

    @Test
    fun `network failure without cache returns empty`() = runBlocking {
        val service = service(tmpStore("none")) { _, _ -> Http.ParsedMeta(code = 0) }
        val r = service.refresh("https://x/epg.xml")
        assertTrue(r.programsByChannel.isEmpty())
        assertEquals(EpgService.ERR_NETWORK, r.error)
    }

    @Test
    fun `blank url gives bad url error`() = runBlocking {
        val service = service(tmpStore("blank")) { _, _ -> ok(sampleEpg()) }
        val r = service.refresh("   ")
        assertTrue(r.programsByChannel.isEmpty())
        assertEquals(EpgService.ERR_BAD_URL, r.error)
    }

    @Test
    fun `non http url gives bad url error without fetching`() = runBlocking {
        var called = false
        val service = service(tmpStore("scheme")) { _, _ ->
            called = true
            ok(sampleEpg())
        }
        for (bad in listOf("ftp://x/epg.xml", "abc", "file:///sdcard/epg.xml", "http://")) {
            val r = service.refresh(bad)
            assertEquals("地址 $bad 应判非法", EpgService.ERR_BAD_URL, r.error)
        }
        assertEquals(false, called)
    }

    @Test
    fun `conditional headers are sent when cache exists`() = runBlocking {
        val store = tmpStore("hdr")
        service(store) { _, _ ->
            ok(sampleEpg(), etag = "abc", lastModified = "Thu, 9 Dec 2026 00:00:00 GMT")
        }.refresh("https://x/epg.xml")

        var seen: Map<String, String> = emptyMap()
        service(store) { _, headers ->
            seen = headers
            ok(sampleEpg(), etag = "abc", lastModified = "Thu, 9 Dec 2026 00:00:00 GMT")
        }.refresh("https://x/epg.xml")

        assertEquals("abc", seen["If-None-Match"])
        assertEquals("Thu, 9 Dec 2026 00:00:00 GMT", seen["If-Modified-Since"])
    }

    // ---- 审查 P0-2：2xx 空内容 / 坏内容不能覆盖旧缓存 ----

    @Test
    fun `empty 2xx body does not overwrite cached programmes`() = runBlocking {
        val store = tmpStore("empty2xx")
        service(store) { _, _ -> ok(sampleEpg()) }.refresh("https://x/epg.xml")

        // 服务端 200 但回了个空体（或解析不出节目）——不能拿空表覆盖旧缓存
        val broken = service(store) { _, _ -> Http.ParsedMeta(code = 200, etag = "new") }
        val r = broken.refresh("https://x/epg.xml")
        assertEquals(2, r.programsByChannel["cctv1"]?.size)
        assertEquals(true, r.stale)
        assertEquals(EpgService.ERR_BAD_CONTENT, r.error)

        // 再拉一次 304：缓存还是那两条（没被清空），校验头也还是旧值
        var seen: Map<String, String> = emptyMap()
        val again = service(store) { _, headers ->
            seen = headers
            Http.ParsedMeta(code = 304)
        }
        val r2 = again.refresh("https://x/epg.xml")
        assertEquals(2, r2.programsByChannel["cctv1"]?.size)
        assertEquals("etag-1", seen["If-None-Match"])
    }

    @Test
    fun `non xml 2xx body does not overwrite cached programmes`() = runBlocking {
        val store = tmpStore("html2xx")
        service(store) { _, _ -> ok(sampleEpg()) }.refresh("https://x/epg.xml")

        // 服务端回了个 HTML 错误页
        val html = service(store) { _, _ ->
            Http.ParsedMeta(code = 200, value = XmltvParser.parse("<html><body>502 Bad Gateway</body></html>"))
        }
        val r = html.refresh("https://x/epg.xml")
        assertEquals(2, r.programsByChannel["cctv1"]?.size)
        assertEquals(true, r.stale)
        assertEquals(EpgService.ERR_BAD_CONTENT, r.error)
    }

    // ---- 审查 P1-3：换源不沿用旧校验头、不回落旧源缓存 ----

    @Test
    fun `changing url does not send old etag nor fall back to old source cache`() = runBlocking {
        val store = tmpStore("switch")
        service(store) { _, _ -> ok(sampleEpg(), etag = "old-etag", lastModified = "old-lm") }
            .refresh("https://a/epg.xml")

        // 换到 B 源：不能带 A 的校验头；B 网络失败时也不能展示 A 的节目单
        var seen: Map<String, String> = mapOf("x" to "y")
        val switched = service(store) { _, headers ->
            seen = headers
            Http.ParsedMeta(code = 0)
        }
        val r = switched.refresh("https://b/epg.xml")
        assertTrue("换源后不应带旧源的条件请求头", seen.isEmpty())
        assertTrue("换源后网络失败不能回落旧源节目单", r.programsByChannel.isEmpty())
        assertEquals(EpgService.ERR_NETWORK, r.error)
    }

    @Test
    fun `changing url and getting 304 gives empty instead of old source cache`() = runBlocking {
        val store = tmpStore("switch304")
        service(store) { _, _ -> ok(sampleEpg()) }.refresh("https://a/epg.xml")

        val switched = service(store) { _, _ -> Http.ParsedMeta(code = 304) }
        val r = switched.refresh("https://b/epg.xml")
        assertTrue(r.programsByChannel.isEmpty())
        assertEquals(EpgService.ERR_EMPTY, r.error)
    }

    // ---- 审查 P1-6：时间窗裁剪 ----

    @Test
    fun `programmes outside the keep window are trimmed`() = runBlocking {
        val xml = """
            <tv>
              <programme start="${dvb(now - 7200_000)}" stop="${dvb(now - 5400_000)}" channel="cctv1">
                <title>已经结束两小时</title>
              </programme>
              <programme start="${dvb(now - 1800_000)}" stop="${dvb(now + 1800_000)}" channel="cctv1">
                <title>正在播</title>
              </programme>
              <programme start="${dvb(now + 50 * 3600_000)}" stop="${dvb(now + 51 * 3600_000)}" channel="cctv1">
                <title>两天后</title>
              </programme>
            </tv>
        """.trimIndent()
        val service = service(tmpStore("window")) { _, _ -> ok(xml) }
        val r = service.refresh("https://x/epg.xml")
        val titles = r.programsByChannel["cctv1"]?.map { it.title }
        assertEquals(listOf("正在播"), titles)
    }

    @Test
    fun `2xx with only expired programmes keeps old cache`() = runBlocking {
        val store = tmpStore("expired2xx")
        service(store) { _, _ -> ok(sampleEpg()) }.refresh("https://x/epg.xml")

        val expiredXml = """
            <tv>
              <programme start="${dvb(now - 7200_000)}" stop="${dvb(now - 5400_000)}" channel="cctv1">
                <title>已过期</title>
              </programme>
            </tv>
        """.trimIndent()
        val r = service(store) { _, _ -> ok(expiredXml) }.refresh("https://x/epg.xml")
        assertEquals(2, r.programsByChannel["cctv1"]?.size)
        assertEquals(true, r.stale)
        assertEquals(EpgService.ERR_EMPTY, r.error)
    }

    // ---- 审查 P2-7：冷启动预读缓存 ----

    @Test
    fun `cached returns stored programmes only for the same url`() = runBlocking {
        val store = tmpStore("cached")
        assertNull("空缓存应返回 null", service(store) { _, _ -> Http.ParsedMeta(code = 0) }.cached("https://x/epg.xml"))

        service(store) { _, _ -> ok(sampleEpg()) }.refresh("https://x/epg.xml")
        val same = service(store) { _, _ -> Http.ParsedMeta(code = 0) }.cached("https://x/epg.xml")
        assertEquals(2, same?.programsByChannel?.get("cctv1")?.size)
        assertNull("换源后不应返回旧源缓存", service(store) { _, _ -> Http.ParsedMeta(code = 0) }.cached("https://other/epg.xml"))
    }

    // ---- 审查 P2-4（2.3.9）：内容未变不整表重写 ----

    @Test
    fun `identical 200 refresh skips rewriting the cache`() = runBlocking {
        val store = tmpStore("samecontent")
        service(store) { _, _ -> ok(sampleEpg()) }.refresh("https://x/epg.xml")
        val before = PerfStats.snapshot()
        // 第二次仍是 200，节目与校验头完全相同（源不支持条件请求的常见情形）
        val r = service(store) { _, _ -> ok(sampleEpg()) }.refresh("https://x/epg.xml")
        assertEquals(0, r.error)
        assertEquals(false, r.stale)
        assertEquals(2, r.programsByChannel["cctv1"]?.size)
        val delta = PerfStats.delta(before)
        assertTrue("内容与校验头都没变时应跳过整表重写：$delta", delta.contains("epg.cache.skipped=1"))
        assertFalse("不应实际重写缓存：$delta", delta.contains("epg.cache.writes="))
    }

    @Test
    fun `changed 200 refresh still rewrites the cache`() = runBlocking {
        val store = tmpStore("changedcontent")
        service(store) { _, _ -> ok(sampleEpg()) }.refresh("https://x/epg.xml")
        val changedXml = """
            <tv>
              <programme start="${dvb(now - 3600_000)}" stop="${dvb(now + 3600_000)}" channel="cctv1">
                <title lang="zh">新节目名</title>
              </programme>
            </tv>
        """.trimIndent()
        val before = PerfStats.snapshot()
        val r = service(store) { _, _ -> ok(changedXml) }.refresh("https://x/epg.xml")
        assertEquals("新节目名", r.programsByChannel["cctv1"]!!.first().title)
        val delta = PerfStats.delta(before)
        assertTrue("内容变化必须重写缓存：$delta", delta.contains("epg.cache.writes=1"))
        assertFalse(delta.contains("epg.cache.skipped="))
        // 缓存确实换成了新内容
        val cached = service(store) { _, _ -> Http.ParsedMeta(code = 0) }.cached("https://x/epg.xml")
        assertEquals("新节目名", cached?.programsByChannel?.get("cctv1")!!.first().title)
    }

    // ---- 审查 P1-7：并发刷新串行化 ----

    @Test
    fun `concurrent refreshes are serialized`() = runBlocking {
        val store = tmpStore("concurrent")
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val fetch: suspend (String, Map<String, String>) -> Http.ParsedMeta<Map<String, List<EpgProgram>>> = { _, _ ->
            val cur = active.incrementAndGet()
            maxActive.updateAndGet { m -> maxOf(m, cur) }
            delay(30)
            active.decrementAndGet()
            ok(sampleEpg())
        }
        val svc = EpgService(store, now = { now }, fetch = fetch)
        coroutineScope {
            (1..4).map { async { svc.refresh("https://x/epg.xml") } }.awaitAll()
        }
        assertEquals("同一时刻只允许一个刷新在跑", 1, maxActive.get())
    }
}
