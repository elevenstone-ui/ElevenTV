package com.eleventv.tv.ui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import com.eleventv.tv.R
import com.eleventv.tv.data.health.PlaybackFailureKind
import com.eleventv.tv.data.health.PlayerFailureOutcome
import com.eleventv.tv.data.health.PlayerFailureReport
import com.eleventv.tv.data.health.PlayerFailureStage
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.Decoder
import com.eleventv.tv.ui.FormatCompatText
import com.eleventv.tv.ui.labelRes
import com.eleventv.tv.ui.components.ChoiceRow
import com.eleventv.tv.ui.components.MessageDialog
import com.eleventv.tv.ui.components.SettingsCard
import com.eleventv.tv.ui.components.SubtitlePreview
import com.eleventv.tv.ui.components.ToggleRow
import com.eleventv.tv.ui.components.TvButton
import com.eleventv.tv.ui.components.TvButtonVariant
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.player.Check
import com.eleventv.tv.ui.player.CheckDetail
import com.eleventv.tv.ui.player.CheckKind
import com.eleventv.tv.ui.player.CheckLevel
import com.eleventv.tv.ui.player.FormatSelfTest
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * 播放设置（规范 3.6 第 1 类）。
 *
 * 字幕之所以在这里调、而且带一块真实尺寸的预览：字号只能在三米视距下判断，
 * 以前只能「进播放页看 → 退出 → 改 → 再看」。
 *
 * 「播放器兼容性诊断」把本机解码能力与当前解码设置逐项列出来：电视盒子的解码器差异
 * 很大，播放失败时用户很难判断是设置问题还是设备不支持。
 */
@Composable
fun PlaybackSettings(
    settings: AppSettings,
    playerFailure: PlayerFailureReport?,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onDiagnosePlayer: suspend () -> List<Check>,
    onBack: () -> Unit,
) {
    val focus = rememberSettingsFocus()
    val scope = rememberCoroutineScope()
    RestoreFocusOnSettingsChange(focus, settings)

    var diagnosing by remember { mutableStateOf(false) }
    var formatTesting by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<Pair<String, String>?>(null) }

    val res = LocalResources.current
    val decoderOptions = Decoder.entries.map { it.name to res.getString(it.labelRes) }
    val colon = stringResource(R.string.common_colon)
    val compatTitle = stringResource(R.string.settings_player_compat_title)
    val formatTestTitle = stringResource(R.string.settings_format_test_title)

    // 字号档位：基准令牌 T.Subtitle 已从 17sp 提到 19sp，每档的实际大小都是
    // 「旧档 + 2sp」，档位本身按新基准重新折算成倍数。去掉「巨大」——2.6× 在新基准下
    // 接近 50sp，两行字幕就吃掉小半个画面。
    val subtitleSizes = listOf(
        "0.87" to stringResource(R.string.subtitle_size_small),      // ≈16.5sp
        "1.0" to stringResource(R.string.subtitle_size_normal),      // 19sp
        "1.22" to stringResource(R.string.subtitle_size_large),      // ≈23.2sp
        "1.45" to stringResource(R.string.subtitle_size_xlarge),     // ≈27.6sp
        "1.89" to stringResource(R.string.subtitle_size_xxlarge),    // ≈35.9sp
    )
    val bgOptions = listOf(
        "0.0" to stringResource(R.string.subtitle_bg_none),
        "0.35" to stringResource(R.string.subtitle_bg_light),
        "0.6" to stringResource(R.string.subtitle_bg_normal),
        "0.9" to stringResource(R.string.subtitle_bg_strong),
    )
    // 2.4.15：片头/片尾长度档位（秒）
    val skipLengths = listOf(
        "30" to stringResource(R.string.settings_seconds_fmt, 30),
        "60" to stringResource(R.string.settings_seconds_fmt, 60),
        "90" to stringResource(R.string.settings_seconds_fmt, 90),
        "120" to stringResource(R.string.settings_seconds_fmt, 120),
        "180" to stringResource(R.string.settings_seconds_fmt, 180),
    )
    fun nearestSkipLength(seconds: Int): String =
        skipLengths.minByOrNull { abs(it.first.toInt() - seconds) }?.first ?: "90"

    SettingsSectionScaffold(
        title = stringResource(R.string.settings_cat_playback),
        onBack = onBack,
    ) {
        item("player") {
            SettingsCard(title = stringResource(R.string.settings_cat_playback)) {
                ChoiceRow(
                    chipFocusModifier = { id -> focus.bind("choice_1_$id") },
                    label = stringResource(R.string.settings_decoder),
                    options = decoderOptions,
                    selectedId = settings.decoder.name,
                    onSelect = { id ->
                        val d = Decoder.entries.firstOrNull { it.name == id } ?: Decoder.Auto
                        onUpdateSettings { s -> s.copy(decoder = d) }
                    },
                )
                // 2.4.15：音频直通（HDMI 原始码流输出）
                ToggleRow(
                    modifier = focus.bind("toggle_4"),
                    label = stringResource(R.string.settings_audio_passthrough),
                    description = stringResource(R.string.settings_audio_passthrough_desc),
                    checked = settings.audioPassthrough,
                    onToggle = { onUpdateSettings { s -> s.copy(audioPassthrough = !s.audioPassthrough) } },
                )
                ToggleRow(
                    modifier = focus.bind("toggle_1"),
                    label = stringResource(R.string.settings_resume),
                    description = stringResource(R.string.settings_resume_desc),
                    checked = settings.resumePlayback,
                    onToggle = { onUpdateSettings { s -> s.copy(resumePlayback = !s.resumePlayback) } },
                )
                ToggleRow(
                    modifier = focus.bind("toggle_2"),
                    label = stringResource(R.string.settings_auto_next),
                    description = stringResource(R.string.settings_auto_next_desc),
                    checked = settings.autoNextEpisode,
                    onToggle = { onUpdateSettings { s -> s.copy(autoNextEpisode = !s.autoNextEpisode) } },
                )
                // 2.4.15：自动跳过片头 / 片尾（仅剧集）
                ToggleRow(
                    modifier = focus.bind("toggle_5"),
                    label = stringResource(R.string.settings_auto_skip_intro),
                    description = stringResource(R.string.settings_auto_skip_intro_desc),
                    checked = settings.autoSkipIntro,
                    onToggle = { onUpdateSettings { s -> s.copy(autoSkipIntro = !s.autoSkipIntro) } },
                )
                ChoiceRow(
                    chipFocusModifier = { id -> focus.bind("choice_4_$id") },
                    label = stringResource(R.string.settings_intro_len),
                    options = skipLengths,
                    selectedId = nearestSkipLength(settings.introSkipSeconds),
                    onSelect = { id ->
                        onUpdateSettings { s -> s.copy(introSkipSeconds = id.toIntOrNull() ?: 90) }
                    },
                )
                ToggleRow(
                    modifier = focus.bind("toggle_6"),
                    label = stringResource(R.string.settings_auto_skip_outro),
                    description = stringResource(R.string.settings_auto_skip_outro_desc),
                    checked = settings.autoSkipOutro,
                    onToggle = { onUpdateSettings { s -> s.copy(autoSkipOutro = !s.autoSkipOutro) } },
                )
                ChoiceRow(
                    chipFocusModifier = { id -> focus.bind("choice_5_$id") },
                    label = stringResource(R.string.settings_outro_len),
                    options = skipLengths,
                    selectedId = nearestSkipLength(settings.outroSkipSeconds),
                    onSelect = { id ->
                        onUpdateSettings { s -> s.copy(outroSkipSeconds = id.toIntOrNull() ?: 90) }
                    },
                )
                // 2.4.15：下一集预加载
                ToggleRow(
                    modifier = focus.bind("toggle_7"),
                    label = stringResource(R.string.settings_preload_next),
                    description = stringResource(R.string.settings_preload_next_desc),
                    checked = settings.preloadNextEpisode,
                    onToggle = { onUpdateSettings { s -> s.copy(preloadNextEpisode = !s.preloadNextEpisode) } },
                )
                ToggleRow(
                    modifier = focus.bind("toggle_3"),
                    label = stringResource(R.string.settings_splash_sound),
                    description = stringResource(R.string.settings_splash_sound_desc),
                    checked = settings.splashSound,
                    onToggle = { onUpdateSettings { s -> s.copy(splashSound = !s.splashSound) } },
                )
                ChoiceRow(
                    chipFocusModifier = { id -> focus.bind("choice_2_$id") },
                    label = stringResource(R.string.settings_subtitle_size),
                    options = subtitleSizes,
                    // 取最近档而不是精确相等：老用户存的是 0.85/1.25/1.5/2.0/2.6，
                    // 直接比字符串会一个都选不中（界面看着像没设过）。最近档不写盘，
                    // 只是把当前值显示在它旁边那一档上。
                    selectedId = subtitleSizes
                        .minByOrNull { abs(it.first.toFloat() - settings.subtitleSizeScale) }
                        ?.first ?: "1.0",
                    onSelect = { id ->
                        onUpdateSettings { s -> s.copy(subtitleSizeScale = id.toFloatOrNull() ?: 1f) }
                    },
                )
                ChoiceRow(
                    chipFocusModifier = { id -> focus.bind("choice_3_$id") },
                    // 这个值播放器一直在用（字幕底衬不透明度），但以前设置页没有入口，
                    // 等于永远 0.6——亮场景下白字压不住。既然做了就让它可调。
                    label = stringResource(R.string.settings_subtitle_bg),
                    options = bgOptions,
                    selectedId = settings.subtitleBgAlpha.toString(),
                    onSelect = { id ->
                        onUpdateSettings { s -> s.copy(subtitleBgAlpha = id.toFloatOrNull() ?: 0.6f) }
                    },
                )
                VSpace(D.Md)
                // 在设置页里按真实尺寸预演：不然只能「进播放页看 → 退出 → 改 → 再看」
                SubtitlePreview(
                    scale = settings.subtitleSizeScale,
                    bgAlpha = settings.subtitleBgAlpha,
                    lines = listOf(
                        stringResource(R.string.settings_subtitle_preview_line1),
                        stringResource(R.string.settings_subtitle_preview_line2),
                    ),
                )
                VSpace(D.Sm)
                TvText(
                    text = stringResource(R.string.settings_subtitle_hint),
                    style = T.Caption,
                    color = C.Text3,
                )
                VSpace(D.Xs)
                TvText(
                    text = stringResource(R.string.settings_decoder_hint),
                    style = T.Caption,
                    color = C.Text3,
                )
            }
        }

        item("playerFailure") {
            SettingsCard(title = stringResource(R.string.settings_player_failure)) {
                TvText(
                    text = stringResource(R.string.settings_player_failure_desc),
                    style = T.Caption,
                    color = C.Text3,
                    maxLines = 2,
                )
                VSpace(D.Md)
                if (playerFailure == null || playerFailure.at <= 0L) {
                    TvText(
                        text = stringResource(R.string.settings_player_failure_none),
                        style = T.Body2,
                        color = C.Text2,
                        maxLines = 1,
                    )
                } else {
                    val failure = playerFailure
                    val timeText = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                        .format(Date(failure.at))
                    val protocolText = when (failure.protocol) {
                        "SMB" -> "SMB"
                        "WEBDAV" -> "WebDAV"
                        "NFS" -> "NFS"
                        "LOCAL" -> stringResource(R.string.protocol_local)
                        else -> "—"
                    }
                    val decoderText = Decoder.entries
                        .firstOrNull { it.name == failure.decoder }
                        ?.let { stringResource(it.labelRes) }
                        ?: failure.decoder.ifBlank { "—" }
                    val seconds = (failure.positionMs / 1000).coerceAtLeast(0)
                    val positionText = String.format(
                        Locale.ROOT,
                        "%d:%02d",
                        seconds / 60,
                        seconds % 60,
                    )
                    val lines = listOf(
                        stringResource(R.string.settings_player_failure_time_fmt, timeText),
                        stringResource(R.string.settings_player_failure_protocol_fmt, protocolText),
                        stringResource(
                            R.string.settings_player_failure_stage_fmt,
                            stringResource(playerFailureStageRes(failure.stage)),
                        ),
                        stringResource(
                            R.string.settings_player_failure_kind_fmt,
                            stringResource(playerFailureKindRes(failure.kind)),
                        ),
                        stringResource(R.string.settings_player_failure_decoder_fmt, decoderText),
                        stringResource(
                            R.string.settings_player_failure_code_fmt,
                            failure.errorCodeName.ifBlank { failure.errorCode.toString() },
                        ),
                        stringResource(
                            R.string.settings_player_failure_state_fmt,
                            stringResource(
                                if (failure.buffering) R.string.settings_player_failure_buffering_yes
                                else R.string.settings_player_failure_buffering_no,
                            ),
                            positionText,
                        ),
                        stringResource(
                            R.string.settings_player_failure_outcome_fmt,
                            stringResource(playerFailureOutcomeRes(failure.outcome)),
                            failure.attempt,
                        ),
                    )
                    lines.forEach { line ->
                        TvText(
                            text = line,
                            style = T.Caption,
                            color = C.Text2,
                            maxLines = 2,
                        )
                    }
                    if (failure.detail.isNotBlank()) {
                        VSpace(D.Xs)
                        TvText(
                            text = stringResource(
                                R.string.settings_player_failure_detail_fmt,
                                failure.detail,
                            ),
                            style = T.Caption,
                            color = C.Text3,
                            maxLines = 3,
                        )
                    }
                }
            }
        }

        item("compat") {
            SettingsCard(title = stringResource(R.string.settings_player_compat)) {
                TvText(
                    text = stringResource(R.string.settings_player_compat_desc),
                    style = T.Caption,
                    color = C.Text3,
                )
                VSpace(D.Md)
                TvButton(
                    modifier = focus.bind("action_player_diagnose"),
                    onClick = {
                        diagnosing = true
                        scope.launch {
                            val items = onDiagnosePlayer()
                            diagnosing = false
                            message = compatTitle to items.joinToString("\n") { item ->
                                val mark = when (item.level) {
                                    CheckLevel.OK -> "✓"
                                    CheckLevel.WARN -> "!"
                                    CheckLevel.FAIL -> "✗"
                                }
                                "$mark ${res.getString(compatNameRes(item.kind))}$colon" +
                                    res.getString(compatDetailRes(item.detail))
                            }
                        }
                    },
                    label = stringResource(R.string.settings_player_compat_run),
                    icon = R.drawable.ic_info,
                    variant = TvButtonVariant.Ghost,
                    enabled = !diagnosing && !formatTesting,
                    loading = diagnosing,
                )
            }
        }

        item("formatTest") {
            SettingsCard(title = stringResource(R.string.settings_format_test)) {
                TvText(
                    text = stringResource(R.string.settings_format_test_desc),
                    style = T.Caption,
                    color = C.Text3,
                )
                VSpace(D.Md)
                TvButton(
                    modifier = focus.bind("action_format_test"),
                    onClick = {
                        formatTesting = true
                        scope.launch {
                            val result = FormatSelfTest.run()
                            formatTesting = false
                            val text = if (result.ok) {
                                res.getString(R.string.format_test_all_pass_fmt, result.total)
                            } else {
                                res.getString(
                                    R.string.format_test_some_fail_fmt,
                                    result.passed,
                                    result.total,
                                ) + "\n" + result.failures.joinToString("\n") { f ->
                                    res.getString(
                                        R.string.format_test_failure_line_fmt,
                                        f.fileName,
                                        res.getString(FormatCompatText.fieldName(f.field)),
                                        f.expected,
                                        f.actual,
                                    )
                                }
                            }
                            message = formatTestTitle to text
                        }
                    },
                    label = stringResource(R.string.settings_format_test_run),
                    icon = R.drawable.ic_check_circle,
                    variant = TvButtonVariant.Ghost,
                    enabled = !formatTesting && !diagnosing,
                    loading = formatTesting,
                )
            }
        }
    }

    RestoreFocusOnDialogClose(focus, diagnosing || formatTesting || message != null)

    message?.let { (title, text) ->
        MessageDialog(title = title, text = text, onDismiss = { message = null })
    }
}

private fun playerFailureStageRes(stage: PlayerFailureStage): Int = when (stage) {
    PlayerFailureStage.START -> R.string.player_failure_stage_start
    PlayerFailureStage.PLAYBACK -> R.string.player_failure_stage_playback
    PlayerFailureStage.STALL_TIMEOUT -> R.string.player_failure_stage_stall
}

private fun playerFailureOutcomeRes(outcome: PlayerFailureOutcome): Int = when (outcome) {
    PlayerFailureOutcome.AUTO_RETRY -> R.string.player_failure_outcome_retry
    PlayerFailureOutcome.DECODER_FALLBACK -> R.string.player_failure_outcome_decoder
    PlayerFailureOutcome.FAILED -> R.string.player_failure_outcome_failed
}

internal fun playerFailureKindRes(kind: PlaybackFailureKind): Int = when (kind) {
    PlaybackFailureKind.TRANSIENT_NETWORK -> R.string.player_failure_kind_network
    PlaybackFailureKind.DECODER -> R.string.player_failure_kind_decoder
    PlaybackFailureKind.TLS_TRUST -> R.string.player_failure_kind_tls
    PlaybackFailureKind.NOT_FOUND -> R.string.player_failure_kind_not_found
    PlaybackFailureKind.AUTH -> R.string.player_failure_kind_auth
    PlaybackFailureKind.CLEARTEXT -> R.string.player_failure_kind_cleartext
    PlaybackFailureKind.MALFORMED_MEDIA -> R.string.player_failure_kind_malformed
    PlaybackFailureKind.DRM -> R.string.player_failure_kind_drm
    PlaybackFailureKind.UNKNOWN -> R.string.player_failure_kind_unknown
}

/** 诊断项名称对应的文案资源。新增 [CheckKind] 时编译期会强制补齐。 */
private fun compatNameRes(kind: CheckKind): Int = when (kind) {
    CheckKind.DECODER_SETTING -> R.string.compat_current_decoder
    CheckKind.VIDEO_H264 -> R.string.compat_video_h264
    CheckKind.VIDEO_HEVC -> R.string.compat_video_hevc
    CheckKind.VIDEO_AV1 -> R.string.compat_video_av1
    CheckKind.VIDEO_VP9 -> R.string.compat_video_vp9
    CheckKind.AUDIO_AAC -> R.string.compat_audio_aac
    CheckKind.AUDIO_AC3 -> R.string.compat_audio_ac3
    CheckKind.AUDIO_EAC3 -> R.string.compat_audio_eac3
    CheckKind.AUDIO_DTS -> R.string.compat_audio_dts
    CheckKind.AUDIO_FLAC -> R.string.compat_audio_flac
    CheckKind.AUDIO_OPUS -> R.string.compat_audio_opus
    CheckKind.HDR -> R.string.compat_hdr
    CheckKind.DOLBY_VISION -> R.string.compat_dolby_vision
}

/** 诊断结论对应的文案资源。新增 [CheckDetail] 时编译期会强制补齐。 */
private fun compatDetailRes(detail: CheckDetail): Int = when (detail) {
    CheckDetail.SETTING_AUTO -> R.string.compat_setting_auto
    CheckDetail.SETTING_HW_OK -> R.string.compat_setting_hw_ok
    CheckDetail.SETTING_HW_RISK -> R.string.compat_setting_hw_risk
    CheckDetail.SETTING_SW_OK -> R.string.compat_setting_sw_ok
    CheckDetail.SETTING_SW_NONE -> R.string.compat_setting_sw_none
    CheckDetail.HW_OK -> R.string.compat_hw_ok
    CheckDetail.SW_ONLY -> R.string.compat_sw_only
    CheckDetail.MISSING -> R.string.compat_missing
    CheckDetail.AUDIO_OK -> R.string.compat_audio_ok
    CheckDetail.AUDIO_MISSING -> R.string.compat_audio_missing
    CheckDetail.HDR_OK -> R.string.compat_hdr_ok
    CheckDetail.HDR_NO_DISPLAY -> R.string.compat_hdr_no_display
    CheckDetail.HDR_NO_DECODER -> R.string.compat_hdr_no_decoder
    CheckDetail.DV_OK -> R.string.compat_dv_ok
    CheckDetail.DV_NO_DECODER -> R.string.compat_dv_no_decoder
    CheckDetail.DV_NO_DISPLAY -> R.string.compat_dv_no_display
}
