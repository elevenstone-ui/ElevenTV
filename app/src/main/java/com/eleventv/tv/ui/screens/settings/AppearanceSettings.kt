package com.eleventv.tv.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.eleventv.tv.R
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.ui.HomeLayout
import com.eleventv.tv.ui.components.ChoiceRow
import com.eleventv.tv.ui.components.SettingsCard
import com.eleventv.tv.ui.components.ToggleRow
import com.eleventv.tv.ui.components.TvButton
import com.eleventv.tv.ui.components.TvButtonVariant
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.labelRes

/**
 * 外观与语言（规范 3.6 第 5 类）。
 *
 * 语言选择器是全套 String Resources 机制的「活样本」：AppRoot 根部把当前语言对应的
 * Resources 提供给 `LocalResources`，选中值一变就重组，`stringResource` 直接取新
 * values 目录——不重建 Activity，所以这张卡自己也会当场改字。
 *
 * 2.4.18 起多一张「首页栏目」卡：首页的电影 / 剧集 / 动漫 / 综艺行可以单独关掉或调整
 * 顺序（主视觉与「最近添加」不参与）。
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

        item("homeRows") {
            SettingsCard(title = stringResource(R.string.settings_home_rows)) {
                TvText(
                    text = stringResource(R.string.settings_home_rows_desc),
                    style = T.Caption,
                    color = C.Text3,
                    maxLines = 2,
                    modifier = Modifier.padding(horizontal = D.Lg, vertical = D.Sm),
                )
                // 四行按当前保存的顺序排（隐藏的也在列表里，只是开关关着），
                // 上移 / 下移只在可见栏目之间交换，隐藏的栏目不挡路。
                val visibleOrder = HomeLayout.visibleKinds(settings.homeKindOrder, settings.homeHiddenKinds)
                HomeLayout.orderedKinds(settings.homeKindOrder).forEach { kind ->
                    val key = HomeLayout.keyOf(kind)
                    val visible = kind in visibleOrder
                    val visibleIndex = visibleOrder.indexOf(kind)
                    val focusKey = "home_kind_$key"
                    HomeKindRow(
                        label = stringResource(kind.labelRes),
                        visible = visible,
                        canMoveUp = visible && visibleIndex > 0,
                        canMoveDown = visible && visibleIndex in 0 until visibleOrder.lastIndex,
                        onToggle = {
                            // 在 lambda 里按最新设置算，连按两次也不会因为捕获了旧值而失效
                            onUpdateSettings { s ->
                                val shown = key !in s.homeHiddenKinds
                                s.copy(
                                    homeHiddenKinds = HomeLayout.setVisible(
                                        s.homeHiddenKinds,
                                        kind,
                                        visible = !shown,
                                    ),
                                )
                            }
                        },
                        onMoveUp = {
                            onUpdateSettings { s ->
                                s.copy(
                                    homeKindOrder = HomeLayout.move(
                                        s.homeKindOrder,
                                        s.homeHiddenKinds,
                                        kind,
                                        -1,
                                    ),
                                )
                            }
                            // 移到最上面后「上移」按钮会置灰（不可聚焦），把待恢复焦点改到
                            // 仍可用的「下移」，否则设置刷新后焦点找不到节点会掉回页首
                            if (visibleIndex == 1) focus.redirectTo("${focusKey}_down")
                        },
                        onMoveDown = {
                            onUpdateSettings { s ->
                                s.copy(
                                    homeKindOrder = HomeLayout.move(
                                        s.homeKindOrder,
                                        s.homeHiddenKinds,
                                        kind,
                                        1,
                                    ),
                                )
                            }
                            if (visibleIndex == visibleOrder.lastIndex - 1) {
                                focus.redirectTo("${focusKey}_up")
                            }
                        },
                        focus = focus,
                        focusKey = focusKey,
                    )
                }
            }
        }
    }
}

/** 首页栏目的一行：整行开关 + 上移 / 下移按钮（与服务器条目同一套交互） */
@Composable
private fun HomeKindRow(
    label: String,
    visible: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onToggle: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    focus: SettingsFocusState,
    focusKey: String,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        ToggleRow(
            modifier = focus.bind("${focusKey}_toggle").weight(1f),
            label = label,
            description = null,
            checked = visible,
            onToggle = onToggle,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(D.Sm)) {
            TvButton(
                modifier = focus.bind("${focusKey}_up"),
                onClick = onMoveUp,
                icon = R.drawable.ic_chevron_up,
                contentDescription = stringResource(R.string.common_move_up),
                variant = TvButtonVariant.Icon,
                enabled = canMoveUp,
            )
            TvButton(
                modifier = focus.bind("${focusKey}_down"),
                onClick = onMoveDown,
                icon = R.drawable.ic_chevron_down,
                contentDescription = stringResource(R.string.common_move_down),
                variant = TvButtonVariant.Icon,
                enabled = canMoveDown,
            )
        }
    }
}
