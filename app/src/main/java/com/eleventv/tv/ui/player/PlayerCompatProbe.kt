package com.eleventv.tv.ui.player

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.view.Display

/**
 * 采集本机解码能力，供 [PlayerCompat.analyze] 使用。
 *
 * 用 `MediaCodecList(REGULAR_CODECS)` 枚举系统里所有解码器：
 * - API 29+ 用 `isHardwareAccelerated` 精确区分硬解 / 软解；
 * - API 29 之前拿不到该字段，按名字推断（`OMX.google.` / `c2.android.` 这类是软解）；
 * - 10 位能力看各解码器的 profile 档位（HEVC / VP9 / AV1 的 Main10 系列）。
 *
 * 屏幕 HDR 能力来自 Display 的 `hdrCapabilities`；拿不到就当不支持，诊断里会给出提示。
 */
object PlayerCompatProbe {

    private val MIMES = listOf(
        PlayerCompat.MIME_H264,
        PlayerCompat.MIME_HEVC,
        PlayerCompat.MIME_AV1,
        PlayerCompat.MIME_VP9,
        PlayerCompat.MIME_DOLBY_VISION,
        PlayerCompat.MIME_AAC,
        PlayerCompat.MIME_AC3,
        PlayerCompat.MIME_EAC3,
        PlayerCompat.MIME_DTS,
        PlayerCompat.MIME_FLAC,
        PlayerCompat.MIME_OPUS,
    )

    private val TEN_BIT_PROFILES = setOf(
        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10,
        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus,
        MediaCodecInfo.CodecProfileLevel.VP9Profile2,
        MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR,
        MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR10Plus,
        MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10,
        MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10,
        MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10Plus,
    )

    /** 进程内缓存：设备解码能力不会在运行期间变化，详情页/诊断页重复调用不必反复枚举 */
    @Volatile
    private var cached: DeviceProfile? = null

    /** 带缓存的能力快照。首次调用会枚举一次解码器，之后直接返回。 */
    fun probeCached(context: Context): DeviceProfile =
        cached ?: synchronized(this) {
            cached ?: probe(context).also { cached = it }
        }

    fun probe(context: Context): DeviceProfile {
        val infos = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { !it.isEncoder }
        }.getOrDefault(emptyList())
        val codecs = MIMES.map { mime -> scan(mime, infos) }
        return DeviceProfile(
            codecs = codecs,
            hdrTypes = hdrTypes(context),
            sdkInt = Build.VERSION.SDK_INT,
        )
    }

    private fun scan(mime: String, infos: List<MediaCodecInfo>): CodecSupport {
        var hardware = false
        var software = false
        var main10 = false
        for (info in infos) {
            if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
            if (isHardware(info)) hardware = true else software = true
            if (!main10 && supportsTenBit(info, mime)) main10 = true
        }
        return CodecSupport(mime = mime, hardware = hardware, software = software, main10 = main10)
    }

    private fun isHardware(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return info.isHardwareAccelerated
        val name = info.name.lowercase()
        val software = name.startsWith("omx.google.") ||
            name.startsWith("c2.android.") ||
            name.contains(".sw.")
        return !software
    }

    private fun supportsTenBit(info: MediaCodecInfo, mime: String): Boolean = runCatching {
        val caps = info.getCapabilitiesForType(mime)
        caps.profileLevels.any { it.profile in TEN_BIT_PROFILES }
    }.getOrDefault(false)

    private fun hdrTypes(context: Context): Set<HdrType> {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            ?: return emptySet()
        val display = dm.displays.firstOrNull() ?: return emptySet()
        val supported = runCatching { display.hdrCapabilities?.supportedHdrTypes }.getOrNull()
            ?: return emptySet()
        val out = mutableSetOf<HdrType>()
        for (type in supported) {
            when (type) {
                Display.HdrCapabilities.HDR_TYPE_HDR10 -> out += HdrType.HDR10
                Display.HdrCapabilities.HDR_TYPE_HLG -> out += HdrType.HLG
                Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> out += HdrType.DOLBY_VISION
                Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> out += HdrType.HDR10_PLUS
            }
        }
        return out
    }
}
