package com.eleventv.tv.ui.design

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.eleventv.tv.ui.sound.LocalUiSound

/**
 * 统一焦点视觉：0.75dp 内描边 + 1.25dp 品牌光晕（合计 2dp）+ 可选缩放 + 可选落影。
 *
 * 全应用**只有这一种焦点视觉**，组件不得自己实现。
 *
 * ## 为什么缩放走 graphicsLayer
 *
 * 改布局尺寸会触发整行重新测量，遥控器快速移动时表现为抖动。graphicsLayer 只影响绘制。
 *
 * ## scale 会连带缩放「调用方挂在 focusRing 之后的背景」
 *
 * graphicsLayer 只作用于**它后面的绘制**，所以 `.background(...)` 必须写在
 * `.focusRing(...)` **之后**：写在前面时，焦点态只有环和文字被放大、底色原地不动，
 * 宽控件左右两端会露出背景缝（详情页「继续观看」按钮的实测现象就是它）。
 * 反过来，`drawWithContent` 里焦点环是最后画的，不会被背景盖住，所以「环在外、底在内」
 * 这个顺序对两者都成立。
 *
 * ## 为什么 clickable 与 focusable 二选一
 *
 * 两者都自带焦点节点，同时挂会生成两个焦点目标（按一次 OK 要按两次才生效）。
 * 有 onClick 时用 clickable（它已包含 focusable 语义），否则用 focusable。
 *
 * @param onClick 传 null 表示这个元素只接收焦点、不响应 OK（少用）
 * @param scale 焦点时放大倍数，1f 表示不缩放
 * @param highlighted 外部状态直接点亮焦点环，**不走 Compose 焦点**。
 *   用于按键由 Activity 分发、遥控器方向键根本到不了 Compose 焦点系统的页面
 *   （典型：播放器错误页的「重试/退出」）——焦点视觉仍由这里统一画，调用方只传个布尔。
 *   默认 false，其它走正常 Compose 焦点的路径行为不变。
 */
fun Modifier.focusRing(
    onClick: (() -> Unit)? = null,
    scale: Float = 1f,
    shape: Shape = RoundedCornerShape(D.RadiusPoster),
    enabled: Boolean = true,
    highlighted: Boolean = false,
    /**
     * 自定义按键处理，可选。返回 true 表示已消费。
     *
     * 用于「方向导航选不中这个元素、需要自己接管左右键」的场景：例如直播页的栏目标签行，
     * 靠左又矮，上下方向搜索会整行跳过它。把整行做成**一个**整宽焦点节点、自己处理
     * 左右键切换选中项，就不依赖 requestFocus / 空间搜索了。
     *
     * 必须放在 focusRing 内部（clickable 之前）：focusRing 用 composed 包裹，外部再挂
     * onPreviewKeyEvent 与内部 clickable 不在同一条焦点链上，收不到按键。
     */
    onKeyDown: ((Key) -> Boolean)? = null,
    /**
     * 绑定一个 [FocusRequester] 到本元素的焦点节点，可选。
     *
     * **必须走这个参数，不能在外面 `.then(Modifier.focusRequester(...))`**：focusRing 用
     * composed 包裹，外挂的 requester 与内部 clickable/focusable 不在同一条焦点链上，
     * 结果是 requester 从未真正绑定、`requestFocus()` 永远静默失败（表现为「按上/下不动」）。
     */
    requester: FocusRequester? = null,
    /**
     * 焦点态阴影高度（dp），0 表示不加。
     *
     * 只给**图片类卡片**用（海报、剧照、选集）。它们的内容本身很杂，光靠一圈描边
     * 在深色海报上不够醒目；加一层落影后整张卡片从背景里"浮起来"，焦点位一眼可辨。
     *
     * 用 [androidx.compose.ui.draw.shadow] 而不是自己描边叠 alpha：系统阴影是真实的
     * 高斯模糊（API 28 走 RenderNode），三层硬边描边在 3 米外看起来是一圈毛刺。
     * `clip = false` 是必须的——阴影层的裁切会把画在边界外的焦点光晕切掉。
     */
    shadow: Dp = 0.dp,
    /**
     * 光晕宽度，null 表示用全局 [D.FocusGlow]（1dp）。
     *
     * 只有**反转控件**需要覆盖成 [D.FocusGlowInverted]：它们的底色就是内环色，
     * 内环等于隐形，光晕是唯一焦点信号。普通控件不要传。
     */
    glow: Dp? = null,
    /**
     * 内环颜色，null 表示用主题的 [com.eleventv.tv.ui.design.AppPalette.focusRing]。
     *
     * 只有**底色与焦点色同族**的控件需要覆盖：主按钮是主色底，而焦点环也是主色，
     * 两者相差不到 1.2:1，环等于画在空气里。这类控件传入与它文字同色的环
     * （`onPrimary`，两套主题下都与底色高对比），焦点就一眼可见。
     */
    ring: Color? = null,
    /**
     * 按下状态回调，可选。
     *
     * 规范 4 要求所有组件支持「正常 / 焦点 / 按下 / 禁用 / 加载」。焦点视觉由这里统一画，
     * 但按下时的底色变化必须由组件自己决定（按钮压暗、卡片轻微下沉），所以只把
     * [MutableInteractionSource] 里的事件转出去，不替调用方做视觉决策。
     *
     * 事件来自内部 clickable 的 interactionSource——调用方不用再挂第二个 clickable。
     */
    onPressedChange: ((Boolean) -> Unit)? = null,
    /**
     * 是否绘制统一焦点视觉（内环 + 光晕 + 缩放）。
     *
     * 默认 true，全应用都用这套。传 false 只保留**点击、焦点、音效、requester** 这套机制，
     * 焦点视觉交给调用方自己画——顶部菜单的色块需求：不要圈、不要描边、不要缩放，
     * 只要一块纯色底。别的地方不要传 false，否则又回到「各组件自己实现焦点」的老路。
     */
    visuals: Boolean = true,
): Modifier = composed {
    var focused by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }

    // 音效入口：默认 null（播放器 / 单测 / 预览都没有），所以不必到处判断该不该静音
    val uiSound = LocalUiSound.current

    // 按下态：只转发按压事件，Release / Cancel 都算抬起——遥控器长按后移开焦点时
    // 只会收到 Cancel，漏掉它按钮会永远停在按下态
    if (onPressedChange != null) {
        LaunchedEffect(interaction) {
            interaction.interactions.collect { event ->
                when (event) {
                    is PressInteraction.Press -> onPressedChange(true)
                    is PressInteraction.Release, is PressInteraction.Cancel -> onPressedChange(false)
                    else -> Unit
                }
            }
        }
    }

    // 颜色必须在组合阶段取出来：draw 闭包里不能读 @Composable 取值器（见 C 的注释）
    val ringColor = ring ?: C.FocusRing
    val glowColor = C.FocusGlow

    // Compose 焦点点亮，或被外部 highlighted 直接点亮，二者取一；enabled 关掉时都不亮
    val showFocus = (focused || highlighted) && enabled

    val currentScale by animateFloatAsState(
        targetValue = if (showFocus) scale else 1f,
        animationSpec = tween(
            durationMillis = if (showFocus) M.FOCUS_IN else M.FOCUS_OUT,
            easing = M.Standard,
        ),
        label = "focusScale",
    )

    // 阴影随焦点淡入淡出：直接切 0↔12dp 会让整张卡片在一帧内跳一下，
    // 连按方向键时尤其明显（阴影是图层属性，突变会重建 RenderNode）
    val shadowDp by animateDpAsState(
        targetValue = if (showFocus) shadow else 0.dp,
        animationSpec = tween(
            durationMillis = if (showFocus) M.FOCUS_IN else M.FOCUS_OUT,
            easing = M.Standard,
        ),
        label = "focusShadow",
    )

    this
        // 阴影必须在最外层：它要画在内容之下、且不能被内层 graphicsLayer 的缩放带着走，
        // 否则放大 1.04 会把阴影一起撑大，看起来像卡片变厚而不是浮起
        .then(
            if (shadow > 0.dp) {
                Modifier.shadow(elevation = shadowDp, shape = shape, clip = false)
            } else {
                Modifier
            },
        )
        .onFocusChanged { state ->
            val nowFocused = enabled && state.isFocused
            // 只在「由未聚焦转为聚焦」时响。失去焦点的回调不响，否则一次移动响两声。
            // highlighted（播放器错误页那种外部点亮的）不参与 Compose 焦点，跳过。
            if (nowFocused && !focused && !highlighted) uiSound?.focusMoved()
            focused = nowFocused
        }
        .then(
            if (onKeyDown != null) {
                Modifier.onPreviewKeyEvent { e ->
                    if (e.type == KeyEventType.KeyDown) onKeyDown(e.key) else false
                }
            } else {
                Modifier
            },
        )
        .then(if (requester != null) Modifier.focusRequester(requester) else Modifier)
        .then(
            if (onClick != null) {
                Modifier.clickable(
                    interactionSource = interaction,
                    indication = null,
                    enabled = enabled,
                    onClick = {
                        uiSound?.clicked()
                        onClick()
                    },
                )
            } else {
                Modifier.focusable(enabled = enabled)
            },
        )
        .graphicsLayer {
            scaleX = currentScale
            scaleY = currentScale
        }
        .drawWithContent {
            drawContent()
            if (!visuals || !showFocus) return@drawWithContent
            drawFocusVisuals(shape, ringColor, glowColor, glow ?: D.FocusGlow)
        }
}

/**
 * 只画焦点框、不接管焦点事件的版本。
 *
 * 用于「焦点由父级管理、子级只负责显示」的场景（例如整行开关内部）。
 */
fun Modifier.focusBorder(
    focused: Boolean,
    shape: Shape = RoundedCornerShape(D.RadiusPoster),
    glow: Dp? = null,
): Modifier = composed {
    val ringColor = C.FocusRing
    val glowColor = C.FocusGlow
    drawWithContent {
        drawContent()
        if (!focused) return@drawWithContent
        drawFocusVisuals(shape, ringColor, glowColor, glow ?: D.FocusGlow)
    }
}

/**
 * 让横向列表的视口左右各外扩 [inset]，但上报给父级的宽度保持不变。
 *
 * ## 解决什么
 *
 * `LazyRow` 会裁掉视口之外的一切。第一张卡贴在视口左边缘时，焦点态的溢出部分
 * （光晕 + 放大 1.04 的半宽溢出 + 落影）全被切掉——详情页「选集」第一张卡片的左半圈
 * 环就是这么没的。而卡片位置又不能挪：它必须和上方的标题、简介左对齐。
 *
 * ## 怎么解决
 *
 * 测量时把约束放宽 `2 × inset`、放置时左移 `inset`，但 `layout()` 上报原宽度。
 * 调用方再给列表加 `contentPadding = PaddingValues(start = inset, end = inset)`：
 * 视口宽了 2×inset，卡片被 padding 推回原位，**位置一像素不变，环有地方画**。
 *
 * 只在宽度有界时生效（`Constraints.Infinity` 下算不出外扩量，直接按原样测量）。
 */
fun Modifier.focusOverflowRoom(inset: Dp): Modifier = layout { measurable, constraints ->
    val room = inset.roundToPx()
    val width = constraints.maxWidth
    if (room <= 0 || width == Constraints.Infinity) {
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    } else {
        val placeable = measurable.measure(
            constraints.copy(minWidth = width + room * 2, maxWidth = width + room * 2),
        )
        layout(width, placeable.height) { placeable.place(-room, 0) }
    }
}

/**
 * 焦点视觉的绘制规则（tokens：[D.FocusRing] 内环 + [D.FocusGlow] 品牌光晕）。
 *
 * 颜色由调用方在组合阶段传入，不在这里读 [C]：绘制 lambda 不是 @Composable 上下文。
 * 深色下内环是白、浅色下是近黑——都与「卡片底色」形成对比；
 * 反转过的控件（主按钮、选中 chip，底色就是 text1）本来就只有光晕可见，两个主题一致。
 *
 * ## 为什么不能居中描边
 *
 * `Stroke` 以轮廓线为中心向两侧各扩一半：0.5dp 环只剩 0.25dp 露在外面，
 * 1dp 光晕有 0.5dp 叠进按钮内容里——之前「紫色边框宽度错误」就是这个原因。
 * 所以内环整体内缩到边界内侧（全部可见、不啃内容），
 * 光晕整体外扩到边界外侧（全部落在按钮外，宽度才和 tokens 一致）。
 */
private fun DrawScope.drawFocusVisuals(
    shape: Shape,
    ringColor: Color,
    glowColor: Color,
    glowWidth: Dp = D.FocusGlow,
) {
    val ringPx = D.FocusRing.toPx()
    val glowPx = glowWidth.toPx()

    // 内环：轮廓内缩 ringPx，描边宽 2×ringPx → 精确覆盖内侧 [0, 0.75dp]
    if (size.width > ringPx * 2f && size.height > ringPx * 2f) {
        val inner = shape.createOutline(
            Size(size.width - ringPx * 2f, size.height - ringPx * 2f),
            layoutDirection,
            this,
        )
        translate(ringPx, ringPx) {
            drawOutline(inner, ringColor, style = Stroke(width = ringPx * 2f))
        }
    }

    // 光晕：轮廓外扩 glowPx/2，描边宽 glowPx → 精确覆盖外侧 [0, 1.25dp]
    val outer = shape.createOutline(
        Size(size.width + glowPx, size.height + glowPx),
        layoutDirection,
        this,
    )
    translate(-glowPx / 2f, -glowPx / 2f) {
        drawOutline(outer, glowColor, style = Stroke(width = glowPx))
    }
}

/**
 * 纯色描边辅助（非焦点态的分隔线、玻璃边）。与焦点环同理：整体画在边界内侧，宽度所见即所得。
 *
 * [width] 的单位是 **dp**（调用方都传 `1f`），必须先换算成 px 再参与几何计算。
 * 以前一半按 px、一半按 dp：`inset = width / 2f` 当成 px（1dp 只有 0.5px），
 * 而 `Stroke(width = width * density)` 是 dp→px，环的位置比线宽偏了 1px 左右。
 *
 * [color] 传 null 表示用当前主题的玻璃描边色——**默认参数不能直接写 `C.StrokeGlass`**：
 * 默认值在调用点求值，那里不是 @Composable 上下文。所以在 [composed] 里兜底。
 */
fun Modifier.glassBorder(
    color: Color? = null,
    width: Float = 1f,
    shape: Shape,
): Modifier = composed {
    val strokeColor = color ?: C.StrokeGlass
    drawWithContent {
        drawContent()
        val w = width * density
        if (size.width <= w || size.height <= w) return@drawWithContent
        val outline = shape.createOutline(
            Size(size.width - w, size.height - w),
            layoutDirection,
            this,
        )
        translate(w / 2f, w / 2f) {
            drawOutline(outline, strokeColor, style = Stroke(width = w))
        }
    }
}
