package com.eleventv.tv.data.repo

import com.eleventv.tv.data.model.PlaybackRecord
import com.eleventv.tv.data.util.PerfStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 播放进度增量日志单测（2.3.9 / 审查 P2-6 表 P2-5）。
 *
 * 钉住：一行一条记录（不含裸换行）、后写覆盖先写并移到末尾（与 playbackWithProgress 一致）、
 * 坏行/空行忽略不炸、清空后回到整表、追加计入 PerfStats。
 */
class PlaybackJournalTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun rec(
        entryId: String,
        fileId: String = "$entryId-1",
        pos: Long = 1_000L,
        dur: Long = 10_000L,
        at: Long = 100L,
    ) = PlaybackRecord(
        entryId = entryId,
        fileId = fileId,
        positionMs = pos,
        durationMs = dur,
        updatedAt = at,
        watchedFiles = listOf(fileId),
    )

    @Test
    fun `encode produces a single line and roundtrips`() {
        val r = rec("剧名/第一季", pos = 4_200L)
        val line = PlaybackWal.encode(r)
        assertFalse("WAL 行里不能含裸换行", line.contains('\n'))
        assertEquals(r, PlaybackWal.decode(line))
    }

    @Test
    fun `journal append then load replays later writes winning`() {
        val file = tmp.newFile("playback.wal").apply { delete() }
        val journal = PlaybackJournal(file)

        val base = listOf(rec("a", pos = 100L), rec("b", pos = 200L), rec("c", pos = 300L))
        assertTrue(journal.append(rec("c", pos = 5_000L, at = 500L)))
        assertTrue(journal.append(rec("d", pos = 6_000L, at = 600L)))
        assertTrue(journal.append(rec("c", pos = 9_000L, at = 900L)))

        val loaded = journal.load(base)
        // 与 playbackWithProgress 同语义：同 entryId 先移除再追加到末尾，后写覆盖先写
        // （c 先移到末尾，再追加 d，最后 c 又被移到末尾 → a, b, d, c）
        assertEquals(listOf("a", "b", "d", "c"), loaded.map { it.entryId })
        assertEquals(9_000L, loaded.first { it.entryId == "c" }.positionMs)
        assertEquals(600L, loaded.first { it.entryId == "d" }.updatedAt)
        assertEquals("未涉及的记录原样保留", 100L, loaded.first { it.entryId == "a" }.positionMs)
    }

    @Test
    fun `corrupt and blank lines are ignored`() {
        val file = tmp.newFile("playback.wal")
        file.writeText(
            buildString {
                appendLine("{not json")
                appendLine("")
                appendLine(PlaybackWal.encode(rec("x", pos = 777L)))
                appendLine("""{"entryId":"half""")
            },
        )
        val journal = PlaybackJournal(file)
        val loaded = journal.load(listOf(rec("keep")))
        assertEquals(listOf("keep", "x"), loaded.map { it.entryId })
        assertEquals(777L, loaded.first { it.entryId == "x" }.positionMs)
    }

    @Test
    fun `load without journal returns base untouched`() {
        val file = tmp.newFile("missing.wal").apply { delete() }
        val journal = PlaybackJournal(file)
        val base = listOf(rec("a"))
        assertEquals(base, journal.load(base))
        assertEquals(0L, journal.pendingBytes())
    }

    @Test
    fun `clear removes pending journal and returns to base`() {
        val file = tmp.newFile("clear.wal").apply { delete() }
        val journal = PlaybackJournal(file)
        assertTrue(journal.append(rec("a", pos = 5_000L)))
        assertTrue(journal.pendingBytes() > 0L)

        assertTrue(journal.clear())
        assertEquals(0L, journal.pendingBytes())
        val base = listOf(rec("a", pos = 100L))
        assertEquals(base, journal.load(base))
    }

    @Test
    fun `append records perf counters`() {
        val file = tmp.newFile("perf.wal").apply { delete() }
        val journal = PlaybackJournal(file)
        val before = PerfStats.snapshot()
        assertTrue(journal.append(rec("a")))
        assertTrue(journal.append(rec("a", pos = 2_000L)))
        val delta = PerfStats.delta(before)
        assertTrue("应记录追加次数：$delta", delta.contains("playback.wal.appends=2"))
        assertTrue("应记录追加字节：$delta", delta.contains("playback.wal.bytes="))
    }

    /** 2.4.10 审查 P3-5：断电留下无换行半截行后，下一次追加必须先补换行，不能粘连丢记录 */
    @Test
    fun `append after a truncated line starts a new line`() {
        val file = tmp.newFile("truncated.wal")
        file.writeText("""{"entryId":"half""")
        val journal = PlaybackJournal(file)
        assertTrue(journal.append(rec("fresh", pos = 4_321L)))
        val loaded = journal.load(listOf(rec("keep", pos = 1L)))
        assertEquals(listOf("keep", "fresh"), loaded.map { it.entryId })
        assertEquals(4_321L, loaded.first { it.entryId == "fresh" }.positionMs)
    }

    /** 2.4.4（审查 #5）：逐行流式加载，最后一行无换行也能重放 */
    @Test
    fun `load streams last line without trailing newline`() {
        val file = tmp.newFile("no-trailing.wal")
        file.writeText(
            PlaybackWal.encode(rec("a", pos = 10L)) + "\n" +
                PlaybackWal.encode(rec("b", pos = 20L)) + "\n" +
                PlaybackWal.encode(rec("a", pos = 99L)),
        )
        val loaded = PlaybackJournal(file).load(listOf(rec("x", pos = 1L)))
        assertEquals(listOf("x", "b", "a"), loaded.map { it.entryId })
        assertEquals(99L, loaded.last().positionMs)
    }

    @Test
    fun `replay many repeated updates keeps final order and values`() {
        val base = (0 until 50).map { rec("e$it", pos = it.toLong()) }
        val lines = (0 until 500).map { i ->
            PlaybackWal.encode(rec("e${i % 80}", pos = 1_000L + i))
        }
        val replayed = PlaybackWal.replay(base, lines)
        assertEquals(80, replayed.size)
        assertEquals("最后写入的是第 500 行 e19", "e19", replayed.last().entryId)
        assertEquals(1_499L, replayed.last().positionMs)
        assertEquals("末两条顺序应反映最后写入顺序", listOf("e18", "e19"), replayed.takeLast(2).map { it.entryId })
        assertEquals(80, replayed.map { it.entryId }.toSet().size)
    }
}
