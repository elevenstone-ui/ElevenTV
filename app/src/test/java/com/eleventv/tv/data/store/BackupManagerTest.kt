package com.eleventv.tv.data.store

import com.eleventv.tv.data.model.AppText
import com.eleventv.tv.data.model.TextId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * [BackupManager] 全流程单测：临时目录跑真实的导出/校验/恢复，不依赖 Android。
 */
class BackupManagerTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun manager(): Pair<BackupManager, File> {
        val data = tmp.newFolder("data-${System.nanoTime()}")
        val backup = tmp.newFolder("backup-${System.nanoTime()}")
        return BackupManager(data, backup) to data
    }

    private fun seed(data: File, name: String, content: String) {
        File(data, name).writeText(content)
    }

    // ---- 导出 / 校验 / 恢复 主链路 ----

    @Test
    fun `导出后 sha256 校验通过且恢复逐字节一致`() {
        val (bm, data) = manager()
        seed(data, "library.json", "[{\"id\":\"t1\",\"title\":\"三体\"}]")
        seed(data, "playback.json", "[{\"entryId\":\"t1\",\"progress\":0.92}]")
        seed(data, "settings.json", "{\"imageBaseUrl\":\"http://nas\"}")

        val exported = bm.export("20261211-134500")
        assertTrue("导出应成功", exported is ExportResult.Success)
        val name = (exported as ExportResult.Success).name
        assertEquals(3, exported.fileCount)

        val inspected = bm.inspect(name)
        assertTrue("刚导出的包应校验通过", inspected is InspectResult.Ok)
        assertEquals(3, (inspected as InspectResult.Ok).names.size)

        // 改动磁盘上的文件，再恢复，应还原成导出时的内容
        val libOriginal = File(data, "library.json").readText()
        seed(data, "library.json", "[]")
        assertFalse("磁盘已被改脏", File(data, "library.json").readText() == libOriginal)

        val restored = bm.restore(name)
        assertTrue("恢复应成功", restored is RestoreResult.Success)
        assertEquals(libOriginal, File(data, "library.json").readText())
        assertEquals("[{\"entryId\":\"t1\",\"progress\":0.92}]", File(data, "playback.json").readText())
    }

    @Test
    fun `空数据目录导出返回 Empty 不产出 zip`() {
        val (bm, _) = manager()
        assertEquals(ExportResult.Empty, bm.export("20261211-000000"))
        assertTrue(bm.listBackups().isEmpty())
    }

    @Test
    fun `listBackups 按文件名倒序且只认备份前缀`() {
        val (bm, data) = manager()
        seed(data, "settings.json", "{}")
        bm.export("20260101-000000")
        bm.export("20261211-134500")
        File(bm.backupPath("placeholder").parentFile, "other.zip").writeText("junk")
        val names = bm.listBackups().map { it.name }
        assertEquals(2, names.size)
        assertTrue("最新在前", names[0].contains("20261211"))
        assertTrue(names.all { it.startsWith("eleventv-backup-") })
    }

    // ---- 损坏拒绝 ----

    @Test
    fun `缺少 manifest 的包被拒绝`() {
        val (bm, _) = manager()
        // 用一个非空占位名取 parent，才是备份目录本身（空名的 parent 会退到上级）
        val backupDir = bm.backupPath("placeholder").parentFile
        val zip = File(backupDir, "eleventv-backup-bad.zip")
        ZipOutputStream(zip.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("library.json")); z.write("[]".toByteArray()); z.closeEntry()
        }
        val result = bm.inspect("eleventv-backup-bad.zip")
        assertTrue(result is InspectResult.Bad)
        assertTrue(
            "原因应指向缺少清单文件",
            TextId.BACKUP_NO_MANIFEST in (result as InspectResult.Bad).reason.ids(),
        )
    }

    @Test
    fun `文件内容被篡改时 sha256 校验拒绝`() {
        val (bm, data) = manager()
        seed(data, "playback.json", "[{\"progress\":0.1}]")
        val name = (bm.export("20261211-010101") as ExportResult.Success).name

        // 重建一个 zip：manifest 不动，但把 playback.json 内容换掉 → sha256 不符
        val zipFile = bm.backupPath(name)
        val entries = java.util.zip.ZipFile(zipFile).use { z ->
            z.entries().toList().associate { e -> e.name to z.getInputStream(e).readBytes() }
        }
        val tampered = entries.toMutableMap()
        // 等长替换（保持 byte 数一致），确保走 sha256 校验分支而非"大小不符"分支
        val original = entries["playback.json"]!!
        tampered["playback.json"] = ByteArray(original.size) { i ->
            if (i < original.lastIndex) original[i] else 'X'.code.toByte()
        }
        zipFile.delete()
        ZipOutputStream(zipFile.outputStream()).use { z ->
            tampered.forEach { (n, bytes) ->
                z.putNextEntry(ZipEntry(n)); z.write(bytes); z.closeEntry()
            }
        }

        val result = bm.inspect(name)
        assertTrue("篡改包应被拒绝", result is InspectResult.Bad)
        assertTrue(
            "原因应指向校验和不符",
            TextId.BACKUP_SHA_MISMATCH in (result as InspectResult.Bad).reason.ids(),
        )
    }

    @Test
    fun `清单声明未来格式版本时拒绝`() {
        val (bm, data) = manager()
        seed(data, "settings.json", "{}")
        val name = (bm.export("20261211-020202") as ExportResult.Success).name
        val zipFile = bm.backupPath(name)
        val entries = java.util.zip.ZipFile(zipFile).use { z ->
            z.entries().toList().associate { e -> e.name to z.getInputStream(e).readBytes() }
        }
        val futureManifest = String(entries["manifest.json"]!!).replace("\"format\":2", "\"format\":99")
        val replaced = entries.toMutableMap()
        replaced["manifest.json"] = futureManifest.toByteArray()
        zipFile.delete()
        ZipOutputStream(zipFile.outputStream()).use { z ->
            replaced.forEach { (n, bytes) -> z.putNextEntry(ZipEntry(n)); z.write(bytes); z.closeEntry() }
        }
        val result = bm.inspect(name)
        assertTrue(result is InspectResult.Bad)
        assertTrue(
            "原因应指向备份格式版本过新",
            TextId.BACKUP_FORMAT_NEWER in (result as InspectResult.Bad).reason.ids(),
        )
    }

    @Test
    fun `restore 拒绝坏包且不改动任何文件`() {
        val (bm, data) = manager()
        seed(data, "library.json", "KEEP")
        val failed = bm.restore("eleventv-backup-nonexistent.zip")
        assertTrue(failed is RestoreResult.Failure)
        assertEquals("KEEP", File(data, "library.json").readText())
        assertFalse(bm.hasPendingRollback())
    }

    // ---- 路径越界（P1-4）----

    @Test
    fun `manifest 里带路径穿越的条目被拒绝且数据目录外无文件产生`() {
        val (bm, data) = manager()
        seed(data, "library.json", "KEEP")
        val backupDir = bm.backupPath("placeholder").parentFile

        // 构造一个「sha256 全都对得上」的包，只是条目名是 ../evil.json。
        // 校验和这道闸拦不住它——能拦住的只有「名字必须属于受管数据文件」这条规则。
        val payload = "[]"
        val evil = File(backupDir, "eleventv-backup-evil.zip")
        ZipOutputStream(evil.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("manifest.json"))
            z.write(
                ("{\"format\":1,\"created\":\"20261211-000000\",\"files\":[" +
                    "{\"name\":\"../evil.json\",\"size\":${payload.length},\"sha256\":\"${sha256(payload)}\"}]}")
                    .toByteArray(),
            )
            z.closeEntry()
            z.putNextEntry(ZipEntry("../evil.json"))
            z.write(payload.toByteArray())
            z.closeEntry()
        }

        val inspected = bm.inspect("eleventv-backup-evil.zip")
        assertTrue("预览阶段就该拒绝", inspected is InspectResult.Bad)
        val reason = (inspected as? InspectResult.Bad)?.reason
        val ids = reason?.ids().orEmpty()
        assertTrue(
            "原因应指向非法条目名：$reason",
            TextId.BACKUP_UNKNOWN_ENTRY in ids || TextId.BACKUP_BAD_NAME in ids,
        )

        val restored = bm.restore("eleventv-backup-evil.zip")
        assertTrue("恢复必须被拒绝", restored is RestoreResult.Failure)
        assertEquals("原数据不能被改动", "KEEP", File(data, "library.json").readText())
        assertFalse("绝不能写到数据目录之外", File(data.parentFile, "evil.json").exists())
    }

    @Test
    fun `受管文件白名单之外的普通名字也被拒绝`() {
        val (bm, data) = manager()
        seed(data, "settings.json", "{}")
        val backupDir = bm.backupPath("placeholder").parentFile
        val payload = "x"
        val zip = File(backupDir, "eleventv-backup-extra.zip")
        ZipOutputStream(zip.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("manifest.json"))
            z.write(
                ("{\"format\":1,\"created\":\"20261211-000000\",\"files\":[" +
                    "{\"name\":\"other.json\",\"size\":1,\"sha256\":\"${sha256(payload)}\"}]}").toByteArray(),
            )
            z.closeEntry()
            z.putNextEntry(ZipEntry("other.json"))
            z.write(payload.toByteArray())
            z.closeEntry()
        }
        assertTrue(bm.restore("eleventv-backup-extra.zip") is RestoreResult.Failure)
        assertFalse(File(data, "other.json").exists())
    }

    // ---- 恢复失败回滚 / 资源上限 / 崩溃恢复（2.2.28 审查 P1/P2）----

    @Test
    fun `恢复中途失败时回滚原有文件并删除本次新建文件`() {
        val backupDir = tmp.newFolder("backup-rollback-${System.nanoTime()}")
        val source = tmp.newFolder("data-source-${System.nanoTime()}")
        seed(source, "servers.json", "NEW_SERVERS")
        seed(source, "settings.json", "NEW_SETTINGS")
        seed(source, "library.json", "NEW_LIBRARY")
        val name = (BackupManager(source, backupDir).export("20261218-010101") as ExportResult.Success).name

        val target = tmp.newFolder("data-target-${System.nanoTime()}")
        seed(target, "servers.json", "OLD_SERVERS")
        seed(target, "library.json", "OLD_LIBRARY")

        val bm = BackupManager(target, backupDir)
        // 按 DATA_FILES 顺序提交：servers → settings → library；让最后一步失败
        bm.failBeforeReplace = { it == "library.json" }
        val result = bm.restore(name)

        assertTrue("应报告失败", result is RestoreResult.Failure)
        assertTrue(
            "失败文案应带已回滚计数",
            TextId.BACKUP_RESTORE_FAILED_ROLLED in (result as RestoreResult.Failure).reason.ids(),
        )
        assertEquals("已覆盖的旧文件必须回滚", "OLD_SERVERS", File(target, "servers.json").readText())
        assertEquals("未覆盖到的目标保持原样", "OLD_LIBRARY", File(target, "library.json").readText())
        assertFalse("本次新建的文件必须删除", File(target, "settings.json").exists())
        assertFalse("快照与恢复日志应清掉", bm.hasPendingRollback())
        assertFalse(File(target, "settings.json.restore.tmp").exists())
        assertFalse(File(target, "library.json.restore.tmp").exists())
        assertFalse(File(target, "servers.json.preimport").exists())
    }

    @Test
    fun `恢复日志存在时启动恢复把数据拉回导入前状态`() {
        val backupDir = tmp.newFolder("backup-journal-${System.nanoTime()}")
        val data = tmp.newFolder("data-journal-${System.nanoTime()}")
        seed(data, "servers.json", "NEW_SERVERS")
        seed(data, "settings.json", "NEW_SETTINGS")
        seed(data, "servers.json.preimport", "OLD_SERVERS")
        File(data, ".restore-journal").writeText("v=1\nservers.json\t1\nsettings.json\t0\n")

        val bm = BackupManager(data, backupDir)
        assertTrue(bm.hasPendingRollback())
        assertTrue("应按日志完成回滚", bm.recoverInterruptedRestore())

        assertEquals("原存在的文件回到导入前", "OLD_SERVERS", File(data, "servers.json").readText())
        assertFalse("原不存在的文件被删掉", File(data, "settings.json").exists())
        assertFalse("日志应清掉", File(data, ".restore-journal").exists())
        assertFalse("快照应清掉", File(data, "servers.json.preimport").exists())
        assertFalse(bm.hasPendingRollback())
    }

    @Test
    fun `非法恢复日志不触碰任何数据文件`() {
        val (bm, data) = manager()
        seed(data, "library.json", "KEEP")
        File(data, ".restore-journal").writeText("garbage\n../evil.json\t0\n")
        assertFalse(bm.recoverInterruptedRestore())
        assertEquals("KEEP", File(data, "library.json").readText())
        assertTrue("非法日志不应被当成有效恢复", File(data, ".restore-journal").exists())
    }

    @Test
    fun `manifest 超过上限被拒绝`() {
        val backupDir = tmp.newFolder("backup-manifest-limit-${System.nanoTime()}")
        val source = tmp.newFolder("data-source-${System.nanoTime()}")
        seed(source, "settings.json", "{}")
        val name = (BackupManager(source, backupDir).export("20261218-020202") as ExportResult.Success).name

        val data = tmp.newFolder("data-limit-${System.nanoTime()}")
        val bm = BackupManager(data, backupDir, BackupManager.Limits(maxManifestBytes = 16))
        val inspected = bm.inspect(name)
        assertTrue(inspected is InspectResult.Bad)
        assertTrue(
            TextId.BACKUP_TOO_LARGE in (inspected as InspectResult.Bad).reason.ids(),
        )
        assertTrue("超限包不能恢复", bm.restore(name) is RestoreResult.Failure)
    }

    @Test
    fun `单文件与整包超过解压上限被拒绝`() {
        val backupDir = tmp.newFolder("backup-size-limit-${System.nanoTime()}")
        val source = tmp.newFolder("data-source-${System.nanoTime()}")
        seed(source, "servers.json", "123456")
        seed(source, "settings.json", "123456")
        val name = (BackupManager(source, backupDir).export("20261218-030303") as ExportResult.Success).name

        val data = tmp.newFolder("data-limit-${System.nanoTime()}")
        // 单文件上限 5 字节：两个 6 字节文件都应被拒
        val perEntry = BackupManager(data, backupDir, BackupManager.Limits(maxEntryBytes = 5))
        val r1 = perEntry.inspect(name)
        assertTrue(r1 is InspectResult.Bad)
        assertTrue(TextId.BACKUP_TOO_LARGE in (r1 as InspectResult.Bad).reason.ids())

        // 单文件上限够，但整包上限 10 < 12
        val perTotal = BackupManager(
            data, backupDir,
            BackupManager.Limits(maxEntryBytes = 100, maxTotalBytes = 10),
        )
        val r2 = perTotal.inspect(name)
        assertTrue(r2 is InspectResult.Bad)
        assertTrue(TextId.BACKUP_TOO_LARGE in (r2 as InspectResult.Bad).reason.ids())
    }

    @Test
    fun `实际解压字节超过 manifest 声明大小被拒绝`() {
        val data = tmp.newFolder("data-bomb-${System.nanoTime()}")
        seed(data, "library.json", "KEEP")
        val backupDir = tmp.newFolder("backup-bomb-${System.nanoTime()}")
        val payload = "abcdefgh"
        val declared = "abcd"
        val zip = File(backupDir, "eleventv-backup-bomb.zip")
        ZipOutputStream(zip.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("manifest.json"))
            z.write(
                ("{\"format\":1,\"created\":\"20261218-000000\",\"files\":[" +
                    "{\"name\":\"settings.json\",\"size\":${declared.length}," +
                    "\"sha256\":\"${sha256(declared)}\"}]}").toByteArray(),
            )
            z.closeEntry()
            z.putNextEntry(ZipEntry("settings.json"))
            z.write(payload.toByteArray())
            z.closeEntry()
        }
        val bm = BackupManager(data, backupDir)
        val inspected = bm.inspect("eleventv-backup-bomb.zip")
        assertTrue(inspected is InspectResult.Bad)
        assertTrue(
            "应按实际字节判大小不符",
            TextId.BACKUP_SIZE_MISMATCH in (inspected as InspectResult.Bad).reason.ids(),
        )
        assertTrue(bm.restore("eleventv-backup-bomb.zip") is RestoreResult.Failure)
        assertEquals("KEEP", File(data, "library.json").readText())
        assertFalse("拒绝后不留下新文件", File(data, "settings.json").exists())
    }

    @Test
    fun `manifest 条目重复或 ZIP 含多余条目被拒绝`() {
        val (bm, data) = manager()
        seed(data, "library.json", "KEEP")
        val backupDir = bm.backupPath("placeholder").parentFile
        val payload = "[]"
        // manifest 声明重复条目：同一受管文件出现两次
        val dup = File(backupDir, "eleventv-backup-dup.zip")
        ZipOutputStream(dup.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("manifest.json"))
            z.write(
                ("{\"format\":1,\"created\":\"20261218-000000\",\"files\":[" +
                    "{\"name\":\"settings.json\",\"size\":2,\"sha256\":\"${sha256(payload)}\"}," +
                    "{\"name\":\"settings.json\",\"size\":2,\"sha256\":\"${sha256(payload)}\"}]}").toByteArray(),
            )
            z.closeEntry()
            z.putNextEntry(ZipEntry("settings.json"))
            z.write(payload.toByteArray())
            z.closeEntry()
        }
        val r1 = bm.inspect("eleventv-backup-dup.zip")
        assertTrue(r1 is InspectResult.Bad)
        assertTrue(TextId.BACKUP_MANIFEST_CORRUPT in (r1 as InspectResult.Bad).reason.ids())

        // 多余条目：manifest 之外还多塞了一个文件
        val extra = File(backupDir, "eleventv-backup-extra-entry.zip")
        ZipOutputStream(extra.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("manifest.json"))
            z.write(
                ("{\"format\":1,\"created\":\"20261218-000000\",\"files\":[" +
                    "{\"name\":\"settings.json\",\"size\":2,\"sha256\":\"${sha256(payload)}\"}]}").toByteArray(),
            )
            z.closeEntry()
            z.putNextEntry(ZipEntry("settings.json")); z.write(payload.toByteArray()); z.closeEntry()
            z.putNextEntry(ZipEntry("stray.bin")); z.write(byteArrayOf(1)); z.closeEntry()
        }
        val r2 = bm.inspect("eleventv-backup-extra-entry.zip")
        assertTrue(r2 is InspectResult.Bad)
        assertTrue(TextId.BACKUP_MANIFEST_CORRUPT in (r2 as InspectResult.Bad).reason.ids())
    }

    @Test
    fun `导出只读一遍且大文件恢复逐字节一致`() {
        val (bm, data) = manager()
        val bytes = ByteArray(1 shl 20) { (it * 31 + 7).toByte() }
        File(data, "library.json").writeBytes(bytes)
        val name = (bm.export("20261218-040404") as ExportResult.Success).name

        File(data, "library.json").delete()
        val restored = bm.restore(name)
        assertTrue(restored is RestoreResult.Success)
        assertTrue(bytes.contentEquals(File(data, "library.json").readBytes()))
    }

    // ---- 删除备份（2.2.32） ----

    @Test
    fun `delete 删除指定备份且保留其他备份`() {
        val (bm, data) = manager()
        seed(data, "settings.json", "{}")
        val a = (bm.export("20261218-010000") as ExportResult.Success).name
        val b = (bm.export("20261218-020000") as ExportResult.Success).name

        assertEquals(DeleteResult.Success, bm.delete(a))
        assertFalse("被删的 zip 不应还在", bm.backupPath(a).exists())
        assertEquals(listOf(b), bm.listBackups().map { it.name })
        assertTrue("其余备份仍应校验通过", bm.inspect(b) is InspectResult.Ok)
    }

    @Test
    fun `delete 不存在返回 BACKUP_NOT_FOUND`() {
        val (bm, _) = manager()
        val r = bm.delete("eleventv-backup-20260101-000000.zip")
        assertTrue(r is DeleteResult.Failure)
        assertTrue(TextId.BACKUP_NOT_FOUND in (r as DeleteResult.Failure).reason.ids())
    }

    @Test
    fun `delete 拒绝非法文件名与越界路径且不误删目录外文件`() {
        val (bm, data) = manager()
        seed(data, "settings.json", "{}")
        // 与备份目录同级的目录外文件：`../outside.zip` 解析后正是它
        val outside = File(data.parentFile, "outside.zip").apply { writeText("keep") }
        val backupDir = bm.backupPath("placeholder").parentFile!!

        val badNames = listOf(
            "../outside.zip",
            "../../outside.zip",
            "other.zip",
            "eleventv-backup-.zip",
            "eleventv-backup-a/../../outside.zip",
            "eleventv-backup-..zip",
        )
        for (name in badNames) {
            val r = bm.delete(name)
            assertTrue("应拒绝 $name", r is DeleteResult.Failure)
            assertTrue(
                "应返回文件名非法文案：$name",
                TextId.BACKUP_DELETE_BAD_NAME in (r as DeleteResult.Failure).reason.ids(),
            )
        }
        assertTrue("目录外文件不应被删除", outside.exists())

        // 目录伪装成备份名：不是普通文件，拒绝删除且目录保留
        val dir = File(backupDir, "eleventv-backup-dir.zip").apply { mkdirs() }
        val r = bm.delete(dir.name)
        assertTrue(r is DeleteResult.Failure)
        assertTrue("目录应保留", dir.isDirectory)
    }

    // ---- 备份 v2（2.3.0 / L1：library.db） ----

    private fun zipEntries(file: File): Map<String, ByteArray> =
        java.util.zip.ZipFile(file).use { z ->
            z.entries().toList().associate { e -> e.name to z.getInputStream(e).readBytes() }
        }

    private fun manifestOf(zip: File): String = String(zipEntries(zip)["manifest.json"]!!, Charsets.UTF_8)

    @Test
    fun `备份 v2 优先打包 library_db 并使用 overrides 提供的一致快照`() {
        val (bm, data) = manager()
        seed(data, "settings.json", "{}")
        seed(data, "library.db", "DB_MAIN")
        seed(data, "library.json", "JSON_STALE_READONLY")
        val snap = File(tmp.root, "library.db.export.tmp").apply { writeText("DB_SNAPSHOT") }

        val exported = bm.export("20261219-030000", mapOf(BackupManager.LIBRARY_DB to snap))
        assertTrue(exported is ExportResult.Success)
        val name = (exported as ExportResult.Success).name
        val zip = bm.backupPath(name)
        val entries = zipEntries(zip)

        assertTrue("v2 包应有 library.db", entries.containsKey("library.db"))
        assertFalse("有 library.db 时不能再带 library.json", entries.containsKey("library.json"))
        assertEquals("压缩包内容应来自 overrides 快照", "DB_SNAPSHOT", String(entries.getValue("library.db")))
        assertTrue("manifest 应为 format 2：${manifestOf(zip)}", manifestOf(zip).contains("\"format\":2"))
        assertEquals("overrides 源文件只读不改", "DB_MAIN", File(data, "library.db").readText())

        val inspected = bm.inspect(name)
        assertTrue(inspected is InspectResult.Ok)
        inspected as InspectResult.Ok
        assertEquals(2, inspected.format)
        assertTrue(inspected.names.contains("library.db"))
        assertFalse(inspected.names.contains("library.json"))
    }

    @Test
    fun `恢复 v2 备份替换 library_db 并清理旧的 wal 与 shm`() {
        val (srcBm, source) = manager()
        seed(source, "settings.json", "{\"a\":1}")
        seed(source, "library.db", "NEW_DB")
        val name = (srcBm.export("20261219-030100") as ExportResult.Success).name

        val target = tmp.newFolder("v2-target-${System.nanoTime()}")
        seed(target, "library.db", "OLD_DB")
        seed(target, "library.db-wal", "STALE_WAL")
        seed(target, "library.db-shm", "STALE_SHM")
        seed(target, "library.json", "STALE_LOCAL_READONLY")
        val bm = BackupManager(target, srcBm.backupPath("placeholder").parentFile!!)

        val result = bm.restore(name)

        assertTrue("v2 包应恢复成功", result is RestoreResult.Success)
        assertEquals("NEW_DB", File(target, "library.db").readText())
        assertEquals("{\"a\":1}", File(target, "settings.json").readText())
        assertFalse("旧 -wal 必须清理，否则会被当成新库的 WAL 重放", File(target, "library.db-wal").exists())
        assertFalse("旧 -shm 必须清理", File(target, "library.db-shm").exists())
        assertFalse(
            "本机旧 library.json 只读副本必须删除，否则指纹检查会用旧 JSON 盖掉刚恢复的库",
            File(target, "library.json").exists(),
        )
        assertFalse("事务内快照 .preimport 应随提交清掉", File(target, "library.json.preimport").exists())
        assertFalse("不应残留恢复日志或快照", bm.hasPendingRollback())
    }

    @Test
    fun `恢复 v2 时旧 library_json 删除失败会整体回滚`() {
        // 2.3.6（审查 P1-2）：旧 library.json 的移除在事务内；删不掉必须让恢复失败并回滚，
        // 不能先把库替换成新的、再静默留下旧 json。
        val backupDir = tmp.newFolder("backup-v2rmfail-${System.nanoTime()}")
        val source = tmp.newFolder("data-v2rmsrc-${System.nanoTime()}")
        seed(source, "settings.json", "NEW_SETTINGS")
        seed(source, "library.db", "NEW_DB")
        val name = (BackupManager(source, backupDir).export("20261219-031000") as ExportResult.Success).name

        val target = tmp.newFolder("data-v2rmtarget-${System.nanoTime()}")
        seed(target, "library.db", "OLD_DB")
        seed(target, "settings.json", "OLD_SETTINGS")
        seed(target, "library.json", "STALE_LOCAL_JSON")
        val bm = BackupManager(target, backupDir)
        bm.failBeforeDelete = { it == "library.json" }

        val result = bm.restore(name)

        assertTrue("删除旧 json 失败必须让恢复整体失败: $result", result is RestoreResult.Failure)
        assertEquals("library.db 必须回滚为旧库", "OLD_DB", File(target, "library.db").readText())
        assertEquals("settings.json 必须回滚", "OLD_SETTINGS", File(target, "settings.json").readText())
        assertEquals("旧 library.json 必须保持原样", "STALE_LOCAL_JSON", File(target, "library.json").readText())
        assertFalse("回滚后不应残留快照/日志", bm.hasPendingRollback())
    }

    @Test
    fun `提交中途被中断后恢复日志能把旧 library_json 一起回滚回来`() {
        // 模拟：已替换 library.db 且已删掉旧 library.json，但还没删恢复日志就断电。
        val (bm, data) = manager()
        seed(data, "library.db", "NEW_DB_ALREADY_REPLACED")
        seed(data, "library.db.preimport", "OLD_DB")
        seed(data, "library.json.preimport", "STALE_LOCAL_JSON")
        // 日志里 library.json 记为「原来存在」——中断恢复据此把 .preimport 拷回
        File(data, ".restore-journal").writeText("v=1\nlibrary.db\t1\nlibrary.json\t1\n")

        assertTrue("应按日志回滚", bm.recoverInterruptedRestore())
        assertEquals("OLD_DB", File(data, "library.db").readText())
        assertEquals("旧 library.json 必须回滚回来", "STALE_LOCAL_JSON", File(data, "library.json").readText())
        assertFalse(File(data, ".restore-journal").exists())
        assertFalse(File(data, "library.json.preimport").exists())
    }

    @Test
    fun `LegacyJson 显式 override 优先于磁盘上的损坏 library_db`() {
        // 2.3.6（审查 P2-2）：磁盘上残留损坏/陈旧的 library.db 时，回退模式导出必须打包
        // 当前真正在用的 library.json，而不是被 db 顶替（否则恢复时会删掉 json 导致丢库）。
        val (bm, data) = manager()
        seed(data, "settings.json", "{}")
        seed(data, "library.db", "BROKEN_STALE_DB")
        seed(data, "library.json", "VALID_JSON_LIBRARY")

        val exported = bm.export(
            "20261219-031100",
            mapOf(BackupManager.LIBRARY_JSON to File(data, "library.json")),
        )
        assertTrue(exported is ExportResult.Success)
        val zip = bm.backupPath((exported as ExportResult.Success).name)
        val entries = zipEntries(zip)
        assertEquals("应打包 library.json", "VALID_JSON_LIBRARY", String(entries.getValue("library.json")))
        assertFalse("不得把磁盘上残留的 library.db 打进包", entries.containsKey("library.db"))
        assertTrue("manifest 仍为 format 2", manifestOf(zip).contains("\"format\":2"))
        val inspected = bm.inspect(exported.name)
        assertTrue(inspected is InspectResult.Ok)
        inspected as InspectResult.Ok
        assertEquals(setOf("settings.json", "library.json"), inspected.names.toSet())

        // 显式 override 指向不存在的文件时也不得回退去打包磁盘上的 library.db
        val missing = bm.export(
            "20261219-031200",
            mapOf(BackupManager.LIBRARY_JSON to File(data, "no-such-library.json")),
        )
        assertTrue(missing is ExportResult.Success)
        val entries2 = zipEntries(bm.backupPath((missing as ExportResult.Success).name))
        assertFalse("显式指定 json 后绝不能回退打包 library.db", entries2.containsKey("library.db"))
        assertFalse(entries2.containsKey("library.json"))
    }

    @Test
    fun `没有 library_db 时 v2 仍按 library_json 导出并可恢复`() {
        val (bm, data) = manager()
        seed(data, "settings.json", "{}")
        seed(data, "library.json", "[{\"id\":\"a\"}]")

        val name = (bm.export("20261219-030200") as ExportResult.Success).name
        val zip = bm.backupPath(name)
        assertTrue(manifestOf(zip).contains("\"format\":2"))
        assertTrue(zipEntries(zip).containsKey("library.json"))
        assertFalse(zipEntries(zip).containsKey("library.db"))
        val inspected = bm.inspect(name)
        assertTrue(inspected is InspectResult.Ok)
        inspected as InspectResult.Ok
        assertEquals(setOf("settings.json", "library.json"), inspected.names.toSet())

        seed(data, "library.json", "[]")
        assertTrue(bm.restore(name) is RestoreResult.Success)
        assertEquals("[{\"id\":\"a\"}]", File(data, "library.json").readText())
    }

    @Test
    fun `恢复旧版 v1 备份后丢弃现有 library_db 与 sidecar 以便重新迁移`() {
        val (bm, data) = manager()
        val backupDir = bm.backupPath("placeholder").parentFile!!
        val payload = "[{\"id\":\"restored\"}]"
        val v1 = File(backupDir, "eleventv-backup-20261219-030300.zip")
        ZipOutputStream(v1.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("manifest.json"))
            z.write(
                ("{\"format\":1,\"created\":\"20261219-030300\",\"files\":[" +
                    "{\"name\":\"library.json\",\"size\":${payload.length},\"sha256\":\"${sha256(payload)}\"}]}").toByteArray(),
            )
            z.closeEntry()
            z.putNextEntry(ZipEntry("library.json"))
            z.write(payload.toByteArray())
            z.closeEntry()
        }
        seed(data, "library.db", "CURRENT_DB")
        seed(data, "library.db-wal", "CURRENT_WAL")
        seed(data, "library.db-shm", "CURRENT_SHM")

        val result = bm.restore("eleventv-backup-20261219-030300.zip")

        assertTrue("旧版 v1 包应能恢复", result is RestoreResult.Success)
        assertEquals(payload, File(data, "library.json").readText())
        assertFalse("恢复旧 JSON 包后旧 library.db 必须丢弃，否则旧库会盖过恢复结果", File(data, "library.db").exists())
        assertFalse(File(data, "library.db-wal").exists())
        assertFalse(File(data, "library.db-shm").exists())
    }

    @Test
    fun `v2 包同时包含 library_db 和 library_json 被拒绝`() {
        val (bm, data) = manager()
        val backupDir = bm.backupPath("placeholder").parentFile!!
        val dbPayload = "DB"
        val jsonPayload = "[]"
        val zip = File(backupDir, "eleventv-backup-both.zip")
        ZipOutputStream(zip.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("manifest.json"))
            z.write(
                ("{\"format\":2,\"created\":\"20261219-030400\",\"files\":[" +
                    "{\"name\":\"library.db\",\"size\":${dbPayload.length},\"sha256\":\"${sha256(dbPayload)}\"}," +
                    "{\"name\":\"library.json\",\"size\":${jsonPayload.length},\"sha256\":\"${sha256(jsonPayload)}\"}]}").toByteArray(),
            )
            z.closeEntry()
            z.putNextEntry(ZipEntry("library.db")); z.write(dbPayload.toByteArray()); z.closeEntry()
            z.putNextEntry(ZipEntry("library.json")); z.write(jsonPayload.toByteArray()); z.closeEntry()
        }
        seed(data, "library.db", "KEEP_DB")

        val inspected = bm.inspect("eleventv-backup-both.zip")
        assertTrue(inspected is InspectResult.Bad)
        assertTrue(
            "同一逻辑库两套条目应判 manifest 非法",
            TextId.BACKUP_MANIFEST_CORRUPT in (inspected as InspectResult.Bad).reason.ids(),
        )
        assertTrue(bm.restore("eleventv-backup-both.zip") is RestoreResult.Failure)
        assertEquals("原数据不能被改动", "KEEP_DB", File(data, "library.db").readText())
    }

    @Test
    fun `v1 包不能携带 library_db 条目`() {
        val (bm, _) = manager()
        val backupDir = bm.backupPath("placeholder").parentFile!!
        val payload = "DB"
        val zip = File(backupDir, "eleventv-backup-v1db.zip")
        ZipOutputStream(zip.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("manifest.json"))
            z.write(
                ("{\"format\":1,\"created\":\"20261219-030500\",\"files\":[" +
                    "{\"name\":\"library.db\",\"size\":2,\"sha256\":\"${sha256(payload)}\"}]}").toByteArray(),
            )
            z.closeEntry()
            z.putNextEntry(ZipEntry("library.db")); z.write(payload.toByteArray()); z.closeEntry()
        }
        val inspected = bm.inspect("eleventv-backup-v1db.zip")
        assertTrue(inspected is InspectResult.Bad)
        assertTrue(
            TextId.BACKUP_UNKNOWN_ENTRY in (inspected as InspectResult.Bad).reason.ids(),
        )
    }

    @Test
    fun `恢复 v2 中途失败时回滚 library_db 并清理 sidecar`() {
        val backupDir = tmp.newFolder("backup-v2rollback-${System.nanoTime()}")
        val source = tmp.newFolder("data-v2source-${System.nanoTime()}")
        seed(source, "settings.json", "NEW_SETTINGS")
        seed(source, "library.db", "NEW_DB")
        seed(source, "playback.json", "NEW_PLAYBACK")
        val name = (BackupManager(source, backupDir).export("20261219-030600") as ExportResult.Success).name

        val target = tmp.newFolder("data-v2target-${System.nanoTime()}")
        seed(target, "library.db", "OLD_DB")
        seed(target, "playback.json", "OLD_PLAYBACK")
        seed(target, "library.db-wal", "OLD_WAL")
        seed(target, "library.db-shm", "OLD_SHM")
        val bm = BackupManager(target, backupDir)
        // 提交顺序：settings → library.db → playback；让 playback 失败触发回滚
        bm.failBeforeReplace = { it == "playback.json" }

        val result = bm.restore(name)

        assertTrue("应报告失败", result is RestoreResult.Failure)
        assertEquals("已替换的 library.db 必须回滚为旧库", "OLD_DB", File(target, "library.db").readText())
        assertEquals("未动过的 playback 保持原样", "OLD_PLAYBACK", File(target, "playback.json").readText())
        assertFalse("本次新建的 settings.json 应删除", File(target, "settings.json").exists())
        assertFalse("回滚后旧 -wal 不能残留", File(target, "library.db-wal").exists())
        assertFalse("回滚后旧 -shm 不能残留", File(target, "library.db-shm").exists())
        assertFalse("快照与恢复日志应清掉", bm.hasPendingRollback())
    }

    private fun sha256(text: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }

    /**
     * 把 [AppText] 里出现的所有 [TextId] 摊平（含嵌套参数与拼接段）。
     *
     * 断言用「键」而不是「中文原文」：文案随语言变，键不变；而且这样断言
     * 不会因为改了措辞就误报。
     */
    private fun AppText.ids(): List<TextId> = when (this) {
        is AppText.Of -> listOf(id) + args.filterIsInstance<AppText>().flatMap { it.ids() }
        is AppText.Count -> listOf(id) + args.filterIsInstance<AppText>().flatMap { it.ids() }
        is AppText.Join -> parts.flatMap { it.ids() }
        is AppText.Raw -> emptyList()
        AppText.None -> emptyList()
    }
}
