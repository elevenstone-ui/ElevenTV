package com.eleventv.tv.ui.design

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/**
 * 一套主题的全部颜色。
 *
 * 字段名与 [C] 的历史常量名逐一对齐（`ink0` ↔ `Ink0`），[C] 只是把取值改成读
 * [LocalPalette]——所以全项目近 300 处 `C.Ink0` 这类调用**一行都不用改**，
 * 换主题只换这里的数据。
 *
 * ## 命名是「材质名」，不是「语义名」
 *
 * `ink0/ink1/ink2/ink3` 是「由远到近的四层底色」（页底 → 卡片 → 内嵌 → 浮起），
 * `text1/2/3` 是「由强到弱的三级字色」。深色下 ink 是黑、text 是白；浅色下两者**整体反转**：
 * ink 变白、text 变近黑。看代码时别按字面理解成"墨色一定是黑的"。
 *
 * 反转是成对的，所以 `onPrimary = ink0` 这类「压在品牌色上的字」在浅色下自动变成白字
 * （品牌色同时加深了），不需要额外字段。
 */
data class AppPalette(
    /** 页面底色（最深一层） */
    val ink0: Color,
    /** 卡片 / 面板 */
    val ink1: Color,
    /** 内嵌块（输入框、次级容器） */
    val ink2: Color,
    /** 浮起块、开关轨道、可交互面 */
    val ink3: Color,

    /** 主文字 */
    val text1: Color,
    /** 次文字（说明、副标题） */
    val text2: Color,
    /** 弱文字（角标、元信息） */
    val text3: Color,

    val brand: Color,
    val brandMid: Color,
    val brand2: Color,

    val mint: Color,
    val gold: Color,
    val error: Color,

    /** 半透明层：深色下是白 alpha，浅色下是黑 alpha */
    val glass: Color,
    val glassStrong: Color,
    val strokeGlass: Color,
    val strokeHairline: Color,
    val pressed: Color,
    val selectedTint: Color,
    /** 压在图片上的遮罩，**两个主题都是黑**（海报角标、剧照压暗） */
    val scrim: Color,

    /** 品牌启动底色，两个主题都保持深紫（品牌时刻，不做浅色版） */
    val splash: Color,

    val focusRing: Color,
    val focusGlow: Color,

    /** 海报缺图时的占位色（按 id 稳定取色，避免一片死灰） */
    val placeholder: List<Color>,
)

/**
 * 深色（默认）。逐值对应 `spec/tokens.json → color`。
 *
 * 界面必须比内容暗：中性色全部压在极暗区间，只用一个品牌色与一个功能色提亮。
 */
val DarkPalette = AppPalette(
    ink0 = Color(0xFF05060A),
    ink1 = Color(0xFF0B0D14),
    ink2 = Color(0xFF12141F),
    ink3 = Color(0xFF1B1E2D),

    // 不用纯白，OLED 上过曝
    text1 = Color(0xFFF2F4FA),
    text2 = Color(0xFFA7ADC2),
    text3 = Color(0xFF6B7288),

    brand = Color(0xFF7C5CFF),
    brandMid = Color(0xFFA04AF0),
    brand2 = Color(0xFFFF4E9B),

    mint = Color(0xFF22E0C8),
    gold = Color(0xFFFFB35C),
    error = Color(0xFFFF5C7A),

    glass = Color(0x14FFFFFF),
    glassStrong = Color(0x1AFFFFFF),
    strokeGlass = Color(0x24FFFFFF),
    strokeHairline = Color(0x14FFFFFF),
    pressed = Color(0x1FFFFFFF),
    selectedTint = Color(0x2922E0C8),
    scrim = Color(0xCC000000),

    splash = Color(0xFF2B1240),

    focusRing = Color(0xFFFFFFFF),
    // 不透明度拉满、并往亮一档偏：压在暗海报上 90% 的 #7C5CFF 会被海报暗部吃掉，
    // 光晕退化成一层看不出颜色的边
    focusGlow = Color(0xFF8B6BFF),

    placeholder = listOf(
        Color(0xFF2A1B4A), Color(0xFF1B2A3F), Color(0xFF3A1B2E),
        Color(0xFF1E2C24), Color(0xFF2C2418), Color(0xFF241C36),
    ),
)

/**
 * 浅色。
 *
 * ## 为什么底色不是纯白
 *
 * 电视是自发光面板，三米视距下 `#FFFFFF` 大面积刺眼（尤其晚上关灯），
 * 页底压到 `#F6F7FB`（微冷灰白），卡片反而是纯白——靠「卡片比页底亮」来分层，
 * 正好和深色的「卡片比页底浅」异曲同工。
 *
 * ## 品牌色全部加深过一档
 *
 * 原色在白底上的对比度实测：Mint `1.67:1`、Gold `1.77:1`、Brand2 `3.08:1`，
 * 直接拿来当文字/小图标等于看不见。这里给每个功能色挑了深一档的值，
 * 全部 ≥ 4.5:1（见 `PaletteContrastTest`），深色那套不动。
 */
val LightPalette = AppPalette(
    // 上机后用户反馈「太近白」，整层再压灰一档：#F6F7FB → #EEF0F5。
    // 卡片仍是纯白，靠「卡片比页底亮」分层——灰底与纯白的差值变大，层级反而更清楚。
    ink0 = Color(0xFFEEF0F5),
    ink1 = Color(0xFFFFFFFF),
    ink2 = Color(0xFFE3E7EF),
    ink3 = Color(0xFFD6DBE6),

    text1 = Color(0xFF14161F),   // 15.5:1
    text2 = Color(0xFF515A72),   // 5.9:1
    text3 = Color(0xFF616980),   // 4.8:1（跟着底色一起压深，原 #666E85 掉到 4.4）

    brand = Color(0xFF6244E8),   // 5.2:1（原 #7C5CFF 只有 4.35）
    brandMid = Color(0xFF8A3BC9),
    brand2 = Color(0xFFC2185B),  // 5.1:1（原 #FF4E9B 只有 3.08）

    mint = Color(0xFF0A736A),    // 5.0:1（原 #22E0C8 只有 1.67；底色压灰后再深一点）
    gold = Color(0xFF96601A),    // 4.6:1（原 #FFB35C 只有 1.77）
    error = Color(0xFFC81E4A),   // 4.8:1（原 #FF5C7A 只有 2.97）

    // 白 alpha 在浅底上等于没有，整体换成黑 alpha
    glass = Color(0x0A000000),
    glassStrong = Color(0x0F000000),
    strokeGlass = Color(0x1F000000),
    strokeHairline = Color(0x12000000),
    pressed = Color(0x14000000),
    selectedTint = Color(0x240A736A),
    scrim = Color(0xCC000000),

    // 品牌启动页是「品牌时刻」，两个主题都保持深紫，冷启动不会闪白
    splash = Color(0xFF2B1240),

    // 浅底上白环消失，改用近黑环：和深色「白环压在深卡片上」是同一组关系
    focusRing = Color(0xFF14161F),
    focusGlow = Color(0xCC6244E8),

    placeholder = listOf(
        Color(0xFFDCD6F0), Color(0xFFD6E3F0), Color(0xFFF0DCE4),
        Color(0xFFDAEAE0), Color(0xFFF0E6D6), Color(0xFFE2DCF2),
    ),
)

/**
 * 当前主题的调色板。
 *
 * 用 `staticCompositionLocalOf`：换主题时整棵树全部失效（正是要的），
 * 平时读取又不用登记依赖，比 `compositionLocalOf` 便宜。
 */
val LocalPalette = staticCompositionLocalOf { DarkPalette }

/**
 * 设计令牌 · 颜色（取值入口）。
 *
 * 这里只是 [LocalPalette] 的**转发器**，字段名保持历史写法不变。
 * 之所以用 `@Composable` 取值器而不是普通常量：主题要在运行时换，
 * 常量是编译期定死的；而改成取值器后，调用方写 `C.Text1` 的姿势完全不用改。
 *
 * 代价：**只能出现在 @Composable 上下文**。绘制 lambda（`drawWithContent` 里）、
 * 函数默认参数里都不能直接读，必须在外层先取出来再闭包捕获——
 * `Focus.kt` 的三处就是这么处理的。
 */
object C {
    val Ink0: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.ink0
    val Ink1: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.ink1
    val Ink2: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.ink2
    val Ink3: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.ink3

    val Text1: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.text1
    val Text2: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.text2
    val Text3: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.text3

    val Brand: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.brand
    val BrandMid: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.brandMid
    val Brand2: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.brand2

    val Mint: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.mint
    val Gold: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.gold
    val Error: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.error

    val Glass: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.glass
    val GlassStrong: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.glassStrong
    val StrokeGlass: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.strokeGlass
    val StrokeHairline: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.strokeHairline
    val Pressed: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.pressed
    val SelectedTint: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.selectedTint
    val Scrim: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.scrim

    val Splash: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.splash

    val FocusRing: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.focusRing
    val FocusGlow: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.focusGlow

    /** 海报缺图时的占位色（按 id 稳定取色，避免一片死灰） */
    @Composable
    @ReadOnlyComposable
    fun placeholder(seed: String): Color {
        val palette = LocalPalette.current.placeholder
        return palette[(seed.hashCode() and 0x7FFFFFFF) % palette.size]
    }
}

/**
 * 压在图片/视频上的前景色，**不跟主题走**。
 *
 * 海报角标（4K / 动漫 / HDR）、评分星、播放标记、集号徽章都画在图片上。
 * 图片本身永远是暗的（海报、剧照、黑遮罩），浅色主题下如果这里跟着变成近黑色，
 * 角标会整片糊掉——所以这一层固定用「深色主题那一套亮色」，两个主题一个值。
 *
 * 和 [AppPalette.scrim] 是一对：遮罩恒黑，压在遮罩上的字恒亮。
 */
object Media {
    /** 主要前景：白色系 */
    val Fg = Color(0xFFF2F4FA)
    /** 次要前景：灰白色系（暗底角标） */
    val FgDim = Color(0xFFA7ADC2)
    /** 强调：亮薄荷（已看标记、进度） */
    val Mint = Color(0xFF22E0C8)
    /** 强调：亮金（评分星、杜比标识） */
    val Gold = Color(0xFFFFB35C)
}

/** 间距 / 尺寸 / 圆角，对应 `tokens.json → spacing / radius / component`。 */
object D {
    val Xs = 4.dp
    val Sm = 6.dp
    val Md = 8.dp
    val Lg = 12.dp
    val Xl = 16.dp
    val X2l = 24.dp
    val X3l = 32.dp
    val Safe = 48.dp

    val ScreenPaddingX = 48.dp
    val ScreenPaddingY = 27.dp
    val NavHeight = 64.dp
    val RowGap = 13.dp
    val RowSpacing = 24.dp
    const val CardPeekRatio = 0.30f

    val RadiusPoster = 8.dp
    val RadiusWide = 7.dp
    val RadiusEpisode = 6.dp
    val RadiusField = 8.dp
    val RadiusBadge = 4.dp
    val RadiusTag = 3.dp

    val PosterW = 120.dp
    val PosterH = 180.dp
    val WideW = 190.dp
    val WideH = 107.dp

    /**
     * 海报与卡片标题之间的间距。
     *
     * 标题从海报里搬到了海报下方（压在图上时和剧照细节糊在一起，三米外完全读不出剧名），
     * 焦点放大是纯绘制缩放，会向下多吃约 3.6dp，所以这里要留出比视觉间距更大的余量。
     */
    val CardTextGap = 8.dp

    /** 详情页选集卡：16:9 剧照，横向排布 */
    val EpisodeW = 208.dp
    val EpisodeH = 117.dp

    /**
     * 详情页演员卡：圆形头像 + 两行文字。
     *
     * 头像 76dp 是「三米外能看清一张脸」的下限；再小就只剩色块，
     * 认人这件事必须靠脸，不能靠名字。
     */
    val CastAvatar = 76.dp
    val CastW = 84.dp

    val ButtonH = 32.dp
    val ButtonPadH = 17.dp
    val ButtonIcon = 11.dp
    val ButtonGap = 6.dp

    val ChipH = 23.dp
    val ChipPadH = 12.dp

    val ProgressTrack = 4.dp
    val ProgressKnob = 13.dp

    /**
     * 卡片观看进度条高 4dp。
     *
     * 2.5 → 3 → 4dp 走了三步：条压在剧照上时，无论怎么调色都是「和画面抢注意力」，
     * 画面本身又暗又杂，细条读不出来。2.1.81 起这条移到**图片下方**、压在纯色底上，
     * 高度才真正有意义（见 `CardProgressBar`）。
     */
    val CardBar = 4.dp

    /**
     * 图片底边到进度条的空隙 6dp。
     *
     * 进度条是图片的**同级兄弟节点**，绘制顺序在图片之后——贴紧了就会盖掉图片底部
     * 那一圈焦点视觉。要盖住的有两样东西，加起来才是这个值：
     *
     * 1. 焦点光晕外扩 [FocusGlow] = 1dp；
     * 2. 焦点态卡片放大 1.04 倍，海报 180dp 的下沿再溢出 3.6dp（宽卡 2.1、选集 2.3），
     *    取三者最大值。
     *
     * 1 + 3.6 = 4.6，向上取整到 6dp（留 1.4dp 余量，光晕再调粗也不会立刻遮环）。
     * 聚焦时放大后的图片正好"长"到间隙里，不聚焦时是一道干净的空隙——
     * 两种状态都不重叠。
     */
    val CardBarGap = 6.dp

    val SwitchTrackW = 24.dp
    val SwitchTrackH = 13.dp
    val SwitchKnob = 10.dp

    val KeySize = 33.dp
    val KeyGap = 5.dp

    /**
     * 焦点环：内环 0.5dp + 外光晕 1dp。
     *
     * 尺寸走了几轮：2 / 2.5dp「压在深色海报上看不清」→ 2.5 / 3.5dp「不精致」
     * → 1.5 / 2dp → 0.5 / 2dp → 现在 **0.5 / 1dp**。
     *
     * 0.5dp 在高密度屏上只有 1px 上下，靠抗锯齿呈现为一条细而锐的边——这是刻意要的：
     * 选中与否由卡片落影（[FocusShadow]）和放大已经说清楚，环只剩「勾轮廓」这一个职责。
     * 光晕收到 1dp（2px）后只是白环外的一圈衬底，不再抢成「一圈紫色」，白环才露得出来。
     * 深色白环、浅色近黑环共用这一常量，两套主题自动一致。
     */
    val FocusRing = 0.5.dp
    val FocusGlow = 1.dp

    /**
     * 反转控件用的光晕宽度 2dp。
     *
     * 指「底色就是 [com.eleventv.tv.ui.design.AppPalette.text1]」的控件——主按钮、选中的筛选
     * chip、播放器控制条上的选中项。它们的底色与内环同色（深色下都是白），**内环根本看不见**，
     * 光晕是唯一的焦点信号，因此不能跟着 [FocusGlow] 收到 1dp，否则一聚焦只多出 2px 紫边。
     * 通过 `focusRing(glow = D.FocusGlowInverted)` 逐处指定，不影响其它控件。
     */
    val FocusGlowInverted = 2.dp

    /**
     * 横向列表给焦点视觉让出的余量 8dp。
     *
     * LazyRow 会把自己的视口裁得干干净净，第一张卡贴在视口左边缘时，焦点态的外溢部分
     * （1dp 光晕 + 放大 1.04 带来的半宽溢出 + 落影）全部被切掉——详情页「选集」第一张
     * 卡片的左半圈环就是这么没的。
     *
     * 解法是视口左右各外扩这么多（[com.eleventv.tv.ui.design.focusOverflowRoom]），
     * 再用等量的 contentPadding 把卡片推回原位：**位置一像素不变，环有地方画**。
     * 取值依据：208dp 宽的选集卡放大 4% 后单侧溢出 4.16dp，加 1dp 光晕约 5.2dp，
     * 8dp 还给落影留了点余地（阴影本身比环更外扩，切一点看不出，切到环就很明显）。
     */
    val FocusOverflowRoom = 8.dp

    /**
     * 焦点落影高度 14dp。
     *
     * 只给图片类卡片（海报 / 剧照 / 选集）用。浅色主题下白卡压在灰底上，这层灰影
     * 让卡片真的「浮」起来；深色主题下几乎看不见，但也不会脏——深浅两套都不用改值。
     */
    val FocusShadow = 14.dp

    /**
     * 导航栏标志 32dp。
     *
     * 字标字号不在这里定，由 [T.brandWordmark] 按 [LockRatio] 推出（32dp → 21.3sp）。
     * 标志与字标必须成对改，否则左上角会变成「一个大图标 + 一行小字」。
     */
    val LogoMark = 32.dp
    val LogoMarkLarge = 40.dp
    val LogoMarkAbout = 28.dp

    /** 启动页标志：三米外一眼能认出，又不至于顶到画面边缘 */
    val LogoMarkSplash = 96.dp

    /**
     * 品牌组合法则（与设计稿 `ElevenTV-UI.html` 的 `--lock-ratio` / `--lock-gap` 同源）。
     *
     *     · 字标字号 = 图形高度 ÷ [LockRatio]   → 图形 H : 字号 = 3 : 2
     *     · 间距     = 图形高度 × [LockGapRatio]
     *
     * 图形是带圆角的实心块，同高度下视觉重量远大于字母：
     * 比例小于 1.4 时字标压图形（旧封面 1.27），大于 1.6 时字标沦为图形的注脚
     * （旧规范面板 1.68 / 旧横幅 1.69 / 旧 App 1.33 与 1.62 各说各话）。
     * 1.5 让 cap-height 正好占图形高度的一半，三米视距下最稳。
     *
     * **改比例只改这一个常量**，其余四处（导航栏 / 空态 / 引导页 / 启动页）自动跟随。
     */
    const val LockRatio = 1.5f

    /** 间距占比。标志多大，间距就多宽——不要再写死 8dp / 12dp */
    const val LockGapRatio = 0.25f

    /** 按法则推出的间距 */
    fun lockGap(mark: Dp): Dp = mark * LockGapRatio

    /** 启动页标志背后的光晕直径（约标志的 3.6 倍，渐变自带软边） */
    val LogoGlow = 360.dp

    // 原 WordmarkOffset（字标纵向偏移 108dp）已删除：字标现在与标志同行水平排列，
    // 标志先居中、随后左滑让位，不再需要把字标往下推。
}

/**
 * 字阶，对应 `tokens.json → typography.ramp` 的 `spDevice`（已按 A9F 上采样 ×1.2）。
 *
 * 字号一律用 spDevice：A9F 的 UI 在 1080p 合成再放大 2 倍，
 * 忠实换算的 10.5–11sp 在三米外会发虚。
 */
object T {
    private val family = FontFamily.SansSerif

    private fun style(
        size: Float,
        weight: Int,
        lineHeight: Float,
        tracking: Float,
    ) = TextStyle(
        fontFamily = family,
        fontSize = size.sp,
        fontWeight = FontWeight(weight),
        lineHeight = lineHeight.sp,
        letterSpacing = tracking.em,
        lineHeightStyle = LineHeightStyle(
            alignment = LineHeightStyle.Alignment.Center,
            trim = LineHeightStyle.Trim.None,
        ),
    )

    val Display = style(49f, 750, 50f, -0.035f)
    val Headline = style(41f, 750, 43f, -0.030f)
    val Title1 = style(17f, 650, 20f, 0.01f)
    val Title2 = style(14f, 700, 18f, 0.01f)

    /**
     * 顶部导航项。
     *
     * 比正文大、比 Title1 小：导航是常驻元素，太大会挤压内容区，
     * 太小在 3 米距离上又认不得字。16sp 是上机反馈后的调整值。
     */
    val Nav = style(16f, 700, 20f, 0.01f)

    /**
     * 顶部品牌字标，按图形高度推导（见 [D.LockRatio]）。
     *
     * 不是常规字阶，也不该被当成标题用：它是「标志 + 品牌名」这一组的另一半，
     * 尺寸由标志决定——32dp 标志 → 21.3sp，96dp 标志 → 64sp。
     *
     * 用 [Density.toSp] 而不是直接 `.sp`：系统字体缩放变化时，字标仍与图形等高，
     * 不会出现「图标不动、字越调越大」把组合撑散的情况。
     *
     * @param markSize 配套图形的边长（dp）
     */
    fun brandWordmark(markSize: Dp, density: Density): TextStyle {
        val size = with(density) { (markSize.toPx() / D.LockRatio).toSp() }
        return style(
            size = size.value,
            weight = 750,
            lineHeight = size.value * BRAND_LINE,
            tracking = -0.005f,
        )
    }

    /** 品牌字标的行高倍数。比正文紧：字标只有一行，行高只是给字母留呼吸 */
    private const val BRAND_LINE = 1.25f

    val Body1 = style(13f, 400, 22f, 0.01f)
    val Body2 = style(12.5f, 400, 20f, 0.01f)
    val Label = style(11f, 600, 13f, 0.04f)
    val Caption = style(10f, 400, 14f, 0.06f)
    val Micro = style(7f, 700, 9f, 0.08f)

    /**
     * 海报角标（`4K` `HDR10` `杜比视界`）。
     *
     * 比 [Micro] 大一号：7sp 在 120dp 的窄海报上确实排得下，但三米外认不出「杜比视界」
     * 这四个字，角标就失去意义了。再大又会撞上右上角的评分，8.5sp 是两者的平衡点。
     */
    val Badge = style(8.5f, 700, 11f, 0.06f)
}

/**
 * 渐变与遮罩，对应 `spec/tokens.json → color.gradient / scrim`。
 *
 * 全是 `@Composable` 取值器：Brush 里包的是具体色值，常量形式会把深色值固化下来，
 * 换主题时不会跟着变。
 */
object G {
    /** 品牌渐变：**只用于 Logo 与焦点光晕**，不做大面积背景 */
    val Brand: Brush @Composable @ReadOnlyComposable
        get() = Brush.linearGradient(listOf(C.Brand, C.BrandMid, C.Brand2))

    /** 播放进度已播段 */
    val Progress: Brush @Composable @ReadOnlyComposable
        get() = Brush.horizontalGradient(listOf(C.Brand, C.Mint))

    /** 首页 Hero 左侧遮罩 */
    val EdgeLeft: Brush @Composable @ReadOnlyComposable
        get() = Brush.horizontalGradient(
            colorStops = arrayOf(
                0f to C.Ink0,
                0.26f to C.Ink0.copy(alpha = 0.94f),
                0.48f to C.Ink0.copy(alpha = 0.55f),
                0.72f to Color.Transparent,
            ),
        )

    /** Hero 底部遮罩 */
    val EdgeBottom: Brush @Composable @ReadOnlyComposable
        get() = Brush.verticalGradient(
            colorStops = arrayOf(
                0f to C.Ink0,
                0.22f to C.Ink0.copy(alpha = 0.35f),
                0.46f to Color.Transparent,
            ),
        )

    /**
     * OSD 顶部 / 底部遮罩。
     *
     * **固定黑，不跟主题**：压在全屏视频上，浅色会把画面糊成一片灰。
     * 播放器本身也固定深色。
     */
    val OsdTop: Brush @Composable @ReadOnlyComposable
        get() = Brush.verticalGradient(
            colorStops = arrayOf(0f to Color.Black.copy(alpha = 0.82f), 1f to Color.Transparent),
        )
    val OsdBottom: Brush @Composable @ReadOnlyComposable
        get() = Brush.verticalGradient(
            colorStops = arrayOf(
                0f to Color.Black.copy(alpha = 0.92f),
                0.55f to Color.Black.copy(alpha = 0.50f),
                1f to Color.Transparent,
            ),
        )

    /**
     * 导航栏顶部遮罩。
     *
     * 用 [C.Ink0] 而不是黑：深色下两者几乎一致，浅色下必须变成白雾，
     * 否则浅色首页顶部会糊一条黑边。
     */
    val NavScrim: Brush @Composable @ReadOnlyComposable
        get() = Brush.verticalGradient(
            colorStops = arrayOf(
                0f to C.Ink0.copy(alpha = 0.60f),
                1f to Color.Transparent,
            ),
        )
}

/** 动效，对应 `tokens.json → motion`。 */
object M {
    val Standard: Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    val Decelerate: Easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)

    const val FOCUS_IN = 150
    const val FOCUS_OUT = 120
    const val ROW_SCROLL = 250
    const val PAGE_ENTER = 300
    const val OSD_IN = 200
    const val OSD_OUT = 300
    const val DIALOG_IN = 220
    const val TOAST_IN = 180
    const val SKELETON = 1200

    /** OSD 无操作自动隐藏 */
    const val OSD_AUTO_HIDE = 4000L

    /** 按键提示条显示时长（OLED 防烧屏，硬性要求） */
    const val KEY_HINT = 5000L

    /**
     * 启动动画的固定时长，**从首帧上屏算起**。
     *
     * 上一版按「点图标后的 2 秒」倒推（`2 秒 - 首帧耗时`），结果同一份节奏有两种观感：
     * 机器快时首帧只花 200ms，动画被拉到 1.8 秒；机器慢时又撞到 1.4 秒下限。
     * 而"首帧之前"那段是系统启动窗口（静态 LOGO），时长由设备冷启动决定，
     * 应用这边既控制不了、也不该拿它去调动画。
     *
     * 现在固定 1 秒：位移在进度 0.06 就起步（约 60ms），8 个字母间隔 72ms 依次长出，
     * 约 730ms 时整组落位。比上一版短 400ms，且不再有开头那段"LOGO 干等着"。
     */
    const val SPLASH_ANIM = 1000L

    /**
     * 启动页绝对上限，**只对「配置读不出来」生效**。
     *
     * 读配置卡死（Keystore 异常、文件损坏）会让 `ready` 永不为真，
     * 停在 LOGO 上连设置页都进不去，是最糟的失败形态，到点一律放行。
     *
     * 它不负责卡动画时长：动画现在按帧推进，慢设备上会被抻长（见 `SplashMotion.step`），
     * 再用一个秒数把两边一起兜住，会把没播完的动画直接切掉——那正是要修的毛病。
     * 这里只做最后一道硬闸：动画循环超过它一律收尾，绝不把 LOGO 挂在屏幕上等。
     */
    const val SPLASH_CEILING = 3500L
}
