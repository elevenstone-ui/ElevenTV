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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.Image
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.eleventv.tv.R
import com.eleventv.tv.data.iptv.IptvTab
import com.eleventv.tv.data.iptv.LiveChannel
import com.eleventv.tv.data.repo.ElevenRepository
import com.eleventv.tv.ui.components.StateView
import com.eleventv.tv.ui.components.TvButton
import com.eleventv.tv.ui.components.TvButtonVariant
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.TvTextField
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.upToNavTab
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.design.focusRing
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import com.eleventv.tv.ui.sound.LocalUiSound

/** 无筛选时默认展示的前 N 台，其余折叠；够遥控器在几屏内找到常用台，又不至于一次铺上千行 */
private const val COLLAPSED_LIMIT = 50

/**
 * 直播页：国内 / 全球两个栏目，各用一个 M3U 源。
 *
 * 进页面就按当前栏目拉一次源（带条件请求，服务端没变走 304 直接复用缓存文本），
 * 频道列表是临时拉取的、不进媒体库，所以这里只读 repo 的两个直播状态流，
 * 不碰扫描/刮削那套持久化逻辑。台标走 Coil，加载失败时落到占位底色。
 *
 * 遥控器交互全部走 [focusRing]：栏目 chip 左右切，频道行上下移、OK 起播。
 */
@Composable
fun LiveScreen(
    repo: ElevenRepository,
    /** 起播某个频道（由路由层接到 [com.eleventv.tv.ui.player.PlayerActivity.intentLive]） */
    onPlayChannel: (LiveChannel) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    // 输入框按「上」跳回标签行的出口：挂在当前选中的 chip 上（见 TabChipRow）
    val upFocus = remember { FocusRequester() }
    // 默认落在「收藏」：直播里用得最多的是常看的台，源列表反而最少
    var tab by remember { mutableStateOf(IptvTab.FAVORITES) }
    var refreshing by remember { mutableStateOf(false) }
    var stale by remember { mutableStateOf(false) }
    var fetchError by remember { mutableStateOf(false) }
    var refreshJob by remember { mutableStateOf<Job?>(null) }

    val domestic by repo.iptvDomestic.collectAsState()
    val world by repo.iptvWorld.collectAsState()
    val favorites by repo.liveFavorites.collectAsState()
    val probe by repo.liveProbe.collectAsState()
    val isFavoritesTab = tab == IptvTab.FAVORITES
    val channels = when (tab) {
        IptvTab.FAVORITES -> favorites
        IptvTab.DOMESTIC -> domestic
        IptvTab.WORLD -> world
    }
    // 收藏里存的是频道快照（自带 url/name），按 id 建索引查「是否已收藏」是 O(1)
    val favoriteIds = remember(favorites) { favorites.mapTo(HashSet()) { it.id } }

    // 信号探测：只有明确探到「没信号」(false) 的才隐藏；还没探到的（表里没这个 id）
    // 先按可用显示——否则刚进页面时探测没跑完，列表会空一片。
    // 收藏栏不过滤：那是用户亲手存下的台，即使暂时没信号也让他看得到、自己决定删不删。
    var focusedChannelId by remember { mutableStateOf<String?>(null) }

    // **不把焦点放进 key**：旧实现每按一次方向键就对全部频道重过滤并生成新 List
    // 交给 LazyColumn，world 源上万台时按键明显发滞。这里只依赖源数据与探测结果。
    val aliveChannels = remember(channels, probe, isFavoritesTab) {
        if (isFavoritesTab) channels else channels.filter { probe[it.id] != false }
    }

    // 焦点所在那一行即使探到没信号也先留着：列表项在焦点脚下消失会让 Compose
    // 清空焦点、方向键随即失灵（和之前「返回键不响应」是同一类根因）。等焦点移开，
    // 它下一次重组自然消失。
    //
    // 插回原位而不是重算整表：常态下 `any` 命中直接返回同一实例，LazyColumn 零 diff；
    // 只有焦点行真的被探死时才构造一次新列表，插入位置按它在全集中的原始次序推出来。
    val shownChannels = remember(channels, aliveChannels, focusedChannelId) {
        val id = focusedChannelId
        if (id == null || aliveChannels.any { it.id == id }) {
            aliveChannels
        } else {
            val original = channels.indexOfFirst { it.id == id }
            if (original < 0) {
                aliveChannels
            } else {
                // aliveChannels 是 channels 保序的子序列，所以「排它前面的存活台数」
                // 就是它在过滤后列表里的位置
                var insertAt = 0
                for (i in 0 until original) if (probe[channels[i].id] != false) insertAt++
                aliveChannels.toMutableList().apply { add(insertAt, channels[original]) }
            }
        }
    }
    val hiddenByProbe = channels.size - aliveChannels.size
    // 已探过的台数（用于进度显示）：只统计当前栏目里出现的 id
    val probedCount = remember(channels, probe) {
        if (channels.isEmpty()) 0 else channels.count { probe.containsKey(it.id) }
    }

    // 台名筛选：打几个字就把上千台收窄到几个（匹配台名 / 分组 / 语言，忽略大小写）。
    // 切栏目或清空筛选时重置「展开全部」，避免旧状态把已折叠的列表又展开。
    var query by remember { mutableStateOf("") }
    var expanded by remember { mutableStateOf(false) }
    // 切栏目时清空搜索词与折叠态：收藏栏不显示搜索框，残留的 query 会隐形过滤列表
    LaunchedEffect(tab) {
        query = ""
        expanded = false
    }
    LaunchedEffect(query) { if (query.isEmpty()) expanded = false }

    // 进页面即把焦点放到当前选中的标签 chip：否则新页面没有确定的焦点落点，
    // 方向键会「按了没反应」，也就切不到国内/全球。（首页/海报墙同样会在进入时主动 requestFocus）
    LaunchedEffect(Unit) {
        runCatching { upFocus.requestFocus() }
    }

    val trimmedQuery = query.trim()
    // 先按关键字过滤（在「有信号」的集合上过滤，失效台不参与搜索）；没有关键字时保留全部
    val filtered = remember(shownChannels, trimmedQuery) {
        if (trimmedQuery.isEmpty()) shownChannels
        else shownChannels.filter {
            it.name.contains(trimmedQuery, ignoreCase = true) ||
                it.group.contains(trimmedQuery, ignoreCase = true) ||
                it.language.contains(trimmedQuery, ignoreCase = true)
        }
    }
    // 有筛选结果时全部展示（用户是主动找这几台，不该再折叠）；
    // 无筛选时默认只显示前 [COLLAPSED_LIMIT] 台，其余折叠，点「展开全部」看全。
    val collapsed = trimmedQuery.isEmpty() && !expanded
    val visible = if (collapsed) filtered.take(COLLAPSED_LIMIT) else filtered

    /** 拉当前栏目：先取消上一次没跑完的，避免切栏目的旧请求覆盖新结果 */
    fun refresh() {
        // 取消旧任务后必须自己把 loading 态收回：被 cancel 的协程不会再执行
        // `refreshing = false`，否则切栏目/切收藏时会卡在「刷新中…」且刷新按钮一直禁用。
        refreshJob?.cancel()
        refreshJob = null
        refreshing = false
        stale = false
        fetchError = false

        // 收藏栏是纯本地数据，不拉远端源：不进 refreshing 态，直接让 UI 读状态流。
        // 收藏栏的刷新按钮在顶栏被隐藏，但遥控器切到收藏再点刷新也绝不该打网络。
        if (tab == IptvTab.FAVORITES) return

        refreshing = true
        refreshJob = scope.launch {
            try {
                val r = repo.refreshIptv(tab)
                stale = r.stale
                fetchError = r.error != 0 && r.channels.isEmpty()
            } finally {
                // 正常完成或被取消都复位，不把「刷新中」泄漏到下一个栏目
                refreshing = false
            }
        }
    }

    // 进页面、切栏目时各拉一次。refreshJob 保证切得再快也只留最后一条请求。
    LaunchedEffect(tab) {
        // 切栏目后旧栏目的焦点 id 已无意义，清掉，免得把新栏目里同名项豁免掉
        focusedChannelId = null
        refresh()
    }

    // 频道列表出来后启动后台信号探测（收藏栏不探：它不来自源）。
    // 探测结果渐进写进 repo.liveProbe，失效台随探随从列表消失。
    LaunchedEffect(tab, channels) {
        if (!isFavoritesTab && channels.isNotEmpty()) repo.startProbe(channels)
    }
    // 离开直播页停掉探测，别在后台空转烧流量
    DisposableEffect(Unit) {
        onDispose { repo.stopProbe() }
    }

    /** 切某频道收藏态；返回后的新值由 [favoriteIds] 自动驱动 UI 重绘 */
    fun toggleFavorite(channel: LiveChannel) {
        scope.launch { repo.toggleLiveFavorite(channel) }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(C.Ink0),
    ) {
        // 顶栏：栏目切换 + 状态行 + 刷新按钮（收藏栏不拉远端源，隐藏刷新）
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(D.Lg),
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = D.ScreenPaddingX, end = D.ScreenPaddingX, top = D.Xl, bottom = D.Md),
        ) {
            // 标签行按上键交还顶部菜单的「直播」
            Box(Modifier.upToNavTab()) {
                TabChipRow(selected = tab, onPick = { tab = it }, upFocus = upFocus)
            }
            Box(Modifier.weight(1f))
            if (!isFavoritesTab) {
                statusLine(
                    // 屏幕上真的画了多少行：折叠态下 filtered 可能有上万条，不能拿它当显示数
                    shown = visible.size,
                    total = channels.size,
                    refreshing = refreshing,
                    stale = stale,
                    probed = probedCount,
                    hidden = hiddenByProbe,
                    collapsed = collapsed,
                )
                TvButton(
                    onClick = { refresh() },
                    label = if (refreshing) "刷新中…" else "刷新",
                    icon = R.drawable.ic_refresh,
                    variant = TvButtonVariant.Ghost,
                    enabled = !refreshing,
                    loading = refreshing,
                )
            }
        }

        // 台名筛选框只在源栏目（国内/全球）显示：台多时打几个字快速定位，比纯上下滚省事。
        // 收藏栏是用户亲手存下的台，数量本就少，且没有搜索框可「按上」的出口需求，故隐藏。
        if (!isFavoritesTab) {
            TvTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = "输入台名 / 分组筛选",
                imeAction = androidx.compose.ui.text.input.ImeAction.Done,
                upFocusRequester = upFocus,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = D.ScreenPaddingX),
            )
        }

        VSpace(D.Sm)

        when {
            isFavoritesTab && filtered.isEmpty() -> {
                StateView(
                    title = if (trimmedQuery.isNotEmpty()) "没有匹配的收藏" else "还没有收藏",
                    description = if (trimmedQuery.isNotEmpty()) {
                        "换个关键词试试。"
                    } else {
                        "在国内 / 全球栏目的频道行上点「收藏」，常用的台就会出现在这里。"
                    },
                    iconRes = R.drawable.ic_heart,
                    action = {},
                )
            }
            refreshing && filtered.isEmpty() -> {
                StateView(
                    title = "正在拉取直播源…",
                    description = "首次抓取可能要等几秒，源里台多会更久。",
                    iconRes = R.drawable.ic_refresh,
                    action = {},
                )
            }
            fetchError && filtered.isEmpty() -> {
                StateView(
                    title = "直播源拉取失败",
                    description = "源地址可能失效或网络不通。可到设置页改一个可用源，再点刷新。",
                    iconRes = R.drawable.ic_alert,
                    action = {},
                )
            }
            filtered.isEmpty() -> {
                StateView(
                    title = when {
                        trimmedQuery.isNotEmpty() -> "没有匹配的频道"
                        hiddenByProbe > 0 -> "已探测的频道都没有信号"
                        else -> "这个源里没有频道"
                    },
                    description = when {
                        trimmedQuery.isNotEmpty() -> "换个关键词试试。"
                        hiddenByProbe > 0 -> "共 $hiddenByProbe 台探测无信号，已从列表隐藏。可点刷新重试，或在设置里换源。"
                        else -> "换一个 M3U 源试试，或在设置页确认源地址是否可访问。"
                    },
                    iconRes = R.drawable.ic_library,
                    action = {},
                )
            }
            else -> {
                LazyColumn(
                    contentPadding = PaddingValues(
                        start = D.ScreenPaddingX,
                        end = D.ScreenPaddingX,
                        top = D.Sm,
                        bottom = 96.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(D.Md),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                ) {
                    items(visible, key = { it.id }) { channel ->
                        ChannelRow(
                            channel = channel,
                            onClick = { onPlayChannel(channel) },
                            isFavorite = channel.id in favoriteIds,
                            onToggleFavorite = { toggleFavorite(channel) },
                            // 记录焦点位置：探测把「没信号」的台移出列表时，要留住焦点那一行
                            onFocused = { focusedChannelId = channel.id },
                        )
                    }
                    // 折叠态：列表下方给一个「展开全部 N 台」，遥控器能一直下到底（收藏栏通常不多，也统一走折叠逻辑）
                    if (collapsed) {
                        item {
                            ExpandAllRow(
                                count = filtered.size,
                                onClick = { expanded = true },
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 栏目切换标签行（收藏 / 国内 / 全球）。
 *
 * 整行做成**一个整宽的焦点节点**，自己接管左右键切换选中项：这一行靠左又矮，
 * 默认的空间方向搜索会整行跳过它（从上方菜单按「下」直接到列表、从列表按「上」
 * 直接回菜单），导致「国内/全球」永远选不到。做成一整条后，上下都能自然落到它上面。
 */
@Composable
private fun TabChipRow(
    selected: IptvTab,
    onPick: (IptvTab) -> Unit,
    /** 挂到整行：输入框按「上」时跳回这里。 */
    upFocus: FocusRequester? = null,
) {
    val tabs = IptvTab.entries
    // 整行是一个焦点节点，左右键只切标签、焦点本身不动，所以要手工补一声
    val uiSound = LocalUiSound.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(D.Md),
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .focusRing(
                onClick = null,
                scale = 1.0f,
                shape = RoundedCornerShape(D.RadiusField),
                onKeyDown = { key ->
                    val i = tabs.indexOf(selected)
                    when (key) {
                        Key.DirectionLeft -> {
                            if (i > 0) {
                                uiSound?.focusMoved()
                                onPick(tabs[i - 1])
                            }
                            true
                        }
                        Key.DirectionRight -> {
                            if (i in 0 until tabs.lastIndex) {
                                uiSound?.focusMoved()
                                onPick(tabs[i + 1])
                            }
                            true
                        }
                        // 整行本身是焦点落点，OK 不做动作，但吃掉避免穿透到列表首行被误触
                        Key.DirectionCenter, Key.Enter -> true
                        else -> false
                    }
                },
                requester = upFocus,
            ),
    ) {
        tabs.forEach { t ->
            val isSel = t == selected
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .background(if (isSel) C.SelectedTint else C.Glass, CircleShape)
                    .padding(horizontal = D.ChipPadH, vertical = D.Sm),
            ) {
                TvText(
                    text = t.label,
                    style = T.Caption.copy(fontWeight = if (isSel) FontWeight(700) else FontWeight(400)),
                    color = if (isSel) C.Mint else C.Text2,
                    maxLines = 1,
                )
            }
        }
    }
}

/** 状态行：当前展示 / 总数 + 探测进度 + 是否在用过期缓存 */
@Composable
private fun statusLine(
    shown: Int,
    total: Int,
    refreshing: Boolean,
    stale: Boolean,
    probed: Int,
    hidden: Int,
    collapsed: Boolean,
) {
    TvText(
        text = buildString {
            if (refreshing) {
                append("刷新中…")
            } else {
                append("共 $total 台")
                if (hidden > 0) append(" · 无信号 $hidden")
                // shown 是真实行数：淘宝式折叠（只画 50 台）与筛选命中的情况都要如实说，
                // 否则默认折叠时状态行会写着「显示 5000」而屏幕上一共 50 行。
                val alive = total - hidden
                if (shown < alive) {
                    append(if (collapsed) " · 已折叠显示 $shown" else " · 显示 $shown")
                }
                // 探测没跑完时给个进度，让用户知道列表还会继续收紧
                if (probed in 1 until total) append(" · 探测 $probed/$total")
                if (stale) append(" · 可能过期")
            }
        },
        style = T.Caption,
        color = C.Text3,
        maxLines = 1,
    )
}

/** 折叠态末尾的「展开全部」行：让遥控器能从截断的列表一直下到底 */
@Composable
private fun ExpandAllRow(count: Int, onClick: () -> Unit) {
    val shape = RoundedCornerShape(D.RadiusField)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .background(C.Ink2, shape)
            .focusRing(onClick = onClick, scale = 1.0f, shape = shape),
    ) {
        TvText(
            text = "展开全部 $count 台",
            style = T.Body2.copy(fontWeight = FontWeight(600)),
            color = C.Mint,
            maxLines = 1,
        )
    }
}

/** 一行频道：台标（Coil，失败落到占位底色）+ 台名/分组 + 右侧收藏按钮 */
@Composable
private fun ChannelRow(
    channel: LiveChannel,
    onClick: () -> Unit,
    isFavorite: Boolean,
    onToggleFavorite: () -> Unit,
    /** 本行或行内收藏按钮拿到焦点时回调：用于保住焦点所在的项不被探测结果移除 */
    onFocused: () -> Unit,
) {
    val shape = RoundedCornerShape(D.RadiusField)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(D.Lg),
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .background(C.Ink2, shape)
            .onFocusChanged { if (it.isFocused) onFocused() }
            .focusRing(onClick = onClick, scale = 1.0f, shape = shape)
            .padding(horizontal = D.Lg),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .padding(start = D.Md, end = D.Md)
                .size(D.X2l)
                .background(C.placeholder(channel.id), CircleShape),
        ) {
            if (channel.logo.isNotBlank()) {
                AsyncImage(
                    model = channel.logo,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        Column(Modifier.weight(1f)) {
            TvText(
                text = channel.name,
                style = T.Body2,
                color = C.Text1,
                maxLines = 1,
            )
            val meta = listOf(channel.group, channel.language).filter { it.isNotBlank() }
            if (meta.isNotEmpty()) {
                TvText(
                    text = meta.joinToString(" · "),
                    style = T.Caption,
                    color = C.Text3,
                    maxLines = 1,
                )
            }
        }

        // 收藏按钮：心形图标（ic_heart 描边 → 已收藏时填心）
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(44.dp)
                .onFocusChanged { if (it.isFocused) onFocused() }
                .focusRing(onClick = onToggleFavorite, scale = 1.1f, shape = CircleShape),
        ) {
            androidx.compose.foundation.Image(
                painter = painterResource(R.drawable.ic_heart),
                contentDescription = if (isFavorite) "取消收藏" else "收藏",
                colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(
                    if (isFavorite) C.Mint else C.Text3,
                ),
                modifier = Modifier.size(24.dp),
            )
        }
    }
}
