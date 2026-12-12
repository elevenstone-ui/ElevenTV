package com.eleventv.tv.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.eleventv.tv.R
import com.eleventv.tv.data.model.PosterBadge
import com.eleventv.tv.ui.HomeHero
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.G
import com.eleventv.tv.ui.design.T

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
 * ## 数据
 *
 * [hero] 只能来自真实媒体库（见 [com.eleventv.tv.ui.HomeFeed]）：没有背景图就不会
 * 出现这一块，绝不会用海报拉伸或占位图假扮主视觉。
 *
 * @param playRequester 主按钮的焦点请求器：顶部菜单按下键、以及从详情页返回时，
 *   焦点都该落在这里（页面第一可交互元素）
 * @param onUpToNav 主视觉内按上键的落点。返回 true 表示已接管，按键不再走空间导航
 */
@Composable
fun TVHeroBanner(
    hero: HomeHero,
    onPlay: () -> Unit,
    onDetail: () -> Unit,
    modifier: Modifier = Modifier,
    playRequester: FocusRequester? = null,
    onUpToNav: (() -> Boolean)? = null,
) {
    // 只有海报、没有背景图的条目不会走到这里（HomeFeed 已经过滤），
    // 所以不用给 AsyncImage 之外再准备一层「无图」布局
    val shape = RoundedCornerShape(bottomStart = D.RadiusHero, bottomEnd = D.RadiusHero)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(D.HeroHeight)
            .clip(shape)
            .then(
                if (onUpToNav != null) {
                    Modifier.onPreviewKeyEvent { e ->
                        e.type == KeyEventType.KeyDown &&
                            e.key == Key.DirectionUp &&
                            onUpToNav()
                    }
                } else {
                    Modifier
                },
            ),
    ) {
        // 先铺底色：图片解码出来之前是纯色而不是白闪
        Box(Modifier.fillMaxSize().background(C.Ink2))
        AsyncImage(
            model = hero.backdropUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )

        // 左侧与底部遮罩：两个都是「页底色 → 透明」，浅色主题自动变白雾
        Box(Modifier.fillMaxSize().background(G.EdgeLeft))
        Box(Modifier.fillMaxSize().background(G.HeroBottom))

        Column(
            verticalArrangement = Arrangement.spacedBy(D.Md),
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = D.ScreenPaddingX, end = D.ScreenPaddingX, bottom = D.X2l)
                .width(D.HeroTextWidth),
        ) {
            TvText(
                text = hero.title,
                style = T.HeroTitle,
                color = C.Text1,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            if (hero.meta.isNotEmpty() || hero.badges.isNotEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(D.Md),
                ) {
                    if (hero.meta.isNotEmpty()) {
                        TvText(
                            text = hero.meta.joinToString("  ·  "),
                            style = T.Meta,
                            color = C.Text2,
                            maxLines = 1,
                        )
                    }
                    hero.badges.forEach { badge -> HeroBadge(badge) }
                }
            }

            hero.overview?.let { text ->
                TvText(
                    text = text,
                    style = T.Body,
                    color = C.Text2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(D.Lg),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = D.Xs),
            ) {
                TvButton(
                    onClick = onPlay,
                    label = playLabelOf(hero),
                    icon = R.drawable.ic_play,
                    size = TvButtonSize.Large,
                    focusRequester = playRequester,
                )
                TvButton(
                    onClick = onDetail,
                    label = "详情",
                    variant = TvButtonVariant.Ghost,
                    size = TvButtonSize.Large,
                )
            }
        }
    }
}

/** 主按钮文案：有续播集号就说清楚从哪集继续，否则就是「播放」 */
private fun playLabelOf(hero: HomeHero): String {
    val episode = hero.resumeEpisode
    return if (episode != null) "继续观看  $episode" else "播放"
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
    val text = when (badge) {
        PosterBadge.UHD -> "4K"
        PosterBadge.HDR -> "HDR"
        PosterBadge.DOLBY_VISION -> "杜比视界"
        PosterBadge.ANIME -> "动漫"
    }
    val tone = when (badge) {
        PosterBadge.UHD -> TvBadgeTone.Primary
        PosterBadge.DOLBY_VISION -> TvBadgeTone.Warning
        else -> TvBadgeTone.Neutral
    }
    TVStatusBadge(text = text, tone = tone)
}
