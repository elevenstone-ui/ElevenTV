package com.eleventv.tv.data.store

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.eleventv.tv.data.scan.ScanDirChange
import com.eleventv.tv.data.scan.ScanSnapshot
import com.eleventv.tv.data.scan.diffScanDirs
import com.eleventv.tv.data.util.PerfStats
import kotlinx.serialization.json.Json
import java.io.File

/** 扫描索引存储文件名（L3 / 2.3.1）：独立于 library.db，避免牵动备份 v2 的整库打包契约 */
internal const val SCAN_INDEX_DB_FILE = "scan_index.db"
private const val SCAN_INDEX_LEGACY_FILE = "scan_snapshot.json"
private const val META_INITIALIZED = "initialized"
private const val META_VERSION = "version"
private const val META_SETTINGS_SIG = "settings_sig"
private const val META_LAST_FULL_CHECK = "last_full_check_at"

/** PerfStats 键：扫描索引的增量写（2.3.1 / L3） */
private const val KEY_DIR_UPSERT = "scanindex.dirs.upserted"
private const val KEY_DIR_DELETE = "scanindex.dirs.deleted"
private const val KEY_REWRITE = "scanindex.rewrite"

/**
 * 扫描索引底层持久化抽象（2.3.1 / L3）。
 *
 * 与 [LibraryPersistence] 同款拆法：生产用 Android `SQLiteDatabase`，JVM 单测用内存假实现
 * 把「迁移、指纹、增量 diff、损坏回退」整条编排钉住——android.database.sqlite 在 JVM
 * 单测里是抛异常的桩，没法直接跑。
 */
internal interface ScanIndexPersistence {

    /**
     * 读全部目录行（dirKey → DirSnapshot 的 JSON）。
     * 返回 null 表示索引尚未初始化（还没迁移/写入过）；空 Map 表示已初始化的空索引。
     */
    fun loadDirs(): Map<String, String>?

    fun getMeta(key: String): String?

    fun putMeta(key: String, value: String)

    /**
     * 增量写：一个事务里 UPSERT [upserts]（dirKey → 行 JSON）、DELETE [deletes]。
     */
    fun applyChange(upserts: List<Pair<String, String>>, deletes: List<String>): Boolean

    /** 整表重建：一个事务里清空重写并标记已初始化（首次迁移 / 作废重建 / invalidate） */
    fun rewriteAll(dirs: List<Pair<String, String>>): Boolean

    fun close()
}

/**
 * SQLite（WAL）实现。
 *
 * ## 表结构
 * - `scan_dirs(dir_key TEXT PRIMARY KEY, data TEXT)`：一行一个目录的 DirSnapshot JSON；
 * - `meta(key TEXT PRIMARY KEY, value TEXT)`：初始化标记、快照版本、设置签名、上次全检时间。
 *
 * ## 为什么独立文件而非并入 library.db
 * 备份 v2 直接整库打包 `library.db`（2.3.0 / L1），把扫描索引并进去会改变备份包内容
 * 与恢复语义（恢复备份后需要作废快照）。独立 `scan_index.db` 不入备份清单，恢复备份后
 * 由 [ScanIndexStore.invalidate] 主动作废，职责清晰、回归面小。
 */
internal class SqliteScanIndexPersistence(file: File) : ScanIndexPersistence {

    private val file: File = file.absoluteFile
    private val db: SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(this.file.absolutePath, null)

    init {
        db.enableWriteAheadLogging()
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS scan_dirs (" +
                "dir_key TEXT PRIMARY KEY NOT NULL, data TEXT NOT NULL)",
        )
        db.execSQL("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
    }

    override fun loadDirs(): Map<String, String>? {
        if (getMeta(META_INITIALIZED) != "1") return null
        val out = LinkedHashMap<String, String>()
        db.rawQuery("SELECT dir_key, data FROM scan_dirs ORDER BY dir_key ASC", null).use { c ->
            while (c.moveToNext()) out[c.getString(0)] = c.getString(1)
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

    override fun applyChange(upserts: List<Pair<String, String>>, deletes: List<String>): Boolean = try {
        db.beginTransaction()
        try {
            for (key in deletes) db.delete("scan_dirs", "dir_key=?", arrayOf(key))
            for ((key, data) in upserts) {
                val values = ContentValues().apply { put("data", data) }
                val updated = db.update("scan_dirs", values, "dir_key=?", arrayOf(key))
                if (updated == 0) {
                    db.execSQL(
                        "INSERT INTO scan_dirs(dir_key, data) VALUES(?, ?)",
                        arrayOf<Any?>(key, data),
                    )
                }
            }
            db.setTransactionSuccessful()
            true
        } finally {
            db.endTransaction()
        }
    } catch (e: Exception) {
        warn("scan_index.db 增量写失败", e)
        false
    }

    override fun rewriteAll(dirs: List<Pair<String, String>>): Boolean = try {
        db.beginTransaction()
        try {
            db.execSQL("DELETE FROM scan_dirs")
            for ((key, data) in dirs) {
                db.execSQL(
                    "INSERT INTO scan_dirs(dir_key, data) VALUES(?, ?)",
                    arrayOf<Any?>(key, data),
                )
            }
            putMeta(META_INITIALIZED, "1")
            db.setTransactionSuccessful()
            true
        } finally {
            db.endTransaction()
        }
    } catch (e: Exception) {
        warn("scan_index.db 整表重建失败", e)
        false
    }

    override fun close() {
        runCatching { db.close() }
    }

    private fun warn(msg: String, e: Throwable? = null) {
        runCatching { if (e != null) Log.w(TAG, msg, e) else Log.w(TAG, msg) }
    }

    private companion object {
        const val TAG = "ElevenTV"
    }
}

/** 读索引的结果：[usable]=false 表示快照作废（版本不符/损坏/迁移失败），调用方必须全量重扫。 */
data class ScanIndexLoaded(
    val snapshot: ScanSnapshot,
    val usable: Boolean,
)

/**
 * 扫描索引存储（2.3.1 / L3）：SQLite(WAL) 按目录增量写，旧 `scan_snapshot.json` 为迁移源与只读副本。
 *
 * ## 迁移与兼容
 * - 首次打开发现索引未初始化且存在 `scan_snapshot.json`：整表读入后一个事务写入 SQLite，
 *   记录 `(version, settings_sig)`；旧 JSON 原样保留不删不改（只读副本一个版本）。
 * - 之后每次 [load]：校验 version 与行 JSON；不符或有坏行 → 返回 [ScanIndexLoaded.usable]=false
 *   的空快照，让本轮走全量；下次 [write] 会整表重建覆盖，不拿残缺索引冒险。
 * - SQLite 打不开 / 迁移失败 → 自动回退到旧 `JsonStore(scan_snapshot.json)` 读写——数据不丢、
 *   应用可用，只是没有 L3 的增量写收益。
 *
 * ## 增量写
 * [write] 与上次已落盘的目录树做 diff：只把新增/变化的目录 UPSERT、消失的目录 DELETE；
 * 首次写入或作废重建（无基线）才整表重建。无变化且不更新全检时间时零写盘。
 *
 * 所有操作经同一把锁串行；`LocalRepository` 侧的 `scanMutex` 负责与扫描流程的互斥。
 */
class ScanIndexStore internal constructor(
    dir: File,
    private val openPersistence: (File) -> ScanIndexPersistence?,
) {

    constructor(dir: File) : this(
        dir,
        openPersistence = { file ->
            runCatching { SqliteScanIndexPersistence(file) }.getOrNull()
        },
    )

    private val dir: File = dir.absoluteFile.apply { mkdirs() }
    private val legacyFile = File(this.dir, SCAN_INDEX_LEGACY_FILE)
    private val dbFile = File(this.dir, SCAN_INDEX_DB_FILE)
    private val legacyStore = JsonStore(legacyFile)
    private val dirSerializer = ScanSnapshot.DirSnapshot.serializer()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
    private val lock = Any()

    private var opened = false
    private var legacyMode = false
    private var persistence: ScanIndexPersistence? = null

    /** 上次已落盘的目录树（diff 基线）；null = 还没加载过 / 基线作废 */
    private var lastPersisted: Map<String, ScanSnapshot.DirSnapshot>? = null

    /** 读索引。首次会触发迁移；数据库不可用时自动回退旧 JSON。 */
    fun load(): ScanIndexLoaded = synchronized(lock) { loadLocked() }

    /** 上次全量扫描时间（毫秒）；0 = 从未全检 / 回退模式 */
    fun lastFullCheckAt(): Long = synchronized(lock) {
        if (legacyMode) return@synchronized 0L
        val p = ensurePersistenceLocked() ?: return@synchronized 0L
        p.getMeta(META_LAST_FULL_CHECK)?.toLongOrNull() ?: 0L
    }

    /**
     * 落盘本轮目录树。
     *
     * @param fullCheckAt 本轮是全量扫描（forceFull / 首次无快照 / 定期全检到期）时传当前时间，
     *   用于刷新「上次全检」；增量轮次传 null 不动它。
     * 有 SQLite 时只写 diff；回退模式与旧实现一致（整个 JSON 快照）。
     */
    fun write(snapshot: ScanSnapshot, fullCheckAt: Long? = null): Boolean = synchronized(lock) {
        val p = ensurePersistenceLocked()
        if (p == null || legacyMode) {
            return@synchronized legacyStore.write(ScanSnapshot.serializer(), snapshot)
        }
        if (lastPersisted == null) {
            // 还没读过：先加载（可能触发迁移 / 发现作废），diff 基线必须是磁盘真实内容
            loadLocked()
            if (legacyMode || persistence == null) {
                return@synchronized legacyStore.write(ScanSnapshot.serializer(), snapshot)
            }
        }
        val old = lastPersisted
        val change = diffScanDirs(old, snapshot.dirs)
        if (change.isEmpty && fullCheckAt == null) return@synchronized true

        val startedNs = System.nanoTime()
        val rewrite = old == null
        val ok: Boolean
        if (rewrite) {
            val rows = snapshot.dirs.map { (key, dir) -> key to json.encodeToString(dirSerializer, dir) }
            ok = runCatching { p.rewriteAll(rows) }.getOrDefault(false)
            if (ok) PerfStats.add(KEY_REWRITE, 1L)
        } else {
            val upserts = change.upserts.map { (key, dir) -> key to json.encodeToString(dirSerializer, dir) }
            ok = runCatching { p.applyChange(upserts, change.deletes) }.getOrDefault(false)
            if (ok) {
                if (upserts.isNotEmpty()) PerfStats.add(KEY_DIR_UPSERT, upserts.size.toLong())
                if (change.deletes.isNotEmpty()) PerfStats.add(KEY_DIR_DELETE, change.deletes.size.toLong())
            }
        }
        if (!ok) {
            warn("scan_index.db 写入失败（upserts=${change.upserts.size} deletes=${change.deletes.size}），下次保存重试")
            return@synchronized false
        }
        runCatching {
            p.putMeta(META_VERSION, snapshot.version.toString())
            p.putMeta(META_SETTINGS_SIG, snapshot.settingsSig)
            if (fullCheckAt != null) p.putMeta(META_LAST_FULL_CHECK, fullCheckAt.toString())
        }
        lastPersisted = LinkedHashMap(snapshot.dirs)
        PerfStats.recordWrite(estimateBytes(change), (System.nanoTime() - startedNs) / 1_000_000L)
        true
    }

    /** 作废索引（清刮削结果 / 恢复备份后调用）：清空全部目录、重置全检时间，下一轮强制全量。 */
    fun invalidate(): Boolean = synchronized(lock) {
        val p = ensurePersistenceLocked()
        if (p == null || legacyMode) {
            return@synchronized legacyStore.write(ScanSnapshot.serializer(), ScanSnapshot())
        }
        val ok = runCatching { p.rewriteAll(emptyList()) }.getOrDefault(false)
        if (!ok) {
            warn("scan_index.db 作废失败")
            return@synchronized false
        }
        runCatching {
            p.putMeta(META_VERSION, ScanSnapshot.VERSION.toString())
            p.putMeta(META_SETTINGS_SIG, "")
            p.putMeta(META_LAST_FULL_CHECK, "0")
        }
        lastPersisted = emptyMap()
        true
    }

    /** 关闭数据库连接（备份恢复替换文件前必须调用）。幂等；下次读写会重新打开。 */
    fun close() = synchronized(lock) {
        runCatching { persistence?.close() }
        persistence = null
        opened = false
        legacyMode = false
        lastPersisted = null
    }

    // ---------------- 内部：加载 / 迁移 ----------------

    private fun loadLocked(): ScanIndexLoaded {
        val p = ensurePersistenceLocked()
        if (p == null || legacyMode) return readLegacyModeLocked()
        val rows = runCatching { p.loadDirs() }.getOrElse { e ->
            warn("读取 scan_index.db 失败，回退旧 JSON 存储", e)
            switchToLegacyLocked()
            return readLegacyModeLocked()
        }
        if (rows == null) {
            // 索引未初始化：有旧 scan_snapshot.json 就迁移，没有就是空索引。
            // lastPersisted 保持 null——首次 write 必须走整表重建（rewriteAll 会置
            // initialized 标记），否则增量 UPSERT 落进未初始化的库，下次 load 仍当未初始化。
            if (!legacyFile.isFile) {
                lastPersisted = null
                return ScanIndexLoaded(ScanSnapshot(), true)
            }
            val parsed = readLegacyJsonLocked()
            if (parsed == null) {
                warn("scan_snapshot.json 解析失败，回退旧 JSON 存储（保留原文件）")
                switchToLegacyLocked()
                return readLegacyModeLocked()
            }
            if (!rewriteMigratedLocked(p, parsed)) {
                warn("迁移 scan_snapshot.json 到 scan_index.db 失败，回退旧 JSON 存储")
                switchToLegacyLocked()
                return readLegacyModeLocked()
            }
            return ScanIndexLoaded(parsed, true)
        }
        // 已初始化的索引：版本不符 → 作废（等全量重建）
        val version = p.getMeta(META_VERSION)?.toIntOrNull()
        if (version != ScanSnapshot.VERSION) {
            warn("扫描索引版本不符（${version ?: "无"} != ${ScanSnapshot.VERSION}），作废走全量")
            lastPersisted = null
            return ScanIndexLoaded(ScanSnapshot(), false)
        }
        val settingsSig = p.getMeta(META_SETTINGS_SIG).orEmpty()
        val dirs = LinkedHashMap<String, ScanSnapshot.DirSnapshot>()
        var badRows = 0
        for ((key, row) in rows) {
            val dir = runCatching { json.decodeFromString(dirSerializer, row) }.getOrNull()
            if (dir != null) dirs[key] = dir else badRows++
        }
        if (badRows > 0) {
            warn("scan_index.db 有 $badRows 行损坏，作废走全量（下次写入整表重建覆盖）")
            lastPersisted = null
            return ScanIndexLoaded(ScanSnapshot(), false)
        }
        lastPersisted = LinkedHashMap(dirs)
        return ScanIndexLoaded(
            ScanSnapshot(version = version, settingsSig = settingsSig, dirs = dirs),
            true,
        )
    }

    private fun ensurePersistenceLocked(): ScanIndexPersistence? {
        if (opened) return persistence
        opened = true
        val p = openPersistence(dbFile)
        persistence = p
        if (p == null) {
            legacyMode = true
            warn("SQLite 不可用，回退 scan_snapshot.json 存储")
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
    }

    private fun readLegacyModeLocked(): ScanIndexLoaded {
        val snap = legacyStore.read(ScanSnapshot.serializer(), ScanSnapshot())
        return ScanIndexLoaded(snap, true)
    }

    /** 读旧 scan_snapshot.json（损坏时退回 .bak）；都读不出返回 null */
    private fun readLegacyJsonLocked(): ScanSnapshot? {
        val direct = decodeLegacyFile(legacyFile)
        if (direct != null) return direct
        val bak = File(dir, "$SCAN_INDEX_LEGACY_FILE.bak")
        if (bak.isFile) {
            val fromBak = decodeLegacyFile(bak)
            if (fromBak != null) {
                warn("scan_snapshot.json 无法解析，改用 .bak 迁移")
                return fromBak
            }
        }
        return null
    }

    private fun decodeLegacyFile(f: File): ScanSnapshot? {
        val text = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        if (text.isBlank()) return null
        return runCatching { json.decodeFromString(ScanSnapshot.serializer(), text) }.getOrNull()
    }

    /** 把 [parsed] 整表写进 SQLite 并记录版本/签名；失败返回 false（原 db 内容不变） */
    private fun rewriteMigratedLocked(p: ScanIndexPersistence, parsed: ScanSnapshot): Boolean {
        val rows = parsed.dirs.map { (key, dir) -> key to json.encodeToString(dirSerializer, dir) }
        if (!runCatching { p.rewriteAll(rows) }.getOrDefault(false)) return false
        runCatching {
            p.putMeta(META_VERSION, parsed.version.toString())
            p.putMeta(META_SETTINGS_SIG, parsed.settingsSig)
        }
        lastPersisted = LinkedHashMap(parsed.dirs)
        info("已从 scan_snapshot.json 迁移到 scan_index.db（${parsed.dirs.size} 个目录），原文件保留为只读副本")
        return true
    }

    private fun estimateBytes(change: ScanDirChange): Long {
        var len = 0L
        for ((_, dir) in change.upserts) {
            len += json.encodeToString(dirSerializer, dir).toByteArray(Charsets.UTF_8).size.toLong()
        }
        return len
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
