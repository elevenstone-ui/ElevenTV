package com.eleventv.tv.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「已观看」标记的口径。
 *
 * 两个阈值故意不同：90% 打标记、95% 才算看完（下次从头播）。改动时别顺手统一——
 * 91% 时把续播进度清零是最容易被骂的行为。
 */
class PlaybackWatchedTest {

    private fun rec(fileId: String, pos: Long, dur: Long, watched: List<String> = emptyList()) =
        PlaybackRecord(
            entryId = "e1",
            fileId = fileId,
            positionMs = pos,
            durationMs = dur,
            watchedFiles = watched,
        )

    @Test
    fun `90 percent 就算看过 但不等于看完`() {
        val r = rec("f1", 91, 100)
        assertTrue("91% 应打已观看标记", r.watched)
        assertFalse("91% 不该算看完——看完会从头播", r.finished)
    }

    @Test
    fun `89 percent 不打标记`() {
        assertFalse(rec("f1", 89, 100).watched)
    }

    @Test
    fun `95 percent 才 finished`() {
        assertTrue(rec("f1", 95, 100).finished)
        assertFalse(rec("f1", 94, 100).finished)
    }

    @Test
    fun `时长为 0 时不崩也不打标记`() {
        val r = rec("f1", 5_000, 0)
        assertEquals(0f, r.progress, 0.0001f)
        assertFalse(r.watched)
    }

    @Test
    fun `换集之后上一集的记录不会丢`() {
        val afterFirst = PlaybackRecord.mergeWatched(emptyList(), "e02", 0.95f)
        assertEquals(listOf("e02"), afterFirst)
        val afterSecond = PlaybackRecord.mergeWatched(afterFirst, "e03", 0.5f)
        assertEquals("没到 90% 不该记进来", listOf("e02"), afterSecond)
        val afterThird = PlaybackRecord.mergeWatched(afterSecond, "e04", 0.91f)
        assertEquals(listOf("e02", "e04"), afterThird)
    }

    @Test
    fun `同一个文件重复达标只记一次`() {
        val once = PlaybackRecord.mergeWatched(emptyList(), "e02", 0.93f)
        val twice = PlaybackRecord.mergeWatched(once, "e02", 0.99f)
        assertEquals(listOf("e02"), twice)
    }

    @Test
    fun `集合里的文件即使当前进度低也算已观看`() {
        // 换到 E03（进度 10%）时，E02 的记录仍在 watchedFiles 里
        val r = rec("e03", 10, 100, watched = listOf("e02"))
        assertFalse("E03 自己没看过", r.watched)
        val e02 = rec("e02", 0, 100, watched = listOf("e02"))
        assertTrue("集合里点名的文件要标记", e02.watched)
    }
}
