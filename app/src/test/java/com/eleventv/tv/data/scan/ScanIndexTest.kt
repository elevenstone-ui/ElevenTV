package com.eleventv.tv.data.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** L3 增量目录树索引的纯逻辑测试（2.3.1）：diff 与定期全检判定，不依赖 Android。 */
class ScanIndexTest {

    private fun dir(
        fingerprint: String = "fp",
        verifiedAt: Long = 0L,
        stableRounds: Int = 0,
    ) = ScanSnapshot.DirSnapshot(
        fingerprint = fingerprint,
        verifiedAt = verifiedAt,
        stableRounds = stableRounds,
    )

    // ---------------- diffScanDirs：增量写的核心 ----------------

    @Test
    fun `diff with no old tree emits full upsert and no deletes`() {
        val new = linkedMapOf("a" to dir("fp-a"), "b" to dir("fp-b"))
        val change = diffScanDirs(null, new)
        assertFalse(change.isEmpty)
        assertEquals(listOf("a", "b"), change.upserts.map { it.first })
        assertTrue(change.deletes.isEmpty())
    }

    @Test
    fun `diff emits nothing when trees are identical`() {
        val tree = linkedMapOf("a" to dir("fp-a"), "b" to dir("fp-b"))
        val change = diffScanDirs(tree, LinkedHashMap(tree))
        assertTrue("无变更扫描必须零写盘", change.isEmpty)
    }

    @Test
    fun `diff upserts only changed dirs, not the whole table`() {
        val old = linkedMapOf(
            "a" to dir("fp-a"),
            "b" to dir("fp-b"),
            "c" to dir("fp-c"),
        )
        val new = linkedMapOf(
            "a" to dir("fp-a"),           // 没变
            "b" to dir("fp-b2"),          // 内容变了
            "c" to dir("fp-c"),           // 没变
            "d" to dir("fp-d"),           // 新增
        )
        val change = diffScanDirs(old, new)
        assertEquals("只写变化的目录，不整表重写", listOf("b", "d"), change.upserts.map { it.first })
        assertTrue(change.deletes.isEmpty())
    }

    @Test
    fun `diff detects deletes for disappeared dirs`() {
        val old = linkedMapOf("a" to dir("fp-a"), "b" to dir("fp-b"))
        val new = linkedMapOf("a" to dir("fp-a"))
        val change = diffScanDirs(old, new)
        assertTrue(change.upserts.isEmpty())
        assertEquals(listOf("b"), change.deletes)
    }

    @Test
    fun `diff detects changes in every DirSnapshot field`() {
        // 任一字段变化都算内容变化——回放内容依赖全部字段，漏一个就会读到陈旧快照
        val base = dir("fp", verifiedAt = 100L, stableRounds = 2)
        val variants = listOf(
            dir("fp2", verifiedAt = 100L, stableRounds = 2),
            dir("fp", verifiedAt = 200L, stableRounds = 2),
            dir("fp", verifiedAt = 100L, stableRounds = 3),
            dir("fp", verifiedAt = 100L, stableRounds = 2).copy(
                files = listOf(ScanSnapshot.SnapFile("e01.mkv", 1L, 1L)),
            ),
            dir("fp", verifiedAt = 100L, stableRounds = 2).copy(
                subDirs = listOf(ScanSnapshot.SnapDir("Season 1", 9L)),
            ),
            dir("fp", verifiedAt = 100L, stableRounds = 2).copy(
                nfoFiles = listOf(ScanSnapshot.SnapFile("e01.nfo", 1L, 1L)),
            ),
        )
        for ((idx, v) in variants.withIndex()) {
            val change = diffScanDirs(linkedMapOf("k" to base), linkedMapOf("k" to v))
            assertEquals("变体 $idx 应被识别为变化", listOf("k"), change.upserts.map { it.first })
        }
    }

    @Test
    fun `diff handles simultaneous upserts and deletes`() {
        val old = linkedMapOf("a" to dir("fp-a"), "b" to dir("fp-b"), "c" to dir("fp-c"))
        val new = linkedMapOf("a" to dir("fp-a2"), "c" to dir("fp-c"), "d" to dir("fp-d"))
        val change = diffScanDirs(old, new)
        assertEquals(listOf("a", "d"), change.upserts.map { it.first })
        assertEquals(listOf("b"), change.deletes)
    }

    // ---------------- needsPeriodicFullCheck：定期全检调度 ----------------

    @Test
    fun `never checked means full check needed`() {
        assertTrue(needsPeriodicFullCheck(0L, 1_000L))
        assertTrue(needsPeriodicFullCheck(-1L, 1_000L))
    }

    @Test
    fun `clock skew to future means full check needed`() {
        assertTrue(needsPeriodicFullCheck(2_000L, 1_000L))
    }

    @Test
    fun `full check not due within interval`() {
        val last = 1_000L
        assertFalse(needsPeriodicFullCheck(last, last + 100L))
        assertFalse(needsPeriodicFullCheck(last, last + PERIODIC_FULL_CHECK_INTERVAL_MS))
    }

    @Test
    fun `full check due strictly after interval`() {
        val last = 1_000L
        assertTrue(needsPeriodicFullCheck(last, last + PERIODIC_FULL_CHECK_INTERVAL_MS + 1))
        assertTrue(needsPeriodicFullCheck(last, last + PERIODIC_FULL_CHECK_INTERVAL_MS * 3))
    }

    @Test
    fun `custom interval is honored`() {
        // last<=0 强制全检，与 interval 无关
        assertTrue(needsPeriodicFullCheck(0L, 100L, intervalMs = 1_000L))
        val last = 100L
        assertFalse(needsPeriodicFullCheck(last, 500L, intervalMs = 1_000L))
        assertFalse(needsPeriodicFullCheck(last, 1_100L, intervalMs = 1_000L))
        assertTrue(needsPeriodicFullCheck(last, 1_101L, intervalMs = 1_000L))
    }
}
