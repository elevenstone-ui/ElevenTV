package com.eleventv.tv.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.design.focusRing
import com.eleventv.tv.ui.design.glassBorder

/** 按钮变体。每屏最多一个 [Primary]。 */
enum class TvButtonVariant { Primary, Ghost, Icon }

/**
 * 主按钮 / 次按钮 / 图标按钮。
 *
 * 高 32dp 胶囊，左右 17dp，图标 11dp，图标与文字间距 6dp（`tokens.json → component.button`）。
 *
 * @param loading 加载中：图标换成 spinner，禁用点击但**保持可聚焦**——
 *   焦点在加载中被挤走，用户会以为界面卡死。
 * @param enabled false 时 40% 不透明且不可聚焦。
 * @param highlighted 外部状态直接点亮焦点环（不走 Compose 焦点）。
 *   给遥控器按键由 Activity 分发、方向键到不了 Compose 焦点系统的页面用
 *   （典型：播放器错误页）；焦点视觉仍统一走 [focusRing]，这里只透传布尔。
 */
@Composable
fun TvButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    @DrawableRes icon: Int? = null,
    variant: TvButtonVariant = TvButtonVariant.Primary,
    enabled: Boolean = true,
    loading: Boolean = false,
    contentDescription: String? = null,
    highlighted: Boolean = false,
) {
    val bg = when (variant) {
        TvButtonVariant.Primary -> C.Text1
        else -> C.GlassStrong
    }
    val fg = when (variant) {
        TvButtonVariant.Primary -> C.Ink0
        else -> C.Text1
    }
    val alpha = if (enabled) 1f else 0.4f

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(D.ButtonGap),
        modifier = modifier
            .height(D.ButtonH)
            // focusRing 必须在 padding 之前：Compose 修饰符由外向内生效，
            // 挂在 padding 内侧的话焦点环只包住内容（文字），不包整个胶囊——
            // 「紫色边框宽度错误」第二次上机的真正根因就是这里。
            .focusRing(
                onClick = { if (!loading) onClick() },
                scale = 1.04f,
                shape = CircleShape,
                enabled = enabled,
                highlighted = highlighted,
                // 主按钮底色就是文字色，内环隐形，光晕必须保持 2dp
                glow = D.FocusGlowInverted,
            )
            // 底色与玻璃描边必须挂在 focusRing **之后**。
            // focusRing 的 scale 是 graphicsLayer，只缩放「它后面的绘制」：背景挂在外面时
            // 焦点态只有环和文字被放大、胶囊原地不动，宽按钮左右两端就会露出背景缝
            // （详情页「继续观看」按钮的实测现象）。挂进来之后两者一起放大，环始终贴合。
            .background(bg.copy(alpha = bg.alpha * alpha), CircleShape)
            .then(
                if (variant == TvButtonVariant.Primary) Modifier
                else Modifier.glassBorder(C.StrokeGlass, 1f, CircleShape),
            )
            .padding(horizontal = if (variant == TvButtonVariant.Icon) D.Lg else D.ButtonPadH)
            .semantics { if (contentDescription != null) this.contentDescription = contentDescription },
    ) {
        when {
            loading -> CircularProgressIndicator(
                modifier = Modifier.size(D.ButtonIcon),
                color = fg,
                strokeWidth = 1.5.dp,
            )

            icon != null -> Icon(
                painter = painterResource(icon),
                contentDescription = null,
                tint = fg.copy(alpha = alpha),
                modifier = Modifier.size(D.ButtonIcon),
            )
        }
        if (!label.isNullOrBlank()) {
            TvText(
                text = label,
                style = T.Body2.copy(fontWeight = androidx.compose.ui.text.font.FontWeight(600)),
                color = fg.copy(alpha = alpha),
                maxLines = 1,
            )
        }
    }
}
