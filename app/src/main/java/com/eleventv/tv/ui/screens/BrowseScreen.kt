package com.eleventv.tv.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.eleventv.tv.R
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.TitleSummary
import com.eleventv.tv.ui.LibraryFilters
import com.eleventv.tv.ui.LibraryQuery
import com.eleventv.tv.ui.LocalNavFocus
import com.eleventv.tv.ui.PosterGrid
import com.eleventv.tv.ui.SpecFilter
import com.eleventv.tv.ui.TitleSort
import com.eleventv.tv.ui.WatchFilter
import com.eleventv.tv.ui.labelRes
import com.eleventv.tv.ui.components.StateView
import com.eleventv.tv.ui.components.TVChoiceDialog
import com.eleventv.tv.ui.components.TVFilterChip
import com.eleventv.tv.ui.components.TvButton
import com.eleventv.tv.ui.components.TvButtonVariant
import com.eleventv.tv.ui.components.TvPosterGrid
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T

/** 分类页上的三个选择弹窗 */
private enum class BrowsePicker { Year, Genre, Sort }

/**
 * 分类页：某一类型的全部海报。
 *
 * ## 筛选与排序
 *
 * 2.2.24 起整个筛选排序菜单默认收起：海报墙首屏优先给内容，只留一个「筛选与排序」
 * 开关和当前生效条件的摘要；点开后展开全部 chip，再点收起。规则本身都在
 * [LibraryFilters] 里，这个页面只负责「把 query 交给它、把结果画出来」。
 *
 * 年份和类型做成弹窗而不是常驻 chip：一部剧的类型能到七八个、年份横跨几十年，
 * 全摊在筛选行里会挤掉状态这些高频项，遥控器要横移很多格才够得着。
 *
 * ## 从内容区进来 vs 从顶部菜单进来
 *
 * 从顶部菜单切过来时焦点本来就停在那个标签上，应该**留在菜单**（按↓才进海报墙，
 * 按←→还能换标签）。从首页的「查看全部」进来则没有这个前提：点击时焦点在内容区，
 * 页面一换，原来那个节点没了，Compose 会把焦点落到组合里最靠前的可聚焦元素——
 * 也就是顶部菜单的「首页」，用户得先按↓再往右挪到自己想看的那一类。
 * [requestInitialFocus] 就是这两种来路的区分，进来直接把焦点交给筛选排序开关。
 *
 * @param requestInitialFocus 进入本页时是否主动把焦点交给内容区（从内容区进来时置 true）
 */
@Composable
fun BrowseScreen(
    kind: MediaKind,
    items: List<TitleSummary>,
    onOpenTitle: (TitleSummary) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    focusId: String? = null,
    onFocusHandled: () -> Unit = {},
    requestInitialFocus: Boolean = false,
    onInitialFocusHandled: () -> Unit = {},
) {
    val navFocus = LocalNavFocus.current

    // 内容区的入口：菜单↓落在筛选排序开关上（收起态唯一可见的筛选入口）。
    //
    // 不落在第一张海报上，否则筛选入口在视觉上明明在网格上方，却永远按不到——
    // 用户会以为这一页没有筛选功能。网格那边传 attachContentEntry = false，
    // 把这个 requester 让给筛选开关；展开后网格首行按↑也回到同一个开关。
    val localEntryFocus = remember { FocusRequester() }
    val entryRequester = navFocus?.contentEntry ?: localEntryFocus

    // 筛选状态按类型记：从电影切到剧集再切回来，不该带着上一类的筛选条件。
    // 排序也一并重置，避免「我明明选过评分排序」和实际不符。
    var query by remember(kind) { mutableStateOf(LibraryQuery()) }
    var picker by remember(kind) { mutableStateOf<BrowsePicker?>(null) }
    // 菜单默认收起；切分类也回到收起，首屏不堆一排 chip。
    var filterExpanded by remember(kind) { mutableStateOf(false) }

    val filtered = remember(items, query) { LibraryFilters.apply(items, query) }
    val years = remember(items) { LibraryFilters.years(items) }
    val genres = remember(items) { LibraryFilters.genres(items) }

    // 弹窗与 chip 都是「按显示文案取值」的 API，所以在 composable 里先把文案取好、
    // 点击时用下标映射回枚举——onClick 里调不了 stringResource。
    val yearFmt = stringResource(R.string.common_year_fmt)
    val sortEntries = TitleSort.entries
    val sortLabels = sortEntries.map { stringResource(it.labelRes) }
    val kindLabel = stringResource(kind.labelRes)

    // 从详情页退回来（focusId != null）时交给 TvPosterGrid 的恢复逻辑，这里不再抢。
    // 逐帧重试的原因同首页：LaunchedEffect 跑在布局之前，网格子项的 requester 还没挂上。
    //
    // 落点是内容入口（contentEntry）：有海报时它挂在第一张卡上，没有海报时挂在
    // 「清除筛选」按钮上（空结果态）。两处共用同一个 requester，进来总能落上一个。
    LaunchedEffect(requestInitialFocus, items.size, filtered.size) {
        if (!requestInitialFocus || focusId != null) return@LaunchedEffect
        repeat(4) {
            withFrameNanos { }
            if (runCatching { entryRequester.requestFocus() }.isSuccess) {
                onInitialFocusHandled()
                return@LaunchedEffect
            }
        }
        onInitialFocusHandled()
    }

    when (picker) {
        BrowsePicker.Year -> TVChoiceDialog(
            title = stringResource(R.string.browse_filter_year_title),
            options = years.map { yearFmt.format(it) },
            selected = query.year?.let { yearFmt.format(it) },
            allLabel = stringResource(R.string.browse_filter_year_all),
            // 文案里可能带「年」也可能只是数字（英文），统一从串里抠数字
            onSelect = { label -> query = query.copy(year = label?.let(::yearOfLabel)) },
            onDismiss = { picker = null },
        )

        BrowsePicker.Genre -> TVChoiceDialog(
            title = stringResource(R.string.browse_filter_genre_title),
            options = genres,
            selected = query.genre,
            allLabel = stringResource(R.string.browse_filter_genre_all),
            onSelect = { genre -> query = query.copy(genre = genre) },
            onDismiss = { picker = null },
        )

        BrowsePicker.Sort -> TVChoiceDialog(
            title = stringResource(R.string.browse_filter_sort_title),
            options = sortLabels,
            selected = stringResource(query.sort.labelRes),
            allLabel = null,
            onSelect = { label ->
                query = query.copy(
                    sort = sortEntries.getOrElse(sortLabels.indexOf(label)) { TitleSort.AddedDesc },
                )
            },
            onDismiss = { picker = null },
            width = 520,
        )

        null -> Unit
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(C.Ink0),
    ) {
        // ---- 标题行：页面名 / 数量 ----
        // 不再放「首页」按钮：筛选行接管了首行按↑的落点，它实际上永远聚焦不到。
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(D.Lg),
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = D.ScreenPaddingX, end = D.ScreenPaddingX, top = D.Xl, bottom = D.Md),
        ) {
            TvText(kindLabel, style = T.PageTitle, color = C.Text1)
            Box(Modifier.padding(top = D.Md)) {
                TvText(
                    // 有筛选时同时给「筛出来的」和「总共的」：只写一个数字，
                    // 用户分不清是库变少了还是筛选生效了
                    text = if (query.hasFilter) {
                        stringResource(R.string.common_filtered_titles_fmt, filtered.size, items.size)
                    } else {
                        stringResource(R.string.common_count_titles_fmt, items.size)
                    },
                    style = T.Caption,
                    color = C.Text3,
                )
            }
        }

        // ---- 筛选排序菜单：默认收起，点开后才展开全部条件 ----
        //
        // 收起态只留一个开关，右侧用一行摘要写明当前生效的条件和排序：
        // 否则用户看到数量变少却不知道被什么筛了，只能逐项展开排查。
        val activeSummary = if (filterExpanded) {
            ""
        } else {
            buildList {
                when (query.watch) {
                    WatchFilter.Unwatched -> add(stringResource(R.string.browse_chip_unwatched))
                    WatchFilter.Watched -> add(stringResource(R.string.browse_chip_watched))
                    WatchFilter.All -> Unit
                }
                when (query.spec) {
                    SpecFilter.Uhd -> add("4K")
                    SpecFilter.Hdr -> add("HDR·DV")
                    SpecFilter.All -> Unit
                }
                query.year?.let { add(yearFmt.format(it)) }
                query.genre?.let { add(it) }
                if (query.sort != TitleSort.AddedDesc) {
                    add(stringResource(R.string.browse_chip_sort_fmt, stringResource(query.sort.labelRes)))
                }
            }.joinToString(" · ")
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(D.Md),
            modifier = Modifier
                .fillMaxWidth()
                // 上下留出焦点环放大与光晕的空间，否则会被下一行内容压住
                .padding(vertical = 6.dp)
                .padding(start = D.ScreenPaddingX, end = D.ScreenPaddingX),
        ) {
            TVFilterChip(
                label = stringResource(
                    if (filterExpanded) R.string.browse_filter_collapse
                    else R.string.browse_filter_expand,
                ),
                selected = filterExpanded || query.hasFilter,
                onClick = { filterExpanded = !filterExpanded },
                requester = entryRequester,
            )
            if (activeSummary.isNotEmpty()) {
                TvText(
                    text = activeSummary,
                    style = T.Caption,
                    color = C.Text3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        if (filterExpanded) {
            // 展开后的条件行：五个条件 + 两个弹窗入口 + 排序。
            //
            // 用 Row + horizontalScroll 而不是 LazyRow：一共不到十项，全部组合的开销可以忽略，
            // 而 LazyRow 会回收视口外的 chip，从弹窗回来时焦点可能落在一个还没组合的项上。
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(D.Md),
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    // 上下留出焦点环放大与光晕的空间，否则会被下一行内容压住
                    .padding(vertical = 6.dp)
                    .padding(start = D.ScreenPaddingX),
            ) {
                TVFilterChip(
                    label = stringResource(R.string.browse_chip_all),
                    selected = !query.hasFilter,
                    onClick = { query = LibraryQuery(sort = query.sort) },
                )
                TVFilterChip(
                    label = stringResource(R.string.browse_chip_unwatched),
                    selected = query.watch == WatchFilter.Unwatched,
                    onClick = {
                        query = query.copy(
                            watch = if (query.watch == WatchFilter.Unwatched) WatchFilter.All else WatchFilter.Unwatched,
                        )
                    },
                )
                TVFilterChip(
                    label = stringResource(R.string.browse_chip_watched),
                    selected = query.watch == WatchFilter.Watched,
                    onClick = {
                        query = query.copy(
                            watch = if (query.watch == WatchFilter.Watched) WatchFilter.All else WatchFilter.Watched,
                        )
                    },
                )
                TVFilterChip(
                    label = "4K",
                    selected = query.spec == SpecFilter.Uhd,
                    onClick = {
                        query = query.copy(spec = if (query.spec == SpecFilter.Uhd) SpecFilter.All else SpecFilter.Uhd)
                    },
                )
                TVFilterChip(
                    label = "HDR·DV",
                    selected = query.spec == SpecFilter.Hdr,
                    onClick = {
                        query = query.copy(spec = if (query.spec == SpecFilter.Hdr) SpecFilter.All else SpecFilter.Hdr)
                    },
                )
                TVFilterChip(
                    label = query.year?.let { yearFmt.format(it) }
                        ?: stringResource(R.string.browse_chip_year),
                    selected = query.year != null,
                    onClick = { picker = BrowsePicker.Year },
                )
                TVFilterChip(
                    label = query.genre ?: stringResource(R.string.browse_chip_genre),
                    selected = query.genre != null,
                    onClick = { picker = BrowsePicker.Genre },
                )
                TVFilterChip(
                    label = stringResource(
                        R.string.browse_chip_sort_fmt,
                        stringResource(query.sort.labelRes),
                    ),
                    // 排序不是筛选，不点亮成主色，否则用户会以为有未清除的条件
                    selected = false,
                    onClick = { picker = BrowsePicker.Sort },
                )
                // 滚动到末尾时留出右边距，最后一个 chip 的焦点环不会被屏幕边缘切掉
                Spacer(Modifier.width(D.ScreenPaddingX))
            }
        }

        when {
            items.isEmpty() -> StateView(
                title = stringResource(R.string.browse_empty_title, kindLabel),
                description = stringResource(R.string.browse_empty_desc, kindLabel),
                iconRes = R.drawable.ic_library,
                action = {
                    TvButton(
                        onClick = onBack,
                        label = stringResource(R.string.browse_action_back_home),
                        icon = R.drawable.ic_chevron_left,
                        variant = TvButtonVariant.Primary,
                    )
                },
            )

            // 有内容但被筛空了：必须说清楚是「筛的」，不是「库坏了」，
            // 并给一个一键清除的出口，否则用户只能一个个把 chip 点回去
            filtered.isEmpty() -> StateView(
                title = stringResource(R.string.browse_filtered_empty_title),
                description = stringResource(R.string.browse_filtered_empty_desc, kindLabel, items.size),
                iconRes = R.drawable.ic_library,
                action = {
                    TvButton(
                        onClick = { query = LibraryQuery(sort = query.sort) },
                        label = stringResource(R.string.browse_action_clear_filter),
                        icon = R.drawable.ic_refresh,
                        variant = TvButtonVariant.Primary,
                    )
                },
            )

            else -> {
                VSpace(D.Sm)
                BoxWithConstraints(Modifier.weight(1f)) {
                    // 列数按可用宽度算（扣掉左右页边距），不写死 6 列。
                    // 算法在 PosterGrid 里，有单测；1080p 下结果仍是 6 列。
                    val available = maxWidth - D.ScreenPaddingX * 2
                    TvPosterGrid(
                        items = filtered,
                        onItemClick = onOpenTitle,
                        modifier = Modifier.fillMaxSize(),
                        columns = PosterGrid.columns(available.value),
                        focusId = focusId,
                        onFocusHandled = onFocusHandled,
                        // 入口已经给了筛选排序开关，网格不再抢
                        attachContentEntry = false,
                        // 第一行按↑回筛选排序开关，而不是直接跳回顶部菜单：
                        // 筛选菜单就在上面，跳过它会让用户以为这一页没有筛选（尤其收起态）
                        onFirstRowUp = { runCatching { entryRequester.requestFocus() }.isSuccess },
                    )
                }
            }
        }
    }
}

/** 从年份文案里还原数字：中文「1980 年」、英文「1980」都要认 */
private fun yearOfLabel(label: String): Int? =
    Regex("\\d+").find(label)?.value?.toIntOrNull()
