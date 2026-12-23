package com.eleventv.tv.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.eleventv.tv.R
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.Decoder
import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.ui.ContentEntryTarget
import com.eleventv.tv.ui.LocalNavFocus
import com.eleventv.tv.ui.components.SettingsTile
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.screens.settings.labelRes
import com.eleventv.tv.ui.upToNavTab
import androidx.compose.ui.platform.LocalResources

/** 七个分类的 id。字符串而不是枚举：`Screen.SettingsSection(id)` 要在重建后仍然稳定 */
object SettingsSectionId {
    const val PLAYBACK = "playback"
    const val LIBRARY = "library"
    const val STORAGE = "storage"
    const val IPTV = "iptv"
    const val APPEARANCE = "appearance"
    const val BACKUP = "backup"
    const val ABOUT = "about"

    /** 2.4.0：从媒体库 / 网络与存储二级页进入的健康子页（仍属设置栈，返回回到来源页） */
    const val LIBRARY_HEALTH = "library_health"
    const val STORAGE_HEALTH = "storage_health"

    /** 2.4.12：使用帮助与问题反馈（从「关于 ElevenTV」进入的子页） */
    const val HELP = "help"
}

/**
 * 设置首页：七张分类卡片（规范 3.6）。
 *
 * ## 为什么从「一页长列表」改成「分类卡片 → 二级页」
 *
 * 2.2.4 之前所有设置挤在一页，十个分组顺次排下来要按十几次方向键才能到底，
 * 而且每组之间没有边界感；规范 3.6 明确要求「分类卡片式布局，常用选项放在第一层，
 * 高级设置放在二级页面」。现在第一层一屏看全，进去只有该分类的内容。
 *
 * ## 摘要为什么不是装饰
 *
 * 卡片上那一行（`1,234 部 · 已刮削 1,100`、`2 台服务器`）是进页面前唯一的判断依据。
 * 没有它，用户为了确认「到底扫没扫到」就得多进一次媒体库页。
 *
 * ## 焦点
 *
 * 顶部菜单↓ 要落到第一张卡（`ContentEntryTarget.FIRST_BUTTON`，requester 直接复用
 * `navFocus.contentEntry`，一个节点只能挂一个 requester）；从二级页返回时按
 * [focusId] 把焦点还给刚进的那张卡。
 */
@Composable
fun SettingsScreen(
    servers: List<SmbServer>,
    settings: AppSettings,
    entryCount: Int,
    scrapedCount: Int,
    onOpenSection: (String) -> Unit,
    /** 从二级页返回时要聚焦的分类 id；null 表示不需要 */
    focusId: String?,
    onFocusHandled: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val navFocus = LocalNavFocus.current
    val ownRequesters = remember { mutableMapOf<String, FocusRequester>() }

    // 首卡承担「菜单↓」的入口，复用 contentEntry；其余卡用自己的 requester
    fun requesterFor(id: String): FocusRequester =
        if (id == SettingsSectionId.PLAYBACK &&
            navFocus?.contentEntryTarget == ContentEntryTarget.FIRST_BUTTON
        ) {
            navFocus.contentEntry
        } else {
            ownRequesters.getOrPut(id) { FocusRequester() }
        }

    LaunchedEffect(focusId) {
        val id = focusId ?: return@LaunchedEffect
        val req = requesterFor(id)
        // 逐帧重试：换页时内容树整体重建，首帧 requester 可能还没绑定到新节点
        for (attempt in 0 until 4) {
            withFrameNanos { }
            if (runCatching { req.requestFocus() }.isSuccess) break
        }
        onFocusHandled()
    }

    val res = LocalResources.current
    val decoderSummary = res.getString(settings.decoder.labelRes)
    val langSummary = when (settings.uiLanguage) {
        "zh" -> stringResource(R.string.lang_zh)
        "zh-TW" -> stringResource(R.string.lang_zh_tw)
        "en" -> stringResource(R.string.lang_en)
        else -> stringResource(R.string.lang_auto)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(C.Ink0)
            .padding(horizontal = D.ScreenPaddingX),
    ) {
        Spacer(Modifier.height(D.Xl))
        TvText(stringResource(R.string.settings_title), style = T.PageTitle, color = C.Text1)
        Spacer(Modifier.height(D.Xs))
        TvText(stringResource(R.string.settings_subtitle), style = T.Body2, color = C.Text3)
        Spacer(Modifier.height(D.X2l))

        // 第一行：播放 / 媒体库 / 网络与存储 / IPTV。按↑交还顶部菜单的「设置」
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .upToNavTab(),
            horizontalArrangement = Arrangement.spacedBy(D.RowGap),
        ) {
            Entry(
                id = SettingsSectionId.PLAYBACK,
                title = stringResource(R.string.settings_cat_playback),
                summary = stringResource(R.string.settings_sum_playback_fmt, decoderSummary),
                icon = R.drawable.ic_play,
                requester = requesterFor(SettingsSectionId.PLAYBACK),
                onOpen = onOpenSection,
            )
            Entry(
                id = SettingsSectionId.LIBRARY,
                title = stringResource(R.string.settings_cat_library),
                // 计数走 plurals：英文 1 title / 2 titles，中文恒为 other
                summary = stringResource(
                    R.string.settings_sum_library_fmt,
                    pluralStringResource(R.plurals.settings_titles_count, entryCount, entryCount),
                    pluralStringResource(R.plurals.settings_scraped_count, scrapedCount, scrapedCount),
                ),
                icon = R.drawable.ic_library,
                requester = requesterFor(SettingsSectionId.LIBRARY),
                onOpen = onOpenSection,
            )
            Entry(
                id = SettingsSectionId.STORAGE,
                title = stringResource(R.string.settings_cat_storage),
                summary = if (servers.isEmpty()) {
                    stringResource(R.string.settings_sum_storage_empty)
                } else {
                    pluralStringResource(R.plurals.settings_servers_count, servers.size, servers.size)
                },
                icon = R.drawable.ic_storage,
                requester = requesterFor(SettingsSectionId.STORAGE),
                onOpen = onOpenSection,
            )
            Entry(
                id = SettingsSectionId.IPTV,
                title = stringResource(R.string.settings_cat_iptv),
                summary = pluralStringResource(
                    R.plurals.settings_sources_count,
                    settings.liveCustomSources.size,
                    settings.liveCustomSources.size,
                ),
                icon = R.drawable.ic_globe,
                requester = requesterFor(SettingsSectionId.IPTV),
                onOpen = onOpenSection,
            )
        }

        Spacer(Modifier.height(D.RowGap))

        // 第二行：外观 / 备份 / 关于 + 一个空位（保持与上一行等宽的四列）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            horizontalArrangement = Arrangement.spacedBy(D.RowGap),
        ) {
            Entry(
                id = SettingsSectionId.APPEARANCE,
                title = stringResource(R.string.settings_cat_appearance),
                summary = langSummary,
                icon = R.drawable.ic_appearance,
                requester = requesterFor(SettingsSectionId.APPEARANCE),
                onOpen = onOpenSection,
            )
            Entry(
                id = SettingsSectionId.BACKUP,
                title = stringResource(R.string.settings_cat_backup),
                summary = stringResource(R.string.settings_sum_backup_desc),
                icon = R.drawable.ic_folder,
                requester = requesterFor(SettingsSectionId.BACKUP),
                onOpen = onOpenSection,
            )
            Entry(
                id = SettingsSectionId.ABOUT,
                title = stringResource(R.string.settings_cat_about),
                summary = stringResource(
                    R.string.settings_sum_about_fmt,
                    com.eleventv.tv.BuildConfig.VERSION_NAME,
                ),
                // 这里不能用 ic_logo_mark：它是彩色渐变 + 白色双竖条的品牌标，
                // 而卡片图标统一 tint 成 Text2 —— 渐变被压成纯色后，底板的圆角方块
                // 和两条竖条同色，整个图标就成了一块实心方块，看不出任何含义。
                // 品牌标只留在「关于」页里（BrandLogo 不做 tint）。
                icon = R.drawable.ic_info,
                requester = requesterFor(SettingsSectionId.ABOUT),
                onOpen = onOpenSection,
            )
            Spacer(Modifier.weight(1f))
        }

        // 底部留白：叠在 BottomCenter 的 KeyHintBar（28dp）与电视过扫描。
        // 100 → 56：卡片标题允许两行（英文「Appearance & Language」一行放不下），
        // 每张要多占约 22dp，这 44dp 正好还回去，两行卡片仍然「一屏看全、不用滚」。
        Spacer(Modifier.height(56.dp))
    }
}

@Composable
private fun RowScope.Entry(
    id: String,
    title: String,
    summary: String,
    icon: Int,
    requester: FocusRequester,
    onOpen: (String) -> Unit,
) {
    SettingsTile(
        modifier = Modifier.weight(1f),
        title = title,
        summary = summary,
        icon = icon,
        requester = requester,
        onClick = { onOpen(id) },
    )
}
