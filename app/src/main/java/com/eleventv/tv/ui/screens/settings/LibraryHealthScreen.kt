package com.eleventv.tv.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.eleventv.tv.R
import com.eleventv.tv.data.health.HealthSeverity
import com.eleventv.tv.data.health.LibraryHealthIssue
import com.eleventv.tv.data.health.LibraryHealthKind
import com.eleventv.tv.data.health.LibraryHealthReport
import com.eleventv.tv.data.model.text
import com.eleventv.tv.ui.components.SettingsCard
import com.eleventv.tv.ui.components.TvButton
import com.eleventv.tv.ui.components.TvButtonVariant
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.resolve

/**
 * 媒体库健康中心（2.4.0）：只读聚合现有问题信号，按严重级别分组展示。
 *
 * - 计算全部在仓储后台派生（[LibraryHealthReport]），本页不发网络请求、不自动改写条目；
 * - 条目类问题提供「去处理」跳到详情页（详情页已有重刮 / 重新匹配入口），
 *   全局问题在顶部提供「重新扫描」「刮削未完成」两个复用现有流程的动作；
 * - 手动锁定匹配（matchLocked）与 NFO 导入条目不会被当作未匹配，也不自动修正。
 */
@Composable
fun LibraryHealthScreen(
    report: LibraryHealthReport,
    onOpenEntry: (String) -> Unit,
    onScan: () -> Unit,
    onScrapeAll: (Boolean) -> Unit,
    onBack: () -> Unit,
) {
    val res = androidx.compose.ui.platform.LocalResources.current
    SettingsSectionScaffold(
        title = stringResource(R.string.health_title),
        onBack = onBack,
    ) {
        item("healthSummary") {
            SettingsCard(title = stringResource(R.string.health_title)) {
                TvText(
                    text = stringResource(
                        R.string.health_summary_fmt,
                        report.totalEntries,
                        report.criticalCount,
                        report.suggestionCount,
                        report.infoCount,
                    ),
                    style = T.Body2,
                    color = C.Text1,
                    maxLines = 2,
                )
                if (report.isHealthy) {
                    VSpace(D.Md)
                    TvText(
                        text = stringResource(R.string.health_all_ok),
                        style = T.Body2,
                        color = C.Mint,
                        maxLines = 2,
                    )
                }
                VSpace(D.Lg)
                Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
                    TvButton(
                        onClick = onScan,
                        label = stringResource(R.string.health_action_rescan),
                        icon = R.drawable.ic_scan,
                        variant = TvButtonVariant.Primary,
                        enabled = report.totalEntries > 0 || report.countOf(LibraryHealthKind.SCAN_FAILED) > 0,
                    )
                    TvButton(
                        onClick = { onScrapeAll(false) },
                        label = stringResource(R.string.health_action_scrape),
                        icon = R.drawable.ic_scrape,
                        variant = TvButtonVariant.Ghost,
                        enabled = report.totalEntries > 0,
                    )
                }
            }
        }

        for (severity in HealthSeverity.entries) {
            val issues = report.issuesOf(severity)
            if (issues.isEmpty()) continue
            item("healthHeader_${severity.name}") {
                val title = when (severity) {
                    HealthSeverity.CRITICAL ->
                        stringResource(R.string.health_section_critical_fmt, issues.size)
                    HealthSeverity.SUGGESTION ->
                        stringResource(R.string.health_section_suggestion_fmt, issues.size)
                    HealthSeverity.INFO ->
                        stringResource(R.string.health_section_info_fmt, issues.size)
                }
                val color = when (severity) {
                    HealthSeverity.CRITICAL -> C.Error
                    HealthSeverity.SUGGESTION -> C.Gold
                    HealthSeverity.INFO -> C.Text2
                }
                TvText(title, style = T.SectionTitle, color = color)
            }
            itemsIndexed(
                items = issues,
                key = { index, issue ->
                    "${severity.name}-${issue.kind.name}-${issue.entryId ?: "global"}-$index"
                },
            ) { _, issue ->
                HealthIssueCard(issue, onOpenEntry, res)
            }
        }
    }
}

@Composable
private fun HealthIssueCard(
    issue: LibraryHealthIssue,
    onOpenEntry: (String) -> Unit,
    res: android.content.res.Resources,
) {
    val kindText = issue.failureCategory
        ?.let { com.eleventv.tv.data.model.text(it.label).resolve() }
        .orEmpty()
    val description = when (issue.kind) {
        LibraryHealthKind.STORAGE_FAULT -> ""
        LibraryHealthKind.SCAN_FAILED -> ""
        LibraryHealthKind.SCAN_FAILED_DIRS -> ""
        LibraryHealthKind.UNMATCHED -> stringResource(R.string.health_kind_unmatched)
        LibraryHealthKind.SCRAPE_FAILED ->
            if (kindText.isNotEmpty()) {
                stringResource(R.string.health_kind_scrape_failed_fmt, kindText)
            } else {
                stringResource(R.string.health_kind_scrape_failed)
            }
        LibraryHealthKind.WAITING_REMATCH -> stringResource(R.string.health_kind_waiting_rematch)
        LibraryHealthKind.MISSING_POSTER -> stringResource(R.string.health_kind_missing_poster)
        LibraryHealthKind.MISSING_BACKDROP -> stringResource(R.string.health_kind_missing_backdrop)
        LibraryHealthKind.EPISODE_GAP -> stringResource(
            R.string.health_kind_episode_gap_fmt,
            issue.expected,
            issue.actual,
            issue.missing,
        )
        LibraryHealthKind.EPISODE_UNKNOWN ->
            stringResource(R.string.health_kind_episode_unknown_fmt, issue.missing)
        LibraryHealthKind.DUPLICATE_CANDIDATE ->
            stringResource(R.string.health_kind_duplicate_fmt, issue.missing)
    }
    val title = when (issue.kind) {
        LibraryHealthKind.STORAGE_FAULT -> res.getString(R.string.health_kind_storage_fault)
        LibraryHealthKind.SCAN_FAILED -> res.getString(R.string.health_kind_scan_failed)
        LibraryHealthKind.SCAN_FAILED_DIRS ->
            res.getString(R.string.health_kind_scan_dir_fmt, issue.title)
        else -> issue.title
    }
    SettingsCard(title = title) {
        if (description.isNotEmpty()) {
            TvText(
                text = description,
                style = T.Body2,
                color = C.Text2,
                maxLines = 3,
            )
        }
        val entryId = issue.entryId
        if (entryId != null) {
            VSpace(D.Lg)
            TvButton(
                onClick = { onOpenEntry(entryId) },
                label = stringResource(R.string.health_issue_open),
                icon = R.drawable.ic_info,
                variant = TvButtonVariant.Ghost,
            )
        }
    }
}
