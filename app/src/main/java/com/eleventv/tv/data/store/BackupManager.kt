package com.eleventv.tv.data.store

import com.eleventv.tv.data.model.AppText
import com.eleventv.tv.data.model.TextId
import com.eleventv.tv.data.model.text
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * 本机数据备份/恢复。
 *
 * ## 为什么自己写而不是用 Android Backup / SAF
 *
 * - 应用的 `android:allowBackup=false`，且 TV 没有可靠的云备份通道；
 * - 这台电视上 SAF 文件选择器是系统占位桩（CREATE_DOCUMENT → DocumentsStub，
 *   OPEN_DOCUMENT → DummyPickActivity），弹不出文件管理器，标准「用户选 U 盘」路径不可用；
 * - 于是导出落到应用外部专属目录的 `backup/`，换机/刷机前用 adb 取放一个 zip 即可。
 *
 * ## 备份格式
 *
 * 一个 zip，内含：
 * - 受管数据文件（见 [DATA_FILES]）的原始字节，逐条目存入；
 * - [MANIFEST]：JSON，记录格式版本、生成时间、每个条目的名字/字节数/SHA-256。
 *
 * 校验走两道：manifest 自身能解析且格式版本兼容；每个条目的 SHA-256 与实测一致。
 * 任何一道失败都整包拒绝，不写入任何数据文件——宁可用户手动换包，也不半套覆盖。
 *
 * ## 内存与解压规模上限（2.2.28 / 审查 P2）
 *
 * 导入与预览都**流式**读取：manifest 单独限长，数据条目边解压边算摘要、边写暂存文件，
 * 不再 `readBytes()` 把整包内容塞进内存。同时给单文件、整包与 manifest 设置明确的
 * 字节上限（[Limits]），只按**实际解压字节数**判定——不信任 ZIP 头里声明的 size。
 *
 * ## 恢复的原子性与崩溃恢复（2.2.28 / 审查 P1）
 *
 * 恢复分两阶段：
 * 1. 解压到 `.restore.tmp` 暂存文件并重新核对大小/SHA-256，此阶段不碰正式文件；
 * 2. 为每个目标记录原始状态（存在则复制 `.preimport` 快照，不存在也记下
 *    `originallyExisted=false`），写 [JOURNAL] 恢复日志，再逐个原子替换。
 *
 * 任一步失败都回滚：原来存在的用快照**原子写回**，原来不存在的删除本次新建文件，
 * 不再出现「失败后残留一半新文件」。进程在提交中途被杀时，下次启动
 * [recoverInterruptedRestore] 会按恢复日志把状态拉回导入前。
 *
 * ## 备份 v2（2.3.0 / L1）
 *
 * 媒体库改用 SQLite(WAL) 后（见 [LibraryStore]），备份包里的媒体库条目从 `library.json`
 * 换成 `library.db`，manifest 的 `format` 升到 2：
 * - 导出：调用方用 [export] 的 `overrides` 传入 checkpoint 后的一致快照（避免把正在写的
 *   WAL 主文件直接打进去）；找不到 `library.db` 时（旧 JSON 回退模式 / 旧数据目录）
 *   仍按 `library.json` 导出，manifest 同样记 format=2。
 * - 校验：format=1 的旧包仍只认旧白名单（含 `library.json`）；format>=2 认 `library.db`，
 *   也兼容只含 `library.json` 的包，但两者不能同时出现（同一逻辑库两套数据会互相覆盖）。
 * - 恢复：v2 的 `library.db` 按普通受管文件原子替换并清理旧 `-wal`/`-shm`；恢复 v1 包
 *   （或含 `library.json` 的包）成功后丢弃现有 `library.db` 三件套，让启动时从恢复的
 *   `library.json` 重新迁移——旧版本备份可恢复，且不会残留旧库盖过恢复结果。
 *
 * ## 2.3.6 备份安全修正（审查 P1-2 / P2-1 / P2-2）
 * - 恢复 v2 包时本机旧 `library.json` 的移除移入阶段二事务（快照 + 日志 + 提交点前删除，
 *   删不掉或中途崩溃都回滚），杜绝「提交后删失败 → 下次启动旧 JSON 反向覆盖恢复库」；
 * - 导出的媒体库来源以 `overrides` 为准（LegacyJson 回退模式显式传 `library.json`），
 *   不再被磁盘上残留的损坏/陈旧 `library.db` 顶替；
 * - 快照前的 WAL checkpoint 校验 `(busy, log, checkpointed)` 并在 busy 时重试
 *   （见 [LibraryStore] / [SqliteLibraryPersistence.snapshotTo]）。
 *
 * 本类不依赖 Android Context，只操作传入的目录，便于 JVM 单测用临时目录跑全流程。
 */
class BackupManager internal constructor(
    /** 数据目录，即 `files/eleventv/` */
    private val dataDir: File,
    /** 备份 zip 的存放目录，即 `getExternalFilesDir("backup")` */
    private val backupDir: File,
    /** 导入/预览的字节上限；默认值面向 2GB 内存的电视，单测可注入更小的值 */
    private val limits: Limits,
) {

    constructor(dataDir: File, backupDir: File) : this(dataDir, backupDir, Limits())

    /** 仅单测注入：提交某个条目之前返回 true 则模拟写入失败（生产路径恒为 null） */
    internal var failBeforeReplace: ((String) -> Boolean)? = null

    /** 仅单测注入：事务内删除某个条目（如旧 library.json）前返回 true 则模拟删除失败（生产路径恒为 null） */
    internal var failBeforeDelete: ((String) -> Boolean)? = null

    internal data class Limits(
        val maxManifestBytes: Int = DEFAULT_MAX_MANIFEST_BYTES,
        val maxEntryBytes: Long = DEFAULT_MAX_ENTRY_BYTES,
        val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
    )

    /** 会被备份的数据文件（v2 逻辑清单：媒体库走 library.db）。顺序固定，manifest 与 zip 条目都按此顺序写。 */
    val dataFiles: List<String> = DATA_FILES_V2

    /** 列出备份目录里已有的 zip，按文件名倒序（最新在前） */
    fun listBackups(): List<BackupFile> = backupDir.listFiles { f ->
        f.isFile && f.name.startsWith(PREFIX) && f.name.endsWith(SUFFIX)
    }?.sortedByDescending { it.name }
        ?.map { BackupFile(it.name, it.length(), it.name.removePrefix(PREFIX).removeSuffix(SUFFIX)) }
        ?: emptyList()

    /** zip 在磁盘上的实际路径，供 UI 显示 / adb 取用 */
    fun backupPath(name: String): File = File(backupDir, name)

    /** 备份目录本身（空文件名会让 File.parent 退到上一级，所以单独暴露） */
    fun dir(): File = backupDir

    /**
     * 删除一份备份 zip。
     *
     * 只允许删除 [backupDir] 内、命名符合 `eleventv-backup-<stamp>.zip` 的普通文件：
     * 名字必须不含路径分隔符与 `..`，且 canonical 父目录正好是备份目录本身，
     * 避免界面传入构造的名字把目录外（或通过符号链接指向目录外）的文件删掉。
     * 删除失败不抛异常，返回 [DeleteResult.Failure] 交给界面提示。
     */
    fun delete(name: String): DeleteResult {
        if (!isBackupName(name)) {
            return DeleteResult.Failure(text(TextId.BACKUP_DELETE_BAD_NAME, name))
        }
        val dirRoot = runCatching { backupDir.canonicalFile }.getOrNull()
            ?: return DeleteResult.Failure(text(TextId.BACKUP_DIR_UNAVAILABLE))
        val target = runCatching { backupPath(name).canonicalFile }.getOrNull()
            ?: return DeleteResult.Failure(text(TextId.BACKUP_DELETE_FAILED))
        if (target.parentFile != dirRoot) {
            return DeleteResult.Failure(text(TextId.BACKUP_DELETE_BAD_NAME, name))
        }
        if (!target.exists()) return DeleteResult.Failure(text(TextId.BACKUP_NOT_FOUND))
        if (!target.isFile) return DeleteResult.Failure(text(TextId.BACKUP_DELETE_FAILED))
        val ok = runCatching { target.delete() && !target.exists() }.getOrDefault(false)
        return if (ok) DeleteResult.Success else DeleteResult.Failure(text(TextId.BACKUP_DELETE_FAILED))
    }

    /** 备份文件名是否合法：前缀与后缀之间必须有非空时间戳，且不含路径分隔符与 `..` */
    private fun isBackupName(name: String): Boolean {
        if (name.length <= PREFIX.length + SUFFIX.length) return false
        if (!name.startsWith(PREFIX) || !name.endsWith(SUFFIX)) return false
        val stamp = name.substring(PREFIX.length, name.length - SUFFIX.length)
        if (stamp.isBlank()) return false
        if (name.contains('/') || name.contains('\\') || name.contains('\u0000') || name.contains("..")) return false
        return File(name).name == name
    }

    /**
     * 导出：把当前所有存在的数据文件打包成一个 zip。
     *
     * 每个数据文件**只顺序读一次**：写入 zip 条目的同时更新 SHA-256，最后再写 manifest。
     * 旧实现先 `readBytes()` 整文件算摘要、再读一遍写 zip，既多一次 I/O 又产生与文件
     * 等大的 `ByteArray`（审查 P3）；ZipFile 按名字取条目，manifest 放最后不影响兼容。
     *
     * @param overrides 条目名 → 替代源文件（例如导出前已 checkpoint 的 `library.db` 快照）。
     *   压缩包里的条目名与 manifest 仍用逻辑条目名，源文件只是被读取，不会写回数据目录。
     * @return 备份文件名；没有任何数据文件时返回 null（不产出空包）
     */
    fun export(stamp: String, overrides: Map<String, File> = emptyMap()): ExportResult {
        dataDir.mkdirs()
        backupDir.mkdirs()
        // 2.3.0（备份 v2）：媒体库优先打包 library.db（SQLite，由调用方经 overrides 传入一致快照）；
        // 没有 library.db 时（旧 JSON 回退模式 / 旧数据目录）按 library.json 导出。
        //
        // 2.3.6（审查 P2-2）：显式 overrides 优先于「磁盘上有什么」。LegacyJson 回退模式导出时
        // 调用方会传 library.json 的 override——即使磁盘上残留着一个打不开/陈旧的 library.db，
        // 也必须打包当前真正在用的 library.json，不能被库文件「顶替」。
        val present = ArrayList<Pair<String, File>>()
        for (dataFile in DATA_FILES) {
            if (dataFile == LIBRARY_JSON) {
                val explicitJson = overrides[LIBRARY_JSON]
                val explicitDb = overrides[LIBRARY_DB]
                when {
                    explicitJson != null -> {
                        if (explicitJson.isFile) present += LIBRARY_JSON to explicitJson
                    }
                    explicitDb != null -> {
                        if (explicitDb.isFile) present += LIBRARY_DB to explicitDb
                    }
                    else -> {
                        val dbSource = File(dataDir, LIBRARY_DB)
                        if (dbSource.isFile) {
                            present += LIBRARY_DB to dbSource
                        } else {
                            val jsonSource = File(dataDir, LIBRARY_JSON)
                            if (jsonSource.isFile) present += LIBRARY_JSON to jsonSource
                        }
                    }
                }
            } else {
                val source = overrides[dataFile] ?: File(dataDir, dataFile)
                if (source.isFile) present += dataFile to source
            }
        }
        if (present.isEmpty()) return ExportResult.Empty

        val manifestItems = StringBuilder()
        val name = PREFIX + stamp + SUFFIX
        val out = File(backupDir, name)
        val tmp = File(backupDir, "$name.tmp")
        runCatching {
            ZipOutputStream(FileOutputStream(tmp)).use { zip ->
                present.forEachIndexed { idx, (entryName, f) ->
                    zip.putNextEntry(ZipEntry(entryName))
                    val md = MessageDigest.getInstance("SHA-256")
                    val buf = ByteArray(BUFFER_BYTES)
                    var size = 0L
                    f.inputStream().use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            md.update(buf, 0, n)
                            zip.write(buf, 0, n)
                            size += n
                        }
                    }
                    zip.closeEntry()
                    if (idx > 0) manifestItems.append(',')
                    manifestItems.append("{\"name\":\"").append(escape(entryName))
                        .append("\",\"size\":").append(size)
                        .append(",\"sha256\":\"").append(hex(md.digest())).append("\"}")
                }
                val manifest = StringBuilder()
                manifest.append("{\"format\":").append(FORMAT_VERSION)
                manifest.append(",\"created\":\"").append(escape(stamp)).append("\"")
                manifest.append(",\"files\":[").append(manifestItems).append("]}")
                zip.putNextEntry(ZipEntry(MANIFEST))
                zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            if (!tmp.renameTo(out)) {
                out.delete()
                if (!tmp.renameTo(out)) throw BackupFailure(text(TextId.BACKUP_RENAME_FAILED))
            }
        }.onFailure {
            tmp.delete()
            return ExportResult.Failure(it.asText(TextId.BACKUP_EXPORT_FAILED))
        }
        return ExportResult.Success(name, out.length(), present.size)
    }

    /**
     * 预览 zip 内容：只校验 manifest 与 sha256，不写任何文件。
     * 设置页用它显示「这份备份含几个文件、什么时候生成」，导入前也可先校验。
     *
     * 条目流式校验，超过声明大小或全局上限立刻停止读取，不把内容整块读进内存。
     */
    fun inspect(name: String): InspectResult {
        val file = backupPath(name)
        if (!file.exists()) return InspectResult.Bad(text(TextId.BACKUP_NOT_FOUND))
        return runCatching {
            ZipFile(file).use { zip ->
                val parsed = readManifest(zip)
                checkStructure(zip, parsed)?.let { return@use InspectResult.Bad(it) }
                val problems = mutableListOf<AppText>()
                var usedTotal = 0L
                parsed.files.forEach { item ->
                    val e = zip.getEntry(item.name)
                    if (e == null) {
                        problems += text(TextId.BACKUP_MISSING_ITEM, item.name)
                        return@forEach
                    }
                    val md = MessageDigest.getInstance("SHA-256")
                    var bytesRead = 0L
                    var overflow = false
                    val limit = minOf(item.size, limits.maxEntryBytes, limits.maxTotalBytes - usedTotal)
                    val buf = ByteArray(BUFFER_BYTES)
                    zip.getInputStream(e).use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            bytesRead += n
                            if (bytesRead > limit) {
                                overflow = true
                                break
                            }
                            md.update(buf, 0, n)
                        }
                    }
                    when {
                        // 实际解压字节数超过声明大小（或上限）：立即停手，不把剩余内容读完
                        overflow -> problems += if (item.size > limit) {
                            text(TextId.BACKUP_TOO_LARGE)
                        } else {
                            text(TextId.BACKUP_SIZE_MISMATCH, item.name)
                        }
                        bytesRead != item.size -> problems += text(TextId.BACKUP_SIZE_MISMATCH, item.name)
                        hex(md.digest()) != item.sha256 ->
                            problems += text(TextId.BACKUP_SHA_MISMATCH, item.name)
                        else -> usedTotal += bytesRead
                    }
                }
                if (problems.isNotEmpty()) {
                    InspectResult.Bad(AppText.Join(problems, TextId.SENTENCE_SEP))
                } else {
                    InspectResult.Ok(parsed.created, parsed.files.map { it.name }, parsed.format)
                }
            }
        }.getOrElse { InspectResult.Bad(it.asText(TextId.BACKUP_READ_FAILED)) }
    }

    /**
     * 恢复：校验通过后流式解到暂存文件，再记录原始状态、写恢复日志并逐个原子覆盖。
     * 全部成功删日志与快照；任一步失败回滚（含删除本次新建的文件）。
     */
    fun restore(name: String): RestoreResult {
        val file = backupPath(name)
        if (!file.exists()) return RestoreResult.Failure(text(TextId.BACKUP_NOT_FOUND))

        val inspected = inspect(name)
        if (inspected !is InspectResult.Ok) {
            return RestoreResult.Failure(
                (inspected as? InspectResult.Bad)?.reason ?: text(TextId.BACKUP_VERIFY_FAILED),
            )
        }
        // 再校验一次条目名：这是「写文件」的唯一入口，不能指望调用方先调过 inspect()。
        // 见 validateNames 的注释（P1-4：构造 manifest 里的 "../../x" 可越界写）。
        validateNames(inspected.names, inspected.format)?.let { return RestoreResult.Failure(it) }

        dataDir.mkdirs()

        // ---- 阶段一：流式解压到暂存文件，边解边核对大小与 SHA-256 ----
        // 此阶段不碰任何正式数据文件；失败只需清掉暂存文件。
        val staged = ArrayList<Staged>()
        val manifest: Manifest = runCatching {
            ZipFile(file).use { zip ->
                val parsed = readManifest(zip)
                checkStructure(zip, parsed)?.let { throw BackupFailure(it) }
                parsed.files.forEach { item ->
                    val e = zip.getEntry(item.name)
                        ?: throw BackupFailure(text(TextId.BACKUP_MISSING_ITEM, item.name))
                    val tmp = File(dataDir, item.name + RESTORE_TMP_SUFFIX)
                    zip.getInputStream(e).use { input ->
                        staged += stageEntry(item, input, tmp)
                    }
                }
                parsed
            }
        }.getOrElse { e ->
            staged.forEach { it.tmp.delete() }
            return RestoreResult.Failure(e.asText(TextId.BACKUP_READ_FAILED))
        }

        // ---- 阶段二：快照 → 恢复日志 → 逐个提交 ----
        val states = ArrayList<TargetState>()
        /** 事务内要删除的本机残留文件（目前只有恢复 v2 库后要清掉的旧 library.json） */
        val removalStates = ArrayList<TargetState>()
        var modified = 0
        var removalsDone = 0
        try {
            manifest.files.forEach { item ->
                val target = File(dataDir, item.name)
                if (target.exists()) {
                    val snap = File(dataDir, item.name + PRE_IMPORT_SUFFIX)
                    if (!copyAtomically(target, snap)) {
                        throw BackupFailure(text(TextId.BACKUP_SNAPSHOT_FAILED, item.name))
                    }
                    states += TargetState(target, snap, originallyExisted = true)
                } else {
                    // 原来不存在的目标也必须记下来：失败时要删掉本次新建的文件（审查 P1）
                    states += TargetState(target, snapshot = null, originallyExisted = false)
                }
            }
            // 2.3.6（审查 P1-2）：恢复 v2 备份（含 library.db）时，本机可能残留旧 library.json
            // 只读副本。原实现把它放在「删 JOURNAL 提交点之后」清理——进程在中间被杀或删除
            // 失败，下次启动 LibraryStore 会按指纹把旧 JSON 重新导入，反向覆盖刚恢复的库。
            // 现在把它纳入阶段二事务：先备份 .preimport 并写入恢复日志，与库文件一起提交；
            // 中途崩溃可按日志回滚，删不掉则整个恢复失败并回滚，绝不留下「库是新的、json 是旧的」。
            val restoredNames = manifest.files.map { it.name }
            if (LIBRARY_DB in restoredNames && LIBRARY_JSON !in restoredNames) {
                val legacy = File(dataDir, LIBRARY_JSON)
                if (legacy.exists()) {
                    val snap = File(dataDir, LIBRARY_JSON + PRE_IMPORT_SUFFIX)
                    if (!copyAtomically(legacy, snap)) {
                        throw BackupFailure(text(TextId.BACKUP_SNAPSHOT_FAILED, LIBRARY_JSON))
                    }
                    removalStates += TargetState(legacy, snap, originallyExisted = true, removeOnCommit = true)
                }
            }
            // 日志落盘之后再动正式文件；进程在提交中途被杀，下次启动可按日志回滚
            // （含旧 library.json：日志里记为「原来存在」，恢复时会把 .preimport 拷回去）
            if (!writeJournal(states + removalStates)) {
                throw BackupFailure(text(TextId.BACKUP_SNAPSHOT_FAILED, JOURNAL))
            }
            staged.forEachIndexed { index, item ->
                modified = index + 1
                if (failBeforeReplace?.invoke(item.name) == true || !replaceFile(item.tmp, item.target)) {
                    throw BackupFailure(text(TextId.BACKUP_WRITE_FAILED, item.name))
                }
            }
            // 事务内移除旧 library.json（在提交点之前；失败则抛异常走回滚）
            removalStates.forEachIndexed { idx, st ->
                // 2.4.10 审查 P3-14：先判断注入失败再记录下标——未删除的文件不需要回滚覆盖
                if (failBeforeDelete?.invoke(st.target.name) == true) {
                    throw BackupFailure(text(TextId.BACKUP_WRITE_FAILED, st.target.name))
                }
                removalsDone = idx + 1
                val ok = runCatching {
                    !st.target.exists() || (st.target.delete() && !st.target.exists())
                }.getOrDefault(false)
                if (!ok) throw BackupFailure(text(TextId.BACKUP_WRITE_FAILED, st.target.name))
            }
            // 提交点：先删恢复日志（此后视为导入成功），再清掉 .preimport 快照
            File(dataDir, JOURNAL).delete()
            states.forEach { it.snapshot?.delete() }
            removalStates.forEach { it.snapshot?.delete() }
            cleanupLibraryAfterRestore(manifest.files.map { it.name })
            return RestoreResult.Success(staged.size)
        } catch (e: Throwable) {
            // 回滚：已改动的目标恢复原样；原来不存在的删掉；未动过的目标保持原样
            val rolled = rollback(states, modified) + (manifest.files.size - states.size)
            val removalsRolledOk = rollbackRemovals(removalStates, removalsDone)
            if (rolled == manifest.files.size && removalsRolledOk) {
                File(dataDir, JOURNAL).delete()
            }
            // 本次恢复过 library.db 但被回滚：旧的 -wal/-shm 与新恢复回来的主文件不匹配，清掉
            if (manifest.files.any { it.name == LIBRARY_DB }) deleteLibraryDbSidecars()
            staged.forEach { if (it.tmp.exists()) it.tmp.delete() }
            return RestoreResult.Failure(
                text(
                    TextId.BACKUP_RESTORE_FAILED_ROLLED,
                    e.asText(TextId.BACKUP_RESTORE_FAILED),
                    rolled,
                    manifest.files.size,
                ),
            )
        }
    }

    /**
     * 上次恢复在提交中途被杀（或回滚本身失败）后的启动恢复：按恢复日志把数据目录
     * 拉回导入前的状态。返回 true 表示执行了恢复；没有日志 / 恢复失败返回 false
     * （失败时保留日志与快照，下次启动还能再试）。
     */
    fun recoverInterruptedRestore(): Boolean {
        val journal = File(dataDir, JOURNAL)
        if (!journal.isFile) return false
        val entries = parseJournal(journal) ?: return false
        var allOk = true
        entries.forEach { (name, existed) ->
            val target = File(dataDir, name)
            val snap = File(dataDir, name + PRE_IMPORT_SUFFIX)
            val ok = if (existed) {
                snap.isFile && copyAtomically(snap, target)
            } else {
                runCatching {
                    target.delete()
                    !target.exists()
                }.getOrDefault(false)
            }
            // 残留的暂存文件无论恢复结果如何都不再需要
            runCatching { File(dataDir, name + RESTORE_TMP_SUFFIX).delete() }
            if (!ok) allOk = false
        }
        if (!allOk) return false
        entries.forEach { (name, _) -> File(dataDir, name + PRE_IMPORT_SUFFIX).delete() }
        runCatching { File(dataDir, JOURNAL + TMP_SUFFIX).delete() }
        journal.delete()
        // 回滚到导入前的 library.db 后，残留的 -wal/-shm 对应的是被回滚掉的那份，不能留着
        if (entries.any { it.first == LIBRARY_DB }) deleteLibraryDbSidecars()
        return true
    }

    /**
     * 恢复成功提交后对媒体库文件的兼容清理（2.3.0 / 备份 v2）。
     *
     * - 恢复了 `library.db`：删掉旧的 `library.db-wal` / `-shm`（它们属于导入前的库，
     *   留着会被 SQLite 当作新库的 WAL 重放）。
     *   本机残留的旧 `library.json` 只读副本已在**事务内**移除（2.3.6 / 审查 P1-2：
     *   快照 + 恢复日志 + 提交点前删除，删不掉或中途崩溃都会回滚），这里不再做
     *   提交点之后的静默删除；
     * - 恢复了 `library.json`（v1 旧包或旧 JSON 回退包）：丢弃现有 `library.db` 三件套，
     *   让下次启动按恢复出的 `library.json` 重新迁移——否则旧库会盖过恢复结果。
     */
    private fun cleanupLibraryAfterRestore(restoredNames: List<String>) {
        if (LIBRARY_DB in restoredNames) {
            deleteLibraryDbSidecars()
        } else if (LIBRARY_JSON in restoredNames) {
            runCatching { File(dataDir, LIBRARY_DB).delete() }
            deleteLibraryDbSidecars()
        }
    }

    private fun deleteLibraryDbSidecars() {
        runCatching { File(dataDir, LIBRARY_DB_WAL).delete() }
        runCatching { File(dataDir, LIBRARY_DB_SHM).delete() }
    }

    /** 是否存在上次导入失败留下的 `.preimport` 快照或恢复日志 */
    fun hasPendingRollback(): Boolean =
        File(dataDir, JOURNAL).exists() ||
            dataDir.listFiles { f -> f?.name?.endsWith(PRE_IMPORT_SUFFIX) == true }?.isNotEmpty() == true

    /**
     * 校验 manifest 里的条目名。返回错误文案，`null` = 全部合法。
     *
     * ## 为什么必须校验（2.2.9，P1-4）
     *
     * [inspect] 原来只校验「条目在 zip 里取得到、大小与 sha256 对得上」，
     * 从不检查名字本身。而 [restore] 是 `File(dataDir, name)` 直接拼路径再写出去：
     * 一个 `"../../evil.json"` 或 `"sub/x.json"` 就能把字节写到 `dataDir` 之外
     * （应用私有的其它文件、乃至外部专属目录里的任何东西）。
     *
     * manifest 确实是我们自己导出的，但**恢复入口接受任意 zip**：`backupDir` 是
     * 外部专属目录，adb 就能往里丢一个构造好的包。破坏的是「只覆盖受管数据文件」
     * 这个不变量——将来若把 dataDir 换成外部目录，风险只会更大。
     *
     * 三道闸：
     * 1. 必须在 [DATA_FILES] 白名单里（这一条就足以挡住绝大多数构造包）；
     * 2. 名字里不许出现分隔符与 `..`（快速给出更准确的文案，不依赖 canonicalFile 的行为）；
     * 3. `canonicalFile` 的父目录必须**正好**是数据目录本身——防止符号链接、
     *    以及「文件名本身合法但解析后跑出去」这类情况。
     */
    private fun validateNames(names: List<String>, format: Int): AppText? {
        val dataRoot = runCatching { dataDir.canonicalFile }.getOrNull()
            ?: return text(TextId.BACKUP_DIR_UNAVAILABLE)
        // v1 包沿用旧白名单（含 library.json，不含 library.db）；v2 认 library.db，也兼容
        // 只含 library.json 的包（旧 JSON 回退模式导出），但同一个包里两者不能同时出现。
        val hasDb = LIBRARY_DB in names
        val hasLegacyJson = LIBRARY_JSON in names
        if (format >= 2 && hasDb && hasLegacyJson) {
            return text(TextId.BACKUP_MANIFEST_CORRUPT)
        }
        val listed = if (format >= 2) DATA_FILES_V2.joinToString("/") else DATA_FILES.joinToString("/")
        for (n in names) {
            val known = if (format <= 1) {
                n in DATA_FILES
            } else {
                when (n) {
                    LIBRARY_DB -> true
                    LIBRARY_JSON -> !hasDb
                    else -> n in DATA_FILES_V2
                }
            }
            if (!known) {
                return text(TextId.BACKUP_UNKNOWN_ENTRY, n, listed)
            }
            if (n.contains('/') || n.contains('\\') || n.contains("..")) {
                return text(TextId.BACKUP_BAD_NAME, n)
            }
            val target = runCatching { File(dataDir, n).canonicalFile }.getOrNull()
                ?: return text(TextId.BACKUP_UNPARSABLE_NAME, n)
            if (target.parentFile != dataRoot) {
                return text(TextId.BACKUP_ESCAPE_PATH, n)
            }
        }
        return null
    }

    /**
     * 读 manifest 并做全部声明层面校验：存在、大小上限、可解析、格式版本、受管文件名、
     * 不重复、单条与整包大小上限。任何一项不过都抛 [BackupFailure]，由调用方转文案。
     */
    private fun readManifest(zip: ZipFile): Manifest {
        val entry = zip.getEntry(MANIFEST)
            ?: throw BackupFailure(text(TextId.BACKUP_NO_MANIFEST, MANIFEST))
        val bytes = readAtMost(zip.getInputStream(entry), limits.maxManifestBytes)
            ?: throw BackupFailure(text(TextId.BACKUP_TOO_LARGE))
        val parsed = parseManifest(String(bytes, Charsets.UTF_8))
            ?: throw BackupFailure(text(TextId.BACKUP_MANIFEST_CORRUPT))
        if (parsed.format > FORMAT_VERSION) {
            throw BackupFailure(text(TextId.BACKUP_FORMAT_NEWER, parsed.format, FORMAT_VERSION))
        }
        val names = parsed.files.map { it.name }
        validateNames(names, parsed.format)?.let { throw BackupFailure(it) }
        if (names.toSet().size != names.size) {
            throw BackupFailure(text(TextId.BACKUP_MANIFEST_CORRUPT))
        }
        var total = 0L
        parsed.files.forEach { item ->
            if (item.size > limits.maxEntryBytes ||
                item.size > limits.maxTotalBytes - total
            ) {
                throw BackupFailure(text(TextId.BACKUP_TOO_LARGE))
            }
            if (item.sha256.length != 64) {
                throw BackupFailure(text(TextId.BACKUP_MANIFEST_CORRUPT))
            }
            total += item.size
        }
        return parsed
    }

    /**
     * ZIP 结构检查：拒绝重复条目与 manifest 未声明的多余条目。
     * 缺失条目留给后续逐条检查，以便给出更准确的「缺少 x」文案。
     */
    private fun checkStructure(zip: ZipFile, manifest: Manifest): AppText? {
        val names = zip.entries().asSequence().map { it.name }.toList()
        if (names.toSet().size != names.size) {
            return text(TextId.BACKUP_MANIFEST_CORRUPT)
        }
        val expected = HashSet<String>(manifest.files.size + 1)
        expected += MANIFEST
        manifest.files.forEach { expected += it.name }
        if (names.any { it !in expected }) {
            return text(TextId.BACKUP_MANIFEST_CORRUPT)
        }
        return null
    }

    /** 把一个条目流式写到暂存文件并核对大小与 SHA-256；失败清掉自己的暂存文件 */
    private fun stageEntry(item: Manifest.Item, input: InputStream, tmp: File): Staged {
        tmp.delete()
        try {
            val md = MessageDigest.getInstance("SHA-256")
            var count = 0L
            val buf = ByteArray(BUFFER_BYTES)
            FileOutputStream(tmp).use { out ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    count += n
                    // 不按 ZIP 声明的大小无限读：实际字节一超过 manifest 声明就停
                    if (count > item.size) {
                        throw BackupFailure(text(TextId.BACKUP_SIZE_MISMATCH, item.name))
                    }
                    md.update(buf, 0, n)
                    out.write(buf, 0, n)
                }
                out.flush()
                out.fd.sync()
            }
            if (count != item.size) {
                throw BackupFailure(text(TextId.BACKUP_SIZE_MISMATCH, item.name))
            }
            if (hex(md.digest()) != item.sha256) {
                throw BackupFailure(text(TextId.BACKUP_SHA_MISMATCH, item.name))
            }
            return Staged(item.name, tmp, File(dataDir, item.name))
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    /**
     * 回滚：`states` 里下标 `< modified` 的条目可能已被改动，需要恢复/删除；
     * 其余条目还没动过，保持原样即可。返回处于「导入前状态」的文件数。
     */
    private fun rollback(states: List<TargetState>, modified: Int): Int {
        var rolled = 0
        states.forEachIndexed { idx, st ->
            val ok = when {
                idx >= modified -> true
                st.originallyExisted -> {
                    val snap = st.snapshot
                    snap != null && copyAtomically(snap, st.target)
                }
                else -> runCatching {
                    st.target.delete()
                    !st.target.exists()
                }.getOrDefault(false)
            }
            if (ok) {
                rolled++
                // 恢复成功后快照使命结束；恢复失败的快照保留，供下次启动重试
                runCatching { st.snapshot?.delete() }
            }
        }
        return rolled
    }

    /**
     * 回滚事务内被删除的本机文件（2.3.6 / 审查 P1-2）：前 [done] 个可能已被删除，用 `.preimport`
     * 快照按原样拷回；删掉目标前的状态本来就还在的也安全（覆盖为同一份内容）。
     * 返回是否全部恢复成功（未动过的直接算成功）。
     */
    private fun rollbackRemovals(removals: List<TargetState>, done: Int): Boolean {
        var allOk = true
        removals.forEachIndexed { idx, st ->
            if (idx < done) {
                val snap = st.snapshot
                val ok = snap != null && copyAtomically(snap, st.target)
                if (!ok) allOk = false
                // 恢复成功后快照使命结束；恢复失败保留快照，供下次启动重试
                if (ok) runCatching { snap.delete() }
            } else {
                runCatching { st.snapshot?.delete() }
            }
        }
        return allOk
    }

    /** 原子复制：先写 `.copy.tmp` 并 fsync，再替换目标；目标不可用时返回 false */
    private fun copyAtomically(source: File, dest: File): Boolean {
        val tmp = File(dest.parentFile, dest.name + COPY_TMP_SUFFIX)
        return try {
            source.inputStream().use { input ->
                FileOutputStream(tmp).use { out ->
                    input.copyTo(out, BUFFER_BYTES)
                    out.flush()
                    out.fd.sync()
                }
            }
            replaceFile(tmp, dest)
        } catch (e: Exception) {
            false
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    /** 用 [tmp] 替换 [target]：同分区 rename 优先（原子替换），失败才删目标再重命名 */
    private fun replaceFile(tmp: File, target: File): Boolean {
        if (!tmp.isFile) return false
        if (tmp.renameTo(target)) return true
        return runCatching {
            target.delete()
            tmp.renameTo(target)
        }.getOrDefault(false)
    }

    /** 写恢复日志：每行 `文件名\t导入前是否存在(1/0)`，整份临时文件 + fsync + 原子替换 */
    private fun writeJournal(states: List<TargetState>): Boolean {
        val journal = File(dataDir, JOURNAL)
        val tmp = File(dataDir, JOURNAL + TMP_SUFFIX)
        val content = buildString {
            append("v=").append(JOURNAL_VERSION).append('\n')
            states.forEach {
                append(it.target.name).append('\t')
                    .append(if (it.originallyExisted) '1' else '0').append('\n')
            }
        }
        return try {
            FileOutputStream(tmp).use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            replaceFile(tmp, journal)
        } catch (e: Exception) {
            false
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    /** 读恢复日志；格式不符 / 含非法文件名 / 重复条目返回 null（不据此动任何文件） */
    private fun parseJournal(file: File): List<Pair<String, Boolean>>? {
        val lines = try {
            file.readText(Charsets.UTF_8).lines().filter { it.isNotEmpty() }
        } catch (e: Exception) {
            return null
        }
        if (lines.firstOrNull() != "v=$JOURNAL_VERSION") return null
        val out = ArrayList<Pair<String, Boolean>>(lines.size - 1)
        val seen = HashSet<String>()
        for (line in lines.drop(1)) {
            val parts = line.split('\t')
            if (parts.size != 2) return null
            val name = parts[0]
            val managed = name in DATA_FILES || name == LIBRARY_DB
            if (!managed || !seen.add(name)) return null
            val existed = when (parts[1]) {
                "1" -> true
                "0" -> false
                else -> return null
            }
            out += name to existed
        }
        if (out.isEmpty()) return null
        return out
    }

    /** 最多读 [max] 字节；超过上限返回 null（错误由调用方映射为「超出上限」） */
    private fun readAtMost(input: InputStream, max: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(BUFFER_BYTES)
        var total = 0
        input.use { stream ->
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                total += n
                if (total > max) return null
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    // ---- 纯函数：manifest 解析（private，单测通过 inspect 间接覆盖） ----

    private data class Manifest(val format: Int, val created: String, val files: List<Item>) {
        data class Item(val name: String, val size: Long, val sha256: String)
    }

    private data class Staged(val name: String, val tmp: File, val target: File)

    private data class TargetState(
        val target: File,
        val snapshot: File?,
        val originallyExisted: Boolean,
        /** true = 提交时删除该文件（2.3.6 / 审查 P1-2：恢复 v2 库后移除本机旧 library.json） */
        val removeOnCommit: Boolean = false,
    )

    private fun parseManifest(text: String): Manifest? {
        val format = FORMAT_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val created = CREATED_REGEX.find(text)?.groupValues?.get(1) ?: return null
        // 条目是 {"name":..,"size":..,"sha256":..} 的序列，逐段抓
        val items = mutableListOf<Manifest.Item>()
        ITEM_REGEX.findAll(text).forEach { m ->
            items += Manifest.Item(m.groupValues[1], m.groupValues[2].toLong(), m.groupValues[3])
        }
        if (items.isEmpty()) return null
        return Manifest(format, created, items)
    }

    private fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return out.toString()
    }

    /** JSON 字符串转义：除引号/反斜杠外，控制字符也按 JSON 规范转义，避免生成非法 manifest */
    private fun escape(s: String): String {
        val out = StringBuilder(s.length + 8)
        for (c in s) {
            when (c) {
                '\\' -> out.append("\\\\")
                '"' -> out.append("\\\"")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> if (c < ' ') out.append("\\u%04x".format(c.code)) else out.append(c)
            }
        }
        return out.toString()
    }

    companion object {
        // manifest 解析在每次 inspect / restore / 启动恢复都会走，正则只编译一次
        private val FORMAT_REGEX = Regex("\"format\"\\s*:\\s*(\\d+)")
        private val CREATED_REGEX = Regex("\"created\"\\s*:\\s*\"([^\"]*)\"")
        private val ITEM_REGEX =
            Regex("\\{\"name\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"size\"\\s*:\\s*(\\d+)\\s*,\\s*\"sha256\"\\s*:\\s*\"([0-9a-f]+)\"\\}")

        /**
         * 受管数据文件——与 LocalRepository 的 store 一一对应，不含 subs/ 字幕目录。
         *
         * 不含 live_probe.wal：它是 LiveProbeService 探测期间的增量日志（运行时文件），
         * 正常结束就会合并进 live_probe.json 并删除；崩溃残留由下次启动重放后清理。
         *
         * 不含 iptv_index.json 与 iptv/：它们是 IptvService 运行期的分源缓存（2.2.36 / M1）；
         * 导出备份前由 exportLegacySnapshot 把全部源合并写回受管的 iptv_cache.json，
         * 恢复时再把该整表迁回分源布局——备份格式与旧版本兼容性都不变。
         */
        /** v1 / LegacyJson 回退模式的媒体库条目名（2.3.6 起对外暴露：调用方需经 overrides 指定导出源） */
        const val LIBRARY_JSON = "library.json"
        /** 备份 v2 的媒体库条目名（SQLite 一致快照，见 [LibraryStore]） */
        const val LIBRARY_DB = "library.db"
        private const val LIBRARY_DB_WAL = "library.db-wal"
        private const val LIBRARY_DB_SHM = "library.db-shm"

        /**
         * v1 受管数据文件（旧备份格式，仍用于读取/恢复旧包）。
         *
         * 不含 live_probe.wal：它是 LiveProbeService 探测期间的增量日志（运行时文件），
         * 正常结束就会合并进 live_probe.json 并删除；崩溃残留由下次启动重放后清理。
         *
         * 不含 iptv_index.json 与 iptv/：它们是 IptvService 运行期的分源缓存（2.2.36 / M1）；
         * 导出备份前由 exportLegacySnapshot 把全部源合并写回受管的 iptv_cache.json，
         * 恢复时再把该整表迁回分源布局——备份格式与旧版本兼容性都不变。
         */
        private val DATA_FILES = listOf(
            "servers.json",
            "settings.json",
            LIBRARY_JSON,
            "playback.json",
            "track_prefs.json",
            "iptv_cache.json",
            "epg_cache.json",
            "live_favorites.json",
            "live_probe.json",
        )

        /** v2 受管数据文件：媒体库由 library.db 取代 library.json（2.3.0 / 备份 v2） */
        private val DATA_FILES_V2 = DATA_FILES.map { if (it == LIBRARY_JSON) LIBRARY_DB else it }

        /** 备份格式版本：2 = 媒体库 library.db（2.3.0 / L1） */
        private const val FORMAT_VERSION = 2
        private const val MANIFEST = "manifest.json"
        private const val PREFIX = "eleventv-backup-"
        private const val SUFFIX = ".zip"
        private const val PRE_IMPORT_SUFFIX = ".preimport"
        private const val RESTORE_TMP_SUFFIX = ".restore.tmp"
        private const val COPY_TMP_SUFFIX = ".copy.tmp"
        private const val JOURNAL = ".restore-journal"
        private const val JOURNAL_VERSION = 1
        private const val TMP_SUFFIX = ".tmp"
        private const val BUFFER_BYTES = 32 * 1024
        private val HEX = "0123456789abcdef".toCharArray()
    }
}

private const val DEFAULT_MAX_MANIFEST_BYTES = 256 * 1024
private const val DEFAULT_MAX_ENTRY_BYTES = 64L * 1024 * 1024
private const val DEFAULT_MAX_TOTAL_BYTES = 256L * 1024 * 1024

data class BackupFile(val name: String, val size: Long, val stamp: String)

sealed interface ExportResult {
    data class Success(val name: String, val size: Long, val fileCount: Int) : ExportResult
    data object Empty : ExportResult
    data class Failure(val reason: AppText) : ExportResult
}

sealed interface InspectResult {
    /** [format] 为 manifest 的备份格式版本（1 = 旧包，2 = 备份 v2） */
    data class Ok(val created: String, val names: List<String>, val format: Int = 1) : InspectResult
    data class Bad(val reason: AppText) : InspectResult
}

sealed interface RestoreResult {
    data class Success(val fileCount: Int) : RestoreResult
    data class Failure(val reason: AppText) : RestoreResult
}

sealed interface DeleteResult {
    data object Success : DeleteResult
    data class Failure(val reason: AppText) : DeleteResult
}

/**
 * 备份流程内部的失败。带上 [AppText] 而不是拼好的中文串，
 * 这样 `catch` 里能原样交给界面按当前语言渲染（见 [AppText]）。
 */
private class BackupFailure(val text: AppText) : Exception()

/** 把 catch 到的异常转成用户可见文案：自己的失败直接取，系统异常带上原文兜底。 */
private fun Throwable.asText(fallback: TextId): AppText {
    (this as? BackupFailure)?.let { return it.text }
    val detail = message?.takeIf { it.isNotBlank() } ?: return text(fallback)
    return AppText.Join(listOf(text(fallback), AppText.Raw(": $detail")))
}
