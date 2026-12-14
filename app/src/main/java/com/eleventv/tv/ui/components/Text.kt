package com.eleventv.tv.ui.components

import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.T

/**
 * 统一文字入口：默认不走 Material 的 onSurface 颜色，避免每处都写 colorScheme。
 *
 * [color] 默认 null 表示「用当前主题的主文字色」。不能把默认值直接写成 `C.Text1`：
 * 默认参数在调用点求值，那里不是 @Composable 上下文，读不到 [com.eleventv.tv.ui.design.LocalPalette]。
 */
@Composable
fun TvText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = T.Body1,
    color: Color? = null,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
    textAlign: TextAlign? = null,
    overflow: TextOverflow = TextOverflow.Ellipsis,
) {
    Text(
        text = text,
        modifier = modifier,
        style = style,
        color = color ?: C.Text1,
        maxLines = maxLines,
        minLines = minLines,
        textAlign = textAlign,
        overflow = overflow,
    )
}

@Composable
fun HSpace(width: Dp) = Spacer(Modifier.width(width))

@Composable
fun VSpace(height: Dp) = Spacer(Modifier.height(height))
