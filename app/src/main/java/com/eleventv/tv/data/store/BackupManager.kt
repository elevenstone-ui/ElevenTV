package com.eleventv.tv.data.store

import com.eleventv.tv.data.model.AppText
import com.eleventv.tv.data.model.TextId
import com.eleventv.tv.data.model.text
import java.io.File
import java.io.FileOutputStream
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
 * - [MANIFEST]：JSON，记录格式版本、生成时间、每个条目的名字/字节数/SHA-256；
 * - 受管数据文件（见 [DATA_FILES]）的原始字节，逐条目存入。
 *
 * 校验走两道：manifest 自身能解析且格式版本兼容；每个条目的 SHA-256 与实测一致。
 * 任何一道失败都整包拒绝，不写入任何数据文件——宁可用户手动换包，也不半套覆盖。
 *
 * ## 恢复的原子性
 *
 * zip 合法后，先把当前所有数据文件复制成 `.preimport` 副本，再逐个覆盖；
 * 全部成功才删副本，任一步失败就把副本逐个写回。这样即使中途断电，
 * 下次启动至少能从 `.preimport` 捞回导入前的状态。
 *
 * 本类不依赖 Android Context，只操作传入的目录，便于 JVM 单测用临时目录跑全流程。
 */
class BackupManager(
    /** 数据目录，即 `files/eleventv/` */
    private val dataDir: File,
    /** 备份 zip 的存放目录，即 `getExternalFilesDir("backup")` */
    private val backupDir: File,
) {

    /** 会被备份的数据文件。顺序固定，manifest 与 zip 条目都按此顺序写，便于比对。 */
    val dataFiles: List<String> = DATA_FILES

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
     * 导出：把当前所有存在的数据文件打包成一个 zip。
     * @return 备份文件名；没有任何数据文件时返回 null（不产出空包）
     */
    fun export(stamp: String): ExportResult {
        dataDir.mkdirs()
        backupDir.mkdirs()
        val present = DATA_FILES.map { File(dataDir, it) }.filter { it.exists() }
        if (present.isEmpty()) return ExportResult.Empty

        val manifest = StringBuilder()
        manifest.append("{\"format\":").append(FORMAT_VERSION)
        manifest.append(",\"created\":\"").append(escape(stamp)).append("\"")
        manifest.append(",\"files\":[")
        present.forEachIndexed { idx, f ->
            if (idx > 0) manifest.append(',')
            val digest = sha256(f.readBytes())
            manifest.append("{\"name\":\"").append(escape(f.name))
                .append("\",\"size\":").append(f.length())
                .append(",\"sha256\":\"").append(digest).append("\"}")
        }
        manifest.append("]}")

        val name = PREFIX + stamp + SUFFIX
        val out = File(backupDir, name)
        val tmp = File(backupDir, "$name.tmp")
        runCatching {
            ZipOutputStream(FileOutputStream(tmp)).use { zip ->
                zip.putNextEntry(ZipEntry(MANIFEST))
                zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                present.forEach { f ->
                    zip.putNextEntry(ZipEntry(f.name))
                    f.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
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
     */
    fun inspect(name: String): InspectResult {
        val file = backupPath(name)
        if (!file.exists()) return InspectResult.Bad(text(TextId.BACKUP_NOT_FOUND))
        return runCatching {
            ZipFile(file).use { zip ->
                val manifestEntry = zip.getEntry(MANIFEST)
                    ?: return@use InspectResult.Bad(text(TextId.BACKUP_NO_MANIFEST, MANIFEST))
                val text = zip.getInputStream(manifestEntry).readBytes().toString(Charsets.UTF_8)
                val parsed = parseManifest(text)
                    ?: return@use InspectResult.Bad(text(TextId.BACKUP_MANIFEST_CORRUPT))
                if (parsed.format > FORMAT_VERSION) {
                    return@use InspectResult.Bad(
                        text(TextId.BACKUP_FORMAT_NEWER, parsed.format, FORMAT_VERSION),
                    )
                }
                // 条目名在**预览阶段**就先校验一遍（P1-4）：让用户点「恢复」之前就看到
                // 「这个包不对」，而不是等覆盖到一半才发现。真正的把关仍在 restore()，
                // 因为安全检查不能依赖调用方先调过 inspect()。
                validateNames(parsed.files.map { it.name })?.let { return@use InspectResult.Bad(it) }
                val problems = mutableListOf<AppText>()
                parsed.files.forEach { item ->
                    val e = zip.getEntry(item.name)
                    if (e == null) {
                        problems += text(TextId.BACKUP_MISSING_ITEM, item.name)
                        return@forEach
                    }
                    zip.getInputStream(e).use { input ->
                        val bytes = input.readBytes()
                        if (bytes.size.toLong() != item.size) {
                            problems += text(TextId.BACKUP_SIZE_MISMATCH, item.name)
                        } else if (sha256(bytes) != item.sha256) {
                            problems += text(TextId.BACKUP_SHA_MISMATCH, item.name)
                        }
                    }
                }
                if (problems.isNotEmpty()) {
                    InspectResult.Bad(AppText.Join(problems, TextId.SENTENCE_SEP))
                } else {
                    InspectResult.Ok(parsed.created, parsed.files.map { it.name })
                }
            }
        }.getOrElse { InspectResult.Bad(it.asText(TextId.BACKUP_READ_FAILED)) }
    }

    /**
     * 恢复：校验通过后先把当前数据文件备份成 `.preimport`，再逐个覆盖。
     * 全部成功删副本；任一步失败回滚。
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
        validateNames(inspected.names)?.let { return RestoreResult.Failure(it) }

        val entries: Map<String, ByteArray> = runCatching {
            ZipFile(file).use { zip ->
                inspected.names.associateWith { n ->
                    zip.getEntry(n)?.let { zip.getInputStream(it).readBytes() }
                        ?: throw BackupFailure(text(TextId.BACKUP_READ_ITEM_FAILED, n))
                }
            }
        }.getOrElse { return RestoreResult.Failure(it.asText(TextId.BACKUP_READ_FAILED)) }

        dataDir.mkdirs()
        // 只备份"将被覆盖"的文件，且用固定的 .preimport 后缀：断电后下次进来还能认出来
        val targets = inspected.names.map { File(dataDir, it) }
        val snapshots = mutableListOf<Pair<File, File>>()
        return runCatching {
            targets.forEach { target ->
                if (target.exists()) {
                    val snap = File(dataDir, target.name + PRE_IMPORT_SUFFIX)
                    target.copyTo(snap, overwrite = true)
                    if (!snap.exists()) throw BackupFailure(text(TextId.BACKUP_SNAPSHOT_FAILED, target.name))
                    snapshots += target to snap
                }
            }
            // 覆盖：先写 .tmp 再 rename，避免写到一半断电留下截断 JSON
            entries.forEach { (n, bytes) ->
                val target = File(dataDir, n)
                val tmp = File(dataDir, n + ".tmp")
                FileOutputStream(tmp).use { out ->
                    out.write(bytes)
                    out.flush()
                    out.fd.sync()
                }
                if (!tmp.renameTo(target)) {
                    target.delete()
                    if (!tmp.renameTo(target)) throw BackupFailure(text(TextId.BACKUP_WRITE_FAILED, n))
                }
            }
            snapshots.forEach { it.second.delete() }
            RestoreResult.Success(entries.size)
        }.getOrElse { e ->
            // 回滚：能救回多少救多少，并如实报告
            val rolled = snapshots.count { (target, snap) ->
                runCatching { snap.copyTo(target, overwrite = true); snap.delete() }.isSuccess
            }
            RestoreResult.Failure(
                text(
                    TextId.BACKUP_RESTORE_FAILED_ROLLED,
                    e.asText(TextId.BACKUP_RESTORE_FAILED),
                    rolled,
                    snapshots.size,
                ),
            )
        }
    }

    /** 是否存在上次导入失败留下的 `.preimport` 快照 */
    fun hasPendingRollback(): Boolean =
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
    private fun validateNames(names: List<String>): AppText? {
        val dataRoot = runCatching { dataDir.canonicalFile }.getOrNull()
            ?: return text(TextId.BACKUP_DIR_UNAVAILABLE)
        for (n in names) {
            if (n !in DATA_FILES) {
                return text(TextId.BACKUP_UNKNOWN_ENTRY, n, DATA_FILES.joinToString("/"))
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

    // ---- 纯函数：manifest 解析（private，单测通过 inspect 间接覆盖） ----

    private data class Manifest(val format: Int, val created: String, val files: List<Item>) {
        data class Item(val name: String, val size: Long, val sha256: String)
    }

    private fun parseManifest(text: String): Manifest? {
        val format = regexInt(text, "\"format\"\\s*:\\s*(\\d+)") ?: return null
        val created = regexStr(text, "\"created\"\\s*:\\s*\"([^\"]*)\"") ?: return null
        // 条目是 {"name":..,"size":..,"sha256":..} 的序列，逐段抓
        val items = mutableListOf<Manifest.Item>()
        val itemRegex = Regex("\\{\"name\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"size\"\\s*:\\s*(\\d+)\\s*,\\s*\"sha256\"\\s*:\\s*\"([0-9a-f]+)\"\\}")
        itemRegex.findAll(text).forEach { m ->
            items += Manifest.Item(m.groupValues[1], m.groupValues[2].toLong(), m.groupValues[3])
        }
        if (items.isEmpty()) return null
        return Manifest(format, created, items)
    }

    private fun regexInt(text: String, pattern: String): Int? =
        Regex(pattern).find(text)?.groupValues?.get(1)?.toIntOrNull()

    private fun regexStr(text: String, pattern: String): String? =
        Regex(pattern).find(text)?.groupValues?.get(1)

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun escape(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")

    companion object {
        /** 受管数据文件——与 LocalRepository 的 store 一一对应，不含 subs/ 字幕目录 */
        private val DATA_FILES = listOf(
            "servers.json",
            "settings.json",
            "library.json",
            "playback.json",
            "track_prefs.json",
            "iptv_cache.json",
            "epg_cache.json",
            "live_favorites.json",
            "live_probe.json",
        )

        private const val FORMAT_VERSION = 1
        private const val MANIFEST = "manifest.json"
        private const val PREFIX = "eleventv-backup-"
        private const val SUFFIX = ".zip"
        private const val PRE_IMPORT_SUFFIX = ".preimport"
    }
}

data class BackupFile(val name: String, val size: Long, val stamp: String)

sealed interface ExportResult {
    data class Success(val name: String, val size: Long, val fileCount: Int) : ExportResult
    data object Empty : ExportResult
    data class Failure(val reason: AppText) : ExportResult
}

sealed interface InspectResult {
    data class Ok(val created: String, val names: List<String>) : InspectResult
    data class Bad(val reason: AppText) : InspectResult
}

sealed interface RestoreResult {
    data class Success(val fileCount: Int) : RestoreResult
    data class Failure(val reason: AppText) : RestoreResult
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
