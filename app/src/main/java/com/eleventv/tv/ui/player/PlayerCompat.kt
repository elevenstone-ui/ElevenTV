package com.eleventv.tv.ui.player

import com.eleventv.tv.data.model.Decoder

/**
 * 播放器兼容性诊断的纯逻辑：不碰 Android、不碰 ExoPlayer。
 *
 * 设备实际支持哪些解码器由 [PlayerCompatProbe] 采集，这里只做「能力快照 + 当前设置
 * → 逐项结论」的推导，以及解码失败后该换哪种解码方式。这样规则能在 JVM 单测里钉住，
 * 不用每换一台电视就靠肉眼试。
 */

/** 诊断项的名称。文案映射在 UI 层（[com.eleventv.tv.ui.screens.settings]）。 */
enum class CheckKind {
    DECODER_SETTING,
    VIDEO_H264,
    VIDEO_HEVC,
    VIDEO_AV1,
    VIDEO_VP9,
    AUDIO_AAC,
    AUDIO_AC3,
    AUDIO_EAC3,
    AUDIO_DTS,
    AUDIO_FLAC,
    AUDIO_OPUS,
    HDR,
    DOLBY_VISION,
}

/** 结论等级：通过 / 有风险 / 不可用。UI 用 ✓ / ! / ✗ 标出。 */
enum class CheckLevel { OK, WARN, FAIL }

/** 结论说明。UI 层按当前界面语言映射成文案。 */
enum class CheckDetail {
    SETTING_AUTO,
    SETTING_HW_OK,
    SETTING_HW_RISK,
    SETTING_SW_OK,
    SETTING_SW_NONE,
    HW_OK,
    SW_ONLY,
    MISSING,
    AUDIO_OK,
    AUDIO_MISSING,
    HDR_OK,
    HDR_NO_DISPLAY,
    HDR_NO_DECODER,
    DV_OK,
    DV_NO_DECODER,
    DV_NO_DISPLAY,
}

/** 一条诊断结论。 */
data class Check(
    val kind: CheckKind,
    val level: CheckLevel,
    val detail: CheckDetail,
)

/** 屏幕支持的 HDR 类型。 */
enum class HdrType { HDR10, HDR10_PLUS, HLG, DOLBY_VISION }

/**
 * 某种 MIME 的解码能力。
 *
 * [hardware] / [software] 分别代表本机是否有硬件 / 软件解码器；[main10] 表示是否有
 * 支持 10 位（HDR10 / 杜比视界常见）档位的解码器。
 */
data class CodecSupport(
    val mime: String,
    val hardware: Boolean = false,
    val software: Boolean = false,
    val main10: Boolean = false,
)

/**
 * 设备能力快照。
 *
 * [sdkInt] 只用于记录（API 29 以前硬/软解码无法精确区分，由采集层按名字推断），
 * 分析规则本身不依赖它。
 */
data class DeviceProfile(
    val codecs: List<CodecSupport>,
    val hdrTypes: Set<HdrType>,
    val sdkInt: Int = 30,
)

object PlayerCompat {

    const val MIME_H264 = "video/avc"
    const val MIME_HEVC = "video/hevc"
    const val MIME_AV1 = "video/av01"
    const val MIME_VP9 = "video/vp09"
    const val MIME_DOLBY_VISION = "video/dolby-vision"

    const val MIME_AAC = "audio/mp4a-latm"
    const val MIME_AC3 = "audio/ac3"
    const val MIME_EAC3 = "audio/eac3"
    const val MIME_DTS = "audio/vnd.dts"
    const val MIME_FLAC = "audio/flac"
    const val MIME_OPUS = "audio/opus"

    private val videoChecks = listOf(
        CheckKind.VIDEO_H264 to MIME_H264,
        CheckKind.VIDEO_HEVC to MIME_HEVC,
        CheckKind.VIDEO_AV1 to MIME_AV1,
        CheckKind.VIDEO_VP9 to MIME_VP9,
    )

    private val audioChecks = listOf(
        CheckKind.AUDIO_AAC to MIME_AAC,
        CheckKind.AUDIO_AC3 to MIME_AC3,
        CheckKind.AUDIO_EAC3 to MIME_EAC3,
        CheckKind.AUDIO_DTS to MIME_DTS,
        CheckKind.AUDIO_FLAC to MIME_FLAC,
        CheckKind.AUDIO_OPUS to MIME_OPUS,
    )

    /**
     * 逐项分析。
     *
     * 视频项区分硬件 / 软件：只有软解算「有风险」（高码率 4K 可能掉帧），完全没有解码器
     * 才算「不可用」。音频项只要有任一解码器就算通过——系统音频解码器大多本来就是软件实现，
     * 拿硬解去要求它会把正常设备也标成警告。
     */
    fun analyze(profile: DeviceProfile, decoder: Decoder): List<Check> {
        val out = mutableListOf<Check>()
        out += settingCheck(profile, decoder)

        for ((kind, mime) in videoChecks) {
            val c = profile.find(mime)
            val hw = c?.hardware == true
            val sw = c?.software == true
            out += when {
                hw -> Check(kind, CheckLevel.OK, CheckDetail.HW_OK)
                sw -> Check(kind, CheckLevel.WARN, CheckDetail.SW_ONLY)
                else -> Check(kind, CheckLevel.FAIL, CheckDetail.MISSING)
            }
        }

        for ((kind, mime) in audioChecks) {
            val c = profile.find(mime)
            val ok = c != null && (c.hardware || c.software)
            out += Check(
                kind,
                if (ok) CheckLevel.OK else CheckLevel.FAIL,
                if (ok) CheckDetail.AUDIO_OK else CheckDetail.AUDIO_MISSING,
            )
        }

        out += hdrCheck(profile)
        out += dolbyVisionCheck(profile)
        return out
    }

    /**
     * 解码失败后换一种解码方式再试。
     *
     * - 自动失败：多半是硬件解码器不兼容，改试软件解码；
     * - 强制硬件失败：同样改试软件解码；
     * - 强制软件失败：改试硬件解码（软件解码器可能缺某种格式的支持）。
     *
     * 永远返回与当前不同的值，保证错误页按钮按一次就有变化。
     */
    fun nextDecoderOnFailure(current: Decoder): Decoder = when (current) {
        Decoder.Auto -> Decoder.Software
        Decoder.Hardware -> Decoder.Software
        Decoder.Software -> Decoder.Hardware
    }

    private fun DeviceProfile.find(mime: String): CodecSupport? =
        codecs.firstOrNull { it.mime.equals(mime, ignoreCase = true) }

    private fun settingCheck(profile: DeviceProfile, decoder: Decoder): Check {
        val detail: CheckDetail
        val level: CheckLevel
        when (decoder) {
            Decoder.Auto -> {
                level = CheckLevel.OK
                detail = CheckDetail.SETTING_AUTO
            }

            Decoder.Hardware -> {
                // 常用格式（H.264 / H.265）缺硬件解码时，强制硬解几乎必出问题
                val commonOk = profile.find(MIME_H264)?.hardware == true &&
                    profile.find(MIME_HEVC)?.hardware == true
                level = if (commonOk) CheckLevel.OK else CheckLevel.WARN
                detail = if (commonOk) CheckDetail.SETTING_HW_OK else CheckDetail.SETTING_HW_RISK
            }

            Decoder.Software -> {
                val anySoftware = videoChecks.any { (_, mime) ->
                    profile.find(mime)?.software == true
                }
                level = if (anySoftware) CheckLevel.WARN else CheckLevel.FAIL
                detail = if (anySoftware) CheckDetail.SETTING_SW_OK else CheckDetail.SETTING_SW_NONE
            }
        }
        return Check(CheckKind.DECODER_SETTING, level, detail)
    }

    private fun hdrCheck(profile: DeviceProfile): Check {
        val displayHdr = HdrType.HDR10 in profile.hdrTypes
        val hasTenBit = profile.codecs.any { it.main10 }
        return when {
            displayHdr && hasTenBit -> Check(CheckKind.HDR, CheckLevel.OK, CheckDetail.HDR_OK)
            displayHdr -> Check(CheckKind.HDR, CheckLevel.WARN, CheckDetail.HDR_NO_DECODER)
            else -> Check(CheckKind.HDR, CheckLevel.WARN, CheckDetail.HDR_NO_DISPLAY)
        }
    }

    private fun dolbyVisionCheck(profile: DeviceProfile): Check {
        val c = profile.find(MIME_DOLBY_VISION)
        val hasDecoder = c != null && (c.hardware || c.software)
        val hasDisplay = HdrType.DOLBY_VISION in profile.hdrTypes
        return when {
            !hasDecoder -> Check(CheckKind.DOLBY_VISION, CheckLevel.WARN, CheckDetail.DV_NO_DECODER)
            !hasDisplay -> Check(CheckKind.DOLBY_VISION, CheckLevel.WARN, CheckDetail.DV_NO_DISPLAY)
            else -> Check(CheckKind.DOLBY_VISION, CheckLevel.OK, CheckDetail.DV_OK)
        }
    }
}
