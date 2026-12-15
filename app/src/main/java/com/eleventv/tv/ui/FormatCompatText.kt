package com.eleventv.tv.ui

import android.content.res.Resources
import androidx.annotation.StringRes
import com.eleventv.tv.R
import com.eleventv.tv.ui.player.FormatCheck
import com.eleventv.tv.ui.player.FormatDetail
import com.eleventv.tv.ui.player.FormatReport
import com.eleventv.tv.ui.player.FormatSelfTest
import com.eleventv.tv.ui.player.FormatVerdict

/**
 * 格式兼容性结论的界面文案映射（详情页技术信息用）。
 *
 * 纯逻辑 `PlaybackFormats` 只产出枚举，这里按当前语言资源渲染；新增枚举值时
 * `when` 是穷尽的，编译期就会提醒补文案。
 */
object FormatCompatText {

    /** 详情页「兼容性」一行：优先展示最严重的那条结论 */
    fun summary(res: Resources, report: FormatReport): String {
        val worst = report.checks.firstOrNull { it.verdict == FormatVerdict.FAIL }
            ?: report.checks.firstOrNull { it.verdict == FormatVerdict.WARN }
        return when {
            worst == null -> res.getString(R.string.compat_summary_ok)
            worst.verdict == FormatVerdict.FAIL ->
                res.getString(R.string.compat_summary_fail_fmt, detail(res, worst))

            else -> res.getString(R.string.compat_summary_warn_fmt, detail(res, worst))
        }
    }

    fun detail(res: Resources, check: FormatCheck): String {
        val subject = check.subject.orEmpty()
        return when (check.detail) {
            FormatDetail.CONTAINER_FULL -> res.getString(R.string.format_detail_container_full, subject)
            FormatDetail.CONTAINER_PARTIAL -> res.getString(R.string.format_detail_container_partial, subject)
            FormatDetail.CONTAINER_UNSUPPORTED -> res.getString(R.string.format_detail_container_unsupported, subject)
            FormatDetail.CONTAINER_UNKNOWN -> res.getString(R.string.format_detail_container_unknown, subject)
            FormatDetail.VIDEO_HW -> res.getString(R.string.format_detail_video_hw, subject)
            FormatDetail.VIDEO_SW -> res.getString(R.string.format_detail_video_sw, subject)
            FormatDetail.VIDEO_MISSING -> res.getString(R.string.format_detail_video_missing, subject)
            FormatDetail.VIDEO_LEGACY -> res.getString(R.string.format_detail_video_legacy, subject)
            FormatDetail.AUDIO_OK -> res.getString(R.string.format_detail_audio_ok, subject)
            FormatDetail.AUDIO_MISSING -> res.getString(R.string.format_detail_audio_missing, subject)
            FormatDetail.AUDIO_DEVICE_DEPENDENT -> res.getString(R.string.format_detail_audio_dependent, subject)
            FormatDetail.HDR_OK -> res.getString(R.string.format_detail_hdr_ok, subject)
            FormatDetail.HDR_NO_DISPLAY -> res.getString(R.string.format_detail_hdr_no_display, subject)
            FormatDetail.HDR_NO_DECODER -> res.getString(R.string.format_detail_hdr_no_decoder, subject)
            FormatDetail.HDR10PLUS_NO_DISPLAY -> res.getString(R.string.format_detail_hdr10plus_no_display, subject)
            FormatDetail.DV_NO_DECODER -> res.getString(R.string.format_detail_dv_no_decoder)
            FormatDetail.DV_NO_DISPLAY -> res.getString(R.string.format_detail_dv_no_display)
        }
    }

    /** 自检失败项的分类名称 */
    @StringRes
    fun fieldName(field: FormatSelfTest.Field): Int = when (field) {
        FormatSelfTest.Field.CONTAINER -> R.string.format_test_field_container
        FormatSelfTest.Field.CONTAINER_SUPPORT -> R.string.format_test_field_support
        FormatSelfTest.Field.VIDEO -> R.string.format_test_field_video
        FormatSelfTest.Field.AUDIO -> R.string.format_test_field_audio
        FormatSelfTest.Field.RANGE -> R.string.format_test_field_range
        FormatSelfTest.Field.QUALITY -> R.string.format_test_field_quality
        FormatSelfTest.Field.SUBTITLE -> R.string.format_test_field_subtitle
    }
}
