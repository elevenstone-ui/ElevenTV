package com.eleventv.tv.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import com.eleventv.tv.R
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.JobState
import com.eleventv.tv.data.model.JobStatus
import com.eleventv.tv.ui.components.ConfirmDialog
import com.eleventv.tv.ui.components.InfoRow
import com.eleventv.tv.ui.components.InputDialog
import com.eleventv.tv.ui.components.MessageDialog
import com.eleventv.tv.ui.components.SettingsCard
import com.eleventv.tv.ui.components.ToggleRow
import com.eleventv.tv.ui.components.TvButton
import com.eleventv.tv.ui.components.TvButtonVariant
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.resolveWith
import kotlinx.coroutines.launch

/**
 * 媒体库（规范 3.6 第 2 类）：库状态、扫描规则、刮削设置、刮削操作。
 *
 * 内容比一个屏还长，所以拆成五张独立卡片（每张一个 LazyColumn item）。
 * **必须是独立 item**：LazyColumn 的滚动以 item 为单位，单个 item 高于视口时，
 * bringIntoView 没法把「item 内部靠下的节点」滚进视野，焦点系统按 ↓ 会直接跳过它们
 * ——表现为「下面的按钮焦点上不去」。2.2.0 在「刮削操作」上踩过这个坑。
 */
@Composable
fun LibrarySettings(
    settings: AppSettings,
    scanJob: JobState,
    scrapeJob: JobState,
    entryCount: Int,
    scrapedCount: Int,
    unmatched: List<String>,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onScan: () -> Unit,
    onStopScan: () -> Unit,
    onScrapeAll: (Boolean) -> Unit,
    onClearScraped: () -> Unit,
    onDiagnose: suspend () -> List<com.eleventv.tv.data.scrape.ScrapeDiagnostics.Item>,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val focus = rememberSettingsFocus()

    var keyEdit by remember { mutableStateOf<KeyEdit?>(null) }
    var clearingConfirm by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<Pair<String, String>?>(null) }
    var diagnosing by remember { mutableStateOf(false) }

    val scanRunning = scanJob.status == JobStatus.Running
    val scrapeRunning = scrapeJob.status == JobStatus.Running

    // 协程 / lambda 里不能用 stringResource，先把要拼的文案取好
    val colon = stringResource(R.string.common_colon)
    // 诊断结果在协程里拼（拿不到组合上下文），先把当前语言的 Resources 取出来
    val res = LocalResources.current
    val diagnoseTitle = stringResource(R.string.settings_diagnose_title)
    val unmatchedTitle = stringResource(R.string.settings_unmatched_title_fmt, unmatched.size)
    val unmatchedNone = stringResource(R.string.settings_unmatched_none)
    val unmatchedHelp = stringResource(R.string.settings_unmatched_help)
    val sep = enumSeparator()

    val keyValueLabel = stringResource(R.string.key_edit_field)
    val keyValuePh = stringResource(R.string.key_edit_placeholder)


    SettingsSectionScaffold(
        title = stringResource(R.string.settings_cat_library),
        onBack = onBack,
    ) {
        // ---------------- 库状态 ----------------
        item("library") {
            SettingsCard(title = stringResource(R.string.settings_library_state)) {
                InfoRow(
                    label = stringResource(R.string.settings_library_entries),
                    value = stringResource(R.string.settings_library_entries_value_fmt, entryCount),
                )
                InfoRow(
                    label = stringResource(R.string.settings_library_scraped),
                    value = "$scrapedCount / $entryCount",
                )

                VSpace(D.Md)
                JobLine(scanJob, stringResource(R.string.settings_job_scan), C.Mint)
                JobLine(scrapeJob, stringResource(R.string.settings_job_scrape), C.Brand)

                VSpace(D.Xl)
                Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
                    // 扫描进行中把这个按钮变成「停止扫描」：TvButton 的 loading 会
                    // 吞掉点击、enabled=false 会让它不可聚焦，所以运行时必须
                    // loading=false / enabled=true，否则遥控器根本按不到停止。
                    TvButton(
                        modifier = focus.bind("action_scan"),
                        onClick = if (scanRunning) onStopScan else onScan,
                        label = stringResource(
                            if (scanRunning) R.string.settings_scan_stop else R.string.settings_scan_start,
                        ),
                        icon = if (scanRunning) R.drawable.ic_close else R.drawable.ic_scan,
                        enabled = true,
                        loading = false,
                    )
                    TvButton(
                        modifier = focus.bind("action_scrape_pending"),
                        onClick = { onScrapeAll(false) },
                        label = stringResource(R.string.settings_scrape_pending),
                        icon = R.drawable.ic_scrape,
                        variant = TvButtonVariant.Ghost,
                        enabled = !scrapeRunning && entryCount > 0,
                        loading = scrapeRunning,
                    )
                    TvButton(
                        modifier = focus.bind("action_scrape_all"),
                        onClick = { onScrapeAll(true) },
                        label = stringResource(R.string.settings_scrape_all),
                        icon = R.drawable.ic_refresh,
                        variant = TvButtonVariant.Ghost,
                        enabled = !scrapeRunning && entryCount > 0,
                    )
                }
            }
        }

        // ---------------- 扫描规则 ----------------
        item("scanRules") {
            SettingsCard(title = stringResource(R.string.settings_scan_rules)) {
                InfoRow(
                    label = stringResource(R.string.settings_min_file_size),
                    value = stringResource(
                        R.string.settings_min_file_size_value_fmt,
                        settings.minFileSizeMb,
                    ),
                )
                InfoRow(
                    label = stringResource(R.string.settings_extensions),
                    value = settings.videoExtensions.joinToString(sep),
                    valueMaxLines = Int.MAX_VALUE,
                )
                VSpace(D.Md)
                ToggleRow(
                    modifier = focus.bind("toggle_auto_scan"),
                    label = stringResource(R.string.settings_auto_scan),
                    // 与实现一致：每次打开 App 扫一次（不是「库为空时才扫」）。
                    // 改服务器不会触发重扫，需要手动点「重新扫描」。
                    description = stringResource(R.string.settings_auto_scan_desc),
                    checked = settings.autoScanOnStart,
                    onToggle = { onUpdateSettings { s -> s.copy(autoScanOnStart = !s.autoScanOnStart) } },
                )
                ToggleRow(
                    modifier = focus.bind("toggle_incremental"),
                    label = stringResource(R.string.settings_incremental),
                    description = stringResource(R.string.settings_incremental_desc),
                    checked = settings.incrementalScan,
                    onToggle = { onUpdateSettings { s -> s.copy(incrementalScan = !s.incrementalScan) } },
                )
            }
        }

        // ---------------- 刮削（基础开关） ----------------
        item("scrape") {
            SettingsCard(title = stringResource(R.string.settings_scrape)) {
                ToggleRow(
                    modifier = focus.bind("toggle_scrape_enabled"),
                    label = stringResource(R.string.settings_scrape_enabled),
                    description = stringResource(R.string.settings_scrape_enabled_desc),
                    checked = settings.scrapeEnabled,
                    onToggle = { onUpdateSettings { s -> s.copy(scrapeEnabled = !s.scrapeEnabled) } },
                )
                ToggleRow(
                    modifier = focus.bind("toggle_scrape_after_scan"),
                    label = stringResource(R.string.settings_scrape_after_scan),
                    description = stringResource(R.string.settings_scrape_after_scan_desc),
                    checked = settings.autoScrapeAfterScan,
                    onToggle = { onUpdateSettings { s -> s.copy(autoScrapeAfterScan = !s.autoScrapeAfterScan) } },
                )
                ToggleRow(
                    modifier = focus.bind("toggle_scrape_poster"),
                    label = stringResource(R.string.settings_scrape_poster),
                    description = stringResource(R.string.settings_scrape_poster_desc),
                    checked = settings.scrapePoster,
                    onToggle = { onUpdateSettings { s -> s.copy(scrapePoster = !s.scrapePoster) } },
                )
                ToggleRow(
                    modifier = focus.bind("toggle_scrape_backdrop"),
                    label = stringResource(R.string.settings_scrape_backdrop),
                    description = stringResource(R.string.settings_scrape_backdrop_desc),
                    checked = settings.scrapeBackdrop,
                    onToggle = { onUpdateSettings { s -> s.copy(scrapeBackdrop = !s.scrapeBackdrop) } },
                )
            }
        }

        // ---------------- 刮削内容与凭证 ----------------
        item("scrapeDetail") {
            SettingsCard(title = stringResource(R.string.settings_scrape_content)) {
                ToggleRow(
                    modifier = focus.bind("toggle_scrape_season"),
                    label = stringResource(R.string.settings_scrape_season),
                    description = stringResource(R.string.settings_scrape_season_desc),
                    checked = settings.scrapeSeasonOverview,
                    onToggle = { onUpdateSettings { s -> s.copy(scrapeSeasonOverview = !s.scrapeSeasonOverview) } },
                )
                ToggleRow(
                    modifier = focus.bind("toggle_scrape_episode"),
                    label = stringResource(R.string.settings_scrape_episode),
                    description = stringResource(R.string.settings_scrape_episode_desc),
                    checked = settings.scrapeEpisodeOverview,
                    onToggle = { onUpdateSettings { s -> s.copy(scrapeEpisodeOverview = !s.scrapeEpisodeOverview) } },
                )
                ToggleRow(
                    modifier = focus.bind("toggle_prefer_chinese"),
                    label = stringResource(R.string.settings_prefer_chinese),
                    description = stringResource(R.string.settings_prefer_chinese_desc),
                    checked = settings.preferChineseTitle,
                    onToggle = { onUpdateSettings { s -> s.copy(preferChineseTitle = !s.preferChineseTitle) } },
                )

                VSpace(D.Lg)
                val tmdbLabel = stringResource(R.string.settings_key_tmdb)
                val tmdbTokenLabel = stringResource(R.string.settings_key_tmdb_token)
                val fanartLabel = stringResource(R.string.settings_key_fanart)
                KeyRow(
                    label = tmdbLabel,
                    value = settings.tmdbApiKey,
                    onEdit = {
                        keyEdit = KeyEdit(
                            label = tmdbLabel,
                            value = settings.tmdbApiKey,
                            fieldLabel = keyValueLabel,
                            placeholder = keyValuePh,
                            apply = { s, v -> s.copy(tmdbApiKey = v) },
                        )
                    },
                )
                KeyRow(
                    label = tmdbTokenLabel,
                    value = settings.tmdbReadToken,
                    onEdit = {
                        keyEdit = KeyEdit(
                            label = tmdbTokenLabel,
                            value = settings.tmdbReadToken,
                            fieldLabel = keyValueLabel,
                            placeholder = keyValuePh,
                            apply = { s, v -> s.copy(tmdbReadToken = v) },
                        )
                    },
                )
                KeyRow(
                    label = fanartLabel,
                    value = settings.fanartApiKey,
                    onEdit = {
                        keyEdit = KeyEdit(
                            label = fanartLabel,
                            value = settings.fanartApiKey,
                            fieldLabel = keyValueLabel,
                            placeholder = keyValuePh,
                            apply = { s, v -> s.copy(fanartApiKey = v) },
                        )
                    },
                )
            }
        }

        // ---------------- 刮削操作 ----------------
        item("scrapeOps") {
            SettingsCard(title = stringResource(R.string.settings_scrape_ops)) {
                val imageBaseLabel = stringResource(R.string.settings_image_base)
                KeyRow(
                    label = imageBaseLabel,
                    value = settings.imageBaseUrl,
                    onEdit = {
                        keyEdit = KeyEdit(
                            label = imageBaseLabel,
                            value = settings.imageBaseUrl,
                            fieldLabel = imageBaseLabel,
                            placeholder = keyValuePh,
                            apply = { s, v -> s.copy(imageBaseUrl = v) },
                        )
                    },
                )
                ToggleRow(
                    modifier = focus.bind("toggle_prefer_douban"),
                    label = stringResource(R.string.settings_prefer_douban),
                    description = stringResource(R.string.settings_prefer_douban_desc),
                    checked = settings.preferDoubanPoster,
                    onToggle = {
                        onUpdateSettings { s -> s.copy(preferDoubanPoster = !s.preferDoubanPoster) }
                    },
                )
                VSpace(D.Lg)
                Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
                    TvButton(
                        modifier = focus.bind("action_diagnose"),
                        onClick = {
                            diagnosing = true
                            scope.launch {
                                val items = onDiagnose()
                                diagnosing = false
                                message = diagnoseTitle to items.joinToString("\n") {
                                    (if (it.ok) "✓ " else "✗ ") +
                                        it.name.resolveWith(res) + colon + it.detail.resolveWith(res)
                                }
                            }
                        },
                        label = stringResource(R.string.settings_diagnose),
                        icon = R.drawable.ic_globe,
                        variant = TvButtonVariant.Ghost,
                        enabled = !diagnosing,
                        loading = diagnosing,
                    )
                    TvButton(
                        modifier = focus.bind("action_clear_scraped"),
                        onClick = { clearingConfirm = true },
                        label = stringResource(R.string.settings_clear_scraped),
                        icon = R.drawable.ic_close,
                        variant = TvButtonVariant.Ghost,
                        enabled = scrapedCount > 0,
                    )
                    TvButton(
                        modifier = focus.bind("action_unmatched"),
                        onClick = {
                            message = unmatchedTitle to
                                if (unmatched.isEmpty()) {
                                    unmatchedNone
                                } else {
                                    unmatchedHelp + "\n\n" +
                                        unmatched.joinToString("\n") { "· $it" }
                                }
                        },
                        label = stringResource(R.string.settings_unmatched),
                        icon = R.drawable.ic_metadata,
                        variant = TvButtonVariant.Ghost,
                    )
                }
            }
        }
    }

    RestoreFocusOnSettingsChange(focus, settings)
    RestoreFocusOnDialogClose(
        focus,
        keyEdit != null || clearingConfirm || message != null || diagnosing,
    )

    keyEdit?.let { edit ->
        var draft by remember(edit) { mutableStateOf(edit.value) }
        InputDialog(
            title = edit.label,
            label = edit.fieldLabel ?: keyValueLabel,
            value = draft,
            onValueChange = { draft = it },
            onConfirm = {
                onUpdateSettings { s -> edit.apply(s, draft.trim()) }
                keyEdit = null
            },
            onDismiss = { keyEdit = null },
            placeholder = edit.placeholder ?: keyValuePh,
        )
    }

    if (clearingConfirm) {
        ConfirmDialog(
            title = stringResource(R.string.settings_clear_scraped),
            text = stringResource(R.string.settings_clear_confirm_text),
            confirmLabel = stringResource(R.string.common_clear),
            danger = true,
            onConfirm = {
                onClearScraped()
                clearingConfirm = false
            },
            onDismiss = { clearingConfirm = false },
        )
    }

    message?.let { (title, text) ->
        MessageDialog(title = title, text = text, onDismiss = { message = null })
    }
}
