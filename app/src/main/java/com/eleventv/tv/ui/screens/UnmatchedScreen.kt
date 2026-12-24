package com.eleventv.tv.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import com.eleventv.tv.R
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.scrape.ScrapeFailure
import com.eleventv.tv.ui.components.SettingsCard
import com.eleventv.tv.ui.components.TvButton
import com.eleventv.tv.ui.components.TvButtonVariant
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.labelRes
import com.eleventv.tv.ui.resolve
import com.eleventv.tv.ui.screens.settings.SettingsSectionScaffold

/**
 * 未命中清单（2.4.17）：把「还没匹配到影视信息」的条目从设置页里的一段文本弹窗，
 * 升级成独立页面——每条能直接打开详情、重新匹配或单独重新刮削，不用再自己去详情页找。
 *
 * 数据全部来自现有状态：`library.entries.filterNot { it.scraped }` 与 `scrapeFailures`
 * （上一轮刮削的原因）；本页自己不发网络请求，操作全部回调给路由层复用现有入口
 * （详情页 / 重新匹配弹窗 / `scrapeOne` / `scrapeAll(false)`）。
 */
@Composable
fun UnmatchedScreen(
    entries: List<LibraryEntry>,
    reasons: Map<String, ScrapeFailure>,
    /** 批量/单条刮削进行中：禁用重新刮削按钮，避免重复点击排队 */
    scraping: Boolean,
    onOpenEntry: (String) -> Unit,
    onRematch: (String) -> Unit,
    onRescrape: (String) -> Unit,
    onRescrapeAll: () -> Unit,
    onBack: () -> Unit,
) {
    SettingsSectionScaffold(
        title = stringResource(R.string.settings_unmatched_title_fmt, entries.size),
        onBack = onBack,
    ) {
        item("unmatchedSummary") {
            SettingsCard(title = stringResource(R.string.settings_unmatched)) {
                TvText(
                    text = stringResource(
                        if (entries.isEmpty()) {
                            R.string.settings_unmatched_none
                        } else {
                            R.string.settings_unmatched_help
                        },
                    ),
                    style = T.Body2,
                    color = C.Text2,
                    maxLines = 4,
                )
                if (entries.isNotEmpty()) {
                    VSpace(D.Lg)
                    TvButton(
                        onClick = onRescrapeAll,
                        label = stringResource(R.string.settings_scrape_all),
                        icon = R.drawable.ic_scrape,
                        variant = TvButtonVariant.Primary,
                        enabled = !scraping,
                    )
                }
            }
        }

        itemsIndexed(entries, key = { _, entry -> entry.id }) { _, entry ->
            UnmatchedCard(
                entry = entry,
                failure = reasons[entry.id],
                scraping = scraping,
                onOpenEntry = onOpenEntry,
                onRematch = onRematch,
                onRescrape = onRescrape,
            )
        }
    }
}

@Composable
private fun UnmatchedCard(
    entry: LibraryEntry,
    failure: ScrapeFailure?,
    scraping: Boolean,
    onOpenEntry: (String) -> Unit,
    onRematch: (String) -> Unit,
    onRescrape: (String) -> Unit,
) {
    // 目录取第一层父目录名：与旧弹窗的口径一致（「目录：xxx」），过长路径不整串铺出来
    val dir = entry.files.firstOrNull()?.path
        ?.substringBeforeLast('/', "")
        ?.substringAfterLast('/')
        ?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.diag_root_dir)
    val reason = failure?.text()?.resolve() ?: stringResource(R.string.diag_no_reason)
    val kindLabel = stringResource(entry.kind.labelRes)
    SettingsCard(title = entry.rawTitle) {
        TvText(
            text = stringResource(R.string.unmatched_item_meta_fmt, reason, dir, kindLabel),
            style = T.Caption,
            color = C.Text3,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        VSpace(D.Lg)
        Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
            TvButton(
                onClick = { onOpenEntry(entry.id) },
                label = stringResource(R.string.unmatched_action_open),
                icon = R.drawable.ic_info,
                variant = TvButtonVariant.Ghost,
            )
            TvButton(
                onClick = { onRematch(entry.id) },
                label = stringResource(R.string.detail_rematch),
                icon = R.drawable.ic_refresh,
                variant = TvButtonVariant.Ghost,
            )
            TvButton(
                onClick = { onRescrape(entry.id) },
                label = stringResource(R.string.unmatched_action_rescrape),
                icon = R.drawable.ic_scrape,
                variant = TvButtonVariant.Ghost,
                enabled = !scraping,
            )
        }
    }
}
