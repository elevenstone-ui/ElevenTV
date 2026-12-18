package com.eleventv.tv.data.scan

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** 增量扫描指纹与快照序列化的纯逻辑测试（不依赖 Android）。 */
class ScanSnapshotTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun `fingerprint is order-independent for files and subdirs`() {
        val a = listOf("01.mkv" to 1L, "02.mkv" to 2L)
        val b = listOf("02.mkv" to 2L, "01.mkv" to 1L)
        val dirs1 = listOf("Season 1" to 100L, "Season 2" to 200L)
        val dirs2 = listOf("Season 2" to 200L, "Season 1" to 100L)
        val f1 = ScanSnapshot.fingerprint(a.map { it.first }, dirs1)
        val f2 = ScanSnapshot.fingerprint(b.map { it.first }, dirs2)
        assertEquals("same contents, different order must yield same fingerprint", f1, f2)
    }

    @Test
    fun `fingerprint changes when a file size changes`() {
        val before = ScanSnapshot.fingerprint(listOf("01.mkv:100:1000"), emptyList())
        val after = ScanSnapshot.fingerprint(listOf("01.mkv:200:1000"), emptyList())
        assertNotEquals("size change must alter fingerprint", before, after)
    }

    @Test
    fun `fingerprint changes when a subdir mtime changes`() {
        val before = ScanSnapshot.fingerprint(emptyList(), listOf("Season 1" to 100L))
        val after = ScanSnapshot.fingerprint(emptyList(), listOf("Season 1" to 200L))
        assertNotEquals("subdir mtime change must alter fingerprint", before, after)
    }

    @Test
    fun `fingerprint is deterministic across calls`() {
        val inputs = listOf("a.mkv:5:5", "b.mkv:6:6")
        val dirs = listOf("x" to 1L)
        val f1 = ScanSnapshot.fingerprint(inputs, dirs)
        val f2 = ScanSnapshot.fingerprint(inputs, dirs)
        assertEquals(f1, f2)
        assertEquals(32, f1.length) // 32 hex chars = 16 bytes of SHA-1
    }

    @Test
    fun `snapshot round-trips through json serialization`() {
        val snap = ScanSnapshot(
            version = ScanSnapshot.VERSION,
            settingsSig = "mkv,mp4|50",
            dirs = mapOf(
                "s1|media|Tv/Show" to ScanSnapshot.DirSnapshot(
                    fingerprint = "abcdef",
                    files = listOf(ScanSnapshot.SnapFile("01.mkv", 100L, 1000L)),
                    subDirs = listOf(ScanSnapshot.SnapDir("Season 1", 500L)),
                ),
            ),
        )
        val encoded = json.encodeToString(ScanSnapshot.serializer(), snap)
        val decoded = json.decodeFromString(ScanSnapshot.serializer(), encoded)
        assertEquals(snap, decoded)
    }

    @Test
    fun `file signature encodes name size and mtime`() {
        assertEquals("01.mkv:123:456", ScanSnapshot.fileSignature("01.mkv", 123L, 456L))
    }

    @Test
    fun `snapshot round-trips read nfo records`() {
        // P-01：快照要记住「上一轮已成功读过的 .nfo」，增量回放时才能跳过网络读取；
        // 字段没序列化进去的话每次启动都会退回全量重读。
        val snap = ScanSnapshot(
            version = ScanSnapshot.VERSION,
            settingsSig = "mkv|50",
            dirs = mapOf(
                "s1|media|TV/Show/Season 1" to ScanSnapshot.DirSnapshot(
                    fingerprint = "f1",
                    files = listOf(ScanSnapshot.SnapFile("S01E01.mkv", 10L, 100L)),
                    subDirs = emptyList(),
                    nfoFiles = listOf(ScanSnapshot.SnapFile("S01E01.nfo", 200L, 300L)),
                ),
            ),
        )
        val encoded = json.encodeToString(ScanSnapshot.serializer(), snap)
        val decoded = json.decodeFromString(ScanSnapshot.serializer(), encoded)
        assertEquals(snap, decoded)
        assertEquals(
            listOf(ScanSnapshot.SnapFile("S01E01.nfo", 200L, 300L)),
            decoded.dirs.values.single().nfoFiles,
        )
    }

    @Test
    fun `snapshot version is bumped so old snapshots without nfo records are discarded`() {
        // 旧快照没有 nfoFiles 字段，直接沿用会被当成「没读过 NFO」或反之，
        // 通过提升版本让旧快照整份作废一次，走全量重建。
        // 3（2.2.37 / M4）：新增 verifiedAt / stableRounds，旧快照同样作废一次。
        assertEquals(3, ScanSnapshot.VERSION)
    }

    @Test
    fun `snapshot round-trips deep replay verification fields`() {
        val snap = ScanSnapshot(
            version = ScanSnapshot.VERSION,
            settingsSig = "mkv|50",
            dirs = mapOf(
                "s1|media|TV/Cat" to ScanSnapshot.DirSnapshot(
                    fingerprint = "fp",
                    files = emptyList(),
                    subDirs = listOf(ScanSnapshot.SnapDir("Show", 500L)),
                    verifiedAt = 1_790_000_000_000L,
                    stableRounds = 3,
                ),
            ),
        )
        val decoded = json.decodeFromString(
            ScanSnapshot.serializer(),
            json.encodeToString(ScanSnapshot.serializer(), snap),
        )
        assertEquals(snap, decoded)
        val dir = decoded.dirs.values.single()
        assertEquals(1_790_000_000_000L, dir.verifiedAt)
        assertEquals(3, dir.stableRounds)
        // 老快照（无这两个字段）反序列化走默认值：verifiedAt=0 / stableRounds=0，不信任 TTL
        val oldFields = """{"version":3,"settingsSig":"x","dirs":{"k":{"fingerprint":"f"}}}"""
        val legacy = json.decodeFromString(ScanSnapshot.serializer(), oldFields)
        assertEquals(0L, legacy.dirs.getValue("k").verifiedAt)
        assertEquals(0, legacy.dirs.getValue("k").stableRounds)
    }
}
