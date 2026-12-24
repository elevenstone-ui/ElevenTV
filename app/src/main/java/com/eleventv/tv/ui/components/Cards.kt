package com.eleventv.tv.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.eleventv.tv.ImageCache
import com.eleventv.tv.R
import com.eleventv.tv.data.model.CastMember
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.MetaItem
import com.eleventv.tv.data.model.PosterBadge
import com.eleventv.tv.data.model.TitleSummary
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.Media
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.design.focusRing
import com.eleventv.tv.ui.labelRes

/**
 * 图片类卡片的焦点放大倍数（规范 5.2：1.05–1.08）。
 *
 * 取 1.06 而不是上限 1.08：海报行间距 13dp、卡宽 120dp，放大 8% 时单侧溢出 4.8dp，
 * 相邻卡片在快速移动时视觉上会「蹭在一起」；6% 既能看出层级，又留出间距。
 * 这个值必须与 [com.eleventv.tv.ui.design.D.CardBarGap] / `FocusOverflowRoom`
 * 的推导保持一致（[com.eleventv.tv.ui.design.FocusGeometryTest] 钉着）。
 */
private const val CARD_FOCUS_SCALE = 1.06f

/**
 * 列表卡片图片请求（2.2.30 / 性能路线图 S3）。
 *
 * 显式按显示槽位锁定解码尺寸（与卡片尺寸一致，不依赖约束推断），并关闭 crossfade：
 * 电视遥控器快速连按时，大量列表项同时做淡入会产生无谓的 alpha 混合过绘。
 * 首页 Hero / 详情背景等大图不走这里，仍保留全局 crossfade。
 */
@Composable
private fun rememberCardImageRequest(data: String, width: Dp, height: Dp): ImageRequest {
    val context = LocalContext.current
    val density = LocalDensity.current
    val pxW = with(density) { width.roundToPx() }
    val pxH = with(density) { height.roundToPx() }
    return remember(data, pxW, pxH) {
        ImageRequest.Builder(context)
            .data(data)
            .size(pxW, pxH)
            .crossfade(false)
            .build()
    }
}

/**
 * 竖版海报卡（120×180dp，2:3）。
 *
 * 结构：海报（角标 / 评分 / 进度条压在图上）→ 海报**下方**的标题与副标题。
 *
 * ## 标题为什么不在海报里
 *
 * 原来标题压在海报底部，靠一层深色渐变保证可读性。实际上剧照底部的细节本来就很杂，
 * 渐变又只能压暗不能压平，两行中文叠上去之后字和画面糊成一片——三米外基本读不出剧名。
 * 移到海报下方后标题永远是纯色背景上的文字，海报也能完整露出来。
 *
 * ## 焦点环为什么只套海报
 *
 * [focusRing] 会按所挂节点的尺寸画环。挂在整列上，环会把下方的两行标题一起圈进去，
 * 视觉上像个奇怪的方框；挂在海报上则只有封面被高亮，标题保持不动。
 * 缩放同样只作用在海报上，[D.CardTextGap] 预留了放大后向下溢出的那几 dp。
 *
 * @param focusModifier 调用方注入的 `FocusRequester`。它必须挂到**真正可聚焦**的海报节点上，
 * 挂在外层 Column（不可聚焦）会导致从详情页返回时 `requestFocus()` 直接抛异常。
 */
@Composable
fun PosterCard(
    item: TitleSummary,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    focusModifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(D.RadiusPoster)
    // LazyVerticalGrid 用 Constraints.fixedWidth(格宽) 量每一项，普通 width() 会被强制拉成
    // 格宽（960dp 屏 6 列时 133dp）：海报固定 120dp 没变，而 fillMaxWidth 的进度条却撑满
    // 整格，视觉上向右多出一截＝进度条偏移。requiredWidth 不吃父约束，整张卡严格 120dp。
    Column(modifier = modifier.requiredWidth(D.PosterW)) {
        Box(
            modifier = Modifier
                .size(D.PosterW, D.PosterH)
                .then(focusModifier)
                .focusRing(onClick = onClick, scale = CARD_FOCUS_SCALE, shape = shape, shadow = D.FocusShadow),
        ) {
            // 内层负责裁剪：焦点环画在外层，若与外层共用 clip 会被裁成半个环
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(shape)
                    .background(C.placeholder(item.id)),
            ) {
                val poster = item.images.poster?.url
                if (!poster.isNullOrBlank()) {
                    AsyncImage(
                        model = rememberCardImageRequest(
                            ImageCache.cardPosterUrl(poster), D.PosterW, D.PosterH,
                        ),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                // 角标（左上角）：4K / 杜比视界 / HDR10+ 并排。
                // 动漫角标在海报卡上不画（见 posterBadges），所以要先过滤再判空——
                // 只带 ANIME 的条目（整季番剧几乎都是）不该在这里留下一个空的角标容器。
                val shownBadges = posterBadges(item.badges)
                if (shownBadges.isNotEmpty()) {
                    BadgeRow(
                        badges = shownBadges,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(D.Sm),
                    )
                }

                // 评分（右上角）：跟主题走的主色，不再是旧版的固定金色。
                // 压在剧照上所以用 Media 的恒亮主色，浅色主题下也不会变成一团深绿。
                item.rating?.takeIf { it > 0 }?.let { score ->
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(D.Sm)
                            .background(C.Scrim, RoundedCornerShape(D.RadiusBadge))
                            .padding(horizontal = 5.dp, vertical = 2.dp),
                    ) {
                        TvText(
                            text = fmtScore(score),
                            style = T.Badge.copy(fontSize = 9.5.sp),
                            color = Media.Brand,
                        )
                    }
                }

                // 已看完（≥90%）右下角一枚薄荷勾：海报只有 120dp 宽，写不下「已观看」三个字，
                // 进度条已经表达了「看到哪」，这里只补一个「看完了」的确认。
                // 垫一层半透明底，压在亮剧照上也看得清。
                if ((item.progress ?: 0f) >= 0.90f) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(D.Sm)
                            .background(C.Scrim, CircleShape)
                            .padding(3.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_check_circle),
                            contentDescription = stringResource(R.string.common_watched),
                            tint = Media.Mint,
                            modifier = Modifier.size(12.dp),
                        )
                    }
                }
            }
        }

        // 进度条移到图片下方：压在剧照上的条永远在和画面抢注意力，这里换成干净底色。
        // 空隙给足 [D.CardBarGap]：条是同级的兄弟节点、绘制在图片之后，贴紧会盖掉环
        VSpace(D.CardBarGap)
        CardProgressBar(item.progress ?: 0f)
        VSpace(D.CardTextGap - D.CardBar)

        TvText(
            text = item.title,
            style = T.Title2,
            color = C.Text1,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        val cardSubtitle = subtitleOf(item)
        if (cardSubtitle.isNotBlank()) {
            VSpace(2.dp)
            TvText(
                text = cardSubtitle,
                style = T.Caption,
                color = C.Text2,
                maxLines = 1,
            )
        }
    }
}

/**
 * 海报卡副标题：优先按 [TitleSummary.meta] 的语言相关文案在 UI 层拼，
 * 模型只带数值；没有 meta 的条目（系列入口卡）退回调用方给定的 [TitleSummary.subtitle]。
 *
 * 电影：年份 · 分钟（两者都缺才兜底「电影」）；多季剧：「共 N 季 · N 集」；单季剧：「第 N 季 · N 集」。
 */
@Composable
private fun subtitleOf(item: TitleSummary): String {
    if (item.meta.isEmpty()) {
        return item.subtitle?.takeIf { it.isNotBlank() }.orEmpty()
    }
    val kind = item.meta.filterIsInstance<MetaItem.Kind>().firstOrNull()
    if (kind != null && item.kind == MediaKind.MOVIE) {
        val year = item.meta.filterIsInstance<MetaItem.Text>().firstOrNull()?.value
        val minutes = item.meta.filterIsInstance<MetaItem.Minutes>().firstOrNull()?.value
        val parts = buildList {
            year?.let { add(it) }
            minutes?.let { add(stringResource(R.string.meta_runtime_fmt, it)) }
        }
        return if (parts.isNotEmpty()) parts.joinToString(" · ")
        else stringResource(kind.kind.labelRes)
    }
    val episodes = item.meta.filterIsInstance<MetaItem.Episodes>().firstOrNull()?.value
    return when (val season = item.meta.firstOrNull()) {
        is MetaItem.Seasons -> stringResource(R.string.meta_seasons_episodes_fmt, season.value, episodes ?: 0)
        // 2.4.18：Season(0) = 只有特别篇的条目
        is MetaItem.Season -> if (season.value == 0) {
            stringResource(R.string.meta_specials_episodes_fmt, episodes ?: 0)
        } else {
            stringResource(R.string.meta_season_episodes_fmt, season.value, episodes ?: 0)
        }
        else -> item.subtitle?.takeIf { it.isNotBlank() }.orEmpty()
    }
}

/**
 * 海报卡上真正要画的角标。
 *
 * 2.2.11 起**海报卡不画动漫角标**。原因：`computeBadgeList` 在没有任何画质角标时会给
 * 动漫条目补一枚 `ANIME`，于是整季番剧的海报左上角永远顶着一块「动漫」——
 * 而这一屏的每一张卡都已经在「动漫」分类里了，角标只是在重复用户已经知道的事，
 * 还白白占掉海报最左上角那块最容易被看的位置（分数在右上，集号在别的卡上也在左上）。
 *
 * 只在这一层过滤，不动 `data/repo/Mappers.kt` 的 `computeBadgeList`：首页主视觉
 * （`HeroBanner`）用的是同一份 `badges`，动漫角标在那里是有意义的——主视觉没有
 * 「分类上下文」，一枚「动漫」标签说明的是这部片是什么。在数据层删掉会把主视觉的一起删掉。
 */
private fun posterBadges(badges: List<PosterBadge>): List<PosterBadge> =
    badges.filter { it != PosterBadge.ANIME }

/**
 * 左上角角标组。
 *
 * 2.2 起统一成**文字角标**。以前 HDR / 杜比视界贴的是两张矢量字标
 * （`ic_badge_hdr` / `ic_badge_dolby_vision`，本版已删），它们自带旧版字重与金色描线，
 * 缩到 120dp 的卡上既认不出写的什么，又和现在的青绿/中性色调打架。
 * 文字角标与正文同一套字体、同一档圆角：分辨率用行业写法「4K」实心主色，
 * HDR / DV 压深底白字，扫一眼就分得出画质档位，也不跟海报抢注意力。
 *
 * `ANIME` 分支保留为不画任何东西：调用方已经用 [posterBadges] 过滤过，这里只是让
 * `when` 保持穷尽——将来 `PosterBadge` 加新值，编译期仍然会在这里提醒。
 */
@Composable
private fun BadgeRow(badges: List<PosterBadge>, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        for (badge in badges) {
            when (badge) {
                PosterBadge.UHD -> TextBadge("4K", Media.Brand, Media.Ink)
                // 海报卡不画动漫角标，只有主视觉画（见 posterBadges）
                PosterBadge.ANIME -> Unit
                PosterBadge.HDR -> TextBadge("HDR", C.Scrim, Media.Fg)
                PosterBadge.DOLBY_VISION -> TextBadge("DV", C.Scrim, Media.Fg)
            }
        }
    }
}

@Composable
private fun TextBadge(label: String, bg: Color, fg: Color) {
    Box(
        modifier = Modifier
            .background(bg, RoundedCornerShape(D.RadiusBadge))
            .padding(horizontal = 4.dp, vertical = 2.dp),
    ) {
        TvText(
            text = label,
            style = T.Badge,
            color = fg,
            maxLines = 1,
        )
    }
}

/**
 * 横版卡（190×107dp，16:9），用于「继续播放」。
 *
 * 结构与海报卡一致：图在上、标题在下，图上只留播放标记、集号与进度条。
 */
@Composable
fun WideCard(
    item: TitleSummary,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    focusModifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(D.RadiusWide)
    Column(modifier = modifier.width(D.WideW)) {
        Box(
            modifier = Modifier
                .size(D.WideW, D.WideH)
                .then(focusModifier)
                .focusRing(onClick = onClick, scale = CARD_FOCUS_SCALE, shape = shape, shadow = D.FocusShadow),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(shape)
                    .background(C.placeholder(item.id)),
            ) {
                val art = item.images.backdrop?.url ?: item.images.poster?.url
                if (!art.isNullOrBlank()) {
                    AsyncImage(
                        model = rememberCardImageRequest(art, D.WideW, D.WideH),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                // 中央播放标记，暗示「点这里继续」
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(32.dp)
                        .background(Color.Black.copy(alpha = 0.45f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    androidx.compose.material3.Icon(
                        painter = androidx.compose.ui.res.painterResource(com.eleventv.tv.R.drawable.ic_play),
                        contentDescription = null,
                        tint = Media.Fg,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }

        VSpace(D.CardBarGap)
        CardProgressBar(item.progress ?: 0f)
        VSpace(D.CardTextGap - D.CardBar)

        TvText(
            text = item.title,
            style = T.Body2.copy(fontWeight = FontWeight(600)),
            color = C.Text1,
            maxLines = 1,
        )
        // 集号文案在函数体里算好：只在顶层表达式里调 stringResource，
        // 不放进 let / forEach 这类 lambda（编译器按非 composable 上下文判，会报错）
        val hint = item.playback
        val hintEp = hint?.episode
        val hintSeason = hint?.season ?: 1
        // 电影也会带 episode=1（MediaFile 的集号默认值就是 1），不排除就会在
        // 「继续播放」卡上显示「第 1 集」——把电影说成剧集，每次看首页都在误导
        val playbackLabel = when {
            hint == null || hintEp == null || item.kind == MediaKind.MOVIE -> null
            // 0 号集 = 特别篇；多季带季前缀，单季直接显示「特别篇」
            hintEp == 0 -> if (hintSeason > 1) {
                "S${hintSeason}Sp"
            } else {
                stringResource(R.string.detail_special)
            }

            hintSeason > 1 -> "S${hintSeason}E$hintEp"
            else -> stringResource(R.string.detail_episode_fmt, hintEp)
        }
        playbackLabel?.let {
            TvText(it, style = T.Caption, color = C.Text2, maxLines = 1)
        }
    }
}

/**
 * 选集卡（208×117dp，16:9 剧照）。
 *
 * 详情页的选集区改成横向一行，就是由这张卡组成的：遥控器左右移动选剧，比在
 * 几十行竖排条目里逐条按「下」快得多。标题规则与海报卡一致——图上的角标只放集号，
 * 真实标题放在卡片下方。
 *
 * @param code 集号角标，如 `E03` / `S2E03`；电影传 null（没有集号这回事）
 * @param title 下方标题：刮削到单集标题就用它，否则退回「第 n 集」
 */
@Composable
fun EpisodePosterCard(
    code: String?,
    title: String,
    stillUrl: String?,
    watched: Boolean,
    progress: Float,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    focusModifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(D.RadiusPoster)
    Column(modifier = modifier.width(D.EpisodeW)) {
        Box(
            modifier = Modifier
                .size(D.EpisodeW, D.EpisodeH)
                .then(focusModifier)
                .focusRing(onClick = onClick, scale = CARD_FOCUS_SCALE, shape = shape, shadow = D.FocusShadow),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(shape)
                    .background(C.placeholder(code ?: title)),
            ) {
                if (!stillUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = rememberCardImageRequest(stillUrl, D.EpisodeW, D.EpisodeH),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                // 集号角标（电影没有集号，不画）
                code?.let { label ->
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(D.Sm)
                            .background(C.Scrim, RoundedCornerShape(D.RadiusBadge))
                            .padding(horizontal = 5.dp, vertical = 2.dp),
                    ) {
                        TvText(
                            text = label,
                            style = T.Caption.copy(fontWeight = FontWeight(700)),
                            color = Media.Fg,
                            maxLines = 1,
                        )
                    }
                }

                // 「已观看」标记：进度 ≥ 90% 才画。集号在左上、这里占右上，两枚角标不打架。
                // 以前只是把集号文字染成薄荷色——三米外根本看不出差别，等于没有标记。
                if (watched) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(D.Sm)
                            .background(C.Scrim, RoundedCornerShape(D.RadiusBadge))
                            .padding(horizontal = 5.dp, vertical = 2.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_check_circle),
                            contentDescription = null,
                            tint = Media.Mint,
                            modifier = Modifier.size(10.dp),
                        )
                        TvText(
                            text = stringResource(R.string.common_watched),
                            style = T.Caption.copy(fontWeight = FontWeight(700)),
                            color = Media.Mint,
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        VSpace(D.CardBarGap)
        CardProgressBar(progress)
        VSpace(D.CardTextGap - D.CardBar)

        TvText(
            text = title,
            style = T.Body2,
            color = if (watched) C.Text2 else C.Text1,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 卡片下沿的观看进度条（暗槽 + 已播段），实现收敛到 [TVProgressBar]。
 *
 * ## 为什么不在图片里
 *
 * 进度条原来压在剧照底部。剧照又暗又杂，条怎么加粗提亮都只是「隐约能看到一点」——
 * 它始终在和一个内容密度远高于自己的画面抢注意力。移到图片**下方**、压在纯色底上之后，
 * 槽和条各自有干净背景，颜色也回到主题的主色，不必再借 [Media] 那套恒亮色。
 *
 * ## 为什么没有进度也要占位
 *
 * 高度固定 [D.CardBar]，无进度时留空而不是不收起来：否则同一行里「看过一半」的卡片
 * 会比「没看过」的高 4dp，一行海报的标题高低错位，看起来像排版没对齐。
 *
 * ## 为什么上面要留 [D.CardBarGap] 的空隙
 *
 * 条是图片的**同级兄弟节点**，在绘制顺序上排在图片之后。贴紧图片时，焦点态的外扩
 * 光晕和 1.06 倍放大溢出的下沿（海报 5.4dp）都会被这条压住。
 */
@Composable
private fun CardProgressBar(progress: Float, modifier: Modifier = Modifier) {
    TVProgressBar(
        progress = progress,
        modifier = modifier.fillMaxWidth(),
        height = D.CardBar,
    )
}

/** 评分统一一位小数 */
fun fmtScore(v: Double): String {
    val rounded = kotlin.math.round(v * 10.0) / 10.0
    return if (rounded % 1.0 == 0.0) rounded.toInt().toString() else rounded.toString()
}

/**
 * 演员卡（详情页最下方，横向排列）。
 *
 * 结构：圆形头像 → 姓名 → 角色名。
 *
 * ## 为什么用圆头像而不是矩形
 *
 * 演员卡与海报卡在同一屏里共存，矩形会让用户以为「这也是一部片」；
 * 圆形是流媒体里人物条目的通用形态，一眼就能区分「这是人、不是影片」。
 *
 * 头像缺失时退回姓名首字：一排空圆看起来像加载失败，有个字至少知道是谁。
 */
@Composable
fun CastCard(
    member: CastMember,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier.width(D.CastW),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(D.CastAvatar)
                // 焦点环挂在头像节点上：外层 Column 不可聚焦，挂上去 requestFocus 会抛异常
                .focusRing(onClick = onClick, scale = 1.06f, shape = CircleShape)
                .clip(CircleShape)
                .background(C.placeholder(member.name)),
        ) {
            val avatar = member.profileUrl
            if (!avatar.isNullOrBlank()) {
                AsyncImage(
                    model = rememberCardImageRequest(avatar, D.CastAvatar, D.CastAvatar),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                TvText(
                    text = member.name.take(1),
                    style = T.Title1,
                    color = C.Text2,
                )
            }
        }

        VSpace(D.Sm)

        TvText(
            text = member.name,
            style = T.Label,
            color = C.Text1,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )

        member.character?.takeIf { it.isNotBlank() }?.let { role ->
            TvText(
                text = role,
                style = T.Caption,
                color = C.Text3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
