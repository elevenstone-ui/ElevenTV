package com.eleventv.tv.data.scan

import com.eleventv.tv.data.model.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 增量扫描与数字集号判定的纯逻辑回归（B-06、B-11）。
 *
 * 不依赖 Android / 网络，直接喂快照与候选文件。
 */
class ScannerRulesTest {

    private fun dir(
        fingerprint: String = "f",
        subDirs: List<ScanSnapshot.SnapDir> = emptyList(),
    ) = ScanSnapshot.DirSnapshot(fingerprint = fingerprint, subDirs = subDirs)

    // ---------------- B-06：只有叶子子树才能整棵回放 ----------------

    @Test
    fun `直接子目录都是叶子时可以整棵回放`() {
        // 根 TV → 子目录 某剧（没有更深一层）
        val snap = ScanSnapshot(
            dirs = mapOf(
                "s1|media|TV" to dir(subDirs = listOf(ScanSnapshot.SnapDir("某剧", 100L))),
                "s1|media|TV/某剧" to dir(),
            ),
        )
        assertTrue(subtreeReplayableInSnapshot(snap, "s1|media", "TV"))
    }

    @Test
    fun `存在孙目录时不能整棵回放`() {
        // 根 TV → 某剧 → Season 1。往 Season 1 里加集不会改 TV 的 mtime，
        // 必须继续向下 list 一层才能发现新增集（B-06）
        val snap = ScanSnapshot(
            dirs = mapOf(
                "s1|media|TV" to dir(subDirs = listOf(ScanSnapshot.SnapDir("某剧", 100L))),
                "s1|media|TV/某剧" to dir(subDirs = listOf(ScanSnapshot.SnapDir("Season 1", 200L))),
                "s1|media|TV/某剧/Season 1" to dir(),
            ),
        )
        assertFalse(subtreeReplayableInSnapshot(snap, "s1|media", "TV"))
        // 但下一层的「某剧」本身只挂着叶子目录 Season 1，可以整棵回放
        assertTrue(subtreeReplayableInSnapshot(snap, "s1|media", "TV/某剧"))
    }

    @Test
    fun `子目录缺 mtime 时退回全量遍历`() {
        val snap = ScanSnapshot(
            dirs = mapOf(
                "s1|media|TV" to dir(subDirs = listOf(ScanSnapshot.SnapDir("某剧", 0L))),
                "s1|media|TV/某剧" to dir(),
            ),
        )
        assertFalse(subtreeReplayableInSnapshot(snap, "s1|media", "TV"))
    }

    @Test
    fun `快照里没有当前目录或子目录时不能回放`() {
        val snap = ScanSnapshot(dirs = mapOf("s1|media|TV" to dir()))
        assertFalse(subtreeReplayableInSnapshot(snap, "s1|media", "不存在"))
        assertFalse(subtreeReplayableInSnapshot(snap, "s1|media", ""))
    }

    // ---------------- B-11：强制电影目录不参与数字集号合并 ----------------

    private fun candidate(
        id: String,
        fileName: String,
        dirKey: String = "s1|media|电影",
        kindOverride: MediaKind? = null,
    ) = NumericEpisodeCandidate(id, dirKey, fileName, kindOverride)

    @Test
    fun `普通剧集目录的编号文件仍按连续序列认集`() {
        val map = numericEpisodeDirMap(
            listOf(
                candidate("a", "01.mkv", dirKey = "s1|media|剧集/Show"),
                candidate("b", "02.mkv", dirKey = "s1|media|剧集/Show"),
                candidate("c", "03.mkv", dirKey = "s1|media|剧集/Show"),
            ),
        )
        assertEquals(mapOf("a" to 1, "b" to 2, "c" to 3), map["s1|media|剧集/Show"])
    }

    @Test
    fun `强制电影目录里的编号续集不被并成分集`() {
        // 《Kill Bill 1.mkv》《Kill Bill 2.mkv》平铺在用户指定为电影的目录里：
        // 若认成同一剧集的分集，buildEntry 又会采纳 kindOverride=MOVIE，
        // 生成一条含多文件但类型为电影的条目，续集无处可播（B-11）
        val map = numericEpisodeDirMap(
            listOf(
                candidate("a", "Kill Bill 1.mkv", kindOverride = MediaKind.MOVIE),
                candidate("b", "Kill Bill 2.mkv", kindOverride = MediaKind.MOVIE),
                candidate("c", "Kill Bill 3.mkv", kindOverride = MediaKind.MOVIE),
            ),
        )
        assertTrue(map.isEmpty())
    }

    @Test
    fun `混合目录里电影覆写的文件被跳过 其余仍可识别`() {
        val map = numericEpisodeDirMap(
            listOf(
                candidate("a", "01.mkv", kindOverride = MediaKind.MOVIE),
                candidate("b", "02.mkv"),
                candidate("c", "03.mkv"),
            ),
        )
        // 只剩 2 个候选，仍构成连续序列 2、3
        assertEquals(mapOf("b" to 2, "c" to 3), map["s1|media|电影"])
    }
}
