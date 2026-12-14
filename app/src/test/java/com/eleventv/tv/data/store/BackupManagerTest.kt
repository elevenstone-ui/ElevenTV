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
        val futureManifest = String(entries["manifest.json"]!!).replace("\"format\":1", "\"format\":99")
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
