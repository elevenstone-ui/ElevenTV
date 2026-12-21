package com.eleventv.tv.data.store

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteStatement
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
private const val DB_EXPORT_PREFIX = "library.db.export."
private const val DB_EXPORT_SUFFIX = ".tmp"
private const val META_INITIALIZED = "initialized"
private const val META_LEGACY_SIZE = "legacy_size"
private const val META_LEGACY_MTIME = "legacy_mtime"

/** PerfStats 键：媒体库 SQLite 增量写（2.3.0 / L1） */
private const val KEY_LIB_UPSERT = "library.rows.upserted"
private const val KEY_LIB_DELETE = "library.rows.deleted"
private const val KEY_LIB_REWRITE = "library.rewrite"

/** PerfStats 键：ord 真正被改写的行数（2.3.8 / 审查 P2-3） */
private const val KEY_LIB_REORDERED = "library.rows.reordered"

/** PerfStats 键：library.db 写入失败次数与降级旧 JSON 次数（2.3.8 / 审查 P2-5） */
private const val KEY_LIB_WRITE_FAIL = "library.write.failures"
private const val KEY_LIB_FALLBACK = "library.write.fallback"

/** 连续写入失败多少次后判定持久化异常（2.3.8 / 审查 P2-5）：先重开连接再试，仍失败降级旧 JSON */
private const val MAX_CONSECUTIVE_WRITE_FAILURES = 3

/** ord 调整计划（2.3.8 / 审查 P2-3）：[updates] 只含真正需要改 ord 的旧行，[inserts] 为新行及其 ord。 */
internal data class OrdPlan(
    val inserts: List<Pair<String, Long>>,
    val updates: List<Pair<String, Long>>,
)

/**
 * 在事务内复用一条预编译语句（2.4.4 / 审查 #7）：循环逐行时不再每次 `execSQL` /
 * `db.update(ContentValues)` 重新编译 SQL。用完立即 close。
 */
internal inline fun <T> SQLiteDatabase.withStatement(sql: String, block: (SQLiteStatement) -> T): T {
    val stmt = compileStatement(sql)
    return try {
        block(stmt)
    } finally {
        runCatching { stmt.close() }
    }
}

/**
 * 字符串按 UTF-8 编码后的字节数，不分配临时 ByteArray（2.4.4 / 审查 #7）。
 *
 * 与 `s.toByteArray(Charsets.UTF_8).size` 等价：BMP 按 1/2/3 字节计；合法代理对按 4 字节；
 * 孤立代理（畸形 UTF-16）按 Java UTF-8 编码器默认替换规则算 1 字节（'?'）。
 */
internal fun utf8ByteLength(s: String): Int {
    var bytes = 0
    var i = 0
    val n = s.length
    while (i < n) {
        val c = s[i]
        when {
            c.code < 0x80 -> bytes += 1
            c.code < 0x800 -> bytes += 2
            c.isHighSurrogate() -> {
                if (i + 1 < n && s[i + 1].isLowSurrogate()) {
                    bytes += 4
                    i++
                } else {
                    bytes += 1
                }
            }
            c.isLowSurrogate() -> bytes += 1
            else -> bytes += 3
        }
        i++
    }
    return bytes
}

/**
 * 计算最小 ord 调整方案（2.3.8 / 审查 P2-3）。
 *
 * [existing] 是库中现有行 id → 当前 ord（不在表里的 id 视为本次新增）；[order] 是期望的
 * 新顺序（按入库时间倒序，新片常常插到最前，老片整体后移）。
 *
 * 策略：
 * 1. 现有行在 [order] 中的相对顺序若仍按旧 ord 递增 → 保留它们的 ord 不动，新行插入到
 *    相邻旧行之间的空隙（前插用更小的负数，追加用更大的数）；只有空隙不够才退回重编号；
 * 2. 否则（相对顺序被打乱，如删除服务器/大规模合并）→ 按 [order] 下标重编号，只更新
 *    真正变了的行。
 *
 * 这样「新增一部片 + 老库」的常见场景是 **0 条 ord UPDATE**（新行直接拿到正确 ord），
 * 而不是像以前那样每加一部片就对全表 N 行各发一条 UPDATE。
 */
internal fun planOrdAssignment(existing: Map<String, Long>, order: List<String>): OrdPlan {
    val inserts = ArrayList<Pair<String, Long>>()
    val updates = ArrayList<Pair<String, Long>>()
    if (order.isEmpty()) return OrdPlan(inserts, updates)

    val existingInOrder = order.filter { it in existing }
    var monotonic = true
    var prevOrd = Long.MIN_VALUE
    for (id in existingInOrder) {
        val o = existing.getValue(id)
        if (prevOrd != Long.MIN_VALUE && o <= prevOrd) {
            monotonic = false
            break
        }
        prevOrd = o
    }

    if (monotonic) {
        val newOrds = HashMap<String, Long>()
        var feasible = true
        var i = 0
        val n = order.size

        // 1) 开头连续新行（前插）：放到第一个旧行 ord 之前
        while (i < n && order[i] !in existing) i++
        if (i > 0) {
            if (i < n) {
                val firstOldOrd = existing.getValue(order[i])
                var ord = firstOldOrd - i
                for (j in 0 until i) newOrds[order[j]] = ord++
            } else {
                // 全是新行：直接 0..n-1
                for (j in 0 until n) newOrds[order[j]] = j.toLong()
                i = n
            }
        }

        // 2) 扫描剩余项：旧行锚点之间（或尾部）为新行分配 ord
        var anchorOrd: Long? = null
        while (i < n) {
            val id = order[i]
            if (id in existing) {
                anchorOrd = existing.getValue(id)
                i++
                continue
            }
            var j = i
            while (j < n && order[j] !in existing) j++
            val count = (j - i).toLong()
            val prev = anchorOrd
            if (prev == null) {
                feasible = false
                break
            }
            val next = if (j < n) existing.getValue(order[j]) else null
            // 需要 count 个严格位于 (prev, next) 或 (prev, +∞) 的整数
            if (next != null && next - prev <= count) {
                feasible = false
                break
            }
            var ord = prev + 1
            for (k in i until j) newOrds[order[k]] = ord++
            anchorOrd = newOrds[order[j - 1]]
            i = j
        }
        if (feasible) {
            for (id in order) if (id !in existing) inserts += id to newOrds.getValue(id)
            return OrdPlan(inserts, updates)
        }
    }

    // 兜底：按新顺序下标重编号
    order.forEachIndexed { idx, id ->
        val target = idx.toLong()
        if (id in existing) {
            if (existing.getValue(id) != target) updates += id to target
        } else {
            inserts += id to target
        }
    }
    return OrdPlan(inserts, updates)
}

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

    /**
     * 整表重建：一个事务里清空重写并标记已初始化（首次迁移 / 新库首写 / 坏行自愈）。
     *
     * [meta]（2.3.10 / F-23）：额外元数据（如迁移时的旧文件指纹）与行数据**同一事务**写入，
     * 崩溃不会留下「数据已迁入、指纹未记」的中间态导致下次启动重复导入。
     */
    fun rewriteAll(entries: List<Pair<String, String>>, meta: Map<String, String> = emptyMap()): Boolean

    /** 写一份一致快照到 [dest]（checkpoint 后复制数据库主文件，原子落盘） */
    fun snapshotTo(dest: File): Boolean

    fun close()
}

/**
 * 用临时文件 [tmp] 原子覆盖目标 [dest]（2.3.10 / 审查 P3-2）。
 *
 * 旧实现先 `dest.delete()` 再 `renameTo`：删除后若拷贝/rename 失败，之前的快照就没了。
 * 同目录 `ATOMIC_MOVE + REPLACE_EXISTING` 一步替换目录项；不支持原子移动的平台退回
 * `renameTo`（POSIX 上同样覆盖目标）。两者都失败时 [dest] 原样保留、返回 false，
 * 调用方负责清理 [tmp]。
 */
internal fun replaceSnapshotFile(tmp: File, dest: File): Boolean {
    val atomic = runCatching {
        java.nio.file.Files.move(
            tmp.toPath(),
            dest.toPath(),
            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            java.nio.file.StandardCopyOption.ATOMIC_MOVE,
        )
        true
    }.getOrDefault(false)
    if (atomic) return true
    return runCatching { tmp.renameTo(dest) }.getOrDefault(false)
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
            if (deletes.isNotEmpty()) {
                db.withStatement("DELETE FROM entries WHERE id=?") { stmt ->
                    for (id in deletes) {
                        stmt.clearBindings()
                        stmt.bindString(1, id)
                        stmt.executeUpdateDelete()
                    }
                }
            }
            val newRows = ArrayList<Pair<String, String>>()
            if (upserts.isNotEmpty()) {
                db.withStatement("UPDATE entries SET data=? WHERE id=?") { stmt ->
                    for ((id, data) in upserts) {
                        stmt.clearBindings()
                        stmt.bindString(1, data)
                        stmt.bindString(2, id)
                        if (stmt.executeUpdateDelete() == 0) newRows += id to data
                    }
                }
            }
            if (order == null) {
                // 顺序不变：新行按 MAX(ord)+1 追加到末尾（与旧实现一致）
                if (newRows.isNotEmpty()) {
                    db.withStatement(
                        "INSERT INTO entries(id, ord, data) " +
                            "VALUES(?, (SELECT COALESCE(MAX(ord), -1) + 1 FROM entries), ?)",
                    ) { stmt ->
                        for ((id, data) in newRows) {
                            stmt.clearBindings()
                            stmt.bindString(1, id)
                            stmt.bindString(2, data)
                            stmt.executeInsert()
                        }
                    }
                }
            } else {
                // 2.3.8（审查 P2-3）：读当前 ord 算最小调整方案——只改真正移动的旧行、
                // 新行直接拿到目标 ord；「新增前置/追加」场景 0 条 ord UPDATE。
                val existingOrd = HashMap<String, Long>()
                db.rawQuery("SELECT id, ord FROM entries", null).use { c ->
                    while (c.moveToNext()) existingOrd[c.getString(0)] = c.getLong(1)
                }
                val plan = planOrdAssignment(existingOrd, order)
                if (plan.updates.isNotEmpty()) {
                    db.withStatement("UPDATE entries SET ord=? WHERE id=?") { stmt ->
                        for ((id, ord) in plan.updates) {
                            stmt.clearBindings()
                            stmt.bindLong(1, ord)
                            stmt.bindString(2, id)
                            stmt.executeUpdateDelete()
                        }
                    }
                    PerfStats.add(KEY_LIB_REORDERED, plan.updates.size.toLong())
                }
                val dataById = if (newRows.size <= 1) {
                    newRows.associate { it.first to it.second }
                } else {
                    newRows.toMap()
                }
                if (plan.inserts.isNotEmpty()) {
                    db.withStatement("INSERT INTO entries(id, ord, data) VALUES(?, ?, ?)") { stmt ->
                        for ((id, ord) in plan.inserts) {
                            val data = dataById[id] ?: continue
                            stmt.clearBindings()
                            stmt.bindString(1, id)
                            stmt.bindLong(2, ord)
                            stmt.bindString(3, data)
                            stmt.executeInsert()
                        }
                    }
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

    override fun rewriteAll(entries: List<Pair<String, String>>, meta: Map<String, String>): Boolean = try {
        db.beginTransaction()
        try {
            db.execSQL("DELETE FROM entries")
            db.withStatement("INSERT INTO entries(id, ord, data) VALUES(?, ?, ?)") { stmt ->
                entries.forEachIndexed { idx, (id, data) ->
                    stmt.clearBindings()
                    stmt.bindString(1, id)
                    stmt.bindLong(2, idx.toLong())
                    stmt.bindString(3, data)
                    stmt.executeInsert()
                }
            }
            // 2.3.10（F-23）：putMeta 与上面行写入在同一个事务里（同一 db 连接）
            db.withStatement("INSERT OR REPLACE INTO meta(key, value) VALUES(?, ?)") { stmt ->
                stmt.bindString(1, META_INITIALIZED)
                stmt.bindString(2, "1")
                stmt.executeUpdateDelete()
                for ((key, value) in meta) {
                    stmt.clearBindings()
                    stmt.bindString(1, key)
                    stmt.bindString(2, value)
                    stmt.executeUpdateDelete()
                }
            }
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
        val tmp = File(dest.parentFile, dest.name + ".part")
        runCatching { tmp.delete() }
        try {
            file.inputStream().use { input ->
                FileOutputStream(tmp).use { out ->
                    input.copyTo(out, 32 * 1024)
                    out.flush()
                    out.fd.sync()
                }
            }
            // 2.3.10（审查 P3-2）：不再先删 dest 再 rename——拷贝/替换中途失败时旧快照
            // （例如导出前的旧 .bak）会被白删。改为同目录原子覆盖替换，失败时旧文件原样保留。
            replaceSnapshotFile(tmp, dest)
        } finally {
            runCatching { if (tmp.exists()) tmp.delete() }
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

    /** 2.3.8（审查 P2-5）：SQLite 连续写入失败计数 */
    private var consecutiveWriteFailures = 0

    /** 2.3.8（审查 P2-5）：是否处于「存储异常/已降级」状态，供设置页库状态展示 */
    private var storageFault = false

    /** 读出全部媒体库条目。首次会触发迁移；数据库不可用时自动回退旧 JSON。 */
    fun readAll(): List<LibraryEntry> = synchronized(lock) { loadLocked() }

    /**
     * 落盘整份媒体库。
     *
     * 有 SQLite 时只写 diff；回退模式与旧实现一致（整个 `library.json`）。
     * 单次失败返回 false 且不推进 [lastPersisted]，调用方下次保存会把差异补上；
     * 连续失败达到阈值（2.3.8 / 审查 P2-5）先重开连接重试一次，仍失败则降级到
     * `library.json` 并置 [isStorageFault]，避免内存与磁盘静默分叉到重启才发现丢数据。
     */
    fun writeAll(entries: List<LibraryEntry>): Boolean = synchronized(lock) {
        writeAllLocked(entries, allowReopen = true)
    }

    private fun writeAllLocked(entries: List<LibraryEntry>, allowReopen: Boolean): Boolean {
        val p = ensurePersistenceLocked()
        if (p == null || legacyMode) {
            return legacyStore.write(entriesSerializer, entries)
        }
        if (lastPersisted == null) {
            // 还没读过：先加载（可能触发迁移），diff 基线必须是磁盘上的真实内容
            loadLocked()
            if (legacyMode || persistence == null) {
                return legacyStore.write(entriesSerializer, entries)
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
        if (upserts.isEmpty() && deletes.isEmpty() && !orderChanged) return true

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
                len += utf8ByteLength(line).toLong()
            }
            ok = runCatching { p.rewriteAll(rows) }.getOrDefault(false)
            bytes = len
        } else {
            ok = runCatching {
                p.applyChange(upserts, deletes, if (orderChanged) newOrder else null)
            }.getOrDefault(false)
            var len = 0L
            for (u in upserts) len += utf8ByteLength(u.second).toLong()
            bytes = len
        }
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        if (!ok) {
            consecutiveWriteFailures++
            PerfStats.add(KEY_LIB_WRITE_FAIL, 1L)
            warn(
                "library.db 写入失败（第 $consecutiveWriteFailures 次，upserts=${upserts.size} " +
                    "deletes=${deletes.size}）",
            )
            if (consecutiveWriteFailures >= MAX_CONSECUTIVE_WRITE_FAILURES) {
                // 持续失败：先关闭重开连接再试一次（自愈瞬时锁/句柄问题）
                if (allowReopen && reopenPersistenceLocked()) {
                    loadLocked()
                    if (!legacyMode && persistence != null) {
                        return writeAllLocked(entries, allowReopen = false)
                    }
                }
                // 重开仍失败 / 再次写失败：降级旧 JSON 存储，数据继续可写（下次启动重新迁移回 SQLite）
                return fallbackToLegacyLocked(entries)
            }
            return false
        }
        consecutiveWriteFailures = 0
        lastPersisted = LinkedHashMap(newById)
        lastOrder = newOrder
        PerfStats.recordWrite(bytes, elapsedMs)
        if (fullRewrite) {
            PerfStats.add(KEY_LIB_REWRITE, 1L)
        } else {
            if (upserts.isNotEmpty()) PerfStats.add(KEY_LIB_UPSERT, upserts.size.toLong())
            if (deletes.isNotEmpty()) PerfStats.add(KEY_LIB_DELETE, deletes.size.toLong())
        }
        return true
    }

    /** 2.3.8（审查 P2-5）：关闭并重开持久化连接；返回是否拿到可用的 SQLite 连接。 */
    private fun reopenPersistenceLocked(): Boolean {
        runCatching { persistence?.close() }
        persistence = null
        opened = false
        legacyMode = false
        lastPersisted = null
        lastOrder = emptyList()
        val p = ensurePersistenceLocked()
        return p != null && !legacyMode
    }

    /** 2.3.8（审查 P2-5）：持续写失败 → 切换旧 JSON 存储并落盘本次数据，记录存储异常状态。 */
    private fun fallbackToLegacyLocked(entries: List<LibraryEntry>): Boolean {
        switchToLegacyLocked()
        if (!storageFault) {
            storageFault = true
            PerfStats.add(KEY_LIB_FALLBACK, 1L)
            warn("library.db 持续写入失败，已降级到 library.json 存储（下次启动会重新迁移回 SQLite）")
        }
        return legacyStore.write(entriesSerializer, entries)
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
        // 每次导出用唯一临时名：刮削后推库与备份导出可能并发，共用一个固定文件名会互相覆盖/误删
        val dest = File(dir, DB_EXPORT_PREFIX + System.nanoTime() + DB_EXPORT_SUFFIX)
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
        consecutiveWriteFailures = 0
        storageFault = false
    }

    /** 当前是否运行在旧的 JSON 回退模式（单测/诊断用） */
    internal fun isLegacyMode(): Boolean = synchronized(lock) { legacyMode }

    /** 是否发生了存储异常（数据库打不开或持续写入失败已降级），供设置页「媒体库状态」展示 */
    fun isStorageFault(): Boolean = synchronized(lock) { storageFault }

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
            storageFault = true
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
        // 2.3.10（审查 P3-6 / F-23）：旧 library.json 原样保留（只读副本），指纹与整表重建
        // 同一事务写入——否则崩溃在两者之间会留下「已迁入但没记指纹」的状态，下次启动
        // 又按指纹把同一份 json 重导一遍。
        val meta = mapOf(
            META_LEGACY_SIZE to legacyFile.length().toString(),
            META_LEGACY_MTIME to legacyFile.lastModified().toString(),
        )
        val ok = runCatching { p.rewriteAll(rows, meta) }.getOrDefault(false)
        if (!ok) return false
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
