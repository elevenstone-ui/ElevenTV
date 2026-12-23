package com.eleventv.tv.data.store

import com.eleventv.tv.data.scan.ScanSnapshot
import com.eleventv.tv.data.util.PerfStats
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    /** 内存假持久化：行为对齐 SqliteScanIndexPersistence 的对外语义（2.3.10：拆列 + 元数据同事务） */
    private class FakePersistence : ScanIndexPersistence {
        /** dirKey → meta JSON（= F-30 拆分后的轻列） */
        val rows = LinkedHashMap<String, String>()
        /** dirKey → files JSON（= F-30 拆分后的重列，只有 loadDirFiles/回放时才读） */
        val files = LinkedHashMap<String, String>()
        val meta = HashMap<String, String>()
        var initialized = false
        var failApply = false
        var failRewrite = false
        var failLoad = false
        var closed = false
        var applyCalls = 0
        var rewriteCalls = 0
        var filesLoadCalls = 0
        var lastUpserts: List<Pair<String, String>> = emptyList()
        var lastDeletes: List<String> = emptyList()
        var lastApplyMeta: Map<String, String>? = null
        var lastRewriteMeta: Map<String, String>? = null

        override fun loadDirMetas(): Map<String, String>? {
            if (failLoad) throw IllegalStateException("模拟读取失败")
            if (!initialized) return null
            return rows.toMap()
        }

        override fun loadDirFiles(dirKey: String): String? {
            filesLoadCalls++
            return files[dirKey]
        }

        override fun getMeta(key: String): String? = meta[key]

        override fun applyChange(
            upserts: List<Pair<String, ScanDirPayload>>,
            deletes: List<String>,
            meta: Map<String, String>,
        ): Boolean {
            applyCalls++
            lastUpserts = upserts.map { it.first to it.second.metaJson }
            lastDeletes = deletes
            lastApplyMeta = meta
            if (failApply) return false
            for (k in deletes) {
                rows.remove(k)
                files.remove(k)
            }
            for ((k, v) in upserts) {
                rows[k] = v.metaJson
                files[k] = v.filesJson
            }
            this.meta.putAll(meta)   // 模拟同一事务：行与元数据一起成功/失败
            return true
        }

        override fun rewriteAll(dirs: List<Pair<String, ScanDirPayload>>, meta: Map<String, String>): Boolean {
            rewriteCalls++
            lastRewriteMeta = meta
            if (failRewrite) return false
            rows.clear()
            files.clear()
            for ((k, v) in dirs) {
                rows[k] = v.metaJson
                files[k] = v.filesJson
            }
            initialized = true
            this.meta["initialized"] = "1"
            this.meta.putAll(meta)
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

    // ---- 2.3.10（F-20/F-22/F-23/F-24/F-30）----

    private fun dirWithFiles(fp: String, files: List<ScanSnapshot.SnapFile>, verifiedAt: Long = 0L) =
        ScanSnapshot.DirSnapshot(
            fingerprint = fp,
            files = files,
            verifiedAt = verifiedAt,
            stableRounds = 2,
        )

    private fun snapFile(name: String, size: Long = 100L, mtime: Long = 1L) =
        ScanSnapshot.SnapFile(name = name, sizeBytes = size, modifiedAt = mtime)

    @Test
    fun `legacy fallback persists full check time inside snapshot json`() {
        // F-20（审查 P3-3）：SQLite 不可用时 lastFullCheckAt 不再恒 0
        val s = ScanIndexStore(dir) { null }
        val first = snapshot("a" to dir("fp-a"))
        assertTrue(s.write(first, fullCheckAt = 5_000L))
        assertEquals(5_000L, s.lastFullCheckAt())
        val onDisk = json.decodeFromString(ScanSnapshot.serializer(), legacyFile().readText())
        assertEquals(5_000L, onDisk.lastFullCheckAt)

        // 增量轮（fullCheckAt=null）保持磁盘上的旧全检时间
        assertTrue(s.write(snapshot("b" to dir("fp-b")), fullCheckAt = null))
        assertEquals(5_000L, s.lastFullCheckAt())
        // 新一轮全检更新它
        assertTrue(s.write(snapshot("c" to dir("fp-c")), fullCheckAt = 9_000L))
        assertEquals(9_000L, s.lastFullCheckAt())
    }

    @Test
    fun `unusable empty baseline still rewrites metadata instead of early returning`() {
        // F-24（审查 P3-7）：版本作废后基线为空，本轮目录也是空时不能因 isEmpty 早退
        val fake = FakePersistence()
        val s = store(fake)
        s.write(snapshot("a" to dir("fp-a")))
        fake.meta["version"] = (ScanSnapshot.VERSION - 1).toString()
        assertFalse(s.load().usable)

        val rewritesBefore = fake.rewriteCalls
        val empty = ScanSnapshot(version = ScanSnapshot.VERSION, settingsSig = "mkv|50", dirs = emptyMap())
        assertTrue("空目录也要重建以刷新元数据", s.write(empty, fullCheckAt = null))
        assertEquals(rewritesBefore + 1, fake.rewriteCalls)
        assertEquals(ScanSnapshot.VERSION.toString(), fake.meta["version"])
        val loaded = s.load()
        assertTrue("元数据刷新后不再二次作废", loaded.usable)
        assertTrue(loaded.snapshot.dirs.isEmpty())
    }

    @Test
    fun `metadata is passed inside the row transaction and stays unchanged on failure`() {
        // F-23（审查 P3-6）：版本/签名/全检时间与行数据一起提交
        val fake = FakePersistence()
        val s = store(fake)
        assertTrue(s.write(snapshot("a" to dir("fp-a")), fullCheckAt = 1_000L))
        assertEquals(
            mapOf(
                "version" to ScanSnapshot.VERSION.toString(),
                "settings_sig" to "mkv|50",
                "last_full_check_at" to "1000",
            ),
            fake.lastRewriteMeta,
        )
        assertTrue(s.write(snapshot("a" to dir("fp-a"), "b" to dir("fp-b")), fullCheckAt = null))
        assertEquals(
            "增量轮元数据不含 last_full_check_at（不得覆盖旧值）",
            mapOf("version" to ScanSnapshot.VERSION.toString(), "settings_sig" to "mkv|50"),
            fake.lastApplyMeta,
        )
        assertEquals("1000", fake.meta["last_full_check_at"])

        // 写失败时行与元数据都不变（即元数据不再在失败后单独写）
        fake.failApply = true
        val metaBefore = fake.meta.toMap()
        assertFalse(s.write(snapshot("a" to dir("fp-a2")), fullCheckAt = 2_000L))
        assertEquals(metaBefore, fake.meta)
    }

    @Test
    fun `write byte stats match encoded payloads without re-serializing`() {
        // F-22（审查 P3-5）：写入字节数直接取自编码结果（只序列化一次）
        val fake = FakePersistence()
        val s = store(fake)
        val a = dirWithFiles("fp-a", listOf(snapFile("e01.mkv"), snapFile("e02.mkv")))
        val b = dirWithFiles("fp-b", listOf(snapFile("e03.mkv")))
        assertTrue(s.write(snapshot("a" to a, "b" to b), fullCheckAt = 1_000L))

        val encodedA = fake.rows.getValue("a").toByteArray(Charsets.UTF_8).size +
            fake.files.getValue("a").toByteArray(Charsets.UTF_8).size
        val encodedB = fake.rows.getValue("b").toByteArray(Charsets.UTF_8).size +
            fake.files.getValue("b").toByteArray(Charsets.UTF_8).size
        val before = PerfStats.snapshot()
        assertTrue(
            s.write(
                snapshot(
                    "a" to a,
                    "b" to b.copy(fingerprint = "fp-b2", files = listOf(snapFile("e04.mkv"))),
                ),
                fullCheckAt = null,
            ),
        )
        val after = PerfStats.snapshot()
        val bytes = (after[PerfStats.KEY_WRITE_BYTES] ?: 0L) - (before[PerfStats.KEY_WRITE_BYTES] ?: 0L)
        val expectedB = fake.rows.getValue("b").toByteArray(Charsets.UTF_8).size +
            fake.files.getValue("b").toByteArray(Charsets.UTF_8).size
        assertEquals("增量写只统计变化目录的编码字节", expectedB.toLong(), bytes)
        assertTrue("编码必然非空", encodedA > 0 && encodedB > 0)
        assertEquals("增量只 upsert b", listOf("b"), fake.lastUpserts.map { it.first })
    }

    @Test
    fun `load decodes only meta and resolves files lazily`() {
        // F-30（审查 四.4）：拆列后 load() 不读 files 重列
        val fake = FakePersistence()
        val aFiles = listOf(snapFile("e01.mkv", 10, 1), snapFile("e02.mkv", 20, 2))
        val a = dirWithFiles("fp-a", aFiles, verifiedAt = 7L)
        store(fake).write(snapshot("a" to a), fullCheckAt = 1_000L)
        assertTrue("写盘时 files 已存入独立列", fake.files.containsKey("a"))

        val loaded = store(fake).load()
        assertTrue(loaded.usable)
        val meta = loaded.snapshot.dirs.getValue("a")
        assertTrue("load 不解码 files（占位空 + deferred 标记）", meta.files.isEmpty() && meta.filesDeferred)
        assertEquals("fp-a", meta.fingerprint)
        assertEquals(7L, meta.verifiedAt)
        assertEquals(0, fake.filesLoadCalls)

        // 回放时才按需读 files 列
        val resolver = loaded.loadFiles
        assertTrue("SQLite 模式的 load 必须带 lazy files 解析器", resolver != null)
        assertEquals(aFiles, resolver!!("a"))
        assertEquals(1, fake.filesLoadCalls)
        assertNull("不存在/缺失的目录返回 null", resolver("missing"))
    }

    @Test
    fun `loadFilesBatch resolves multiple keys at once`() {
        // 2.4.10 审查 P3-1：回放子树时批量读取，一次调用返回多个目录的 files
        val fake = FakePersistence()
        val aFiles = listOf(snapFile("e01.mkv", 10, 1))
        val bFiles = listOf(snapFile("e02.mkv", 20, 2), snapFile("e03.mkv", 30, 3))
        store(fake).write(
            snapshot(
                "a" to dirWithFiles("fp-a", aFiles),
                "b" to dirWithFiles("fp-b", bFiles),
            ),
            fullCheckAt = 1_000L,
        )
        val loaded = store(fake).load()
        val batch = loaded.loadFilesBatch
        assertTrue("SQLite 模式的 load 必须带批量懒解析器", batch != null)
        val resolved = batch!!(listOf("a", "b", "missing"))
        assertEquals(aFiles, resolved?.get("a"))
        assertEquals(bFiles, resolved?.get("b"))
        assertFalse("缺失的目录不在结果里", resolved?.containsKey("missing") == true)
    }

    @Test
    fun `large index loads without touching heavy files column`() {
        // F-30 验收：万级目录量级的 load 只解轻列；这里用 2,000 目录 × 每目录多文件验证行为
        val fake = FakePersistence()
        val dirs = LinkedHashMap<String, ScanSnapshot.DirSnapshot>()
        for (i in 0 until 2_000) {
            dirs["k$i"] = dirWithFiles(
                "fp-$i",
                List(8) { j -> snapFile("e$j.mkv", size = 1_000L + i + j, mtime = j.toLong()) },
            )
        }
        store(fake).write(snapshot(*(dirs.map { it.key to it.value }.toTypedArray())), fullCheckAt = 1_000L)
        fake.filesLoadCalls = 0

        val loaded = store(fake).load()
        assertTrue(loaded.usable)
        assertEquals(2_000, loaded.snapshot.dirs.size)
        assertEquals("2,000 个目录的 load 一次都不读 files 列", 0, fake.filesLoadCalls)
        assertTrue(loaded.snapshot.dirs.values.all { it.filesDeferred && it.files.isEmpty() })
    }

    @Test
    fun `deferred baseline still yields zero write when nothing changed`() {
        // F-30：懒加载基线的 files 是占位空，diff 以指纹代证文件集合一致 → 无变更仍零写盘
        val fake = FakePersistence()
        val a = dirWithFiles("fp-a", listOf(snapFile("e01.mkv", 10, 1)))
        val b = dirWithFiles("fp-b", listOf(snapFile("e02.mkv", 20, 2)))
        val t0 = 1_000_000L
        val first = snapshot("a" to a.copy(verifiedAt = t0), "b" to b.copy(verifiedAt = t0))
        store(fake).write(first, fullCheckAt = t0)
        val applyBefore = fake.applyCalls
        val rewriteBefore = fake.rewriteCalls

        // 模拟重启：新 store 实例 load() 拿到的是懒加载基线（files 占位空）
        val s2 = store(fake)
        val loaded = s2.load()
        assertTrue(loaded.usable)
        assertTrue(loaded.snapshot.dirs.getValue("a").filesDeferred)
        // 扫描结果与磁盘一致（verifiedAt 阈值内刷新）
        val same = snapshot(
            "a" to a.copy(verifiedAt = t0 + 60_000L),
            "b" to b.copy(verifiedAt = t0 + 60_000L),
        )
        assertTrue(s2.write(same, fullCheckAt = null))
        assertEquals("同指纹 + 阈值内 freshness 刷新应零写盘", applyBefore, fake.applyCalls)
        assertEquals(rewriteBefore, fake.rewriteCalls)

        // 真正内容变化（指纹变）仍照常增量写
        val changed = snapshot(
            "a" to a.copy(fingerprint = "fp-a2", verifiedAt = t0 + 120_000L),
            "b" to b.copy(verifiedAt = t0 + 120_000L),
        )
        assertTrue(s2.write(changed, fullCheckAt = null))
        assertEquals(applyBefore + 1, fake.applyCalls)
        assertEquals(listOf("a"), fake.lastUpserts.map { it.first })
    }

    /** 2.4.4（审查 #4）：loadFiles 闭包与 close 并发/后续调用必须回到锁内并停用旧连接 */
    @Test
    fun `loadFiles resolver stops touching persistence after close`() {
        val fake = FakePersistence()
        val a = dirWithFiles("fp-a", listOf(snapFile("e01.mkv", 10, 1)))
        store(fake).write(snapshot("a" to a), fullCheckAt = 1_000L)

        val s = store(fake)
        val loaded = s.load()
        val resolver = loaded.loadFiles
        assertTrue("SQLite 模式必须提供懒解析器", resolver != null)
        assertEquals(a.files, resolver!!("a"))
        val callsBefore = fake.filesLoadCalls

        s.close()
        assertNull("关闭后懒解析必须安全返回 null", resolver("a"))
        assertEquals("关闭后不应再触碰旧持久化实例", callsBefore, fake.filesLoadCalls)
    }

}
