package com.eleventv.tv.ui.components

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.eleventv.tv.ui.design.D

/**
 * 顶部菜单一次排布的全部可变参数。
 *
 * @property fontSizeSp 菜单项字号（sp）。sp 而不是 px：渲染时仍交给 Compose 按系统字体缩放
 *   换算，测量环节也已经吃过 fontScale，两头是同一套换算。
 * @property gap 菜单项之间、以及品牌块与首项之间的间距（dp）
 * @property itemPadding 每项色块的左右内边距（dp）
 * @property scroll 是否退化成横向滚动。为 true 时前三个字段都是收缩阶梯的最后一档，
 *   调用方必须用可滚动容器渲染——宁可滚动，也不能把字裁掉。
 */
data class NavLayout(
    val fontSizeSp: Float,
    val gap: Dp,
    val itemPadding: Dp,
    val scroll: Boolean,
)

/**
 * 设计原值：字号 16sp、间距 16dp（[D.Xl]）、内边距 12dp（[D.Lg]）。
 *
 * 中文与繁中在 960dp 画布上本来就放得下，[fitNavLayout] 必须给它们原样返回这三个值——
 * 「能收就收」会把中文菜单也一起收窄，那不是自适应，是全局改版。
 *
 * **必须与 [com.eleventv.tv.ui.design.T.Nav] 的 fontSize 相等。**
 * 这里是「测量基准」，[requiredWidth] 按它线性折算实测宽度；那边是「实际渲染字号」。
 * 只改一个的话（比如把 `T.Nav` 提到 17sp 而忘了这里），文字按 17sp 量、
 * 宽度却按 16sp 折算，系统性低估约 6%——远超 4dp 安全余量，真机上直接裁字。
 * `NavFitTest` 有一条断言专门把这两个值钉在一起，改单边会立刻红。
 *
 * `internal` 而不是 `private`：测试要能直接引用它来做那条绑定断言。
 */
internal const val DESIGN_FONT_SP = 16f

/** 字号阶梯：先保 16sp，实在放不下才降。顺序即优先级，别随意排序 */
private val FONT_LADDER = listOf(16f, 15f, 14f)

/** 间距阶梯：16 → 12 → 8 → 6。先收间距——它不改变任何一项的视觉重量 */
private val GAP_LADDER = listOf(D.Xl, 12.dp, D.Md, 6.dp)

/** 内边距阶梯：12 → 10 → 8。间距收到头才动它——色块变小会削弱点击热区 */
private val PAD_LADDER = listOf(D.Lg, 10.dp, D.Md)

/**
 * 预留余量 4dp。
 *
 * 文字宽度是**测量**出来的，实际 layout 还要过一遍字形栅格化与行内间距取整，两者可能差
 * 一两像素；再加上 Row 的子项排布取整，边界上正好卡满时很容易溢出一两个 px 把最后一个字
 * 切掉。留 4dp 让「刚好放得下」变成「确实放得下」，代价只是偶尔提前一档收缩。
 */
private val FIT_SAFETY = 4.dp

private val MIN_FONT_SP = FONT_LADDER.last()
private val MIN_GAP = GAP_LADDER.last()
private val MIN_PAD = PAD_LADDER.last()

/**
 * 按实测文字宽度决定顶部菜单怎么排。
 *
 * 决策顺序（用户选定的方案，改之前先问）：
 *
 * 1. 先保 16sp 字号，收间距 16 → 12 → 8 → 6dp；
 * 2. 间距收到最小仍放不下，收每项内边距 12 → 10 → 8dp；
 * 3. 仍放不下，才降字号 16 → 15 → 14sp；
 * 4. 14sp + 最小间距/内边距还是放不下，退回横向滚动（[NavLayout.scroll] = true）。
 *
 * 顺序的道理：字号影响三米视距下的可读性，是最后才该动的东西；间距和内边距只是呼吸感。
 * 所以宁可把九项挤得紧一点，也不要一上来就缩字。
 *
 * 这是一个**纯函数**：不读 Compose 运行时、不碰组合上下文，JVM 单测可以直接调用
 * （[Density] 是 `androidx.compose.ui.unit` 的普通类，测试里 `Density(1f, 1f)` 即可）。
 *
 * @param availableWidth 菜单可用的总宽度（已扣掉屏幕左右安全边距），含品牌块
 * @param brandWidth 品牌块（标志 + 间距 + 字标）的实测宽度
 * @param itemTextWidthsPx 各菜单项**文字**宽度（px，按设计字号 [DESIGN_FONT_SP] 测得）。
 *   不含内边距——内边距由本函数决定，加进去会自我循环
 * @param density 当前密度。只用来把 px 换算成 dp；fontScale 已经在测量结果里了
 */
fun fitNavLayout(
    availableWidth: Dp,
    brandWidth: Dp,
    itemTextWidthsPx: List<Float>,
    density: Density,
): NavLayout {
    val count = itemTextWidthsPx.size
    // 没有菜单项就没什么可排的：原样返回设计值，别让调用方拿到 scroll = true 去建一个空滚动容器
    if (count == 0) return NavLayout(DESIGN_FONT_SP, D.Xl, D.Lg, scroll = false)

    val textWidths = itemTextWidthsPx.map { with(density) { it.toDp() } }
    val budget = availableWidth - brandWidth - FIT_SAFETY

    // 第 1 步：保字号，收间距
    for (gap in GAP_LADDER) {
        if (requiredWidth(textWidths, gap, D.Lg, DESIGN_FONT_SP) <= budget) {
            return NavLayout(DESIGN_FONT_SP, gap, D.Lg, scroll = false)
        }
    }
    // 第 2 步：间距已到底，收内边距（内边距阶梯的第一档就是设计值，跳过）
    for (padding in PAD_LADDER.drop(1)) {
        if (requiredWidth(textWidths, MIN_GAP, padding, DESIGN_FONT_SP) <= budget) {
            return NavLayout(DESIGN_FONT_SP, MIN_GAP, padding, scroll = false)
        }
    }
    // 第 3 步：间距与内边距都到底，才降字号（16sp 已在第 1 步试过，跳过）
    for (font in FONT_LADDER.drop(1)) {
        if (requiredWidth(textWidths, MIN_GAP, MIN_PAD, font) <= budget) {
            return NavLayout(font, MIN_GAP, MIN_PAD, scroll = false)
        }
    }
    // 第 4 步：最小档也放不下，交给调用方滚动
    return NavLayout(MIN_FONT_SP, MIN_GAP, MIN_PAD, scroll = true)
}

/**
 * 一整套菜单在给定档位下需要的宽度。
 *
 * 构成（与 `TvNavBar` 的布局一一对应，改布局要同步改这里）：
 *
 *     gap × 2            品牌块与菜单之间：外层 Row 的 spacedBy 一档 + 菜单 Row 的 start padding 一档
 *     Σ(文字宽 + 内边距 × 2)  每一项色块的宽度
 *     gap × (n - 1)      菜单项之间
 *
 * 字号对文字宽度的影响按线性折算：字距是 em 相对值、字形 advance 与字号成正比，
 * 所以 15sp 的文字宽度就是 16sp 的 15/16。
 */
private fun requiredWidth(
    textWidths: List<Dp>,
    gap: Dp,
    itemPadding: Dp,
    fontSizeSp: Float,
): Dp {
    val text = textWidths.fold(0f) { acc, w -> acc + w.value * fontSizeSp / DESIGN_FONT_SP }
    return gap * 2 + itemPadding * 2 * textWidths.size + gap * (textWidths.size - 1) + text.dp
}
