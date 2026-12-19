package com.eleventv.tv.data.repo

import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.PlaybackRecord
import com.eleventv.tv.data.model.TrackPref
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 「扫描后重映射播放记录 / 轨道偏好」的回归用例（P1-1）。
 *
 * 钉住的是 [remapPlaybackRecords] / [remapTrackPrefsList]——它们分别是
 * `LocalRepository.remapPlayback` / `remapTrackPrefs` 里 `update { }` 的变换体：
 *
 * 1. 归属规则：文件还在 → 挂到当前条目 id；文件本次没读到但条目还在 → 保留；两者都没 → 丢弃；
 * 2. 并发语义：扫描收尾（IO 协程）执行 remap 的同时，播放器 ticker 可能正在 `saveProgress`。
 *    旧实现「读 value → 算 next → 直接赋值」会整份覆盖期间写入的新进度；改为 `update {}`
 *    后两者都能保留。
 *
 * 纯 JVM：不构造 `LocalRepository`（它有 Android 依赖），只测纯函数 + 真跑 `MutableStateFlow.update`。
 */
class RemapRecordsTest {

    private fun file(id: String) = MediaFile(
        id = id,
        serverId = "s1",
        share = "media",
        path = "/x/$id",
        fileName = "$id.mkv",
    )

    private fun entry(id: String, vararg files: MediaFile) = LibraryEntry(
        id = id,
        kind = MediaKind.SERIES,
        rawTitle = id,
        files = files.toList(),
    )

    @Test
    fun `文件还在时把记录挂到当前条目 id 上`() {
        val entries = listOf(entry("new-id", file("f1")))
        val current = listOf(
            PlaybackRecord(entryId = "old-id", fileId = "f1", positionMs = 5_000L, durationMs = 10_000L),
        )
        val got = remapPlaybackRecords(current, entries)
        assertEquals(1, got.size)
        assertEquals("new-id", got.single().entryId)
        assertEquals("进度不能丢", 5_000L, got.single().positionMs)
    }

    @Test
    fun `条目还在但文件本次没读到时保留记录`() {
        val entries = listOf(entry("e1", file("other")))
        val rec = PlaybackRecord(entryId = "e1", fileId = "missing-this-round", positionMs = 1_000L, durationMs = 10_000L)
        assertEquals(listOf(rec), remapPlaybackRecords(listOf(rec), entries))
    }

    @Test
    fun `条目与文件都不存在时丢弃记录`() {
        val entries = listOf(entry("e1", file("f1")))
        val rec = PlaybackRecord(entryId = "gone", fileId = "gone-file", positionMs = 1_000L, durationMs = 10_000L)
        assertTrue(remapPlaybackRecords(listOf(rec), entries).isEmpty())
    }

    @Test
    fun `轨道偏好只保留仍然存在的文件`() {
        val entries = listOf(entry("e1", file("f1")))
        val prefs = listOf(
            TrackPref(fileId = "f1", audioLabel = "AAC"),
            TrackPref(fileId = "gone", audioLabel = "DTS"),
        )
        val got = remapTrackPrefsList(prefs, entries)
        assertEquals(listOf("f1"), got.map { it.fileId })
    }

    @Test
    fun `remap 与并发进度写入同时进行时不丢进度`() {
        val entries = listOf(entry("new-id", file("f1")), entry("e2", file("f2")))
        val flow = MutableStateFlow(
            listOf(PlaybackRecord(entryId = "old-id", fileId = "f1", positionMs = 0L, durationMs = 10_000L)),
        )
        val writers = 64
        val pool = Executors.newFixedThreadPool(4)
        val startGate = CountDownLatch(1)
        val finished = CountDownLatch(writers + 1)

        // 模拟播放器 ticker 持续写进度（每条都带递增的 position）
        repeat(writers) { i ->
            pool.execute {
                startGate.await()
                flow.update { current ->
                    playbackWithProgress(current, "e2", file("f2"), (i + 1) * 1_000L, 100_000L, now = i + 1L)
                }
                finished.countDown()
            }
        }
        // 模拟扫描收尾并发执行 remap
        pool.execute {
            startGate.await()
            repeat(200) {
                flow.update { current -> remapPlaybackRecords(current, entries) }
            }
            finished.countDown()
        }

        startGate.countDown()
        assertTrue("并发任务未在 10 秒内完成", finished.await(10, TimeUnit.SECONDS))
        pool.shutdown()

        val byFile = flow.value.associateBy { it.fileId }
        assertEquals("remap 后应仍是两条记录（f1 与 f2 各一条）", 2, flow.value.size)
        assertEquals("remap 后 f1 记录应挂到新条目 id 上", "new-id", byFile["f1"]?.entryId)
        assertEquals("remap 不能丢掉并发写入的 f2 记录", "e2", byFile["f2"]?.entryId)
        assertTrue(
            "f2 的进度应是某次写入的合法值：${byFile["f2"]?.positionMs}",
            byFile["f2"]!!.positionMs in 1_000L..(writers * 1_000L),
        )
    }
}
