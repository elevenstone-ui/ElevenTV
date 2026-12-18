package com.eleventv.tv.data.iptv

import com.eleventv.tv.data.scrape.Http
import com.eleventv.tv.data.store.JsonStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 直播源抓取 + 缓存的 JVM 单测。
 *
 * 把 [IptvService] 的 fetch 注入成可控假函数，钉住 304 复用缓存、失败回落缓存、
 * 条件请求头携带、空 URL 这几条关键分支——不用起真机、不碰真网。
 * 缓存落盘用指向临时目录的真实 [JsonStore]（正常读写不触碰 `android.util.Log`）。
 */
class IptvServiceTest {

    private val sampleM3u = """
        #EXTM3U
        #EXTINF:-1 tvg-name="CCTV-1" group-title="China",CCTV-1
        http://a/cctv1.m3u8
        #EXTINF:-1 ,Channel B
        http://a/b.m3u8
    """.trimIndent()

    private lateinit var service: IptvService

    @Before
    fun setUp() {
        val file = File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_${System.nanoTime()}.json")
        service = IptvService(JsonStore(file)) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "etag-1", lastModified = "2026-12-09", body = sampleM3u)
        }
    }

    @After
    fun tearDown() {
        // 清理临时缓存文件（路径在 setUp 里生成，这里靠新实例不会复用，无需逐个删；
        // 临时目录本身留给系统清理）
    }

    @Test
    fun `first fetch returns parsed channels`() = runBlocking {
        val result = service.refresh("https://x/cn.m3u")
        assertEquals(2, result.channels.size)
        assertEquals("CCTV-1", result.channels[0].name)
        assertEquals("http://a/b.m3u8", result.channels[1].url)
        assertEquals(0, result.error)
        assertEquals(false, result.stale)
        assertTrue(result.fetchedAt > 0)
    }

    @Test
    fun `not modified reuses cached text`() = runBlocking {
        // 同一 store 文件：先 200 建缓存，再 304 验证复用缓存文本（不重下载）
        val store = JsonStore(File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_304_${System.nanoTime()}.json"))
        IptvService(store) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "abc", lastModified = "L", body = sampleM3u)
        }.refresh("https://x/cn.m3u")

        // 换 304 fetch：确认服务端未变，直接复用缓存里的 sampleM3u，返回 2 个台。
        // 304 是「确认没变」，数据是新的，stale=false（区别于网络失败才标 stale）。
        val notModified = IptvService(store) { _, _ ->
            Http.ResponseMeta(code = 304)
        }
        val r = notModified.refresh("https://x/cn.m3u")
        assertEquals(2, r.channels.size)
        assertEquals(false, r.stale)
        assertEquals(0, r.error)
    }

    @Test
    fun `not modified without cache falls back to empty`() = runBlocking {
        // 无缓存时收到 304（异常场景，服务端无状态但客户端首次带校验头），没有文本可复用
        val notModified = IptvService(JsonStore(File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_304b_${System.nanoTime()}.json"))) { _, _ ->
            Http.ResponseMeta(code = 304)
        }
        val r = notModified.refresh("https://x/cn.m3u")
        assertTrue(r.channels.isEmpty())
        assertEquals(false, r.stale)
        // 304 却无缓存可用：不能报 error=0（上层会当成「成功空表」静默展示），要报 ERR_EMPTY
        assertEquals(IptvService.ERR_EMPTY, r.error)
    }

    @Test
    fun `network failure falls back to cache`() = runBlocking {
        val store = JsonStore(File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_fb_${System.nanoTime()}.json"))
        // 第一次：200，建缓存
        val ok = IptvService(store) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "e", lastModified = "L", body = sampleM3u)
        }
        ok.refresh("https://x/cn.m3u")

        // 第二次：网络失败（code 0），但有缓存 → 回落，stale=true
        val failed = IptvService(store) { _, _ ->
            Http.ResponseMeta(code = 0)
        }
        val r = failed.refresh("https://x/cn.m3u")
        assertEquals(2, r.channels.size)
        assertEquals(true, r.stale)
        assertEquals(IptvService.ERR_NETWORK, r.error)
    }

    @Test
    fun `network failure without cache returns empty`() = runBlocking {
        val service = IptvService(JsonStore(File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_none_${System.nanoTime()}.json"))) { _, _ ->
            Http.ResponseMeta(code = 0)
        }
        val r = service.refresh("https://x/cn.m3u")
        assertTrue(r.channels.isEmpty())
        assertEquals(IptvService.ERR_NETWORK, r.error)
    }

    @Test
    fun `blank url gives bad url error`() = runBlocking {
        val r = service.refresh("   ")
        assertTrue(r.channels.isEmpty())
        assertEquals(IptvService.ERR_BAD_URL, r.error)
    }

    @Test
    fun `conditional headers are sent when cache exists`() = runBlocking {
        val store = JsonStore(File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_hdr_${System.nanoTime()}.json"))
        // 第一次 200 建缓存（带 etag / lastModified）
        IptvService(store) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "abc", lastModified = "Thu, 9 Dec 2026 00:00:00 GMT", body = sampleM3u)
        }.refresh("https://x/cn.m3u")

        // 第二次：捕获传入的 headers，断言带上了条件请求头
        var seen: Map<String, String> = emptyMap()
        IptvService(store) { _, headers ->
            seen = headers
            Http.ResponseMeta(code = 200, etag = "abc", lastModified = "Thu, 9 Dec 2026 00:00:00 GMT", body = sampleM3u)
        }.refresh("https://x/cn.m3u")

        assertEquals("abc", seen["If-None-Match"])
        assertEquals("Thu, 9 Dec 2026 00:00:00 GMT", seen["If-Modified-Since"])
    }

    @Test
    fun `concurrent refreshes keep every source's cache entry`() = runBlocking {
        // 多源自定义源上线后，内置源与 N 个自定义源是并发拉的。若缓存是
        // 「各源读旧快照 → 改一项 → 整表写回」，最后写的那次会把别的源覆盖掉，
        // 磁盘上只剩一条。这里钉住「并发写不丢更新」。
        val storeFile = File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_multi_${System.nanoTime()}.json")
        val store = JsonStore(storeFile)
        val service = IptvService(store) { url, _ ->
            Http.ResponseMeta(code = 200, etag = "etag-$url", lastModified = "L", body = sampleM3u)
        }
        val urls = (1..4).map { "https://x/src$it.m3u" }

        coroutineScope {
            urls.map { u -> async { service.refresh(u) } }.awaitAll()
        }

        val cacheSerializer = MapSerializer(String.serializer(), IptvService.CacheEntry.serializer())
        val cached = store.read(cacheSerializer, emptyMap())

        assertEquals("四个源都要留在缓存里（并发写不能互相覆盖）", 4, cached.size)
        urls.forEach { assertTrue("缓存缺少 $it", cached.containsKey(it)) }
    }

    @Test
    fun `cache keeps at most MAX_CACHED_SOURCES entries and evicts the oldest`() = runBlocking {
        // 自定义源可以无限添加，而单条 world 源原文就有 2MB。没有上限的话
        // iptv_cache.json 会一路膨胀，每次刷新都要整表反序列化。
        // 这里钉住「超出上限时淘汰最久没抓过的那条，且新写入的一定留下」。
        val storeFile = File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_cap_${System.nanoTime()}.json")
        val store = JsonStore(storeFile)
        val serializer = MapSerializer(String.serializer(), IptvService.CacheEntry.serializer())

        // 预置满额老缓存，fetchedAt 递增（old1 最老）
        val seeded = (1..IptvService.MAX_CACHED_SOURCES).associate { i ->
            val url = "https://x/old$i.m3u"
            url to IptvService.CacheEntry(
                url = url,
                etag = "etag-$i",
                lastModified = "L",
                text = sampleM3u,
                fetchedAt = 1_000L + i,
            )
        }
        store.write(serializer, seeded)

        IptvService(store) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "new", lastModified = "L", body = sampleM3u)
        }.refresh("https://x/new.m3u")

        val cached = store.read(serializer, emptyMap())
        assertEquals(IptvService.MAX_CACHED_SOURCES, cached.size)
        assertTrue("刚写入的源不能被自己挤掉", cached.containsKey("https://x/new.m3u"))
        assertTrue("最久没抓的源应被淘汰", !cached.containsKey("https://x/old1.m3u"))
        assertTrue("次老的源应保留", cached.containsKey("https://x/old2.m3u"))
    }

    @Test
    fun `2xx html error page without cache reports empty and does not cache`() = runBlocking {
        // 源站挂了返回 200 + HTML 错误页：解析不出频道，必须报 ERR_EMPTY（不能 error=0）
        val storeFile = File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_html_${System.nanoTime()}.json")
        val store = JsonStore(storeFile)
        val r = IptvService(store) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "bad", lastModified = "L", body = "<html><body>502 Bad Gateway</body></html>")
        }.refresh("https://x/cn.m3u")

        assertTrue(r.channels.isEmpty())
        assertEquals(IptvService.ERR_EMPTY, r.error)
        assertEquals(false, r.stale)
        val serializer = MapSerializer(String.serializer(), IptvService.CacheEntry.serializer())
        assertTrue("坏内容不能写进缓存", store.read(serializer, emptyMap()).isEmpty())
    }

    @Test
    fun `2xx html error page keeps previous cache and falls back stale`() = runBlocking {
        // 已有好缓存时，源站返回 HTML 错误页：不能覆盖缓存，要回落旧频道并标 stale + ERR_EMPTY
        val storeFile = File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_html_fb_${System.nanoTime()}.json")
        val store = JsonStore(storeFile)
        val serializer = MapSerializer(String.serializer(), IptvService.CacheEntry.serializer())
        IptvService(store) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "good", lastModified = "L", body = sampleM3u)
        }.refresh("https://x/cn.m3u")

        val r = IptvService(store) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "bad", lastModified = "L2", body = "<html>error</html>")
        }.refresh("https://x/cn.m3u")

        assertEquals(2, r.channels.size)
        assertEquals("CCTV-1", r.channels[0].name)
        assertEquals(true, r.stale)
        assertEquals(IptvService.ERR_EMPTY, r.error)
        val cached = store.read(serializer, emptyMap())
        assertEquals("好缓存文本不能被坏内容覆盖", sampleM3u, cached["https://x/cn.m3u"]?.text)
        assertEquals("etag 也不能被覆盖", "good", cached["https://x/cn.m3u"]?.etag)
    }

    @Test
    fun `2xx empty body reports empty instead of success`() = runBlocking {
        val storeFile = File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_blank_${System.nanoTime()}.json")
        val r = IptvService(JsonStore(storeFile)) { _, _ ->
            Http.ResponseMeta(code = 200, body = "")
        }.refresh("https://x/cn.m3u")
        assertTrue(r.channels.isEmpty())
        assertEquals(IptvService.ERR_EMPTY, r.error)
    }

    @Test
    fun `same source concurrent refresh is serialized and newer result wins`() = runBlocking {
        // 旧实现只在 saveCache 里加锁：请求 A 慢、请求 B 快时，A 后完成会把
        // B 的新列表 / 新 ETag 覆盖回旧值（审查 2.2.27 P2）。这里钉住同源串行。
        val storeFile = File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_race_${System.nanoTime()}.json")
        val store = JsonStore(storeFile)
        val oldM3u = "#EXTM3U\n#EXTINF:-1 ,OLD\nhttp://a/old.m3u8"
        val newM3u = "#EXTM3U\n#EXTINF:-1 ,NEW\nhttp://a/new.m3u8"
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)
        val service = IptvService(store) { _, _ ->
            when (calls.incrementAndGet()) {
                1 -> {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                    Http.ResponseMeta(code = 200, etag = "old-etag", lastModified = "L", body = oldM3u)
                }
                else -> {
                    secondStarted.complete(Unit)
                    Http.ResponseMeta(code = 200, etag = "new-etag", lastModified = "L2", body = newM3u)
                }
            }
        }
        val url = "https://x/same.m3u"
        val first = async { service.refresh(url) }
        firstStarted.await()
        val second = async { service.refresh(url) }
        delay(150)
        assertFalse("同一源的第二次刷新必须等第一次结束再发请求", secondStarted.isCompleted)

        releaseFirst.complete(Unit)
        val r1 = first.await()
        val r2 = second.await()
        assertEquals("OLD", r1.channels.single().name)
        assertEquals("NEW", r2.channels.single().name)

        val serializer = MapSerializer(String.serializer(), IptvService.CacheEntry.serializer())
        val cached = store.read(serializer, emptyMap())[url]
        assertEquals("最终缓存必须是后一次的新列表", newM3u, cached?.text)
        assertEquals("new-etag", cached?.etag)
    }

    @Test
    fun `fetch throwing exception falls back to cache`() = runBlocking {
        val storeFile = File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_throw_${System.nanoTime()}.json")
        val store = JsonStore(storeFile)
        val url = "https://x/cn.m3u"
        IptvService(store) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "good", lastModified = "L", body = sampleM3u)
        }.refresh(url)

        val r = IptvService(store) { _, _ -> throw IllegalStateException("boom") }.refresh(url)
        assertEquals(2, r.channels.size)
        assertEquals(true, r.stale)
        assertEquals(IptvService.ERR_NETWORK, r.error)
    }

    @Test
    fun `fetch throwing exception without cache reports network error`() = runBlocking {
        val store = JsonStore(File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_throw2_${System.nanoTime()}.json"))
        val r = IptvService(store) { _, _ -> throw java.io.IOException("offline") }.refresh("https://x/cn.m3u")
        assertTrue(r.channels.isEmpty())
        assertEquals(IptvService.ERR_NETWORK, r.error)
    }

    @Test
    fun `invalidate drops memo so restored cache is used on next refresh`() = runBlocking {
        val storeFile = File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_inv_${System.nanoTime()}.json")
        val store = JsonStore(storeFile)
        val url = "https://x/cn.m3u"
        val otherM3u = "#EXTM3U\n#EXTINF:-1 ,RESTORED\nhttp://a/restored.m3u8"
        val seenHeaders = mutableListOf<Map<String, String>>()
        var code = 200
        val service = IptvService(store) { _, headers ->
            seenHeaders += headers
            when (code) {
                200 -> Http.ResponseMeta(code = 200, etag = "old", lastModified = "L", body = sampleM3u)
                else -> Http.ResponseMeta(code = 304, etag = "old", lastModified = "L", body = null)
            }
        }

        // 先正常抓一次，让进程内整表缓存有旧条目
        assertEquals(2, service.refresh(url).channels.size)

        // 模拟备份恢复替磁盘换上一份不同的缓存
        val serializer = MapSerializer(String.serializer(), IptvService.CacheEntry.serializer())
        store.write(
            serializer,
            mapOf(
                url to IptvService.CacheEntry(
                    url = url,
                    etag = "restored",
                    lastModified = "L2",
                    text = otherM3u,
                    fetchedAt = System.currentTimeMillis(),
                ),
            ),
        )

        code = 304
        service.invalidate()
        val restored = service.refresh(url)

        assertEquals("恢复后应发送磁盘上的新 ETag", "restored", seenHeaders.last()["If-None-Match"])
        assertEquals("RESTORED", restored.channels.single().name)
    }
}
