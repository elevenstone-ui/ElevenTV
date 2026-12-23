package com.eleventv.tv.data.store

import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.eleventv.tv.data.scan.ScanSnapshot
import com.eleventv.tv.data.scan.diffScanDirs
import com.eleventv.tv.data.util.PerfStats
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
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
 * 单目录索引行的存储载荷（2.3.10 / 审查 四.4 / F-30）。
 *
 * 把目录行拆成两列：
 * - [metaJson]：指纹 + 子目录列表 + NFO 已读列表 + verifiedAt/stableRounds（轻量，
 *   `load()` 只读这一列就能完成版本校验、变化判定与回放可行性判定）；
 * - [filesJson]：该目录被接受的视频文件列表（重内容，万级目录时是解析耗时的大头）——
 *   只有真正回放到该目录时由 [ScanIndexPersistence.loadDirFiles] 按需读取解码。
 */
internal data class ScanDirPayload(val metaJson: String, val filesJson: String)

/** 目录索引行的轻量部分（对应 [ScanSnapshot.DirSnapshot] 除 `files` 外的字段）。 */
@Serializable
internal data class ScanDirMeta(
    val fingerprint: String,
    val subDirs: List<ScanSnapshot.SnapDir> = emptyList(),
    val nfoFiles: List<ScanSnapshot.SnapFile> = emptyList(),
    val verifiedAt: Long = 0L,
    val stableRounds: Int = 0,
)

/**
 * 扫描索引底层持久化抽象（2.3.1 / L3，2.3.10 拆列 + 事务内写元数据）。
 *
 * 与 [LibraryPersistence] 同款拆法：生产用 Android `SQLiteDatabase`，JVM 单测用内存假实现
 * 把「迁移、指纹、增量 diff、损坏回退」整条编排钉住——android.database.sqlite 在 JVM
 * 单测里是抛异常的桩，没法直接跑。
 */
internal interface ScanIndexPersistence {

    /**
     * 读全部目录的轻量元数据（dirKey → [ScanDirMeta] 的 JSON；**不读 files 重列**）。
     * 返回 null 表示索引尚未初始化（还没迁移/写入过）；空 Map 表示已初始化的空索引。
     */
    fun loadDirMetas(): Map<String, String>?

    /** 按需读单个目录的 files 列表 JSON（重内容）；行不存在或读取失败返回 null */
    fun loadDirFiles(dirKey: String): String?

    /**
     * 2.4.10 审查 P3-1：批量读取多个目录的 files 列表 JSON（一次查询 / 一次加锁）。
     * 回放整棵子树时用，避免每目录一次查询 + 解码；默认实现退化为逐个调用 [loadDirFiles]。
     */
    fun loadDirFilesBatch(dirKeys: Collection<String>): Map<String, String> {
        if (dirKeys.isEmpty()) return emptyMap()
        val out = HashMap<String, String>(dirKeys.size)
        for (key in dirKeys) {
            loadDirFiles(key)?.let { out[key] = it }
        }
        return out
    }

    fun getMeta(key: String): String?

    /**
     * 增量写：**同一个事务**里 UPSERT [upserts]（dirKey → [ScanDirPayload]）、DELETE [deletes]，
     * 并写入 [meta]（version/settingsSig/上次全检时间，2.3.10 / F-23：不再与数据分成两次提交）。
     */
    fun applyChange(
        upserts: List<Pair<String, ScanDirPayload>>,
        deletes: List<String>,
        meta: Map<String, String>,
    ): Boolean

    /**
     * 整表重建：一个事务里清空重写并标记已初始化，同时写入 [meta]
     * （首次迁移 / 作废重建 / invalidate）。
     */
    fun rewriteAll(dirs: List<Pair<String, ScanDirPayload>>, meta: Map<String, String>): Boolean

    fun close()
}

/**
 * SQLite（WAL）实现。
 *
 * ## 表结构
 * - `scan_dirs(dir_key TEXT PRIMARY KEY, meta TEXT, files TEXT)`：一行一个目录；
 *   `meta` 是轻量 [ScanDirMeta] JSON，`files` 是 `List<SnapFile>` JSON（2.3.10 / F-30 拆列）；
 * - `meta(key TEXT PRIMARY KEY, value TEXT)`：初始化标记、快照版本、设置签名、上次全检时间。
 *
 * ## 旧表升级
 * 2.3.1~2.3.9 的表是 `(dir_key, data)` 整行 JSON。打开时发现缺少 `meta` 列直接丢弃旧表重建：
 * 索引本身只是加速缓存，`meta.initialized/version` 保留 → 本次 `load()` 得到空目录索引；
 * 下一轮扫描指纹全不命中，自动实扫全库并用新结构写回（不清 `last_full_check_at`）。
 */
internal class SqliteScanIndexPersistence(file: File) : ScanIndexPersistence {

    private val file: File = file.absoluteFile
    private val db: SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(this.file.absolutePath, null)

    init {
        db.enableWriteAheadLogging()
        val cols = HashSet<String>()
        runCatching {
            db.rawQuery("PRAGMA table_info(scan_dirs)", null).use { c ->
                while (c.moveToNext()) cols += c.getString(1)
            }
        }
        if (cols.isNotEmpty() && "meta" !in cols) {
            // 旧 (dir_key, data) 结构：丢掉旧行，保留 meta（initialized/version 等）
            runCatching { db.execSQL("DROP TABLE scan_dirs") }
        }
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS scan_dirs (" +
                "dir_key TEXT PRIMARY KEY NOT NULL, meta TEXT NOT NULL, files TEXT NOT NULL)",
        )
        db.execSQL("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
    }

    override fun loadDirMetas(): Map<String, String>? {
        if (getMeta(META_INITIALIZED) != "1") return null
        val out = LinkedHashMap<String, String>()
        // 只 SELECT meta 列：files 重内容不随启动 / 扫描读入内存
        db.rawQuery("SELECT dir_key, meta FROM scan_dirs ORDER BY dir_key ASC", null).use { c ->
            while (c.moveToNext()) out[c.getString(0)] = c.getString(1)
        }
        return out
    }

    override fun loadDirFiles(dirKey: String): String? =
        db.rawQuery("SELECT files FROM scan_dirs WHERE dir_key=?", arrayOf(dirKey)).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    override fun loadDirFilesBatch(dirKeys: Collection<String>): Map<String, String> {
        if (dirKeys.isEmpty()) return emptyMap()
        val keys = dirKeys.toList()
        val out = HashMap<String, String>(keys.size)
        var start = 0
        while (start < keys.size) {
            val end = minOf(keys.size, start + BATCH_QUERY_CHUNK)
            val chunk = keys.subList(start, end)
            // 分块 IN 查询：SQLite 单条语句绑定变量数有上限，500 远低于默认 999
            val placeholders = chunk.joinToString(",") { "?" }
            db.rawQuery(
                "SELECT dir_key, files FROM scan_dirs WHERE dir_key IN ($placeholders)",
                chunk.toTypedArray(),
            ).use { c ->
                while (c.moveToNext()) out[c.getString(0)] = c.getString(1)
            }
            start = end
        }
        return out
    }

    override fun getMeta(key: String): String? =
        db.rawQuery("SELECT value FROM meta WHERE key=?", arrayOf(key)).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    override fun applyChange(
        upserts: List<Pair<String, ScanDirPayload>>,
        deletes: List<String>,
        meta: Map<String, String>,
    ): Boolean = try {
        db.beginTransaction()
        try {
            // 2.4.4（审查 #7）：循环外编译语句并在事务内复用，避免逐行 execSQL/update 重编译
            if (deletes.isNotEmpty()) {
                db.withStatement("DELETE FROM scan_dirs WHERE dir_key=?") { stmt ->
                    for (key in deletes) {
                        stmt.clearBindings()
                        stmt.bindString(1, key)
                        stmt.executeUpdateDelete()
                    }
                }
            }
            val newRows = ArrayList<Pair<String, ScanDirPayload>>()
            if (upserts.isNotEmpty()) {
                db.withStatement("UPDATE scan_dirs SET meta=?, files=? WHERE dir_key=?") { stmt ->
                    for ((key, payload) in upserts) {
                        stmt.clearBindings()
                        stmt.bindString(1, payload.metaJson)
                        stmt.bindString(2, payload.filesJson)
                        stmt.bindString(3, key)
                        if (stmt.executeUpdateDelete() == 0) newRows += key to payload
                    }
                }
                if (newRows.isNotEmpty()) {
                    db.withStatement("INSERT INTO scan_dirs(dir_key, meta, files) VALUES(?, ?, ?)") { stmt ->
                        for ((key, payload) in newRows) {
                            stmt.clearBindings()
                            stmt.bindString(1, key)
                            stmt.bindString(2, payload.metaJson)
                            stmt.bindString(3, payload.filesJson)
                            stmt.executeInsert()
                        }
                    }
                }
            }
            // 2.3.10（F-23）：version/settingsSig/lastFullCheck 与行数据同一事务提交，
            // 崩溃不会留下「数据已写、元数据未写」的中间态（反之亦然）
            writeMetaTx(meta)
            db.setTransactionSuccessful()
            true
        } finally {
            db.endTransaction()
        }
    } catch (e: Exception) {
        warn("scan_index.db 增量写失败", e)
        false
    }

    override fun rewriteAll(dirs: List<Pair<String, ScanDirPayload>>, meta: Map<String, String>): Boolean = try {
        db.beginTransaction()
        try {
            db.execSQL("DELETE FROM scan_dirs")
            db.withStatement("INSERT INTO scan_dirs(dir_key, meta, files) VALUES(?, ?, ?)") { stmt ->
                for ((key, payload) in dirs) {
                    stmt.clearBindings()
                    stmt.bindString(1, key)
                    stmt.bindString(2, payload.metaJson)
                    stmt.bindString(3, payload.filesJson)
                    stmt.executeInsert()
                }
            }
            writeMetaTx(mapOf(META_INITIALIZED to "1"))
            writeMetaTx(meta)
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

    private fun writeMetaTx(meta: Map<String, String>) {
        if (meta.isEmpty()) return
        db.withStatement("INSERT OR REPLACE INTO meta(key, value) VALUES(?, ?)") { stmt ->
            for ((key, value) in meta) {
                stmt.clearBindings()
                stmt.bindString(1, key)
                stmt.bindString(2, value)
                stmt.executeUpdateDelete()
            }
        }
    }

    private fun warn(msg: String, e: Throwable? = null) {
        runCatching { if (e != null) Log.w(TAG, msg, e) else Log.w(TAG, msg) }
    }

    private companion object {
        const val TAG = "ElevenTV"
        /** 单条 IN 查询最多绑定的目录键数（低于 SQLite 默认 999 变量上限） */
        const val BATCH_QUERY_CHUNK = 500
    }
}

/**
 * 读索引的结果：[usable]=false 表示快照作废（版本不符/损坏/迁移失败），调用方必须全量重扫。
 *
 * [loadFiles]（2.3.10 / F-30）：`load()` 返回的 [snapshot] 中目录的 `files` 是占位空列表
 * （`filesDeferred=true`），回放到某目录时通过它按需解码该目录的 files 列表；null 表示
 * 回退模式 / 迁移后直接得到的完整快照（files 已在内存里）。
 */
data class ScanIndexLoaded(
    val snapshot: ScanSnapshot,
    val usable: Boolean,
    val loadFiles: ((String) -> List<ScanSnapshot.SnapFile>?)? = null,
    /** 2.4.10 审查 P3-1：批量懒解码（回放整棵子树时一次加锁、一次 IN 查询） */
    val loadFilesBatch: ((Collection<String>) -> Map<String, List<ScanSnapshot.SnapFile>>?)? = null,
)

/**
 * 扫描索引存储（2.3.1 / L3）：SQLite(WAL) 按目录增量写，旧 `scan_snapshot.json` 为迁移源与只读副本。
 *
 * ## 迁移与兼容
 * - 首次打开发现索引未初始化且存在 `scan_snapshot.json`：整表读入后一个事务写入 SQLite，
 *   记录 `(version, settings_sig, last_full_check_at)`；旧 JSON 原样保留不删不改（只读副本一个版本）。
 * - 之后每次 [load]：校验 version 与行 JSON；不符或有坏行 → 返回 [ScanIndexLoaded.usable]=false
 *   的空快照，让本轮走全量；下次 [write] 会整表重建覆盖，不拿残缺索引冒险。
 * - SQLite 打不开 / 迁移失败 → 自动回退到旧 `JsonStore(scan_snapshot.json)` 读写——数据不丢、
 *   应用可用，只是没有 L3 的增量写收益。回退模式把全检时间也存进快照 JSON（2.3.10 / P3-3）。
 *
 * ## 增量写
 * [write] 与上次已落盘的目录树做 diff：只把新增/变化的目录 UPSERT、消失的目录 DELETE；
 * 首次写入或作废重建（无基线）才整表重建。无变化且不更新全检时间时零写盘。
 *
 * ## 拆列与按需解码（2.3.10 / 审查 四.4 / F-30）
 * 行拆成轻量 meta 列与重内容 files 列：[load] 只解 meta，目录变化判定与回放可行性判定
 * 全部只看 meta（指纹本身已覆盖全部文件签名）；真正要回放某棵子树时才经 [ScanIndexLoaded.loadFiles]
 * 懒解码对应行的 files 列。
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
    private val dirMetaSerializer = ScanDirMeta.serializer()
    private val filesSerializer = ListSerializer(ScanSnapshot.SnapFile.serializer())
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

    /** 上次全量扫描时间（毫秒）；0 = 从未全检 */
    fun lastFullCheckAt(): Long = synchronized(lock) {
        val p = ensurePersistenceLocked()
        if (p == null || legacyMode) {
            // 2.3.10（审查 P3-3）：回退模式不再恒 0——时间戳随旧快照 JSON 一起持久化，
            // 回退期间仍按 7 天周期增量扫描，而不是每次都被判成全检到期。
            return@synchronized legacyStore.read(ScanSnapshot.serializer(), ScanSnapshot()).lastFullCheckAt
        }
        p.getMeta(META_LAST_FULL_CHECK)?.toLongOrNull() ?: 0L
    }

    /**
     * 落盘本轮目录树。
     *
     * @param fullCheckAt 本轮是全量扫描（forceFull / 首次无快照 / 定期全检到期）时传当前时间，
     *   用于刷新「上次全检」；增量轮次传 null 不动它。
     * 有 SQLite 时只写 diff（元数据与行数据同一事务）；回退模式写旧 JSON 快照。
     */
    fun write(snapshot: ScanSnapshot, fullCheckAt: Long? = null): Boolean = synchronized(lock) {
        val p = ensurePersistenceLocked()
        if (p == null || legacyMode) {
            return@synchronized writeLegacyLocked(snapshot, fullCheckAt)
        }
        if (lastPersisted == null) {
            // 还没读过：先加载（可能触发迁移 / 发现作废），diff 基线必须是磁盘真实内容
            loadLocked()
            if (legacyMode || persistence == null) {
                return@synchronized writeLegacyLocked(snapshot, fullCheckAt)
            }
        }
        val old = lastPersisted
        val change = diffScanDirs(old, snapshot.dirs)
        // 2.3.10（审查 P3-7 / F-24）：基线为空（未初始化 / 版本作废 / 坏行）时，即便新快照
        // 目录也为空、且不是全检轮，也必须走一次整表重建把 version/settingsSig 刷新，
        // 否则下次 load 仍看到旧版本号/坏行再次作废。有基线时的「无变化零写盘」不变。
        if (old != null && change.isEmpty && fullCheckAt == null) return@synchronized true

        val startedNs = System.nanoTime()
        val rewrite = old == null
        // 2.3.10（F-23）：元数据与行数据放进同一事务（不再分开两次提交）
        val metaUpdates = LinkedHashMap<String, String>()
        metaUpdates[META_VERSION] = snapshot.version.toString()
        metaUpdates[META_SETTINGS_SIG] = snapshot.settingsSig
        if (fullCheckAt != null) metaUpdates[META_LAST_FULL_CHECK] = fullCheckAt.toString()

        // 2.3.10（F-22）：编码每个目录时顺手累计落盘字节，不再在写完后二次序列化统计
        var bytes = 0L
        val ok: Boolean
        if (rewrite) {
            val payloads = ArrayList<Pair<String, ScanDirPayload>>(snapshot.dirs.size)
            for ((key, dir) in snapshot.dirs) {
                val payload = encodeDir(dir)
                payloads += key to payload
                bytes += payloadByteSize(payload)
            }
            ok = runCatching { p.rewriteAll(payloads, metaUpdates) }.getOrDefault(false)
            if (ok) PerfStats.add(KEY_REWRITE, 1L)
        } else {
            val payloads = ArrayList<Pair<String, ScanDirPayload>>(change.upserts.size)
            for ((key, dir) in change.upserts) {
                val payload = encodeDir(dir)
                payloads += key to payload
                bytes += payloadByteSize(payload)
            }
            ok = runCatching { p.applyChange(payloads, change.deletes, metaUpdates) }.getOrDefault(false)
            if (ok) {
                if (payloads.isNotEmpty()) PerfStats.add(KEY_DIR_UPSERT, payloads.size.toLong())
                if (change.deletes.isNotEmpty()) PerfStats.add(KEY_DIR_DELETE, change.deletes.size.toLong())
            }
        }
        if (!ok) {
            warn("scan_index.db 写入失败（upserts=${change.upserts.size} deletes=${change.deletes.size}），下次保存重试")
            return@synchronized false
        }
        lastPersisted = LinkedHashMap(snapshot.dirs)
        PerfStats.recordWrite(bytes, (System.nanoTime() - startedNs) / 1_000_000L)
        true
    }

    /** 作废索引（清刮削结果 / 恢复备份后调用）：清空全部目录、重置全检时间，下一轮强制全量。 */
    fun invalidate(): Boolean = synchronized(lock) {
        val p = ensurePersistenceLocked()
        if (p == null || legacyMode) {
            return@synchronized legacyStore.write(ScanSnapshot.serializer(), ScanSnapshot())
        }
        val meta = mapOf(
            META_VERSION to ScanSnapshot.VERSION.toString(),
            META_SETTINGS_SIG to "",
            META_LAST_FULL_CHECK to "0",
        )
        val ok = runCatching { p.rewriteAll(emptyList(), meta) }.getOrDefault(false)
        if (!ok) {
            warn("scan_index.db 作废失败")
            return@synchronized false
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
        val rows = runCatching { p.loadDirMetas() }.getOrElse { e ->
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
        for ((key, metaJson) in rows) {
            val dir = decodeMeta(metaJson)?.also { it.filesDeferred = true }
            if (dir != null) dirs[key] = dir else badRows++
        }
        if (badRows > 0) {
            warn("scan_index.db 有 $badRows 行损坏，作废走全量（下次写入整表重建覆盖）")
            lastPersisted = null
            return ScanIndexLoaded(ScanSnapshot(), false)
        }
        lastPersisted = LinkedHashMap(dirs)
        // 2.3.10（F-30）：files 重列按需读取——只有扫描决定回放某目录时才解码该行
        // 2.4.4（审查 #4）：闭包可能与 close()/invalidate()/备份恢复并发，读取必须回到
        // 同一把锁内并确认持久化实例未被关闭/替换，否则 close 后的懒解码会撞已关连接。
        val resolver: (String) -> List<ScanSnapshot.SnapFile>? = { key ->
            synchronized(lock) {
                val cur = persistence
                if (cur !== p || legacyMode) {
                    null
                } else {
                    runCatching {
                        cur.loadDirFiles(key)?.let { filesJson ->
                            json.decodeFromString(filesSerializer, filesJson)
                        }
                    }.getOrNull()
                }
            }
        }
        return ScanIndexLoaded(
            ScanSnapshot(version = version, settingsSig = settingsSig, dirs = dirs),
            true,
            loadFiles = resolver,
            loadFilesBatch = { keys ->
                synchronized(lock) {
                    val cur = persistence
                    if (cur !== p || legacyMode) {
                        null
                    } else {
                        runCatching {
                            cur.loadDirFilesBatch(keys).mapValues { (_, filesJson) ->
                                json.decodeFromString(filesSerializer, filesJson)
                            }
                        }.getOrNull()
                    }
                }
            },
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

    /**
     * 回退模式（2.3.10 / 审查 P3-3）：没有 SQLite 时快照整份写 JSON，把全检时间也放进
     * [ScanSnapshot.lastFullCheckAt]：全检轮更新它，增量轮保持磁盘上的原值。
     */
    private fun writeLegacyLocked(snapshot: ScanSnapshot, fullCheckAt: Long?): Boolean {
        val at = fullCheckAt ?: runCatching {
            legacyStore.read(ScanSnapshot.serializer(), ScanSnapshot()).lastFullCheckAt
        }.getOrDefault(0L)
        return legacyStore.write(ScanSnapshot.serializer(), snapshot.copy(lastFullCheckAt = at))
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

    /** 把 [parsed] 整表写进 SQLite 并记录版本/签名/全检时间（同一事务）；失败返回 false（原 db 内容不变） */
    private fun rewriteMigratedLocked(p: ScanIndexPersistence, parsed: ScanSnapshot): Boolean {
        val rows = parsed.dirs.map { (key, dir) -> key to encodeDir(dir) }
        val meta = LinkedHashMap<String, String>()
        meta[META_VERSION] = parsed.version.toString()
        meta[META_SETTINGS_SIG] = parsed.settingsSig
        if (parsed.lastFullCheckAt > 0L) meta[META_LAST_FULL_CHECK] = parsed.lastFullCheckAt.toString()
        if (!runCatching { p.rewriteAll(rows, meta) }.getOrDefault(false)) return false
        lastPersisted = LinkedHashMap(parsed.dirs)
        info("已从 scan_snapshot.json 迁移到 scan_index.db（${parsed.dirs.size} 个目录），原文件保留为只读副本")
        return true
    }

    /** 编码一个目录为「轻量 meta + 重 files」两段 JSON（每个目录只序列化一次） */
    private fun encodeDir(dir: ScanSnapshot.DirSnapshot): ScanDirPayload = ScanDirPayload(
        metaJson = json.encodeToString(
            dirMetaSerializer,
            ScanDirMeta(
                fingerprint = dir.fingerprint,
                subDirs = dir.subDirs,
                nfoFiles = dir.nfoFiles,
                verifiedAt = dir.verifiedAt,
                stableRounds = dir.stableRounds,
            ),
        ),
        filesJson = json.encodeToString(filesSerializer, dir.files),
    )

    private fun decodeMeta(metaJson: String): ScanSnapshot.DirSnapshot? =
        runCatching { json.decodeFromString(dirMetaSerializer, metaJson) }.getOrNull()?.let { m ->
            ScanSnapshot.DirSnapshot(
                fingerprint = m.fingerprint,
                files = emptyList(),
                subDirs = m.subDirs,
                nfoFiles = m.nfoFiles,
                verifiedAt = m.verifiedAt,
                stableRounds = m.stableRounds,
            )
        }

    /** 落盘字节统计：按已序列化 JSON 无分配计算 UTF-8 字节数（2.4.4 / 审查 #7） */
    private fun payloadByteSize(payload: ScanDirPayload): Long =
        utf8ByteLength(payload.metaJson).toLong() +
            utf8ByteLength(payload.filesJson).toLong()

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
