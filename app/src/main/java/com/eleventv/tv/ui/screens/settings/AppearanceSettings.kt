package com.eleventv.tv.ui.screens.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.eleventv.tv.R
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.ui.components.ChoiceRow
import com.eleventv.tv.ui.components.SettingsCard
import com.eleventv.tv.ui.components.ToggleRow
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T

/**
 * 外观与语言（规范 3.6 第 5 类）。
 *
 * 语言选择器是全套 String Resources 机制的「活样本」：AppRoot 根部把当前语言对应的
 * Resources 提供给 `LocalResources`，选中值一变就重组，`stringResource` 直接取新
 * values 目录——不重建 Activity，所以这张卡自己也会当场改字。
 */
@Composable
fun AppearanceSettings(
    settings: AppSettings,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onUiLanguageChange: (String) -> Unit,
    onBack: () -> Unit,
) {
    val focus = rememberSettingsFocus()
    RestoreFocusOnSettingsChange(focus, settings)

    SettingsSectionScaffold(
        title = stringResource(R.string.settings_cat_appearance),
        onBack = onBack,
    ) {
        item("appearance") {
            SettingsCard(title = stringResource(R.string.settings_appearance)) {
                ToggleRow(
                    modifier = focus.bind("appear_1"),
                    label = stringResource(R.string.settings_light_theme),
                    description = stringResource(R.string.settings_light_theme_desc),
                    checked = settings.lightTheme,
                    onToggle = { onUpdateSettings { s -> s.copy(lightTheme = !s.lightTheme) } },
                )
                ToggleRow(
                    modifier = focus.bind("appear_2"),
                    label = stringResource(R.string.settings_ui_sound),
                    description = stringResource(R.string.settings_ui_sound_desc),
                    checked = settings.uiSound,
                    onToggle = { onUpdateSettings { s -> s.copy(uiSound = !s.uiSound) } },
                )
                VSpace(D.Md)
                ChoiceRow(
                    chipFocusModifier = { id -> focus.bind("choice_lang_$id") },
                    label = stringResource(R.string.lang_label),
                    options = listOf(
                        "auto" to stringResource(R.string.lang_auto),
                        "zh" to stringResource(R.string.lang_zh),
                        "zh-TW" to stringResource(R.string.lang_zh_tw),
                        "en" to stringResource(R.string.lang_en),
                    ),
                    selectedId = settings.uiLanguage,
                    onSelect = { id -> onUiLanguageChange(id) },
                )
                VSpace(D.Sm)
                TvText(
                    stringResource(R.string.lang_desc),
                    style = T.Caption,
                    color = C.Text3,
                    // 说明属于上面那一行（界面语言）的注解，要和它的行内文字对齐：
                    // ToggleRow / ChoiceRow 内部都有 12dp 的行内边距，这里补同样的
                    // 起始缩进，否则说明会顶到卡片左沿、跟卡片标题对齐，看起来像
                    // 「另一段的开头」。两行兜住英文长句（比中文长一倍）。
                    maxLines = 2,
                    modifier = Modifier.padding(start = D.Lg),
                )
            }
        }
    }
}
