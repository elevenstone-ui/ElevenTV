package com.eleventv.tv.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.M
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.sound.LocalUiSound

/** 导航项 */
data class NavItem(val id: String, val label: String)

/** 顶部菜单：首页 / 电影 / 剧集 / 动漫 / 综艺 / 系列 / 直播 / 搜索 / 设置（纪录片已并入剧集，移除） */
val DefaultNavItems = listOf(
    NavItem("home", "首页"),
    NavItem("movie", "电影"),
    NavItem("series", "剧集"),
    NavItem("anime", "动漫"),
    NavItem("variety", "综艺"),
    NavItem("franchise", "系列"),
    NavItem("live", "直播"),
    NavItem("search", "搜索"),
    NavItem("settings", "设置"),
)

/**
 * 顶部导航栏（高 64dp，左右 48dp）。
 *
 * 左端是品牌标志（矢量 32dp + 21.3sp 字标，比例 3:2），其后是菜单项。
 * 标志放大后菜单由 Row 自动右推，两者边缘间距不变（[D.X2l] + 内层 [D.Lg]）。
 *
 * ## 焦点视觉为什么和全应用不一样
 *
 * 其余组件统一用 [com.eleventv.tv.ui.design.focusRing]（白描边 + 品牌光晕），
 * 但顶部菜单是**文字行**：套一个圆角框会在字与字之间画出一堆互不相连的方块，
 * 视觉噪音比信息还多。这里改成「聚焦即放大」——文字放大 1.5 倍并转纯白，
 * 靠尺寸与亮度说话，栏内不再出现任何描边。
 *
 * 选中态（当前所在页面）保持白字 + 下方 2dp 薄荷短线，与焦点态正交：
 * 焦点移到别处后，用户依然知道自己在哪一屏。
 *
 * 导航栏叠在内容之上，调用方需要在它下面垫一层渐变遮罩（[com.eleventv.tv.ui.design.G.NavScrim]），
 * 否则浅色海报上的白字读不清。
 */
@Composable
fun TvNavBar(
    selectedId: String,
    onSelect: (NavItem) -> Unit,
    modifier: Modifier = Modifier,
    /**
     * 把焦点主动落到指定菜单项上（id，如 "series" / "settings"）。
     *
     * 从海报墙等页面按返回退回、或从设置页点击后焦点被带离时，用一次性意图把
     * 焦点还给「当前分类对应的顶部菜单项」，而不是默认落到组合最靠前的可聚焦
     * 元素（首页）。传入即消费：requestFocus 成功后由调用方清掉这个意图。
     */
    initialFocusId: String? = null,
    /** 焦点落到目标菜单项后回调，调用方在此清掉一次性意图，避免后续再抢焦点 */
    onFocusHandled: () -> Unit = {},
    /** 焦点是否进入/离开顶部菜单区（任一菜单项持有焦点时为 true），供路由层实现两级返回 */
    onNavFocusChanged: (Boolean) -> Unit = {},
    /**
     * 菜单项上按下方向键时的落点。
     *
     * 返回 true 表示已把焦点送到内容区，这个按键不再交给空间导航。
     * 不接管的话 Compose 会按「水平最近」落点，从「电影」按下键会跳到第 3 列。
     */
    onDownFromNav: () -> Boolean = { false },
) {
    // 每个菜单项一个独立 FocusRequester，**始终挂在该 NavTab 上**。
    // 不能用单个共享 requester 按 initialFocusId 动态挂：意图被 onFocusHandled 清成 null 时，
    // 那个 tab 的 modifier 链会从 focusRequester(...) 变回 Modifier，焦点节点随之重建、
    // 焦点又掉回内容区——表现就是「按返回没反应，还得一行行挪到菜单」。
    // 固定挂载后 modifier 链恒定，焦点请求完成后留在菜单上不动。
    val requesters = remember { DefaultNavItems.associate { it.id to FocusRequester() } }

    // 一次性意图：把焦点落到指定菜单项。requester 已恒定挂在各 tab 上，这里等一帧确保
    // 组合已 apply，再请求；失败重试（与 TvPosterGrid 同款策略）。
    LaunchedEffect(initialFocusId) {
        if (initialFocusId == null) return@LaunchedEffect
        val target = requesters[initialFocusId] ?: run {
            onFocusHandled()
            return@LaunchedEffect
        }
        repeat(4) {
            withFrameNanos { }
            if (runCatching { target.requestFocus() }.isSuccess) {
                onFocusHandled()
                return@LaunchedEffect
            }
        }
        onFocusHandled()
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(D.X2l),
        modifier = modifier
            .fillMaxWidth()
            .height(D.NavHeight)
            .padding(horizontal = D.ScreenPaddingX)
            // hasFocus：任一菜单项获得焦点即为 true；用 onFocusChanged 而非逐个 Tab 上报，
            // 路由层据此判断“焦点是否已在顶部菜单”，实现两级返回
            .onFocusChanged { onNavFocusChanged(it.hasFocus) },
    ) {
        // 字标字号（32dp → 21.3sp）与间距（32dp → 8dp）由 BrandLogo 按图形推出，
        // 这里不再传。间距不从 0.25H 脱钩：手调成 12dp 之后，下次改标志尺寸，
        // 间距就成了没人管的孤儿值。菜单也不必手动位移：
        // 这一行是 Row，品牌块变宽后菜单自然被推到右边，边缘间距保持不变。
        BrandLogo(showWordmark = true, markSize = D.LogoMark)

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(D.X2l),
            modifier = Modifier.padding(start = D.Lg),
        ) {
            DefaultNavItems.forEachIndexed { index, item ->
                NavTab(
                    item = item,
                    selected = item.id == selectedId,
                    onClick = { onSelect(item) },
                    focusModifier = Modifier.focusRequester(requesters.getValue(item.id)),
                    // 两端回绕：首项按左跳到末项、末项按右跳回首项。
                    // 菜单是一行常驻元素，没有"上一级"可退，两端滑出去只会让焦点卡住不动；
                    // 回绕成环之后，「首页 ← 设置」一步可达，少按 8 次。
                    onEdgeKey = { key ->
                        when {
                            index == 0 && key == Key.DirectionLeft -> {
                                requesters.getValue(DefaultNavItems.last().id).requestFocus()
                                true
                            }

                            index == DefaultNavItems.lastIndex && key == Key.DirectionRight -> {
                                requesters.getValue(DefaultNavItems.first().id).requestFocus()
                                true
                            }

                            // 下键固定落到内容区第一张卡，不让空间搜索按水平距离挑
                            key == Key.DirectionDown -> onDownFromNav()

                            else -> false
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun NavTab(
    item: NavItem,
    selected: Boolean,
    onClick: () -> Unit,
    focusModifier: Modifier = Modifier,
    /**
     * 边界键接管，返回 true 表示已消费。
     *
     * 用来做菜单两端回绕（首项按左 → 末项）。必须挂在 clickable 之前：onPreviewKeyEvent
     * 沿焦点链由外向内传播，挂在 clickable 之后时会被空间导航先吃掉，改不到落点。
     */
    onEdgeKey: ((Key) -> Boolean)? = null,
) {
    var focused by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    // 菜单不走 focusRing（自己管焦点与缩放），音效要单独接
    val uiSound = LocalUiSound.current

    // 缩放走 graphicsLayer：改字号会让整条导航重新测量，遥控器连按时表现为抖动
    val scale by animateFloatAsState(
        targetValue = if (focused) FOCUS_SCALE else 1f,
        animationSpec = tween(
            durationMillis = if (focused) M.FOCUS_IN else M.FOCUS_OUT,
            easing = M.Standard,
        ),
        label = "navFocusScale",
    )

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .onFocusChanged { state ->
                if (state.isFocused && !focused) uiSound?.focusMoved()
                focused = state.isFocused
            }
            .then(
                if (onEdgeKey != null) {
                    Modifier.onPreviewKeyEvent { e ->
                        e.type == KeyEventType.KeyDown && onEdgeKey(e.key)
                    }
                } else {
                    Modifier
                },
            )
            // 焦点请求器必须挂在 clickable（焦点节点）之前——与 PosterCard 等组件同款顺序。
            // 挂在 clickable 之后时，requestFocus 落不到这个可点击节点上（焦点没反应）。
            .then(focusModifier)
            // clickable 自带焦点语义，不能再叠 focusable（会产生两个焦点目标，OK 要按两次）
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = {
                    uiSound?.clicked()
                    onClick()
                },
            )
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                // 以自身中心放大：左右各溢出相同的量，间距看起来才不会偏向一边
                transformOrigin = TransformOrigin(0.5f, 0.5f)
            }
            .padding(horizontal = D.Md, vertical = D.Xs),
    ) {
        TvText(
            text = item.label,
            style = T.Nav.copy(
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            ),
            color = if (focused || selected) C.Text1 else C.Text2,
            maxLines = 1,
        )
        Box(
            modifier = Modifier
                .padding(top = 5.dp)
                .width(14.dp)
                .height(2.dp)
                .background(if (selected) C.Mint else Color.Transparent, CircleShape),
        )
    }
}

/**
 * 聚焦放大倍数。
 *
 * 1.5 倍是「一眼能看出焦点在哪」与「不挤到相邻项」的平衡点：T.Nav 是 16sp，
 * 放大后 24sp，两字标签约 48dp；相邻项间距 24dp + 两侧各 8dp 内边距，
 * 单侧最多吃掉 12dp，仍有富余。再大就要顶到邻居的字了。
 */
private const val FOCUS_SCALE = 1.5f
