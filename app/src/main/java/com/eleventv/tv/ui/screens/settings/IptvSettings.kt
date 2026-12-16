package com.eleventv.tv.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.eleventv.tv.R
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.LiveSource
import com.eleventv.tv.ui.components.InfoRow
import com.eleventv.tv.ui.components.InputDialog
import com.eleventv.tv.ui.components.SettingsCard
import com.eleventv.tv.ui.components.TvButton
import com.eleventv.tv.ui.components.TvButtonVariant
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import java.util.UUID

/**
 * 直播（IPTV，规范 3.6 第 4 类）。
 *
 * 这里只管源：内置国内/全球 M3U 的地址、以及用户自己加的多条源。
 * 频道的拉取、合并、探测与缓存全在 Live 页与 IptvService，设置页不参与。
 */
@Composable
fun IptvSettings(
    settings: AppSettings,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onBack: () -> Unit,
) {
    val focus = rememberSettingsFocus()
    RestoreFocusOnSettingsChange(focus, settings)

    var keyEdit by remember { mutableStateOf<KeyEdit?>(null) }
    var liveSourceDraft by remember { mutableStateOf<LiveSourceDraft?>(null) }

    val notSet = stringResource(R.string.common_not_set)
    val domestic = stringResource(R.string.common_domestic)
    val world = stringResource(R.string.common_world)
    val unnamed = stringResource(R.string.settings_iptv_unnamed)
    // 按钮的 onClick 不是 composable 上下文，弹窗标题/字段名必须先取出来
    val keyDomesticTitle = stringResource(R.string.live_key_domestic)
    val keyWorldTitle = stringResource(R.string.live_key_world)
    val keyFieldLabel = stringResource(R.string.live_key_field)
    val keyPlaceholder = stringResource(R.string.live_key_placeholder)
    val keyEpgTitle = stringResource(R.string.live_key_epg)
    val keyEpgPlaceholder = stringResource(R.string.live_key_epg_ph)
    val keyEpgInvalid = stringResource(R.string.live_key_epg_invalid)
    val context = androidx.compose.ui.platform.LocalContext.current


    SettingsSectionScaffold(
        title = stringResource(R.string.settings_cat_iptv),
        onBack = onBack,
    ) {
        item("live") {
            SettingsCard(title = stringResource(R.string.settings_cat_iptv)) {
                InfoRow(
                    label = stringResource(R.string.settings_iptv_domestic),
                    value = settings.liveDomesticUrl.ifBlank { notSet },
                    valueMaxLines = 2,
                )
                InfoRow(
                    label = stringResource(R.string.settings_iptv_world),
                    value = settings.liveWorldUrl.ifBlank { notSet },
                    valueMaxLines = 2,
                )
                VSpace(D.Md)
                Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
                    TvButton(
                        onClick = {
                            keyEdit = KeyEdit(
                                label = keyDomesticTitle,
                                value = settings.liveDomesticUrl,
                                fieldLabel = keyFieldLabel,
                                placeholder = keyPlaceholder,
                                apply = { s, v -> s.copy(liveDomesticUrl = v) },
                            )
                        },
                        label = stringResource(R.string.settings_iptv_edit_domestic),
                        icon = R.drawable.ic_globe,
                        variant = TvButtonVariant.Ghost,
                        modifier = focus.bind("live_btn_1"),
                    )
                    TvButton(
                        onClick = {
                            keyEdit = KeyEdit(
                                label = keyWorldTitle,
                                value = settings.liveWorldUrl,
                                fieldLabel = keyFieldLabel,
                                placeholder = keyPlaceholder,
                                apply = { s, v -> s.copy(liveWorldUrl = v) },
                            )
                        },
                        label = stringResource(R.string.settings_iptv_edit_world),
                        icon = R.drawable.ic_globe,
                        variant = TvButtonVariant.Ghost,
                        modifier = focus.bind("live_btn_2"),
                    )
                }
                VSpace(D.Md)
                // EPG 节目单源（XMLTV）：可选，填了才拉节目单；和内置/自定义 M3U 源并列
                InfoRow(
                    label = stringResource(R.string.settings_iptv_epg),
                    value = settings.epgUrl.ifBlank { notSet },
                    valueMaxLines = 2,
                )
                VSpace(D.Sm)
                TvButton(
                    onClick = {
                        keyEdit = KeyEdit(
                            label = keyEpgTitle,
                            value = settings.epgUrl,
                            fieldLabel = keyFieldLabel,
                            placeholder = keyEpgPlaceholder,
                            // 留空 = 清除 EPG 源；填了就必须是 http/https 地址，否则不保存并提示
                            // （审查 P0-3：填错地址以前会在拉取时崩直播页）
                            validate = { v ->
                                v.isBlank() ||
                                    ((v.startsWith("http://", true) || v.startsWith("https://", true)) &&
                                        v.substringAfter("://", "").isNotBlank())
                            },
                            invalidMessage = keyEpgInvalid,
                            apply = { s, v -> s.copy(epgUrl = v) },
                        )
                    },
                    label = stringResource(R.string.settings_iptv_edit_epg),
                    icon = R.drawable.ic_globe,
                    variant = TvButtonVariant.Ghost,
                    modifier = focus.bind("live_btn_epg"),
                )
                VSpace(D.Md)
                TvText(
                    text = stringResource(R.string.settings_iptv_custom),
                    style = T.Caption.copy(fontWeight = androidx.compose.ui.text.font.FontWeight(600)),
                    color = C.Text2,
                )
                VSpace(D.Sm)
                if (settings.liveCustomSources.isEmpty()) {
                    TvText(
                        text = stringResource(R.string.settings_iptv_custom_empty),
                        style = T.Caption,
                        color = C.Text3,
                    )
                } else {
                    settings.liveCustomSources.forEach { src ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(D.Md),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 3.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                TvText(
                                    text = src.name.ifBlank { unnamed } +
                                        "  ·  " + if (src.domestic) domestic else world,
                                    style = T.Body2,
                                    color = C.Text1,
                                    maxLines = 1,
                                )
                                TvText(
                                    text = src.url,
                                    style = T.Caption,
                                    color = C.Text3,
                                    maxLines = 1,
                                )
                            }
                            TvButton(
                                onClick = {
                                    onUpdateSettings { s ->
                                        s.copy(liveCustomSources = s.liveCustomSources.filterNot { it.id == src.id })
                                    }
                                },
                                label = stringResource(R.string.common_delete),
                                icon = R.drawable.ic_close,
                                variant = TvButtonVariant.Ghost,
                                modifier = focus.bind("live_del_${src.id}"),
                            )
                        }
                    }
                }
                VSpace(D.Md)
                TvButton(
                    onClick = {
                        liveSourceDraft = LiveSourceDraft(
                            id = UUID.randomUUID().toString(),
                            name = "",
                            url = "",
                            domestic = true,
                        )
                    },
                    label = stringResource(R.string.settings_iptv_add),
                    icon = R.drawable.ic_plus,
                    variant = TvButtonVariant.Ghost,
                    modifier = focus.bind("live_add"),
                )
                VSpace(D.Sm)
                TvText(
                    text = stringResource(R.string.settings_iptv_hint),
                    style = T.Caption,
                    color = C.Text3,
                )
            }
        }
    }

    RestoreFocusOnDialogClose(focus, keyEdit != null || liveSourceDraft != null)

    keyEdit?.let { edit ->
        var draft by remember(edit) { mutableStateOf(edit.value) }
        InputDialog(
            title = edit.label,
            label = edit.fieldLabel ?: stringResource(R.string.key_edit_field),
            value = draft,
            onValueChange = { draft = it },
            onConfirm = {
                val value = draft.trim()
                if (edit.validate?.invoke(value) == false) {
                    android.widget.Toast
                        .makeText(context, edit.invalidMessage.orEmpty(), android.widget.Toast.LENGTH_SHORT)
                        .show()
                } else {
                    onUpdateSettings { s -> edit.apply(s, value) }
                    keyEdit = null
                }
            },
            onDismiss = { keyEdit = null },
            // 文案必须与实际行为一致：
            // 凭证类——清空后保存会写进空串，creds() 因此回落到内置凭证；
            // URL 类（直播源）——清空后就是真空白，进直播页会拉不到，placeholder 单独说明。
            placeholder = edit.placeholder ?: stringResource(R.string.key_edit_placeholder),
        )
    }

    liveSourceDraft?.let { draft ->
        LiveSourceDialog(
            draft = draft,
            onDraftChange = { liveSourceDraft = it },
            onConfirm = {
                val url = draft.url.trim()
                // URL 必填：空的源加进去只会在刷新时白跑一次
                if (url.isNotBlank()) {
                    onUpdateSettings { s ->
                        // 同一个地址只保留一条：重复添加会让刷新时对同一份 M3U 拉两遍
                        val duplicated = s.liveCustomSources.any { it.url.trim() == url }
                        if (duplicated) {
                            s
                        } else {
                            s.copy(
                                liveCustomSources = s.liveCustomSources + LiveSource(
                                    id = draft.id,
                                    name = draft.name.trim(),
                                    url = url,
                                    domestic = draft.domestic,
                                ),
                            )
                        }
                    }
                    liveSourceDraft = null
                }
            },
            onDismiss = { liveSourceDraft = null },
        )
    }
}
