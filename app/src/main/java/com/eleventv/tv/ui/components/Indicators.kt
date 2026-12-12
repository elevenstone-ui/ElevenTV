package com.eleventv.tv.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T

/**
 * 统一进度条（TVProgressBar）。
 *
 * 卡片下沿、主视觉的「继续观看」进度、播放器控制层共用这一份实现。
 * 底色恒占位（[track]），已播段按 [progress] 画——没有进度时留一条空槽，
 * 而不是把高度收起来：同一行里「看过一半」和「没看过」的卡片高度必须一致，
 * 否则标题高低错位，看起来像排版没对齐。
 *
 * 颜色全部来自令牌：槽用 ink3，已播段用主色。规范 2.1 把进度条列为主色的使用场景之一，
 * 这里不再用第二套强调色。
 *
 * @param progress 0..1，超出范围会被夹到区间内
 * @param showTrack false 时只画已播段（压在图片上的细进度条用）
 */
@Composable
fun TVProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
    height: Dp = D.CardBar,
    showTrack: Boolean = true,
) {
    val value = progress.coerceIn(0f, 1f)
    // 4dp 高的条配 2dp 圆角：两端看起来是圆头，像一根胶囊而不是一根硬线
    val shape = RoundedCornerShape(2.dp)

    Box(modifier = modifier.height(height)) {
        if (showTrack) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight()
                    .background(C.Ink3, shape),
            )
        }
        if (value > 0.005f) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(value)
                    .background(C.Brand, shape),
            )
        }
    }
}

/** 状态标记的语气。每种语气只映射到规范里已有的一个颜色令牌，不新增色值。 */
enum class TvBadgeTone {
    /** 主色（4K / 当前状态） */
    Primary,

    /** 中性（HDR、普通标签） */
    Neutral,

    /** 正常（已观看、在线） */
    Success,

    /** 警告（扫描异常、弱信号） */
    Warning,

    /** 错误（离线、失败） */
    Error,
}

/**
 * 状态标记（TVStatusBadge）。
 *
 * 海报角标画在图片上，用的是 [com.eleventv.tv.ui.design.Media] 那套恒亮前景色；
 * 这里则是**压在页面底色上**的标记（主视觉的 4K / HDR / 杜比视界、扫描状态摘要），
 * 所以颜色跟主题走，圆角与字号按规范的小标签档（11–12sp）。
 *
 * 只有一层浅底 + 文字，没有描边：主视觉上已经有渐变遮罩，再叠边框会显得脏。
 */
@Composable
fun TVStatusBadge(
    text: String,
    modifier: Modifier = Modifier,
    tone: TvBadgeTone = TvBadgeTone.Neutral,
    style: TextStyle = T.Label,
) {
    val fill: Color
    val fg: Color
    when (tone) {
        TvBadgeTone.Primary -> {
            fill = C.SelectedTint
            fg = C.Brand
        }

        TvBadgeTone.Neutral -> {
            fill = C.GlassStrong
            fg = C.Text2
        }

        TvBadgeTone.Success -> {
            fill = C.GlassStrong
            fg = C.Mint
        }

        TvBadgeTone.Warning -> {
            fill = C.GlassStrong
            fg = C.Gold
        }

        TvBadgeTone.Error -> {
            fill = C.GlassStrong
            fg = C.Error
        }
    }

    Box(
        modifier = modifier
            .background(fill, RoundedCornerShape(D.RadiusBadge))
            .padding(horizontal = D.Md, vertical = 3.dp),
    ) {
        TvText(text = text, style = style, color = fg, maxLines = 1)
    }
}
