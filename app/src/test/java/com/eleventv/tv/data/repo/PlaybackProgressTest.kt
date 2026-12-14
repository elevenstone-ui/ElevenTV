package com.eleventv.tv.data.repo

import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.PlaybackRecord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 「播放进度写入」的回归用例（P1-1）。
 *
 * 钉住的是 [playbackWithProgress] 的两条约束——它正是
 * `LocalRepository.saveProgress` 里 `_playback.update { }` 的变换体：
 *
 * 1. `previousWatched` 与返回值必须取自**同一份快照**（改动前读了两次 `_playback.value`）；
 * 2. 整体必须是 CAS 循环（`update {}`），不能 `value = f(value)`，否则并发写互相覆盖。
 *
 * 纯 JVM：不构造 `LocalRepository`（它有 Android 依赖），只测那个纯函数 + 真跑一遍
 * `MutableStateFlow.update` 的并发语义。
 */
class PlaybackProgressTest {

    private fun file(id: String) = MediaFile(
        id = id,
        serverId = "s1",
        share = "media",
        path = "/x/$id",
        fileName = "$id.mkv",
    )

    @Test
    fun `并发写入不同条目的进度后一条都不丢`() {
        val flow = MutableStateFlow<List<PlaybackRecord>>(emptyList())
        val writers = 64
        val pool = Executors.newFixedThreadPool(8)
        val startGate = CountDownLatch(1)
        val finished = CountDownLatch(writers)

        repeat(writers) { i ->
            pool.execute {
                startGate.await()
                // 每个线程写不同条目：读-改-写模式下后写者会整份覆盖前者，
                // 最终只剩最后一条（甚至丢掉 watchedFiles 的累积）
                flow.update { current ->
                    playbackWithProgress(current, "e$i", file("f$i"), 1_000L, 10_000L, now = 1L)
                }
                finished.countDown()
            }
        }
        startGate.countDown()
        assertTrue("并发写入未在 10 秒内完成", finished.await(10, TimeUnit.SECONDS))
        pool.shutdown()

        assertEquals("$writers 条不同条目的进度都必须还在", writers, flow.value.size)
        assertEquals(
            "条目 id 不能重复（重复意味着某次写入被整份覆盖）",
            writers,
            flow.value.map { it.entryId }.distinct().size,
        )
    }

    @Test
    fun `同一条目重复写入只留最新一条`() {
        var list = playbackWithProgress(emptyList(), "e1", file("f1"), 1_000L, 10_000L, now = 1L)
        list = playbackWithProgress(list, "e1", file("f2"), 5_000L, 10_000L, now = 2L)
        list = playbackWithProgress(list, "e1", file("f3"), 6_000L, 10_000L, now = 3L)

        assertEquals("同一 entryId 只保留一条记录", 1, list.size)
        assertEquals("f3", list.single().fileId)
        assertEquals(6_000L, list.single().positionMs)
        assertEquals(3L, list.single().updatedAt)
    }

    @Test
    fun `watchedFiles 在同一份快照里累积 换集不丢上一集`() {
        // 第一集看到 95%：进 watchedFiles
        val afterFirst = playbackWithProgress(emptyList(), "e1", file("f1"), 9_500L, 10_000L, now = 1L)
        assertEquals(listOf("f1"), afterFirst.single().watchedFiles)

        // 换到第二集、只看了 50%：新文件不该记进来，上一集必须还在
        val afterSecond = playbackWithProgress(afterFirst, "e1", file("f2"), 5_000L, 10_000L, now = 2L)
        assertEquals("没到 90% 不该记进来", listOf("f1"), afterSecond.single().watchedFiles)
        assertEquals("f2", afterSecond.single().fileId)

        // 第三集看到 92%：与上一集累积在一起
        val afterThird = playbackWithProgress(afterSecond, "e1", file("f3"), 9_200L, 10_000L, now = 3L)
        assertEquals(listOf("f1", "f3"), afterThird.single().watchedFiles)
    }

    @Test
    fun `其它条目的记录不受影响`() {
        val other = playbackWithProgress(emptyList(), "e2", file("g1"), 3_000L, 10_000L, now = 1L)
        val list = playbackWithProgress(other, "e1", file("f1"), 4_000L, 10_000L, now = 2L)

        assertEquals(2, list.size)
        assertEquals(setOf("e1", "e2"), list.map { it.entryId }.toSet())
        // e2 的位置与时间戳必须原样保留
        val e2 = list.first { it.entryId == "e2" }
        assertEquals(3_000L, e2.positionMs)
        assertEquals(1L, e2.updatedAt)
    }

    @Test
    fun `位置超出时长时按时长截断`() {
        val list = playbackWithProgress(emptyList(), "e1", file("f1"), 12_000L, 10_000L, now = 1L)
        assertEquals(10_000L, list.single().positionMs)
        assertEquals(1f, list.single().progress, 0.0001f)
    }

    @Test
    fun `时长为 0 时仍保存位置 但不算进度`() {
        // TS / m2ts / 部分 ISO 没有容器时长：位置要存（否则续播失效），进度只能是 0
        val list = playbackWithProgress(emptyList(), "e1", file("f1"), 7_000L, 0L, now = 1L)
        assertEquals(7_000L, list.single().positionMs)
        assertEquals(0f, list.single().progress, 0.0001f)
        assertTrue("时长未知不能算看完", !list.single().finished)
    }
}
