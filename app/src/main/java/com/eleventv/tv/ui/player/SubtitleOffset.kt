package com.eleventv.tv.ui.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.text.Cue
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import java.util.Locale
import androidx.media3.common.util.Consumer

/**
 * 2.4.14：字幕时间轴偏移的共享状态。
 *
 * 解析器每次解析字幕时读取当前偏移（毫秒，正数 = 字幕延后出现）。
 * 调偏移时 [PlayerState] 更新这里并 seek 到当前位置，让文本渲染器 flush 后
 * 按新偏移重新解析；不用重建播放器，也不会黑屏。
 */
internal class SubtitleOffsetProvider {
    @Volatile
    var delayMs: Int = 0
}

/**
 * 纯函数：把一组带时间的字幕整体平移 [delayMs] 毫秒。
 *
 * - 开始时间不早于 0（负偏移把开头字幕推到片头之前时裁到 0）；
 * - 结束时间同样平移，时长为负时归零；
 * - `C.TIME_UNSET` 表示时间未知，原样保留，不参与加减。
 */
internal fun shiftCuesWithTiming(
    cues: List<Cue>,
    startTimeUs: Long,
    durationUs: Long,
    delayMs: Int,
): CuesWithTiming {
    val shiftUs = delayMs * 1000L
    if (shiftUs == 0L || startTimeUs == C.TIME_UNSET) {
        return CuesWithTiming(cues, startTimeUs, durationUs)
    }
    val rawStart = startTimeUs + shiftUs
    val newStart = rawStart.coerceAtLeast(0L)
    val newDuration = if (durationUs == C.TIME_UNSET) {
        C.TIME_UNSET
    } else {
        val rawEnd = startTimeUs + durationUs + shiftUs
        (rawEnd - newStart).coerceAtLeast(0L)
    }
    return CuesWithTiming(cues, newStart, newDuration)
}

/** 把毫秒偏移格式化成带符号的秒数（如 `+0.5` / `-1.0` / `0.0`），供面板展示。 */
internal fun formatSubtitleDelay(delayMs: Int): String {
    if (delayMs == 0) return "0.0"
    val sign = if (delayMs > 0) "+" else "-"
    val abs = kotlin.math.abs(delayMs)
    return String.format(Locale.US, "%s%.1f", sign, abs / 1000f)
}

/**
 * 包装 Media3 的默认字幕解析器工厂：解析出的每一组字幕时间整体加上当前偏移。
 *
 * 同时覆盖外挂字幕文件（SubtitleConfiguration 经 ExtractorsFactory 解析）与
 * 封装内文本字幕轨（SubtitleTranscodingExtractor 走同一工厂）。
 */
internal class OffsetSubtitleParserFactory(
    private val offsetProvider: SubtitleOffsetProvider,
    private val delegate: SubtitleParser.Factory = DefaultSubtitleParserFactory(),
) : SubtitleParser.Factory {

    override fun supportsFormat(format: Format): Boolean = delegate.supportsFormat(format)

    override fun getCueReplacementBehavior(format: Format): Int =
        delegate.getCueReplacementBehavior(format)

    override fun create(format: Format): SubtitleParser =
        OffsetSubtitleParser(delegate.create(format), offsetProvider)
}

internal class OffsetSubtitleParser(
    private val delegate: SubtitleParser,
    private val offsetProvider: SubtitleOffsetProvider,
) : SubtitleParser {

    override fun parse(
        input: ByteArray,
        offset: Int,
        length: Int,
        outputOptions: SubtitleParser.OutputOptions,
        output: Consumer<CuesWithTiming>,
    ) {
        val delayMs = offsetProvider.delayMs
        delegate.parse(input, offset, length, outputOptions) { cues ->
            output.accept(
                shiftCuesWithTiming(cues.cues, cues.startTimeUs, cues.durationUs, delayMs),
            )
        }
    }

    override fun getCueReplacementBehavior(): Int = delegate.cueReplacementBehavior

    override fun reset() = delegate.reset()
}
