package com.eleventv.tv.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.design.focusRing
import com.eleventv.tv.ui.design.glassBorder

/** 按钮变体。每屏最多一个 [Primary]。 */
enum class TvButtonVariant { Primary, Ghost, Icon }

/**
 * 按钮尺寸。
 *
 * [Regular] 是页面内的常规高度 32dp；[Large] 用于首页主视觉与全屏状态页，
 * 高度 46dp 贴近规范「最小可交互尺寸 48dp」——电视上主操作要一眼能按中，
 * 32dp 的胶囊在三米外的命中感偏弱。
 */
enum class TvButtonSize { Regular, Large }

/** 尺寸参数集中在这里，加一档新尺寸只改一处，不在每个调用点散着写 */
private data class ButtonMetrics(
    val height: Dp,
    val padH: Dp,
    val icon: Dp,
    val gap: Dp,
    val fontScale: Float,
)

private val RegularMetrics = ButtonMetrics(D.ButtonH, D.ButtonPadH, D.ButtonIcon, D.ButtonGap, 1f)
private val LargeMetrics = ButtonMetrics(46.dp, 24.dp, 16.dp, 8.dp, 1.18f)

/**
 * 主按钮 / 次按钮 / 图标按钮。
 *
 * ## 颜色
 *
 * - [TvButtonVariant.Primary]：**主色底 + 底色文字**。规范 2.1 明确主按钮用 Primary，
 *   旧版是白底黑字，与「主色用于主要操作」对不上。浅色主题下主色是墨青绿，
 *   `onPrimary` 仍是浅色（墨底白字），两套主题都不用手写第二组色。
 * - [TvButtonVariant.Ghost]：玻璃底 + 玻璃描边，用于次级操作。
 *
 * ## 状态
 *
 * 正常 / 焦点 / 按下 / 禁用全覆盖（规范 4）：焦点走统一的 [focusRing]，
 * 按下时底色换一档（主按钮主色深一档、幽灵按钮叠一层 pressed），不做弹跳。
 *
 * @param loading 加载中：图标换成 spinner，禁用点击但**保持可聚焦**——
 *   焦点在加载中被挤走，用户会以为界面卡死。
 * @param enabled false 时 40% 不透明且不可聚焦。
 * @param highlighted 外部状态直接点亮焦点环（不走 Compose 焦点）。
 *   给遥控器按键由 Activity 分发、方向键到不了 Compose 焦点系统的页面用。
 * @param focusRequester 绑定焦点请求器。**必须走参数**：外挂 `Modifier.focusRequester`
 *   与 focusRing 内部的焦点节点不在同一条链上，requestFocus 会静默失败。
 */
@Composable
fun TvButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    @DrawableRes icon: Int? = null,
    variant: TvButtonVariant = TvButtonVariant.Primary,
    size: TvButtonSize = TvButtonSize.Regular,
    enabled: Boolean = true,
    loading: Boolean = false,
    contentDescription: String? = null,
    highlighted: Boolean = false,
    focusRequester: FocusRequester? = null,
    /** 按键接管（如主视觉轮播的左右翻页）；返回 true 表示已消费 */
    onKeyDown: ((androidx.compose.ui.input.key.Key) -> Boolean)? = null,
) {
    val metrics = if (size == TvButtonSize.Large) LargeMetrics else RegularMetrics
    val alpha = if (enabled) 1f else 0.4f

    // 按下态：只换底色，不改尺寸。遥控器连按时改尺寸会让相邻控件跟着抖
    var pressed by remember { mutableStateOf(false) }

    val bg: Color
    val fg: Color
    when (variant) {
        TvButtonVariant.Primary -> {
            bg = if (pressed) C.BrandMid else C.Brand
            fg = C.Ink0
        }

        else -> {
            bg = if (pressed) C.Pressed else C.GlassStrong
            fg = C.Text1
        }
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(metrics.gap),
        modifier = modifier
            .height(metrics.height)
            // focusRing 必须在 padding 之前：Compose 修饰符由外向内生效，
            // 挂在 padding 内侧的话焦点环只包住内容（文字），不包整个胶囊。
            .focusRing(
                onClick = { if (!loading) onClick() },
                // 规范 5.2：焦点放大 1.05–1.08。按钮取 1.06，与图片卡片同一档
                scale = 1.06f,
                shape = CircleShape,
                enabled = enabled,
                highlighted = highlighted,
                // 主按钮底色与内环同属青色系，内环几乎隐形，光晕是主要焦点信号；
                // 内环改用按钮文字色（onPrimary），两套主题下都与主色底形成高对比
                glow = D.FocusGlowInverted,
                ring = if (variant == TvButtonVariant.Primary) fg else null,
                requester = focusRequester,
                onKeyDown = onKeyDown,
                onPressedChange = { if (enabled) pressed = it },
            )
            // 底色与描边必须挂在 focusRing **之后**：scale 是 graphicsLayer，
            // 只缩放它后面的绘制；挂外面时焦点态只有环和文字变大、胶囊原地不动。
            .background(bg.copy(alpha = bg.alpha * alpha), CircleShape)
            .then(
                if (variant == TvButtonVariant.Primary) Modifier
                else Modifier.glassBorder(C.StrokeGlass, 1f, CircleShape),
            )
            .padding(horizontal = if (variant == TvButtonVariant.Icon) D.Lg else metrics.padH)
            .semantics { if (contentDescription != null) this.contentDescription = contentDescription },
    ) {
        when {
            loading -> CircularProgressIndicator(
                modifier = Modifier.size(metrics.icon),
                color = fg,
                strokeWidth = 1.5.dp,
            )

            icon != null -> Icon(
                painter = painterResource(icon),
                contentDescription = null,
                tint = fg.copy(alpha = alpha),
                modifier = Modifier.size(metrics.icon),
            )
        }
        if (!label.isNullOrBlank()) {
            TvText(
                text = label,
                style = T.Label.copy(
                    fontSize = T.Label.fontSize * metrics.fontScale,
                    lineHeight = T.Label.lineHeight * metrics.fontScale,
                    fontWeight = FontWeight(650),
                ),
                color = fg.copy(alpha = alpha),
                maxLines = 1,
            )
        }
    }
}
