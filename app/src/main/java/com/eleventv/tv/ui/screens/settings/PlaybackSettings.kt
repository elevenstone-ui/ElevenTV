package com.eleventv.tv.ui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import com.eleventv.tv.R
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.Decoder
import com.eleventv.tv.ui.components.ChoiceRow
import com.eleventv.tv.ui.components.SettingsCard
import com.eleventv.tv.ui.components.SubtitlePreview
import com.eleventv.tv.ui.components.ToggleRow
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import kotlin.math.abs

/**
 * 播放设置（规范 3.6 第 1 类）。
 *
 * 字幕之所以在这里调、而且带一块真实尺寸的预览：字号只能在三米视距下判断，
 * 以前只能「进播放页看 → 退出 → 改 → 再看」。
 */
@Composable
fun PlaybackSettings(
    settings: AppSettings,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onBack: () -> Unit,
) {
    val focus = rememberSettingsFocus()
    RestoreFocusOnSettingsChange(focus, settings)

    val res = LocalResources.current
    val decoderOptions = Decoder.entries.map { it.name to res.getString(it.labelRes) }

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
    }
}
