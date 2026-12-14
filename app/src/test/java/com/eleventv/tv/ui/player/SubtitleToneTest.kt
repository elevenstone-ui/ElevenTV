package com.eleventv.tv.ui.player

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 字幕色调三档判定 [subtitleToneOf] 的契约（2.1.52：DV 与 HDR 分开设）。
 *
 * 背景：DV 峰值亮度（4000nit）远高于 HDR10（1000nit），同一种灰在两者观感差很多。
 * 用户反馈 DV 用 56% 灰合适、HDR 用 56% 灰太暗 → 拆成两档：
 * DV 深灰（8F）、HDR 浅灰（B0），SDR 纯白。
 *
 * 轨道层 PQ/BT.2020 分不出 DV 与 HDR10，DV 只能靠文件名标签 "DV" 识别；
 * 其余宽色域（轨道命中或文件名标 HDR*）归 HDR。
 */
class SubtitleToneTest {

    @Test
    fun dvByFilename() {
        // 文件名标 DV，无论轨道是否就绪都判 DV（最深灰）
        assertEquals(SubtitleTone.DV, subtitleToneOf("DV", false))
        assertEquals(SubtitleTone.DV, subtitleToneOf("DV", true))
    }

    @Test
    fun hdrByFilename() {
        // 文件名标 HDR10 / HDR10+ / HDR → HDR（浅一档灰）
        assertEquals(SubtitleTone.HDR, subtitleToneOf("HDR10", false))
        assertEquals(SubtitleTone.HDR, subtitleToneOf("HDR10+", false))
        assertEquals(SubtitleTone.HDR, subtitleToneOf("HDR", false))
    }

    @Test
    fun hdrByTrackWhenFilenameMissing() {
        // 文件名没标签，但轨道 colorInfo 判出宽色域 → HDR（浅灰）
        // 这是 DV 只标 HDR10 / 纯片名时也能降色的兜底，但分不出 DV，归浅档
        assertEquals(SubtitleTone.HDR, subtitleToneOf(null, true))
    }

    @Test
    fun sdrWhenNoSignal() {
        // 文件名没标签、轨道也不是宽色域 → SDR（纯白）
        assertEquals(SubtitleTone.SDR, subtitleToneOf(null, false))
    }

    @Test
    fun dvBeatsTrackHdr() {
        // 文件名 DV 优先于轨道判出的宽色域（轨道只能说是"宽"，文件名才说得出"是 DV"）
        assertEquals(SubtitleTone.DV, subtitleToneOf("DV", true))
    }
}
