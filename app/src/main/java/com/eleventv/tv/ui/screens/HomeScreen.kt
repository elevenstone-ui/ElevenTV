package com.eleventv.tv.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.eleventv.tv.R
import kotlinx.coroutines.launch
import com.eleventv.tv.data.model.CardType
import com.eleventv.tv.data.model.JobState
import com.eleventv.tv.ui.resolve
import com.eleventv.tv.data.model.JobStatus
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.Row
import com.eleventv.tv.data.model.TitleSummary
import com.eleventv.tv.ui.HomeEntry
import com.eleventv.tv.ui.HomeFocusRules
import com.eleventv.tv.ui.HomeHero
import com.eleventv.tv.ui.LocalNavFocus
import com.eleventv.tv.ui.NavFocusState
import com.eleventv.tv.ui.labelRes
import com.eleventv.tv.ui.components.StateView
import com.eleventv.tv.ui.components.TVHeroCarousel
import com.eleventv.tv.ui.components.TVStatusBadge
import com.eleventv.tv.ui.components.TvBadgeTone
import com.eleventv.tv.ui.components.TvButton
import com.eleventv.tv.ui.components.TvButtonSize
import com.eleventv.tv.ui.components.TvButtonVariant
import com.eleventv.tv.ui.components.TvRowSection
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T

/**
 * 首页。
 *
 * ## 结构（《Cinema 2.2》3.1）
 *
 * 顶部导航（由 App 渲染）→ 主视觉 → 继续观看 → 最近添加 → 电影 / 剧集 / 动漫 / 综艺。
 *
 * 行数据仍由仓储计算（`repo.homeRows()`），页面只决定**怎么排**：
 * - 主视觉与「最近添加」由 [com.eleventv.tv.ui.HomeFeed] 从真实媒体库推导，不新增假数据；
 * - 「继续观看」行沿用仓储的顺序（按最近观看时间倒序，取 12 条）；
 * - 空行整行隐藏，不显示「暂无内容」。
 *
 * ## 焦点
 *
 * 打开应用后焦点直接落在主视觉的「播放 / 继续观看」上——这是「打开就能看」的最短路径。
 * 主视觉按上键回顶部菜单；第一行内容按上键回到主视觉主按钮（没有主视觉时回菜单）。
 * 从详情页返回时，如果打开的就是主视觉那部片，焦点回到主按钮并滚回页首；
 * 否则由对应的行滚到原卡并聚焦（[TvRowSection] 的 focusId）。「对应的行」由调用方
 * 通过 [focusRowId] 指明——同一部片常同时出现在「最近添加」和它的类型行里，
 * 只认条目 id 的话退回来会落到最近添加，用户还得重新找一遍。
 *
 * 竖向滚动位置由路由层传入的 [pageScroll] 保存，横向位置由
 * [com.eleventv.tv.ui.RowScrollMemory] 记录，两者都不随页面重建丢失。
 *
 * @param heroes 主视觉轮播的多条内容；媒体库里没有带背景图的条目时为空，此时整块不出
 * @param recent 「最近添加」条目（跨类型，按入库时间倒序）
 * @param pageScroll 竖向滚动状态，由 AppRoot 持有以跨页面保留
 */
/** 落点重试的帧数。API 28 的电视组合一屏要好几帧，4 帧不够，10 帧能稳。 */
private const val HOME_LAND_RETRIES = 10

/**
 * 执行一次首页落点：按 [HomeFocusRules] 的决策请求焦点，需要时把竖向滚动拉回顶部。
 *
 * 这两件事以前在启动、菜单↓、首行↑ 三处各写了一遍、注释也解释了三遍，现在只留这一份。
 * 所有「该落哪 / 要不要滚顶部」的判断都在 [HomeFocusRules] 里，这里只做副作用。
 *
 * 逐帧重试是必须的：LazyColumn 的子项在测量阶段才组合，LaunchedEffect 跑在组合之后、
 * 布局之前，此时 requester 还没挂到节点上，requestFocus 会直接抛异常。一帧就放弃的话
 * 焦点会掉到组合里最靠前的可聚焦元素（顶部菜单），表现为「打开应用焦点在首页标签上」。
 *
 * @return 是否真的落上了
 */
internal suspend fun landHomeEntry(
    target: HomeEntry,
    entryRequester: FocusRequester?,
    pageScroll: LazyListState,
    navFocus: NavFocusState? = null,
): Boolean {
    if (target == HomeEntry.NAV_TAB) {
        navFocus?.focusNavTab()
        return true
    }
    if (entryRequester == null) return false

    // 往下翻过行再按↑ 时，主视觉早已滚出视口、按钮节点被回收，直接 requestFocus 会失败，
    // 按键就掉到空间导航上（跑回顶部菜单）。先滚回顶部让主视觉重新组合。
    if (target == HomeEntry.HERO_ACTION) {
        runCatching { pageScroll.scrollToItem(0) }
    }

    repeat(HOME_LAND_RETRIES) {
        withFrameNanos { }
        if (runCatching { entryRequester.requestFocus() }.isSuccess) {
            if (HomeFocusRules.landingScrollsToTop(target)) {
                // 聚焦后 bringIntoView 会把按钮送到视口中部（1080p 上约 y=823dp），
                // 主视觉顶部被推出屏幕，2.2 加高的 72dp 等于白加。再拉回顶部。
                withFrameNanos { }
                runCatching { pageScroll.scrollToItem(0) }
            }
            return true
        }
    }
    return false
}

@Composable
fun HomeScreen(
    rows: List<Row>,
    heroes: List<HomeHero>,
    recent: List<TitleSummary>,
    libraryEmpty: Boolean,
    scanning: JobState,
    scraping: JobState,
    hasServers: Boolean,
    /** 点开一部片：带上它所在的**行 id**，退回来时才知道该回哪一行 */
    onOpenTitle: (rowId: String, summary: TitleSummary) -> Unit,
    /** 「继续观看」行专用：按续播口径直接起播，不进详情页 */
    onPlayContinue: (TitleSummary) -> Unit,
    /** 主视觉播放：按 entryId 解析续播目标后直接起播 */
    onPlayHero: (String) -> Unit,
    onViewAll: (MediaKind) -> Unit,
    onScan: () -> Unit,
    /** 停止当前扫描；库为空时的整页进度上会显示「停止扫描」 */
    onStopScan: () -> Unit,
    onScrape: () -> Unit,
    onAddServer: () -> Unit,
    modifier: Modifier = Modifier,
    pageScroll: LazyListState = rememberLazyListState(),
    focusId: String? = null,
    /** 与 [focusId] 配套：用户点开那张卡时所在的行 id，用来在同名条目重复出现时定位 */
    focusRowId: String? = null,
    onFocusHandled: () -> Unit = {},
) {
    val busy = scanning.status == JobStatus.Running || scraping.status == JobStatus.Running
    val scope = rememberCoroutineScope()
    val navFocus = LocalNavFocus.current

    // 内容区的唯一入口：主视觉主按钮、空态主按钮、没有主视觉时的首行首卡都绑它。
    //
    // 四处指向同一块：菜单↓、启动落点、首行↑、从详情页返回。共用是刻意的——
    // 同一个 requester 同时只能绑一个节点，而首页这几块本来就不会同时出现；
    // 分开挂反而会出现「后绑的生效、前一个 requestFocus 静默失败」。
    // 空态也绑它，菜单↓就不用先判断「首页现在是空态还是主视觉」。
    // 预览 / 单测等没有 [LocalNavFocus] 的场景退回本地 requester。
    val localEntryFocus = remember { FocusRequester() }
    val entryRequester = if (navFocus != null) navFocus.contentEntry else localEntryFocus
    var focusRequested by remember { mutableStateOf(false) }
    // 记录上一次的 libraryEmpty：空库→非空时重置落焦标志（B-13-2）
    var wasEmpty by remember { mutableStateOf(libraryEmpty) }

    // 行序列：最近添加 → 各类型行。空行不进列表（不显示占位）。
    //
    // 「继续观看」不再单独占一行（2.2 定版）：它已经升格成顶部的主视觉轮播，
    // 页面上再摆一行同样的内容是重复。仓储里那行（CardType.Wide）在这里被过滤掉，
    // 它的数据由 [com.eleventv.tv.ui.HomeFeed.continueHeroes] 交给主视觉。
    val kindRows = rows.filterNot { it.cardType == CardType.Wide }
    // 行标题也要走资源：remember 的 key 里带上取好的文案，切语言时才会重算
    val recentTitle = stringResource(R.string.home_row_recent)
    val recentRow = remember(recent, recentTitle) {
        if (recent.isEmpty()) null else Row(id = "recent", title = recentTitle, items = recent)
    }
    val displayRows = remember(recentRow, kindRows) {
        listOfNotNull(recentRow) + kindRows
    }

    // 从详情页返回时，要恢复的那张卡可能在主视觉上，也可能在某一行里。
    // 打开的就是主视觉那部片时，交给主视觉的恢复逻辑，行内不再抢焦点。
    val heroIds = remember(heroes) { heroes.map { it.id } }
    val heroFocusId = focusId?.takeIf {
        HomeFocusRules.heroIndexFor(heroIds, it) != HomeFocusRules.NO_PAGE
    }
    val rowFocusId = focusId?.takeIf {
        HomeFocusRules.heroIndexFor(heroIds, it) == HomeFocusRules.NO_PAGE
    }
    // 有来源行提示时优先它，并校验这行里确实有目标卡；校验不过再退回「第一个含它的行」。
    // 「最近添加」与类型行经常同时含同一部片，没有这层提示就会退到最近添加。
    val focusRow = remember(displayRows, rowFocusId, focusRowId) {
        if (rowFocusId == null) {
            -1
        } else {
            val hinted = focusRowId
                ?.let { id -> displayRows.indexOfFirst { row -> row.id == id } }
                ?.takeIf { index -> index >= 0 && displayRows[index].items.any { it.id == rowFocusId } }
            hinted ?: displayRows.indexOfFirst { row -> row.items.any { it.id == rowFocusId } }
        }
    }

    LaunchedEffect(heroFocusId, pageScroll) {
        if (heroFocusId == null) return@LaunchedEffect
        // 只负责把竖向滚回顶部；横向上哪一页、聚焦哪张由 TVHeroCarousel 按 focusHeroId 处理
        runCatching { pageScroll.scrollToItem(0) }
    }

    LaunchedEffect(focusRow, rowFocusId, heroes) {
        if (rowFocusId == null) return@LaunchedEffect
        // 主视觉是第 0 项，行的 item 序号要整体后移一位。这个偏移 2.1 时代不存在
        // （首页没有主视觉），所以「行下标直接用」会滚到上一行。规则在纯函数里有单测。
        val itemIndex = HomeFocusRules.rowItemIndex(focusRow, heroes.size)
        if (itemIndex != HomeFocusRules.NO_PAGE) {
            runCatching { pageScroll.scrollToItem(itemIndex) }
        }
    }

    // 首次进入的落点，决策在 [HomeFocusRules.entry]：空态按钮 > 主视觉主按钮 > 首行首卡。
    // 已经带恢复意图（从详情返回）时让给上面的恢复逻辑，避免两边抢焦点。
    //
    // 执行交给 [landHomeEntry]：逐帧重试 + 需要时把竖向滚动拉回顶部。这两件事以前
    // 在启动、菜单↓、首行↑ 三处各写了一遍、注释也解释了三遍，现在只有一份。
    LaunchedEffect(heroes, displayRows.size, libraryEmpty) {
        // 空库扫描完成翻成有内容：此前落焦在已被销毁的空态按钮上，必须允许再落一次焦
        if (HomeFocusRules.shouldRelandAfterScan(wasEmpty, libraryEmpty)) {
            focusRequested = false
        }
        wasEmpty = libraryEmpty
        if (focusRequested) return@LaunchedEffect
        if (focusId != null) {
            focusRequested = true
            return@LaunchedEffect
        }
        focusRequested = landHomeEntry(
            target = HomeFocusRules.entry(
                emptyActionAvailable = libraryEmpty,
                heroCount = heroes.size,
            ),
            entryRequester = entryRequester,
            pageScroll = pageScroll,
            navFocus = navFocus,
        )
    }

    // 空态文案预先取好：`buildString` 的 lambda 不是 composable，里面调不了 stringResource
    val emptyScanDesc = stringResource(R.string.home_empty_scan_desc)
    val failedDirsLabel = stringResource(R.string.home_failed_dirs)

    Box(modifier = modifier.fillMaxSize()) {
        when {
            // 没有服务器：引导去设置。文案按规范 3.1 的空状态口径
            libraryEmpty && !hasServers -> StateView(
                title = stringResource(R.string.home_empty_no_source_title),
                description = stringResource(R.string.home_empty_no_source_desc),
                iconRes = R.drawable.ic_storage,
                brand = true,
                action = {
                    Box(Modifier.focusRequester(entryRequester)) {
                        TvButton(
                            onClick = onAddServer,
                            label = stringResource(R.string.home_action_add_source),
                            icon = R.drawable.ic_plus,
                            size = TvButtonSize.Large,
                            variant = TvButtonVariant.Primary,
                        )
                    }
                },
            )

            // 有服务器但库是空的：扫描中显示进度，否则给扫描入口
            libraryEmpty && scanning.status == JobStatus.Running -> ScanProgressView(scanning, onStopScan)

            libraryEmpty -> StateView(
                // 上一次扫描失败时必须把原因说出来。只写「媒体库是空的」，用户会以为
                // 片子被删了/库坏了，而真正的原因可能是 NAS 没连上
                title = if (scanning.status == JobStatus.Failed) {
                    stringResource(R.string.home_scan_failed_title)
                } else {
                    stringResource(R.string.home_empty_title)
                },
                description = buildString {
                    val base = scanning.error?.resolve() ?: emptyScanDesc
                    append(base)
                    // 失败目录路径清单：让「N 个目录读取失败」能落到具体哪条路径
                    if (scanning.details.isNotEmpty()) {
                        append("\n\n").append(failedDirsLabel)
                        scanning.details.forEach { append("\n · ").append(it) }
                    }
                },
                iconRes = R.drawable.ic_scan,
                action = {
                    Box(Modifier.focusRequester(entryRequester)) {
                        TvButton(
                            onClick = onScan,
                            label = if (scanning.status == JobStatus.Failed) {
                                stringResource(R.string.home_action_rescan)
                            } else {
                                stringResource(R.string.home_action_scan)
                            },
                            icon = R.drawable.ic_scan,
                            size = TvButtonSize.Large,
                            variant = TvButtonVariant.Primary,
                        )
                    }
                },
            )

            else -> Box(Modifier.fillMaxSize()) {
                LazyColumn(
                    state = pageScroll,
                    verticalArrangement = Arrangement.spacedBy(D.RowSpacing),
                    // 主视觉贴在顶部，不要额外上边距；底部让出按键提示条
                    contentPadding = PaddingValues(bottom = 72.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    if (heroes.isNotEmpty()) {
                        item("hero") {
                            TVHeroCarousel(
                                heroes = heroes,
                                onPlay = { id -> onPlayHero(id) },
                                playRequester = entryRequester,
                                onUpToNav = {
                                    navFocus?.focusNavTab()
                                    true
                                },
                                focusHeroId = heroFocusId,
                                onFocusHandled = onFocusHandled,
                            )
                        }
                    }

                    itemsIndexed(displayRows, key = { _, row -> row.id }) { index, row ->
                        val isFirst = index == 0
                        // 「继续播放」行（横版卡）点进去按续播口径直接起播，不进详情页；
                        // 其余类型行仍进详情页
                        val isContinueRow = row.cardType == CardType.Wide
                        // 类型行的标题在数据层是中文 kind.label；这里按 kind 重新取资源，
                        // 让切英文/繁中时行标题（电影/Movies、剧集/TV Shows…）跟着换。
                        val displayRow = row.kind?.let { kind ->
                            row.copy(title = stringResource(kind.labelRes))
                        } ?: row
                        TvRowSection(
                            row = displayRow,
                            onItemClick = if (isContinueRow) {
                                onPlayContinue
                            } else {
                                { summary -> onOpenTitle(row.id, summary) }
                            },
                            // 2.2 定版取消行标题右侧的「查看全部」：入口交给顶部菜单的分类标签，
                            // 行上不再多一个焦点位
                            onViewAll = null,
                            // 只有包含目标卡的那一行才接收恢复意图，否则每行都会去抢焦点
                            focusId = rowFocusId.takeIf { index == focusRow },
                            onFocusHandled = onFocusHandled,
                            // 首行按上：有主视觉回主按钮，没有就还给顶部菜单。
                            // 决策在 HomeFocusRules.upFromFirstRow，执行在 landHomeEntry
                            // （里面会先把列表滚回顶部，让被回收的主视觉重新组合，再逐帧聚焦）
                            onUpKey = if (isFirst) {
                                {
                                    scope.launch {
                                        landHomeEntry(
                                            target = HomeFocusRules.upFromFirstRow(heroes.size),
                                            entryRequester = entryRequester,
                                            pageScroll = pageScroll,
                                            navFocus = navFocus,
                                        )
                                    }
                                    true
                                }
                            } else {
                                null
                            },
                            // 主视觉已经占住菜单↓的入口，仅在没有主视觉时由首卡接住
                            isContentEntry = heroes.isEmpty() && isFirst,
                        )
                    }
                }

                // 扫描/刮削状态以悬浮胶囊的形式叠在右上角，不挤动主视觉：
                // 之前是「占位压在列表上方」的一整条，扫描一开始就把主视觉顶下去一截，
                // 看起来像在遮主视觉画面。改成悬浮后主视觉始终满屏，状态条只占右上角空档。
                if (busy) {
                    JobBanner(
                        scanning = scanning,
                        scraping = scraping,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = D.Md, end = D.ScreenPaddingX),
                    )
                }
            }
        }
    }
}

/** 扫描中的整页进度（库为空时没有列表可看，进度就是唯一的反馈） */
@Composable
private fun ScanProgressView(job: JobState, onStopScan: () -> Unit) {
    val connecting = stringResource(R.string.home_connecting)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(color = C.Brand, strokeWidth = 2.dp, modifier = Modifier.size(32.dp))
            VSpace(D.X2l)
            TvText(stringResource(R.string.home_scanning_title), style = T.PageTitle, color = C.Text1)
            VSpace(D.Md)
            TvText(
                text = job.message.resolve().ifBlank { connecting },
                style = T.Body2,
                color = C.Text2,
                maxLines = 1,
            )
            if (job.current > 0) {
                VSpace(D.Sm)
                TvText(
                    stringResource(R.string.home_scanned_files, job.current),
                    style = T.Caption,
                    color = C.Text3,
                )
            }
            // 库为空时这页没有任何其它可点的东西：不给停止入口，一次扫错目录
            // 就只能在电视上干等。这里必须是可聚焦、可点击的按钮（不用 loading）。
            VSpace(D.Xl)
            TvButton(
                onClick = onStopScan,
                label = stringResource(R.string.home_action_stop_scan),
                icon = R.drawable.ic_close,
                size = TvButtonSize.Large,
                variant = TvButtonVariant.Ghost,
            )
        }
    }
}

/**
 * 扫描 / 刮削进行中的状态条。
 *
 * 不阻塞浏览：用户可以继续在下面翻内容，状态条只提供状态与说明。
 * 它是**悬浮在内容右上角的一颗胶囊**，只占主视觉图上的空档，不把主视觉顶下去、
 * 也不遮底部按键提示。纯信息展示，没有可聚焦元素，不会抢焦点。
 */
@Composable
private fun JobBanner(
    scanning: JobState,
    scraping: JobState,
    modifier: Modifier = Modifier,
) {
    val active = if (scanning.status == JobStatus.Running) scanning else scraping
    val isScrape = scanning.status != JobStatus.Running
    val preparing = stringResource(R.string.home_preparing)
    val progressSep = stringResource(R.string.common_progress_sep)

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(D.Md),
        modifier = modifier
            .background(C.Ink1.copy(alpha = 0.92f), RoundedCornerShape(D.RadiusPoster))
            .padding(horizontal = D.Lg, vertical = D.Sm),
    ) {
        CircularProgressIndicator(
            color = if (isScrape) C.Brand else C.Mint,
            strokeWidth = 1.5.dp,
            modifier = Modifier.size(14.dp),
        )
        TVStatusBadge(
            text = if (isScrape) {
                stringResource(R.string.home_badge_scraping)
            } else {
                stringResource(R.string.home_badge_scanning)
            },
            tone = if (isScrape) TvBadgeTone.Primary else TvBadgeTone.Success,
        )
        TvText(
            text = buildString {
                append(active.message.resolve().ifBlank { preparing })
                if (active.total > 0) append(progressSep).append("${active.current}/${active.total}")
            },
            style = T.Caption,
            color = C.Text2,
            maxLines = 1,
        )
    }
}
