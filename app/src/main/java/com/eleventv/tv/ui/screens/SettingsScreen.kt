package com.eleventv.tv.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.eleventv.tv.BuildConfig
import com.eleventv.tv.R
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.Decoder
import com.eleventv.tv.data.model.JobState
import com.eleventv.tv.data.model.JobStatus
import com.eleventv.tv.data.model.LiveSource
import com.eleventv.tv.data.model.MediaRoot
import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.model.StorageProtocol
import com.eleventv.tv.ui.components.BrandLogo
import com.eleventv.tv.ui.components.BrandWordmark
import com.eleventv.tv.ui.components.ChoiceRow
import com.eleventv.tv.ui.components.ConfirmDialog
import com.eleventv.tv.ui.components.InfoRow
import com.eleventv.tv.ui.components.InputDialog
import com.eleventv.tv.ui.components.MessageDialog
import com.eleventv.tv.ui.components.ProtocolPicker
import com.eleventv.tv.ui.components.SettingsCard
import com.eleventv.tv.ui.components.SubtitlePreview
import com.eleventv.tv.ui.components.ToggleRow
import com.eleventv.tv.ui.components.TvButton
import com.eleventv.tv.ui.components.TvButtonVariant
import com.eleventv.tv.ui.components.TvDialog
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.TvTextField
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.ContentEntryTarget
import com.eleventv.tv.ui.LocalNavFocus
import com.eleventv.tv.ui.TimeAgo
import com.eleventv.tv.ui.upToNavTab
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.LocalDarkTheme
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.design.focusRing
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * 设置页。
 *
 * 所有写操作都通过 [onUpdateSettings] 的 transform 走仓储，页面不持有配置副本——
 * 一边扫描一边改设置时，两处状态必须始终是同一份。
 */
@Composable
fun SettingsScreen(
    servers: List<SmbServer>,
    settings: AppSettings,
    scanJob: JobState,
    scrapeJob: JobState,
    entryCount: Int,
    scrapedCount: Int,
    /** 未刮削条目的原始标题，供「未命中清单」对话框取证 */
    unmatched: List<String>,
    onTest: suspend (SmbServer) -> Result<SmbServer>,
    /** 测速：连通性成功后顺带下载一段真实文件算下载速度（MB/s），测不出返回 null */
    onMeasureThroughput: suspend (SmbServer) -> com.eleventv.tv.data.model.ThroughputSample?,
    onSaveServer: (SmbServer) -> Unit,
    onDeleteServer: (String) -> Unit,
    onScan: () -> Unit,
    /** 停止当前扫描；运行时「扫描媒体库」按钮会变成「停止扫描」并调用它 */
    onStopScan: () -> Unit,
    onScrapeAll: (Boolean) -> Unit,
    onClearScraped: () -> Unit,
    onDiagnose: suspend () -> List<com.eleventv.tv.data.scrape.ScrapeDiagnostics.Item>,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    /** 数据备份：列出现有 zip / 导出 / 只读校验 / 校验并恢复 */
    onListBackups: () -> List<com.eleventv.tv.data.store.BackupFile>,
    onExportBackup: suspend (String) -> com.eleventv.tv.data.store.ExportResult,
    onInspectBackup: (String) -> com.eleventv.tv.data.store.InspectResult,
    onRestoreBackup: suspend (String) -> com.eleventv.tv.data.store.RestoreResult,
    backupDir: String,
    /**
     * 切界面语言。实现方（App.kt）会先 `updateSettings` 把新值落盘、再 `Activity.recreate()`——
     * recreate 触发 `attachBaseContext` 重读 `settings.json`，整树用新 locale 重组。
     * 传空 lambda 也能编译（例如预览态），只是切了没反应。
     */
    onUiLanguageChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()

    var editor by remember { mutableStateOf<SmbServer?>(null) }
    var editorOpen by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<SmbServer?>(null) }
    var clearingConfirm by remember { mutableStateOf(false) }
    var keyEdit by remember { mutableStateOf<KeyEdit?>(null) }
    /** 正在新增/编辑的自定义直播源；null = 不显示对话框 */
    var liveSourceDraft by remember { mutableStateOf<LiveSourceDraft?>(null) }
    var message by remember { mutableStateOf<Pair<String, String>?>(null) }
    var diagnosing by remember { mutableStateOf(false) }
    // ---- 数据备份 UI 状态 ----
    /** 当前备份列表；导出/恢复后刷新 */
    var backups by remember { mutableStateOf(onListBackups()) }
    /** 正在选中待恢复的备份（先只读校验，弹确认框） */
    var restoreCandidate by remember { mutableStateOf<Pair<String, com.eleventv.tv.data.store.InspectResult>?>(null) }
    var exporting by remember { mutableStateOf(false) }
    /** 正在做「连接 + 测速」的那台服务器；它的测试按钮会变「测速中…」并禁用 */
    var testingServerId by remember { mutableStateOf<String?>(null) }

    // Keystore 可用性：seal 不可用时服务器密码会以明文写进 servers.json（见 SecretBox 降级策略）。
    // 探测含一次真实加解密往返，只在首组缓存，避免重组时反复跑。
    val keystoreUnavailable = remember { !com.eleventv.tv.data.store.SecretBox.isAvailable() }

    // ---- 焦点记忆（问题2）----
    // 设置页按钮点击后会更新 settings（StateFlow），触发 AppRoot 整树重组；LazyColumn
    // 的 item 被重建，焦点随之丢失并落到组合最靠前的顶部菜单。这里为每个交互控件分配
    // 一个稳定的 FocusRequester，控件获得焦点时记下它的 key，重组/弹窗关闭后统一还回去，
    // 焦点就停在用户刚点过的按钮上。
    val focusRegistry = remember { mutableMapOf<String, FocusRequester>() }
    val navFocus = LocalNavFocus.current
    fun requesterOf(key: String): FocusRequester = when {
        // 设置页的内容入口 = 媒体库卡第一个按钮。菜单按↓落这里，才能逐项↓滚动到下面的卡片。
        // 一个节点只能挂一个 requester，所以直接复用 contentEntry，不再另挂 registry 的。
        key == "action_btn_1" && navFocus?.contentEntryTarget == ContentEntryTarget.FIRST_BUTTON ->
            navFocus.contentEntry
        else -> focusRegistry.getOrPut(key) { FocusRequester() }
    }
    var lastFocusKey by remember { mutableStateOf<String?>(null) }
    fun focusOf(key: String): Modifier = Modifier
        .focusRequester(requesterOf(key))
        .onFocusChanged { if (it.isFocused) lastFocusKey = key }

    val scanRunning = scanJob.status == JobStatus.Running
    val scrapeRunning = scrapeJob.status == JobStatus.Running

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(C.Ink0),
    ) {
        LazyColumn(
            contentPadding = PaddingValues(
                start = D.ScreenPaddingX,
                end = D.ScreenPaddingX,
                top = D.Xl,
                // 「关于」是最后一项：底部要留够让整张卡片滚到可视区中部，
                // 避开叠在 BottomCenter 的 KeyHintBar（28dp，进页面后 5 秒才淡出）
                // 以及电视过扫描裁掉的下边缘。
                bottom = 120.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(D.X2l),
            modifier = Modifier.fillMaxSize(),
        ) {
            // ---------------- 媒体库 ----------------
            item("library") {
                // 第一张卡按上键交还顶部菜单的「设置」：这一页内容整宽铺开，
                // 空间搜索会把焦点送到「首页」那一项
                SettingsCard(title = "媒体库", modifier = Modifier.upToNavTab()) {
                    InfoRow("已识别条目", "$entryCount 部")
                    InfoRow("已刮削", "$scrapedCount / $entryCount")

                    VSpace(D.Md)
                    JobLine(scanJob, "扫描", C.Mint)
                    JobLine(scrapeJob, "刮削", C.Brand)

                    VSpace(D.Xl)
                    Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
                        // 扫描进行中把这个按钮变成「停止扫描」：TvButton 的 loading 会
                        // 吞掉点击、enabled=false 会让它不可聚焦，所以运行时必须
                        // loading=false / enabled=true，否则遥控器根本按不到停止。
                        TvButton(
                            modifier = focusOf("action_btn_1"),
                            onClick = if (scanRunning) onStopScan else onScan,
                            label = if (scanRunning) "停止扫描" else "扫描媒体库",
                            icon = if (scanRunning) R.drawable.ic_close else R.drawable.ic_scan,
                            enabled = true,
                            loading = false,
                        )
                        TvButton(
                            modifier = focusOf("action_btn_2"),
                            onClick = { onScrapeAll(false) },
                            label = "刮削未完成",
                            icon = R.drawable.ic_scrape,
                            variant = TvButtonVariant.Ghost,
                            enabled = !scrapeRunning && entryCount > 0,
                            loading = scrapeRunning,
                        )
                        TvButton(
                            modifier = focusOf("action_btn_3"),
                            onClick = { onScrapeAll(true) },
                            label = "全部重新刮削",
                            icon = R.drawable.ic_refresh,
                            variant = TvButtonVariant.Ghost,
                            enabled = !scrapeRunning && entryCount > 0,
                        )
                    }
                }
            }

            // ---------------- 服务器 ----------------
            item("servers") {
                SettingsCard(title = "网络存储（SMB / WebDAV）") {
                    if (servers.isEmpty()) {
                        TvText(
                            text = "还没有服务器。添加后才能扫描媒体库。",
                            style = T.Body2,
                            color = C.Text3,
                        )
                        VSpace(D.Lg)
                    }

                    // 本机 Keystore 不可用时，服务器密码会以明文写进 servers.json。
                    // 以前只有日志一行警告，用户在界面上完全无感——补一个可见提示。
                    if (keystoreUnavailable && servers.any { it.password.isNotBlank() }) {
                        TvText(
                            text = "本设备无法加密：服务器密码以【明文】存于本机。请避免共享此电视或恢复出厂后泄露风险。",
                            style = T.Caption,
                            color = C.Error,
                            modifier = Modifier.padding(bottom = D.Md),
                        )
                    }

                    servers.forEach { server ->
                        ServerBlock(
                            server = server,
                            testing = testingServerId == server.id,
                            onTest = {
                                scope.launch {
                                    testingServerId = server.id
                                    try {
                                        val r = onTest(server)
                                        message = if (r.isSuccess) {
                                            // 连通性通了就顺带测一次下载速度，给用户一个可量化的参考。
                                            // 测速失败（没有够大的文件 / 读到断流）不影响连通性结论，
                                            // 只在文字里说明「未能测出速度」，不改成失败。
                                            val speed = onMeasureThroughput(server)
                                            val speedText = when {
                                                speed == null -> "未能测出下载速度（共享里没有足够大的文件，或读取中断）"
                                                else -> "下载速度 ${"%.1f".format(speed.mbPerSec)} MB/s" +
                                                    "（读取 ${"%.1f".format(speed.bytesRead / 1_048_576.0)} MB / ${speed.elapsedMs}ms，取自 ${speed.samplePath}）"
                                            }
                                            "连接成功" to "${server.display} / ${server.share} 可以访问。\n$speedText"
                                        } else {
                                            "连接失败" to (r.exceptionOrNull()?.message ?: "未知错误")
                                        }
                                    } finally {
                                        testingServerId = null
                                    }
                                }
                            },
                            onEdit = {
                                editor = server
                                editorOpen = true
                            },
                            onDelete = { deleting = server },
                            onToggle = { onSaveServer(server.copy(enabled = !server.enabled)) },
                        )
                    }

                    VSpace(D.Sm)
                    TvButton(
                        onClick = {
                            editor = null
                            editorOpen = true
                        },
                        label = "添加服务器",
                        icon = R.drawable.ic_plus,
                        variant = TvButtonVariant.Primary,
                    )
                    if (servers.size > 1) {
                        VSpace(D.Lg)
                        TvText(
                            text = "同一台 NAS 可以同时配 SMB 与 WebDAV，但只建议启用其中一个：" +
                                "两个都启用时，同一部片会被扫描两次，选集里出现重复，播放走哪个协议也不可预期。" +
                                "切换启用状态后需要重新扫描媒体库。",
                            style = T.Caption,
                            color = C.Text3,
                        )
                    }
                }
            }

            // ---------------- 外观 ----------------
            item("appearance") {
                // 卡标题与语言选择器走 String Resources：AppRoot 根部把当前语言对应的
                // Resources 提供给 LocalResources，选中值一变就重组，stringResource
                // 直接取新 values 目录——不重建 Activity，所以这张卡自己也会当场改字，
                // 是整套语言机制的「活样本」，切一下就能看出有没有生效。
                SettingsCard(title = stringResource(R.string.settings_appearance)) {
                    ToggleRow(
                        modifier = focusOf("appear_1"),
                        label = "浅色主题",
                        description = "关闭即深色。播放器与详情页固定深色，不受此开关影响",
                        checked = settings.lightTheme,
                        onToggle = { onUpdateSettings { s -> s.copy(lightTheme = !s.lightTheme) } },
                    )
                    ToggleRow(
                        modifier = focusOf("appear_2"),
                        label = "界面音效",
                        description = "焦点移动时轻点、点击时确认。播放器内不发声",
                        checked = settings.uiSound,
                        onToggle = { onUpdateSettings { s -> s.copy(uiSound = !s.uiSound) } },
                    )
                    VSpace(D.Md)
                    ChoiceRow(
                        chipFocusModifier = { id -> focusOf("choice_lang_" + id) },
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
                        maxLines = 1,
                    )
                }
            }

            // ---------------- 刮削 ----------------
            item("scrape") {
                SettingsCard(title = "刮削") {
                    ToggleRow(
                        modifier = focusOf("toggle_1"),
                        label = "启用刮削",
                        description = "关闭后只按文件名整理，不联网获取海报与简介",
                        checked = settings.scrapeEnabled,
                        onToggle = { onUpdateSettings { s -> s.copy(scrapeEnabled = !s.scrapeEnabled) } },
                    )
                    ToggleRow(
                        modifier = focusOf("toggle_2"),
                        label = "扫描完成后自动刮削",
                        description = "新条目自动补齐元数据",
                        checked = settings.autoScrapeAfterScan,
                        onToggle = { onUpdateSettings { s -> s.copy(autoScrapeAfterScan = !s.autoScrapeAfterScan) } },
                    )
                    ToggleRow(
                        modifier = focusOf("toggle_3"),
                        label = "刮削海报",
                        description = "TMDB / 豆瓣的竖版封面",
                        checked = settings.scrapePoster,
                        onToggle = { onUpdateSettings { s -> s.copy(scrapePoster = !s.scrapePoster) } },
                    )
                    ToggleRow(
                        modifier = focusOf("toggle_4"),
                        label = "刮削背景图",
                        description = "详情页与「继续播放」卡使用的横版剧照",
                        checked = settings.scrapeBackdrop,
                        onToggle = { onUpdateSettings { s -> s.copy(scrapeBackdrop = !s.scrapeBackdrop) } },
                    )
                    ToggleRow(
                        modifier = focusOf("toggle_5"),
                        label = "刮削季简介",
                        description = "多季剧集每季单独一段",
                        checked = settings.scrapeSeasonOverview,
                        onToggle = { onUpdateSettings { s -> s.copy(scrapeSeasonOverview = !s.scrapeSeasonOverview) } },
                    )
                    ToggleRow(
                        modifier = focusOf("toggle_6"),
                        label = "刮削单集简介",
                        description = "选集列表里显示每集标题与简介",
                        checked = settings.scrapeEpisodeOverview,
                        onToggle = { onUpdateSettings { s -> s.copy(scrapeEpisodeOverview = !s.scrapeEpisodeOverview) } },
                    )
                    ToggleRow(
                        modifier = focusOf("toggle_7"),
                        label = "优先中文标题",
                        description = "TMDB 有中文译名时优先使用",
                        checked = settings.preferChineseTitle,
                        onToggle = { onUpdateSettings { s -> s.copy(preferChineseTitle = !s.preferChineseTitle) } },
                    )

                    VSpace(D.Lg)
                    KeyRow(
                        label = "TMDB API Key",
                        value = settings.tmdbApiKey,
                        onEdit = { keyEdit = KeyEdit("TMDB API Key", settings.tmdbApiKey) { s, v -> s.copy(tmdbApiKey = v) } },
                    )
                    KeyRow(
                        label = "TMDB 读访问令牌",
                        value = settings.tmdbReadToken,
                        onEdit = { keyEdit = KeyEdit("TMDB 读访问令牌", settings.tmdbReadToken) { s, v -> s.copy(tmdbReadToken = v) } },
                    )
                    KeyRow(
                        label = "Fanart API Key",
                        value = settings.fanartApiKey,
                        onEdit = { keyEdit = KeyEdit("Fanart API Key", settings.fanartApiKey) { s, v -> s.copy(fanartApiKey = v) } },
                    )

                }
            }

            // ---------------- 刮削操作 ----------------
            // 必须单独成一个 item，不能塞进上面那张「刮削」卡的末尾。
            //
            // 刮削卡有 7 个开关 + 3 个凭证行，整卡内容 ~576dp，高于电视一屏。
            // LazyColumn 的滚动以 item 为单位：item 比视口还高时，bringIntoView
            // 没法把「item 内部靠下的节点」滚进视野，焦点系统在按 ↓ 时会直接跳过
            // 它们、落到下一张卡 —— 表现为「网络诊断 / 清除刮削结果」两颗按钮
            // 焦点上不去、←→ 也切不了，而「关于」卡因为自己是独立 item 才滚得动。
            // 拆成独立 item 后高度远小于视口，焦点可以正常跨 item 落到按钮上。
            item("scrapeActions") {
                SettingsCard(title = "刮削操作") {
                    KeyRow(
                        label = "图片反代前缀（可选）",
                        value = settings.imageBaseUrl,
                        onEdit = {
                            keyEdit = KeyEdit("图片反代前缀", settings.imageBaseUrl) { s, v ->
                                s.copy(imageBaseUrl = v)
                            }
                        },
                    )
                    ToggleRow(
                        modifier = focusOf("toggle_8"),
                        label = "豆瓣海报优先",
                        description = "TMDB 图片 CDN 连不上时，用可达的豆瓣海报兜底",
                        checked = settings.preferDoubanPoster,
                        onToggle = {
                            onUpdateSettings { s -> s.copy(preferDoubanPoster = !s.preferDoubanPoster) }
                        },
                    )
                    VSpace(D.Lg)
                    Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
                        TvButton(
                            modifier = focusOf("action_btn_4"),
                            onClick = {
                                diagnosing = true
                                scope.launch {
                                    val items = onDiagnose()
                                    diagnosing = false
                                    message = "刮削网络诊断" to items.joinToString("\n") {
                                        (if (it.ok) "✓ " else "✗ ") + it.name + "：" + it.detail
                                    }
                                }
                            },
                            label = "网络诊断",
                            icon = R.drawable.ic_globe,
                            variant = TvButtonVariant.Ghost,
                            enabled = !diagnosing,
                            loading = diagnosing,
                        )
                        TvButton(
                            modifier = focusOf("action_btn_5"),
                            onClick = { clearingConfirm = true },
                            label = "清除刮削结果",
                            icon = R.drawable.ic_close,
                            variant = TvButtonVariant.Ghost,
                            enabled = scrapedCount > 0,
                        )
                        TvButton(
                            modifier = focusOf("action_btn_6"),
                            onClick = {
                                message = "未命中清单（${unmatched.size} 条）" to
                                    if (unmatched.isEmpty()) {
                                        "全部条目都已刮削"
                                    } else {
                                        "每行：失败原因 ｜ 当前标题 ｜ 文件所在目录名 ｜ 判定类型。\n" +
                                            "已按失败原因排序，同类问题连在一起；原因来自上一轮刮削，\n" +
                                            "若显示「本轮未记录原因」，请先跑一次刮削再看。\n\n" +
                                            unmatched.joinToString("\n") { "· $it" }
                                    }
                            },
                            label = "未命中清单",
                            icon = R.drawable.ic_metadata,
                            variant = TvButtonVariant.Ghost,
                        )
                    }
                }
            }

            // ---------------- 播放 ----------------
            item("player") {
                SettingsCard(title = "播放") {
                    ChoiceRow(
                        chipFocusModifier = { id -> focusOf("choice_1_" + id) },
                        label = "解码方式",
                        options = Decoder.entries.map { it.name to it.label },
                        selectedId = settings.decoder.name,
                        onSelect = { id ->
                            val d = Decoder.entries.firstOrNull { it.name == id } ?: Decoder.Auto
                            onUpdateSettings { s -> s.copy(decoder = d) }
                        },
                    )
                    ToggleRow(
                        modifier = focusOf("toggle_9"),
                        label = "记忆播放进度",
                        description = "下次打开从上次位置继续",
                        checked = settings.resumePlayback,
                        onToggle = { onUpdateSettings { s -> s.copy(resumePlayback = !s.resumePlayback) } },
                    )
                    ToggleRow(
                        modifier = focusOf("toggle_10"),
                        label = "自动播放下一集",
                        description = "当前集播完后接着播下一集",
                        checked = settings.autoNextEpisode,
                        onToggle = { onUpdateSettings { s -> s.copy(autoNextEpisode = !s.autoNextEpisode) } },
                    )
                    ToggleRow(
                        modifier = focusOf("toggle_11"),
                        label = "启动音效",
                        description = "与启动动画配套的短音效，关闭后启动页静默",
                        checked = settings.splashSound,
                        onToggle = { onUpdateSettings { s -> s.copy(splashSound = !s.splashSound) } },
                    )
                    // 字号档位（2026-12-13 调整）：基准令牌从 17sp 提到 19sp，
                    // 每档的**实际大小**都是「旧档 + 2sp」，档位本身按新基准重新折算成倍数。
                    // 去掉「巨大」——2.6× 在新基准下接近 50sp，两行字幕就吃掉小半个画面。
                    val subtitleSizes = listOf(
                        "0.87" to "小",      // ≈16.5sp（旧 14.5）
                        "1.0" to "标准",     // 19sp（旧 17）
                        "1.22" to "大",      // ≈23.2sp（旧 21.3）
                        "1.45" to "特大",    // ≈27.6sp（旧 25.5）
                        "1.89" to "超大",    // ≈35.9sp（旧 34）
                    )
                    ChoiceRow(
                        chipFocusModifier = { id -> focusOf("choice_2_" + id) },
                        label = "字幕字号",
                        options = subtitleSizes,
                        // 取最近档而不是精确相等：老用户存的是 0.85/1.25/1.5/2.0/2.6，
                        // 直接比字符串会一个都选不中（界面看着像没设过）。最近档不写盘，
                        // 只是把当前值显示在它旁边那一档上。
                        selectedId = subtitleSizes
                            .minByOrNull {
                                kotlin.math.abs(it.first.toFloat() - settings.subtitleSizeScale)
                            }?.first ?: "1.0",
                        onSelect = { id ->
                            onUpdateSettings { s -> s.copy(subtitleSizeScale = id.toFloatOrNull() ?: 1f) }
                        },
                    )
                    ChoiceRow(
                        chipFocusModifier = { id -> focusOf("choice_3_" + id) },
                        // 这个值播放器一直在用（字幕底衬不透明度），但以前设置页没有入口，
                        // 等于永远 0.6——亮场景下白字压不住。既然做了就让它可调。
                        label = "字幕底衬",
                        options = listOf(
                            "0.0" to "无",
                            "0.35" to "淡",
                            "0.6" to "标准",
                            "0.9" to "浓",
                        ),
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
                    )
                    VSpace(D.Sm)
                    TvText(
                        text = "上面的字号就是播放时的实际大小，坐到沙发上看一眼再定。" +
                            "字幕位置固定贴底，调到「超大」也不会被裁掉。",
                        style = T.Caption,
                        color = C.Text3,
                    )
                    VSpace(D.Xs)
                    TvText(
                        text = "「软件解码」使用系统自带的软件编解码器，兼容性更好但高码率 4K 可能掉帧。",
                        style = T.Caption,
                        color = C.Text3,
                    )
                }
            }

            // ---------------- 直播源 ----------------
            item("live") {
                SettingsCard(title = "直播（IPTV）") {
                    InfoRow(
                        "国内直播源",
                        settings.liveDomesticUrl.ifBlank { "未填写" },
                        valueMaxLines = 2,
                    )
                    InfoRow(
                        "全球直播源",
                        settings.liveWorldUrl.ifBlank { "未填写" },
                        valueMaxLines = 2,
                    )
                    VSpace(D.Md)
                    Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
                        TvButton(
                            onClick = {
                                keyEdit = KeyEdit(
                                    "国内直播源 M3U",
                                    settings.liveDomesticUrl,
                                    fieldLabel = "M3U 地址",
                                    placeholder = "留空保存 = 该栏目拉不到频道；填一个可访问的 M3U 链接",
                                    apply = { s, v -> s.copy(liveDomesticUrl = v) },
                                )
                            },
                            label = "修改国内源",
                            icon = R.drawable.ic_globe,
                            variant = TvButtonVariant.Ghost,
                            modifier = focusOf("live_btn_1"),
                        )
                        TvButton(
                            onClick = {
                                keyEdit = KeyEdit(
                                    "全球直播源 M3U",
                                    settings.liveWorldUrl,
                                    fieldLabel = "M3U 地址",
                                    placeholder = "留空保存 = 该栏目拉不到频道；填一个可访问的 M3U 链接",
                                    apply = { s, v -> s.copy(liveWorldUrl = v) },
                                )
                            },
                            label = "修改全球源",
                            icon = R.drawable.ic_globe,
                            variant = TvButtonVariant.Ghost,
                            modifier = focusOf("live_btn_2"),
                        )
                    }
                    VSpace(D.Md)
                    TvText(
                        text = "自定义直播源",
                        style = T.Caption.copy(fontWeight = androidx.compose.ui.text.font.FontWeight(600)),
                        color = C.Text2,
                    )
                    VSpace(D.Sm)
                    if (settings.liveCustomSources.isEmpty()) {
                        TvText(
                            text = "还没有添加。添加后会与内置源一起刷新、合并进对应栏目。",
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
                                        text = (src.name.ifBlank { "未命名源" }) +
                                            "  ·  " + if (src.domestic) "国内" else "全球",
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
                                    label = "删除",
                                    icon = R.drawable.ic_close,
                                    variant = TvButtonVariant.Ghost,
                                    modifier = focusOf("live_del_${src.id}"),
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
                        label = "添加直播源",
                        icon = R.drawable.ic_plus,
                        variant = TvButtonVariant.Ghost,
                        modifier = focusOf("live_add"),
                    )
                    VSpace(D.Sm)
                    TvText(
                        text = "进「直播」页时按源拉一次频道列表，带条件请求自动更新、不白烧流量。" +
                            "内置源 + 自定义源会一起刷新并合并去重；没信号的频道会在后台探测后被隐藏。",
                        style = T.Caption,
                        color = C.Text3,
                    )
                }
            }

            // ---------------- 扫描规则 ----------------
            item("scanRules") {
                SettingsCard(title = "扫描规则") {
                    InfoRow("最小文件体积", "${settings.minFileSizeMb} MB 以下的文件当作样片忽略")
                    InfoRow("识别扩展名", settings.videoExtensions.joinToString("、"))
                    VSpace(D.Md)
                    ToggleRow(
                        modifier = focusOf("toggle_12"),
                        label = "启动时自动扫描",
                        // 与实现一致：每次打开 App 扫一次（不是「库为空时才扫」）。
                        // 改服务器不会触发重扫，需要手动点「重新扫描」。
                        description = "每次打开 App 扫一遍媒体库；改服务器配置后请手动重新扫描",
                        checked = settings.autoScanOnStart,
                        onToggle = { onUpdateSettings { s -> s.copy(autoScanOnStart = !s.autoScanOnStart) } },
                    )
                    ToggleRow(
                        modifier = focusOf("toggle_13"),
                        label = "增量扫描",
                        description = "记住上次每个目录的内容指纹，库里没加新片时跳过未变的目录，扫描更快、几乎不占网络。关掉后每次都全量遍历。",
                        checked = settings.incrementalScan,
                        onToggle = { onUpdateSettings { s -> s.copy(incrementalScan = !s.incrementalScan) } },
                    )
                }
            }

            // ---------------- 数据管理 ----------------
            item("backup") {
                SettingsCard(title = "数据管理") {
                    TvText(
                        text = "把媒体库、播放进度、服务器配置与设置打成一份备份 zip。换电视或恢复出厂前导出，装好新机后用 adb 把 zip 放回同一目录即可恢复。",
                        style = T.Body2,
                        color = C.Text2,
                    )
                    VSpace(D.Sm)
                    InfoRow("备份目录", backupDir, valueMaxLines = Int.MAX_VALUE)
                    InfoRow("现有备份", "${backups.size} 份")
                    VSpace(D.Md)
                    Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
                        TvButton(
                            modifier = focusOf("btn_export_backup"),
                            label = if (exporting) "导出中…" else "导出备份",
                            variant = TvButtonVariant.Primary,
                            enabled = !exporting,
                            loading = exporting,
                            onClick = {
                                exporting = true
                                scope.launch {
                                    // 时间戳做文件名，冒号在 Linux/文件名里非法，用横杠
                                    val stamp = java.text.SimpleDateFormat(
                                        "yyyyMMdd-HHmmss", java.util.Locale.US,
                                    ).format(java.util.Date())
                                    val r = onExportBackup(stamp)
                                    exporting = false
                                    backups = onListBackups()
                                    message = when (r) {
                                        is com.eleventv.tv.data.store.ExportResult.Success ->
                                            "导出完成" to "已生成 ${r.name}（${r.fileCount} 个文件，${r.size / 1024} KB）。\n保存在：$backupDir\n用 adb pull 取走：$backupDir/${r.name}"
                                        is com.eleventv.tv.data.store.ExportResult.Empty ->
                                            "没有可备份的数据" to "数据目录是空的，先扫描一次媒体库再导出。"
                                        is com.eleventv.tv.data.store.ExportResult.Failure ->
                                            "导出失败" to r.reason
                                    }
                                }
                            },
                        )
                    }
                    if (backups.isNotEmpty()) {
                        VSpace(D.Lg)
                        TvText("已有备份（选一份恢复）", style = T.Label, color = C.Text3)
                        VSpace(D.Xs)
                        backups.take(5).forEach { b ->
                            TvButton(
                                modifier = focusOf("btn_restore_${b.name}"),
                                label = "恢复 · ${b.stamp}（${b.size / 1024} KB）",
                                variant = TvButtonVariant.Ghost,
                                onClick = {
                                    // 先只读校验，坏包不弹确认框，直接报错
                                    when (val ins = onInspectBackup(b.name)) {
                                        is com.eleventv.tv.data.store.InspectResult.Ok ->
                                            restoreCandidate = b.name to ins
                                        is com.eleventv.tv.data.store.InspectResult.Bad ->
                                            message = "备份不可恢复" to ins.reason
                                    }
                                },
                            )
                            VSpace(D.Xs)
                        }
                    }
                }
            }

            // ---------------- 关于 ----------------
            item("about") {
                SettingsCard(
                    title = "关于",
                    // 这是 LazyColumn 最后一项，内部又全是纯展示文本 —— 一个可聚焦节点都没有。
                    // TV 上滚动靠焦点 bringIntoView：焦点到不了这张卡片，按 ↓ 就停在上一个
                    // ToggleRow，卡片下半截（含 TMDB 条款声明）永远进不了可视区。
                    // 前两次分别调了 maxLines 和底部留白，都只解决「文本被裁」，
                    // 对「根本滚不下去」无效。focusRing(onClick = null) 只接收焦点、不响应 OK，
                    // 让整张卡片成为焦点目标，按 ↓ 时把整卡带进视野。
                    modifier = Modifier.focusRing(
                        onClick = null,
                        shape = RoundedCornerShape(12.dp),
                    ),
                ) {
                    // 标志与字标同样是 3:2 的组合：28dp 标志 → 18.7sp 字标、7dp 间距。
                    // 间距不能用 D.Xl：它是内容间距，不是图形与字标的关系值。
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(D.lockGap(D.LogoMarkAbout)),
                    ) {
                        BrandLogo(showWordmark = false, markSize = D.LogoMarkAbout)
                        Column {
                            BrandWordmark(D.LogoMarkAbout)
                            TvText(
                                text = "版本 ${BuildConfig.VERSION_NAME} · 构建 ${BuildConfig.BUILD_STAMP}",
                                style = T.Caption,
                                color = C.Text3,
                            )
                        }
                    }
                    VSpace(D.Lg)
                    TvText(
                        text = "支持局域网 SMB 与 WebDAV 两种网络存储，数据全部保存在本机。刮削时仅把片名发送给数据源，不上传任何文件。",
                        style = T.Body2,
                        color = C.Text2,
                    )

                    // 数据来源声明。
                    //
                    // 这不是客套话：TMDB 的 API 使用条款要求必须写明「产品使用了 TMDB API，
                    // 但未获得 TMDB 认可或认证」，Fanart.tv 同样要求署名。删掉这两行就等于
                    // 违反使用条款——而条款被判定违规的后果就是 key 被封，整个刮削直接失效。
                    VSpace(D.Xl)
                    TvText("数据来源", style = T.Label, color = C.Text3)
                    VSpace(D.Xs)
                    // 条款要求的署名不允许省略：TvText 默认 overflow=Ellipsis，
                    // 一旦限行数就会把末尾截掉，宽屏看似够用，遇到大字体/窄屏/过扫描就露馅。
                    InfoRow(
                        "TMDB",
                        "影片信息、评分与海报。本产品使用 TMDB API，但未获得 TMDB 认可或认证。",
                        valueMaxLines = Int.MAX_VALUE,
                    )
                    InfoRow(
                        "Fanart.tv",
                        "部分剧照与背景图。图片版权归原作者所有。",
                        valueMaxLines = Int.MAX_VALUE,
                    )
                    VSpace(D.Xs)
                    TvText(
                        // TMDB 品牌规范里指定的原句，保留英文原文便于对照，且不设行数上限
                        text = "This product uses the TMDB API but is not endorsed or certified by TMDB.",
                        style = T.Caption,
                        color = C.Text3,
                    )
                }
            }
        }
    }

    // 设置项点击 → settings 更新 → AppRoot 整树重组 → 列表项被重建、焦点丢失后落到
    // 组合最靠前的顶部菜单。重组完成后把焦点还回用户刚操作的控件（lastFocusKey 由
    // focusOf 在聚焦时记下）。只监听 settings：扫描进度（scanJob/scrapeJob）每秒变多次，
    // 拿它当触发源会在扫描期间反复抢焦点。
    suspend fun restoreLastFocus() {
        val key = lastFocusKey ?: return
        val req = requesterOf(key)
        repeat(4) {
            withFrameNanos { }
            if (runCatching { req.requestFocus() }.isSuccess) return
        }
    }
    var settingsSeenOnce by remember { mutableStateOf(false) }
    LaunchedEffect(settings) {
        if (!settingsSeenOnce) {
            settingsSeenOnce = true
            return@LaunchedEffect
        }
        restoreLastFocus()
    }

    // 弹窗关闭后焦点不会自动回到触发它的按钮，同样落到顶部菜单。这里在弹窗由开转关时还回去。
    val dialogAnyOpen = editorOpen || deleting != null || clearingConfirm ||
        keyEdit != null || liveSourceDraft != null || message != null || diagnosing
    var wasDialogOpen by remember { mutableStateOf(false) }
    LaunchedEffect(dialogAnyOpen) {
        if (wasDialogOpen && !dialogAnyOpen) restoreLastFocus()
        wasDialogOpen = dialogAnyOpen
    }

    // ---------------- 弹窗 ----------------

    if (editorOpen) {
        ServerEditorDialog(
            initial = editor,
            onTest = onTest,
            onSave = { server, correction ->
                onSaveServer(server)
                editorOpen = false
                // 自动改过就必须说一声：不然用户下次手填时还以为自己是照原样填对的
                if (correction != null) {
                    message = "已自动修正为服务器上的实际写法" to
                        "$correction\n\nWebDAV 路径区分大小写，SMB 不区分，从 SMB 切过来时最容易踩这一条。"
                }
            },
            onDismiss = { editorOpen = false },
        )
    }

    deleting?.let { target ->
        ConfirmDialog(
            title = "删除服务器",
            text = "「${target.name}」及其媒体库条目会一并移除，已刮削的元数据也会丢失。",
            confirmLabel = "删除",
            danger = true,
            onConfirm = {
                onDeleteServer(target.id)
                deleting = null
            },
            onDismiss = { deleting = null },
        )
    }

    if (clearingConfirm) {
        ConfirmDialog(
            title = "清除刮削结果",
            text = "所有海报、简介与评分会被清空，重新刮削需要再联网一次。",
            confirmLabel = "清除",
            danger = true,
            onConfirm = {
                onClearScraped()
                clearingConfirm = false
            },
            onDismiss = { clearingConfirm = false },
        )
    }

    keyEdit?.let { edit ->
        var draft by remember(edit) { mutableStateOf(edit.value) }
        InputDialog(
            title = edit.label,
            label = edit.fieldLabel,
            value = draft,
            onValueChange = { draft = it },
            onConfirm = {
                onUpdateSettings { s -> edit.apply(s, draft.trim()) }
                keyEdit = null
            },
            onDismiss = { keyEdit = null },
            // 文案必须与实际行为一致：
            // 凭证类——清空后保存会写进空串，creds() 因此回落到内置凭证；
            // URL 类（直播源）——清空后就是真空白，进直播页会拉不到，placeholder 单独说明。
            placeholder = edit.placeholder,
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

    restoreCandidate?.let { (name, ins) ->
        val names = (ins as? com.eleventv.tv.data.store.InspectResult.Ok)?.names ?: emptyList()
        ConfirmDialog(
            title = "恢复这份备份？",
            text = "将用 ${name.removePrefix("eleventv-backup-").removeSuffix(".zip")} 的备份覆盖本机数据（${names.size} 个文件：库、进度、服务器、设置等）。\n\n导入前会自动留一份当前数据的快照，失败可回滚。恢复后页面会重新载入。\n\n注意：服务器密码在本机 Keystore 加密，换机恢复后若解不开需重新填写。",
            confirmLabel = "确认恢复",
            danger = true,
            onConfirm = {
                restoreCandidate = null
                scope.launch {
                    val r = onRestoreBackup(name)
                    backups = onListBackups()
                    message = when (r) {
                        is com.eleventv.tv.data.store.RestoreResult.Success ->
                            "恢复完成" to "已恢复 ${r.fileCount} 个文件，数据已重新载入。"
                        is com.eleventv.tv.data.store.RestoreResult.Failure ->
                            "恢复失败" to r.reason
                    }
                }
            },
            onDismiss = { restoreCandidate = null },
        )
    }

    message?.let { (title, text) ->
        MessageDialog(title = title, text = text, onDismiss = { message = null })
    }
}

/**
 * 新增自定义直播源的草稿。
 *
 * 独立于 [KeyEdit]（那是单字段）：这里要多一个「归国内还是全球」的选择，
 * 弹窗也得更宽、字段更多，单字段弹窗硬塞会拥挤且焦点难走。
 */
private data class LiveSourceDraft(
    val id: String,
    val name: String,
    val url: String,
    val domestic: Boolean,
)

/**
 * 添加自定义直播源弹窗：名称（可空）+ M3U 地址 + 国内/全球归属。
 *
 * 归属用两个可聚焦 chip（[focusRing]）而不是下拉框：TV 上左右切换比展开下拉再选省事。
 */
@Composable
private fun LiveSourceDialog(
    draft: LiveSourceDraft,
    onDraftChange: (LiveSourceDraft) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val nameFocus = remember { FocusRequester() }
    TvDialog(title = "添加直播源", onDismiss = onDismiss, width = 620) {
        Box(Modifier.focusRequester(nameFocus)) {
            TvTextField(
                value = draft.name,
                onValueChange = { onDraftChange(draft.copy(name = it)) },
                label = "名称（可留空）",
                placeholder = "例如：某聚合源",
                modifier = Modifier.fillMaxWidth(),
            )
        }
        VSpace(D.Lg)
        TvTextField(
            value = draft.url,
            onValueChange = { onDraftChange(draft.copy(url = it)) },
            label = "M3U 地址",
            placeholder = "https://example.com/playlist.m3u",
            modifier = Modifier.fillMaxWidth(),
        )
        VSpace(D.Lg)
        TvText("归入栏目", style = T.Caption, color = C.Text3)
        VSpace(D.Sm)
        Row(horizontalArrangement = Arrangement.spacedBy(D.Md)) {
            listOf(true to "国内", false to "全球").forEach { (dom, label) ->
                val sel = draft.domestic == dom
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        // 底色在焦点环之后：scale 只缩放后面的绘制，否则环会跟胶囊脱开
                        .focusRing(
                            onClick = { onDraftChange(draft.copy(domestic = dom)) },
                            scale = 1.06f,
                            shape = CircleShape,
                        )
                        .background(if (sel) C.SelectedTint else C.Glass, CircleShape)
                        .padding(horizontal = D.ChipPadH, vertical = D.Sm),
                ) {
                    TvText(
                        text = label,
                        style = T.Caption.copy(
                            fontWeight = if (sel) androidx.compose.ui.text.font.FontWeight(700)
                            else androidx.compose.ui.text.font.FontWeight(400),
                        ),
                        color = if (sel) C.Mint else C.Text2,
                        maxLines = 1,
                    )
                }
            }
        }
        VSpace(D.Xl)
        Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
            TvButton(onClick = onDismiss, label = "取消", variant = TvButtonVariant.Ghost)
            TvButton(
                onClick = onConfirm,
                label = "添加",
                variant = TvButtonVariant.Primary,
                enabled = draft.url.isNotBlank(),
            )
        }
    }
    LaunchedEffect(Unit) { runCatching { nameFocus.requestFocus() } }
}

private data class KeyEdit(
    val label: String,
    val value: String,
    /** 输入框小标题：凭证类是「凭证」，直播源类是「M3U 地址」 */
    val fieldLabel: String = "凭证",
    /** 输入框 placeholder，随字段语义不同而不同 */
    val placeholder: String = "清空后保存 = 删除该项凭证（回落到内置）",
    val apply: (AppSettings, String) -> AppSettings,
)

/** 刮削/扫描任务的一行状态。Idle 时不占地方。 */
@Composable
private fun JobLine(job: JobState, label: String, color: androidx.compose.ui.graphics.Color) {
    if (job.status == JobStatus.Idle) return

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(D.Md),
        modifier = Modifier.padding(vertical = 3.dp),
    ) {
        when (job.status) {
            JobStatus.Running -> CircularProgressIndicator(
                color = color,
                strokeWidth = 1.5.dp,
                modifier = Modifier.size(11.dp),
            )

            JobStatus.Done -> Icon(
                painter = painterResource(R.drawable.ic_check_circle),
                contentDescription = null,
                tint = C.Mint,
                modifier = Modifier.size(11.dp),
            )

            else -> Icon(
                painter = painterResource(R.drawable.ic_alert),
                contentDescription = null,
                tint = C.Error,
                modifier = Modifier.size(11.dp),
            )
        }

        Column(Modifier.weight(1f)) {
            TvText(
                text = buildString {
                    append(label)
                    if (job.status == JobStatus.Running && job.current > 0) {
                        // 扫描阶段不知道总数（`total = 0`），只报已处理的文件数。
                        // 以前无条件拼 `/${job.total}`，电视上会显示「扫描 2300/0」。
                        if (job.total > 0) append(" ${job.current}/${job.total}") else append(" ${job.current} 个文件")
                    }
                    val detail = job.error ?: job.message
                    if (detail.isNotBlank()) append("　").append(detail)
                },
                style = T.Caption,
                color = if (job.status == JobStatus.Failed) C.Error else C.Text2,
                maxLines = 1,
            )
            // 失败目录路径清单：主行只报个数，这里展开到具体哪条路径（收敛前 2 条 + 数量），
            // 排查「是哪个目录读不动」不用再翻 logcat。
            if (job.details.isNotEmpty()) {
                TvText(
                    text = buildString {
                        append("失败目录：")
                        append(job.details.take(2).joinToString("；"))
                        if (job.details.size > 2) append("（等 ${job.details.size} 个）")
                    },
                    style = T.Caption,
                    color = C.Text3,
                    maxLines = 1,
                )
            }
        }
    }
}

/** 一条服务器：地址、共享、起始目录 + 测试/编辑/删除 */
@Composable
private fun ServerBlock(
    server: SmbServer,
    testing: Boolean = false,
    onTest: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    /** 启用 / 停用。停用的服务器完全不参与扫描，媒体库里不会留下它的文件 */
    onToggle: () -> Unit = {},
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(D.Lg),
        modifier = Modifier
            .fillMaxWidth()
            // 服务器条目是「卡片里的子卡片」，要比外层卡片亮（浮起）。
            // 但 ink1/ink3 的亮暗在深浅色下是反的：深色下 ink3(#192635) > ink1(#111B28)，
            // 浅色下 ink3(#D6DCE6) < ink1(#FFFFFF)——固定用 ink3 会让浅色下的条目发灰、
            // 比白卡片还暗，看着像凹陷。所以按主题取：深色用 ink3，浅色用 ink1（白）。
            .background(
                if (LocalDarkTheme.current) C.Ink3 else C.Ink1,
                RoundedCornerShape(D.RadiusPoster),
            )
            .padding(horizontal = D.Xl, vertical = D.Md),
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_storage),
            contentDescription = null,
            tint = if (server.enabled) C.Mint else C.Text3,
            modifier = Modifier.size(15.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            TvText(server.name, style = T.Body2, color = C.Text1, maxLines = 1)
            TvText(
                // 协议名打头：同一台 NAS 的 SMB 与 WebDAV 条目地址形态不同（UNC vs URL），
                // 不标明时两个条目看起来一模一样，选错了表现就是「一直转圈」。
                text = when (server.protocol) {
                    StorageProtocol.SMB -> "SMB · \\\\${server.display}\\${server.share}"
                    StorageProtocol.WEBDAV -> "WebDAV · ${server.baseUrl}"
                } + server.roots.takeIf { it.isNotEmpty() }
                    ?.joinToString("、") { root ->
                        val sep = if (server.protocol == StorageProtocol.SMB) "\\" else "/"
                        sep + root.path.replace("/", sep) +
                            (root.kind?.let { "（${it.label}）" } ?: "")
                    }
                    .orEmpty(),
                style = T.Caption,
                color = C.Text3,
                maxLines = 1,
            )
            // 目录数 + 最近扫描：2.2.3 起补上，规范 3.5 要求卡片能一眼看到这两项
            TvText(
                text = "${server.mediaRoots.size} 个目录 · " +
                    TimeAgo.format(System.currentTimeMillis(), server.lastScanAt)
                        .ifEmpty { "从未扫描" },
                style = T.Caption,
                color = C.Text3,
                maxLines = 1,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(D.Sm)) {
            // 启用开关放在最左：同一台 NAS 常同时配 SMB 与 WebDAV 两个条目，
            // 两个都启用会让扫描把同一部片扫两遍（条目内同一集出现两份文件），
            // 播放用哪个协议就变得不可预期。这里给用户一个直接的选择。
            TvButton(
                onClick = onToggle,
                label = if (server.enabled) "停用" else "启用",
                icon = if (server.enabled) R.drawable.ic_check_circle else R.drawable.ic_alert,
                variant = TvButtonVariant.Ghost,
            )
            TvButton(
                onClick = onTest,
                label = if (testing) "测速中…" else "测试",
                icon = R.drawable.ic_globe,
                variant = TvButtonVariant.Ghost,
                enabled = !testing,
            )
            TvButton(
                onClick = onEdit,
                label = "编辑",
                icon = R.drawable.ic_metadata,
                variant = TvButtonVariant.Ghost,
            )
            TvButton(
                onClick = onDelete,
                label = "删除",
                icon = R.drawable.ic_close,
                variant = TvButtonVariant.Ghost,
            )
        }
    }
    VSpace(D.Md)
}

/** 凭证行：只显示是否已填，不显示明文——截图分享设置页时不会泄露 */
@Composable
private fun KeyRow(label: String, value: String, onEdit: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .padding(horizontal = D.Lg),
    ) {
        TvText(label, style = T.Body2, color = C.Text2, modifier = Modifier.weight(1f), maxLines = 1)
        TvText(
            text = if (value.isBlank()) "未填写" else "已配置 · ${value.take(4)}…${value.takeLast(4)}",
            style = T.Caption,
            color = if (value.isBlank()) C.Text3 else C.Mint,
            maxLines = 1,
        )
        Box(Modifier.width(D.Lg))
        TvButton(onClick = onEdit, label = "修改", variant = TvButtonVariant.Ghost)
    }
}

/**
 * 服务器编辑弹窗。
 *
 * 与引导页共用同一套字段，但不做目录浏览——编辑状态下用户已经知道路径，
 * 再塞一棵目录树进来只会让弹窗变得又高又难按。
 */
@Composable
private fun ServerEditorDialog(
    initial: SmbServer?,
    onTest: suspend (SmbServer) -> Result<SmbServer>,
    /** [correction] 非 null 表示测试时自动改了配置（WebDAV 路径大小写），界面要告知用户 */
    onSave: (SmbServer, String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()

    var name by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var protocol by remember(initial) { mutableStateOf(initial?.protocol ?: StorageProtocol.SMB) }
    var host by remember(initial) { mutableStateOf(initial?.host.orEmpty()) }
    var port by remember(initial) {
        mutableStateOf((initial?.port ?: protocol.defaultPort).toString())
    }
    var share by remember(initial) { mutableStateOf(initial?.share.orEmpty()) }
    var basePath by remember(initial) { mutableStateOf(initial?.basePath.orEmpty()) }
    var user by remember(initial) { mutableStateOf(initial?.username.orEmpty()) }
    var pass by remember(initial) { mutableStateOf(initial?.password.orEmpty()) }
    // 多目录的类型映射在引导页完成；弹窗里只维护路径的快速编辑，
    // 路径没变的目录保留原有类型
    var root by remember(initial) { mutableStateOf(initial?.roots?.joinToString("、") { it.path }.orEmpty()) }

    var testing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun build() = SmbServer(
        id = initial?.id ?: ("srv-" + UUID.randomUUID().toString().take(8)),
        name = name.trim().ifBlank { host.trim() },
        host = host.trim(),
        port = port.toIntOrNull()?.takeIf { it in 1..65535 } ?: protocol.defaultPort,
        // 切到 WebDAV 时**不清空** share：它虽然不再参与连接，但它是文件 id 的一段
        // （`serverId|share|path`）。清掉会让整库的 id 全变，播放记录随之失联。
        // 隐藏字段留着当 id 盐，是这里唯一刻意的取舍。
        share = share.trim().trim('/'),
        username = user.trim(),
        password = pass,
        protocol = protocol,
        // 留空时用共享名兜底：NAS 一律不允许列根目录，留空的必然结果是 403。
        // 顺带保住 id 稳定（id 里带 share），切协议不会让整库记录失配。
        basePath = if (protocol == StorageProtocol.WEBDAV) {
            basePath.trim().ifBlank { share.trim() }.trim('/')
        } else {
            ""
        },
        mediaRoots = root.split('、')
            .map { it.trim().trim('/') }
            .filter { it.isNotBlank() }
            .distinct()
            .map { path -> MediaRoot(path, initial?.roots?.firstOrNull { it.path == path }?.kind) },
    )

    // WebDAV 不需要共享名（路径直接在 URL 里），所以必填项随协议变
    val valid = host.isNotBlank() &&
        (protocol == StorageProtocol.WEBDAV || share.isNotBlank())

    TvDialog(
        title = if (initial == null) "添加服务器" else "编辑服务器",
        onDismiss = onDismiss,
        width = 560,
        actions = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(D.Lg),
                modifier = Modifier.fillMaxWidth(),
            ) {
                TvButton(
                    onClick = {
                        testing = true
                        error = null
                        scope.launch {
                            val draft = build()
                            val r = onTest(draft)
                            testing = false
                            error = r.exceptionOrNull()?.message
                            // 保存的是**测通的那份**，不是手里这份草稿：WebDAV 会在 404 时
                            // 自动把路径大小写改成服务器实际写法，存草稿等于白测。
                            r.onSuccess { ok ->
                                // 测通即存：TV 上再点一次「保存」是多余的一步
                                onSave(ok, correctionNote(draft, ok))
                            }
                        }
                    },
                    label = "测试并保存",
                    icon = if (testing) null else R.drawable.ic_globe,
                    variant = TvButtonVariant.Primary,
                    enabled = valid && !testing,
                    loading = testing,
                )
                TvButton(
                    onClick = { onSave(build(), null) },
                    label = "直接保存",
                    variant = TvButtonVariant.Ghost,
                    enabled = valid,
                )
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    TvButton(onClick = onDismiss, label = "取消", variant = TvButtonVariant.Ghost)
                }
            }
        },
    ) {
        ProtocolPicker(
            selected = protocol,
            onSelect = { picked ->
                if (picked != protocol) {
                    // 端口还停在旧协议的默认值时才跟着切，用户手填过的端口不动
                    if (port.toIntOrNull() == protocol.defaultPort) port = picked.defaultPort.toString()
                    // SMB → WebDAV 时用共享名兜底路径前缀。
                    //
                    // NAS 的 WebDAV 把「共享文件夹」暴露成根下的第一层，所以共享名就是天然的
                    // 前缀。不补这一层，文件相对路径会从 `剧集/Show/01.mkv` 变成
                    // `media/剧集/Show/01.mkv`——扫描后文件 id 全变，播放记录、已刮削的
                    // 海报与简介全部对不上（id 由 serverId|share|path 派生）。
                    if (picked == StorageProtocol.WEBDAV && basePath.isBlank() && share.isNotBlank()) {
                        basePath = share.trim('/')
                    }
                    protocol = picked
                    error = null
                }
            },
        )
        VSpace(D.Lg)
        Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
            Box(Modifier.weight(1f)) {
                TvTextField(value = host, onValueChange = { host = it }, label = "地址", placeholder = "192.168.1.10")
            }
            Box(Modifier.width(96.dp)) {
                TvTextField(value = port, onValueChange = { port = it }, label = "端口", numberOnly = true)
            }
        }
        VSpace(D.Lg)
        if (protocol == StorageProtocol.SMB) {
            TvTextField(value = share, onValueChange = { share = it }, label = "共享名", placeholder = "media")
        } else {
            TvTextField(
                value = basePath,
                onValueChange = { basePath = it },
                label = "路径前缀（填共享名）",
                placeholder = "如 media；留空会去列 NAS 根，必然 403",
            )
        }
        VSpace(D.Lg)
        Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
            Box(Modifier.weight(1f)) {
                TvTextField(value = user, onValueChange = { user = it }, label = "用户名", placeholder = "guest")
            }
            Box(Modifier.weight(1f)) {
                TvTextField(value = pass, onValueChange = { pass = it }, label = "密码", password = true)
            }
        }
        // WebDAV 走 HTTP + Basic 认证（用户名密码 Base64 明文走网线），局域网内被嗅探即泄露；
        // SMB 是协议内加密握手，不在此列。仅 WebDAV 时提示，且只在用 http:// 时强调。
        if (protocol == StorageProtocol.WEBDAV) {
            VSpace(D.Sm)
            TvText(
                text = "WebDAV 用 HTTP 基础认证：密码以明文走局域网。请只在可信内网使用，或改用 https://。",
                style = T.Caption,
                color = C.Text3,
                maxLines = 1,
            )
        }
        VSpace(D.Lg)
        TvTextField(
            value = root,
            onValueChange = { root = it },
            label = "起始目录（多个用「、」分隔）",
            placeholder = "留空表示共享根目录",
        )
        VSpace(D.Lg)
        TvTextField(value = name, onValueChange = { name = it }, label = "显示名称", placeholder = "客厅 NAS")

        error?.let {
            VSpace(D.Lg)
            // 6 行：WebDAV 的 404 诊断会把「实际可用的子目录/大小写」一并带出来，
            // 4 行不够，截掉的正好是最有用的那半句
            TvText(it, style = T.Caption, color = C.Error, maxLines = 6)
        }
    }
}

/**
 * 把「测试时自动改了什么」变成一句人话。
 *
 * 静默改配置是危险的：用户下次在别处手填，仍会按自己原来那份写，然后再次踩坑。
 * 所以改了就说，说清楚从什么改成什么。
 */
private fun correctionNote(draft: SmbServer, tested: SmbServer): String? {
    val parts = buildList {
        if (tested.basePath != draft.basePath) {
            add("路径前缀「${draft.basePath.ifBlank { "空" }}」→「${tested.basePath}」")
        }
        if (tested.roots != draft.roots) {
            add(
                "起始目录「${draft.roots.joinToString("、") { it.path }}」→" +
                    "「${tested.roots.joinToString("、") { it.path }}」",
            )
        }
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString("；")
}
