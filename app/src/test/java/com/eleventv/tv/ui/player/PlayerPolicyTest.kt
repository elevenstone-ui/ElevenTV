package com.eleventv.tv.ui.player

import com.eleventv.tv.data.model.PlaybackRecord
import com.eleventv.tv.data.model.TrackPref
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 续播起点的回归用例。
 *
 * 这四类归零条件里，「记录属于别的文件」和「已看 95%」最容易在改动中被
 * 顺手删掉，而一旦删掉，症状是"点开某集直接从上一集的进度开始"——
 * 只有用户在电视上踩到才会发现。钉成用例，改代码时立刻知道破没破。
 */
class PlayerPolicyTest {

    private fun record(
        entryId: String = "e1",
        fileId: String = "f1",
        positionMs: Long = 600_000L,
        durationMs: Long = 2_400_000L,
    ) = PlaybackRecord(
        entryId = entryId,
        fileId = fileId,
        positionMs = positionMs,
        durationMs = durationMs,
        updatedAt = 0L,
    )

    @Test
    fun `正常续播返回上次位置`() {
        assertEquals(600_000L, PlayerPolicy.resumePositionMs(true, record(), "f1"))
    }

    @Test
    fun `关掉续播一律从头播`() {
        assertEquals(0L, PlayerPolicy.resumePositionMs(false, record(), "f1"))
    }

    @Test
    fun `没有播放记录从头播`() {
        assertEquals(0L, PlayerPolicy.resumePositionMs(true, null, "f1"))
    }

    @Test
    fun `记录属于别的文件不套用`() {
        assertEquals(0L, PlayerPolicy.resumePositionMs(true, record(fileId = "f0"), "f1"))
    }

    @Test
    fun `看到百分之九十五以上从头播`() {
        // 2_400_000 * 0.95 = 2_280_000，正好到线
        assertEquals(0L, PlayerPolicy.resumePositionMs(true, record(positionMs = 2_280_000L), "f1"))
    }

    @Test
    fun `差一点到百分之九十五仍然续播`() {
        assertEquals(2_279_999L, PlayerPolicy.resumePositionMs(true, record(positionMs = 2_279_999L), "f1"))
    }

    @Test
    fun `容器没给时长时位置照常可用`() {
        // TS / m2ts 常见：durationMs 为 0，progress 恒 0，位置仍要能续
        val r = record(positionMs = 42_000L, durationMs = 0L)
        assertEquals(42_000L, PlayerPolicy.resumePositionMs(true, r, "f1"))
    }

    @Test
    fun `负位置兜到零`() {
        assertEquals(0L, PlayerPolicy.resumePositionMs(true, record(positionMs = -5_000L), "f1"))
    }

    @Test
    fun `看完判定与 PlaybackRecord finished 同源`() {
        // 防止两处各写一份阈值后漂移
        val r = record(positionMs = 2_400_000L, durationMs = 2_400_000L)
        assertEquals(true, r.finished)
        assertEquals(0L, PlayerPolicy.resumePositionMs(true, r, "f1"))
    }

    // ---------------- 选轨偏好合并 ----------------
    //
    // 这里的坑是「没传不等于清空」：切音轨的回调不带字幕参数，若把
    // null 当成"清掉字幕"，用户每次换音轨字幕都会被悄悄关掉。

    private fun pref(
        audio: String? = "国语",
        sub: String? = null,
        off: Boolean = false,
    ) = TrackPref(fileId = "f1", audioLabel = audio, subtitleLabel = sub, subtitleOff = off)

    @Test
    fun `首次选音轨记住音轨不动字幕`() {
        val r = PlayerPolicy.mergeTrackPref(null, "f1", "国语 DTS", null, false)
        assertEquals("国语 DTS", r.audioLabel)
        assertEquals(null, r.subtitleLabel)
        assertEquals(false, r.subtitleOff)
    }

    @Test
    fun `只选字幕时音轨沿用上次`() {
        val prev = pref(audio = "原声")
        val r = PlayerPolicy.mergeTrackPref(prev, "f1", null, "简体中文", false)
        assertEquals("原声", r.audioLabel)
        assertEquals("简体中文", r.subtitleLabel)
    }

    @Test
    fun `只切音轨时字幕沿用上次`() {
        val prev = pref(audio = "原声", sub = "英文")
        val r = PlayerPolicy.mergeTrackPref(prev, "f1", "国语", null, false)
        assertEquals("国语", r.audioLabel)
        assertEquals("英文", r.subtitleLabel)
        assertEquals(false, r.subtitleOff)
    }

    @Test
    fun `关掉字幕后记住关闭状态`() {
        val prev = pref(sub = "英文")
        val r = PlayerPolicy.mergeTrackPref(prev, "f1", null, null, true)
        assertEquals(null, r.subtitleLabel)
        assertEquals(true, r.subtitleOff)
    }

    @Test
    fun `关掉过字幕后切音轨不会把字幕放回来`() {
        val prev = pref(sub = null, off = true)
        val r = PlayerPolicy.mergeTrackPref(prev, "f1", "国语", null, false)
        assertEquals(null, r.subtitleLabel)
        assertEquals(true, r.subtitleOff)
    }

    @Test
    fun `关闭后重新选一条字幕会清掉关闭标记`() {
        val prev = pref(sub = null, off = true)
        val r = PlayerPolicy.mergeTrackPref(prev, "f1", null, "简体中文", false)
        assertEquals("简体中文", r.subtitleLabel)
        assertEquals(false, r.subtitleOff)
    }

    @Test
    fun `同时传选中与关闭时以选中为准`() {
        // 理论上不该出现，出现也不能两边都记
        val r = PlayerPolicy.mergeTrackPref(pref(), "f1", null, "简体中文", true)
        assertEquals("简体中文", r.subtitleLabel)
        assertEquals(false, r.subtitleOff)
    }

    // ---------------- shouldPersistProgress ----------------

    @Test
    fun `首次落盘一定要写`() {
        // 初值 lastFileId=null / lastPosition=-1，任何合法位置都该落盘
        assertTrue(
            "首帧没写过就必须写",
            PlayerPolicy.shouldPersistProgress(null, -1L, -1L, "f1", 120_000L, 2_400_000L),
        )
    }

    @Test
    fun `暂停后位置没动不重复写盘`() {
        // 这是这条规则存在的唯一理由：暂停时 ticker 照跳，位置不动
        assertFalse(
            "文件/位置/时长全等 = 无变化，不写盘",
            PlayerPolicy.shouldPersistProgress("f1", 120_000L, 2_400_000L, "f1", 120_000L, 2_400_000L),
        )
    }

    @Test
    fun `位置前进要继续写`() {
        assertTrue(
            "播放中位置每 15 秒都在变，必须写",
            PlayerPolicy.shouldPersistProgress("f1", 120_000L, 2_400_000L, "f1", 135_000L, 2_400_000L),
        )
    }

    @Test
    fun `换了文件即使位置相同也要写`() {
        // 换集正好停在相同秒数是可能的：不能因为位置碰巧相等就不记
        assertTrue(
            "换了文件必须写",
            PlayerPolicy.shouldPersistProgress("f1", 120_000L, 2_400_000L, "f2", 120_000L, 2_400_000L),
        )
    }

    @Test
    fun `时长从 0 变真实值、位置没动也要补写`() {
        // TS / m2ts 起播时容器没时长（记 0），暂停在开头时位置不动但要补上真实时长，
        // 否则这条记录的进度条永远是 0%
        assertTrue(
            "拿到真实时长要补写一次",
            PlayerPolicy.shouldPersistProgress("f1", 120_000L, 0L, "f1", 120_000L, 2_400_000L),
        )
    }
}
