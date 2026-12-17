package com.eleventv.tv.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.eleventv.tv.R
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.TitleSummary
import com.eleventv.tv.data.repo.toSummary
import com.eleventv.tv.data.search.IcuCharInitial
import com.eleventv.tv.data.search.SearchCriteria
import com.eleventv.tv.data.search.SearchIndex
import com.eleventv.tv.data.search.SortMode
import com.eleventv.tv.data.search.decadeChoices
import com.eleventv.tv.data.search.filterAndSort
import com.eleventv.tv.data.search.genreChoices
import com.eleventv.tv.data.search.initialsOf
import com.eleventv.tv.ui.ContentEntryTarget
import com.eleventv.tv.ui.LocalNavFocus
import com.eleventv.tv.ui.components.StateView
import com.eleventv.tv.ui.labelRes
import com.eleventv.tv.data.model.PlaybackRecord
import com.eleventv.tv.ui.components.TvPosterGrid
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.design.focusRing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 搜索页：对本地媒体库做「分类 + 排序 + 类型/年份筛选 + 首字母搜索」。
 *
 * 数据直接对 [entries] 过滤排序，不碰 repo——本地库几十到几千条，纯内存计算，
 * 没必要为它多开一层仓储接口。遥控器交互全部走 [focusRing] 的 chip，
 * 搜索框复用 [com.eleventv.tv.ui.components.TvTextField]（已处理 IME 弹出与方向键解锁）。
 *
 * 「首字母」搜索：汉字取其拼音首字母（设备侧 [IcuCharInitial]，系统 ICU 转写），
 * 所以「SMTS」能搜到「三体」。英文/数字按字符本身匹配。
 */
@Composable
fun SearchScreen(
    entries: List<LibraryEntry>,
    playback: List<PlaybackRecord>,
    onOpenTitle: (TitleSummary) -> Unit,
    modifier: Modifier = Modifier,
) {
    val navFocus = LocalNavFocus.current
    // 搜索框按↓的逃生出口：IME 开着时 moveFocus(Down) 搜不到下方 chip，
    // 显式请求第一个筛选 chip 并收起键盘，否则焦点锁死在输入框选不了标签。
    val firstChipFocus = remember { FocusRequester() }
    var query by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf<MediaKind?>(null) }
    var sort by remember { mutableStateOf(SortMode.LATEST_ADDED) }
    var genre by remember { mutableStateOf<String?>(null) }
    var decade by remember { mutableStateOf<Int?>(null) }

    val initialMapping = remember { IcuCharInitial() }

    // 拼音索引：只在媒体库快照变化时重建（逐字 ICU 转写是整库量级的开销），
    // 敲字时只是在这个索引上做 contains。原来是在过滤闭包里现算，
    // 等于每输入一个字符就把全库重新转写一遍。
    //
    // 2.2.24：构建挪到 Dispatchers.Default，不再在组合主线程同步跑 ICU（库几千条时
    // 进搜索页或扫描刷新都会卡一帧以上）。构建期间先用 SearchIndex.EMPTY 占位：
    // 缺条目时退回标题字面匹配，首帧照常出结果，索引就绪后自动补上拼音命中。
    val index by produceState<SearchIndex?>(initialValue = null, entries, initialMapping) {
        value = withContext(Dispatchers.Default) {
            SearchIndex.build(entries) { title -> initialsOf(title, initialMapping::invoke) }
        }
    }
    // 播放记录先按条目 id 建表：原来每条结果都 firstOrNull 扫一遍整份记录，
    // 几千部影片时是平方级比较，每次输入都会跑一遍。
    val playbackById = remember(playback) { playback.associateBy { it.entryId } }

    val criteria = remember(query, kind, sort, genre, decade) {
        SearchCriteria(
            kind = kind,
            genre = genre,
            decade = decade,
            query = query,
            sort = sort,
        )
    }

    val results = remember(entries, criteria, index, playbackById) {
        filterAndSort(entries, criteria, index ?: SearchIndex.EMPTY)
            .map { e -> e.toSummary(playbackById[e.id]) }
    }

    // chip 只认「显示文案」，所以文案在这里取好、点击时用下标映射回枚举。
    // 纪录片已并入剧集，分类 chip 里不出该项，所以 choices 不含 DOCUMENTARY。
    val allLabel = stringResource(R.string.common_all)
    val kindChoices = listOf(MediaKind.MOVIE, MediaKind.SERIES, MediaKind.ANIME, MediaKind.VARIETY)
    val kindLabels = kindChoices.map { stringResource(it.labelRes) }
    val sortModes = SortMode.entries
    val sortLabels = sortModes.map { stringResource(it.labelRes) }
    val decadeFmt = stringResource(R.string.search_decade_fmt)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(C.Ink0),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = D.ScreenPaddingX, end = D.ScreenPaddingX, top = D.Xl, bottom = D.Md),
        ) {
            TvText(stringResource(R.string.search_title), style = T.PageTitle, color = C.Text1)
            Box(Modifier.weight(1f))
            TvText(
                stringResource(R.string.search_count_fmt, results.size),
                style = T.Caption,
                color = C.Text3,
            )
        }

        // 搜索框：输入即实时过滤。菜单按↓必须落到这里（不是海报第一卡），
        // 否则筛选 chip 和输入框都会被「菜单↓→海报 / 海报↑→菜单」两头夹死。
        com.eleventv.tv.ui.components.TvTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = stringResource(R.string.search_placeholder),
            imeAction = ImeAction.Done,
            // 只有搜索页的入口才是输入框；海报网格在 SEARCH_FIELD 下已摘掉 contentEntry
            focusRequester = navFocus?.contentEntry
                ?.takeIf { navFocus.contentEntryTarget == ContentEntryTarget.SEARCH_FIELD },
            // 输入框↑直接回顶部菜单「搜索」：IME 开着时 moveFocus(Up) 搜不到被遮住的菜单项
            onUp = navFocus?.focusNavTab,
            downFocusRequester = firstChipFocus,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = D.ScreenPaddingX),
        )

        VSpace(D.Lg)

        // 分类：全部 / 电影 / 剧集 / 动漫 / 综艺（纪录片已并入剧集，不出项）
        VSpace(D.Xl)
        FilterChipRow(
            label = "",
            options = listOf(allLabel) + kindLabels,
            selected = kind?.let { stringResource(it.labelRes) } ?: allLabel,
            onPick = { name ->
                val picked = kindLabels.indexOf(name)
                kind = if (picked >= 0) kindChoices[picked] else null
            },
            firstChipFocus = firstChipFocus,
        )

        // 排序
        FilterChipRow(
            label = stringResource(R.string.search_sort_label),
            options = sortLabels,
            selected = stringResource(sort.labelRes),
            onPick = { name ->
                sort = sortModes.getOrElse(sortLabels.indexOf(name)) { SortMode.LATEST_ADDED }
            },
        )

        // 类型 / 年份（只列出库里出现过的，遥控器一排摆得下）
        // 类型名来自刮削元数据，属于「元数据语言」，不随界面语言翻译
        val genres = remember(entries) { genreChoices(entries) }
        if (genres.isNotEmpty()) {
            FilterChipRow(
                label = stringResource(R.string.search_filter_genre),
                options = genres,
                selected = genre,
                allowNone = true,
                onPick = { pick ->
                    // 再点一次已选中的类型 = 取消筛选
                    genre = if (pick == genre) null else pick
                },
            )
        }

        val decades = remember(entries) { decadeChoices(entries) }
        if (decades.isNotEmpty()) {
            FilterChipRow(
                label = stringResource(R.string.search_filter_year),
                options = decades.map { decadeFmt.format(it) },
                selected = decade?.let { decadeFmt.format(it) },
                allowNone = true,
                onPick = { pick ->
                    val d = Regex("\\d+").find(pick)?.value?.toIntOrNull()
                    decade = if (d == decade) null else d
                },
            )
        }

        VSpace(D.Xl)

        if (results.isEmpty()) {
            StateView(
                title = stringResource(R.string.search_empty_title),
                description = if (query.isNotBlank() || genre != null || decade != null || kind != null) {
                    stringResource(R.string.search_empty_filtered)
                } else {
                    stringResource(R.string.search_empty_library)
                },
                iconRes = com.eleventv.tv.R.drawable.ic_library,
                action = {},
            )
        } else {
            TvPosterGrid(
                items = results,
                onItemClick = onOpenTitle,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/**
 * 「标签 + 一排 chip」的筛选行。chip 用 [focusRing] 可聚焦可点击，
 * 遥控器左右在行内移动、上下跨行。[allowNone] 时已选 chip 再点一次可取消。
 *
 * [label] 传空字符串表示这一行没有左侧标签（如分类行，第一个 chip 就是「全部」）。
 */
@Composable
private fun FilterChipRow(
    label: String,
    options: List<String>,
    selected: String?,
    onPick: (String) -> Unit,
    allowNone: Boolean = false,
    firstChipFocus: FocusRequester? = null,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = D.ScreenPaddingX, vertical = D.Sm),
    ) {
        if (label.isNotBlank()) {
            TvText(
                text = label,
                style = T.Body2,
                color = C.Text2,
                modifier = Modifier
                    .padding(end = D.Lg)
                    .width(56.dp),
                maxLines = 1,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(D.Md)) {
            options.forEachIndexed { index, opt ->
                val isSel = opt == selected
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        // 底色在焦点环之后：scale 只缩放后面的绘制，否则环会跟胶囊脱开
                        .focusRing(
                            onClick = { onPick(opt) },
                            scale = 1.08f,
                            shape = CircleShape,
                            // 搜索框按↓的落点：requester 必须走 focusRing 的参数，
                            // 外挂 Modifier.focusRequester 与内部 clickable 不同链，会静默失败
                            requester = if (index == 0) firstChipFocus else null,
                        )
                        .background(if (isSel) C.SelectedTint else C.Glass, CircleShape)
                        .padding(horizontal = D.ChipPadH, vertical = D.Sm),
                ) {
                    TvText(
                        text = opt,
                        style = T.Caption.copy(fontWeight = if (isSel) FontWeight(700) else FontWeight(400)),
                        color = if (isSel) C.Mint else C.Text2,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
