package com.eleventv.tv.data.repo

import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.PlaybackRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 手动标记已看 / 未看（2.4.15）的纯变换回归用例。
 *
 * 钉住 [playbackWithManualWatched] 的语义：
 * - 标已看把文件并入 `watchedFiles`，当前记录文件进度置满；标记别的文件不抢「继续播放」；
 * - 标未看从集合移除，当前记录文件进度归零；集合为空时删掉整条记录，不留 0% 僵尸记录；
 * - 不影响其它条目。
 */
class ManualWatchedTest {

    private fun file(id: String, durationMs: Long = 0L) = MediaFile(
        id = id,
        serverId = "s1",
        share = "media",
        path = "/show/S1/$id.mkv",
        fileName = "$id.mkv",
        durationMs = durationMs,
    )

    private fun rec(
        entryId: String,
        fileId: String,
        positionMs: Long,
        durationMs: Long,
        watchedFiles: List<String> = emptyList(),
        updatedAt: Long = 1L,
    ) = PlaybackRecord(
        entryId = entryId,
        fileId = fileId,
        positionMs = positionMs,
        durationMs = durationMs,
        updatedAt = updatedAt,
        watchedFiles = watchedFiles,
    )

    @Test
    fun `标已看 没有记录时新建一条已看记录`() {
        val list = playbackWithManualWatched(emptyList(), "e1", file("f1", 1_000_000L), watched = true, now = 5L)
        val r = list.single()
        assertEquals("e1", r.entryId)
        assertEquals("f1", r.fileId)
        assertEquals(listOf("f1"), r.watchedFiles)
        assertEquals(1_000_000L, r.positionMs)
        assertEquals(1_000_000L, r.durationMs)
        assertEquals(5L, r.updatedAt)
        assertTrue(r.watched)
        assertTrue(r.finished)
    }

    @Test
    fun `标已看 时长未知时用 1ms 兜底不算看完进度异常`() {
        val r = playbackWithManualWatched(emptyList(), "e1", file("f1"), watched = true, now = 5L).single()
        assertEquals(1L, r.positionMs)
        assertEquals(1L, r.durationMs)
        assertEquals(listOf("f1"), r.watchedFiles)
        assertTrue(r.watched)
    }

    @Test
    fun `标已看 当前记录文件进度置满`() {
        val current = listOf(rec("e1", "f1", positionMs = 10_000L, durationMs = 100_000L, updatedAt = 1L))
        val r = playbackWithManualWatched(current, "e1", file("f1"), watched = true, now = 9L).single()
        assertEquals(100_000L, r.positionMs)
        assertEquals(100_000L, r.durationMs)
        assertEquals(listOf("f1"), r.watchedFiles)
        assertEquals(9L, r.updatedAt)
    }

    @Test
    fun `标已看 别的文件保留当前播放进度只更新已看集合`() {
        val current = listOf(rec("e1", "f2", positionMs = 30_000L, durationMs = 100_000L, updatedAt = 1L))
        val r = playbackWithManualWatched(current, "e1", file("f1", 100_000L), watched = true, now = 9L).single()
        assertEquals("f2", r.fileId)
        assertEquals("不能抢继续播放的位置", 30_000L, r.positionMs)
        assertEquals(100_000L, r.durationMs)
        assertEquals(listOf("f1"), r.watchedFiles)
        assertEquals(9L, r.updatedAt)
    }

    @Test
    fun `重复标已看是幂等的 不重复追加`() {
        val current = listOf(
            rec("e1", "f2", 30_000L, 100_000L, watchedFiles = listOf("f1"), updatedAt = 1L),
        )
        val r = playbackWithManualWatched(current, "e1", file("f1"), watched = true, now = 9L).single()
        assertEquals(listOf("f1"), r.watchedFiles)
        assertEquals(1, r.watchedFiles.size)
    }

    @Test
    fun `标未看 当前记录文件进度归零并移出已看集合`() {
        val current = listOf(
            rec("e1", "f1", 100_000L, 100_000L, watchedFiles = listOf("f0", "f1"), updatedAt = 1L),
        )
        val r = playbackWithManualWatched(current, "e1", file("f1"), watched = false, now = 9L).single()
        assertEquals("f1", r.fileId)
        assertEquals(0L, r.positionMs)
        assertEquals(0L, r.durationMs)
        assertEquals(listOf("f0"), r.watchedFiles)
        assertEquals(9L, r.updatedAt)
    }

    @Test
    fun `标未看 已看集合清空且是当前文件时删掉整条记录`() {
        val current = listOf(
            rec("e1", "f1", 100_000L, 100_000L, watchedFiles = listOf("f1"), updatedAt = 1L),
            rec("e2", "g1", 5_000L, 10_000L, updatedAt = 1L),
        )
        val list = playbackWithManualWatched(current, "e1", file("f1"), watched = false, now = 9L)
        assertEquals(listOf("e2"), list.map { it.entryId })
    }

    @Test
    fun `标未看 当前文件但集合里还有别的集时只归零不删记录`() {
        val current = listOf(
            rec("e1", "f2", 100_000L, 100_000L, watchedFiles = listOf("f1", "f2"), updatedAt = 1L),
        )
        val r = playbackWithManualWatched(current, "e1", file("f2"), watched = false, now = 9L).single()
        assertEquals("f2", r.fileId)
        assertEquals(0L, r.positionMs)
        assertEquals(listOf("f1"), r.watchedFiles)
    }

    @Test
    fun `标未看 非当前文件只更新集合保留当前播放进度`() {
        val current = listOf(
            rec("e1", "f2", 40_000L, 100_000L, watchedFiles = listOf("f1", "f2"), updatedAt = 1L),
        )
        val r = playbackWithManualWatched(current, "e1", file("f1"), watched = false, now = 9L).single()
        assertEquals("f2", r.fileId)
        assertEquals(40_000L, r.positionMs)
        assertEquals(listOf("f2"), r.watchedFiles)
        assertEquals(9L, r.updatedAt)
    }

    @Test
    fun `标未看 记录不存在或文件本就不在集合里时原样返回`() {
        assertTrue(playbackWithManualWatched(emptyList(), "e1", file("f1"), watched = false, now = 9L).isEmpty())

        val current = listOf(
            rec("e1", "f2", 40_000L, 100_000L, watchedFiles = listOf("f1"), updatedAt = 1L),
        )
        val list = playbackWithManualWatched(current, "e1", file("f9"), watched = false, now = 9L)
        assertEquals(current, list)
    }

    @Test
    fun `不影响其它条目的记录`() {
        val other = rec("e2", "g1", 3_000L, 10_000L, updatedAt = 1L)
        val list = playbackWithManualWatched(listOf(other), "e1", file("f1"), watched = true, now = 9L)
        assertEquals(2, list.size)
        val e2 = list.first { it.entryId == "e2" }
        assertEquals(other, e2)
        val e1 = list.first { it.entryId == "e1" }
        assertEquals(listOf("f1"), e1.watchedFiles)
        assertNull(list.firstOrNull { it.entryId == "nope" })
    }
}
