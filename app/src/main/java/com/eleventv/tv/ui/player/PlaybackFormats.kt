package com.eleventv.tv.ui.player

import com.eleventv.tv.data.scan.FilenameParser
import java.util.Locale

/**
 * 播放格式兼容性矩阵与判定（纯逻辑，不碰 Android / 播放器实例）。
 *
 * ## 这一层解决什么
 *
 * 「这个片源在我这台电视上能不能播」原先散落在好几处：扫描只认扩展名，播放器
 * 碰壁后报「解码失败」，用户不知道该怪封装、编码还是音轨。这里把三件事收成一份：
 * 1. **格式清单**：哪些封装、编码、字幕格式是播放器认识的（单一真相，扫描/字幕匹配都对齐它）；
 * 2. **文件名识别**：从文件名提取容器、视频编码、音频编码、动态范围、画质；
 * 3. **兼容性判定**：结合设备能力快照（[DeviceProfile]）逐项给出 通过 / 有风险 / 不可用。
 *
 * 测试体系见 `PlaybackFormatsTest`（矩阵用例）、[FormatSelfTest]（应用内自检）与
 * `tools/make_format_samples.py`（生成真机试播样本）。
 */

/** 封装格式支持程度。 */
enum class ContainerSupport {
    /** 播放器原生支持 */
    FULL,

    /** 播放器能读这种封装，但里面的老编码经常缺解码器 */
    PARTIAL,

    /** 播放器不支持这种封装 */
    UNSUPPORTED,
}

/** 从文件名能认出的视频编码。 */
enum class VideoCodec(val label: String) {
    H264("H.264"),
    H265("H.265"),
    AV1("AV1"),
    VP9("VP9"),

    /** 老式 MPEG-4 Part 2（XviD / DivX），现代电视多无硬解 */
    MPEG4("MPEG-4"),

    /** DVD 时代的 MPEG-2 */
    MPEG2("MPEG-2"),
    VC1("VC-1"),
    REALVIDEO("RealVideo"),
}

/** 从文件名能认出的音频编码。 */
enum class AudioCodec(val label: String) {
    AAC("AAC"),
    AC3("AC-3"),
    EAC3("E-AC-3"),
    DTS("DTS"),
    TRUEHD("TrueHD"),
    FLAC("FLAC"),
    OPUS("Opus"),
    MP3("MP3"),
}

enum class FormatDimension { CONTAINER, VIDEO, AUDIO, DYNAMIC_RANGE }

enum class FormatVerdict { OK, WARN, FAIL }

/** 判定说明。UI 层按当前界面语言映射成文案。 */
enum class FormatDetail {
    CONTAINER_FULL,
    CONTAINER_PARTIAL,
    CONTAINER_UNSUPPORTED,
    CONTAINER_UNKNOWN,

    VIDEO_HW,
    VIDEO_SW,
    VIDEO_MISSING,
    VIDEO_LEGACY,

    AUDIO_OK,
    AUDIO_MISSING,
    AUDIO_DEVICE_DEPENDENT,

    HDR_OK,
    HDR_NO_DISPLAY,
    HDR_NO_DECODER,
    HDR10PLUS_NO_DISPLAY,
    DV_NO_DECODER,
    DV_NO_DISPLAY,
}

/** 一条格式判定。 */
data class FormatCheck(
    val dimension: FormatDimension,
    val verdict: FormatVerdict,
    val detail: FormatDetail,
    /** 被判定对象的短名：容器扩展名、编码名等，语言无关 */
    val subject: String? = null,
)

/** 从文件名解析出的格式标签。 */
data class FormatTag(
    val container: String,
    val videoCodec: VideoCodec?,
    val audioCodecs: Set<AudioCodec>,
    val dynamicRange: String?,
    val quality: String?,
)

/** 一次格式兼容性评估的结果。 */
data class FormatReport(
    val tag: FormatTag,
    val checks: List<FormatCheck>,
    val overall: FormatVerdict,
)

object PlaybackFormats {

    /**
     * 封装格式支持表。覆盖 [FilenameParser.VIDEO_EXTENSIONS] 全部扩展名。
     *
     * 依据 Media3/ExoPlayer 内置的解封装器：
     * - 有专用 extractor 且成熟：mkv / mp4 / m4v / mov / ts / m2ts / webm / mpg / mpeg；
     * - 有 extractor 但容错一般、老编码多：avi / flv / divx；
     * - 完全没有 extractor：wmv（ASF）、rm/rmvb（RealMedia）、iso（光盘镜像）。
     */
    private val CONTAINER_SUPPORT: Map<String, ContainerSupport> = mapOf(
        "mkv" to ContainerSupport.FULL,
        "mp4" to ContainerSupport.FULL,
        "m4v" to ContainerSupport.FULL,
        "mov" to ContainerSupport.FULL,
        "ts" to ContainerSupport.FULL,
        "m2ts" to ContainerSupport.FULL,
        "webm" to ContainerSupport.FULL,
        "mpg" to ContainerSupport.FULL,
        "mpeg" to ContainerSupport.FULL,
        "avi" to ContainerSupport.PARTIAL,
        "flv" to ContainerSupport.PARTIAL,
        "divx" to ContainerSupport.PARTIAL,
        "wmv" to ContainerSupport.UNSUPPORTED,
        "rmvb" to ContainerSupport.UNSUPPORTED,
        "rm" to ContainerSupport.UNSUPPORTED,
        "iso" to ContainerSupport.UNSUPPORTED,
    )

    /** 外挂字幕扩展名 → Media3 MIME。扫描与字幕匹配共用这一份。 */
    val SUBTITLE_MIMES: Map<String, String> = mapOf(
        "srt" to "application/x-subrip",
        "ass" to "text/x-ssa",
        "ssa" to "text/x-ssa",
        "vtt" to "text/vtt",
        "ttml" to "application/ttml+xml",
        "dfxp" to "application/ttml+xml",
    )

    private val V_LEGACY_REAL = Regex("""(?i)\b(rv\d{2}|realvideo|real[ ._-]?video)\b""")
    private val V_VC1 = Regex("""(?i)\b(vc-?1|wmv3)\b""")
    private val V_MPEG2 = Regex("""(?i)\b(mpeg-?2|mpeg2video)\b""")
    private val V_MPEG4 = Regex("""(?i)\b(xvid|divx|mpeg-?4|mp4v)\b""")

    /** 音频编码正则。按「更具体优先」排：E-AC-3 先于 AC-3，TrueHD 先于 DTS。 */
    private val AUDIO_PATTERNS: List<Pair<AudioCodec, Regex>> = listOf(
        AudioCodec.TRUEHD to Regex("""(?i)\b(truehd|dolby[ ._-]?truehd)\b"""),
        AudioCodec.EAC3 to Regex("""(?i)\b(e-?ac-?3|eac3|ddp(?:\d+(?:\.\d+)?)?|dd\+)\b"""),
        // 负向回顾避免把「E-AC-3」里的「AC-3」也认成 AC-3
        AudioCodec.AC3 to Regex("""(?i)(?<![a-z]-)\b(ac-?3|dd5[ .]?1|dd)\b"""),
        AudioCodec.DTS to Regex("""(?i)\b(dts(?:-?hd)?(?:[ ._-]?ma)?|dts[ .:]?x)\b"""),
        AudioCodec.AAC to Regex("""(?i)\baac(?:[ ._-]?\d(?:\.\d)?)?\b"""),
        AudioCodec.FLAC to Regex("""(?i)\bflac\b"""),
        AudioCodec.OPUS to Regex("""(?i)\bopus\b"""),
        AudioCodec.MP3 to Regex("""(?i)\bmp3\b"""),
    )

    fun containerSupport(ext: String): ContainerSupport? =
        CONTAINER_SUPPORT[ext.lowercase(Locale.ROOT)]

    fun subtitleMime(ext: String): String? =
        SUBTITLE_MIMES[ext.lowercase(Locale.ROOT)]

    fun subtitleSupported(ext: String): Boolean = subtitleMime(ext) != null

    /** 从文件名提取视频编码：先认 H.264/H.265/AV1/VP9（与扫描共用），再认老编码。 */
    fun videoCodecOf(fileName: String): VideoCodec? {
        when (FilenameParser.codecOf(fileName)) {
            "H.265" -> return VideoCodec.H265
            "H.264" -> return VideoCodec.H264
            "AV1" -> return VideoCodec.AV1
            "VP9" -> return VideoCodec.VP9
        }
        val base = fileName.substringBeforeLast('.', fileName)
        return when {
            V_LEGACY_REAL.containsMatchIn(base) -> VideoCodec.REALVIDEO
            V_VC1.containsMatchIn(base) -> VideoCodec.VC1
            V_MPEG2.containsMatchIn(base) -> VideoCodec.MPEG2
            V_MPEG4.containsMatchIn(base) -> VideoCodec.MPEG4
            else -> null
        }
    }

    /** 从文件名提取音频编码集合（可能同时写多条，如「DTS-HD MA」只算 DTS）。 */
    fun audioCodecsOf(fileName: String): Set<AudioCodec> {
        val base = fileName.substringBeforeLast('.', fileName)
        val out = linkedSetOf<AudioCodec>()
        for ((codec, regex) in AUDIO_PATTERNS) {
            if (regex.containsMatchIn(base)) out += codec
        }
        return out
    }

    /** 从文件名解析完整格式标签。 */
    fun parse(fileName: String): FormatTag {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return FormatTag(
            container = ext,
            videoCodec = videoCodecOf(fileName),
            audioCodecs = audioCodecsOf(fileName),
            dynamicRange = FilenameParser.dynamicRangeOf(fileName),
            quality = FilenameParser.qualityOf(fileName),
        )
    }

    /**
     * 结合设备能力逐项判定一个片源。
     *
     * 没有出现在文件名里的信息（没写编码、没写音轨、没写 HDR）不硬猜，也不出对应判定项——
     * 宁可少说一句，也不报一个错的「不支持」。
     */
    fun assess(fileName: String, profile: DeviceProfile): FormatReport {
        val tag = parse(fileName)
        val checks = mutableListOf<FormatCheck>()
        checks += containerCheck(tag.container)
        tag.videoCodec?.let { checks += videoCheck(it, profile) }
        for (audio in tag.audioCodecs) checks += audioCheck(audio, profile)
        tag.dynamicRange?.let { checks += dynamicRangeCheck(it, profile) }
        val overall = when {
            checks.any { it.verdict == FormatVerdict.FAIL } -> FormatVerdict.FAIL
            checks.any { it.verdict == FormatVerdict.WARN } -> FormatVerdict.WARN
            else -> FormatVerdict.OK
        }
        return FormatReport(tag, checks, overall)
    }

    private fun containerCheck(ext: String): FormatCheck = when (containerSupport(ext)) {
        ContainerSupport.FULL -> FormatCheck(
            FormatDimension.CONTAINER, FormatVerdict.OK, FormatDetail.CONTAINER_FULL, ext,
        )

        ContainerSupport.PARTIAL -> FormatCheck(
            FormatDimension.CONTAINER, FormatVerdict.WARN, FormatDetail.CONTAINER_PARTIAL, ext,
        )

        ContainerSupport.UNSUPPORTED -> FormatCheck(
            FormatDimension.CONTAINER, FormatVerdict.FAIL, FormatDetail.CONTAINER_UNSUPPORTED, ext,
        )

        null -> FormatCheck(
            FormatDimension.CONTAINER, FormatVerdict.WARN, FormatDetail.CONTAINER_UNKNOWN, ext.ifBlank { null },
        )
    }

    private fun videoCheck(codec: VideoCodec, profile: DeviceProfile): FormatCheck {
        val mime = when (codec) {
            VideoCodec.H264 -> PlayerCompat.MIME_H264
            VideoCodec.H265 -> PlayerCompat.MIME_HEVC
            VideoCodec.AV1 -> PlayerCompat.MIME_AV1
            VideoCodec.VP9 -> PlayerCompat.MIME_VP9
            else -> return FormatCheck(
                FormatDimension.VIDEO, FormatVerdict.WARN, FormatDetail.VIDEO_LEGACY, codec.label,
            )
        }
        val support = profile.codecs.firstOrNull { it.mime.equals(mime, ignoreCase = true) }
        val hw = support?.hardware == true
        val sw = support?.software == true
        return when {
            hw -> FormatCheck(FormatDimension.VIDEO, FormatVerdict.OK, FormatDetail.VIDEO_HW, codec.label)
            sw -> FormatCheck(FormatDimension.VIDEO, FormatVerdict.WARN, FormatDetail.VIDEO_SW, codec.label)
            else -> FormatCheck(FormatDimension.VIDEO, FormatVerdict.FAIL, FormatDetail.VIDEO_MISSING, codec.label)
        }
    }

    private fun audioCheck(codec: AudioCodec, profile: DeviceProfile): FormatCheck {
        val mime = when (codec) {
            AudioCodec.AAC -> PlayerCompat.MIME_AAC
            AudioCodec.AC3 -> PlayerCompat.MIME_AC3
            AudioCodec.EAC3 -> PlayerCompat.MIME_EAC3
            AudioCodec.DTS -> PlayerCompat.MIME_DTS
            AudioCodec.FLAC -> PlayerCompat.MIME_FLAC
            AudioCodec.OPUS -> PlayerCompat.MIME_OPUS
            // TrueHD 走设备/功放直通，设备快照里不单独探测；MP3 是 Android 必备软解
            AudioCodec.TRUEHD -> return FormatCheck(
                FormatDimension.AUDIO, FormatVerdict.WARN, FormatDetail.AUDIO_DEVICE_DEPENDENT, codec.label,
            )

            AudioCodec.MP3 -> return FormatCheck(
                FormatDimension.AUDIO, FormatVerdict.OK, FormatDetail.AUDIO_OK, codec.label,
            )
        }
        val support = profile.codecs.firstOrNull { it.mime.equals(mime, ignoreCase = true) }
        val ok = support != null && (support.hardware || support.software)
        return FormatCheck(
            FormatDimension.AUDIO,
            if (ok) FormatVerdict.OK else FormatVerdict.WARN,
            if (ok) FormatDetail.AUDIO_OK else FormatDetail.AUDIO_MISSING,
            codec.label,
        )
    }

    private fun dynamicRangeCheck(range: String, profile: DeviceProfile): FormatCheck {
        val hasTenBit = profile.codecs.any { it.main10 }
        val hdr = profile.hdrTypes
        return when (range) {
            "DV" -> {
                val dv = profile.codecs.firstOrNull {
                    it.mime.equals(PlayerCompat.MIME_DOLBY_VISION, ignoreCase = true)
                }
                val hasDecoder = dv != null && (dv.hardware || dv.software)
                when {
                    !hasDecoder -> FormatCheck(
                        FormatDimension.DYNAMIC_RANGE, FormatVerdict.WARN, FormatDetail.DV_NO_DECODER, range,
                    )

                    HdrType.DOLBY_VISION !in hdr -> FormatCheck(
                        FormatDimension.DYNAMIC_RANGE, FormatVerdict.WARN, FormatDetail.DV_NO_DISPLAY, range,
                    )

                    else -> FormatCheck(
                        FormatDimension.DYNAMIC_RANGE, FormatVerdict.OK, FormatDetail.HDR_OK, range,
                    )
                }
            }

            "HDR10+" -> when {
                !hasTenBit -> FormatCheck(
                    FormatDimension.DYNAMIC_RANGE, FormatVerdict.WARN, FormatDetail.HDR_NO_DECODER, range,
                )

                HdrType.HDR10_PLUS !in hdr -> FormatCheck(
                    FormatDimension.DYNAMIC_RANGE, FormatVerdict.WARN, FormatDetail.HDR10PLUS_NO_DISPLAY, range,
                )

                else -> FormatCheck(
                    FormatDimension.DYNAMIC_RANGE, FormatVerdict.OK, FormatDetail.HDR_OK, range,
                )
            }

            "HDR10" -> when {
                !hasTenBit -> FormatCheck(
                    FormatDimension.DYNAMIC_RANGE, FormatVerdict.WARN, FormatDetail.HDR_NO_DECODER, range,
                )

                HdrType.HDR10 !in hdr -> FormatCheck(
                    FormatDimension.DYNAMIC_RANGE, FormatVerdict.WARN, FormatDetail.HDR_NO_DISPLAY, range,
                )

                else -> FormatCheck(
                    FormatDimension.DYNAMIC_RANGE, FormatVerdict.OK, FormatDetail.HDR_OK, range,
                )
            }

            // 泛化 HDR / HLG：屏幕支持 HDR10 或 HLG 任一即可
            else -> when {
                !hasTenBit -> FormatCheck(
                    FormatDimension.DYNAMIC_RANGE, FormatVerdict.WARN, FormatDetail.HDR_NO_DECODER, range,
                )

                HdrType.HDR10 !in hdr && HdrType.HLG !in hdr -> FormatCheck(
                    FormatDimension.DYNAMIC_RANGE, FormatVerdict.WARN, FormatDetail.HDR_NO_DISPLAY, range,
                )

                else -> FormatCheck(
                    FormatDimension.DYNAMIC_RANGE, FormatVerdict.OK, FormatDetail.HDR_OK, range,
                )
            }
        }
    }
}
