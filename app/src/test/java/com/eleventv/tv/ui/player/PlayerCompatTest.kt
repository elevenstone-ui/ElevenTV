package com.eleventv.tv.ui.player

import com.eleventv.tv.data.model.Decoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * 播放器兼容性诊断的回归用例。
 *
 * 设备能力用快照构造，不依赖真机解码器——规则改动（比如把「仅软解」改成警告、
 * 或调整失败后切换解码方式的顺序）在 JVM 上立刻能发现。
 */
class PlayerCompatTest {

    private fun baseProfile(): DeviceProfile = DeviceProfile(
        codecs = listOf(
            CodecSupport(PlayerCompat.MIME_H264, hardware = true, software = true),
            CodecSupport(PlayerCompat.MIME_HEVC, hardware = true, software = true, main10 = true),
            CodecSupport(PlayerCompat.MIME_AV1, hardware = false, software = true),
            CodecSupport(PlayerCompat.MIME_VP9, hardware = true, software = true),
            CodecSupport(PlayerCompat.MIME_AAC, software = true),
            CodecSupport(PlayerCompat.MIME_AC3, hardware = true, software = true),
            CodecSupport(PlayerCompat.MIME_EAC3, hardware = true, software = true),
            CodecSupport(PlayerCompat.MIME_DTS, hardware = true, software = true),
            CodecSupport(PlayerCompat.MIME_FLAC, software = true),
            CodecSupport(PlayerCompat.MIME_OPUS, software = true),
        ),
        hdrTypes = setOf(HdrType.HDR10, HdrType.HLG),
    )

    private fun DeviceProfile.without(mime: String): DeviceProfile =
        copy(codecs = codecs.filterNot { it.mime == mime })

    private fun DeviceProfile.replace(support: CodecSupport): DeviceProfile =
        copy(codecs = codecs.map { if (it.mime == support.mime) support else it })

    private fun check(profile: DeviceProfile, decoder: Decoder, kind: CheckKind): Check =
        PlayerCompat.analyze(profile, decoder).first { it.kind == kind }

    @Test
    fun `典型电视在自动模式下硬解与 HDR 通过，仅软解的视频给出警告`() {
        val profile = baseProfile()
        assertEquals(
            Check(CheckKind.DECODER_SETTING, CheckLevel.OK, CheckDetail.SETTING_AUTO),
            check(profile, Decoder.Auto, CheckKind.DECODER_SETTING),
        )
        assertEquals(
            Check(CheckKind.VIDEO_H264, CheckLevel.OK, CheckDetail.HW_OK),
            check(profile, Decoder.Auto, CheckKind.VIDEO_H264),
        )
        assertEquals(
            Check(CheckKind.VIDEO_HEVC, CheckLevel.OK, CheckDetail.HW_OK),
            check(profile, Decoder.Auto, CheckKind.VIDEO_HEVC),
        )
        assertEquals(
            Check(CheckKind.VIDEO_AV1, CheckLevel.WARN, CheckDetail.SW_ONLY),
            check(profile, Decoder.Auto, CheckKind.VIDEO_AV1),
        )
        assertEquals(
            Check(CheckKind.HDR, CheckLevel.OK, CheckDetail.HDR_OK),
            check(profile, Decoder.Auto, CheckKind.HDR),
        )
    }

    @Test
    fun `完全缺少视频解码器时该项失败`() {
        val profile = baseProfile().without(PlayerCompat.MIME_HEVC)
        assertEquals(
            Check(CheckKind.VIDEO_HEVC, CheckLevel.FAIL, CheckDetail.MISSING),
            check(profile, Decoder.Auto, CheckKind.VIDEO_HEVC),
        )
    }

    @Test
    fun `音频只要有软件或硬件解码就算通过，缺失则失败`() {
        val profile = baseProfile()
        assertEquals(
            Check(CheckKind.AUDIO_AAC, CheckLevel.OK, CheckDetail.AUDIO_OK),
            check(profile, Decoder.Auto, CheckKind.AUDIO_AAC),
        )
        assertEquals(
            Check(CheckKind.AUDIO_DTS, CheckLevel.OK, CheckDetail.AUDIO_OK),
            check(profile, Decoder.Auto, CheckKind.AUDIO_DTS),
        )
        val noDts = profile.without(PlayerCompat.MIME_DTS)
        assertEquals(
            Check(CheckKind.AUDIO_DTS, CheckLevel.FAIL, CheckDetail.AUDIO_MISSING),
            check(noDts, Decoder.Auto, CheckKind.AUDIO_DTS),
        )
    }

    @Test
    fun `强制硬件解码但缺少硬件解码器时给出风险提示`() {
        val profile = baseProfile().replace(
            CodecSupport(PlayerCompat.MIME_HEVC, hardware = false, software = true, main10 = true),
        )
        assertEquals(
            Check(CheckKind.DECODER_SETTING, CheckLevel.WARN, CheckDetail.SETTING_HW_RISK),
            check(profile, Decoder.Hardware, CheckKind.DECODER_SETTING),
        )
    }

    @Test
    fun `强制硬件解码且常用格式都有硬解时通过`() {
        assertEquals(
            Check(CheckKind.DECODER_SETTING, CheckLevel.OK, CheckDetail.SETTING_HW_OK),
            check(baseProfile(), Decoder.Hardware, CheckKind.DECODER_SETTING),
        )
    }

    @Test
    fun `强制软件解码有软解时提示可能掉帧，完全没有软解时失败`() {
        assertEquals(
            Check(CheckKind.DECODER_SETTING, CheckLevel.WARN, CheckDetail.SETTING_SW_OK),
            check(baseProfile(), Decoder.Software, CheckKind.DECODER_SETTING),
        )
        val noSoftware = DeviceProfile(
            codecs = baseProfile().codecs.map { it.copy(software = false) },
            hdrTypes = setOf(HdrType.HDR10),
        )
        assertEquals(
            Check(CheckKind.DECODER_SETTING, CheckLevel.FAIL, CheckDetail.SETTING_SW_NONE),
            check(noSoftware, Decoder.Software, CheckKind.DECODER_SETTING),
        )
    }

    @Test
    fun `屏幕不支持 HDR 时给出提示`() {
        val profile = baseProfile().copy(hdrTypes = emptySet())
        assertEquals(
            Check(CheckKind.HDR, CheckLevel.WARN, CheckDetail.HDR_NO_DISPLAY),
            check(profile, Decoder.Auto, CheckKind.HDR),
        )
    }

    @Test
    fun `屏幕支持 HDR 但没有 10 位解码器时给出提示`() {
        val profile = DeviceProfile(
            codecs = baseProfile().codecs.map { it.copy(main10 = false) },
            hdrTypes = setOf(HdrType.HDR10),
        )
        assertEquals(
            Check(CheckKind.HDR, CheckLevel.WARN, CheckDetail.HDR_NO_DECODER),
            check(profile, Decoder.Auto, CheckKind.HDR),
        )
    }

    @Test
    fun `杜比视界解码器和屏幕都支持时通过`() {
        val profile = baseProfile().let {
            it.copy(
                codecs = it.codecs + CodecSupport(PlayerCompat.MIME_DOLBY_VISION, hardware = true),
                hdrTypes = it.hdrTypes + HdrType.DOLBY_VISION,
            )
        }
        assertEquals(
            Check(CheckKind.DOLBY_VISION, CheckLevel.OK, CheckDetail.DV_OK),
            check(profile, Decoder.Auto, CheckKind.DOLBY_VISION),
        )
    }

    @Test
    fun `杜比视界缺少解码器时提示可能无法播放或偏色`() {
        assertEquals(
            Check(CheckKind.DOLBY_VISION, CheckLevel.WARN, CheckDetail.DV_NO_DECODER),
            check(baseProfile(), Decoder.Auto, CheckKind.DOLBY_VISION),
        )
    }

    @Test
    fun `有杜比视界解码器但屏幕不支持时提示会转成普通画面`() {
        val profile = baseProfile().let {
            it.copy(codecs = it.codecs + CodecSupport(PlayerCompat.MIME_DOLBY_VISION, hardware = true))
        }
        assertEquals(
            Check(CheckKind.DOLBY_VISION, CheckLevel.WARN, CheckDetail.DV_NO_DISPLAY),
            check(profile, Decoder.Auto, CheckKind.DOLBY_VISION),
        )
    }

    @Test
    fun `解码失败后切换解码方式的顺序`() {
        assertEquals(Decoder.Software, PlayerCompat.nextDecoderOnFailure(Decoder.Auto))
        assertEquals(Decoder.Software, PlayerCompat.nextDecoderOnFailure(Decoder.Hardware))
        assertEquals(Decoder.Hardware, PlayerCompat.nextDecoderOnFailure(Decoder.Software))
        for (d in Decoder.entries) {
            assertNotEquals(d, PlayerCompat.nextDecoderOnFailure(d))
        }
    }
}
