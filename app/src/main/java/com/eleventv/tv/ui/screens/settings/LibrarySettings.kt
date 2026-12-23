package com.eleventv.tv.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import com.eleventv.tv.R
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.JobState
import com.eleventv.tv.data.model.JobStatus
import com.eleventv.tv.data.model.scrapeInChinese
import com.eleventv.tv.ui.components.ChoiceRow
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
    libraryStorageFault: Boolean,
    entryCount: Int,
    scrapedCount: Int,
    unmatched: List<String>,
    onOpenHealth: () -> Unit,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onScan: () -> Unit,
    onStopScan: () -> Unit,
    onFullScan: () -> Unit,
    onScrapeAll: (Boolean) -> Unit,
    onClearScraped: () -> Unit,
    onExportNfo: suspend () -> com.eleventv.tv.data.model.AppText,
    onDiagnose: suspend () -> List<com.eleventv.tv.data.scrape.ScrapeDiagnostics.Item>,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val focus = rememberSettingsFocus()

    var keyEdit by remember { mutableStateOf<KeyEdit?>(null) }
    var clearingConfirm by remember { mutableStateOf(false) }
    var exportConfirm by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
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
                InfoRow(
                    label = stringResource(R.string.settings_library_storage),
                    value = stringResource(
                        if (libraryStorageFault) {
                            R.string.settings_library_storage_fallback
                        } else {
                            R.string.settings_library_storage_sqlite
                        },
                    ),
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
                VSpace(D.Md)
                TvButton(
                    modifier = focus.bind("action_library_health"),
                    onClick = onOpenHealth,
                    label = stringResource(R.string.settings_library_health_open),
                    icon = R.drawable.ic_info,
                    variant = TvButtonVariant.Ghost,
                )
                VSpace(D.Xs)
                TvText(
                    text = stringResource(R.string.settings_library_health_desc),
                    style = T.Caption,
                    color = C.Text3,
                    maxLines = 2,
                )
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
                ToggleRow(
                    modifier = focus.bind("toggle_deep_incremental"),
                    label = stringResource(R.string.settings_incremental_deep),
                    description = stringResource(R.string.settings_incremental_deep_desc),
                    checked = settings.incrementalDeepScan,
                    onToggle = { onUpdateSettings { s -> s.copy(incrementalDeepScan = !s.incrementalDeepScan) } },
                )
                ToggleRow(
                    modifier = focus.bind("toggle_nfo_import"),
                    label = stringResource(R.string.settings_nfo_import),
                    description = stringResource(R.string.settings_nfo_import_desc),
                    checked = settings.nfoImportEnabled,
                    onToggle = { onUpdateSettings { s -> s.copy(nfoImportEnabled = !s.nfoImportEnabled) } },
                )
                VSpace(D.Md)
                // M4 显式全量重扫：深层目录 TTL 复查可能把新片推迟到 TTL 到期才出现，
                // 这里给一个立刻核对所有层的入口；扫描进行中禁用（避免与增量快照并发写）。
                TvButton(
                    modifier = focus.bind("action_full_scan"),
                    onClick = onFullScan,
                    label = stringResource(R.string.settings_scan_full),
                    icon = R.drawable.ic_refresh,
                    variant = TvButtonVariant.Ghost,
                    enabled = !scanRunning,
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
                // 2.4.16：Bangumi 动漫刮削源（只对动漫条目生效，TMDB 没命中时也会先试它）
                ToggleRow(
                    modifier = focus.bind("toggle_bangumi_scrape"),
                    label = stringResource(R.string.settings_bangumi_scrape),
                    description = stringResource(R.string.settings_bangumi_scrape_desc),
                    checked = settings.bangumiScrapeEnabled,
                    onToggle = { onUpdateSettings { s -> s.copy(bangumiScrapeEnabled = !s.bangumiScrapeEnabled) } },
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

                VSpace(D.Md)
                // 刮削语言：管「新刮削进来的片名/简介是什么语言」，与「界面语言」互不影响
                ChoiceRow(
                    chipFocusModifier = { id -> focus.bind("choice_scrape_lang_$id") },
                    label = stringResource(R.string.settings_scrape_language),
                    // 三个选项名复用「界面语言」那三个键：语言名在哪个界面下都用本族写法
                    // （英文界面里也显示「简体中文」），这是语言选择器的通用惯例，
                    // 再复制一份同文案的键只会多两处要同步的地方
                    options = listOf(
                        "zh" to stringResource(R.string.lang_zh),
                        "zh-TW" to stringResource(R.string.lang_zh_tw),
                        "en" to stringResource(R.string.lang_en),
                    ),
                    selectedId = settings.scrapeLanguage,
                    onSelect = { id -> onUpdateSettings { s -> s.copy(scrapeLanguage = id) } },
                )
                VSpace(D.Sm)
                TvText(
                    stringResource(R.string.settings_scrape_language_desc),
                    style = T.Caption,
                    color = C.Text3,
                    // 与上面 ChoiceRow 的行内文字对齐（ChoiceRow 自己有 12dp 行内边距），
                    // 否则说明会顶到卡片左沿、看着像另一段的开头。两行兜住英文长句。
                    maxLines = 2,
                    modifier = Modifier.padding(start = D.Lg),
                )

                // 「优先中文标题」只在中文刮削时成立：非中文刮削下豆瓣的中文标题根本不会被拉，
                // 开关看着是开的却不起作用——所以这里连描述文案一起换成提示，并压暗整行。
                val zhScrape = settings.scrapeInChinese
                ToggleRow(
                    modifier = focus.bind("toggle_prefer_chinese"),
                    label = stringResource(R.string.settings_prefer_chinese),
                    description = stringResource(
                        if (zhScrape) {
                            R.string.settings_prefer_chinese_desc
                        } else {
                            R.string.settings_prefer_chinese_desc_disabled
                        },
                    ),
                    checked = settings.preferChineseTitle,
                    enabled = zhScrape,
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
                // 2.4.6：Fanart 图片 CDN（assets.fanart.tv）反代前缀。该域名常被 TLS 重置，
                // 把图片请求换到可达的反代即可让 Fanart 候选正常显示。
                val fanartImageLabel = stringResource(R.string.settings_fanart_image_base)
                KeyRow(
                    label = fanartImageLabel,
                    value = settings.fanartImageBaseUrl,
                    onEdit = {
                        keyEdit = KeyEdit(
                            label = fanartImageLabel,
                            value = settings.fanartImageBaseUrl,
                            fieldLabel = fanartImageLabel,
                            placeholder = keyValuePh,
                            apply = { s, v -> s.copy(fanartImageBaseUrl = v) },
                        )
                    },
                )
                // 2.4.8：/__sync 同步令牌（可选）。与 NAS 的 sync_token.txt 一致；
                // 留空则不带头（NAS 未配置令牌文件时也能工作）。
                val syncTokenLabel = stringResource(R.string.settings_image_sync_token)
                KeyRow(
                    label = syncTokenLabel,
                    value = settings.imageSyncToken,
                    onEdit = {
                        keyEdit = KeyEdit(
                            label = syncTokenLabel,
                            value = settings.imageSyncToken,
                            fieldLabel = syncTokenLabel,
                            placeholder = keyValuePh,
                            apply = { s, v -> s.copy(imageSyncToken = v) },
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
                VSpace(D.Lg)
                Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
                    val exportTitle = stringResource(R.string.settings_nfo_export)
                    TvButton(
                        modifier = focus.bind("action_export_nfo"),
                        onClick = { exportConfirm = true },
                        label = exportTitle,
                        icon = R.drawable.ic_metadata,
                        variant = TvButtonVariant.Ghost,
                        enabled = !exporting && entryCount > 0,
                        loading = exporting,
                    )
                }
            }
        }
    }

    RestoreFocusOnSettingsChange(focus, settings)
    RestoreFocusOnDialogClose(
        focus,
        keyEdit != null || clearingConfirm || exportConfirm || message != null || diagnosing || exporting,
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

    if (exportConfirm) {
        val exportTitle = stringResource(R.string.settings_nfo_export)
        ConfirmDialog(
            title = exportTitle,
            text = stringResource(R.string.settings_nfo_export_confirm),
            confirmLabel = exportTitle,
            onConfirm = {
                exportConfirm = false
                exporting = true
                scope.launch {
                    val result = onExportNfo()
                    exporting = false
                    message = exportTitle to result.resolveWith(res)
                }
            },
            onDismiss = { exportConfirm = false },
        )
    }

    message?.let { (title, text) ->
        MessageDialog(title = title, text = text, onDismiss = { message = null })
    }
}
