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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import com.eleventv.tv.R
import com.eleventv.tv.data.model.CardType
import com.eleventv.tv.data.model.JobState
import com.eleventv.tv.data.model.JobStatus
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.Row
import com.eleventv.tv.data.model.TitleSummary
import com.eleventv.tv.ui.HomeHero
import com.eleventv.tv.ui.LocalNavFocus
import com.eleventv.tv.ui.components.StateView
import com.eleventv.tv.ui.components.TVHeroBanner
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
 * @param hero 主视觉内容；媒体库里没有带背景图的条目时为 null，此时整块不出
 * @param recent 「最近添加」条目（跨类型，按入库时间倒序）
 * @param pageScroll 竖向滚动状态，由 AppRoot 持有以跨页面保留
 */
@Composable
fun HomeScreen(
    rows: List<Row>,
    hero: HomeHero?,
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
    /** 主视觉「详情」 */
    onOpenHeroDetail: (String) -> Unit,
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
    val navFocus = LocalNavFocus.current

    val firstFocus = remember { FocusRequester() }
    // 主视觉主按钮的焦点请求器与「内容区入口」是同一个节点：
    // 菜单↓落这里、首行↑回这里、从详情页返回也回这里——三处指向同一块，不必各挂一个 requester
    // （同一个节点只能绑一个，绑两次时后绑的生效、前一个 requestFocus 会静默失败）。
    // 预览 / 单测等没有 [LocalNavFocus] 的场景退回本地 requester。
    val heroPlayFocus = remember { FocusRequester() }
    val heroRequester = if (navFocus != null) navFocus.contentEntry else heroPlayFocus
    var focusRequested by remember { mutableStateOf(false) }

    // 行序列：继续观看 → 最近添加 → 各类型行。空行不进列表（不显示占位）。
    // 标题按规范 3.1 叫「继续观看」：仓储里那行 id 是 continue，文案在页面这一层统一——
    // 仓储只负责「有哪几行、放哪些片」，措辞属于 UI。
    val continueRow = rows.firstOrNull { it.cardType == CardType.Wide }
        ?.copy(title = "继续观看")
    val kindRows = rows.filterNot { it.cardType == CardType.Wide }
    val recentRow = remember(recent) {
        if (recent.isEmpty()) null else Row(id = "recent", title = "最近添加", items = recent)
    }
    val displayRows = remember(continueRow, recentRow, kindRows) {
        listOfNotNull(continueRow, recentRow) + kindRows
    }

    // 从详情页返回时，要恢复的那张卡可能在主视觉上，也可能在某一行里。
    // 打开的就是主视觉那部片时，交给主视觉的恢复逻辑，行内不再抢焦点。
    val heroFocusId = focusId?.takeIf { it == hero?.id }
    val rowFocusId = focusId?.takeIf { it != hero?.id }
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
        runCatching { pageScroll.scrollToItem(0) }
        repeat(4) {
            withFrameNanos { }
            if (runCatching { heroRequester.requestFocus() }.isSuccess) {
                onFocusHandled()
                return@LaunchedEffect
            }
        }
        onFocusHandled()
    }

    LaunchedEffect(focusRow, rowFocusId, hero?.id) {
        if (rowFocusId == null) return@LaunchedEffect
        if (focusRow >= 0) {
            // 主视觉是 LazyColumn 的第 0 项，行下标要整体后移一位，
            // 否则从详情页退回时会滚到上一行（2.1 时代首页没有主视觉，这里不会撞上）
            val offset = if (hero != null) 1 else 0
            runCatching { pageScroll.scrollToItem(focusRow + offset) }
        }
    }

    // 首次进入的落点：有主视觉落主按钮；库为空落空态按钮；既没主视觉又没内容落首卡。
    // 已经带恢复意图（从详情返回）时让给上面的恢复逻辑，避免两边抢焦点。
    //
    // **必须逐帧重试**：LazyColumn 的子项是在测量阶段才组合出来的，LaunchedEffect 跑在
    // 组合之后、布局之前，此时 requester 还没挂到节点上，requestFocus 会直接抛异常——
    // 一帧就放弃的话焦点会掉到组合里最靠前的可聚焦元素（顶部导航），表现为
    // 「打开应用焦点在首页标签上，按↓先回菜单」。
    LaunchedEffect(hero?.id, displayRows.size, libraryEmpty) {
        if (focusRequested) return@LaunchedEffect
        if (focusId != null) {
            focusRequested = true
            return@LaunchedEffect
        }
        repeat(4) {
            withFrameNanos { }
            val landed = when {
                libraryEmpty -> runCatching { firstFocus.requestFocus() }.isSuccess
                hero != null -> runCatching { heroRequester.requestFocus() }.isSuccess
                else -> runCatching { navFocus?.contentEntry?.requestFocus() }.isSuccess
            }
            if (landed) {
                focusRequested = true
                return@LaunchedEffect
            }
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        when {
            // 没有服务器：引导去设置。文案按规范 3.1 的空状态口径
            libraryEmpty && !hasServers -> StateView(
                title = "还没有媒体内容",
                description = "添加 NAS 或 WebDAV 媒体来源，开始建立你的家庭影院。",
                iconRes = R.drawable.ic_storage,
                brand = true,
                action = {
                    Box(Modifier.focusRequester(firstFocus)) {
                        TvButton(
                            onClick = onAddServer,
                            label = "添加媒体来源",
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
                title = if (scanning.status == JobStatus.Failed) "扫描失败" else "还没有媒体内容",
                description = buildString {
                    val base = scanning.error
                        ?: "媒体来源已配置，但还没有扫描到视频。点下面的按钮开始扫描，扫完会自动刮削。"
                    append(base)
                    // 失败目录路径清单：让「N 个目录读取失败」能落到具体哪条路径
                    if (scanning.details.isNotEmpty()) {
                        append("\n\n读取失败的目录：")
                        scanning.details.forEach { append("\n · ").append(it) }
                    }
                },
                iconRes = R.drawable.ic_scan,
                action = {
                    Box(Modifier.focusRequester(firstFocus)) {
                        TvButton(
                            onClick = onScan,
                            label = if (scanning.status == JobStatus.Failed) "重新扫描" else "扫描媒体库",
                            icon = R.drawable.ic_scan,
                            size = TvButtonSize.Large,
                            variant = TvButtonVariant.Primary,
                        )
                    }
                },
            )

            else -> Column(Modifier.fillMaxSize()) {
                if (busy) {
                    JobBanner(scanning = scanning, scraping = scraping)
                }

                LazyColumn(
                    state = pageScroll,
                    verticalArrangement = Arrangement.spacedBy(D.RowSpacing),
                    // 主视觉贴在顶部，不要额外上边距；底部让出按键提示条
                    contentPadding = PaddingValues(bottom = 72.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    if (hero != null) {
                        item("hero") {
                            TVHeroBanner(
                                hero = hero,
                                onPlay = { onPlayHero(hero.id) },
                                onDetail = { onOpenHeroDetail(hero.id) },
                                playRequester = heroRequester,
                                onUpToNav = {
                                    navFocus?.focusNavTab()
                                    true
                                },
                            )
                        }
                    }

                    itemsIndexed(displayRows, key = { _, row -> row.id }) { index, row ->
                        val isFirst = index == 0
                        // 「继续播放」行没有对应的分类页，不能给它一个点了没反应的「查看全部」
                        val kind = MediaKind.entries.firstOrNull { it.name.lowercase() == row.id }
                        // 「继续播放」行（横版卡）点进去按续播口径直接起播，不进详情页；
                        // 其余类型行仍进详情页
                        val isContinueRow = row.cardType == CardType.Wide
                        TvRowSection(
                            row = row,
                            onItemClick = if (isContinueRow) {
                                onPlayContinue
                            } else {
                                { summary -> onOpenTitle(row.id, summary) }
                            },
                            onViewAll = kind?.let { k -> { onViewAll(k) } },
                            // 只有包含目标卡的那一行才接收恢复意图，否则每行都会去抢焦点
                            focusId = rowFocusId.takeIf { index == focusRow },
                            onFocusHandled = onFocusHandled,
                            // 首行按上键：有主视觉回主视觉主按钮，否则交还顶部菜单
                            onUpKey = if (isFirst) {
                                {
                                    if (hero != null) {
                                        runCatching { heroRequester.requestFocus() }.isSuccess
                                    } else {
                                        navFocus?.focusNavTab()
                                        true
                                    }
                                }
                            } else {
                                null
                            },
                            // 主视觉已经占住菜单↓的入口，仅在没有主视觉时由首卡接住
                            isContentEntry = hero == null && isFirst,
                        )
                    }
                }
            }
        }
    }
}

/** 扫描中的整页进度（库为空时没有列表可看，进度就是唯一的反馈） */
@Composable
private fun ScanProgressView(job: JobState, onStopScan: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(color = C.Brand, strokeWidth = 2.dp, modifier = Modifier.size(32.dp))
            VSpace(D.X2l)
            TvText("正在扫描媒体库", style = T.PageTitle, color = C.Text1)
            VSpace(D.Md)
            TvText(
                text = job.message.ifBlank { "正在连接服务器…" },
                style = T.Body2,
                color = C.Text2,
                maxLines = 1,
            )
            if (job.current > 0) {
                VSpace(D.Sm)
                TvText("已扫描 ${job.current} 个文件", style = T.Caption, color = C.Text3)
            }
            // 库为空时这页没有任何其它可点的东西：不给停止入口，一次扫错目录
            // 就只能在电视上干等。这里必须是可聚焦、可点击的按钮（不用 loading）。
            VSpace(D.Xl)
            TvButton(
                onClick = onStopScan,
                label = "停止扫描",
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
 * 它是**常驻在内容之上的一条细带**，不压在主视觉上、也不遮按键提示。
 */
@Composable
private fun JobBanner(
    scanning: JobState,
    scraping: JobState,
) {
    val active = if (scanning.status == JobStatus.Running) scanning else scraping
    val isScrape = scanning.status != JobStatus.Running

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(D.Lg),
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = D.ScreenPaddingX, end = D.ScreenPaddingX, top = D.Md)
            .background(C.Ink1, RoundedCornerShape(D.RadiusPoster))
            .padding(horizontal = D.Xl, vertical = D.Md),
    ) {
        CircularProgressIndicator(
            color = if (isScrape) C.Brand else C.Mint,
            strokeWidth = 1.5.dp,
            modifier = Modifier.size(14.dp),
        )
        Column(Modifier.weight(1f)) {
            TVStatusBadge(
                text = if (isScrape) "正在刮削" else "正在扫描",
                tone = if (isScrape) TvBadgeTone.Primary else TvBadgeTone.Success,
            )
            VSpace(D.Xs)
            TvText(
                text = buildString {
                    append(active.message.ifBlank { "准备中…" })
                    if (active.total > 0) append("　${active.current}/${active.total}")
                },
                style = T.Caption,
                color = C.Text2,
                maxLines = 1,
            )
        }

        TvText(
            text = "设置页可手动触发",
            style = T.Caption,
            color = C.Text3,
            maxLines = 1,
        )
    }
}
