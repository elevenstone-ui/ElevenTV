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
        // 内容/回放前提字段任一变化都必须落盘；verifiedAt 只有跨过刷新阈值才算变化（2.3.3）
        val t0 = 1_000_000_000_000L
        val base = dir("fp", verifiedAt = t0, stableRounds = 2)
        val variants = listOf(
            dir("fp2", verifiedAt = t0, stableRounds = 2),
            dir("fp", verifiedAt = t0 + VERIFIED_AT_REFRESH_INTERVAL_MS, stableRounds = 2),
            dir("fp", verifiedAt = t0, stableRounds = 1),
            dir("fp", verifiedAt = t0, stableRounds = 2).copy(
                files = listOf(ScanSnapshot.SnapFile("e01.mkv", 1L, 1L)),
            ),
            dir("fp", verifiedAt = t0, stableRounds = 2).copy(
                subDirs = listOf(ScanSnapshot.SnapDir("Season 1", 9L)),
            ),
            dir("fp", verifiedAt = t0, stableRounds = 2).copy(
                nfoFiles = listOf(ScanSnapshot.SnapFile("e01.nfo", 1L, 1L)),
            ),
        )
        for ((idx, v) in variants.withIndex()) {
            val change = diffScanDirs(linkedMapOf("k" to base), linkedMapOf("k" to v))
            assertEquals("变体 $idx 应被识别为变化", listOf("k"), change.upserts.map { it.first })
        }
    }

    @Test
    fun `pure verifiedAt refresh within interval is merged into no upsert`() {
        // 真机每轮扫描都会把叶子 verifiedAt 刷成当前时间；阈值内合并 → 零写盘（2.3.3 核心）
        val t0 = 1_000_000_000_000L
        val old = linkedMapOf("k" to dir("fp", verifiedAt = t0, stableRounds = 2))
        for (delta in listOf(1L, 5 * 60 * 1000L, VERIFIED_AT_REFRESH_INTERVAL_MS - 1)) {
            val new = linkedMapOf("k" to dir("fp", verifiedAt = t0 + delta, stableRounds = 2))
            val change = diffScanDirs(old, new)
            assertTrue("verifiedAt 刷新 $delta ms 在阈值内应零写盘", change.isEmpty)
        }
    }

    @Test
    fun `verifiedAt refresh at or beyond interval triggers one upsert`() {
        val t0 = 1_000_000_000_000L
        val old = linkedMapOf("k" to dir("fp", verifiedAt = t0, stableRounds = 2))
        for (delta in listOf(VERIFIED_AT_REFRESH_INTERVAL_MS, VERIFIED_AT_REFRESH_INTERVAL_MS + 1, 30L * 3600 * 1000)) {
            val new = linkedMapOf("k" to dir("fp", verifiedAt = t0 + delta, stableRounds = 2))
            val change = diffScanDirs(old, new)
            assertEquals("跨过阈值 $delta ms 必须刷新落盘一次", listOf("k"), change.upserts.map { it.first })
        }
    }

    @Test
    fun `verifiedAt clock rollback always upserts`() {
        // 持久化了「未来时间」会让 deepSubtreeReplayable 的 verifiedAt > now 判定永远失败，必须立刻覆盖
        val t0 = 1_000_000_000_000L
        val old = linkedMapOf("k" to dir("fp", verifiedAt = t0, stableRounds = 2))
        val new = linkedMapOf("k" to dir("fp", verifiedAt = t0 - 1L, stableRounds = 2))
        assertEquals(listOf("k"), diffScanDirs(old, new).upserts.map { it.first })
    }

    @Test
    fun `verifiedAt from zero always upserts even for tiny delta`() {
        // 旧快照没有 verifiedAt（0 = 从未完整校验）→ 必须立刻落盘把基线立起来
        val old = linkedMapOf("k" to dir("fp", verifiedAt = 0L, stableRounds = 2))
        val new = linkedMapOf("k" to dir("fp", verifiedAt = 1L, stableRounds = 2))
        assertEquals(listOf("k"), diffScanDirs(old, new).upserts.map { it.first })
    }

    @Test
    fun `custom refresh interval is honored by diff`() {
        val t0 = 1_000_000_000_000L
        val old = linkedMapOf("k" to dir("fp", verifiedAt = t0, stableRounds = 2))
        val new = linkedMapOf("k" to dir("fp", verifiedAt = t0 + 500L, stableRounds = 2))
        assertTrue(diffScanDirs(old, new, refreshIntervalMs = 1_000L).isEmpty)
        assertFalse(diffScanDirs(old, new, refreshIntervalMs = 400L).isEmpty)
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
