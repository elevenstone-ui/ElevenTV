package com.eleventv.tv.ui.player

import com.eleventv.tv.data.scan.FilenameParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 播放格式兼容性矩阵的回归用例。
 *
 * 覆盖三件事：
 * 1. 格式清单完整：扫描支持的扩展名、字幕扩展名都在矩阵里有明确归属；
 * 2. 文件名识别：容器 / 视频编码 / 音频编码 / 动态范围 / 画质；
 * 3. 设备能力判定：结合快照给出 通过 / 有风险 / 不可用。
 */
class PlaybackFormatsTest {

    private fun profile(
        codecs: List<CodecSupport> = defaultCodecs(),
        hdrTypes: Set<HdrType> = setOf(HdrType.HDR10, HdrType.HLG),
    ) = DeviceProfile(codecs = codecs, hdrTypes = hdrTypes)

    private fun defaultCodecs(): List<CodecSupport> = listOf(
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
    )

    private fun FormatReport.check(dimension: FormatDimension, subject: String? = null): FormatCheck =
        checks.first { it.dimension == dimension && (subject == null || it.subject == subject) }

    // ---------------- 格式清单完整性 ----------------

    @Test
    fun `扫描支持的每个视频扩展名都有封装支持结论`() {
        for (ext in FilenameParser.VIDEO_EXTENSIONS) {
            assertNotNull("扩展名 $ext 缺少封装支持结论", PlaybackFormats.containerSupport(ext))
        }
    }

    @Test
    fun `字幕格式清单与支持判定`() {
        for (ext in listOf("srt", "ass", "ssa", "vtt", "ttml", "dfxp")) {
            assertTrue("$ext 应受支持", PlaybackFormats.subtitleSupported(ext))
            assertNotNull("$ext 缺少 MIME", PlaybackFormats.subtitleMime(ext))
        }
        for (ext in listOf("sub", "idx", "sup", "smi")) {
            assertEquals("$ext 不应受支持", false, PlaybackFormats.subtitleSupported(ext))
        }
        assertEquals("application/x-subrip", PlaybackFormats.subtitleMime("SRT"))
    }

    // ---------------- 文件名识别 ----------------

    @Test
    fun `常见片源的文件名识别矩阵`() {
        val mkv = PlaybackFormats.parse("Movie.2020.2160p.UHD.BluRay.x265.10bit.HDR10.DDP5.1.Atmos.mkv")
        assertEquals("mkv", mkv.container)
        assertEquals(VideoCodec.H265, mkv.videoCodec)
        assertEquals(setOf(AudioCodec.EAC3), mkv.audioCodecs)
        assertEquals("HDR10", mkv.dynamicRange)
        assertEquals("4K", mkv.quality)

        val mp4 = PlaybackFormats.parse("Show.S01E01.1080p.WEB-DL.AAC2.0.H.264.mp4")
        assertEquals("mp4", mp4.container)
        assertEquals(VideoCodec.H264, mp4.videoCodec)
        assertEquals(setOf(AudioCodec.AAC), mp4.audioCodecs)
        assertEquals("1080P", mp4.quality)

        val dv = PlaybackFormats.parse("Movie.2021.2160p.WEB-DL.DV.HDR10+.HEVC.TrueHD.7.1.Atmos.mkv")
        assertEquals("DV", dv.dynamicRange)
        assertEquals(VideoCodec.H265, dv.videoCodec)
        assertEquals(setOf(AudioCodec.TRUEHD), dv.audioCodecs)
    }

    @Test
    fun `音频编码识别区分 EAC3 与 AC3，DTS 变体归为 DTS`() {
        assertEquals(setOf(AudioCodec.EAC3), PlaybackFormats.audioCodecsOf("Movie.DDP5.1.Atmos.mkv"))
        assertEquals(setOf(AudioCodec.EAC3), PlaybackFormats.audioCodecsOf("Movie.E-AC-3.mkv"))
        assertEquals(setOf(AudioCodec.AC3), PlaybackFormats.audioCodecsOf("Movie.AC3.mkv"))
        assertEquals(setOf(AudioCodec.AC3), PlaybackFormats.audioCodecsOf("Movie.DD5.1.mkv"))
        assertEquals(setOf(AudioCodec.DTS), PlaybackFormats.audioCodecsOf("Movie.DTS-HD.MA.5.1.mkv"))
        assertEquals(setOf(AudioCodec.DTS), PlaybackFormats.audioCodecsOf("Movie.DTS-X.mkv"))
        assertEquals(setOf(AudioCodec.TRUEHD), PlaybackFormats.audioCodecsOf("Movie.TrueHD.Atmos.mkv"))
        assertEquals(setOf(AudioCodec.FLAC), PlaybackFormats.audioCodecsOf("Movie.FLAC.mkv"))
        assertEquals(setOf(AudioCodec.OPUS), PlaybackFormats.audioCodecsOf("Movie.Opus.webm"))
        assertEquals(setOf(AudioCodec.MP3), PlaybackFormats.audioCodecsOf("Movie.MP3.avi"))
    }

    @Test
    fun `老编码从文件名识别`() {
        assertEquals(VideoCodec.MPEG4, PlaybackFormats.videoCodecOf("Movie.XviD.avi"))
        assertEquals(VideoCodec.MPEG4, PlaybackFormats.videoCodecOf("Movie.DivX.avi"))
        assertEquals(VideoCodec.MPEG2, PlaybackFormats.videoCodecOf("Movie.MPEG2.mpg"))
        assertEquals(VideoCodec.VC1, PlaybackFormats.videoCodecOf("Movie.VC-1.wmv"))
        assertEquals(VideoCodec.REALVIDEO, PlaybackFormats.videoCodecOf("Movie.RV40.rmvb"))
        assertEquals(VideoCodec.AV1, PlaybackFormats.videoCodecOf("Movie.AV1.mkv"))
        assertEquals(VideoCodec.VP9, PlaybackFormats.videoCodecOf("Movie.VP9.webm"))
    }

    @Test
    fun `文件名没写编码时不乱出判定项`() {
        val report = PlaybackFormats.assess("Movie.mkv", profile())
        assertEquals(1, report.checks.size)
        assertEquals(FormatDimension.CONTAINER, report.checks.single().dimension)
        assertEquals(FormatVerdict.OK, report.overall)
    }

    // ---------------- 设备兼容性判定 ----------------

    @Test
    fun `硬件与 HDR 都满足时整体通过`() {
        val report = PlaybackFormats.assess(
            "Movie.2020.2160p.BluRay.x265.HDR10.DTS-HD.MA.mkv",
            profile(),
        )
        assertEquals(FormatVerdict.OK, report.overall)
        assertEquals(FormatDetail.CONTAINER_FULL, report.check(FormatDimension.CONTAINER).detail)
        assertEquals(FormatDetail.VIDEO_HW, report.check(FormatDimension.VIDEO).detail)
        assertEquals(FormatDetail.AUDIO_OK, report.check(FormatDimension.AUDIO).detail)
        assertEquals(FormatDetail.HDR_OK, report.check(FormatDimension.DYNAMIC_RANGE).detail)
    }

    @Test
    fun `只有软解的视频给出警告`() {
        val codecs = defaultCodecs().map {
            if (it.mime == PlayerCompat.MIME_HEVC) it.copy(hardware = false, software = true) else it
        }
        val report = PlaybackFormats.assess("Movie.HEVC.mkv", profile(codecs))
        assertEquals(FormatVerdict.WARN, report.overall)
        assertEquals(FormatDetail.VIDEO_SW, report.check(FormatDimension.VIDEO).detail)
    }

    @Test
    fun `缺少视频解码器时判定不可用`() {
        val codecs = defaultCodecs().filterNot { it.mime == PlayerCompat.MIME_AV1 }
        val report = PlaybackFormats.assess("Movie.AV1.mkv", profile(codecs))
        assertEquals(FormatVerdict.FAIL, report.overall)
        assertEquals(FormatDetail.VIDEO_MISSING, report.check(FormatDimension.VIDEO).detail)
    }

    @Test
    fun `不支持的封装直接判定不可用`() {
        val report = PlaybackFormats.assess("Movie.rmvb", profile())
        assertEquals(FormatVerdict.FAIL, report.overall)
        assertEquals(FormatDetail.CONTAINER_UNSUPPORTED, report.check(FormatDimension.CONTAINER).detail)
    }

    @Test
    fun `兼容性一般的封装给出警告`() {
        val report = PlaybackFormats.assess("Movie.XviD.MP3.avi", profile())
        assertEquals(FormatVerdict.WARN, report.overall)
        assertEquals(FormatDetail.CONTAINER_PARTIAL, report.check(FormatDimension.CONTAINER).detail)
        assertEquals(FormatDetail.VIDEO_LEGACY, report.check(FormatDimension.VIDEO).detail)
    }

    @Test
    fun `未知封装给出警告`() {
        val report = PlaybackFormats.assess("Movie.xyz", profile())
        assertEquals(FormatVerdict.WARN, report.overall)
        assertEquals(FormatDetail.CONTAINER_UNKNOWN, report.check(FormatDimension.CONTAINER).detail)
    }

    @Test
    fun `缺少音频解码器时给出没声音警告`() {
        val codecs = defaultCodecs().filterNot { it.mime == PlayerCompat.MIME_DTS }
        val report = PlaybackFormats.assess("Movie.x264.DTS.mkv", profile(codecs))
        assertEquals(FormatVerdict.WARN, report.overall)
        assertEquals(FormatDetail.AUDIO_MISSING, report.check(FormatDimension.AUDIO).detail)
    }

    @Test
    fun `TrueHD 提示取决于设备，MP3 直接通过`() {
        val trueHd = PlaybackFormats.assess("Movie.x264.TrueHD.mkv", profile())
        assertEquals(FormatDetail.AUDIO_DEVICE_DEPENDENT, trueHd.check(FormatDimension.AUDIO).detail)
        val mp3 = PlaybackFormats.assess("Movie.x264.MP3.mkv", profile())
        assertEquals(FormatDetail.AUDIO_OK, mp3.check(FormatDimension.AUDIO).detail)
    }

    @Test
    fun `HDR10 缺少十位解码器或屏幕不支持时给出警告`() {
        val noTenBit = defaultCodecs().map { it.copy(main10 = false) }
        assertEquals(
            FormatDetail.HDR_NO_DECODER,
            PlaybackFormats.assess("Movie.x265.HDR10.mkv", profile(noTenBit)).check(FormatDimension.DYNAMIC_RANGE).detail,
        )
        assertEquals(
            FormatDetail.HDR_NO_DISPLAY,
            PlaybackFormats.assess("Movie.x265.HDR10.mkv", profile(hdrTypes = emptySet()))
                .check(FormatDimension.DYNAMIC_RANGE).detail,
        )
    }

    @Test
    fun `HDR10+ 屏幕不支持时提示按 HDR10 显示`() {
        val report = PlaybackFormats.assess("Movie.x265.HDR10+.mkv", profile())
        assertEquals(FormatDetail.HDR10PLUS_NO_DISPLAY, report.check(FormatDimension.DYNAMIC_RANGE).detail)
    }

    @Test
    fun `杜比视界按解码器与屏幕能力分别提示`() {
        val noDv = PlaybackFormats.assess("Movie.HEVC.DV.mkv", profile())
        assertEquals(FormatDetail.DV_NO_DECODER, noDv.check(FormatDimension.DYNAMIC_RANGE).detail)

        val dvCodecs = defaultCodecs() + CodecSupport(PlayerCompat.MIME_DOLBY_VISION, hardware = true)
        val noDisplay = PlaybackFormats.assess("Movie.HEVC.DV.mkv", profile(dvCodecs))
        assertEquals(FormatDetail.DV_NO_DISPLAY, noDisplay.check(FormatDimension.DYNAMIC_RANGE).detail)

        val both = PlaybackFormats.assess(
            "Movie.HEVC.DV.mkv",
            profile(dvCodecs, setOf(HdrType.HDR10, HdrType.DOLBY_VISION)),
        )
        assertEquals(FormatDetail.HDR_OK, both.check(FormatDimension.DYNAMIC_RANGE).detail)
        assertEquals(FormatVerdict.OK, both.overall)
    }

    @Test
    fun `泛化 HDR 或 HLG 只要屏幕支持 HDR10 或 HLG 即可`() {
        val hlGOnly = profile(hdrTypes = setOf(HdrType.HLG))
        assertEquals(
            FormatDetail.HDR_OK,
            PlaybackFormats.assess("Movie.HEVC.HLG.mkv", hlGOnly).check(FormatDimension.DYNAMIC_RANGE).detail,
        )
        assertEquals(
            FormatDetail.HDR_NO_DISPLAY,
            PlaybackFormats.assess("Movie.HEVC.HLG.mkv", profile(hdrTypes = emptySet()))
                .check(FormatDimension.DYNAMIC_RANGE).detail,
        )
    }
}
