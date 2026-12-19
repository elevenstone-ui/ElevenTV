package com.eleventv.tv.data.iptv

import com.eleventv.tv.data.store.JsonStore
import com.eleventv.tv.data.util.PerfStats
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * [LiveProbeService] 的纯逻辑单测。
 *
 * 用临时 [JsonStore] + 假探测函数，不起真机、不碰真网，钉住：
 * - 新鲜缓存不重探（进直播页不会对上千台重发请求）
 * - 过期缓存重探（源可能恢复/挂掉）
 * - 结果增量回调（UI 才能「边探边消失」）
 * - 结果落盘（下次启动不用重探）
 */
class LiveProbeServiceTest {

    private lateinit var file: File
    private lateinit var store: JsonStore

    @Before
    fun setUp() {
        file = File.createTempFile("live_probe_test", ".json").apply { delete() }
        store = JsonStore(file)
    }

    @After
    fun tearDown() {
        file.delete()
    }

    private fun ch(id: String, url: String = "http://x/$id.m3u8") =
        LiveChannel(id = id, name = id, url = url)

    /** 与 service 内部用的是同一种 Map 序列化，用于预置 / 校验缓存文件 */
    private val probeMapSerializer = MapSerializer(String.serializer(), ProbeEntry.serializer())

    @Test
    fun `older run finishing after a newer run does not overwrite the cache`() = runBlocking {
        // 2.3.9（审查 P2-6 表 P2-2）：停止探测是协作式取消，旧 Job 收尾可能晚于新一批 run。
        // 旧 run 不得把新 run 已写入的缓存整表盖回自己的旧快照。
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val svc = LiveProbeService(
            store = store,
            probe = { url ->
                if (url.endsWith("a.m3u8")) {
                    started.complete(Unit)
                    release.await()
                    true
                } else {
                    false
                }
            },
        )
        val job1 = launch(kotlinx.coroutines.Dispatchers.Default) {
            svc.run(listOf(ch("a"))) { _, _ -> }
        }
        assertTrue(started.await().let { true })
        // 新一批 run 启动并完成：探 b 并写整表缓存
        svc.run(listOf(ch("b"))) { _, _ -> }
        // 旧 run 收尾：归属校验应让它放弃写整表
        release.complete(Unit)
        job1.join()

        val cached = svc.cached()
        assertTrue("新 run 的结果必须还在：$cached", cached.containsKey("b"))
        assertFalse("旧 run 收尾不得把旧快照覆盖进来：$cached", cached.containsKey("a"))
    }

    @Test
    fun `fresh cache is not re-probed and is reported immediately`() = runBlocking {
        // 预置一份「刚探过」的缓存
        val now = System.currentTimeMillis()
        store.write(
            probeMapSerializer,
            mapOf(
                "a" to ProbeEntry(alive = true, at = now),
                "b" to ProbeEntry(alive = false, at = now),
            ),
        )

        var probeCalls = 0
        val service = LiveProbeService(store, probe = { probeCalls++; true })
        val results = Collections.synchronizedMap(mutableMapOf<String, Boolean>())

        service.run(listOf(ch("a"), ch("b"))) { id, alive -> results[id] = alive }

        // 一个都没重探
        assertEquals(0, probeCalls)
        // 立即拿到缓存结果
        assertEquals(true, results["a"])
        assertEquals(false, results["b"])
    }

    @Test
    fun `stale cache triggers re-probe`() = runBlocking {
        // 预置一份远超 TTL 的缓存
        val old = System.currentTimeMillis() - LiveProbeService.DEFAULT_TTL_MS - 1000
        store.write(
            probeMapSerializer,
            mapOf("a" to ProbeEntry(alive = false, at = old)),
        )

        var probeCalls = 0
        val service = LiveProbeService(store, probe = { probeCalls++; true })
        val results = Collections.synchronizedMap(mutableMapOf<String, Boolean>())

        service.run(listOf(ch("a"))) { id, alive -> results[id] = alive }

        assertEquals(1, probeCalls)
        assertEquals(true, results["a"]) // 重探结果覆盖旧的 false
    }

    @Test
    fun `results are reported incrementally and persisted`() = runBlocking {
        val service = LiveProbeService(store, probe = { url -> url.contains("good") })
        val channels = listOf(ch("g1", "http://x/good1.m3u8"), ch("bad1", "http://x/dead.m3u8"))

        val results = Collections.synchronizedMap(mutableMapOf<String, Boolean>())
        service.run(channels, concurrency = 2) { id, alive -> results[id] = alive }

        assertEquals(2, results.size)
        assertTrue(results["g1"] == true)
        assertFalse(results["bad1"] == true)

        // 落盘后，同一 service 再跑一遍不应重探（全部命中新鲜缓存）
        var probeCalls = 0
        val second = LiveProbeService(store, probe = { probeCalls++; true })
        second.run(channels) { _, _ -> }
        assertEquals(0, probeCalls)
    }

    @Test
    fun `invalidate drops the in-memory copy so the disk is re-read`() = runBlocking {
        // 备份恢复会改写 live_probe.json；restoreBackup 调 invalidate()，
        // 让进程内 memo 失效、下次按磁盘新值重探，直播页不再按恢复前的旧结果跑失效台逻辑。
        val now = System.currentTimeMillis()
        val service = LiveProbeService(store, probe = { true })
        // 先探一遍，memo 里就有了这些频道
        service.run((1..4).map { ch("v$it") }) { _, _ -> }

        // 模拟「恢复备份」：把磁盘换成另一份探测结果（频道集不同、全 alive）
        val restored = (1..4).map { "v$it" to ProbeEntry(alive = true, at = now) }.toMap()
        store.write(probeMapSerializer, restored)

        // 不 invalidate：memo 还是旧值，cached() 读不到刚写回磁盘的「全 alive」
        val stale = service.cached()
        assertEquals(4, stale.size)

        // invalidate 后强制重读磁盘
        service.invalidate()
        val fresh = service.cached()
        assertEquals(restored, fresh)
    }

    @Test
    fun `empty channel list is a no-op`() = runBlocking {
        var probeCalls = 0
        val service = LiveProbeService(store, probe = { probeCalls++; true })
        service.run(emptyList()) { _, _ -> }
        assertEquals(0, probeCalls)
    }

    @Test
    fun `cancelled run still persists the results it already has`() = runBlocking {
        // 离开直播页会 cancel 探测 Job。未到 FLUSH_EVERY 阈值时若直接抛取消，
        // 已探到的那批结果会全部丢掉，下次进页面又对同一批台重发请求。
        // 这里钉住「finally 兜底落盘」。
        val service = LiveProbeService(store, probe = { delay(40); true })
        val channels = (1..24).map { ch("c$it") }

        val job = launch { service.run(channels) { _, _ -> } }
        delay(120)          // 让前几批探完，但远不到每 100 条落盘的阈值
        job.cancelAndJoin()

        val persisted = store.read(probeMapSerializer, emptyMap())
        assertTrue("取消后应保留已探到的结果，实际 ${persisted.size} 条", persisted.isNotEmpty())
    }

    @Test
    fun `large batch with concurrent flushes persists every result`() = runBlocking {
        // 超过每 100 条落盘的阈值，且多个协程并发进入 persist 与 finally：
        // 落盘必须串行，不能出现旧快照覆盖新快照导致结果丢失（B-04）。
        val service = LiveProbeService(store, probe = { delay(2); true })
        val channels = (1..250).map { ch("p$it") }

        service.run(channels, concurrency = 8) { _, _ -> }

        assertEquals(250, service.cached().size)
        assertEquals(250, store.read(probeMapSerializer, emptyMap()).size)
    }

    @Test
    fun `probing respects concurrency limit and reports every channel`() = runBlocking {
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val seen = Collections.synchronizedSet(mutableSetOf<String>())
        val service = LiveProbeService(store, probe = { url ->
            val now = active.incrementAndGet()
            peak.accumulateAndGet(now, ::maxOf)
            delay(15)
            active.decrementAndGet()
            url.contains("ok")
        })
        val channels = (1..24).map { ch("c$it", "http://x/${if (it % 2 == 0) "ok" else "bad"}$it.m3u8") }

        service.run(channels, concurrency = 3) { id, _ -> seen += id }

        assertEquals(24, seen.size)
        assertTrue("并发探测数不应超过 concurrency=3，实际峰值 ${peak.get()}", peak.get() <= 3)
    }

    @Test
    fun `memo is not updated when persisting to disk fails`() = runBlocking {
        // 目标路径是一个非空目录 → JsonStore.write 必然失败；此时内存副本不能更新，
        // 否则界面会看到一份没落盘、下次启动就消失的探测结果。
        val dir = File.createTempFile("live_probe_baddir", "").apply { delete(); mkdirs() }
        try {
            val badTarget = File(dir, "live_probe.json").apply { mkdirs() }
            File(badTarget, "keep").writeText("x")
            val badStore = JsonStore(badTarget)
            val service = LiveProbeService(badStore, probe = { true })

            service.run(listOf(ch("x"))) { _, _ -> }

            assertTrue("写盘失败时不应更新内存副本", service.cached().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- 2.2.34 / S4：live_probe.wal 增量落盘 ----

    @Test
    fun `results are appended to wal during run and merged into table once at finish`() = runBlocking {
        val wal = File(file.parentFile, "lp_${System.nanoTime()}.wal")
        val secondStarted = CompletableDeferred<Unit>()
        val releaseSecond = CompletableDeferred<Unit>()
        val service = LiveProbeService(
            store,
            probe = { url ->
                if (url.contains("second")) {
                    secondStarted.complete(Unit)
                    releaseSecond.await()
                }
                true
            },
            walFile = wal,
        )
        val job = launch {
            service.run(
                listOf(ch("first"), ch("second", "http://x/second.m3u8")),
                concurrency = 2,
            ) { _, _ -> }
        }
        secondStarted.await()
        // 第二条还卡在 probe 里：此时第一条已追加进日志，整表还是原样
        withTimeout(5_000) {
            while (!wal.exists() || wal.length() == 0L) delay(5)
        }
        assertFalse("探测进行中不应整表写 live_probe.json", file.exists())
        assertFalse("探测进行中也不应提前更新内存副本", service.cached().containsKey("first"))

        releaseSecond.complete(Unit)
        job.join()

        val persisted = store.read(probeMapSerializer, emptyMap())
        assertEquals(setOf("first", "second"), persisted.keys)
        assertTrue(persisted.getValue("first").alive)
        assertFalse("合并完成后应清掉增量日志，实际仍存在", wal.exists())
        assertEquals(setOf("first", "second"), service.cached().keys)
    }

    @Test
    fun `wal is replayed on load with later lines winning and corrupt lines ignored`() = runBlocking {
        val wal = File(file.parentFile, "lp_replay_${System.nanoTime()}.wal")
        val now = System.currentTimeMillis()
        val base = now - 1_000
        store.write(probeMapSerializer, mapOf("old" to ProbeEntry(alive = false, at = base)))
        wal.writeText(
            buildString {
                append("old\t$base\t0\n")          // 表里本来就是 false，下面被后写覆盖成 true
                append("new\t$base\t1\n")
                append("garbage-without-tabs\n")     // 坏行
                append("badts\tnot-a-number\t1\n") // 时间戳非法
                append("badalive\t$base\tmaybe\n") // alive 非法
                append("old\t${base + 1}\t1\n")     // 同频道后写覆盖先写
                append("tail\t${base + 2}\t0")       // 最后一行没有换行也要认
            },
            Charsets.UTF_8,
        )
        var probeCalls = 0
        val service = LiveProbeService(store, probe = { probeCalls++; true }, walFile = wal)

        val cached = service.cached()
        assertEquals(setOf("old", "new", "tail"), cached.keys)
        assertTrue("后写应覆盖先写", cached.getValue("old").alive)
        assertEquals(base + 2, cached.getValue("tail").at)
        assertFalse(cached.getValue("tail").alive)

        // 日志里的结果算新鲜缓存：不重探
        service.run(listOf(ch("new"), ch("tail"))) { _, _ -> }
        assertEquals(0, probeCalls)
    }

    @Test
    fun `persist failure keeps wal for next start while memo stays unchanged`() = runBlocking {
        val dir = File.createTempFile("live_probe_wal_bad", "").apply { delete(); mkdirs() }
        try {
            val badTarget = File(dir, "live_probe.json").apply { mkdirs() }
            File(badTarget, "keep").writeText("x")
            val badStore = JsonStore(badTarget)
            val wal = File(dir, "live_probe.wal")
            val service = LiveProbeService(badStore, probe = { true }, walFile = wal)

            service.run(listOf(ch("x"))) { _, _ -> }

            assertTrue("写盘失败时不应更新内存副本", service.cached().isEmpty())
            assertTrue(
                "写盘失败时增量日志应保留供下次重放，实际 exists=${wal.exists()} len=${wal.length()}",
                wal.exists() && wal.length() > 0,
            )

            // 模拟进程重启：新实例重放日志，已探结果仍在（不用重探）
            val restarted = LiveProbeService(badStore, probe = { false }, walFile = wal)
            assertEquals(true, restarted.cached()["x"]?.alive)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `invalidate discards stale wal from before the restore`() = runBlocking {
        val wal = File(file.parentFile, "lp_inv_${System.nanoTime()}.wal")
        val now = System.currentTimeMillis()
        val service = LiveProbeService(store, probe = { true }, walFile = wal)
        service.run((1..3).map { ch("i$it") }) { _, _ -> }

        // 模拟恢复备份：整表换成另一份数据，同时磁盘上还残留恢复前的日志
        val restored = mapOf("r1" to ProbeEntry(alive = true, at = now))
        store.write(probeMapSerializer, restored)
        wal.writeText("i1\t$now\t0\nold\t$now\t1\n")

        service.invalidate()
        val fresh = service.cached()
        assertEquals(setOf("r1"), fresh.keys)
        assertFalse("invalidate 应连同旧日志一起清掉", wal.exists())
    }

    @Test
    fun `wal append failure falls back to full table persist`() = runBlocking {
        val dir = File.createTempFile("live_probe_wal_fail", "").apply { delete(); mkdirs() }
        try {
            // 日志路径是个目录 → 追加必然失败，应退回整表落盘而不是丢掉结果
            val badWal = File(dir, "live_probe.wal").apply { mkdirs() }
            val service = LiveProbeService(store, probe = { true }, walFile = badWal)

            service.run(listOf(ch("a"), ch("b"))) { _, _ -> }

            assertEquals(setOf("a", "b"), store.read(probeMapSerializer, emptyMap()).keys)
            assertEquals(setOf("a", "b"), service.cached().keys)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `wal run writes the full table only once even when probing outlasts the flush window`() = runBlocking {
        val wal = File(file.parentFile, "lp_once_${System.nanoTime()}.wal")
        val before = PerfStats.count(PerfStats.KEY_WRITE_COUNT)
        // 128 条 / 8 并发 × 150ms ≈ 2.4 秒 > 2 秒节流窗：旧实现至少整表写两次
        val service = LiveProbeService(store, probe = { delay(150); true }, walFile = wal)
        service.run((1..128).map { ch("q$it") }, concurrency = 8) { _, _ -> }

        val writes = PerfStats.count(PerfStats.KEY_WRITE_COUNT) - before
        assertEquals("探测期间只追加日志，整表应在收尾写一次", 1L, writes)
        assertEquals(128, service.cached().size)
        assertEquals(128, store.read(probeMapSerializer, emptyMap()).size)
        assertFalse(wal.exists())
    }
}
