package com.eleventv.tv.data.nfs

import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.model.StorageProtocol
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NFS 路径与模型兼容。
 *
 * NFS 导出路径必须保留前导 `/`（`/volume1/media`），而共享内相对路径不能带前导 `/`；
 * 两者曾经都经 `trim('/')` 处理，会让 MNT 直接失败。这里把两条规则分别钉死。
 */
class NfsPathsTest {

    @Test
    fun `导出路径规范化为单个前导斜杠`() {
        assertEquals("/volume1/media", NfsPaths.normalizeExport("/volume1/media"))
        assertEquals("/volume1/media", NfsPaths.normalizeExport("volume1/media/"))
        assertEquals("/volume1/media", NfsPaths.normalizeExport("  //volume1//media// "))
        assertEquals("/", NfsPaths.normalizeExport("/"))
        assertEquals("/", NfsPaths.normalizeExport("///"))
        assertEquals("", NfsPaths.normalizeExport(""))
        assertEquals("", NfsPaths.normalizeExport("   "))
    }

    @Test
    fun `相对路径拆段并允许空段`() {
        assertEquals(listOf("movies", "a.mkv"), NfsPaths.relativeComponents("movies/a.mkv"))
        assertEquals(listOf("movies", "a.mkv"), NfsPaths.relativeComponents("/movies//a.mkv/"))
        assertEquals(emptyList<String>(), NfsPaths.relativeComponents(""))
    }

    @Test
    fun `相对路径拒绝点段与 NUL`() {
        assertNull(NfsPaths.relativeComponents(".."))
        assertNull(NfsPaths.relativeComponents("movies/../secret"))
        assertNull(NfsPaths.relativeComponents("movies/./a"))
        assertNull(NfsPaths.relativeComponents("movies/a\u0000b"))
        assertNull(NfsPaths.relativeComponents("a/.."))
        assertEquals("a/b", NfsPaths.normalizeRelative("a//b/"))
    }

    @Test
    fun `相对路径含上跳时抛异常`() {
        val err = runCatching { NfsPaths.normalizeRelative("../etc/passwd") }.exceptionOrNull()
        assertTrue(err is IllegalArgumentException)
    }

    @Test
    fun `NFS 地址展示省略默认端口并保留导出路径`() {
        val srv = SmbServer(
            id = "nfs-1", name = "NAS", host = "192.168.50.10", port = 2049,
            share = "/volume1/media", protocol = StorageProtocol.NFS,
        )
        assertEquals("/volume1/media", srv.nfsExportPath)
        assertEquals("nfs://192.168.50.10/volume1/media", srv.nfsUrl)
    }

    @Test
    fun `NFS 自定义端口写进地址`() {
        val srv = SmbServer(
            id = "nfs-1", name = "NAS", host = "nas.local", port = 12049,
            share = "volume1/media", protocol = StorageProtocol.NFS,
        )
        assertEquals("nfs://nas.local:12049/volume1/media", srv.nfsUrl)
    }

    @Test
    fun `从 SMB 切到 NFS 没改端口时也不把 445 拼进地址`() {
        val srv = SmbServer(
            id = "s1", name = "NAS", host = "nas.local", port = 445,
            share = "/media", protocol = StorageProtocol.NFS,
        )
        assertEquals("nfs://nas.local/media", srv.nfsUrl)
    }

    @Test
    fun `NFS 协议默认端口为 2049 且标签为 NFS`() {
        assertEquals(2049, StorageProtocol.NFS.defaultPort)
        assertEquals("NFS", StorageProtocol.NFS.label)
    }

    @Test
    fun `旧配置缺 NFS 字段时按默认值反序列化`() {
        val legacy = """{"id":"s1","name":"NAS","host":"nas.local","port":445,"share":"media"}"""
        val decoded = Json { ignoreUnknownKeys = true }
            .decodeFromString(SmbServer.serializer(), legacy)
        assertEquals(StorageProtocol.SMB, decoded.protocol)
        assertEquals(1000, decoded.nfsUid)
        assertEquals(1000, decoded.nfsGid)
    }

    @Test
    fun `NFS 配置可序列化往返`() {
        val srv = SmbServer(
            id = "nfs-1", name = "NAS", host = "nas.local", port = 2049,
            share = "/volume1/media", protocol = StorageProtocol.NFS,
            nfsUid = 1026, nfsGid = 100,
        )
        val json = Json.encodeToString(SmbServer.serializer(), srv)
        val back = Json.decodeFromString(SmbServer.serializer(), json)
        assertEquals(StorageProtocol.NFS, back.protocol)
        assertEquals(1026, back.nfsUid)
        assertEquals(100, back.nfsGid)
        assertEquals("/volume1/media", back.nfsExportPath)
    }
}
