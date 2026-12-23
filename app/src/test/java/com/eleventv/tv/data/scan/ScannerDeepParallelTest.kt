package com.eleventv.tv.data.scan

import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.MediaRoot
import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.model.StorageProtocol
import com.eleventv.tv.data.smb.SmbPool
import com.eleventv.tv.data.storage.RemoteEntry
import com.eleventv.tv.data.storage.RemoteStorage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 2.2.37：M2（多服务器/多根并发扫描）与 M4（深层目录 TTL 复查）的 JVM 集成测试。
 *
 * 通过 [Scanner] 的 `openStorage` 注入内存假存储，真实跑 `scan()` 的并发调度与 walk：
 * 统计每个目录的 list 次数/并发峰值，不需要真机与 NAS。
 */
class ScannerDeepParallelTest {

    // ---------------- 假存储与节点 ----------------

    private class FakeTreeStorage(
        private val tree: Map<String, List<RemoteEntry>>,
        private val onList: ((String) -> Unit)? = null,
    ) : RemoteStorage {
        val listed: MutableList<String> = Collections.synchronizedList(ArrayList())
        override val label: String get() = "fake"

        override fun list(path: String): List<RemoteEntry> {
            listed += path
            onList?.invoke(path)
            return tree[path] ?: throw IOException("no such dir: $path")
        }

        override fun read(path: String, maxBytes: Int): ByteArray = throw IOException("no read")
        override fun write(path: String, bytes: ByteArray) = Unit
        override fun close() = Unit
    }

    private fun dir(name: String, mtime: Long = 100L) =
        RemoteEntry(name = name, isDirectory = true, sizeBytes = 0, modifiedAt = mtime)

    private fun video(name: String, mtime: Long = 500L) =
        RemoteEntry(name = name, isDirectory = false, sizeBytes = 100_000_000L, modifiedAt = mtime)

    private fun server(
        id: String,
        roots: List<String>,
        protocol: StorageProtocol = StorageProtocol.SMB,
    ) = SmbServer(
        id = id,
        name = id,
        host = "127.0.0.1",
        port = 445,
        share = "sh",
        protocol = protocol,
        mediaRoots = roots.map { MediaRoot(it) },
    )

    private fun settings(deep: Boolean = true) = AppSettings(
        incrementalScan = true,
        incrementalDeepScan = deep,
        nfoImportEnabled = false,
    )

    /** 单服务器、单根 "R" 的扫描包装：返回 (扫描结果, 本次实际 list 过的路径集合/列表) */
    private fun scanSingle(
        tree: Map<String, List<RemoteEntry>>,
        prev: ScanSnapshot?,
        settings: AppSettings = settings(),
        now: Long = 1_000_000L,
        ttl: Long = 10_000L,
        roots: List<String> = listOf("R"),
        protocol: StorageProtocol = StorageProtocol.SMB,
        onChange: (String) -> Unit = {},
    ): Pair<ScanResult, List<String>> {
        val storage = FakeTreeStorage(tree, onChange)
        val scanner = Scanner(
            pool = SmbPool(),
            openStorage = { _, _ -> storage },
            nowMs = { now },
            deepTtlMs = ttl,
        )
        val result = runBlocking {
            scanner.scan(listOf(server("s", roots, protocol)), settings, snapshot = prev)
        }
        return result to storage.listed.toList()
    }

    // ---------------- M2：多服务器 / 多根并发 ----------------

    @Test
    fun `multi servers scan concurrently capped at two`() {
        val latch = CountDownLatch(2)
        val activeServers = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val timedOut = AtomicBoolean(false)
        val names = listOf("AlphaOne.2020.mkv", "BetaTwo.2021.mkv", "GammaThree.2022.mkv", "DeltaFour.2023.mkv")
        val servers = (1..4).map { server("s$it", listOf("R")) }
        val storages = servers.associate { srv ->
            val tree = mapOf(
                "R" to listOf(dir("S1")),
                "R/S1" to listOf(video("${srv.id}_${names[srv.id.last().digitToInt() - 1]}")),
            )
            srv.id to FakeTreeStorage(tree) { path ->
                if (path != "R") return@FakeTreeStorage
                val nowActive = activeServers.incrementAndGet()
                peak.accumulateAndGet(nowActive, ::maxOf)
                latch.countDown()
                if (!latch.await(1, TimeUnit.SECONDS)) timedOut.set(true)
                Thread.sleep(60)
                activeServers.decrementAndGet()
            }
        }
        val scanner = Scanner(
            pool = SmbPool(),
            openStorage = { srv, _ -> storages.getValue(srv.id) },
            nowMs = { 1_000_000L },
            deepTtlMs = 10_000L,
        )
        val result = runBlocking { scanner.scan(servers, settings(), snapshot = null) }

        assertFalse("并发上限为 1 时前两台无法同时在根目录上相遇", timedOut.get())
        assertEquals("同时扫描的服务器数应为上限 2", 2, peak.get())
        assertEquals("四台服务器的文件都要在结果里", 4, result.entries.size)
        assertEquals(4, result.entries.sumOf { it.files.size })
    }

    @Test
    fun `roots of one server are walked concurrently`() {
        val latch = CountDownLatch(2)
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val timedOut = AtomicBoolean(false)
        val tree = mapOf(
            "R1" to listOf(video("RootOne.2020.mkv")),
            "R2" to listOf(video("RootTwo.2021.mkv")),
        )
        val (result, _) = scanSingle(
            tree = tree,
            prev = null,
            roots = listOf("R1", "R2"),
            onChange = { path ->
                if (path == "R1" || path == "R2") {
                    val nowActive = active.incrementAndGet()
                    peak.accumulateAndGet(nowActive, ::maxOf)
                    latch.countDown()
                    if (!latch.await(1, TimeUnit.SECONDS)) timedOut.set(true)
                    Thread.sleep(50)
                    active.decrementAndGet()
                }
            },
        )
        assertFalse("两个根应能同时开始列目录", timedOut.get())
        assertEquals(2, peak.get())
        assertEquals(2, result.entries.size)
        assertEquals(2, result.entries.sumOf { it.files.size })
    }

    @Test
    fun `webdav server stays at one concurrent list even with two roots and subdirs`() {
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val tree = mapOf(
            "R1" to listOf(dir("A"), dir("B")),
            "R1/A" to listOf(video("DavOne.2020.mkv")),
            "R1/B" to listOf(video("DavTwo.2021.mkv")),
            "R2" to listOf(dir("C")),
            "R2/C" to listOf(video("DavThree.2022.mkv")),
        )
        val (result, listed) = scanSingle(
            tree = tree,
            prev = null,
            roots = listOf("R1", "R2"),
            protocol = StorageProtocol.WEBDAV,
            onChange = {
                val nowActive = active.incrementAndGet()
                peak.accumulateAndGet(nowActive, ::maxOf)
                Thread.sleep(12)
                active.decrementAndGet()
            },
        )
        assertEquals("WebDAV 每服务器必须固定 1 路串行（NAS 承受上限实测）", 1, peak.get())
        assertEquals(5, listed.size)
        assertEquals(3, result.entries.sumOf { it.files.size })
    }

    // ---------------- M4：深层目录 TTL 复查 ----------------

    private val deepTree: Map<String, List<RemoteEntry>> = mapOf(
        "R" to listOf(dir("Cat")),
        "R/Cat" to listOf(dir("Show")),
        "R/Cat/Show" to listOf(dir("Season 1")),
        "R/Cat/Show/Season 1" to listOf(video("E01.mkv")),
    )

    private fun ScanResult.totalFiles(): Int = entries.sumOf { it.files.size }

    @Test
    fun `deep folder is replayed without listing children after stable rounds within ttl`() {
        val ttl = 24 * 60 * 60 * 1000L
        val t0 = 1_000_000L

        // 第 1 轮：无快照，全量实扫四层
        val (r1, l1) = scanSingle(deepTree, null, settings(), t0, ttl)
        assertEquals(setOf("R", "R/Cat", "R/Cat/Show", "R/Cat/Show/Season 1"), l1.toSet())
        assertEquals(1, r1.totalFiles())
        val snap1 = r1.newSnapshot
        assertEquals("叶子目录本轮即完整校验", t0, snap1.dirs.getValue("s|sh|R/Cat/Show/Season 1").verifiedAt)
        assertEquals("完整扫描时父层取子层校验时间", t0, snap1.dirs.getValue("s|sh|R/Cat").verifiedAt)
        assertEquals(0, snap1.dirs.getValue("s|sh|R/Cat/Show").stableRounds)

        // 第 2 轮：指纹命中，但 Show 连续未变轮次不足 2 → 仍要列 Show；Season 是叶子走安全回放
        val (r2, l2) = scanSingle(deepTree, snap1, settings(), t0 + 1_000, ttl)
        assertEquals(setOf("R", "R/Cat", "R/Cat/Show"), l2.toSet())
        assertEquals(1, r2.totalFiles())
        val snap2 = r2.newSnapshot
        assertEquals(1, snap2.dirs.getValue("s|sh|R/Cat/Show").stableRounds)
        assertEquals("Show 本轮实扫 + 叶子回放后排满校验时间", t0 + 1_000, snap2.dirs.getValue("s|sh|R/Cat/Show").verifiedAt)

        // 第 3 轮：Show 达到连续 2 轮未变（本轮仍须再列一次，把轮次记为 2）
        val (r3, l3) = scanSingle(deepTree, snap2, settings(), t0 + 2_000, ttl)
        assertEquals(setOf("R", "R/Cat", "R/Cat/Show"), l3.toSet())
        val snap3 = r3.newSnapshot
        assertEquals(2, snap3.dirs.getValue("s|sh|R/Cat/Show").stableRounds)

        // 第 4 轮（TTL 内）：Cat（深度 1）指纹命中，Show 已连续 2 轮未变且 TTL 内 → 整棵回放
        val (r4, l4) = scanSingle(deepTree, snap3, settings(), t0 + 3_000, ttl)
        assertEquals("根与其直接子层必须照常实扫", setOf("R", "R/Cat"), l4.toSet())
        assertTrue("深层回放不得再列 Show/Season", l4.none { it.endsWith("/Show") || it.endsWith("Season 1") })
        assertEquals(1, r4.totalFiles())
        assertTrue("应记一次跳过目录", r4.skippedDirs >= 1)
        val snap4 = r4.newSnapshot
        assertEquals(
            "深层回放不改写被跳过子树的 verifiedAt（TTL 锚点保持上次完整校验时刻）",
            t0 + 2_000,
            snap4.dirs.getValue("s|sh|R/Cat/Show").verifiedAt,
        )
        assertEquals(
            "被回放子树累计一轮未变，但 2.3.3 起封顶在回放所需轮数（2），避免每轮变化破坏增量写",
            2,
            snap4.dirs.getValue("s|sh|R/Cat/Show").stableRounds,
        )
        assertEquals(
            "Cat 的 verifiedAt 取子层最弱时间（Show 还是上轮校验的）",
            t0 + 2_000,
            snap4.dirs.getValue("s|sh|R/Cat").verifiedAt,
        )

        // 第 5 轮：超过 TTL 后必须恢复逐层实扫，并刷新 verifiedAt
        val expiredAt = t0 + 2_000 + ttl + 1
        val (r5, l5) = scanSingle(deepTree, snap4, settings(), expiredAt, ttl)
        assertTrue("TTL 过期后必须重新列 Show", "R/Cat/Show" in l5)
        assertEquals(1, r5.totalFiles())
        assertEquals(
            "实扫后 verifiedAt 刷新到本轮",
            expiredAt,
            r5.newSnapshot.dirs.getValue("s|sh|R/Cat/Show").verifiedAt,
        )
        assertEquals(
            "实扫后连续未变轮次仍封顶 2",
            ScanSnapshot.MAX_STABLE_ROUNDS,
            r5.newSnapshot.dirs.getValue("s|sh|R/Cat/Show").stableRounds,
        )
    }

    @Test
    fun `deep replay is disabled by setting and by full rescan with null snapshot`() {
        val ttl = 24 * 60 * 60 * 1000L
        val t0 = 1_000_000L
        val (r1, _) = scanSingle(deepTree, null, settings(), t0, ttl)
        val (r2, _) = scanSingle(deepTree, r1.newSnapshot, settings(), t0 + 1_000, ttl)
        val (r3, _) = scanSingle(deepTree, r2.newSnapshot, settings(), t0 + 2_000, ttl)
        assertEquals(2, r3.newSnapshot.dirs.getValue("s|sh|R/Cat/Show").stableRounds)

        // 关闭「深层目录复查」：即使已稳定 2 轮也不做 TTL 回放，照常列 Show
        val (r4, l4) = scanSingle(deepTree, r3.newSnapshot, settings(deep = false), t0 + 3_000, ttl)
        assertTrue("关闭深层复查后必须继续逐层列目录", "R/Cat/Show" in l4)
        assertEquals(1, r4.totalFiles())

        // 全量重扫（快照传 null）：深层复查开启也全部实扫
        val (r5, l5) = scanSingle(deepTree, null, settings(deep = true), t0 + 4_000, ttl)
        assertEquals(setOf("R", "R/Cat", "R/Cat/Show", "R/Cat/Show/Season 1"), l5.toSet())
        assertEquals(1, r5.totalFiles())
    }

    @Test
    fun `deepSubtreeReplayable pure rules`() {
        val ttl = 10_000L
        val now = 5_000L
        val prefix = "s|sh"
        fun prev(
            showSubDirs: List<ScanSnapshot.SnapDir> = listOf(ScanSnapshot.SnapDir("Season 1", 100L)),
            showVerifiedAt: Long = 3_000L,
            showRounds: Int = 2,
            showMtime: Long = 100L,
            includeShow: Boolean = true,
        ): ScanSnapshot {
            val dirs = LinkedHashMap<String, ScanSnapshot.DirSnapshot>()
            dirs["$prefix|R/Cat"] = ScanSnapshot.DirSnapshot(
                fingerprint = "fp-cat",
                subDirs = listOf(ScanSnapshot.SnapDir("Show", showMtime)),
            )
            if (includeShow) {
                dirs["$prefix|R/Cat/Show"] = ScanSnapshot.DirSnapshot(
                    fingerprint = "fp-show",
                    subDirs = showSubDirs,
                    verifiedAt = showVerifiedAt,
                    stableRounds = showRounds,
                )
            }
            return ScanSnapshot(settingsSig = "", dirs = dirs)
        }

        // 合法深层回放
        assertTrue(deepSubtreeReplayable(prev(), prefix, "R/Cat", depth = 1, now = now, ttlMs = ttl))
        // 根（深度 0）不参与 TTL 跳过：根与直接子层每轮实扫
        assertFalse(deepSubtreeReplayable(prev(), prefix, "R/Cat", depth = 0, now = now, ttlMs = ttl))
        // TTL 过期 / 时钟回拨
        assertFalse(deepSubtreeReplayable(prev(), prefix, "R/Cat", depth = 1, now = 13_001L, ttlMs = ttl))
        assertFalse(deepSubtreeReplayable(prev(showVerifiedAt = 6_000L), prefix, "R/Cat", depth = 1, now = now, ttlMs = ttl))
        // 连续未变轮次不足
        assertFalse(deepSubtreeReplayable(prev(showRounds = 1), prefix, "R/Cat", depth = 1, now = now, ttlMs = ttl))
        // 子目录缺 mtime / 缺快照 / verifiedAt=0
        assertFalse(deepSubtreeReplayable(prev(showMtime = 0L), prefix, "R/Cat", depth = 1, now = now, ttlMs = ttl))
        assertFalse(deepSubtreeReplayable(prev(includeShow = false), prefix, "R/Cat", depth = 1, now = now, ttlMs = ttl))
        assertFalse(deepSubtreeReplayable(prev(showVerifiedAt = 0L), prefix, "R/Cat", depth = 1, now = now, ttlMs = ttl))
        // 叶子子目录不参与 TTL（由父层指纹的 mtime 直接证明未变）
        assertTrue(
            deepSubtreeReplayable(
                prev(showSubDirs = emptyList(), showVerifiedAt = 0L, showRounds = 0),
                prefix, "R/Cat", depth = 1, now = now, ttlMs = ttl,
            ),
        )
        // 根目录本身不在快照
        assertFalse(deepSubtreeReplayable(prev(), prefix, "R/Missing", depth = 1, now = now, ttlMs = ttl))
    }

    // ---------------- 2.3.10（F-30）：懒加载 files 的快照回放 ----------------

    private fun deferredSnapshot(full: ScanSnapshot): ScanSnapshot = full.copy(
        dirs = full.dirs.mapValues { (_, d) ->
            d.copy(files = emptyList()).also { it.filesDeferred = true }
        },
    )

    private fun lazyScanner(tree: Map<String, List<RemoteEntry>>): Pair<Scanner, FakeTreeStorage> {
        val storage = FakeTreeStorage(tree)
        val scanner = Scanner(
            pool = SmbPool(),
            openStorage = { _, _ -> storage },
            nowMs = { 1_000_000L },
            deepTtlMs = 10_000L,
        )
        return scanner to storage
    }

    @Test
    fun `deferred snapshot resolves files lazily and replays without listing children`() {
        val tree = mapOf(
            "R" to listOf(dir("A")),
            "R/A" to listOf(video("One.2020.mkv")),
        )
        val (first, _) = scanSingle(tree, prev = null)
        val full = first.newSnapshot
        val (scanner, storage) = lazyScanner(tree)
        val resolverCalls = AtomicInteger(0)

        val result = runBlocking {
            scanner.scan(
                listOf(server("s", listOf("R"))),
                settings(),
                snapshot = deferredSnapshot(full),
                loadSnapshotFiles = { key ->
                    resolverCalls.incrementAndGet()
                    full.dirs[key]?.files
                },
            )
        }

        assertEquals("回放的文件不能丢", 1, result.entries.sumOf { it.files.size })
        assertFalse("子目录 A 应整棵回放，不再 list", storage.listed.contains("R/A"))
        assertTrue("应按需解析过 files 列（实际 $resolverCalls 次）", resolverCalls.get() >= 1)
        val newA = result.newSnapshot.dirs.getValue("s|sh|R/A")
        assertEquals("新快照必须带完整 files 供落盘", 1, newA.files.size)
        assertFalse(newA.filesDeferred)
    }

    @Test
    fun `deferred snapshot replays through batch loader in one call`() {
        // 2.4.10 审查 P3-1：优先走批量加载器（一次加锁/一次查询），不再逐目录调用单键解析
        val tree = mapOf(
            "R" to listOf(dir("A")),
            "R/A" to listOf(video("One.2020.mkv")),
        )
        val (first, _) = scanSingle(tree, prev = null)
        val full = first.newSnapshot
        val (scanner, storage) = lazyScanner(tree)
        val batchCalls = AtomicInteger(0)
        val singleCalls = AtomicInteger(0)

        val result = runBlocking {
            scanner.scan(
                listOf(server("s", listOf("R"))),
                settings(),
                snapshot = deferredSnapshot(full),
                loadSnapshotFiles = {
                    singleCalls.incrementAndGet()
                    null
                },
                loadSnapshotFilesBatch = { keys ->
                    batchCalls.incrementAndGet()
                    keys.associateWith { key -> full.dirs[key]?.files ?: emptyList() }
                },
            )
        }

        assertEquals("回放的文件不能丢", 1, result.entries.sumOf { it.files.size })
        assertFalse("子目录 A 应整棵回放，不再 list", storage.listed.contains("R/A"))
        assertEquals("批量加载器只调用一次", 1, batchCalls.get())
        assertEquals("不应退回逐目录单键解析", 0, singleCalls.get())
    }

    @Test
    fun `deferred snapshot with unreadable files falls back to real listing without losing data`() {
        val tree = mapOf(
            "R" to listOf(dir("A")),
            "R/A" to listOf(video("One.2020.mkv")),
        )
        val (first, _) = scanSingle(tree, prev = null)
        val full = first.newSnapshot
        val (scanner, storage) = lazyScanner(tree)

        val result = runBlocking {
            scanner.scan(
                listOf(server("s", listOf("R"))),
                settings(),
                snapshot = deferredSnapshot(full),
                loadSnapshotFiles = { null },   // 模拟 files 列坏/缺
            )
        }

        assertEquals("解析不到 files 必须退回实扫，文件仍要找到", 1, result.entries.sumOf { it.files.size })
        assertTrue("应退回真实 list 子目录", storage.listed.contains("R/A"))
        assertEquals("跳过目录计数不虚报", 0, result.skippedDirs)
    }

}
