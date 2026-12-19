package com.eleventv.tv.data.store

import com.eleventv.tv.data.scan.ScanSnapshot
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [ScanIndexStore] 单测（2.3.1 / L3）：用内存假实现替身跑通迁移、增量 diff、作废重建、
 * 损坏回退、版本不符、invalidate 与全检时间戳；Android SQLite 本身由真机验证覆盖。
 */
class ScanIndexStoreTest {

    @get:Rule val tmp = TemporaryFolder()

    private lateinit var dir: File
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private val dirSerializer = ScanSnapshot.DirSnapshot.serializer()

    @org.junit.Before
    fun setUp() {
        dir = tmp.newFolder("scanidx-${System.nanoTime()}")
    }

    private fun dir(fp: String, verifiedAt: Long = 0L) = ScanSnapshot.DirSnapshot(
        fingerprint = fp,
        verifiedAt = verifiedAt,
        stableRounds = 2,
    )

    private fun snapshot(
        vararg pairs: Pair<String, ScanSnapshot.DirSnapshot>,
        sig: String = "mkv|50",
        version: Int = ScanSnapshot.VERSION,
    ) = ScanSnapshot(version = version, settingsSig = sig, dirs = linkedMapOf(*pairs))

    private fun legacyFile() = File(dir, "scan_snapshot.json")

    private fun writeLegacy(snap: ScanSnapshot, mtime: Long? = null) {
        legacyFile().writeText(json.encodeToString(ScanSnapshot.serializer(), snap))
        if (mtime != null) legacyFile().setLastModified(mtime)
    }

    /** 内存假持久化：行为对齐 SqliteScanIndexPersistence 的对外语义 */
    private class FakePersistence : ScanIndexPersistence {
        val rows = LinkedHashMap<String, String>()
        val meta = HashMap<String, String>()
        var initialized = false
        var failApply = false
        var failRewrite = false
        var failLoad = false
        var closed = false
        var applyCalls = 0
        var rewriteCalls = 0
        var lastUpserts: List<Pair<String, String>> = emptyList()
        var lastDeletes: List<String> = emptyList()

        override fun loadDirs(): Map<String, String>? {
            if (failLoad) throw IllegalStateException("模拟读取失败")
            if (!initialized) return null
            return rows.toMap()
        }

        override fun getMeta(key: String): String? = meta[key]

        override fun putMeta(key: String, value: String) {
            meta[key] = value
        }

        override fun applyChange(upserts: List<Pair<String, String>>, deletes: List<String>): Boolean {
            applyCalls++
            lastUpserts = upserts
            lastDeletes = deletes
            if (failApply) return false
            for (k in deletes) rows.remove(k)
            for ((k, v) in upserts) rows[k] = v
            return true
        }

        override fun rewriteAll(dirs: List<Pair<String, String>>): Boolean {
            rewriteCalls++
            if (failRewrite) return false
            rows.clear()
            for ((k, v) in dirs) rows[k] = v
            initialized = true
            meta["initialized"] = "1"
            return true
        }

        override fun close() {
            closed = true
        }
    }

    private fun store(fake: ScanIndexPersistence?) = ScanIndexStore(dir) { fake }

    // ---- 迁移与只读副本 ----

    @Test
    fun `legacy snapshot migrates to sqlite and old file is kept untouched`() {
        val snap = snapshot("a" to dir("fp-a"), "b" to dir("fp-b"))
        writeLegacy(snap, mtime = 1_700_000_000_000L)
        val legacyBytes = legacyFile().readBytes()
        val fake = FakePersistence()

        val loaded = store(fake).load()

        assertTrue(loaded.usable)
        assertEquals(snap, loaded.snapshot)
        assertEquals("首次迁移整表重建一次", 1, fake.rewriteCalls)
        assertEquals(setOf("a", "b"), fake.rows.keys)
        assertEquals("1", fake.meta["initialized"])
        assertEquals(ScanSnapshot.VERSION.toString(), fake.meta["version"])
        assertEquals("mkv|50", fake.meta["settings_sig"])
        assertTrue("旧文件原样保留（只读副本）", legacyBytes.contentEquals(legacyFile().readBytes()))
        assertEquals(1_700_000_000_000L, legacyFile().lastModified())

        // 新实例（模拟重启）走 db，不重复迁移
        val again = store(fake).load()
        assertTrue(again.usable)
        assertEquals(snap, again.snapshot)
        assertEquals(1, fake.rewriteCalls)
    }

    @Test
    fun `no legacy file starts with empty usable index`() {
        val fake = FakePersistence()
        val loaded = store(fake).load()
        assertTrue(loaded.usable)
        assertTrue(loaded.snapshot.dirs.isEmpty())
        assertEquals(0, fake.rewriteCalls)
    }

    // ---- 增量写 ----

    @Test
    fun `first write does full rewrite, later writes only diff`() {
        val fake = FakePersistence()
        val s = store(fake)
        val first = snapshot("a" to dir("fp-a"), "b" to dir("fp-b"))

        assertTrue(s.write(first, fullCheckAt = 1_000L))
        assertEquals("首次写入整表重建", 1, fake.rewriteCalls)
        assertEquals(0, fake.applyCalls)
        assertEquals("1000", fake.meta["last_full_check_at"])

        // 第二轮：a 不变、b 变化、c 新增
        val second = snapshot("a" to dir("fp-a"), "b" to dir("fp-b2"), "c" to dir("fp-c"))
        assertTrue(s.write(second, fullCheckAt = null))
        assertEquals("增量写走 applyChange", 1, fake.applyCalls)
        assertEquals("只写变化的 b 和新增的 c", listOf("b", "c"), fake.lastUpserts.map { it.first })
        assertTrue(fake.lastDeletes.isEmpty())
        assertEquals("增量轮不刷新全检时间", "1000", fake.meta["last_full_check_at"])
        assertEquals(setOf("a", "b", "c"), fake.rows.keys)
    }

    @Test
    fun `identical snapshot writes nothing`() {
        val fake = FakePersistence()
        val s = store(fake)
        val snap = snapshot("a" to dir("fp-a"))
        s.write(snap, fullCheckAt = 1_000L)
        val applyBefore = fake.applyCalls
        val rewriteBefore = fake.rewriteCalls

        assertTrue("无变更且不更新全检时间应零写盘", s.write(snap, fullCheckAt = null))
        assertEquals(applyBefore, fake.applyCalls)
        assertEquals(rewriteBefore, fake.rewriteCalls)
    }

    @Test
    fun `pure verifiedAt refresh within interval writes nothing on stable index`() {
        // 复现真机每轮扫描的行为：内容与 stableRounds 都不变，只有叶子 verifiedAt 刷成当前时间
        val fake = FakePersistence()
        val s = store(fake)
        val t0 = 1_000_000_000_000L
        val first = snapshot("a" to dir("fp-a", verifiedAt = t0), "b" to dir("fp-b", verifiedAt = t0))
        assertTrue(s.write(first, fullCheckAt = t0))
        val applyBefore = fake.applyCalls

        // 5 分钟后：verifiedAt 全部刷新 +0.3s，但都在 12h 阈值内 → 零写盘
        val refreshed = snapshot(
            "a" to dir("fp-a", verifiedAt = t0 + 5 * 60 * 1000L),
            "b" to dir("fp-b", verifiedAt = t0 + 5 * 60 * 1000L),
        )
        assertTrue("阈值内纯刷新应零写盘", s.write(refreshed, fullCheckAt = null))
        assertEquals("不得触发 applyChange", applyBefore, fake.applyCalls)
        assertEquals("不得触发 rewriteAll", 1, fake.rewriteCalls)

        // 跨过 12h 阈值：一次 applyChange 把两行新鲜度刷新落盘
        val stale = snapshot(
            "a" to dir("fp-a", verifiedAt = t0 + 12L * 3600 * 1000),
            "b" to dir("fp-b", verifiedAt = t0 + 12L * 3600 * 1000),
        )
        assertTrue(s.write(stale, fullCheckAt = null))
        assertEquals("跨阈值刷新一次", applyBefore + 1, fake.applyCalls)
        assertEquals(setOf("a", "b"), fake.lastUpserts.map { it.first }.toSet())
        assertTrue(fake.lastDeletes.isEmpty())
    }

    @Test
    fun `content change always writes even when verifiedAt refresh is merged`() {
        val fake = FakePersistence()
        val s = store(fake)
        val t0 = 1_000_000_000_000L
        s.write(
            snapshot(
                "a" to dir("fp-a", verifiedAt = t0),
                "b" to dir("fp-b", verifiedAt = t0),
                "c" to dir("fp-c", verifiedAt = t0),
            ),
            fullCheckAt = t0,
        )
        val applyBefore = fake.applyCalls
        // 只有 b 内容变化；a/c 只刷新 verifiedAt（阈值内）→ 只 upsert b
        assertTrue(
            s.write(
                snapshot(
                    "a" to dir("fp-a", verifiedAt = t0 + 60_000L),
                    "b" to dir("fp-b2", verifiedAt = t0 + 60_000L),
                    "c" to dir("fp-c", verifiedAt = t0 + 60_000L),
                ),
                fullCheckAt = null,
            ),
        )
        assertEquals(applyBefore + 1, fake.applyCalls)
        assertEquals("只写内容变化的目录", listOf("b"), fake.lastUpserts.map { it.first })
    }

    @Test
    fun `disappeared dirs are deleted in incremental write`() {
        val fake = FakePersistence()
        val s = store(fake)
        s.write(snapshot("a" to dir("fp-a"), "b" to dir("fp-b"), "c" to dir("fp-c")))
        s.write(snapshot("a" to dir("fp-a")))
        assertEquals(listOf("b", "c"), fake.lastDeletes)
        assertEquals(setOf("a"), fake.rows.keys)
    }

    @Test
    fun `fullCheckAt alone triggers a write`() {
        val fake = FakePersistence()
        val s = store(fake)
        val snap = snapshot("a" to dir("fp-a"))
        s.write(snap)
        val applyBefore = fake.applyCalls

        // 目录树没变，但定期全检到期要刷新时间戳——必须落盘，不能被 isEmpty 短路
        assertTrue(s.write(snap, fullCheckAt = 9_999L))
        assertEquals("刷新全检时间仍要一次 applyChange（带时间戳）", applyBefore + 1, fake.applyCalls)
        assertEquals("9999", fake.meta["last_full_check_at"])
    }

    // ---- 作废重建 / 损坏回退 / 版本不符 ----

    @Test
    fun `incompatible version yields unusable index and forces rewrite on next write`() {
        val fake = FakePersistence()
        val s = store(fake)
        s.write(snapshot("a" to dir("fp-a")))
        // 模拟旧版本元数据
        fake.meta["version"] = (ScanSnapshot.VERSION - 1).toString()

        val loaded = s.load()
        assertFalse("版本不符必须作废", loaded.usable)
        assertTrue(loaded.snapshot.dirs.isEmpty())

        // 下一轮写入因基线作废走整表重建
        val rewriteBefore = fake.rewriteCalls
        s.write(snapshot("b" to dir("fp-b")))
        assertEquals("基线作废后整表重建", rewriteBefore + 1, fake.rewriteCalls)
    }

    @Test
    fun `corrupt row yields unusable index without touching disk`() {
        val fake = FakePersistence()
        val s = store(fake)
        s.write(snapshot("good" to dir("fp-good")))
        val snapshotBefore = fake.rows.toMap()
        fake.rows["bad"] = "{not json"

        val loaded = s.load()
        assertFalse("坏行必须作废", loaded.usable)
        assertEquals("不主动改磁盘，等下次全量覆盖", snapshotBefore + ("bad" to "{not json"), fake.rows)
    }

    @Test
    fun `load failure falls back to legacy json mode`() {
        val snap = snapshot("a" to dir("fp-a"))
        writeLegacy(snap)
        val fake = FakePersistence().apply { failLoad = true }
        val loaded = store(fake).load()
        // 读失败回退到旧 JSON：仍能读到迁移源内容，应用可用
        assertTrue(loaded.usable)
        assertEquals(snap, loaded.snapshot)
    }

    @Test
    fun `sqlite open failure falls back to legacy json for read and write`() {
        val snap = snapshot("a" to dir("fp-a"))
        writeLegacy(snap)
        val s = ScanIndexStore(dir) { null } // 打不开 SQLite

        assertEquals(snap, s.load().snapshot)
        assertTrue(s.write(snapshot("b" to dir("fp-b"))))
        val onDisk = json.decodeFromString(ScanSnapshot.serializer(), legacyFile().readText())
        assertEquals(listOf("b"), onDisk.dirs.keys.toList())
    }

    // ---- 作废 / 全检时间 / 关闭 ----

    @Test
    fun `invalidate clears dirs and resets full check clock`() {
        val fake = FakePersistence()
        val s = store(fake)
        s.write(snapshot("a" to dir("fp-a"), "b" to dir("fp-b")), fullCheckAt = 5_000L)
        assertEquals("5000", fake.meta["last_full_check_at"])

        assertTrue(s.invalidate())
        assertTrue(fake.rows.isEmpty())
        assertEquals("0", fake.meta["last_full_check_at"])
        val loaded = s.load()
        assertTrue(loaded.usable)
        assertTrue(loaded.snapshot.dirs.isEmpty())
        assertEquals(0L, s.lastFullCheckAt())
    }

    @Test
    fun `failed write does not advance diff baseline`() {
        val fake = FakePersistence()
        val s = store(fake)
        s.write(snapshot("a" to dir("fp-a")))
        fake.failApply = true

        assertFalse(s.write(snapshot("b" to dir("fp-b"))))
        fake.failApply = false
        // 基线仍是 a；这次写入 b，应同时删 a 增 b（而不是把 b 当已知 unchanged）
        s.write(snapshot("b" to dir("fp-b")))
        assertEquals(listOf("a"), fake.lastDeletes)
        assertEquals(listOf("b"), fake.lastUpserts.map { it.first })
    }

    @Test
    fun `close resets state and reopens lazily`() {
        val fake = FakePersistence()
        val s = store(fake)
        s.write(snapshot("a" to dir("fp-a")))
        s.close()
        assertTrue(fake.closed)

        val loaded = s.load()
        assertEquals(listOf("a"), loaded.snapshot.dirs.keys.toList())
    }
}
