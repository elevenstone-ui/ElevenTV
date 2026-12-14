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
}
