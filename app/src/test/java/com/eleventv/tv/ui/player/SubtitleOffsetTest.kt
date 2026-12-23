package com.eleventv.tv.ui.player

import androidx.media3.common.C
import androidx.media3.common.text.Cue
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.SubtitleParser
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 2.4.14 字幕时间轴偏移：纯函数平移与解析器包装。
 */
class SubtitleOffsetTest {

    @Test
    fun `零偏移不改动时间`() {
        val c = shiftCuesWithTiming(emptyList(), 1_000_000L, 2_000_000L, 0)
        assertEquals(1_000_000L, c.startTimeUs)
        assertEquals(2_000_000L, c.durationUs)
        assertEquals(3_000_000L, c.endTimeUs)
    }

    @Test
    fun `正偏移整体延后且时长不变`() {
        val c = shiftCuesWithTiming(emptyList(), 1_000_000L, 2_000_000L, 500)
        assertEquals(1_500_000L, c.startTimeUs)
        assertEquals(2_000_000L, c.durationUs)
        assertEquals(3_500_000L, c.endTimeUs)
    }

    @Test
    fun `负偏移提前且开始时间不早于零`() {
        // 1.0s 开始、持续 2s，提前 0.5s → 0.5s 开始、持续 2s
        val normal = shiftCuesWithTiming(emptyList(), 1_000_000L, 2_000_000L, -500)
        assertEquals(500_000L, normal.startTimeUs)
        assertEquals(2_000_000L, normal.durationUs)
        // 0.2s 开始、持续 1s，提前 0.5s → 裁到 0s 开始，结束仍在 0.7s
        val clamped = shiftCuesWithTiming(emptyList(), 200_000L, 1_000_000L, -500)
        assertEquals(0L, clamped.startTimeUs)
        assertEquals(700_000L, clamped.durationUs)
        assertEquals(700_000L, clamped.endTimeUs)
        // 整体都被推到片头之前 → 时长归零而不是负数
        val gone = shiftCuesWithTiming(emptyList(), 100_000L, 200_000L, -500)
        assertEquals(0L, gone.startTimeUs)
        assertEquals(0L, gone.durationUs)
    }

    @Test
    fun `未知时间原样保留`() {
        val c = shiftCuesWithTiming(emptyList(), C.TIME_UNSET, 1_000_000L, 500)
        assertEquals(C.TIME_UNSET, c.startTimeUs)
        assertEquals(C.TIME_UNSET, c.endTimeUs)
        val d = shiftCuesWithTiming(emptyList(), 1_000_000L, C.TIME_UNSET, 500)
        assertEquals(1_500_000L, d.startTimeUs)
        assertEquals(C.TIME_UNSET, d.durationUs)
    }

    @Test
    fun `解析器包装按当前偏移平移输出`() {
        val provider = SubtitleOffsetProvider()
        provider.delayMs = 500
        val delegate = object : SubtitleParser {
            override fun parse(
                input: ByteArray,
                offset: Int,
                length: Int,
                outputOptions: SubtitleParser.OutputOptions,
                output: androidx.media3.common.util.Consumer<CuesWithTiming>,
            ) {
                output.accept(CuesWithTiming(emptyList<Cue>(), 1_000_000L, 2_000_000L))
            }

            override fun getCueReplacementBehavior(): Int = 1
        }
        val parser = OffsetSubtitleParser(delegate, provider)
        val out = mutableListOf<CuesWithTiming>()
        parser.parse(
            ByteArray(0),
            0,
            0,
            SubtitleParser.OutputOptions.allCues(),
        ) { out += it }
        assertEquals(1, out.size)
        assertEquals(1_500_000L, out.single().startTimeUs)
        assertEquals(2_000_000L, out.single().durationUs)

        // 改偏移后再解析立即生效（共享 provider）
        provider.delayMs = -200
        out.clear()
        parser.parse(ByteArray(0), 0, 0, SubtitleParser.OutputOptions.allCues()) { out += it }
        assertEquals(800_000L, out.single().startTimeUs)
    }

    @Test
    fun `偏移展示格式带符号一位小数`() {
        assertEquals("0.0", formatSubtitleDelay(0))
        assertEquals("+0.5", formatSubtitleDelay(500))
        assertEquals("-1.0", formatSubtitleDelay(-1000))
        assertEquals("+1.5", formatSubtitleDelay(1500))
    }
}
