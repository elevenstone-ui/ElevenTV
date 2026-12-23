package com.eleventv.tv.data.local

import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.model.StorageProtocol
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 本地 / USB 存储来源（2.4.16）纯逻辑与 LocalStorage 读写回归。 */
class LocalStorageTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun server(root: File) = SmbServer(
        id = "srv-local",
        name = "本地",
        host = root.absolutePath,
        share = "",
        port = 0,
        protocol = StorageProtocol.LOCAL,
    )

    // ---------------- LocalPaths ----------------

    @Test
    fun `normalize 统一斜杠并去掉末尾斜杠`() {
        assertEquals("/storage/emulated/0/Movies", LocalPaths.normalize("  /storage/emulated/0/Movies/ "))
        assertEquals("/storage/emulated/0", LocalPaths.normalize("/storage//emulated///0"))
        assertEquals("/storage/emulated/0/Movies", LocalPaths.normalize("\\storage\\emulated\\0\\Movies\\"))
        assertEquals("/", LocalPaths.normalize("/"))
        assertEquals("", LocalPaths.normalize("   "))
    }

    @Test
    fun `resolve 拒绝空根目录与越界路径`() {
        assertThrowsIo { LocalPaths.resolve("", "a.mkv") }
        assertThrowsIo { LocalPaths.resolve("/tmp", "../etc/passwd") }
        assertThrowsIo { LocalPaths.resolve("/tmp", "/etc/passwd") }
    }

    @Test
    fun `resolve 空相对路径返回根目录`() {
        val root = tmp.newFolder("root").absolutePath
        assertEquals(File(root).canonicalFile, LocalPaths.resolve(root, ""))
        assertEquals(File(root).canonicalFile, LocalPaths.resolve(root, "  "))
    }

    @Test
    fun `fileFor 拼出根目录下的绝对文件`() {
        val root = tmp.newFolder("root")
        val srv = server(root)
        val f = LocalPaths.fileFor(srv, "剧集/Show/S01E01.mkv")
        assertEquals(File(root, "剧集/Show/S01E01.mkv").canonicalFile, f)
    }

    // ---------------- LocalStorage ----------------

    @Test
    fun `list 返回目录项并区分文件与目录`() {
        val root = tmp.newFolder("root")
        File(root, "Movie").mkdirs()
        File(root, "Movie/a.mkv").writeBytes(ByteArray(10))
        val storage = LocalStorage(server(root))
        val top = storage.list("").associateBy { it.name }
        assertEquals(setOf("Movie"), top.keys)
        assertTrue(top.getValue("Movie").isDirectory)
        assertEquals(0L, top.getValue("Movie").sizeBytes)
        val items = storage.list("Movie").associateBy { it.name }
        val file = items.getValue("a.mkv")
        assertFalse(file.isDirectory)
        assertEquals(10L, file.sizeBytes)
    }

    @Test
    fun `list 目录不存在时抛 IOException`() {
        val root = tmp.newFolder("root")
        val storage = LocalStorage(server(root))
        assertThrowsIo { storage.list("missing") }
    }

    @Test
    fun `read 读取内容并拒绝超限文件`() {
        val root = tmp.newFolder("root")
        File(root, "a.nfo").writeText("<movie/>")
        val storage = LocalStorage(server(root))
        assertEquals("<movie/>", String(storage.read("a.nfo")))
        assertThrowsIo { storage.read("a.nfo", maxBytes = 3) }
        assertThrowsIo { storage.read("missing.nfo") }
    }

    @Test
    fun `write 自动建目录并覆盖旧内容`() {
        val root = tmp.newFolder("root")
        val storage = LocalStorage(server(root))
        storage.write("Show/Season 1/tvshow.nfo", "v1".toByteArray())
        assertEquals("v1", File(root, "Show/Season 1/tvshow.nfo").readText())
        storage.write("Show/Season 1/tvshow.nfo", "v2".toByteArray())
        assertEquals("v2", File(root, "Show/Season 1/tvshow.nfo").readText())
        // 越界写被拒绝
        assertThrowsIo { storage.write("../evil.nfo", "x".toByteArray()) }
    }

    // ---------------- SmbServer / 协议 ----------------

    @Test
    fun `LOCAL 协议默认端口为 0 且展示路径`() {
        assertEquals(0, StorageProtocol.LOCAL.defaultPort)
        assertEquals("Local", StorageProtocol.LOCAL.label)
        val root = tmp.newFolder("root")
        val srv = server(root)
        assertEquals(root.absolutePath, srv.localRootPath)
        assertEquals(root.absolutePath, srv.display)
        // 没填起始目录时默认整个本地目录（空相对路径）
        assertEquals(listOf(""), srv.roots.map { it.path })
        val withRoot = srv.copy(mediaRoots = listOf(com.eleventv.tv.data.model.MediaRoot("Movies")))
        assertEquals(listOf("Movies"), withRoot.roots.map { it.path })
    }

    @Test
    fun `detectVolumes 内部存储优先并排除别名`() {
        val internal = tmp.newFolder("emulated0")
        val scanRoot = tmp.newFolder("storage")
        File(scanRoot, "emulated").mkdirs()
        File(scanRoot, "self").mkdirs()
        File(scanRoot, "ABCD-1234").mkdirs()
        File(scanRoot, "not-a-dir").writeText("x")
        val volumes = LocalPaths.detectVolumes(
            internalPath = internal.absolutePath,
            scanRoots = listOf(scanRoot.absolutePath),
        )
        assertEquals(
            listOf(LocalPaths.normalize(internal.absolutePath), LocalPaths.normalize(File(scanRoot, "ABCD-1234").absolutePath)),
            volumes,
        )
    }

    @Test
    fun `detectVolumes 内部存储不存在时跳过`() {
        val scanRoot = tmp.newFolder("storage")
        val volumes = LocalPaths.detectVolumes(
            internalPath = File(scanRoot, "nope").absolutePath,
            scanRoots = listOf(scanRoot.absolutePath),
        )
        assertTrue(volumes.isEmpty())
        assertNull(volumes.firstOrNull())
    }

    private fun assertThrowsIo(block: () -> Unit) {
        try {
            block()
        } catch (_: IOException) {
            return
        }
        throw AssertionError("应抛出 IOException")
    }
}
