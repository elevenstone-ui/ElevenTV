package com.eleventv.tv.data.store

import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.util.PerfStats
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [LibraryStore] 单测（2.3.0 / L1）：用内存假实现替身跑通迁移、指纹再迁移、增量 diff、
 * 回退旧 JSON、坏行自愈、快照导出与备份；Android SQLite 本身由真机验证覆盖。
 */
class LibraryStoreTest {

    @get:Rule val tmp = TemporaryFolder()

    private lateinit var dir: File
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
    private val entriesSerializer = ListSerializer(LibraryEntry.serializer())

    @org.junit.Before
    fun setUp() {
        dir = tmp.newFolder("lib-${System.nanoTime()}")
    }

    private fun entry(
        id: String,
        title: String = id,
        addedAt: Long = 1L,
        files: List<com.eleventv.tv.data.model.MediaFile> = emptyList(),
    ) = LibraryEntry(
        id = id,
        kind = MediaKind.MOVIE,
        rawTitle = title,
        addedAt = addedAt,
        files = files,
    )

    private fun serialize(e: LibraryEntry): String = json.encodeToString(LibraryEntry.serializer(), e)

    private fun legacyFile() = File(dir, "library.json")

    private fun writeLegacy(entries: List<LibraryEntry>, mtime: Long? = null) {
        val f = legacyFile()
        f.writeText(json.encodeToString(entriesSerializer, entries))
        if (mtime != null) f.setLastModified(mtime)
    }

    /** 内存假持久化：行为对齐 SqliteLibraryPersistence 的对外语义 */
    private class FakePersistence : LibraryPersistence {
        val rows = LinkedHashMap<String, String>()
        val meta = HashMap<String, String>()
        var initialized = false
        var failApply = false
        var failRewrite = false
        var failSnapshot = false
        var failLoad = false
        var closed = false
        var applyCalls = 0
        var rewriteCalls = 0
        var lastUpserts: List<Pair<String, String>> = emptyList()
        var lastDeletes: List<String> = emptyList()
        var lastOrder: List<String>? = null
        var lastRewriteMeta: Map<String, String>? = null

        override fun loadRows(): List<String>? {
            if (failLoad) throw IllegalStateException("模拟读取失败")
            if (!initialized) return null
            return rows.values.toList()
        }

        override fun getMeta(key: String): String? = meta[key]

        override fun putMeta(key: String, value: String) {
            meta[key] = value
        }

        override fun applyChange(
            upserts: List<Pair<String, String>>,
            deletes: List<String>,
            order: List<String>?,
        ): Boolean {
            applyCalls++
            lastUpserts = upserts
            lastDeletes = deletes
            lastOrder = order
            if (failApply) return false
            for (id in deletes) rows.remove(id)
            for ((id, data) in upserts) rows[id] = data
            if (order != null) {
                val reordered = LinkedHashMap<String, String>()
                for (id in order) rows[id]?.let { reordered[id] = it }
                rows.clear()
                rows.putAll(reordered)
            }
            return true
        }

        override fun rewriteAll(entries: List<Pair<String, String>>, meta: Map<String, String>): Boolean {
            rewriteCalls++
            lastRewriteMeta = meta
            if (failRewrite) return false
            rows.clear()
            for ((id, data) in entries) rows[id] = data
            initialized = true
            this.meta["initialized"] = "1"
            // 2.3.10（F-23）：元数据与行数据同一事务一起生效
            this.meta.putAll(meta)
            return true
        }

        override fun snapshotTo(dest: File): Boolean {
            if (failSnapshot) return false
            dest.writeText(if (initialized) rows.values.joinToString("\n") else "UNINITIALIZED")
            return true
        }

        override fun close() {
            closed = true
        }
    }

    private fun store(fake: LibraryPersistence?) = LibraryStore(dir) { fake }

    // ---- 迁移与只读副本 ----

    @Test
    fun `legacy library_json migrates to sqlite and old file is kept untouched`() {
        val entries = listOf(entry("a", "三体"), entry("b", "沙丘"))
        writeLegacy(entries, mtime = 1_700_000_000_000L)
        val legacyBytes = legacyFile().readBytes()
        val fake = FakePersistence()

        val got = store(fake).readAll()

        assertEquals(entries, got)
        assertFalse("成功的 SQLite 路径不应处于回退模式", store(fake).isLegacyMode())
        assertEquals("首次迁移应整表重建一次", 1, fake.rewriteCalls)
        assertEquals(setOf("a", "b"), fake.rows.keys)
        assertEquals("初始化标记要写上", "1", fake.meta["initialized"])
        assertTrue("旧文件原样保留（只读副本）", legacyBytes.contentEquals(legacyFile().readBytes()))
        assertEquals("旧文件修改时间不能被迁移改动", 1_700_000_000_000L, legacyFile().lastModified())

        // 新实例（模拟重启）走 db，不重复迁移
        val again = store(fake).readAll()
        assertEquals(entries, again)
        assertEquals(1, fake.rewriteCalls)
    }

    @Test
    fun `legacy fingerprint change reimports library_json written by an older version`() {
        val first = listOf(entry("a", "旧标题"))
        writeLegacy(first, mtime = 1_700_000_000_000L)
        val fake = FakePersistence()
        store(fake).readAll()
        assertEquals(1, fake.rewriteCalls)

        // 模拟降级回旧版本（或旧版备份恢复）改写了 library.json
        val updated = listOf(entry("a", "旧版本写的新标题"), entry("b", "新增"))
        writeLegacy(updated, mtime = 1_700_000_050_000L)
        val got = store(fake).readAll()

        assertEquals(updated, got)
        assertEquals("指纹变化应重新导入一次", 2, fake.rewriteCalls)
        assertEquals(setOf("a", "b"), fake.rows.keys)

        // 指纹稳定后不再重复导入
        store(fake).readAll()
        assertEquals(2, fake.rewriteCalls)
    }

    @Test
    fun `changed but unreadable legacy keeps current db content`() {
        val first = listOf(entry("a", "原标题"))
        writeLegacy(first, mtime = 1_700_000_000_000L)
        val fake = FakePersistence()
        store(fake).readAll()

        // 文件内容被写坏 + 指纹变化：不能用坏文件覆盖正常 db，也不能把好库丢掉
        legacyFile().writeText("{broken")
        legacyFile().setLastModified(1_700_000_099_000L)
        val got = store(fake).readAll()

        assertEquals(first, got)
        assertEquals("坏文件不应触发重写", 1, fake.rewriteCalls)
        assertFalse(store(fake).isLegacyMode())
    }

    @Test
    fun `legacy migration falls back to library_json_bak when the main file is corrupt`() {
        legacyFile().writeText("not json at all")
        val bak = listOf(entry("b", "备份里的条目"))
        File(dir, "library.json.bak").writeText(json.encodeToString(entriesSerializer, bak))
        val fake = FakePersistence()

        val got = store(fake).readAll()

        assertEquals(bak, got)
        assertEquals(1, fake.rewriteCalls)
        assertEquals("主文件作为现场保留不删", "not json at all", legacyFile().readText())
    }

    @Test
    fun `migration failure falls back to writing library_json without touching it`() {
        val entries = listOf(entry("a", "旧数据"))
        writeLegacy(entries, mtime = 1_700_000_000_000L)
        val before = legacyFile().readBytes()
        val fake = FakePersistence().apply { failRewrite = true }
        val store = store(fake)

        val got = store.readAll()

        assertEquals(entries, got)
        assertTrue("迁移失败应回退旧 JSON 模式", store.isLegacyMode())
        assertTrue("回退模式不写 db", fake.rows.isEmpty())
        assertTrue("原 library.json 不能被改动", before.contentEquals(legacyFile().readBytes()))

        // 回退模式下写入仍可用：更新整份 library.json
        val next = entries + entry("c", "回退后新增")
        assertTrue(store.writeAll(next))
        assertEquals(next, store.readAll())
    }

    @Test
    fun `sqlite open failure uses legacy json storage`() {
        val entries = listOf(entry("a", "无 SQLite 环境"))
        writeLegacy(entries)
        val store = store(null)

        assertEquals(entries, store.readAll())
        assertTrue(store.isLegacyMode())
        val next = listOf(entry("a", "改过"), entry("d", "再加一条"))
        assertTrue(store.writeAll(next))
        assertEquals(next, store.readAll())
        assertEquals(
            "回退模式写的是 library.json（仍能被旧版本读取）",
            next,
            json.decodeFromString(entriesSerializer, legacyFile().readText()),
        )
    }

    @Test
    fun `corrupt db row is ignored and cleaned by a rewrite`() {
        val fake = FakePersistence().apply {
            initialized = true
            meta["initialized"] = "1"
            rows["a"] = serialize(entry("a", "好行"))
            rows["bad"] = "{not-valid-json"
            rows["c"] = serialize(entry("c", "另一条好行"))
        }
        val store = store(fake)

        val got = store.readAll()

        assertEquals(listOf("a", "c"), got.map { it.id })
        assertEquals("坏行应被清理（整表重建）", 1, fake.rewriteCalls)
        assertEquals(setOf("a", "c"), fake.rows.keys)
    }

    // ---- 增量写 ----

    @Test
    fun `first write into an empty database rewrites all rows once`() {
        val fake = FakePersistence()
        val store = store(fake)
        assertEquals(emptyList<LibraryEntry>(), store.readAll())

        val entries = listOf(entry("a"), entry("b"))
        assertTrue(store.writeAll(entries))

        assertEquals(1, fake.rewriteCalls)
        assertEquals(0, fake.applyCalls)
        assertEquals(setOf("a", "b"), fake.rows.keys)
        assertEquals(entries, store(fake).readAll())
    }

    @Test
    fun `incremental save only upserts changed or new rows and deletes removed rows`() {
        val fake = FakePersistence()
        val store = store(fake)
        val initial = listOf(entry("a", "A"), entry("b", "B"), entry("c", "C"))
        assertTrue(store.writeAll(initial))
        assertEquals(1, fake.rewriteCalls)

        val before = PerfStats.snapshot()
        val next = listOf(entry("a", "A改"), entry("c", "C"), entry("d", "D"))
        assertTrue(store.writeAll(next))

        assertEquals("不应再整表重建", 1, fake.rewriteCalls)
        assertEquals(1, fake.applyCalls)
        assertEquals("只 UPSERT 变化/新增两行", listOf("a", "d"), fake.lastUpserts.map { it.first })
        assertEquals("只 DELETE 消失的 b", listOf("b"), fake.lastDeletes)
        assertEquals("顺序变化一并重排", listOf("a", "c", "d"), fake.lastOrder)
        assertEquals(next, store(fake).readAll())

        val delta = PerfStats.delta(before)
        assertTrue("写字节只计变化行：$delta", delta.contains("json.write.count=1"))
        assertTrue("写入字节应只包含改动的两行而不是整库：$delta", delta.contains("library.rows.upserted=2"))
        assertTrue(delta.contains("library.rows.deleted=1"))

        // 相同内容再存：零写入
        val beforeNoop = PerfStats.snapshot()
        assertTrue(store.writeAll(next))
        assertEquals("相同内容不应再写库", 1, fake.applyCalls)
        assertEquals(0L, PerfStats.count(PerfStats.KEY_WRITE_COUNT) - (beforeNoop[PerfStats.KEY_WRITE_COUNT] ?: 0L))
    }

    @Test
    fun `reordering entries only updates ord without rewriting rows`() {
        val fake = FakePersistence()
        val store = store(fake)
        val initial = listOf(entry("a"), entry("b"), entry("c"))
        assertTrue(store.writeAll(initial))

        val reordered = listOf(entry("c"), entry("a"), entry("b"))
        assertTrue(store.writeAll(reordered))

        assertEquals(1, fake.applyCalls)
        assertTrue("重排不应重写任何行", fake.lastUpserts.isEmpty())
        assertTrue(fake.lastDeletes.isEmpty())
        assertEquals(listOf("c", "a", "b"), fake.lastOrder)
        assertEquals(reordered, store(fake).readAll())
    }

    @Test
    fun `apply failure keeps the old baseline and the next save retries the same diff`() {
        val fake = FakePersistence()
        val store = store(fake)
        val initial = listOf(entry("a", "A"), entry("b", "B"))
        assertTrue(store.writeAll(initial))

        val changed = listOf(entry("a", "A2"), entry("b", "B"))
        fake.failApply = true
        assertFalse("写入失败应返回 false", store.writeAll(changed))
        assertEquals("失败后磁盘仍是旧内容（fake 未改）", setOf("a", "b"), fake.rows.keys)
        assertFalse(fake.rows.getValue("a").contains("A2"))

        fake.failApply = false
        assertTrue("下一次保存应重试未落盘的差异", store.writeAll(changed))
        assertEquals(listOf("a"), fake.lastUpserts.map { it.first })
        assertTrue(fake.rows.getValue("a").contains("A2"))
    }

    @Test
    fun `empty database stays initialized after writing nothing`() {
        val fake = FakePersistence()
        val store = store(fake)
        assertEquals(emptyList<LibraryEntry>(), store.readAll())
        assertTrue(store.writeAll(emptyList()))
        assertEquals("空写不该触发整表重建", 0, fake.rewriteCalls)
        assertFalse("空写不该标记初始化", fake.initialized)
    }

    // ---- 快照 / 备份 / 重开 ----

    @Test
    fun `backup writes db copy and export snapshot is returned then recreated after close`() {
        val fake = FakePersistence()
        val store = store(fake)
        val entries = listOf(entry("a"), entry("b"))
        store.writeAll(entries)

        assertTrue(store.backup())
        assertTrue("备份文件应生成", File(dir, "library.db.bak").isFile)
        assertEquals(fake.rows.values.joinToString("\n"), File(dir, "library.db.bak").readText())

        val snap = store.exportSnapshot()
        assertTrue(snap is LibraryExportSnapshot.Ready)
        val file = (snap as LibraryExportSnapshot.Ready).file
        assertTrue(file.isFile)
        assertEquals(fake.rows.values.joinToString("\n"), file.readText())
        file.delete()

        store.close()
        assertTrue("关闭连接", fake.closed)
        // 重开后直接用 db 内容（已初始化，不会重新迁移）
        val fake2 = FakePersistence().apply {
            initialized = true
            meta["initialized"] = "1"
            rows.putAll(fake.rows)
        }
        assertEquals(entries, store(fake2).readAll())
        assertEquals(0, fake2.rewriteCalls)
    }

    @Test
    fun `snapshot failure is reported as Failed without leaving a temp file`() {
        val fake = FakePersistence().apply { failSnapshot = true }
        val store = store(fake)
        store.writeAll(listOf(entry("a")))

        assertEquals(LibraryExportSnapshot.Failed, store.exportSnapshot())
        val leftovers = dir.listFiles()?.filter { it.name.startsWith("library.db.export.") } ?: emptyList()
        assertTrue("失败时不能残留导出临时文件", leftovers.isEmpty())
    }

    @Test
    fun `concurrent export snapshots use distinct temp files`() {
        val fake = FakePersistence()
        val store = store(fake)
        store.writeAll(listOf(entry("a")))

        val s1 = store.exportSnapshot()
        val s2 = store.exportSnapshot()
        assertTrue(s1 is LibraryExportSnapshot.Ready && s2 is LibraryExportSnapshot.Ready)
        val f1 = (s1 as LibraryExportSnapshot.Ready).file
        val f2 = (s2 as LibraryExportSnapshot.Ready).file
        assertNotEquals("两次导出必须用不同的临时文件", f1.name, f2.name)
        assertTrue("第一次导出的快照不能被第二次导出删掉", f1.isFile)
        assertTrue(f2.isFile)
        f1.delete()
        f2.delete()
    }

    @Test
    fun `legacy mode reports LegacyJson for export`() {
        writeLegacy(listOf(entry("a")))
        val store = store(null)
        assertEquals(listOf(entry("a")), store.readAll())
        assertEquals(LibraryExportSnapshot.LegacyJson(legacyFile()), store.exportSnapshot())
    }

    @Test
    fun `checkpointComplete only accepts fully merged non-busy result`() {
        // 2.3.6（审查 P2-1）：PRAGMA wal_checkpoint(TRUNCATE) 返回 (busy, log, checkpointed)
        assertTrue(checkpointComplete(0, 0, 0))
        assertTrue(checkpointComplete(0, 120, 120))
        assertTrue(checkpointComplete(0, 120, 130))
        assertTrue("非 WAL 模式返回 -1/-1 视为完成", checkpointComplete(0, -1, -1))
        assertFalse("busy != 0 时主文件可能缺帧，绝不能当一致快照", checkpointComplete(1, 120, 120))
        assertFalse("未合并完（checkpointed < log）", checkpointComplete(0, 120, 119))
        assertFalse(checkpointComplete(1, 120, 0))
    }

    // ---- 2.3.8：ord 最小调整计划（审查 P2-3） ----

    @Test
    fun `planOrdAssignment keeps existing rows untouched for prepend and append`() {
        val existing = linkedMapOf("a" to 0L, "b" to 1L)
        val append = planOrdAssignment(existing, listOf("a", "b", "c", "d"))
        assertTrue("追加场景旧行不应有 ord UPDATE", append.updates.isEmpty())
        assertEquals(listOf("c" to 2L, "d" to 3L), append.inserts)

        // 前插（按 addedAt 倒序新增最新片）：新行用更小的 ord，老行完全不动
        val prepend = planOrdAssignment(existing, listOf("x", "y", "a", "b"))
        assertTrue("前插场景旧行不应有 ord UPDATE", prepend.updates.isEmpty())
        assertEquals(listOf("x" to -2L, "y" to -1L), prepend.inserts)
    }

    @Test
    fun `planOrdAssignment places new rows in gaps when possible`() {
        val existing = linkedMapOf("a" to 0L, "b" to 10L)
        val plan = planOrdAssignment(existing, listOf("a", "x", "b"))
        assertTrue(plan.updates.isEmpty())
        assertEquals(listOf("x" to 1L), plan.inserts)
        val all = mapOf("a" to 0L, "b" to 10L, "x" to 1L)
        val seq = listOf("a", "x", "b").map { all.getValue(it) }
        assertEquals("结果 ord 必须严格递增", seq.sorted(), seq)
    }

    @Test
    fun `planOrdAssignment falls back to renumber when gaps exhausted or order changes`() {
        // 空隙不足：a=0,b=1 之间插 x → 重排 b→2，x→1
        val tight = planOrdAssignment(linkedMapOf("a" to 0L, "b" to 1L), listOf("a", "x", "b"))
        assertEquals(listOf("x" to 1L), tight.inserts)
        assertEquals(listOf("b" to 2L), tight.updates)

        // 真实重排：c,a,b → 按下标重编号，只更新变化的行
        val reorder = planOrdAssignment(
            linkedMapOf("a" to 0L, "b" to 1L, "c" to 2L),
            listOf("c", "a", "b"),
        )
        assertTrue(reorder.inserts.isEmpty())
        assertEquals(setOf("a" to 1L, "b" to 2L, "c" to 0L), reorder.updates.toSet())

        // 纯删除（顺序保持）：无需任何 ord UPDATE
        val deleted = planOrdAssignment(
            linkedMapOf("a" to 0L, "b" to 1L, "c" to 2L),
            listOf("a", "c"),
        )
        assertTrue(deleted.inserts.isEmpty())
        assertTrue(deleted.updates.isEmpty())

        // 空库全新增：按下标 0..n-1
        val fresh = planOrdAssignment(emptyMap(), listOf("a", "b"))
        assertEquals(listOf("a" to 0L, "b" to 1L), fresh.inserts)
        assertTrue(fresh.updates.isEmpty())
    }

    // ---- 2.3.8：连续写失败重开/降级（审查 P2-5） ----

    @Test
    fun `persistent write failures recover by reopening the database`() {
        val failing = FakePersistence()
        val initial = listOf(entry("a", "A"))
        assertTrue(LibraryStore(dir) { failing }.writeAll(initial))

        val healthy = FakePersistence().apply {
            initialized = true
            meta["initialized"] = "1"
            rows.putAll(failing.rows)
        }
        var current: LibraryPersistence = failing
        val store = LibraryStore(dir) { current }
        assertEquals(initial, store.readAll())

        failing.failApply = true
        val changed = listOf(entry("a", "A2"))
        assertFalse(store.writeAll(changed))
        assertFalse(store.writeAll(changed))
        assertFalse("前两次失败不应降级", store.isLegacyMode())
        // 第 3 次失败触发 close + 重开：换到健康连接后本次写入成功
        current = healthy
        assertTrue("重开连接后重试应成功", store.writeAll(changed))
        assertTrue("旧连接应被关闭", failing.closed)
        assertFalse(store.isLegacyMode())
        assertFalse(store.isStorageFault())
        assertTrue(healthy.rows.values.any { it.contains("A2") })
        assertFalse("未降级时不应生成 library.json", File(dir, "library.json").exists())
    }

    @Test
    fun `persistent write failures fall back to legacy json and expose storage fault`() {
        val fake = FakePersistence()
        val store = LibraryStore(dir) { fake }
        assertTrue(store.writeAll(listOf(entry("a", "A"))))
        fake.failApply = true
        val changed = listOf(entry("a", "A2"), entry("b", "B"))

        val before = PerfStats.snapshot()
        assertFalse(store.writeAll(changed))
        assertFalse(store.writeAll(changed))
        assertTrue("第三次失败重开仍失败 → 降级旧 JSON 并成功落盘", store.writeAll(changed))

        assertTrue("应降级到 legacy 模式", store.isLegacyMode())
        assertTrue("应暴露存储异常", store.isStorageFault())
        val legacy = File(dir, "library.json")
        assertTrue("数据必须写到 library.json，避免内存/磁盘静默分叉", legacy.isFile)
        assertTrue(legacy.readText().contains("A2"))
        val delta = PerfStats.delta(before)
        assertTrue("应记录连续失败指标：$delta", delta.contains("library.write.failures=4"))
        assertTrue("应记录降级指标：$delta", delta.contains("library.write.fallback=1"))
        // 降级后的后续写入继续走旧 JSON，不再尝试 SQLite
        assertTrue(store.writeAll(listOf(entry("a", "A3"))))
        assertTrue(legacy.readText().contains("A3"))
    }

    @Test
    fun `close then reopen re-migrates when the database was reset for a legacy restore`() {
        val entries = listOf(entry("a", "恢复回来的旧库"))
        writeLegacy(entries, mtime = 1_700_000_000_000L)
        var fake = FakePersistence()
        val store = LibraryStore(dir) { fake }
        store.readAll()
        assertEquals(1, fake.rewriteCalls)

        // 模拟恢复旧版备份：关闭连接、db 文件被丢弃（用全新 fake 表示空库）后重新打开
        store.close()
        fake = FakePersistence()
        val reopened = LibraryStore(dir) { fake }
        val got = reopened.readAll()

        assertEquals(entries, got)
        assertEquals("空库 + library.json 应触发重新迁移", 1, fake.rewriteCalls)
    }

    // ---- 2.3.10（F-23）----

    @Test
    fun `legacy fingerprint metadata is written in the same rewrite transaction`() {
        writeLegacy(listOf(entry("a", "三体")), mtime = 1_700_000_000_000L)
        val fake = FakePersistence()
        store(fake).readAll()
        assertEquals(1, fake.rewriteCalls)
        val meta = fake.lastRewriteMeta
        assertEquals("旧文件大小应作为元数据随整表重建同一事务传入", legacyFile().length().toString(), meta?.get("legacy_size"))
        assertEquals("旧文件 mtime 应随整表重建同一事务传入", legacyFile().lastModified().toString(), meta?.get("legacy_mtime"))
        assertEquals("fake 事务内已落地", legacyFile().length().toString(), fake.meta["legacy_size"])
        assertEquals(legacyFile().lastModified().toString(), fake.meta["legacy_mtime"])
    }

}
