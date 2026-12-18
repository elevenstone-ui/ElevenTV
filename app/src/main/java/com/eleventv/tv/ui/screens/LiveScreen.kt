package com.eleventv.tv.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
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
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.eleventv.tv.R
import com.eleventv.tv.data.iptv.EpgPreview
import com.eleventv.tv.data.iptv.EpgProgram
import com.eleventv.tv.data.iptv.EpgResult
import com.eleventv.tv.data.iptv.IptvService
import com.eleventv.tv.data.iptv.IptvTab
import com.eleventv.tv.data.iptv.LiveChannel
import com.eleventv.tv.data.repo.ElevenRepository
import com.eleventv.tv.ui.LocalNavFocus
import com.eleventv.tv.ui.labelRes
import com.eleventv.tv.ui.components.StateView
import com.eleventv.tv.ui.components.TvButton
import com.eleventv.tv.ui.components.TvButtonVariant
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.TvTextField
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.design.focusRing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 无筛选时默认展示的前 N 台，其余折叠；够遥控器在几屏内找到常用台，又不至于一次铺上千行 */
private const val COLLAPSED_LIMIT = 50

/** 预览栏 EPG「现在播 / 接下来」的刷新节拍：15 秒足够跨过节目边界，开销可忽略 */
private const val EPG_TICK_MS = 15_000L

/**
 * 直播页：左栏分类（收藏 / 国内 / 全球）、中栏频道列表、右栏预览。
 *
 * 进页面就按当前栏目拉一次源（带条件请求，服务端没变走 304 直接复用缓存文本），
 * 频道列表是临时拉取的、不进媒体库，所以这里只读 repo 的直播状态流，不碰扫描/刮削。
 * 台标走 Coil，加载失败时落到占位底色。
 *
 * ## 焦点（三栏之间怎么走）
 *
 * - 菜单↓ → 左栏当前分类（[railFocus] 即 contentEntry）
 * - 左栏分类按→ → 中栏列表；中栏列表按← → 左栏
 * - 中栏列表按→ → 右栏「播放」；右栏按← → 中栏
 * - 分类按↑（第一项）→ 回顶部菜单「直播」
 *
 * ## 之前为什么拿不到焦点
 *
 * 2.2.3 第一轮里，requestFocus 用的 requester 和绑到节点上的 requester 是**两个不同对象**
 * （入口变量中途拆成了 categoryFocus / listFocus / previewFocus，但 requestFocus 还停在
 * 旧的 upFocus 上）。`requestFocus()` 不抛异常不代表聚焦成功，于是四种方案全「静默失败」。
 * 这一版只用一把 [railFocus] 贯穿三处，不再分叉。
 */
@Composable
fun LiveScreen(
    repo: ElevenRepository,
    /** 起播某个频道（由路由层接到 [com.eleventv.tv.ui.player.PlayerActivity.intentLive]） */
    onPlayChannel: (LiveChannel) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val navFocus = LocalNavFocus.current

    // 左栏入口 requester：菜单↓、进页面、输入框按↑ 三处共用同一把。
    // 用 contentEntry 而不是自建：菜单↓（App 层 onDownFromNav）走的就是它，
    // 自建的导航侧根本不知道，按↓会没反应。
    val railFallback = remember { FocusRequester() }
    val railFocus = navFocus?.contentEntry ?: railFallback
    // 中栏列表、右栏播放的横移落点
    val listFocus = remember { FocusRequester() }
    val previewFocus = remember { FocusRequester() }

    // 默认落在「收藏」：直播里用得最多的是常看的台，源列表反而最少
    var tab by remember { mutableStateOf(IptvTab.FAVORITES) }
    var refreshing by remember { mutableStateOf(false) }
    var stale by remember { mutableStateOf(false) }
    var fetchError by remember { mutableStateOf(false) }
    // 源拉到了但没有可用频道（空源 / 返回 HTML 错误页 / 304 无缓存）：和网络失败区分展示
    var fetchEmpty by remember { mutableStateOf(false) }
    var refreshJob by remember { mutableStateOf<Job?>(null) }

    val domestic by repo.iptvDomestic.collectAsState()
    val world by repo.iptvWorld.collectAsState()
    val favorites by repo.liveFavorites.collectAsState()
    val probe by repo.liveProbe.collectAsState()
    val epg by repo.epgPrograms.collectAsState()
    val epgResult by repo.epgResult.collectAsState()
    val settings by repo.settings.collectAsState()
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
    //
    // 依赖只收「明确没信号」的 id 集合：探测每写一条（哪怕只是新探到可用台）都会换新 Map，
    // 直接拿 probe 当 key 会让整张列表每批结果都白重建一次。集合本身按值比较，
    // 没有新增死链时内容相等，remember 命中、列表实例不变。
    val deadIds = remember(probe) { probe.filterValues { alive -> !alive }.keys }
    val aliveChannels = remember(channels, deadIds, isFavoritesTab) {
        if (isFavoritesTab) channels else channels.filter { it.id !in deadIds }
    }

    // 焦点所在那一行即使探到没信号也先留着：列表项在焦点脚下消失会让 Compose
    // 清空焦点、方向键随即失灵。等焦点移开，它下一次重组自然消失。
    //
    // 插回原位而不是重算整表：常态下 `any` 命中直接返回同一实例，LazyColumn 零 diff；
    // 只有焦点行真的被探死时才构造一次新列表，插入位置按它在全集中的原始次序推出来。
    val shownChannels = remember(channels, aliveChannels, deadIds, focusedChannelId) {
        val id = focusedChannelId
        if (id == null || aliveChannels.any { it.id == id }) {
            aliveChannels
        } else {
            val original = channels.indexOfFirst { it.id == id }
            if (original < 0) {
                aliveChannels
            } else {
                var insertAt = 0
                for (i in 0 until original) if (channels[i].id !in deadIds) insertAt++
                aliveChannels.toMutableList().apply { add(insertAt, channels[original]) }
            }
        }
    }
    val hiddenByProbe = channels.size - aliveChannels.size
    val probedCount = remember(channels, probe) {
        if (channels.isEmpty()) 0 else probe.size
    }

    // 台名筛选：打几个字就把上千台收窄到几个（匹配台名 / 分组 / 语言，忽略大小写）。
    var query by remember { mutableStateOf("") }
    var expanded by remember { mutableStateOf(false) }
    // 每个栏目独立列表滚动状态（2.2.35）：LazyColumn 在三个栏目间是同一调用点，
    // 若共用一个 state，深滚到 30+ 行再切收藏会沿用旧滚动位置——列表从中段开始显示，
    // 首行在视口外未参与组合，listFocus 绑不到节点，遥控器按→静默失败。
    // 按 tab 重建后每次切栏都从顶部开始，锚点首行必定已组合。
    val listState = remember(tab) { LazyListState() }
    LaunchedEffect(tab) {
        query = ""
        expanded = false
    }
    LaunchedEffect(query) { if (query.isEmpty()) expanded = false }

    // 进页面即把焦点放到当前分类上：否则新页面没有确定落点，方向键「按了没反应」。
    // 逐帧重试：LaunchedEffect 跑在布局之前，requester 还没挂到节点上。
    LaunchedEffect(Unit) {
        repeat(6) {
            withFrameNanos { }
            runCatching { railFocus.requestFocus() }
        }
    }

    val trimmedQuery = query.trim()
    val filtered = remember(shownChannels, trimmedQuery) {
        if (trimmedQuery.isEmpty()) shownChannels
        else shownChannels.filter {
            it.name.contains(trimmedQuery, ignoreCase = true) ||
                it.group.contains(trimmedQuery, ignoreCase = true) ||
                it.language.contains(trimmedQuery, ignoreCase = true)
        }
    }
    // 只有真被截断（多于 COLLAPSED_LIMIT 台）才算折叠：否则 8 台收藏也会出现
    // 「展开全部 8 台」的按钮，既没有可展开的东西，又把中栏底部撑得比两侧栏低。
    val collapsed = trimmedQuery.isEmpty() && !expanded && filtered.size > COLLAPSED_LIMIT
    val visible = if (collapsed) filtered.take(COLLAPSED_LIMIT) else filtered

    // 右栏预览哪一台：焦点所在的那台；还没聚焦过就用列表第一台。
    // 用 shownChannels 而不是 filtered：搜索和折叠不该让右栏空掉。
    val previewChannel = remember(shownChannels, focusedChannelId) {
        shownChannels.firstOrNull { it.id == focusedChannelId } ?: shownChannels.firstOrNull()
    }

    // 列表里可以挂 listFocus 的那一行（2.2.35）：优先当前聚焦且仍在可见列表里的那台，
    // 否则第一台。旧实现只认「focusedChannelId 或首行」，聚焦项被搜索筛掉时 requester
    // 直接悬空；统一由 [liveListAnchorId] 决定并由单测守住。
    val listAnchorId = remember(focusedChannelId, visible) {
        liveListAnchorId(focusedChannelId, visible.map { it.id })
    }

    // 筛选词变化会整体换掉列表内容：回到顶部，别让旧深滚动位把结果留在视口外。
    LaunchedEffect(trimmedQuery) {
        if (listState.firstVisibleItemIndex != 0) listState.scrollToItem(0)
    }

    /** 拉当前栏目：先取消上一次没跑完的，避免切栏目的旧请求覆盖新结果 */
    fun refresh() {
        refreshJob?.cancel()
        refreshJob = null
        refreshing = false
        stale = false
        fetchError = false
        fetchEmpty = false
        if (tab == IptvTab.FAVORITES) return
        refreshing = true
        // 状态只允许「当前登记的那个 Job」改（2.2.9，P1-2）。
        //
        // 原来 try/finally 里的 `refreshing = false` 谁跑都生效：cancel() 只是打标记，
        // 旧协程要等到下一个挂起点（repo.refreshIptv 内部）才恢复并执行 finally。
        // 若它在新 Job 已经把 refreshing 置 true 之后才跑 finally，转圈就提前消失；
        // 旧的 stale / fetchError 同样可能盖掉新结果——切栏目时表现为「明明在拉源却没转圈」，
        // 或刚拉好的栏目被上一栏的错误状态顶成「刷新失败」。
        // 判据用 Job 身份而不是代际计数：这里只有一个变量要守，多一个计数器就多一处可能不同步的状态。
        val job = scope.launch {
            try {
                val r = repo.refreshIptv(tab)
                // 已被取消 / 已被新 Job 顶替：本次结果作废，一个状态都别写
                if (refreshJob !== coroutineContext[Job]) return@launch
                stale = r.stale
                val noChannels = r.error != 0 && r.channels.isEmpty()
                fetchError = noChannels && r.error != IptvService.ERR_EMPTY
                fetchEmpty = noChannels && r.error == IptvService.ERR_EMPTY
            } finally {
                if (refreshJob === coroutineContext[Job]) refreshing = false
            }
        }
        refreshJob = job
    }

    LaunchedEffect(tab) {
        focusedChannelId = null
        refresh()
    }

    // 频道列表出来后启动后台信号探测（收藏栏不探：它不来自源）。
    LaunchedEffect(tab, channels) {
        if (!isFavoritesTab && channels.isNotEmpty()) repo.startProbe(channels)
    }
    DisposableEffect(Unit) {
        onDispose { repo.stopProbe() }
    }

    // EPG 是全局单源：进直播页拉一次（带条件请求 + 失败回落缓存），不随栏目切换重拉；
    // 但 EPG 源地址一变必须重拉（审查 P1-5）。
    // 异常一律在页内消化：EpgService 已把网络/解析失败转成 EpgResult.error，这里再兜一层，
    // 绝不让一次拉取失败把直播页带崩（审查 P0-1 / P0-3）。
    val epgUrl = settings.epgUrl
    LaunchedEffect(epgUrl) {
        try {
            repo.refreshEpg()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 错误状态由 epgResult 反映，这里不重抛
        }
    }

    /** 切某频道收藏态；返回后的新值由 [favoriteIds] 自动驱动 UI 重绘 */
    fun toggleFavorite(channel: LiveChannel) {
        scope.launch { repo.toggleLiveFavorite(channel) }
    }

    /**
     * 把焦点交给中栏频道列表（2.2.35）。
     *
     * 在视口里就直接 requestFocus；锚点行暂时不在组合内（例如展开后它被滚出视口、
     * 或筛选变化后列表停在旧位置）时，先滚到它再请求——否则 requester 没有节点可绑，
     * requestFocus 被 runCatching 吞掉，遥控器上就是「按→没反应」。
     */
    fun focusChannelList() {
        val id = listAnchorId ?: return
        val index = visible.indexOfFirst { it.id == id }
        if (index < 0) return
        if (listState.layoutInfo.visibleItemsInfo.any { it.key == id }) {
            runCatching { listFocus.requestFocus() }
            return
        }
        scope.launch {
            listState.scrollToItem(index)
            // 等滚入的项完成组合与布局，FocusRequester 才有节点可聚焦
            withFrameNanos { }
            withFrameNanos { }
            runCatching { listFocus.requestFocus() }
        }
    }

    Row(
        modifier = modifier
            .fillMaxSize()
            .background(C.Ink0),
    ) {
        // ---- 左栏：分类 ----
        CategoryRail(
            selected = tab,
            onPick = { next ->
                // 换栏时同步清掉上一栏的聚焦频道：否则首帧锚点会指向只在旧栏目存在的 id，
                // requester 无处可绑；LaunchedEffect(tab) 仍会兜底再清一次
                if (next != tab) focusedChannelId = null
                tab = next
            },
            entryRequester = railFocus,
            onRight = { focusChannelList() },
            modifier = Modifier
                .fillMaxHeight()
                .padding(start = D.ScreenPaddingX, top = D.Xl, bottom = D.Xl),
        )

        // ---- 中栏：状态 + 搜索 + 列表 ----
        // 上下内边距与左右两栏一致（D.Xl）：三栏顶边、底边都在同一条线上。
        // 之前中栏没加 padding，状态行自己带 top=Xl；收藏栏不显示状态行/搜索框，
        // 但那个空 Row 的 padding 还在，把列表整体压下去一截、底部又多出列表区，
        // 看起来中栏比左右两栏「矮一截、低一头」。
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .padding(start = D.Lg, end = D.Lg, top = D.Xl, bottom = D.Xl),
        ) {
            if (!isFavoritesTab) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(D.Lg),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = D.Md),
                ) {
                    statusLine(
                        shown = visible.size,
                        total = channels.size,
                        refreshing = refreshing,
                        stale = stale,
                        probed = probedCount,
                        hidden = hiddenByProbe,
                        collapsed = collapsed,
                    )
                    Box(Modifier.weight(1f))
                    TvButton(
                        onClick = { refresh() },
                        label = if (refreshing) {
                            stringResource(R.string.common_refresh_ing)
                        } else {
                            stringResource(R.string.common_refresh)
                        },
                        icon = R.drawable.ic_refresh,
                        variant = TvButtonVariant.Ghost,
                        enabled = !refreshing,
                        loading = refreshing,
                    )
                }

                TvTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = stringResource(R.string.live_search_ph),
                    imeAction = androidx.compose.ui.text.input.ImeAction.Done,
                    upFocusRequester = railFocus,
                    modifier = Modifier.fillMaxWidth(),
                )

                VSpace(D.Sm)
            }

            when {
                isFavoritesTab && filtered.isEmpty() -> {
                    val hasQuery = trimmedQuery.isNotEmpty()
                    StateView(
                        title = stringResource(
                            if (hasQuery) {
                                R.string.live_fav_empty_filtered_title
                            } else {
                                R.string.live_fav_empty_title
                            },
                        ),
                        description = stringResource(
                            if (hasQuery) {
                                R.string.common_try_other_keyword
                            } else {
                                R.string.live_fav_empty_desc
                            },
                        ),
                        iconRes = R.drawable.ic_heart,
                        action = {},
                    )
                }
                refreshing && filtered.isEmpty() -> {
                    StateView(
                        title = stringResource(R.string.live_loading_title),
                        description = stringResource(R.string.live_loading_desc),
                        iconRes = R.drawable.ic_refresh,
                        action = {},
                    )
                }
                fetchError && filtered.isEmpty() -> {
                    StateView(
                        title = stringResource(R.string.live_fail_title),
                        description = stringResource(R.string.live_fail_desc),
                        iconRes = R.drawable.ic_alert,
                        action = {},
                    )
                }
                fetchEmpty && filtered.isEmpty() -> {
                    StateView(
                        title = stringResource(R.string.live_source_empty),
                        description = stringResource(R.string.live_try_other_source),
                        iconRes = R.drawable.ic_library,
                        action = {},
                    )
                }
                filtered.isEmpty() -> {
                    StateView(
                        title = stringResource(
                            when {
                                trimmedQuery.isNotEmpty() -> R.string.live_no_match_channel
                                hiddenByProbe > 0 -> R.string.live_all_no_signal
                                else -> R.string.live_source_empty
                            },
                        ),
                        description = when {
                            trimmedQuery.isNotEmpty() ->
                                stringResource(R.string.common_try_other_keyword)
                            hiddenByProbe > 0 ->
                                stringResource(R.string.live_hidden_fmt, hiddenByProbe)
                            else -> stringResource(R.string.live_try_other_source)
                        },
                        iconRes = R.drawable.ic_library,
                        action = {},
                    )
                }
                else -> {
                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(
                            // 收藏栏没有表头/搜索框，首行直接贴中栏顶边（与左右两栏顶边对齐）；
                            // 底部也不留 96dp 空白，末项落在中栏底边，和右栏底边同线。
                            top = if (isFavoritesTab) 0.dp else D.Sm,
                            bottom = if (isFavoritesTab) 0.dp else 96.dp,
                        ),
                        verticalArrangement = Arrangement.spacedBy(D.Md),
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            // 左右跨栏：列表不在最左也不在最右，空间导航横移会落到
                            // 别的行而不是隔壁栏，所以这里显式接线
                            .onPreviewKeyEvent { e ->
                                if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                when (e.key) {
                                    Key.DirectionLeft -> {
                                        runCatching { railFocus.requestFocus() }
                                        true
                                    }
                                    Key.DirectionRight -> {
                                        runCatching { previewFocus.requestFocus() }
                                        true
                                    }
                                    else -> false
                                }
                            },
                    ) {
                        items(visible, key = { it.id }) { channel ->
                            ChannelRow(
                                channel = channel,
                                onClick = { onPlayChannel(channel) },
                                isFavorite = channel.id in favoriteIds,
                                onToggleFavorite = { toggleFavorite(channel) },
                                onFocused = { focusedChannelId = channel.id },
                                // 从右栏按左回来时，落在锚点那一台（当前聚焦台，没有就第一台）
                                requester = listFocus.takeIf { channel.id == listAnchorId },
                            )
                        }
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

        // ---- 右栏：频道预览 ----
        PreviewPane(
            channel = previewChannel,
            signal = previewChannel?.let { probe[it.id] },
            isFavorite = previewChannel?.let { it.id in favoriteIds } == true,
            epgPrograms = epg,
            epgResult = epgResult,
            onPlay = { channel -> onPlayChannel(channel) },
            onToggleFavorite = { channel -> toggleFavorite(channel) },
            playFocus = previewFocus,
            onLeft = { focusChannelList() },
            modifier = Modifier
                .width(380.dp)
                .fillMaxHeight()
                .padding(end = D.ScreenPaddingX, top = D.Xl, bottom = D.Xl),
        )
    }
}

/**
 * 左栏分类：收藏 / 国内 / 全球，竖排三个卡片。
 *
 * 每项是独立焦点节点：上下键在卡片间移动（空间导航），OK 切换当前栏目。
 * 只有**当前选中项**绑 [entryRequester]——菜单↓、进页面都落到当前激活的分类，
 * 而不是上一轮停在的那个位置。
 *
 * ## 按键
 *
 * - ↑：只有第一项（收藏）回顶部菜单「直播」；其余交给空间导航往上走一格
 * - →：进中栏频道列表
 * - OK：切换栏目（会触发拉源）
 */
@Composable
private fun CategoryRail(
    selected: IptvTab,
    onPick: (IptvTab) -> Unit,
    entryRequester: FocusRequester,
    onRight: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val navFocus = LocalNavFocus.current
    // 左栏宽度按实际文案量：中文两个字 104dp 就够，英文 "Favorites" 会被挤成「Fa…」。
    // 用量出来的最宽一项定宽，切语言时自动适配，不写死任何语言的字数。
    val labels = IptvTab.entries.map { stringResource(it.labelRes) }
    val measurer = rememberTextMeasurer()
    val labelStyle = T.Body.copy(fontWeight = FontWeight(700))
    val widestLabel = labels.maxOf { text ->
        measurer.measure(
            text = AnnotatedString(text),
            style = labelStyle,
            maxLines = 1,
            softWrap = false,
        ).size.width
    }
    val railWidth = with(LocalDensity.current) {
        // +2dp 抵掉字宽取整，否则正好差半像素又会出省略号
        widestLabel.toDp() + D.Lg * 2 + 2.dp
    }.coerceAtLeast(104.dp)
    Column(
        verticalArrangement = Arrangement.spacedBy(D.Md),
        modifier = modifier.width(railWidth),
    ) {
        IptvTab.entries.forEachIndexed { index, tab ->
            val isSelected = tab == selected
            val shape = RoundedCornerShape(D.RadiusField)
            Box(
                contentAlignment = Alignment.CenterStart,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .focusRing(
                        onClick = { onPick(tab) },
                        scale = 1.02f,
                        shape = shape,
                        requester = if (isSelected) entryRequester else null,
                        onKeyDown = { key ->
                            when (key) {
                                // 只有第一项按↑才回菜单；其余交给空间导航，否则「全球」按↑会直接跳走
                                Key.DirectionUp -> {
                                    if (tab == IptvTab.entries.first()) {
                                        navFocus?.focusNavTab()
                                        true
                                    } else {
                                        false
                                    }
                                }
                                Key.DirectionRight -> {
                                    onRight()
                                    true
                                }
                                else -> false
                            }
                        },
                    )
                    .background(if (isSelected) C.SelectedTint else C.Glass, shape)
                    .padding(horizontal = D.Lg),
            ) {
                TvText(
                    text = labels[index],
                    style = T.Body.copy(fontWeight = if (isSelected) FontWeight(700) else FontWeight(400)),
                    color = if (isSelected) C.Brand else C.Text2,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * 状态行：当前展示 / 总数 + 探测进度 + 是否在用过期缓存。
 *
 * `buildString` 的 lambda 不是 composable 上下文，所有文案先取成局部变量再拼，
 * 里层不能调 `stringResource`。
 */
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
    val refreshingText = stringResource(R.string.common_refresh_ing)
    val totalText = stringResource(R.string.live_status_total_fmt, total)
    val hiddenText = stringResource(R.string.live_status_hidden_fmt, hidden)
    val shownText = stringResource(
        if (collapsed) R.string.live_status_collapsed_fmt else R.string.live_status_shown_fmt,
        shown,
    )
    val probedText = stringResource(R.string.live_status_probed_fmt, probed, total)
    val staleText = stringResource(R.string.live_status_stale)
    TvText(
        text = buildString {
            if (refreshing) {
                append(refreshingText)
            } else {
                append(totalText)
                if (hidden > 0) append(" · ").append(hiddenText)
                val alive = total - hidden
                if (shown < alive) append(" · ").append(shownText)
                if (probed in 1 until total) append(" · ").append(probedText)
                if (stale) append(" · ").append(staleText)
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
            text = stringResource(R.string.live_expand_all_fmt, count),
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
    /** 从右栏横移回来时的落点；只有当前焦点那一台会传 */
    requester: FocusRequester? = null,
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
            .focusRing(onClick = onClick, scale = 1.0f, shape = shape, requester = requester)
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
            Image(
                painter = painterResource(R.drawable.ic_heart),
                contentDescription = stringResource(
                    if (isFavorite) R.string.live_unfavorite else R.string.live_favorite,
                ),
                colorFilter = ColorFilter.tint(
                    if (isFavorite) C.Mint else C.Text3,
                ),
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

/**
 * 右栏：频道预览与操作。
 *
 * 规范 3.4 要求右侧是「当前频道预览 / 频道名称 / 播放入口 / 收藏操作」。
 * 接入 XMLTV EPG 后，这里按频道 tvgId 在 [com.eleventv.tv.data.iptv.EpgResult] 表里
 * 查出「现在播什么 / 接下来播什么」。没配 EPG 源或该台没有节目数据时，
 * 仍如实显示「暂无节目单」，不画虚构节目。
 */
@Composable
private fun PreviewPane(
    channel: LiveChannel?,
    /** 信号探测结果：true 有信号 / false 没信号 / null 还没探到 */
    signal: Boolean?,
    isFavorite: Boolean,
    /** EPG 节目索引（tvgId → 节目表）；「现在/接下来」在内部查找，并随时间自动刷新 */
    epgPrograms: Map<String, List<EpgProgram>>,
    /** 最近一次 EPG 刷新结果：用于提示「正在使用缓存节目单 / 节目单拉取失败」 */
    epgResult: EpgResult,
    onPlay: (LiveChannel) -> Unit,
    onToggleFavorite: (LiveChannel) -> Unit,
    playFocus: FocusRequester,
    onLeft: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // 当前时间：每 15 秒走一格，节目切换（或两节目之间出现空档）时预览自动更新；
    // 只重组这个预览栏，不会带着整页频道列表一起重组（审查 P1-2）。
    var epgNow by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(channel?.tvgId, epgPrograms) {
        epgNow = System.currentTimeMillis()
        while (true) {
            delay(EPG_TICK_MS)
            epgNow = System.currentTimeMillis()
        }
    }
    val programs = remember(channel?.tvgId, epgPrograms) {
        EpgPreview.channelPrograms(epgPrograms, channel?.tvgId)
    }
    val pick = remember(programs, epgNow) { EpgPreview.pick(programs, epgNow) }

    val shape = RoundedCornerShape(D.RadiusWide)
    Column(
        modifier = modifier
            .background(C.Ink1, shape)
            .padding(D.Xl),
    ) {
        if (channel == null) {
            TvText(
                text = stringResource(R.string.live_pick_channel),
                style = T.Body,
                color = C.Text3,
            )
            return@Column
        }

        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(96.dp)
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

        VSpace(D.Xl)

        TvText(
            text = channel.name,
            style = T.SectionTitle,
            color = C.Text1,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )

        VSpace(D.Md)

        // 信号状态：只报探测得到的事实，没探到就写「检测中」，不猜
        TvText(
            text = stringResource(
                when (signal) {
                    true -> R.string.live_signal_ok
                    false -> R.string.live_signal_none
                    null -> R.string.live_probing
                },
            ),
            style = T.Caption.copy(fontWeight = FontWeight(600)),
            color = when (signal) {
                true -> C.Mint
                false -> C.Error
                null -> C.Text3
            },
            maxLines = 1,
        )

        val meta = listOf(channel.group, channel.language).filter { it.isNotBlank() }
        if (meta.isNotEmpty()) {
            VSpace(D.Xs)
            TvText(
                text = meta.joinToString(" · "),
                style = T.Caption,
                color = C.Text3,
                maxLines = 1,
            )
        }

        VSpace(D.Lg)
        // EPG：有节目就显示「现在播 / 接下来」，没有就如实写「暂无节目单」。
        // 时间按设备本地时区渲染（EpgProgram 里存的是 UTC 毫秒）。
        when {
            pick.now != null || pick.next != null -> {
                if (pick.now != null) {
                    EpgProgramLine(
                        label = stringResource(R.string.live_epg_now),
                        program = pick.now,
                    )
                }
                if (pick.next != null) {
                    EpgProgramLine(
                        label = stringResource(R.string.live_epg_next),
                        program = pick.next,
                    )
                }
            }
            else -> {
                TvText(
                    text = stringResource(R.string.live_no_epg),
                    style = T.Caption,
                    color = C.Text3,
                    maxLines = 3,
                )
            }
        }
        // 拉取失败 / 用的是缓存：如实告知，别让用户以为节目单就这些（审查 P1-4）
        if (epgResult.error != 0) {
            VSpace(D.Xs)
            TvText(
                text = stringResource(
                    if (epgResult.stale) R.string.live_epg_error_stale else R.string.live_epg_error,
                ),
                style = T.Caption,
                color = C.Gold,
                maxLines = 2,
            )
        }

        Box(Modifier.weight(1f))

        Row(horizontalArrangement = Arrangement.spacedBy(D.Md)) {
            TvButton(
                onClick = { onPlay(channel) },
                label = stringResource(R.string.common_play),
                icon = R.drawable.ic_play,
                variant = TvButtonVariant.Primary,
                focusRequester = playFocus,
                // 从右栏按左回频道列表
                onKeyDown = { key ->
                    if (key == Key.DirectionLeft) {
                        onLeft()
                        true
                    } else {
                        false
                    }
                },
            )
            TvButton(
                onClick = { onToggleFavorite(channel) },
                label = stringResource(
                    if (isFavorite) R.string.live_unfavorite else R.string.live_favorite,
                ),
                icon = R.drawable.ic_heart,
                variant = TvButtonVariant.Ghost,
            )
        }
    }
}

/**
 * EPG 节目单的一行：「[标签] 节目名 起~止时」。
 *
 * [EpgProgram] 里存的是 UTC 毫秒，这里按设备本地时区渲染——跨时区的 XMLTV 源
 * （国内 +0800、全球 +0000）都按用户所在时区显示，不会差 8 小时。
 * 时间是纯展示格式，不涉及可翻译语义，不走三语资源。
 */
@Composable
private fun EpgProgramLine(
    label: String,
    program: EpgProgram,
) {
    // 用 LocalConfiguration 驱动重算：切语言是就地重组（不 recreate），remember 里捕获旧
    // Locale 的 SimpleDateFormat 不会跟着换 locale（审查 P1-18）。HH:mm 只涉时间数字格式。
    val locale = LocalConfiguration.current.locales[0]
    val fmt = remember(locale) {
        java.time.format.DateTimeFormatter.ofPattern("HH:mm", locale)
            .withZone(java.time.ZoneId.systemDefault())
    }
    val start = fmt.format(java.time.Instant.ofEpochMilli(program.startMillis))
    val end = fmt.format(java.time.Instant.ofEpochMilli(program.endMillis))
    // 节目名空时不显「（无）」：优先取第一个类别（多个 genre 用「 · 」拼接，整串当标题太长）
    val title = program.title.ifBlank { program.category.substringBefore(" · ").trim() }

    VSpace(D.Sm)
    Row(
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(D.Md),
    ) {
        TvText(
            text = label,
            style = T.Caption.copy(fontWeight = FontWeight(700)),
            color = C.Mint,
            maxLines = 1,
            modifier = Modifier.widthIn(min = 72.dp),
        )
        Column(Modifier.weight(1f)) {
            if (title.isNotBlank()) {
                TvText(
                    text = title,
                    style = T.Body2,
                    color = C.Text1,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (program.description.isNotBlank()) {
                TvText(
                    text = program.description,
                    style = T.Caption,
                    color = C.Text2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TvText(
                text = "$start – $end",
                style = T.Caption,
                color = C.Text3,
                maxLines = 1,
            )
        }
    }
}

/**
 * 中栏列表的焦点锚点（2.2.35）：优先当前聚焦的频道（且它仍在当前可见列表里），
 * 否则落在第一台；列表为空返回 null。
 *
 * 从顶部菜单/左栏「按→」进入列表、以及从右栏「按←」回列表，都聚焦这一行。
 * 单独抽成纯函数是为了让「聚焦项被搜索筛掉 / 切栏后残留旧 id」这两个坑有单测守着。
 */
internal fun liveListAnchorId(focusedChannelId: String?, visibleIds: List<String>): String? {
    if (focusedChannelId != null && visibleIds.any { it == focusedChannelId }) return focusedChannelId
    return visibleIds.firstOrNull()
}
