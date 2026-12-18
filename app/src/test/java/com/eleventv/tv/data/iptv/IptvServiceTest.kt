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
import org.junit.Assert.assertArrayEquals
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

    /** 2.2.36 / M1：分源存储目录（每个用例独立） */
    private lateinit var dir: File

    /** 旧整表 iptv_cache.json 的序列化器（迁移/导出快照/模拟恢复用） */
    private val legacySerializer
        get() = MapSerializer(String.serializer(), IptvService.CacheEntry.serializer())

    @Before
    fun setUp() {
        val file = File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_${System.nanoTime()}.json")
        dir = File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_dir_${System.nanoTime()}").apply { mkdirs() }
        service = IptvService(JsonStore(file), dir) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "etag-1", lastModified = "2026-12-09", body = sampleM3u)
        }
    }

    @After
    fun tearDown() {
        // 分源目录每个用例独立，用完清掉；旧整表临时文件留给系统清理（沿用旧用例约定）
        dir.deleteRecursively()
    }

    /** 与 IptvService 内部一致的源文件名：SHA-256(url) + .json */
    private fun sourceFile(url: String): File {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        val hex = CharArray(digest.size * 2)
        val digits = "0123456789abcdef"
        for ((i, b) in digest.withIndex()) {
            val v = b.toInt() and 0xFF
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0F]
        }
        return File(File(dir, "iptv"), String(hex) + ".json")
    }

    private fun sourceFileCount(): Int =
        File(dir, "iptv").listFiles { f -> f != null && f.name.endsWith(".json") }?.size ?: 0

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
        IptvService(store, dir) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "abc", lastModified = "L", body = sampleM3u)
        }.refresh("https://x/cn.m3u")

        // 换 304 fetch：确认服务端未变，直接复用缓存里的 sampleM3u，返回 2 个台。
        // 304 是「确认没变」，数据是新的，stale=false（区别于网络失败才标 stale）。
        val notModified = IptvService(store, dir) { _, _ ->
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
        val notModified = IptvService(JsonStore(File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_304b_${System.nanoTime()}.json")), dir) { _, _ ->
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
        val ok = IptvService(store, dir) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "e", lastModified = "L", body = sampleM3u)
        }
        ok.refresh("https://x/cn.m3u")

        // 第二次：网络失败（code 0），但有缓存 → 回落，stale=true
        val failed = IptvService(store, dir) { _, _ ->
            Http.ResponseMeta(code = 0)
        }
        val r = failed.refresh("https://x/cn.m3u")
        assertEquals(2, r.channels.size)
        assertEquals(true, r.stale)
        assertEquals(IptvService.ERR_NETWORK, r.error)
    }

    @Test
    fun `network failure without cache returns empty`() = runBlocking {
        val service = IptvService(JsonStore(File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_none_${System.nanoTime()}.json")), dir) { _, _ ->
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
        IptvService(store, dir) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "abc", lastModified = "Thu, 9 Dec 2026 00:00:00 GMT", body = sampleM3u)
        }.refresh("https://x/cn.m3u")

        // 第二次：捕获传入的 headers，断言带上了条件请求头
        var seen: Map<String, String> = emptyMap()
        IptvService(store, dir) { _, headers ->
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
        val service = IptvService(store, dir) { url, _ ->
            Http.ResponseMeta(code = 200, etag = "etag-$url", lastModified = "L", body = sampleM3u)
        }
        val urls = (1..4).map { "https://x/src$it.m3u" }

        coroutineScope {
            urls.map { u -> async { service.refresh(u) } }.awaitAll()
        }

        val cachedUrls = service.cachedUrls()
        assertEquals("四个源都要留在缓存里（并发写不能互相覆盖）", 4, cachedUrls.size)
        urls.forEach { url ->
            assertTrue("缓存缺少 $url", url in cachedUrls)
            assertEquals("分源文件里应是该源自己的原文", sampleM3u, service.cachedEntry(url)?.text)
        }
        assertEquals("每个源一个分源文件", 4, sourceFileCount())
    }

    @Test
    fun `cache keeps at most MAX_CACHED_SOURCES entries and evicts the oldest`() = runBlocking {
        // 自定义源可以无限添加，而单条 world 源原文就有 2MB。没有上限的话
        // iptv_cache.json 会一路膨胀，每次刷新都要整表反序列化。
        // 这里钉住「超出上限时淘汰最久没抓过的那条，且新写入的一定留下」。
        val storeFile = File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_cap_${System.nanoTime()}.json")
        val store = JsonStore(storeFile)
        // 预置满额老缓存（旧整表模拟升级迁移），fetchedAt 递增（old1 最老）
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
        store.write(legacySerializer, seeded)

        val svc = IptvService(store, dir) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "new", lastModified = "L", body = sampleM3u)
        }
        svc.refresh("https://x/new.m3u")

        val cached = svc.cachedUrls()
        assertEquals(IptvService.MAX_CACHED_SOURCES, cached.size)
        assertTrue("刚写入的源不能被自己挤掉", "https://x/new.m3u" in cached)
        assertTrue("最久没抓的源应被淘汰", "https://x/old1.m3u" !in cached)
        assertTrue("次老的源应保留", "https://x/old2.m3u" in cached)
        assertEquals("淘汰源的缓存文件要被删掉，目录里只剩上限个数", IptvService.MAX_CACHED_SOURCES, sourceFileCount())
        assertTrue("被淘汰源的文件应已删除", !sourceFile("https://x/old1.m3u").exists())
        assertTrue("未淘汰源的文件仍在", sourceFile("https://x/old2.m3u").exists())
    }

    @Test
    fun `2xx html error page without cache reports empty and does not cache`() = runBlocking {
        // 源站挂了返回 200 + HTML 错误页：解析不出频道，必须报 ERR_EMPTY（不能 error=0）
        val storeFile = File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_html_${System.nanoTime()}.json")
        val store = JsonStore(storeFile)
        val svc = IptvService(store, dir) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "bad", lastModified = "L", body = "<html><body>502 Bad Gateway</body></html>")
        }
        val r = svc.refresh("https://x/cn.m3u")

        assertTrue(r.channels.isEmpty())
        assertEquals(IptvService.ERR_EMPTY, r.error)
        assertEquals(false, r.stale)
        assertTrue("坏内容不能写进缓存", svc.cachedUrls().isEmpty())
        assertEquals("也不应留下分源文件", 0, sourceFileCount())
    }

    @Test
    fun `2xx html error page keeps previous cache and falls back stale`() = runBlocking {
        // 已有好缓存时，源站返回 HTML 错误页：不能覆盖缓存，要回落旧频道并标 stale + ERR_EMPTY
        val storeFile = File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_html_fb_${System.nanoTime()}.json")
        val store = JsonStore(storeFile)
        IptvService(store, dir) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "good", lastModified = "L", body = sampleM3u)
        }.refresh("https://x/cn.m3u")

        val svc = IptvService(store, dir) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "bad", lastModified = "L2", body = "<html>error</html>")
        }
        val r = svc.refresh("https://x/cn.m3u")

        assertEquals(2, r.channels.size)
        assertEquals("CCTV-1", r.channels[0].name)
        assertEquals(true, r.stale)
        assertEquals(IptvService.ERR_EMPTY, r.error)
        val cached = svc.cachedEntry("https://x/cn.m3u")
        assertEquals("好缓存文本不能被坏内容覆盖", sampleM3u, cached?.text)
        assertEquals("etag 也不能被覆盖", "good", cached?.etag)
    }

    @Test
    fun `2xx empty body reports empty instead of success`() = runBlocking {
        val storeFile = File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_blank_${System.nanoTime()}.json")
        val r = IptvService(JsonStore(storeFile), dir) { _, _ ->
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
        val service = IptvService(store, dir) { _, _ ->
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

        val cached = service.cachedEntry(url)
        assertEquals("最终缓存必须是后一次的新列表", newM3u, cached?.text)
        assertEquals("new-etag", cached?.etag)
    }

    @Test
    fun `fetch throwing exception falls back to cache`() = runBlocking {
        val storeFile = File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_throw_${System.nanoTime()}.json")
        val store = JsonStore(storeFile)
        val url = "https://x/cn.m3u"
        IptvService(store, dir) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "good", lastModified = "L", body = sampleM3u)
        }.refresh(url)

        val r = IptvService(store, dir) { _, _ -> throw IllegalStateException("boom") }.refresh(url)
        assertEquals(2, r.channels.size)
        assertEquals(true, r.stale)
        assertEquals(IptvService.ERR_NETWORK, r.error)
    }

    @Test
    fun `fetch throwing exception without cache reports network error`() = runBlocking {
        val store = JsonStore(File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_throw2_${System.nanoTime()}.json"))
        val r = IptvService(store, dir) { _, _ -> throw java.io.IOException("offline") }.refresh("https://x/cn.m3u")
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
        val service = IptvService(store, dir) { _, headers ->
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

    // ---- 2.2.36 / M1：按源存储 + 旧整表迁移 + 备份快照 ----

    @Test
    fun `legacy cache migrates into per-source files and keeps legacy untouched`() = runBlocking {
        val store = JsonStore(File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_migrate_${System.nanoTime()}.json"))
        val urlA = "https://x/legacy_a.m3u"
        val urlB = "https://x/legacy_b.m3u"
        val legacyMap = mapOf(
            urlA to IptvService.CacheEntry(urlA, "etag-a", "L1", sampleM3u, 111L),
            urlB to IptvService.CacheEntry(urlB, "etag-b", "L2", sampleM3u, 222L),
        )
        store.write(legacySerializer, legacyMap)
        val legacyBefore = store.path.readBytes()

        var seen: Map<String, String> = emptyMap()
        val svc = IptvService(store, dir) { _, headers ->
            seen = headers
            Http.ResponseMeta(code = 304)
        }
        val r = svc.refresh(urlA)

        assertEquals(2, r.channels.size)
        assertEquals(false, r.stale)
        assertEquals("迁移后 304 仍带出旧 ETag", "etag-a", seen["If-None-Match"])
        assertArrayEquals("旧 iptv_cache.json 保留原样（只读备份）", legacyBefore, store.path.readBytes())
        assertTrue("应生成索引", File(dir, "iptv_index.json").exists())
        assertEquals("两个源各一个分源文件", 2, sourceFileCount())
        assertTrue(sourceFile(urlA).exists())
        assertTrue(sourceFile(urlB).exists())

        // 新实例（新进程）直接用迁移后的分文件，并且未刷新源 B 的 ETag 也在
        val svc2 = IptvService(store, dir) { _, headers ->
            seen = headers
            Http.ResponseMeta(code = 304)
        }
        val r2 = svc2.refresh(urlB)
        assertEquals(2, r2.channels.size)
        assertEquals("etag-b", seen["If-None-Match"])
    }

    @Test
    fun `refreshing one source only rewrites that source file`() = runBlocking {
        val store = JsonStore(File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_persrc_${System.nanoTime()}.json"))
        val urlOne = "https://x/one.m3u"
        val urlTwo = "https://x/two.m3u"
        var version = 1
        val svc = IptvService(store, dir) { url, _ ->
            val m3u = if (url == urlOne) sampleM3u else "#EXTM3U\n#EXTINF:-1 ,V$version\nhttp://a/v$version.m3u8\n"
            Http.ResponseMeta(code = 200, etag = "e$version", lastModified = "L$version", body = m3u)
        }
        svc.refresh(urlOne)
        svc.refresh(urlTwo)
        val fileOne = sourceFile(urlOne)
        val fileTwo = sourceFile(urlTwo)
        assertTrue(fileOne.exists() && fileTwo.exists())
        val marker = 1_234_567_890_000L
        assertTrue(fileOne.setLastModified(marker))

        // 只刷新源 2（新内容）：源 1 的文件不该被重写 / 触碰
        version = 2
        svc.refresh(urlTwo)

        assertEquals("刷新源 2 时源 1 的缓存文件不应被改写", marker, fileOne.lastModified())
        assertTrue("源 2 应更新到新内容", svc.cachedEntry(urlTwo)?.text?.contains("V2") == true)
        assertEquals("源 1 原文保持不变", sampleM3u, svc.cachedEntry(urlOne)?.text)
    }

    @Test
    fun `export snapshot writes combined legacy and restore reimports only restored sources`() = runBlocking {
        val store = JsonStore(File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_snap_${System.nanoTime()}.json"))
        val urlA = "https://x/snap_a.m3u"
        val urlB = "https://x/snap_b.m3u"
        val urlC = "https://x/snap_c.m3u"
        var seen: Map<String, String> = emptyMap()
        val svc = IptvService(store, dir) { url, headers ->
            seen = headers
            Http.ResponseMeta(code = 200, etag = "e-$url", lastModified = "L", body = sampleM3u)
        }
        svc.refresh(urlA)
        svc.refresh(urlB)
        assertFalse("日常刷新不应触碰旧整表", store.path.exists())

        // 导出前物化：旧整表包含全部源的最新原文（备份仍只含旧文件名）
        assertTrue(svc.exportLegacySnapshot())
        val snapshot = store.read(legacySerializer, emptyMap())
        assertEquals(setOf(urlA, urlB), snapshot.keys)
        assertEquals(sampleM3u, snapshot[urlA]?.text)
        assertEquals("e-$urlA", snapshot[urlA]?.etag)

        // 模拟恢复另一份备份：旧整表被换成只含 C 的版本；分源目录仍是 A/B
        val cM3u = "#EXTM3U\n#EXTINF:-1 ,C\nhttp://a/c.m3u8\n"
        store.write(legacySerializer, mapOf(urlC to IptvService.CacheEntry(urlC, "e-c", "L", cM3u, 999L)))

        svc.invalidate()
        val r = svc.refresh(urlC)

        assertEquals("恢复后的源 C 应能直接命中缓存（带上它的 ETag）", "e-c", seen["If-None-Match"])
        assertEquals(2, r.channels.size)
        assertEquals(setOf(urlC), svc.cachedUrls())
        assertEquals("恢复前残留的分源文件要清掉，只剩恢复回来的源", 1, sourceFileCount())
        assertFalse("恢复前的源 A 不应再存在", sourceFile(urlA).exists())
    }

    @Test
    fun `invalidate without legacy clears runtime sources`() = runBlocking {
        val store = JsonStore(File(System.getProperty("java.io.tmpdir"), "eleventv_iptv_test_nolegacy_${System.nanoTime()}.json"))
        val url = "https://x/no_legacy.m3u"
        val svc = IptvService(store, dir) { _, _ ->
            Http.ResponseMeta(code = 200, etag = "e", lastModified = "L", body = sampleM3u)
        }
        svc.refresh(url)
        assertEquals(setOf(url), svc.cachedUrls())
        assertFalse("没有写过旧整表", store.path.exists())

        // 恢复了一份不含直播缓存的备份：invalidate 后不能留着恢复前的分源缓存
        svc.invalidate()
        assertTrue("备份里没有直播缓存时恢复应清掉运行期源", svc.cachedUrls().isEmpty())
        assertEquals(0, sourceFileCount())
    }
}
