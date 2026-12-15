package com.eleventv.tv.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import com.eleventv.tv.R
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.design.focusRing

/**
 * 导航项。
 *
 * 展示名走 [labelRes] 而不是字面量：菜单名会随界面语言切换，`DefaultNavItems` 是顶层
 * val（非 composable），没法在这里调 `stringResource`，所以只存资源 id，由 [NavTab] 解析。
 */
data class NavItem(val id: String, @StringRes val labelRes: Int)

/** 顶部菜单：首页 / 电影 / 剧集 / 动漫 / 综艺 / 系列 / 直播 / 搜索 / 设置（纪录片已并入剧集，移除） */
val DefaultNavItems = listOf(
    NavItem("home", R.string.nav_home),
    NavItem("movie", R.string.nav_movie),
    NavItem("series", R.string.nav_series),
    NavItem("anime", R.string.nav_anime),
    NavItem("variety", R.string.nav_variety),
    NavItem("franchise", R.string.nav_franchise),
    NavItem("live", R.string.nav_live),
    NavItem("search", R.string.nav_search),
    NavItem("settings", R.string.nav_settings),
)

/**
 * 品牌字标文案。
 *
 * 与 [BrandWordmark] 里排的那串字必须一致——这里只是拿它去**测量**品牌块宽度。
 * 品牌名不随界面语言变，所以是字面量而不是资源。
 */
private const val NAV_WORDMARK = "ElevenTV"

/**
 * 顶部导航栏（高 64dp，左右 48dp）。
 *
 * 左端是品牌标志（矢量 32dp + 21.3sp 字标，比例 3:2），其后是菜单项。
 *
 * ## 焦点与选中视觉（2.2 定版：纯色块）
 *
 * 不用焦点环、不用下划线、也不缩放，只用一块 8dp 圆角的纯色底表达状态：
 *
 * - 选中：青绿色块 + 深色字（反色，标记「当前在这一屏」）；
 * - 未选中但聚焦：白色色块 + 深色字（按下时略暗一档）；
 * - **选中优先于聚焦**：当前页即使被聚焦也保持青绿，不会点完之后变成白的、要移开才回绿。
 *
 * 因此这里调 [focusRing] 时传 `visuals = false`：点击、焦点、音效、requester 全保留，
 * 只是不画内环和光晕，色块由组件自己画。
 *
 * ## 宽度：按实测文字宽度自适应（2.2.11）
 *
 * 960dp 画布、左右各 48dp 安全边距后剩 864dp。中文九个入口在**设计原值**下合计约 797dp
 * （品牌块 128 + 间距两档 32 + 九项 504 + 项间距 128），余量近 70dp，一直没出过问题——
 * 问题在英文：`Collections` / `TV Shows` / `Settings` 这些标签比两个汉字宽得多，设计原值下
 * 合计约 1035dp，**超出约 170dp**，「Settings」直接被推出屏幕右边，遥控器也选不到。
 *
 * 所以不再写死间距与字号，而是每次重组按**实测文字宽度**算一遍（[fitNavLayout]）：
 * 先保 16sp 收间距，再收内边距，实在不行才降字号，最小档还放不下就退化成横向滚动。
 * 中文/繁中本来就放得下，算法会原样选中设计值，视觉**一像素不变**。
 *
 * 品牌块宽度也是实测的：字标走 [rememberTextMeasurer]，标志与间距由 [D.LockRatio] 推出，
 * 三者相加正好等于 [BrandLogo] 内部 Row 的自然宽度。不写死 128dp，也不靠
 * `onSizeChanged` 事后修正——后者要多跑一轮 layout，第一帧会按 0 宽算，菜单先宽后窄地跳一下。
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

    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current

    // 菜单文案先取成字符串。用 for 循环而不是 map/forEach：`stringResource` 只能出现在
    // composable 上下文，进不了 lambda（同 Cards.kt 里 BadgeRow 的处理）。
    val labels = ArrayList<String>(DefaultNavItems.size)
    for (item in DefaultNavItems) labels.add(stringResource(item.labelRes))

    // 退化到滚动时的滚动状态。放在分支外面而不是 if 里面：分支内 remember 会随分支切换
    // 重建，滚动位置和状态节点都跟着重来，切语言时会闪一下。
    val scrollState = rememberScrollState()

    BoxWithConstraints(modifier = modifier.fillMaxWidth().height(D.NavHeight)) {
        // 画布宽度只有进到 BoxWithConstraints 才知道；扣掉左右安全边距才是菜单可用的宽度
        val navWidth = maxWidth
        // 测量放在 remember 里：滚动、焦点、按压都会引起重组，每帧重跑 18 次文字测量没必要。
        // labels 是 ArrayList，equals 按内容比，所以切语言时会失效、滚动时不会。
        val layout = remember(labels, navWidth, density, measurer) {
            fitNavLayout(
                availableWidth = navWidth - D.ScreenPaddingX * 2,
                brandWidth = brandWidth(measurer, density),
                itemTextWidthsPx = labels.map { label -> measureWidest(measurer, label) },
                density = density,
            )
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(layout.gap),
            // fillMaxSize 而不是 fillMaxWidth：BoxWithConstraints 的默认 contentAlignment 是
            // TopStart，只填宽的话这一行会贴着 64dp 栏顶，菜单文字整体上移 16dp。
            // 填满 64dp 之后，verticalAlignment 才真正把这行居中——与改动前完全一致。
            modifier = Modifier
                .fillMaxSize()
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

            // 品牌块与首项之间一共两档间距：外层 Row 的 spacedBy 一档 + 这里 start padding 一档。
            // 收间距时两档一起收，中文下（两档都是 16dp）位置与改动前完全一致。
            val menuModifier = if (layout.scroll) {
                // 退化模式：菜单区吃掉剩余宽度并横向滚动。品牌块留在原地不跟着滚——
                // 它是「这是哪个 App」的锚点，跟着滚走反而让画面看起来在晃。
                // 聚焦到视口外的项时 Compose 会自动把它滚进来（focusable 自带 bringIntoView），
                // 所以遥控器一路按到「设置」仍然看得到字。
                Modifier
                    .weight(1f)
                    .horizontalScroll(scrollState)
                    .padding(start = layout.gap)
            } else {
                Modifier.padding(start = layout.gap)
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(layout.gap),
                modifier = menuModifier,
            ) {
                DefaultNavItems.forEachIndexed { index, item ->
                    NavTab(
                        item = item,
                        selected = item.id == selectedId,
                        onClick = { onSelect(item) },
                        focusModifier = Modifier.focusRequester(requesters.getValue(item.id)),
                        layout = layout,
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
}

/**
 * 品牌块的自然宽度：标志 + 间距 + 字标。
 *
 * 与 [BrandLogo] 内部的 `Row(spacedBy(lockGap)) { Image(size = markSize); TvText }` 一一对应，
 * 所以量出来的就是它将要占的宽度——不用等 layout 回报，第一帧就能算出正确的菜单布局。
 * 改 BrandLogo 的结构（比如加图标、换对齐）时这里必须同步，否则会少算/多算一截。
 */
private fun brandWidth(measurer: TextMeasurer, density: Density): Dp {
    val wordmark = measurer.measure(
        text = AnnotatedString(NAV_WORDMARK),
        style = T.brandWordmark(D.LogoMark, density),
    )
    return D.LogoMark + D.lockGap(D.LogoMark) + with(density) { wordmark.size.width.toDp() }
}

/**
 * 量一个菜单项的文字宽度，按**更宽**的字重算。
 *
 * 选中项是 Bold、其余是 Medium，同一个标签在两种字重下宽度不同；只量 Medium 的话，
 * 选中那一刻字变宽、可能正好挤出屏幕。按两者最大值量，选中与否都在预算内。
 */
private fun measureWidest(measurer: TextMeasurer, label: String): Float {
    val text = AnnotatedString(label)
    val medium = measurer.measure(text, T.Nav.copy(fontWeight = FontWeight.Medium))
    val bold = measurer.measure(text, T.Nav.copy(fontWeight = FontWeight.Bold))
    return maxOf(medium.size.width, bold.size.width).toFloat()
}

@Composable
private fun NavTab(
    item: NavItem,
    selected: Boolean,
    onClick: () -> Unit,
    focusModifier: Modifier = Modifier,
    /** 本次排布档位：字号 / 间距 / 内边距都由它决定，见 [fitNavLayout] */
    layout: NavLayout = NavLayout(16f, D.Xl, D.Lg, scroll = false),
    /**
     * 边界键接管，返回 true 表示已消费。
     *
     * 用来做菜单两端回绕（首项按左 → 末项）。必须挂在 clickable 之前：onPreviewKeyEvent
     * 沿焦点链由外向内传播，挂在 clickable 之后时会被空间导航先吃掉，改不到落点。
     */
    onEdgeKey: ((Key) -> Boolean)? = null,
) {
    var focused by remember { mutableStateOf(false) }
    var pressed by remember { mutableStateOf(false) }

    // 与按钮同一套圆角：胶囊形（CircleShape），不是小圆角矩形。
    // 顶部菜单和下面的主按钮长得一致，视觉语言才统一。
    val blockShape = CircleShape

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            // 用 hasFocus 而不是 isFocused：真正可聚焦的是 focusRing 内部 clickable 那个**子节点**，
            // 挂在外层 Column 上的 onFocusChanged 只能看到 hasFocus=true（子树里有焦点），
            // isFocused 会一直是 false——用它的话色块永远停在「选中态」，聚焦时不变白。
            .onFocusChanged { focused = it.hasFocus }
            .then(
                if (onEdgeKey != null) {
                    Modifier.onPreviewKeyEvent { e ->
                        e.type == KeyEventType.KeyDown && onEdgeKey(e.key)
                    }
                } else {
                    Modifier
                },
            )
            // 焦点请求器必须挂在 focusRing 之前——与 PosterCard 等组件同款顺序。
            // 挂在 focusRing 之后时，requestFocus 落不到这个可点击节点上（焦点没反应）。
            .then(focusModifier)
            // 2.2 起顶部菜单**不再用统一焦点环**：没有圆圈描边、没有下划线、也不缩放，
            // 只用一块纯色底表达焦点（visuals = false 关掉 focusRing 的内环/光晕/缩放）。
            // 点击、焦点、音效仍由 focusRing 提供，别另起一套。
            .focusRing(
                onClick = onClick,
                visuals = false,
                onPressedChange = { pressed = it },
            )
            // 色块：**选中优先**——当前页永远是青绿块，不管焦点在不在它身上。
            // 之前是「聚焦优先」，点完标签焦点还留在上面，色块一直是白的，得移开才看见绿色，
            // 用户会以为没选上。现在非选中的标签聚焦才显示白块，选中项一直青绿。
            // 白块带透明度（0.85，按下 0.7）：纯白压深色底太惨白、刺眼，半透明后像一层毛玻璃。
            .background(
                when {
                    selected && pressed -> C.BrandMid
                    selected -> C.Brand
                    focused && pressed -> C.Text1.copy(alpha = 0.70f)
                    focused -> C.Text1.copy(alpha = 0.85f)
                    else -> Color.Transparent
                },
                blockShape,
            )
            .padding(horizontal = layout.itemPadding, vertical = D.Sm),
    ) {
        TvText(
            text = stringResource(item.labelRes),
            // 白块、青绿块上都用深色字（反色）；不在块上时用次要字色
            color = if (focused || selected) C.Ink0 else C.Text2,
            // 字号用 sp：系统字体缩放仍要生效，自适应只是在我们自己的阶梯里选一档，
            // 不能拿 dp 把用户的字体设置绕过去
            style = T.Nav.copy(
                fontSize = layout.fontSizeSp.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            ),
            maxLines = 1,
        )
    }
}
