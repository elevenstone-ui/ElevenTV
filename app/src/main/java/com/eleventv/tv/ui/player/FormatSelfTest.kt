package com.eleventv.tv.ui.player

/**
 * 应用内「播放格式兼容性测试」：用一组覆盖常见片源的样本，跑一遍格式识别规则。
 *
 * 和 JVM 单测（`PlaybackFormatsTest`）用的是同一套判定逻辑，但这份自检随 APK 发布，
 * 可以在电视上直接点一下确认当前构建的格式识别没有坏；不联网、不读文件、不改设置。
 * 设备相关的兼容性结论仍由「播放器兼容性诊断」与详情页技术信息给出。
 */
object FormatSelfTest {

    /** 失败项属于哪一类识别。UI 层按当前语言映射成名称。 */
    enum class Field { CONTAINER, CONTAINER_SUPPORT, VIDEO, AUDIO, RANGE, QUALITY, SUBTITLE }

    data class Failure(
        val fileName: String,
        val field: Field,
        val expected: String,
        val actual: String,
    )

    data class Result(
        val total: Int,
        val passed: Int,
        val failures: List<Failure>,
    ) {
        val ok: Boolean get() = failures.isEmpty()
    }

    private data class Case(
        val fileName: String,
        val container: String,
        val support: ContainerSupport,
        val video: VideoCodec?,
        val audio: Set<AudioCodec>,
        val range: String?,
        val quality: String?,
    )

    private data class SubCase(val ext: String, val supported: Boolean)

    private const val NONE = "-"

    private val CASES: List<Case> = listOf(
        Case(
            "Movie.2019.1080p.BluRay.x264.DTS-HD.MA.5.1.mkv",
            "mkv", ContainerSupport.FULL, VideoCodec.H264,
            setOf(AudioCodec.DTS), null, "1080P",
        ),
        Case(
            "Movie.2020.2160p.UHD.BluRay.x265.10bit.HDR10.DDP5.1.Atmos.mkv",
            "mkv", ContainerSupport.FULL, VideoCodec.H265,
            setOf(AudioCodec.EAC3), "HDR10", "4K",
        ),
        Case(
            "Movie.2021.2160p.WEB-DL.DV.HDR10+.HEVC.TrueHD.7.1.Atmos.mkv",
            "mkv", ContainerSupport.FULL, VideoCodec.H265,
            setOf(AudioCodec.TRUEHD), "DV", "4K",
        ),
        Case(
            "Show.S01E01.1080p.WEB-DL.AAC2.0.H.264.mp4",
            "mp4", ContainerSupport.FULL, VideoCodec.H264,
            setOf(AudioCodec.AAC), null, "1080P",
        ),
        Case(
            "Show.S01E02.2160p.NF.WEB-DL.DDP5.1.Atmos.HEVC.mkv",
            "mkv", ContainerSupport.FULL, VideoCodec.H265,
            setOf(AudioCodec.EAC3), null, "4K",
        ),
        Case(
            "Movie.2018.1080p.BluRay.REMUX.AVC.DTS-HD.MA.5.1.ts",
            "ts", ContainerSupport.FULL, VideoCodec.H264,
            setOf(AudioCodec.DTS), null, "1080P",
        ),
        Case(
            "Movie.2018.1080p.BluRay.x264.AC3.m2ts",
            "m2ts", ContainerSupport.FULL, VideoCodec.H264,
            setOf(AudioCodec.AC3), null, "1080P",
        ),
        Case(
            "Movie.2017.720p.WEB-DL.x264.AAC.mov",
            "mov", ContainerSupport.FULL, VideoCodec.H264,
            setOf(AudioCodec.AAC), null, "720P",
        ),
        Case(
            "Movie.2022.2160p.WEBM.VP9.OPUS.webm",
            "webm", ContainerSupport.FULL, VideoCodec.VP9,
            setOf(AudioCodec.OPUS), null, "4K",
        ),
        Case(
            "Movie.2023.2160p.WEB-DL.AV1.OPUS.mkv",
            "mkv", ContainerSupport.FULL, VideoCodec.AV1,
            setOf(AudioCodec.OPUS), null, "4K",
        ),
        Case(
            "Movie.2015.DVDRip.XviD.MP3.avi",
            "avi", ContainerSupport.PARTIAL, VideoCodec.MPEG4,
            setOf(AudioCodec.MP3), null, null,
        ),
        Case(
            "Movie.2014.720p.HDTV.x264.AAC.flv",
            "flv", ContainerSupport.PARTIAL, VideoCodec.H264,
            setOf(AudioCodec.AAC), null, "720P",
        ),
        Case(
            "Movie.2013.DVD.XviD.MP3.mpg",
            "mpg", ContainerSupport.FULL, VideoCodec.MPEG4,
            setOf(AudioCodec.MP3), null, null,
        ),
        Case(
            "Movie.2012.DVD.MPEG2.MP3.mpeg",
            "mpeg", ContainerSupport.FULL, VideoCodec.MPEG2,
            setOf(AudioCodec.MP3), null, null,
        ),
        Case(
            "Movie.2011.RMVB.rmvb",
            "rmvb", ContainerSupport.UNSUPPORTED, null,
            emptySet(), null, null,
        ),
        Case(
            "Movie.2010.BluRay.1080p.AVC.DTS.iso",
            "iso", ContainerSupport.UNSUPPORTED, VideoCodec.H264,
            setOf(AudioCodec.DTS), null, "1080P",
        ),
        Case(
            "Movie.2009.WMV.VC1.wmv",
            "wmv", ContainerSupport.UNSUPPORTED, VideoCodec.VC1,
            emptySet(), null, null,
        ),
        Case(
            "Movie.2008.1080p.HEVC.HDR10Plus.mkv",
            "mkv", ContainerSupport.FULL, VideoCodec.H265,
            emptySet(), "HDR10+", "1080P",
        ),
        Case(
            "Movie.2020.2160p.HLG.HEVC.mkv",
            "mkv", ContainerSupport.FULL, VideoCodec.H265,
            emptySet(), "HDR", "4K",
        ),
        Case(
            "Movie.2007.480p.DVDRip.XviD.AC3.divx",
            "divx", ContainerSupport.PARTIAL, VideoCodec.MPEG4,
            setOf(AudioCodec.AC3), null, "480P",
        ),
        Case(
            "Movie.2024.1080p.WEB-DL.H.264.AAC.m4v",
            "m4v", ContainerSupport.FULL, VideoCodec.H264,
            setOf(AudioCodec.AAC), null, "1080P",
        ),
        Case(
            "Movie.2006.RealVideo.RM.rm",
            "rm", ContainerSupport.UNSUPPORTED, VideoCodec.REALVIDEO,
            emptySet(), null, null,
        ),
    )

    private val SUB_CASES: List<SubCase> = listOf(
        SubCase("srt", true),
        SubCase("ass", true),
        SubCase("ssa", true),
        SubCase("vtt", true),
        SubCase("ttml", true),
        SubCase("dfxp", true),
        SubCase("sub", false),
        SubCase("idx", false),
        SubCase("sup", false),
        SubCase("smi", false),
    )

    /** 自检样本覆盖的封装扩展名（供单测核对没有漏掉内置格式） */
    val coveredContainers: Set<String> get() = CASES.map { it.container }.toSet()

    fun run(): Result {
        val failures = mutableListOf<Failure>()
        var passed = 0

        for (c in CASES) {
            val before = failures.size
            val tag = PlaybackFormats.parse(c.fileName)
            check(tag.container == c.container, c.fileName, Field.CONTAINER, c.container, tag.container, failures)
            val support = PlaybackFormats.containerSupport(tag.container)?.name ?: NONE
            check(support == c.support.name, c.fileName, Field.CONTAINER_SUPPORT, c.support.name, support, failures)
            check(
                tag.videoCodec == c.video,
                c.fileName,
                Field.VIDEO,
                c.video?.label ?: NONE,
                tag.videoCodec?.label ?: NONE,
                failures,
            )
            val audio = tag.audioCodecs.map { it.label }.sorted().joinToString("/").ifEmpty { NONE }
            val wantAudio = c.audio.map { it.label }.sorted().joinToString("/").ifEmpty { NONE }
            check(audio == wantAudio, c.fileName, Field.AUDIO, wantAudio, audio, failures)
            check(
                tag.dynamicRange == c.range,
                c.fileName,
                Field.RANGE,
                c.range ?: NONE,
                tag.dynamicRange ?: NONE,
                failures,
            )
            check(
                tag.quality == c.quality,
                c.fileName,
                Field.QUALITY,
                c.quality ?: NONE,
                tag.quality ?: NONE,
                failures,
            )
            if (failures.size == before) passed++
        }

        for (s in SUB_CASES) {
            val actual = PlaybackFormats.subtitleSupported(s.ext)
            val before = failures.size
            check(
                actual == s.supported,
                "${s.ext} 字幕",
                Field.SUBTITLE,
                if (s.supported) "true" else "false",
                if (actual) "true" else "false",
                failures,
            )
            if (failures.size == before) passed++
        }

        return Result(total = CASES.size + SUB_CASES.size, passed = passed, failures = failures)
    }

    private fun check(
        ok: Boolean,
        fileName: String,
        field: Field,
        expected: String,
        actual: String,
        out: MutableList<Failure>,
    ) {
        if (!ok) out += Failure(fileName, field, expected, actual)
    }
}
