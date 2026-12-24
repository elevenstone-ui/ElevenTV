package com.eleventv.tv.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.eleventv.tv.R
import com.eleventv.tv.data.model.PosterBadge
import com.eleventv.tv.ui.HomeFocusRules
import com.eleventv.tv.ui.HomeHero
import com.eleventv.tv.data.model.MetaItem
import com.eleventv.tv.ui.labelRes
import kotlinx.coroutines.launch
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.G
import com.eleventv.tv.ui.design.LocalDarkTheme
import com.eleventv.tv.ui.design.Media
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.sound.LocalUiSound

/**
 * 主视觉文字块三段的固定最小高度，按字阶的 lineHeight 算出来：
 *
 * - 标题 [T.HeroTitle] 36sp / 43sp，两行 = 86dp
 * - 元信息 [T.Meta] 12sp / 17sp，含角标（15sp 文字 + 上下各 3dp）= 21dp，取整 22dp
 * - 简介 [T.Body] 14sp / 22sp，两行 = 44dp
 *
 * 为什么不用 minLines 就够了：`minLines` 只影响文字自己排几行，**不影响这一段在
 * 列里占多高**——元信息那一行原来整个被 `if` 包着，缺项时连它两侧的 spacedBy 一起
 * 消失，于是整列矮了一截。整列是贴底对齐的，矮下去的部分就从上面补，标题和简介
 * 一起往下沉。三条主视觉各缺不同的项，翻页就跳。
 *
 * 用 heightIn(min) 而不是 height：系统字体放大时让它撑高，不至于把角标裁掉。
 */
private val HERO_TITLE_MIN_HEIGHT = 86.dp
private val HERO_META_MIN_HEIGHT = 22.dp
private val HERO_OVERVIEW_MIN_HEIGHT = 44.dp

/**
 * 首页主视觉（TVHeroBanner）。
 *
 * ## 为什么整块是无内边距的满宽图
 *
 * 主视觉要「影院感」，靠的就是一张铺满屏幕的横版剧照。左右加 48dp 内边距做成卡片，
 * 观感会退化成一张大图贴纸，而且图片宽度缩到 864dp 后，16:9 的构图会被裁掉两边。
 * 满宽之后，左右安全边距只作用在**文案**上（[D.ScreenPaddingX]），图本身出血。
 *
 * ## 为什么底部要渐到页底色
 *
 * 图片下边缘直接切一条直线，在深色页面里像「一块图片贴上去」。底部遮罩落到
 * [com.eleventv.tv.ui.design.AppPalette.ink0] 之后，主视觉与内容区是一条渐变过渡；
 * 左侧再用 [G.EdgeLeft] 压一层，保证标题压在图上任何亮部都可读。
 *
 * ## 高度固定
 *
 * 整块固定 [D.HeroHeight]，不随内容长短变化：翻到哪一条、标题几行、有没有简介，
 * 高度都一样，翻页时页面不会跟着一抽一抽。
 *
 * ## 只有「播放」一个操作
 *
 * 2.2 定版去掉「详情」按钮：主视觉就是「打开就能看」的入口，详情从下面的媒体库进。
 *
 * @param playRequester 主按钮的焦点请求器：顶部菜单按下键、以及左右翻页后，
 *   焦点都落在这里（页面第一可交互元素）
 */
@Composable
fun TVHeroBanner(
    hero: HomeHero,
    onPlay: () -> Unit,
    modifier: Modifier = Modifier,
    playRequester: FocusRequester? = null,
    onKeyDown: ((Key) -> Boolean)? = null,
) {
    // 文字按深浅色切换：深色主题亮字压深遮罩（影院感），浅色主题深字压白遮罩（浅色感）
    val dark = LocalDarkTheme.current
    val titleColor = if (dark) Media.Fg else C.Text1
    val bodyColor = if (dark) Media.FgDim else C.Text2
    // 只有海报、没有背景图的条目不会走到这里（HomeFeed 已经过滤），
    // 所以不用给 AsyncImage 之外再准备一层「无图」布局
    val shape = RoundedCornerShape(bottomStart = D.RadiusHero, bottomEnd = D.RadiusHero)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(D.HeroHeight)
            .clip(shape),
    ) {
        // 先铺底色：图片解码出来之前是纯色而不是白闪
        Box(Modifier.fillMaxSize().background(C.Ink2))
        AsyncImage(
            model = hero.backdropUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )

        // 左侧与底部遮罩：跟随主题（见 G.EdgeLeft / G.HeroBottom）——
        // 深色下深遮罩压暗海报、文字亮；浅色下白雾压得更轻、海报透出、文字深。
        Box(Modifier.fillMaxSize().background(G.EdgeLeft))
        Box(Modifier.fillMaxSize().background(G.HeroBottom))

        Column(
            verticalArrangement = Arrangement.spacedBy(D.Md),
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = D.ScreenPaddingX, end = D.ScreenPaddingX, bottom = D.X2l)
                .width(D.HeroTextWidth),
        ) {
            // 标题固定两行高（43dp 行高 × 2 = 86dp）。
            // 只靠 minLines 对空串不可靠，再用 heightIn 兜一道。
            TvText(
                text = hero.title,
                style = T.HeroTitle,
                color = titleColor,
                maxLines = 2,
                minLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.heightIn(min = HERO_TITLE_MIN_HEIGHT),
            )

            // 元信息行**始终占位**：没有元信息也没有角标时，留一行空白。
            //
            // 这一块夹在标题和简介之间。之前用 if 包着，缺项时整块连同它两侧的
            // spacedBy 一起消失，列高变矮，因为整列是贴底对齐的，所以上面的标题和
            // 下面的简介会一起往下沉。用户看到的「按钮高度一致、文字都不一致」就是这：
            // 按钮贴底不动，中间两块跟着元信息行塌。
            //
            // 22dp 来自「12sp/15sp 文字 → 角标 3dp 上下内边距 = 21dp」；用 heightIn(min)
            // 而不是 height，系统字体放大时只撑高、不裁切。
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(D.Md),
                modifier = Modifier.heightIn(min = HERO_META_MIN_HEIGHT),
            ) {
                // 元信息按资源逐项拼（[MetaItem] 只带数据，不带语言）：
                // 用 for 而不是 map，避免在非 composable 的 lambda 里调 stringResource
                val metaParts = ArrayList<String>(hero.meta.size)
                for (item in hero.meta) {
                    metaParts += when (item) {
                        is MetaItem.Text -> item.value
                        is MetaItem.Kind -> stringResource(item.kind.labelRes)
                        is MetaItem.Minutes -> stringResource(R.string.meta_runtime_fmt, item.value)
                        is MetaItem.Season -> if (item.value == 0) {
                            // 2.4.18：Season(0) = 只有特别篇的条目
                            stringResource(R.string.detail_season_specials)
                        } else {
                            stringResource(R.string.meta_season_fmt, item.value)
                        }
                        is MetaItem.Seasons -> stringResource(R.string.meta_seasons_fmt, item.value)
                        is MetaItem.Episodes -> pluralStringResource(
                            R.plurals.meta_episodes,
                            item.value,
                            item.value,
                        )
                    }
                }
                TvText(
                    text = metaParts.joinToString("  ·  "),
                    style = T.Meta,
                    color = bodyColor,
                    maxLines = 1,
                    minLines = 1,
                )
                hero.badges.forEach { badge -> HeroBadge(badge) }
            }

            // 简介固定两行高（22dp 行高 × 2 = 44dp），没有简介也留白。
            // 没有简介就留白：文字块整体高度恒定，翻页时标题和按钮不会因为
            // 「这一条有没有简介」上下跳。
            TvText(
                text = hero.overview.orEmpty(),
                style = T.Body,
                color = bodyColor,
                maxLines = 2,
                minLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.heightIn(min = HERO_OVERVIEW_MIN_HEIGHT),
            )

            TvButton(
                onClick = onPlay,
                label = playLabelOf(hero),
                icon = R.drawable.ic_play,
                size = TvButtonSize.Large,
                focusRequester = playRequester,
                onKeyDown = onKeyDown,
                modifier = Modifier.padding(top = D.Xs),
            )
        }
    }
}

/**
 * 主视觉轮播（TVHeroCarousel）。
 *
 * ## 数据
 *
 * [heroes] 由 [com.eleventv.tv.ui.HomeFeed.continueHeroes] 从「继续观看」推导：
 * 最近看过的 6 条（按播放时间倒序），全部来自真实播放记录。
 *
 * ## 焦点
 *
 * - 每条主视觉只有一个「播放 / 继续观看」按钮；第 0 条的按钮是「菜单↓」的落点
 *   （外部传入的 [playRequester]，即 contentEntry）；
 * - **左右循环翻页**：在第 1 条按左回到第 6 条，在第 6 条按右回到第 1 条，
 *   翻到哪条就把焦点交给那条的主按钮；只有一条时不响应左右；
 * - 每条按上键都回顶部菜单；
 * - 从详情页返回时按 [focusHeroId] 滚到对应那条并聚焦主按钮（[onFocusHandled] 清意图）。
 *
 * @param focusHeroId 返回时该聚焦哪一张主视觉；null 表示不是「从主视觉进的详情」。
 */
@Composable
fun TVHeroCarousel(
    heroes: List<HomeHero>,
    onPlay: (String) -> Unit,
    modifier: Modifier = Modifier,
    playRequester: FocusRequester? = null,
    onUpToNav: (() -> Boolean)? = null,
    focusHeroId: String? = null,
    onFocusHandled: () -> Unit = {},
) {
    val count = heroes.size
    val scope = rememberCoroutineScope()
    // 主视觉翻页自己出声（见 go()）：播放器不提供 LocalUiSound，天然静音
    val uiSound = LocalUiSound.current
    // 只渲染「当前这一条」：不用 HorizontalPager。
    // Pager 在 API 28（这台电视）上把上下方向键吃掉了，焦点根本走不出主视觉；
    // 单页渲染只有一个可聚焦按钮，翻页只换索引，焦点永远落得上、上/下都通。
    var index by remember { mutableStateOf(0) }
    val current = index.coerceIn(0, (count - 1).coerceAtLeast(0))
    // 外部传 contentEntry（菜单↓的落点）；预览/无导航时退回本地 requester。
    // 同一个节点只绑一个，所以这里只用一个，跟着「当前页」走。
    val localRequester = remember { FocusRequester() }
    val buttonRequester = playRequester ?: localRequester

    // 逐帧重试：换页后按钮节点是新的，requester 要等它挂上才 requestFocus 得动
    suspend fun focusCurrent(): Boolean {
        repeat(6) {
            withFrameNanos { }
            if (runCatching { buttonRequester.requestFocus() }.isSuccess) return true
        }
        return false
    }

    // 循环翻页：delta = -1 左、+1 右，越界回绕（几条首尾相接）。
    //
    // 决策在 [HomeFocusRules.heroPage]，这里只执行。输入用 `index` 而不是 `current`：
    // `current` 是这一帧的组合快照，连续快按时两次都会读到同一个值，只翻一页。
    fun go(delta: Int) {
        val target = HomeFocusRules.heroPage(index, delta, count)
        if (target == HomeFocusRules.NO_PAGE) return
        index = target
        // 翻页要自己出声：换页只是换了索引，焦点**节点本身**没变（还是那个播放按钮），
        // focusRing 的 onFocusChanged 不会触发，所以焦点音效这里一声都不会响。
        uiSound?.focusMoved()
        scope.launch { focusCurrent() }
    }

    // 从详情页返回：定位到那条，再把焦点的按钮交回来
    LaunchedEffect(focusHeroId, heroes) {
        val target = focusHeroId ?: return@LaunchedEffect
        val found = HomeFocusRules.heroIndexFor(heroes.map { it.id }, target)
        if (found == HomeFocusRules.NO_PAGE) {
            onFocusHandled()
            return@LaunchedEffect
        }
        index = found
        focusCurrent()
        onFocusHandled()
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            // 高度固定：翻到哪一条、标题几行，主视觉都占同样的高度，翻页不跳
            .height(D.HeroHeight),
    ) {
        if (count > 0) {
            val hero = heroes[current]
            TVHeroBanner(
                hero = hero,
                onPlay = { onPlay(hero.id) },
                playRequester = buttonRequester,
                // 左右/上键挂在按钮自身（focusRing 的 onKeyDown）：
                // 挂在祖先 Box 的 onPreviewKeyEvent 上时，API 28 上会让焦点卡死在按钮里，
                // 返回 false 也放不出方向键——这台电视就是这样卡住的。
                onKeyDown = { key ->
                    when (key) {
                        Key.DirectionLeft -> {
                            go(-1)
                            count > 1
                        }
                        Key.DirectionRight -> {
                            go(1)
                            count > 1
                        }
                        Key.DirectionUp -> onUpToNav?.invoke() ?: false
                        else -> false
                    }
                },
            )
        }

        if (count > 1) {
            HeroDots(
                count = count,
                current = current,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = D.ScreenPaddingX, bottom = D.X2l),
            )
        }
    }
}

/** 主视觉轮播的分页指示点：当前页用品牌色并略大，其余半透明白。纯展示，不可聚焦。 */
@Composable
private fun HeroDots(count: Int, current: Int, modifier: Modifier = Modifier) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(D.Sm),
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier,
    ) {
        repeat(count) { i ->
            val active = i == current
            Box(
                Modifier
                    .size(if (active) 8.dp else 6.dp)
                    .clip(CircleShape)
                    .background(if (active) C.Brand else C.Text1.copy(alpha = 0.35f)),
            )
        }
    }
}

/** 主按钮文案：有续播集号就说清楚从哪集继续，否则就是「播放」 */
@Composable
private fun playLabelOf(hero: HomeHero): String {
    val episode = hero.resumeEpisode
    return if (episode != null) {
        stringResource(R.string.home_continue_fmt, episode)
    } else {
        stringResource(R.string.common_play)
    }
}

/**
 * 主视觉上的技术角标。
 *
 * 只画真实读到的规格（4K / HDR / 杜比视界 / 动漫），规范 3.1 要求「显示 4K、HDR、DV
 * 等真实媒体信息」——拿不到就不出现，不写「不支持」也不占位。
 * 一张主视觉最多两个，与海报角标的上限一致（[HomeFeed] 已截断）。
 */
@Composable
private fun HeroBadge(badge: PosterBadge) {
    // 4K / HDR 是行业写法，三语都一样；杜比视界与「动漫」随语言变
    val text = when (badge) {
        PosterBadge.UHD -> "4K"
        PosterBadge.HDR -> "HDR"
        PosterBadge.DOLBY_VISION -> stringResource(R.string.badge_dolby_vision)
        PosterBadge.ANIME -> stringResource(R.string.kind_anime)
    }
    // 只有 4K 用主色：HDR / 杜比视界都是「有就好」的画质事实，走中性色。
    // 以前 DV 挂 Warning 金色——既和海报卡的文字角标不一致，也不符合规范里
    // Warning = 警告 的语义（DV 是好消息，不是警告）。
    val tone = if (badge == PosterBadge.UHD) TvBadgeTone.Primary else TvBadgeTone.Neutral
    TVStatusBadge(text = text, tone = tone)
}
