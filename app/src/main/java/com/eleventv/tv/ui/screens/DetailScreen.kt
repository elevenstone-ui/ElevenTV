package com.eleventv.tv.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.eleventv.tv.R
import com.eleventv.tv.data.model.LibraryEntry
import kotlinx.coroutines.launch
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.episodeSpan
import com.eleventv.tv.data.model.PlaybackRecord
import com.eleventv.tv.data.repo.continueFileFor
import com.eleventv.tv.data.repo.episodeLabel
import com.eleventv.tv.ui.DetailText
import com.eleventv.tv.ui.EpisodeFiles
import com.eleventv.tv.ui.FocusRules
import com.eleventv.tv.ui.FormatCompatText
import com.eleventv.tv.ui.MovieVersions
import com.eleventv.tv.ui.SeasonDisplay
import com.eleventv.tv.ui.TechFacts
import com.eleventv.tv.ui.TechStrings
import com.eleventv.tv.ui.player.PlaybackFormats
import com.eleventv.tv.ui.player.PlayerCompatProbe
import com.eleventv.tv.ui.components.CastCard
import com.eleventv.tv.ui.components.EpisodePosterCard
import com.eleventv.tv.ui.components.HSpace
import com.eleventv.tv.ui.components.StateView
import com.eleventv.tv.ui.components.TvButton
import com.eleventv.tv.ui.components.TvButtonVariant
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.components.fmtScore
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.design.focusOverflowRoom
import com.eleventv.tv.ui.design.focusRing

/**
 * 详情页。
 *
 * 电影只有一条播放按钮；多季剧集按季分组，季标签切换后下面是该季的选集列表。
 * 背景用横版剧照铺满再压一层渐变——海报是 2:3 的，铺不满 16:9 的电视屏，
 * 硬拉会把封面裁得只剩中间一条。
 *
 * ## 布局为什么是「固定头部 + 独立滚动列表」
 *
 * 进页面默认焦点落在播放键，而播放键在标题/元信息之下。若把头部也放进
 * LazyColumn，`requestFocus` 触发的 bringIntoView 会为了「让播放键完整可见」
 * 把整页往上滚——结果就是海报、标题被顶出屏幕，用户看到的是「详情页上部被遮住，
 * 播放键莫名其妙跑到很上面」。
 * 所以头部（海报 + 标题 + 元信息 + 按钮）固定在顶部，只有简介与选集区滚动。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DetailScreen(
    entry: LibraryEntry?,
    record: PlaybackRecord?,
    onBack: () -> Unit,
    onPlay: (LibraryEntry, MediaFile) -> Unit,
    /** 重新匹配：打开候选选择弹窗，手动挑正确的条目并锁定（错配纠正入口） */
    onRematch: () -> Unit = {},
    /** 更换图片：打开候选海报/背景图弹窗，手动选择并锁定（2.4.1） */
    onOpenArtwork: () -> Unit = {},
    /** 手动标记某一集 / 影片为已看或未看（2.4.15） */
    onToggleWatched: (LibraryEntry, MediaFile, Boolean) -> Unit = { _, _, _ -> },
    onOpenGenre: (String) -> Unit,
    onOpenCast: (String) -> Unit,
    /**
     * 这台条目所在的服务器名，填技术面板的「媒体来源」。
     *
     * 拿不到就传 null：面板那一行直接不出现，不写「未知」。
     */
    serverName: String? = null,
    modifier: Modifier = Modifier,
) {
    if (entry == null) {
        StateView(
            title = stringResource(R.string.detail_not_found_title),
            description = stringResource(R.string.detail_not_found_desc),
            iconRes = R.drawable.ic_alert,
            action = {
                TvButton(
                    onClick = onBack,
                    label = stringResource(R.string.common_back),
                    icon = R.drawable.ic_chevron_left,
                )
            },
        )
        return
    }

    val seasons = entry.seasons
    // 2.4.18：季标签顺序把特别篇（第 0 季）排最后，其余按季号升序
    val seasonOrder = remember(entry.id, entry.files) { SeasonDisplay.ordered(seasons) }
    val currentFile = record?.let { rec -> entry.files.firstOrNull { it.id == rec.fileId } }
    var season by remember(entry.id) {
        mutableIntStateOf(currentFile?.seasonNumber ?: seasonOrder.firstOrNull() ?: 1)
    }

    // 同一集可能有多份文件（SMB/WebDAV 各扫一遍，或 1080P 与 4K 两版）。2.4.19 起按
    // 「画质优先、其次体积」挑一份（[EpisodeFiles]），不再无脑留第一份。
    val episodes = remember(entry.id, season, entry.files) {
        EpisodeFiles.bestPerEpisode(entry.filesOfSeason(season))
    }
    // 2.4.15：当前焦点所在的集（用于「标记已看/未看」按钮）；没聚焦过时默认最近播放/第一集
    var focusedEpisodeId by remember(entry.id, season) { mutableStateOf<String?>(null) }
    val primary = entry.primaryFile
    // 2.4.17：电影多版本（同一部片多个文件）可在详情页选择版本；默认选上次播放/主文件
    val movieHasVersions = MovieVersions.hasVersions(entry)
    var selectedVersionId by remember(entry.id) { mutableStateOf<String?>(null) }
    val selectedVersion = if (movieHasVersions) {
        entry.files.firstOrNull { it.id == selectedVersionId }
            ?: entry.files.firstOrNull { it.id == MovieVersions.initialSelectedId(entry, record) }
            ?: primary
    } else null
    // 电影：详情页头部按钮直接切换已看/未看（多版本按当前选中的版本算）
    val movieFile = selectedVersion ?: resumeFileOf(entry, record)
    val movieRecord = record?.takeIf { it.fileId == movieFile?.id }
    val movieWatched = movieRecord != null && movieFile != null &&
        (movieFile.id in movieRecord.watchedFiles || (movieRecord.fileId == movieFile.id && movieRecord.watched))
    // 头部播放按钮的续播态：电影跟随所选版本，剧集跟随最近播放记录
    val headerRecord = if (entry.kind == MediaKind.MOVIE) movieRecord else record
    // 头部主按钮的播放目标，与下面 resumeLabel 的口径保持一致：电影跟随所选版本；
    // 剧集没记录或当前集已看完时从第一集/特别篇重播，其余情况接着上次那集播
    val headerPlayFile = when {
        entry.kind == MediaKind.MOVIE -> movieFile
        headerRecord == null || headerRecord.finished -> primary
        else -> movieFile
    }
    val playLabel = stringResource(R.string.common_play)
    val resumeLabel = when {
        headerRecord == null || headerRecord.finished -> when {
            entry.kind == MediaKind.MOVIE -> playLabel
            primary == null -> playLabel
            // 库里最早的一集是特别篇（ep=0 或第 0 季）时不能写死「从第 1 集开始」，
            // 否则文案和实际播放目标（Sp）对不上（蓝色星球2 库里只有 S2Sp 一条，按钮却写"第 1 集"）
            primary.episodeNumber == 0 || SeasonDisplay.isSpecials(primary.seasonNumber) ->
                if (primary.seasonNumber > 1) {
                    stringResource(R.string.detail_play_season_special_fmt, primary.seasonNumber)
                } else {
                    stringResource(R.string.detail_play_special)
                }
            else -> stringResource(R.string.detail_play_from_first)
        }
        // 电影没有集号：不传 isMovie 会显示「继续观看 · E1」（MediaFile 的集号默认是 1）
        else -> stringResource(R.string.detail_resume) + (
            currentFile?.episodeLabel(isMovie = entry.kind == MediaKind.MOVIE)
                ?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""
            )
    }

    // 头部按↓要落到「最近播放的那一集」。空间搜索只会挑水平最近的一张卡（实测是 E12），
    // 所以这里显式：记住目标卡的 requester，用 epJump 这个递增计数通知选集行去滚动并聚焦。
    val epTargetFocus = remember(entry.id) { FocusRequester() }
    var epJump by remember(entry.id) { mutableIntStateOf(0) }
    // 选集行可能在首屏之外（简介很长时），只滚内层横向列表是不够的：
    // 外层页面没滚到那一项，那个 item 根本没组合，effect 不会跑，按↓就像没反应
    val pageState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    // 滚动区里 "episodes" 的固定序号：overview 恒有，seasons 只在多季时出现，seasonOverview 恒有
    // 决策抽到 FocusRules 由单测守住（多季 3 / 单季 2），UI 只负责滚
    val episodesItemIndex = FocusRules.episodesItemIndex(seasons.size)

    // 技术信息面板：只列真实读到的（大小 / 时长 / 容器 / 画质 / 来源）。
    // 分辨率、编码、HDR 那些扫描阶段没解析，不画「未知」占位——理由见 TechFacts 的注释。
    // 文案走 LocalResources：切语言时这份 Resources 会换，remember 的 key 里带上它，
    // 面板就会跟着重算（LocalContext 在就地切语言时是不变的，不能拿它当 key）。
    val techRes = LocalResources.current
    val appContext = LocalContext.current.applicationContext
    // 兼容性结论按第一个文件的文件名 + 本机解码能力算；拿不到能力快照就不显示这一行
    val formatCompat = remember(entry.files, techRes) {
        val file = entry.files.firstOrNull() ?: return@remember null
        runCatching {
            val profile = PlayerCompatProbe.probeCached(appContext)
            FormatCompatText.summary(techRes, PlaybackFormats.assess(file.fileName, profile))
        }.getOrNull()
    }
    val techFacts = remember(entry.files, serverName, techRes, formatCompat) {
        TechFacts.panel(TechStrings.of(techRes), entry.files, serverName, formatCompat)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(C.Ink0),
    ) {
        // ---- 背景：铺满整个屏幕 ----
        //
        // 早先这里是 `fillMaxWidth().height(420.dp)`：背景只在顶部占一条，
        // 下面大半屏是纯 Ink0。1080p 电视上看着就像「一张图浮在黑色画布上」，
        // 页面明显没铺满。背景图必须是全屏尺寸，且用 Crop 而不是 Fit——
        // Fit 会在两侧补黑边（16:9 的剧照放进 4:3 屏、或者竖版海报退回时都会露边），
        // 那正是「左右留了黑色遮罩」的典型成因。
        val art = entry.backdropUrl ?: entry.posterUrl
        if (!art.isNullOrBlank()) {
            AsyncImage(
                model = art,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            // 没刮削的条目也得有底色，否则整屏漆黑，看着像加载失败
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(C.placeholder(entry.id), C.Ink1, C.Ink0),
                        ),
                    ),
            )
        }

        // 渐变覆盖层同样全屏：上部留一点剧照让小标题可辨，下部收成不透明 Ink0，
        // 保证选集、简介压在上面时对比度足够。
        //
        // 色标在 2.1.33 前后收紧过一次（0.58→92%、0.78→全黑），结果中下部整片被压成纯黑，
        // 用户看到的就是「详情页没全屏、左右两条黑边」——其实页面是铺满的，只是背景剧照
        // 在选集区高度完全透不出来，左右边缘全是 Ink0。现在放回柔曲线：
        // 选集卡行（屏高 55~75%）剧照仍透出 4~6 成，左右边缘有图；
        // 简介（35~45%）压到半实，艺人/源文件清单（80%+）压到近全黑，可读性不丢。
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colorStops = arrayOf(
                            0.00f to Color.Black.copy(alpha = 0.55f),
                            0.30f to C.Ink0.copy(alpha = 0.45f),
                            0.62f to C.Ink0.copy(alpha = 0.72f),
                            1.00f to C.Ink0,
                        ),
                    ),
                ),
        )

        Column(modifier = Modifier.fillMaxSize()) {
            // ---- 固定头部：永远不随列表滚动 ----
            Row(
                horizontalArrangement = Arrangement.spacedBy(D.X3l),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = D.ScreenPaddingX, end = D.ScreenPaddingX, top = 84.dp),
            ) {
                Poster(entry)
                Box(Modifier.weight(1f)) {
                    InfoColumn(
                        entry = entry,
                        record = headerRecord,
                        onDownToEpisodes = {
                            epJump++
                            // 先让外层滚到选集那一项（否则 item 没组合，跳转落空）
                            scope.launch { pageState.scrollToItem(episodesItemIndex) }
                        },
                        resumeLabel = resumeLabel,
                        watched = movieWatched,
                        onToggleWatched = {
                            movieFile?.let { onToggleWatched(entry, it, !movieWatched) }
                        },
                        onPlay = { headerPlayFile?.let { onPlay(entry, it) } },
                        onRematch = onRematch,
                        onOpenArtwork = onOpenArtwork,
                        onBack = onBack,
                        onOpenGenre = onOpenGenre,
                    )
                }
            }

            // ---- 滚动区：简介 / 季标签 / 选集 ----
            LazyColumn(
                state = pageState,
                contentPadding = PaddingValues(
                    start = D.ScreenPaddingX,
                    end = D.ScreenPaddingX,
                    top = D.Xl,
                    bottom = 56.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(D.Md),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                item("overview") {
                    TvText(
                        text = entry.overview?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.detail_overview_empty),
                        style = T.Body2,
                        color = if (entry.overview.isNullOrBlank()) C.Text3 else C.Text2,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth(0.92f),
                    )
                }

                // 2.4.17：电影多版本选择（同一部片多个文件）。放在简介之后、演员/技术信息之前；
                // 剧集的多文件是分集，不出这一行（选集行已经按集展示）。
                if (movieHasVersions) {
                    item("versions") {
                        Column(modifier = Modifier.padding(top = D.Sm)) {
                            TvText(
                                stringResource(R.string.detail_versions_title),
                                style = T.Title1,
                                color = C.Text1,
                            )
                            VSpace(D.Sm)
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(D.Md),
                                // 同季标签行：首个版本标签的焦点环不能被视口切掉
                                contentPadding = PaddingValues(
                                    start = D.FocusOverflowRoom,
                                    top = D.Sm,
                                    end = D.FocusOverflowRoom,
                                    bottom = D.Sm,
                                ),
                                modifier = Modifier.focusOverflowRoom(D.FocusOverflowRoom),
                            ) {
                                items(entry.files, key = { it.id }) { file ->
                                    val selected = file.id == movieFile?.id
                                    SeasonChip(
                                        label = MovieVersions.label(file) { TechFacts.size(it) },
                                        selected = selected,
                                        onClick = { selectedVersionId = file.id },
                                    )
                                }
                            }
                        }
                    }
                }

                // 季标签：只有多季时才出现，单季剧集加一排「第 1 季」纯属噪音。
                // 用 LazyRow 而不是 Row：跨季归并后一部剧可能有十几季，
                // Row 放不下的标签会被直接裁掉（遥控器也移不过去）。
                if (seasons.size > 1) {
                    item("seasons") {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(D.Md),
                            // 同选集行：首个季标签的焦点环不能被视口切掉
                            contentPadding = PaddingValues(
                                start = D.FocusOverflowRoom,
                                top = D.Sm,
                                end = D.FocusOverflowRoom,
                                bottom = D.Sm,
                            ),
                            modifier = Modifier
                                .padding(top = D.Sm)
                                .focusOverflowRoom(D.FocusOverflowRoom),
                        ) {
                            // 稳定 key：切换季度/重进详情时季标签复用节点，不再整行重建（2.2.30 / S3）
                            items(seasonOrder, key = { it }) { s ->
                                SeasonChip(
                                    label = if (SeasonDisplay.isSpecials(s)) {
                                        stringResource(R.string.detail_season_specials)
                                    } else {
                                        stringResource(R.string.detail_season_fmt, s)
                                    },
                                    selected = s == season,
                                    onClick = { season = s },
                                )
                            }
                        }
                    }
                }

                item("seasonOverview") {
                    // 整剧简介与当季简介内容相同时不再重复一遍：刮削源常把同一段
                    // 原样填进两个字段，页面上就是同一段话连读两次。
                    DetailText.seasonOverview(entry.overview, entry.seasonOverviews[season])?.let {
                        TvText(
                            text = it,
                            style = T.Body2,
                            color = C.Text2,
                            maxLines = 3,
                            modifier = Modifier.padding(top = D.Sm),
                        )
                    }
                }

                // 选集：横向一行海报，左右移动选择。
                // 竖排一行一条的列表在几十集的剧集上要点几十次「下」才能到后面，
                // 横向滑动一屏能扫到 4 张，配合季标签定位更快。
                //
                // 电影不摆这一行：它只有一个文件，下方再挂一张 16:9 宽幅卡（剧照 + 片名），
                // 只是把头部那个「播放」按钮换个样子重复一遍，还白占半屏。
                // 电影的唯一入口就是头部的播放键，往下直接是参演 / 技术信息。
                if (entry.kind != MediaKind.MOVIE) item("episodes") {
                    // 横向列表的滚动位置按季保存：切季时若沿用上一季的偏移，
                    // 会从第 7 集开始显示，看着像"这一季只有后半段"
                    val epState = remember(season) { LazyListState() }
                    // 正在看的那一集放到可见区靠左位置，进页面就能看到「我上次看到哪」
                    val currentIndex = episodes.indexOfFirst { it.id == record?.fileId }
                    LaunchedEffect(season, currentIndex) {
                        if (currentIndex > 0) {
                            runCatching { epState.scrollToItem((currentIndex - 1).coerceAtLeast(0)) }
                        }
                    }
                    // 按↓进选集时，优先落在最近播放的那一集；没播过就落第一张
                    val jumpTarget = FocusRules.episodeJumpTarget(currentIndex)
                    LaunchedEffect(epJump) {
                        if (epJump == 0) return@LaunchedEffect
                        runCatching { epState.scrollToItem((jumpTarget - 1).coerceAtLeast(0)) }
                        repeat(4) {
                            withFrameNanos { }
                            if (runCatching { epTargetFocus.requestFocus() }.isSuccess) {
                                return@LaunchedEffect
                            }
                        }
                    }
                    val isMovie = entry.kind == MediaKind.MOVIE
                    // 2.4.15：标记目标 = 当前焦点集（没聚焦过就最近播放集/第一集）
                    val markTarget = episodes.firstOrNull { it.id == focusedEpisodeId }
                        ?: episodes.firstOrNull { it.id == record?.fileId }
                        ?: episodes.firstOrNull()
                    val markTargetWatched = markTarget != null && record != null &&
                        (markTarget.id in record.watchedFiles ||
                            (record.fileId == markTarget.id && record.watched))

                    Column(modifier = Modifier.padding(top = D.Lg)) {
                        // 电影只有一条，标「选集 · 共 1 集」既荒谬又占地方，直接不出标题行
                        if (!isMovie) {
                            // 按季统计：多季显示「第 N 季 · 共 X 集 · 库里 Y 集」，单季显示「共 X 集 · 库里 Y 集」。
                            // 多季时某季的总集数只认 seasonEpisodeCounts——整剧 totalEpisodes 套到单季会误导
                            // （3 季 90 集，某季可能只有 30 集）；单季没有季级数据时才退回整剧 totalEpisodes。
                            // 都拿不到就只报「库里 Y 集」，绝不拿季数冒充集数。
                            val multiSeason = entry.seasons.size > 1
                            val seasonTotal = if (multiSeason) {
                                entry.seasonEpisodeCounts[season]?.takeIf { it > 0 }
                            } else {
                                entry.seasonEpisodeCounts[season]?.takeIf { it > 0 }
                                    ?: entry.totalEpisodes?.takeIf { it > 0 }
                            }
                            // 各部分文案先取出来：buildList 是 inline 但语义上是普通 lambda，
                            // 不在里层调 stringResource 更稳（也避免每项重复查资源）
                            val seasonPart = if (SeasonDisplay.isSpecials(season)) {
                                stringResource(R.string.detail_season_specials)
                            } else {
                                stringResource(R.string.detail_season_fmt, season)
                            }
                            val totalPart = seasonTotal?.let {
                                pluralStringResource(R.plurals.detail_episodes, it, it)
                            }
                            val inLibraryPart = stringResource(
                                R.string.detail_in_library_fmt,
                                episodes.sumOf { it.episodeSpan },
                            )
                            val arrowHint = stringResource(R.string.detail_arrow_hint)
                            val episodeLine = buildList {
                                if (multiSeason) add(seasonPart)
                                if (totalPart != null) add(totalPart)
                                add(inLibraryPart)
                                add(arrowHint)
                            }.joinToString(" · ")
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                TvText(
                                    stringResource(R.string.detail_episodes_title),
                                    style = T.Title1,
                                    color = C.Text1,
                                )
                                HSpace(D.Lg)
                                TvText(
                                    text = episodeLine,
                                    style = T.Caption,
                                    color = C.Text3,
                                    maxLines = 1,
                                    modifier = Modifier.weight(1f),
                                )
                                HSpace(D.Md)
                                // 2.4.15：手动标记当前焦点集已看/未看（遥控器菜单键也可直接切换）
                                TvButton(
                                    onClick = {
                                        markTarget?.let { onToggleWatched(entry, it, !markTargetWatched) }
                                    },
                                    label = stringResource(
                                        if (markTargetWatched) R.string.detail_mark_unwatched
                                        else R.string.detail_mark_watched,
                                    ),
                                    icon = if (markTargetWatched) R.drawable.ic_close
                                    else R.drawable.ic_check_circle,
                                    variant = TvButtonVariant.Ghost,
                                )
                            }
                        }

                        LazyRow(
                            state = epState,
                            horizontalArrangement = Arrangement.spacedBy(D.RowGap),
                            // 左右留出焦点环的溢出空间：LazyRow 会裁掉视口外的一切，
                            // 第一张卡贴在视口左边缘时左半圈环会被切掉（配合 focusOverflowRoom）
                            contentPadding = PaddingValues(
                                start = D.FocusOverflowRoom,
                                top = 10.dp,
                                end = D.FocusOverflowRoom,
                                bottom = 10.dp,
                            ),
                            modifier = Modifier.focusOverflowRoom(D.FocusOverflowRoom),
                        ) {
                            items(episodes, key = { it.id }) { file ->
                                val isCurrent = record?.fileId == file.id
                                val fileWatched = record != null &&
                                    (file.id in record.watchedFiles || (isCurrent && record.watched))
                                EpisodePosterCard(
                                    // 电影没有集号，角标留空；显示 E01 会让人以为这是剧集
                                    code = if (isMovie) null else SeasonDisplay.episodeBadge(
                                        file.seasonNumber,
                                        file.episodeNumber,
                                        seasons.size,
                                        file.episodeTo,
                                    ),
                                    title = if (isMovie) {
                                        entry.displayTitle
                                    } else {
                                        file.episodeTitle?.takeIf { it.isNotBlank() }
                                            ?: if (file.episodeNumber == 0) {
                                                stringResource(R.string.detail_special)
                                            } else {
                                                stringResource(
                                                    R.string.detail_episode_fmt,
                                                    file.episodeNumber,
                                                )
                                            }
                                    },
                                    // 没有单集剧照时退回横版剧照：至少能认出是哪部剧，
                                    // 用竖版海报会被 16:9 裁掉大半个封面
                                    stillUrl = file.stillUrl ?: entry.backdropUrl,
                                    // ≥90% 就算已观看（比「从头播」的 95% 早一步，见 PlaybackRecord.watched）
                                    // 看过的集次是累积集合：换集之后上一集仍然显示「已观看」
                                    watched = fileWatched,
                                    progress = if (isCurrent) record.progress else 0f,
                                    onClick = { onPlay(entry, file) },
                                    // 跳转目标挂在「最近播放」那张卡上（没有记录时是第一张）
                                    focusModifier = (
                                        if (file.id == episodes.getOrNull(jumpTarget)?.id) {
                                            Modifier.focusRequester(epTargetFocus)
                                        } else {
                                            Modifier
                                        }
                                        )
                                        .onFocusChanged { if (it.isFocused) focusedEpisodeId = file.id }
                                        .onPreviewKeyEvent { e ->
                                            // 遥控器菜单键：焦点停在卡片上时直接切换已看/未看
                                            if (e.type == KeyEventType.KeyDown && e.key == Key.Menu) {
                                                onToggleWatched(entry, file, !fileWatched)
                                                true
                                            } else {
                                                false
                                            }
                                        },
                                )
                            }
                        }
                    }
                }

                // 参演艺人：放在最下方，横向一排圆形头像。
                // 用人名做筛选键（而不是 TMDB 人物 id）：同一演员在不同剧里可能是不同 id
                // （剧集与电影分属两套 credits），按名字合并才能把「我库里他演的片」凑齐。
                if (entry.cast.isNotEmpty()) {
                    item("cast") {
                        Column(modifier = Modifier.padding(top = D.Xl)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                TvText(
                                    stringResource(R.string.detail_cast_title),
                                    style = T.Title1,
                                    color = C.Text1,
                                )
                                HSpace(D.Lg)
                                TvText(
                                    text = stringResource(
                                        R.string.detail_cast_count_fmt,
                                        entry.cast.size,
                                    ),
                                    style = T.Caption,
                                    color = C.Text3,
                                    maxLines = 1,
                                )
                            }

                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(D.Lg),
                                contentPadding = PaddingValues(vertical = 10.dp),
                            ) {
                                items(entry.cast, key = { it.name }) { member ->
                                    CastCard(
                                        member = member,
                                        onClick = { onOpenCast(member.name) },
                                    )
                                }
                            }
                        }
                    }
                }

                // 技术信息 + 文件清单：放在演员之后，属于「想深入了解才看」的内容。
                // 纯展示，但必须可聚焦——详情页滚动区在它之前最后一个可聚焦元素是
                // 参演的艺人头像，不把这里做成焦点节点，按↓就下不来、列表也不滚。
                if (entry.files.isNotEmpty()) {
                    item("tech") {
                        Column(
                            modifier = Modifier
                                .padding(top = D.Xl)
                                // 可聚焦，但不画焦点框（visuals=false）：不再是一块「卡片」
                                .focusRing(onClick = null, scale = 1.0f, visuals = false)
                                .padding(vertical = D.Md),
                        ) {
                            TvText(
                                stringResource(R.string.detail_tech_title),
                                style = T.CardTitle,
                                color = C.Text1,
                            )
                            VSpace(D.Sm)
                            // 横向排列：一行放不下自动换行，每项「标签 值」
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(D.Xl),
                                verticalArrangement = Arrangement.spacedBy(D.Sm),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                // for 而非 forEach：标签要在组合里解析成字符串
                                for (fact in techFacts) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        TvText(
                                            stringResource(fact.labelRes),
                                            style = T.Caption,
                                            color = C.Text3,
                                        )
                                        HSpace(D.Xs)
                                        TvText(fact.value, style = T.Caption, color = C.Text2)
                                    }
                                }
                            }

                            VSpace(D.Lg)
                            TvText(
                                text = pluralStringResource(
                                    R.plurals.detail_files,
                                    entry.files.size,
                                    entry.files.size,
                                ) +
                                    (entry.scrapeSource?.let { source ->
                                        // 数据层存的是源的名字（TMDB / 豆瓣）。豆瓣是中文名，
                                        // 英文界面下要按资源显示成 Douban；TMDB 各处写法一致，原样用。
                                        val shown = if (source == "豆瓣") {
                                            stringResource(R.string.source_douban)
                                        } else {
                                            source
                                        }
                                        " · " + stringResource(R.string.detail_source_fmt, shown)
                                    } ?: ""),
                                style = T.Caption,
                                color = C.Text3,
                                maxLines = 1,
                            )
                            // 实际文件路径与文件名：刮削失败/错配时按这里去改文件名或目录名。
                            // file.path 是「扫描根」下的完整相对路径（含文件名）；share 为共享名
                            // （WebDAV 下恒为空，不拼前导斜杠）。文件名原样，不做任何清洗。
                            entry.files.forEach { file ->
                                // share 与 path 之间只留一个斜杠：path 本身常以 / 开头，
                                // 直接拼 "${share}/${path}" 会出来 media//电影/... 这种双斜杠
                                val sourcePath = if (file.share.isBlank()) {
                                    file.path
                                } else {
                                    file.share.trimEnd('/') + "/" + file.path.trimStart('/')
                                }
                                TvText(
                                    text = sourcePath,
                                    style = T.Micro,
                                    color = C.Text3.copy(alpha = 0.8f),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 续播目标：上次看的文件；没有记录就取第一集/正片。统一走 [continueFileFor]。 */
private fun resumeFileOf(entry: LibraryEntry, record: PlaybackRecord?): MediaFile? =
    entry.continueFileFor(record)

@Composable
private fun Poster(entry: LibraryEntry) {
    Box(
        modifier = Modifier
            .width(148.dp)
            .height(222.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(C.placeholder(entry.id)),
    ) {
        if (!entry.posterUrl.isNullOrBlank()) {
            AsyncImage(
                model = entry.posterUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Icon(
                    painter = painterResource(R.drawable.ic_library),
                    contentDescription = null,
                    tint = C.Text3,
                    modifier = Modifier.size(32.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InfoColumn(
    entry: LibraryEntry,
    record: PlaybackRecord?,
    resumeLabel: String,
    /** 2.4.15：电影当前是否已看（用于头部「标记已看/未看」按钮） */
    watched: Boolean,
    onToggleWatched: () -> Unit,
    onPlay: () -> Unit,
    onRematch: () -> Unit,
    onOpenArtwork: () -> Unit,
    onBack: () -> Unit,
    onOpenGenre: (String) -> Unit,
    /**
     * 按钮行按↓：交给选集行去滚到「最近播放」那一集并聚焦。
     *
     * 不接管的话走空间搜索，落点是**水平最近**的那张卡——实测会跳到 E12 而不是 E02。
     */
    onDownToEpisodes: () -> Unit = {},
) {
    // 进详情页焦点直接落到播放按钮：这是用户最可能的下一步动作，
    // 让遥控器多按几次才到播放，比滚动列表更违背直觉。
    // 头部不参与滚动，所以这里聚焦不会把上面的内容顶出屏幕。
    val playFocus = remember(entry.id) { FocusRequester() }
    LaunchedEffect(entry.id) {
        kotlinx.coroutines.delay(80)
        runCatching { playFocus.requestFocus() }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        TvText(
            text = entry.displayTitle,
            style = T.Headline,
            color = C.Text1,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )

        entry.originalTitle?.takeIf { it.isNotBlank() && it != entry.displayTitle }?.let {
            VSpace(D.Xs)
            TvText(it, style = T.Body2, color = C.Text3, maxLines = 1)
        }

        VSpace(D.Md)

        // 元信息一行：年份 · 时长/集数 · 分类
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(D.Lg),
        ) {
            entry.year?.let { MetaText(it.toString()) }
            MetaText(
                if (entry.kind == MediaKind.MOVIE) {
                    entry.runtimeMin
                        ?.let { stringResource(R.string.detail_runtime_fmt, it) }
                        ?: stringResource(R.string.kind_movie)
                } else {
                    // 单季剧：头部给「共 N 集 · 库里 M 集」，一眼看出缺多少集。
                    // 多季剧：头部只报「库里 M 集 · X 季」，不再给全剧合计集数——
                    // 合计到单季会误导（3 季 90 集，某季可能只 30 集），每季「共 X 集」
                    // 已由下方选集区按季展示（第 N 季 · 共 X 集 · 库里 Y 集），头部不重复。
                    // 总集数还没刮到时只报「库里 M 集」，绝不退化成「共 X 季」。
                    // 2.4.18：第 0 季特别篇不算进「X 季」和「库里 M 集」
                    val regularSeasons = SeasonDisplay.regular(entry.seasons)
                    // 2.4.19：一文件多集按覆盖集数累加，不是文件个数
                    val regularEpisodes = entry.files
                        .filter { !SeasonDisplay.isSpecials(it.seasonNumber) }
                        .sumOf { it.episodeSpan }
                    val inLibrary = if (regularEpisodes > 0) {
                        regularEpisodes
                    } else {
                        entry.files.sumOf { it.episodeSpan }
                    }
                    val total = entry.totalEpisodes?.takeIf { it > 0 }
                    val multiSeason = regularSeasons.size > 1
                    when {
                        multiSeason -> stringResource(
                            R.string.detail_seasons_in_library_fmt,
                            inLibrary,
                            regularSeasons.size,
                        )
                        total != null -> stringResource(
                            R.string.detail_total_in_library_fmt,
                            total,
                            inLibrary,
                        )
                        else -> stringResource(R.string.detail_in_library_fmt, inLibrary)
                    }
                },
            )
            entry.rating?.takeIf { it > 0 }?.let { score ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(D.Xs),
                ) {
                    // 评分跟主题色走（不再是旧版的金色）：海报卡右上角的分数、
                    // 这里的心形与分数，三处同色，切浅色主题也一起变深
                    Icon(
                        painter = painterResource(R.drawable.ic_heart),
                        contentDescription = null,
                        tint = C.Brand,
                        modifier = Modifier.size(11.dp),
                    )
                    TvText(
                        text = fmtScore(score),
                        style = T.Label.copy(fontWeight = FontWeight(700)),
                        color = C.Brand,
                    )
                }
            }
            if (!entry.scraped) {
                Box(
                    modifier = Modifier
                        .background(C.Gold.copy(alpha = 0.16f), RoundedCornerShape(D.RadiusTag))
                        .padding(horizontal = D.Sm, vertical = 2.dp),
                ) {
                    TvText(
                        stringResource(R.string.detail_unscraped),
                        style = T.Micro,
                        color = C.Gold,
                    )
                }
            }
            if (entry.matchLocked) {
                // 手动纠正过匹配并锁定：给用户一个可见的提示，说明这条不再被自动重刮冲掉
                Box(
                    modifier = Modifier
                        .background(C.Mint.copy(alpha = 0.16f), RoundedCornerShape(D.RadiusTag))
                        .padding(horizontal = D.Sm, vertical = 2.dp),
                ) {
                    TvText(
                        stringResource(R.string.detail_match_locked),
                        style = T.Micro,
                        color = C.Mint,
                    )
                }
            }
            if (entry.posterLocked || entry.backdropLocked) {
                // 手动选过海报/背景图并锁定：提示该图片不会被自动刮削或 NFO 覆盖（2.4.1）
                Box(
                    modifier = Modifier
                        .background(C.Mint.copy(alpha = 0.16f), RoundedCornerShape(D.RadiusTag))
                        .padding(horizontal = D.Sm, vertical = 2.dp),
                ) {
                    TvText(
                        stringResource(R.string.detail_artwork_locked),
                        style = T.Micro,
                        color = C.Mint,
                    )
                }
            }
        }

        // 类型标签：刮削时按数据源的类型生成（科幻 / 奇幻 / 爱情 …）。
        // 用 FlowRow 换行而不是固定一行取前 4 个：类型多的时候之前直接裁掉，
        // 「科幻奇幻冒险」全被砍成一个「科幻」，等于白刮。最多两行，避免把固定头部撑高。
        //
        // 标签可点：点「科幻」进同类型海报墙。这里必须真的可聚焦（focusRing），
        // 只加 clickable 在遥控器上永远按不到。
        if (entry.genres.isNotEmpty()) {
            VSpace(D.Md)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(D.Md),
                verticalArrangement = Arrangement.spacedBy(D.Sm),
                maxLines = 2,
                modifier = Modifier.fillMaxWidth(),
            ) {
                entry.genres.forEach { genre ->
                    Box(
                        modifier = Modifier
                            .focusRing(
                                onClick = { onOpenGenre(genre) },
                                scale = 1.05f,
                                shape = CircleShape,
                            )
                            // 底色在焦点环之后：scale 只缩放后面的绘制，否则环会跟胶囊脱开
                            .background(C.Glass, CircleShape)
                            .padding(horizontal = D.Lg, vertical = 3.dp),
                    ) {
                        TvText(genre, style = T.Caption, color = C.Text1, maxLines = 1)
                    }
                }
            }
        }

        VSpace(D.Xl)

        Row(
            horizontalArrangement = Arrangement.spacedBy(D.Lg),
            // preview 先于子按钮收到事件，能盖过空间导航
            modifier = Modifier.onPreviewKeyEvent { e ->
                // 电影下方没有选集行，↓ 不接管：交给空间导航落到参演 / 技术信息。
                // 硬拦着会把焦点困在按钮行，按 ↓ 像没反应。
                if (
                    entry.kind != MediaKind.MOVIE &&
                    e.type == KeyEventType.KeyDown &&
                    e.key == Key.DirectionDown
                ) {
                    onDownToEpisodes()
                    true
                } else {
                    false
                }
            },
        ) {
            TvButton(
                onClick = onPlay,
                label = resumeLabel,
                icon = if (record != null && !record.finished) R.drawable.ic_replay else R.drawable.ic_play,
                variant = TvButtonVariant.Primary,
                modifier = Modifier.focusRequester(playFocus),
            )
            // 错配纠正入口：自动刮削选错同名片/剧时，重刮只会再选一遍同样的错。
            // 这里始终打开候选弹窗：已锁定的条目也可以在弹窗里改选新候选，或点「解除锁定」
            // 回到自动匹配（不再需要先解锁再重新点一次）。
            TvButton(
                onClick = onRematch,
                label = stringResource(R.string.detail_rematch),
                icon = R.drawable.ic_refresh,
                variant = TvButtonVariant.Ghost,
            )
            TvButton(
                onClick = onOpenArtwork,
                label = stringResource(R.string.detail_artwork),
                icon = R.drawable.ic_image,
                variant = TvButtonVariant.Ghost,
            )
            // 2.4.15：手动标记已看/未看（剧集在选集区按当前焦点集切换）
            TvButton(
                onClick = onToggleWatched,
                label = stringResource(
                    if (watched) R.string.detail_mark_unwatched else R.string.detail_mark_watched,
                ),
                icon = if (watched) R.drawable.ic_close else R.drawable.ic_check_circle,
                variant = TvButtonVariant.Ghost,
            )
            TvButton(
                onClick = onBack,
                label = stringResource(R.string.common_back),
                icon = R.drawable.ic_chevron_left,
                variant = TvButtonVariant.Ghost,
            )
        }
    }
}

@Composable
private fun MetaText(text: String) {
    TvText(text, style = T.Label, color = C.Text2, maxLines = 1)
}

@Composable
private fun SeasonChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .height(D.ChipH + 5.dp)
            // 底色在焦点环之后：scale 只缩放后面的绘制，否则环会跟胶囊脱开
            .focusRing(
                onClick = onClick,
                scale = 1.03f,
                shape = CircleShape,
                // 选中项底色是文字色，白环看不见，光晕保持 2dp
                glow = D.FocusGlowInverted,
            )
            .background(
                if (selected) C.Text1 else C.Glass,
                CircleShape,
            )
            .padding(horizontal = D.Lg),
    ) {
        TvText(
            text = label,
            style = T.Caption.copy(fontWeight = if (selected) FontWeight(700) else FontWeight(400)),
            color = if (selected) C.Ink0 else C.Text2,
            maxLines = 1,
        )
    }
}
