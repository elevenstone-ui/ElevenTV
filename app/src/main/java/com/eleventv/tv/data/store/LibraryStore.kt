package com.eleventv.tv.data.store

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.util.PerfStats
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream

/** 数据文件 / 元数据键名（与备份 v2 的条目名共用） */
internal const val LIBRARY_LEGACY_FILE = "library.json"
internal const val LIBRARY_DB_FILE = "library.db"
private const val LEGACY_BACKUP_FILE = "library.json.bak"
private const val DB_BACKUP_FILE = "library.db.bak"
private const val DB_EXPORT_FILE = "library.db.export.tmp"
private const val META_INITIALIZED = "initialized"
private const val META_LEGACY_SIZE = "legacy_size"
private const val META_LEGACY_MTIME = "legacy_mtime"

/** PerfStats 键：媒体库 SQLite 增量写（2.3.0 / L1） */
private const val KEY_LIB_UPSERT = "library.rows.upserted"
private const val KEY_LIB_DELETE = "library.rows.deleted"
private const val KEY_LIB_REWRITE = "library.rewrite"

/**
 * 媒体库的底层持久化抽象（2.3.0 / L1）。
 *
 * 拆出接口有两个目的：
 * 1. 生产实现 [SqliteLibraryPersistence] 只用 Android 自带的 `SQLiteDatabase`（不引 Room）；
 * 2. JVM 单测用内存假实现注入 [LibraryStore]，把「迁移、指纹、增量 diff、回退」整条
 *    编排逻辑钉住——`android.database.sqlite` 在 JVM 单测里是抛异常的桩，没法直接跑。
 */
internal interface LibraryPersistence {

    /**
     * 读取全部条目行（每行一个 LibraryEntry 的 JSON，按 `ord` 升序）。
     * 返回 `null` 表示数据库尚未初始化（还没迁移/写入过）；空列表表示已初始化的空库。
     */
    fun loadRows(): List<String>?

    fun getMeta(key: String): String?

    fun putMeta(key: String, value: String)

    /**
     * 增量写：一个事务里 UPSERT [upserts]（id → 行 JSON）、DELETE [deletes]，
     * [order] 非 null 时按它重排全部行的 `ord`。
     */
    fun applyChange(
        upserts: List<Pair<String, String>>,
        deletes: List<String>,
        order: List<String>?,
    ): Boolean

    /** 整表重建：一个事务里清空重写并标记已初始化（首次迁移 / 新库首写 / 坏行自愈） */
    fun rewriteAll(entries: List<Pair<String, String>>): Boolean

    /** 写一份一致快照到 [dest]（checkpoint 后复制数据库主文件，原子落盘） */
    fun snapshotTo(dest: File): Boolean

    fun close()
}

/**
 * `PRAGMA wal_checkpoint(TRUNCATE)` 返回行判定（2.3.6 / 审查 P2-1）。
 *
 * 该 PRAGMA 返回单行 `(busy, log, checkpointed)`：锁竞争时 busy=1 且**不抛异常**，
 * 主文件可能缺 WAL 帧或处于部分合并状态；只有 `busy == 0` 且 `checkpointed >= log`
 * 才能把主文件当作一致快照拷走。纯函数便于 JVM 单测钉住边界。
 */
internal fun checkpointComplete(busy: Int, log: Int, checkpointed: Int): Boolean =
    busy == 0 && checkpointed >= log

/**
 * SQLite（WAL）实现。
 *
 * ## 表结构
 * - `entries(id TEXT PRIMARY KEY, ord INTEGER, data TEXT)`：一行一个 [LibraryEntry] 的 JSON；
 * - `meta(key TEXT PRIMARY KEY, value TEXT)`：初始化标记与旧 `library.json` 指纹。
 *
 * ## 为什么用 WAL
 * 整表 JSON 每次落盘都要序列化整库 + 整文件 fsync（O(N²) 写放大）；WAL 下一个事务只把
 * 变化的行追加进 `-wal`，提交不需要整库 fsync。默认的同步级别由平台按 WAL 选择（通常
 * NORMAL）：断电最多丢最后一个事务，数据库本身保持一致。
 */
internal class SqliteLibraryPersistence(file: File) : LibraryPersistence {

    private val file: File = file.absoluteFile
    private val db: SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(this.file.absolutePath, null)

    init {
        // 打开失败（权限/目录/磁盘）会抛异常，调用方捕获后回退旧 JSON 存储
        db.enableWriteAheadLogging()
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS entries (" +
                "id TEXT PRIMARY KEY NOT NULL, ord INTEGER NOT NULL, data TEXT NOT NULL)",
        )
        db.execSQL("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
    }

    override fun loadRows(): List<String>? {
        if (getMeta(META_INITIALIZED) != "1") return null
        val out = ArrayList<String>()
        db.rawQuery("SELECT data FROM entries ORDER BY ord ASC, id ASC", null).use { c ->
            while (c.moveToNext()) out += c.getString(0)
        }
        return out
    }

    override fun getMeta(key: String): String? =
        db.rawQuery("SELECT value FROM meta WHERE key=?", arrayOf(key)).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    override fun putMeta(key: String, value: String) {
        db.execSQL(
            "INSERT OR REPLACE INTO meta(key, value) VALUES(?, ?)",
            arrayOf<Any?>(key, value),
        )
    }

    override fun applyChange(
        upserts: List<Pair<String, String>>,
        deletes: List<String>,
        order: List<String>?,
    ): Boolean = try {
        db.beginTransaction()
        try {
            for (id in deletes) db.delete("entries", "id=?", arrayOf(id))
            for ((id, data) in upserts) {
                val values = ContentValues().apply { put("data", data) }
                val updated = db.update("entries", values, "id=?", arrayOf(id))
                if (updated == 0) {
                    // 新行先放到末尾；若顺序变化由下面统一重排
                    db.execSQL(
                        "INSERT INTO entries(id, ord, data) " +
                            "VALUES(?, (SELECT COALESCE(MAX(ord), -1) + 1 FROM entries), ?)",
                        arrayOf<Any?>(id, data),
                    )
                }
            }
            if (order != null) {
                order.forEachIndexed { idx, id ->
                    db.execSQL("UPDATE entries SET ord=? WHERE id=?", arrayOf<Any?>(idx, id))
                }
            }
            db.setTransactionSuccessful()
            true
        } finally {
            db.endTransaction()
        }
    } catch (e: Exception) {
        warn("library.db 增量写失败", e)
        false
    }

    override fun rewriteAll(entries: List<Pair<String, String>>): Boolean = try {
        db.beginTransaction()
        try {
            db.execSQL("DELETE FROM entries")
            entries.forEachIndexed { idx, (id, data) ->
                db.execSQL(
                    "INSERT INTO entries(id, ord, data) VALUES(?, ?, ?)",
                    arrayOf<Any?>(id, idx, data),
                )
            }
            putMeta(META_INITIALIZED, "1")
            db.setTransactionSuccessful()
            true
        } finally {
            db.endTransaction()
        }
    } catch (e: Exception) {
        warn("library.db 整表重建失败", e)
        false
    }

    override fun snapshotTo(dest: File): Boolean = try {
        // 2.3.6（审查 P2-1）：先把 WAL 全部合回主文件并**校验结果**。以前只执行 PRAGMA
        // 不看返回行——锁竞争时 busy=1 不抛异常，主文件缺帧却被直接拷成「一致快照」。
        // 校验失败（重试后仍 busy/未合并）返回 false，让导出/备份明确失败而不是产出坏包。
        if (!checkpointForSnapshot()) return false
        dest.parentFile?.mkdirs()
        if (dest.exists()) dest.delete()
        val tmp = File(dest.parentFile, dest.name + ".part")
        tmp.delete()
        file.inputStream().use { input ->
            FileOutputStream(tmp).use { out ->
                input.copyTo(out, 32 * 1024)
                out.flush()
                out.fd.sync()
            }
        }
        if (tmp.renameTo(dest)) {
            true
        } else {
            tmp.delete()
            false
        }
    } catch (e: Exception) {
        warn("library.db 生成快照失败", e)
        false
    }

    override fun close() {
        runCatching { db.close() }
    }

    /**
     * checkpoint 并校验结果（2.3.6 / 审查 P2-1）：未完全合并时短暂重试至多
     * [CHECKPOINT_ATTEMPTS] 次；仍失败返回 false（调用方报失败，绝不拷半合并的主文件）。
     */
    private fun checkpointForSnapshot(): Boolean {
        repeat(CHECKPOINT_ATTEMPTS) { attempt ->
            var busy = -1
            var log = -1
            var checkpointed = -1
            val parsed = runCatching {
                db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { c ->
                    if (c.moveToFirst() && c.columnCount >= 3) {
                        busy = c.getInt(0)
                        log = c.getInt(1)
                        checkpointed = c.getInt(2)
                        true
                    } else {
                        false
                    }
                }
            }.getOrDefault(false)
            if (parsed && checkpointComplete(busy, log, checkpointed)) return true
            warn(
                "wal_checkpoint 未完成（parsed=$parsed busy=$busy log=$log checkpointed=$checkpointed），" +
                    "重试 ${attempt + 1}/$CHECKPOINT_ATTEMPTS",
            )
            if (attempt < CHECKPOINT_ATTEMPTS - 1) {
                runCatching { Thread.sleep(CHECKPOINT_RETRY_DELAY_MS) }
            }
        }
        return false
    }

    private fun warn(msg: String, e: Throwable? = null) {
        runCatching { if (e != null) Log.w(TAG, msg, e) else Log.w(TAG, msg) }
    }

    private companion object {
        const val TAG = "ElevenTV"
        /** checkpoint busy 时的重试次数 */
        const val CHECKPOINT_ATTEMPTS = 3
        /** 重试间隔（毫秒）：足够让并发读事务提交结束，又不至于明显拖慢导出 */
        const val CHECKPOINT_RETRY_DELAY_MS = 20L
    }
}

/** 导出前快照的三种结果：拿到 sqlite 快照 / 旧 JSON 回退模式 / 生成失败 */
internal sealed interface LibraryExportSnapshot {
    data class Ready(val file: File) : LibraryExportSnapshot
    /**
     * 旧 JSON 回退模式：导出必须打包 [file]（`library.json`），并显式交给
     * `BackupManager.export` 的 overrides（2.3.6 / 审查 P2-2）——否则磁盘上残留的
     * 损坏/陈旧 `library.db` 会把真正在用的 `library.json` 顶替进备份包。
     */
    data class LegacyJson(val file: File) : LibraryExportSnapshot
    data object Failed : LibraryExportSnapshot
}

/**
 * 媒体库存储（2.3.0 / L1）：SQLite(WAL) 为主，旧 `library.json` 为迁移源与只读副本。
 *
 * ## 迁移与兼容
 * - 首次打开发现 `library.db` 未初始化且存在 `library.json`：整表读入后一个事务写入 SQLite，
 *   并在 `meta` 记录旧文件的 `(size, mtime)` 指纹；**旧 `library.json` 原样保留不删不改**，
 *   作为只读副本（规划要求的「保留一个版本」）。
 * - 之后每次 [readAll] 若发现 `library.json` 还在且指纹与记录不一致（说明降级回旧版本运行过、
 *   或被旧版备份恢复覆盖），重新导入一次并更新指纹；解析失败则保留现有数据库内容。
 * - SQLite 打不开 / 迁移失败时自动回退到旧的 `JsonStore(library.json)` 读写——数据不丢、
 *   应用可用，只是没有 L1 的增量写收益。
 *
 * ## 增量写
 * [writeAll] 与上次已落盘的条目做 diff：只把新增/变化行 UPSERT、消失行 DELETE，
 * 顺序变化时重排 `ord`；新库首写或大换血（大部分行都是新增/删除）才整表重建。
 * 迁移后旧 `library.json` 不再更新。
 *
 * 所有操作经同一把锁串行；`LocalRepository` 侧的 `SaveGate` 负责版本顺序。
 */
class LibraryStore internal constructor(
    dir: File,
    private val openPersistence: (File) -> LibraryPersistence?,
) {

    constructor(dir: File) : this(
        dir,
        openPersistence = { file ->
            runCatching { SqliteLibraryPersistence(file) }.getOrNull()
        },
    )

    private val dir: File = dir.absoluteFile.apply { mkdirs() }
    private val legacyFile = File(this.dir, LIBRARY_LEGACY_FILE)
    private val dbFile = File(this.dir, LIBRARY_DB_FILE)
    private val legacyStore = JsonStore(legacyFile)
    private val entriesSerializer = ListSerializer(LibraryEntry.serializer())
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
    private val lock = Any()

    /** 是否已经尝试过打开持久化（失败一次后不反复重试，close() 会重置） */
    private var opened = false

    /** 当前是否运行在旧的 JSON 回退模式 */
    private var legacyMode = false
    private var persistence: LibraryPersistence? = null

    /** 上次已确认落盘的条目（diff 基线）与顺序；null = 还没加载过 */
    private var lastPersisted: Map<String, LibraryEntry>? = null
    private var lastOrder: List<String> = emptyList()

    /** 读出全部媒体库条目。首次会触发迁移；数据库不可用时自动回退旧 JSON。 */
    fun readAll(): List<LibraryEntry> = synchronized(lock) { loadLocked() }

    /**
     * 落盘整份媒体库。
     *
     * 有 SQLite 时只写 diff；回退模式与旧实现一致（整个 `library.json`）。
     * 失败返回 false 且不推进 [lastPersisted]，调用方下次保存会把差异补上。
     */
    fun writeAll(entries: List<LibraryEntry>): Boolean = synchronized(lock) {
        val p = ensurePersistenceLocked()
        if (p == null || legacyMode) {
            return@synchronized legacyStore.write(entriesSerializer, entries)
        }
        if (lastPersisted == null) {
            // 还没读过：先加载（可能触发迁移），diff 基线必须是磁盘上的真实内容
            loadLocked()
            if (legacyMode || persistence == null) {
                return@synchronized legacyStore.write(entriesSerializer, entries)
            }
        }
        val old = lastPersisted ?: emptyMap()
        val oldOrder = lastOrder
        val newById = LinkedHashMap<String, LibraryEntry>(entries.size * 2)
        for (e in entries) newById[e.id] = e
        val newOrder = newById.keys.toList()
        val upserts = ArrayList<Pair<String, String>>()
        for (e in newById.values) {
            if (old[e.id] != e) {
                upserts += e.id to json.encodeToString(LibraryEntry.serializer(), e)
            }
        }
        val deletes = old.keys.filter { it !in newById }
        val orderChanged = newOrder != oldOrder
        if (upserts.isEmpty() && deletes.isEmpty() && !orderChanged) return@synchronized true

        val startedNs = System.nanoTime()
        val fullRewrite = old.isEmpty()
        val ok: Boolean
        val bytes: Long
        if (fullRewrite) {
            val rows = ArrayList<Pair<String, String>>(newById.size)
            var len = 0L
            for (e in newById.values) {
                val line = json.encodeToString(LibraryEntry.serializer(), e)
                rows += e.id to line
                len += line.toByteArray(Charsets.UTF_8).size.toLong()
            }
            ok = runCatching { p.rewriteAll(rows) }.getOrDefault(false)
            bytes = len
        } else {
            ok = runCatching {
                p.applyChange(upserts, deletes, if (orderChanged) newOrder else null)
            }.getOrDefault(false)
            var len = 0L
            for (u in upserts) len += u.second.toByteArray(Charsets.UTF_8).size.toLong()
            bytes = len
        }
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        if (!ok) {
            warn("library.db 写入失败（upserts=${upserts.size} deletes=${deletes.size}），下次保存重试")
            return@synchronized false
        }
        lastPersisted = LinkedHashMap(newById)
        lastOrder = newOrder
        PerfStats.recordWrite(bytes, elapsedMs)
        if (fullRewrite) {
            PerfStats.add(KEY_LIB_REWRITE, 1L)
        } else {
            if (upserts.isNotEmpty()) PerfStats.add(KEY_LIB_UPSERT, upserts.size.toLong())
            if (deletes.isNotEmpty()) PerfStats.add(KEY_LIB_DELETE, deletes.size.toLong())
        }
        true
    }

    /**
     * 备份用的主库副本（`library.json` 时代是整库 `.bak`）。
     * SQLite 模式在锁内 checkpoint 后复制一份到 `library.db.bak`。
     */
    fun backup(): Boolean = synchronized(lock) {
        val p = ensurePersistenceLocked()
        if (p == null || legacyMode) return@synchronized legacyStore.backup()
        val dest = File(dir, DB_BACKUP_FILE)
        runCatching { p.snapshotTo(dest) }.getOrDefault(false)
    }

    /**
     * 导出备份前调用：返回一份 checkpoint 后的 `library.db` 一致快照文件（调用方负责删除），
     * 或告知调用方走旧 `library.json` 导出；生成失败时明确返回 [LibraryExportSnapshot.Failed]，
     * 避免备份包里混进未 checkpoint 的主库文件。
     */
    internal fun exportSnapshot(): LibraryExportSnapshot = synchronized(lock) {
        val p = ensurePersistenceLocked()
        if (p == null || legacyMode) return@synchronized LibraryExportSnapshot.LegacyJson(legacyFile)
        if (lastPersisted == null) {
            loadLocked()
            if (legacyMode || persistence == null) return@synchronized LibraryExportSnapshot.LegacyJson(legacyFile)
        }
        val dest = File(dir, DB_EXPORT_FILE)
        dest.delete()
        val ok = runCatching { p.snapshotTo(dest) }.getOrDefault(false)
        if (!ok || !dest.isFile) {
            dest.delete()
            warn("导出前生成 library.db 快照失败")
            return@synchronized LibraryExportSnapshot.Failed
        }
        LibraryExportSnapshot.Ready(dest)
    }

    /**
     * 关闭数据库连接（备份恢复替换文件前必须调用）。
     * 幂等；下次读写会重新打开（并重新检查 `library.json` 指纹 / 迁移）。
     */
    fun close() = synchronized(lock) {
        runCatching { persistence?.close() }
        persistence = null
        opened = false
        legacyMode = false
        lastPersisted = null
        lastOrder = emptyList()
    }

    /** 当前是否运行在旧的 JSON 回退模式（单测/诊断用） */
    internal fun isLegacyMode(): Boolean = synchronized(lock) { legacyMode }

    // ---------------- 内部：加载 / 迁移 ----------------

    private fun loadLocked(): List<LibraryEntry> {
        val p = ensurePersistenceLocked()
        if (p == null || legacyMode) return readLegacyModeLocked()
        val rows = runCatching { p.loadRows() }.getOrElse { e ->
            warn("读取 library.db 失败，回退到 library.json 存储", e)
            switchToLegacyLocked()
            return readLegacyModeLocked()
        }
        if (rows == null) {
            // 数据库还没初始化：有旧 library.json 就迁移，没有就是空库
            if (!legacyFile.isFile) {
                lastPersisted = emptyMap()
                lastOrder = emptyList()
                return emptyList()
            }
            val parsed = readLegacyJsonLocked()
            if (parsed == null) {
                warn("library.json 解析失败，回退到旧 JSON 存储（保留原文件）")
                switchToLegacyLocked()
                return readLegacyModeLocked()
            }
            if (!rewriteMigratedLocked(p, parsed)) {
                warn("迁移 library.json 到 library.db 失败，回退到旧 JSON 存储（原文件不变）")
                switchToLegacyLocked()
                return readLegacyModeLocked()
            }
            return parsed
        }
        // 已初始化的库：检查旧版/旧备份是否改写过 library.json（指纹变化则重新导入）
        if (legacyFile.isFile) {
            val size = legacyFile.length()
            val mtime = legacyFile.lastModified()
            val metaSize = p.getMeta(META_LEGACY_SIZE)?.toLongOrNull()
            val metaMtime = p.getMeta(META_LEGACY_MTIME)?.toLongOrNull()
            if (metaSize != size || metaMtime != mtime) {
                val parsed = readLegacyJsonLocked()
                if (parsed == null) {
                    warn("library.json 有变化但无法解析，保留现有 library.db 内容")
                } else if (rewriteMigratedLocked(p, parsed)) {
                    return parsed
                } else {
                    warn("重新导入 library.json 失败，保留现有 library.db 内容")
                }
            }
        }
        return decodeRowsLocked(p, rows)
    }

    private fun ensurePersistenceLocked(): LibraryPersistence? {
        if (opened) return persistence
        opened = true
        val p = openPersistence(dbFile)
        persistence = p
        if (p == null) {
            legacyMode = true
            warn("SQLite 不可用，回退到 library.json 存储")
        } else {
            legacyMode = false
        }
        return p
    }

    private fun switchToLegacyLocked() {
        runCatching { persistence?.close() }
        persistence = null
        opened = true
        legacyMode = true
        lastPersisted = null
        lastOrder = emptyList()
    }

    private fun readLegacyModeLocked(): List<LibraryEntry> =
        legacyStore.read(entriesSerializer, emptyList())

    /** 读 library.json（损坏时退回 library.json.bak）；都读不出返回 null */
    private fun readLegacyJsonLocked(): List<LibraryEntry>? {
        decodeLegacyFile(legacyFile)?.let { return it }
        val bak = File(dir, LEGACY_BACKUP_FILE)
        if (bak.isFile) {
            decodeLegacyFile(bak)?.let {
                warn("library.json 无法解析，改用 library.json.bak 迁移")
                return it
            }
        }
        return null
    }

    private fun decodeLegacyFile(f: File): List<LibraryEntry>? {
        val text = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        if (text.isBlank()) return null
        return runCatching { json.decodeFromString(entriesSerializer, text) }.getOrNull()
    }

    /** 把 [parsed] 整表写进 SQLite 并记录旧文件指纹；失败返回 false（原 db 内容不变） */
    private fun rewriteMigratedLocked(p: LibraryPersistence, parsed: List<LibraryEntry>): Boolean {
        val rows = ArrayList<Pair<String, String>>(parsed.size)
        for (e in parsed) rows += e.id to json.encodeToString(LibraryEntry.serializer(), e)
        val ok = runCatching { p.rewriteAll(rows) }.getOrDefault(false)
        if (!ok) return false
        // 旧 library.json 原样保留（只读副本一个版本），只记录指纹用于判断后续是否被改写
        runCatching {
            p.putMeta(META_LEGACY_SIZE, legacyFile.length().toString())
            p.putMeta(META_LEGACY_MTIME, legacyFile.lastModified().toString())
        }
        lastPersisted = parsed.associateBy { it.id }
        lastOrder = parsed.map { it.id }
        info("已从 library.json 迁移到 library.db（${parsed.size} 条），原文件保留为只读副本")
        return true
    }

    private fun decodeRowsLocked(p: LibraryPersistence, rows: List<String>): List<LibraryEntry> {
        val out = ArrayList<LibraryEntry>(rows.size)
        for (r in rows) {
            val e = runCatching { json.decodeFromString(LibraryEntry.serializer(), r) }.getOrNull()
            if (e != null) out += e else warn("library.db 中存在无法解析的行，已忽略")
        }
        if (out.size != rows.size) {
            // 坏行自愈：用解析成功的行重建整表，避免每次启动都重复遇到同一坏行
            val clean = out.map { it.id to json.encodeToString(LibraryEntry.serializer(), it) }
            if (runCatching { p.rewriteAll(clean) }.getOrDefault(false)) {
                info("已清理 ${rows.size - out.size} 条损坏行")
            }
        }
        lastPersisted = out.associateBy { it.id }
        lastOrder = out.map { it.id }
        return out
    }

    private fun warn(msg: String, e: Throwable? = null) {
        runCatching { if (e != null) Log.w(TAG, msg, e) else Log.w(TAG, msg) }
    }

    private fun info(msg: String) {
        runCatching { Log.i(TAG, msg) }
    }

    private companion object {
        const val TAG = "ElevenTV"
    }
}
