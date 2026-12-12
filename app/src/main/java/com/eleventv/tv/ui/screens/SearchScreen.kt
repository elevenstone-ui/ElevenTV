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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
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
import com.eleventv.tv.data.model.PlaybackRecord
import com.eleventv.tv.ui.components.TvPosterGrid
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.design.focusRing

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
    val index = remember(entries, initialMapping) {
        SearchIndex.build(entries) { title -> initialsOf(title, initialMapping::invoke) }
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
        filterAndSort(entries, criteria, index)
            .map { e -> e.toSummary(playbackById[e.id]) }
    }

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
            TvText("搜索", style = T.PageTitle, color = C.Text1)
            Box(Modifier.weight(1f))
            TvText("共 ${results.size} 部", style = T.Caption, color = C.Text3)
        }

        // 搜索框：输入即实时过滤。菜单按↓必须落到这里（不是海报第一卡），
        // 否则筛选 chip 和输入框都会被「菜单↓→海报 / 海报↑→菜单」两头夹死。
        com.eleventv.tv.ui.components.TvTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = "输入影片名称搜索",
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
            options = listOf("全部", "电影", "剧集", "动漫", "综艺"),
            selected = kind?.label ?: "全部",
            onPick = { name -> kind = MediaKind.entries.firstOrNull { it.label == name } },
            firstChipFocus = firstChipFocus,
        )

        // 排序
        FilterChipRow(
            label = "排序",
            options = listOf("最新更新", "最新上映", "影片评分"),
            selected = when (sort) {
                SortMode.LATEST_ADDED -> "最新更新"
                SortMode.LATEST_RELEASE -> "最新上映"
                SortMode.RATING -> "影片评分"
            },
            onPick = { name ->
                sort = when (name) {
                    "最新上映" -> SortMode.LATEST_RELEASE
                    "影片评分" -> SortMode.RATING
                    else -> SortMode.LATEST_ADDED
                }
            },
        )

        // 类型 / 年份（只列出库里出现过的，遥控器一排摆得下）
        val genres = remember(entries) { genreChoices(entries) }
        if (genres.isNotEmpty()) {
            FilterChipRow(
                label = "类型",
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
                label = "年份",
                options = decades.map { "${it}年代" },
                selected = decade?.let { "${it}年代" },
                allowNone = true,
                onPick = { pick ->
                    val d = pick.removeSuffix("年代").toIntOrNull()
                    decade = if (pick == decade?.let { "${it}年代" }) null else d
                },
            )
        }

        VSpace(D.Xl)

        if (results.isEmpty()) {
            StateView(
                title = "没有匹配的影片",
                description = if (query.isNotBlank() || genre != null || decade != null || kind != null) {
                    "换一个关键词或放宽筛选条件再试。"
                } else {
                    "媒体库里还没有内容。到设置页重新扫描。"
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
