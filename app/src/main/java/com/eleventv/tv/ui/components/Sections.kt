package com.eleventv.tv.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import com.eleventv.tv.data.model.CardType
import com.eleventv.tv.data.model.Row
import com.eleventv.tv.data.model.TitleSummary
import com.eleventv.tv.ui.ContentEntryTarget
import com.eleventv.tv.ui.LocalNavFocus
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.design.focusRing
import androidx.compose.foundation.shape.CircleShape

/**
 * 横向内容行。
 *
 * ## 30% 露出
 *
 * 行内容宽 = 屏宽 − 2×48dp，卡片宽 120 + 间距 13 → 960dp 屏上正好 6.5 张，
 * 右侧自然露出半张卡，用户才知道还能往右。这是遥控器交互里最重要的可发现性设计，
 * 所以卡片宽度不取整到刚好占满（那会让用户以为到头了）。
 *
 * ## 焦点滚动
 *
 * LazyRow 会在子项获得焦点时自动把它滚进可见区，不需要手写 `animateScrollToItem`；
 * 手写反而会和 Compose 的内置焦点滚动抢，表现为焦点跳动。
 *
 * ## 恢复焦点
 *
 * 唯一的例外是「从详情页退回来」：[focusId] 指定的那张卡可能根本没组合过
 * （在横向列表的可见区之外），也就谈不上让它获得焦点。此时先滚到它的下标，
 * 等一帧让它完成组合，再请求焦点；成功后立刻回调 [onFocusHandled]，
 * 让上层清掉这个一次性意图，之后的滚动不再抢焦点。
 */
@Composable
fun TvRowSection(
    row: Row,
    onItemClick: (TitleSummary) -> Unit,
    modifier: Modifier = Modifier,
    onViewAll: (() -> Unit)? = null,
    focusId: String? = null,
    onFocusHandled: () -> Unit = {},
    /**
     * 是否是页面上的第一行。
     *
     * 两件事只有第一行要做：接住顶部菜单按下来的焦点（第一张卡挂 [NavFocusState.contentEntry]），
     * 以及把按上键的焦点交还给顶部菜单的当前标签——否则空间搜索会挑一个水平最近的菜单项，
     * 常常是「搜索」「设置」。
     */
    isFirstRow: Boolean = false,
) {
    val listState = rememberLazyListState()
    val targetFocus = remember { FocusRequester() }
    val navFocus = LocalNavFocus.current
    val targetIndex = remember(row.id, focusId) {
        focusId?.let { id -> row.items.indexOfFirst { it.id == id } }?.takeIf { it >= 0 }
    }

    LaunchedEffect(row.id, targetIndex) {
        val index = targetIndex ?: return@LaunchedEffect
        runCatching { listState.scrollToItem(index) }
        // 组合到获得焦点至少隔一帧；失败（目标还没组合出来）就再等一帧重试
        repeat(4) {
            withFrameNanos { }
            if (runCatching { targetFocus.requestFocus() }.isSuccess) {
                onFocusHandled()
                return@LaunchedEffect
            }
        }
        onFocusHandled()
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = D.ScreenPaddingX, end = D.ScreenPaddingX, bottom = D.Md),
        ) {
            TvText(
                text = row.title,
                style = T.Title1,
                color = C.Text1,
                modifier = Modifier.weight(1f),
            )
            if (onViewAll != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .focusRing(onClick = onViewAll, scale = 1.0f, shape = CircleShape)
                        .padding(horizontal = D.Md, vertical = D.Xs),
                ) {
                    TvText("查看全部", style = T.Caption, color = C.Text2)
                }
            }
        }

        LazyRow(
            state = listState,
            horizontalArrangement = Arrangement.spacedBy(D.RowGap),
            // 上下留 10dp：焦点缩放与光晕需要空间，否则会被 LazyRow 裁掉
            contentPadding = PaddingValues(start = D.ScreenPaddingX, end = D.ScreenPaddingX, top = 10.dp, bottom = 10.dp),
            // 第一行按上键直接交还顶部菜单：preview 先于子项收到事件，能盖过空间导航
            modifier = if (isFirstRow && navFocus != null) {
                Modifier.onPreviewKeyEvent { e ->
                    if (e.type == KeyEventType.KeyDown && e.key == Key.DirectionUp) {
                        navFocus.focusNavTab()
                        true
                    } else {
                        false
                    }
                }
            } else {
                Modifier
            },
        ) {
            itemsIndexed(row.items, key = { _, item -> item.id }) { index, item ->
                // 焦点请求器要挂在卡片内部**真正可聚焦**的海报节点上，不能挂在外层列上：
                // 标题搬到海报下方后，外层 Column 不再是焦点目标，挂上去 requestFocus 会抛异常。
                // 同一个节点只挂一个 requester：两个并存时后挂的生效，前一个 requestFocus 会失败。
                val focusModifier = when {
                    item.id == focusId -> Modifier.focusRequester(targetFocus)
                    isFirstRow && index == 0 && navFocus != null &&
                        navFocus.contentEntryTarget == ContentEntryTarget.POSTER_FIRST ->
                        Modifier.focusRequester(navFocus.contentEntry)
                    else -> Modifier
                }
                if (row.cardType == CardType.Wide) {
                    WideCard(item = item, onClick = { onItemClick(item) }, focusModifier = focusModifier)
                } else {
                    PosterCard(item = item, onClick = { onItemClick(item) }, focusModifier = focusModifier)
                }
            }
        }
    }
}

/**
 * 海报墙（分类页）。
 *
 * 固定 6 列：960dp 宽的电视上 `(960 − 96) / (120 + 13) ≈ 6.4`，取 6 正好让右侧留白，
 * 卡宽 120dp 是三米观看距离下能看清评分的最小尺寸。屏幕更窄时列数由调用方下调，
 * 不用 [GridCells.Adaptive] 是因为它会在列数变化时留下半列空白，视觉上像渲染错误。
 *
 * [focusId] 与 [TvRowSection] 用法一致：从详情页返回时把焦点还给用户点开的那张海报。
 */
@Composable
fun TvPosterGrid(
    items: List<TitleSummary>,
    onItemClick: (TitleSummary) -> Unit,
    modifier: Modifier = Modifier,
    columns: Int = 6,
    focusId: String? = null,
    onFocusHandled: () -> Unit = {},
) {
    val gridState = rememberLazyGridState()
    val targetFocus = remember { FocusRequester() }
    val navFocus = LocalNavFocus.current
    // 当前聚焦项的下标：只有第一行的项要把上键交还顶部菜单，靠它判断「在不在第一行」
    var focusedIndex by remember { mutableIntStateOf(-1) }
    val targetIndex = remember(items, focusId) {
        focusId?.let { id -> items.indexOfFirst { it.id == id } }?.takeIf { it >= 0 }
    }

    LaunchedEffect(targetIndex) {
        val index = targetIndex ?: return@LaunchedEffect
        runCatching { gridState.scrollToItem(index) }
        repeat(4) {
            withFrameNanos { }
            if (runCatching { targetFocus.requestFocus() }.isSuccess) {
                onFocusHandled()
                return@LaunchedEffect
            }
        }
        onFocusHandled()
    }

    LazyVerticalGrid(
        state = gridState,
        columns = GridCells.Fixed(columns),
        horizontalArrangement = Arrangement.spacedBy(D.RowGap),
        verticalArrangement = Arrangement.spacedBy(D.RowSpacing),
        contentPadding = PaddingValues(
            start = D.ScreenPaddingX,
            end = D.ScreenPaddingX,
            top = 10.dp,
            bottom = BottomSpace,
        ),
        // 第一行按上键交还顶部菜单：preview 先于子项收到事件，能盖过空间导航。
        // 不在第一行时不拦，继续交给 Compose 往上走一行。
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (navFocus != null && navFocus.contentEntryTarget == ContentEntryTarget.POSTER_FIRST) {
                    Modifier.onPreviewKeyEvent { e ->
                        val firstRow = focusedIndex in 0 until columns
                        if (e.type == KeyEventType.KeyDown && e.key == Key.DirectionUp && firstRow) {
                            navFocus.focusNavTab()
                            true
                        } else {
                            false
                        }
                    }
                } else {
                    Modifier
                },
            ),
    ) {
        itemsIndexed(items, key = { _, item -> item.id }) { index, item ->
            // 同一个节点只挂一个 requester：两个并存时后挂的生效，前一个 requestFocus 会失败
            // 只有在「入口=首卡」的页面才挂 contentEntry。搜索页的入口是输入框，
            // 这里再挂就会把菜单↓抢到海报上，搜索框和筛选 chip 全被跳过。
            val focusModifier = when {
                item.id == focusId -> Modifier.focusRequester(targetFocus)
                index == 0 && navFocus != null &&
                    navFocus.contentEntryTarget == ContentEntryTarget.POSTER_FIRST ->
                    Modifier.focusRequester(navFocus.contentEntry)
                else -> Modifier
            }.onFocusChanged { if (it.isFocused) focusedIndex = index }
            PosterCard(
                item = item,
                onClick = { onItemClick(item) },
                focusModifier = focusModifier,
            )
        }
    }
}

/** 底部让出按键提示条的高度 */
private val BottomSpace = 64.dp
