package com.eleventv.tv.ui.components

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 顶部菜单自适应：先保字号收间距，再收内边距，最后才降字号，兜底横向滚动。
 *
 * ## 测试里的宽度是怎么来的
 *
 * 菜单文案宽度在 JVM 上量不出来（没有字体、没有 Robolectric），所以这里用**按字形 advance
 * 估出来的近似值**当输入。它们不是随手编的：
 *
 * - 中文/繁中每个标签两个汉字，CJK 字形 advance 正好 1em，16sp 下 = 32dp，加 0.01em 字距
 *   ≈ 32.5dp；
 * - 英文按 Roboto Medium/Bold 的 advance 逐字母累加（`Collections` ≈ 82、`TV Shows` ≈ 82、
 *   `Settings` ≈ 61 …），同样加 0.01em 字距。
 *
 * 英文九项合计 526.7dp，与设计稿在 960dp 画布上实测的 1035dp 总量（含品牌块与间距）对得上。
 * 这些数字只影响「哪一档被选中」，不影响算法本身——真机上输入换成实测值即可。
 *
 * 密度取 `Density(1f, 1f)`，于是 px 与 dp 数值相同，断言读起来就是布局尺寸。
 */
class NavFitTest {

    private val density = Density(density = 1f, fontScale = 1f)

    /** 中文/繁中：九个两字标签，每个 32.5dp */
    private val chinese = List(9) { 32.5f }

    /** 英文：Home / Movies / TV Shows / Anime / Variety / Collections / Live TV / Search / Settings */
    private val english = listOf(
        43.9f, // Home
        53.0f, // Movies
        82.1f, // TV Shows
        47.0f, // Anime
        52.3f, // Variety
        82.0f, // Collections
        54.7f, // Live TV
        50.6f, // Search
        61.1f, // Settings
    )

    /** 品牌块：32dp 标志 + 8dp 间距 + 21.3sp 字标「ElevenTV」实测约 88dp */
    private val brand = 128.dp

    /** 960dp 画布，左右各 48dp 安全边距 */
    private val canvas = 864.dp

    @Test
    fun `中文放得下时选中设计原值，视觉不变`() {
        val layout = fitNavLayout(canvas, brand, chinese, density)
        assertEquals("字号必须还是 16sp", 16f, layout.fontSizeSp, 0.001f)
        assertEquals("间距必须还是 D.Xl", D.Xl, layout.gap)
        assertEquals("内边距必须还是 D.Lg", D.Lg, layout.itemPadding)
        assertTrue("中文不该被挤成滚动", !layout.scroll)
    }

    @Test
    fun `英文在设计原值下放不下，但优先保 16sp`() {
        val layout = fitNavLayout(canvas, brand, english, density)
        assertEquals("字号优先保住 16sp，不该先降字", 16f, layout.fontSizeSp, 0.001f)
        assertEquals("间距收到最小档", 6.dp, layout.gap)
        assertEquals("内边距收到最小档", D.Md, layout.itemPadding)
        assertTrue("已经能放下，不该滚动", !layout.scroll)
    }

    @Test
    fun `先收间距，内边距与字号不动`() {
        // 1035 → 差一点点：只靠收间距就能解决
        val layout = fitNavLayout(1000.dp, brand, english, density)
        assertEquals(16f, layout.fontSizeSp, 0.001f)
        assertEquals("只收到 12dp 就够，不必到最小档", 12.dp, layout.gap)
        assertEquals("内边距不该跟着动", D.Lg, layout.itemPadding)
    }

    @Test
    fun `间距到底后才收内边距，字号仍不动`() {
        val layout = fitNavLayout(912.dp, brand, english, density)
        assertEquals(16f, layout.fontSizeSp, 0.001f)
        assertEquals(6.dp, layout.gap)
        assertEquals("收到 10dp 就够，不必到 8dp", 10.dp, layout.itemPadding)
    }

    @Test
    fun `间距与内边距都到底才降字号`() {
        val layout = fitNavLayout(850.dp, brand, english, density)
        assertEquals("16sp 下连最小间距内边距都放不下，降到 15sp", 15f, layout.fontSizeSp, 0.001f)
        assertEquals(6.dp, layout.gap)
        assertEquals(D.Md, layout.itemPadding)
        assertTrue(!layout.scroll)
    }

    @Test
    fun `最小档仍放不下时退化成横向滚动`() {
        val layout = fitNavLayout(600.dp, brand, english, density)
        assertEquals("滚动模式下停在最小字号", 14f, layout.fontSizeSp, 0.001f)
        assertEquals(6.dp, layout.gap)
        assertEquals(D.Md, layout.itemPadding)
        assertTrue("14sp + 最小档都放不下，必须滚动，不能裁字", layout.scroll)
    }

    @Test
    fun `系统字体放大后中文也会被挤到降字号`() {
        // 200% 字体缩放：同样是两个汉字，量出来的宽度翻倍（px 已经吃过 fontScale）
        val scaled = chinese.map { it * 2f }
        val big = Density(density = 1f, fontScale = 2f)
        val layout = fitNavLayout(canvas, brand, scaled, big)
        assertEquals("放大到 200% 时中文也只剩最小字号可用", 14f, layout.fontSizeSp, 0.001f)
        assertEquals(6.dp, layout.gap)
        assertEquals(D.Md, layout.itemPadding)
        assertTrue("仍然放得下，不必滚动", !layout.scroll)
    }

    @Test
    fun `设计字号常量与 T_Nav 令牌一致`() {
        // 这条把 NavFit.kt 的 DESIGN_FONT_SP 和 Tokens.kt 的 T.Nav.fontSize 绑在一起。
        //
        // 两者是折算链条的两端：measureWidest 按 T.Nav 的字号去量文字，requiredWidth 按
        // DESIGN_FONT_SP 把量到的宽度线性缩放到别的档位。只改一个（比如把 T.Nav 提到 17sp
        // 而忘了改常量），量出来的宽度是 17sp 的、折算却按 16sp，系统性低估约 6%——
        // 500dp 文字低估 31dp，远超 4dp 安全余量，真机上直接裁字，而下面那些
        // 「档位选对了」的用例一条都不会红（它们的输入宽度是写死的）。
        assertEquals(
            "NavFit.kt 的 DESIGN_FONT_SP 必须等于 T.Nav 的字号",
            DESIGN_FONT_SP,
            T.Nav.fontSize.value,
            0.001f,
        )
    }

    @Test
    fun `px 到 dp 的换算与密度无关`() {
        // 真机 density = 2.0，而本文件其余用例都是 Density(1f, 1f)：px 与 dp 数值相同，
        // `with(density) { it.toDp() }` 这条换算漏了除 density 也测不出来。
        // 这里用同样的物理尺寸、px 翻倍的输入，结果必须与 density=1 时完全一致。
        val hdpi = Density(density = 2f, fontScale = 1f)
        val doubled = chinese.map { it * 2f }
        assertEquals(
            "density=2 下的 px 输入必须换算回与 density=1 相同的 dp 结论",
            fitNavLayout(canvas, brand, chinese, density),
            fitNavLayout(canvas, brand, doubled, hdpi),
        )
        // 英文同理：两条路径必须落到同一档（这一档是 16sp / 6dp / 8dp）
        val englishDoubled = english.map { it * 2f }
        assertEquals(
            fitNavLayout(canvas, brand, english, density),
            fitNavLayout(canvas, brand, englishDoubled, hdpi),
        )
    }

    @Test
    fun `没有菜单项时返回设计值，不进入滚动模式`() {
        val layout = fitNavLayout(canvas, brand, emptyList(), density)
        assertEquals(NavLayout(16f, D.Xl, D.Lg, scroll = false), layout)
    }

    @Test
    fun `任何宽度下都不会返回放不下的非滚动布局`() {
        // 这是整个自适应的硬契约：scroll = false 就意味着「一像素不裁」。
        // 从宽到窄扫一遍，任何一档只要声明不滚动，就必须真的装得下。
        var width = 1200.dp
        while (width >= 380.dp) {
            for (texts in listOf(chinese, english)) {
                val layout = fitNavLayout(width, brand, texts, density)
                if (!layout.scroll) {
                    val need = neededWidth(texts, layout, brand)
                    assertTrue(
                        "宽度 ${width.value}dp 下选了字号 ${layout.fontSizeSp} / 间距 " +
                            "${layout.gap.value} / 内边距 ${layout.itemPadding.value}，" +
                            "实际需要 ${need.value}dp，会裁字",
                        need.value <= width.value + 0.01f,
                    )
                }
            }
            width -= 10.dp
        }
    }

    @Test
    fun `宽度越窄档位只收紧不放松`() {
        // 单调性：可用宽度减少时，字号、间距、内边距都不该变大。
        // 反过来说，不会出现「窗口窄了反而把字放大」这种抽风。
        var previous: NavLayout? = null
        var width = 1200.dp
        while (width >= 380.dp) {
            val layout = fitNavLayout(width, brand, english, density)
            previous?.let { prev ->
                assertTrue(
                    "宽度 ${width.value}dp 时字号 ${layout.fontSizeSp} 大于更宽时的 ${prev.fontSizeSp}",
                    layout.fontSizeSp <= prev.fontSizeSp + 0.001f,
                )
                assertTrue("间距不该变大", layout.gap <= prev.gap)
                assertTrue("内边距不该变大", layout.itemPadding <= prev.itemPadding)
            }
            previous = layout
            width -= 10.dp
        }
    }

    /**
     * 独立重算一遍「这套档位需要多宽」。
     *
     * 故意不复用生产代码里的私有函数：它是测试的**判据**，和被测实现共用一份公式就测不出错。
     * 公式与 `TvNavBar` 的布局对应：品牌块 + 两档间距 + 九项（文字 + 两侧内边距）+ 项间距。
     */
    private fun neededWidth(textPx: List<Float>, layout: NavLayout, brandWidth: Dp): Dp {
        val text = textPx.sumOf { px ->
            (px / density.density * layout.fontSizeSp / 16f).toDouble()
        }.toFloat().dp
        return brandWidth +
            layout.gap * 2 +
            layout.itemPadding * 2 * textPx.size +
            layout.gap * (textPx.size - 1) +
            text
    }
}
