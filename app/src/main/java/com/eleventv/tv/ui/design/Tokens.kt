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
 * 深色（默认，Cinema 2.2 主视觉）。
 *
 * 与《ElevenTV-Cinema-2.2-UI规范》2.2 的 13 个颜色令牌逐一对应：
 *
 * | 规范令牌 | 这里的字段 | 色值 |
 * |---|---|---|
 * | Background | ink0 | #080D15 |
 * | Surface | ink1 | #111B28 |
 * | Surface Elevated | ink3 | #192635 |
 * | Primary | brand | #62D7D0 |
 * | Primary Pressed | brandMid | #45BDB6 |
 * | Text Primary | text1 | #F4F6FB |
 * | Text Secondary | text2 | #A9B5C4 |
 * | Text Muted | text3 | #7F91A3 |
 * | Border | strokeGlass | #2A3948 |
 * | Focus | focusRing | #73E5DC |
 * | Success | mint | #62D7A5 |
 * | Warning | gold | #E9B66A |
 * | Error | error | #E47777 |
 *
 * ink2（内嵌层）规范没给独立取值，取 Background 与 Surface 之间的一档，
 * 用来区分输入框、次级容器与卡片——三层底色的层级关系与旧版一致。
 *
 * 主色只用于焦点、主按钮、进度条、在线状态这些「小面积强调」，
 * 不铺满页面：影院氛围靠深底与内容本身，不靠大面积高饱和色。
 */
val DarkPalette = AppPalette(
    ink0 = Color(0xFF080D15),
    ink1 = Color(0xFF111B28),
    ink2 = Color(0xFF0D1622),
    ink3 = Color(0xFF192635),

    text1 = Color(0xFFF4F6FB),
    text2 = Color(0xFFA9B5C4),
    text3 = Color(0xFF7F91A3),

    brand = Color(0xFF62D7D0),
    brandMid = Color(0xFF45BDB6),
    brand2 = Color(0xFF73E5DC),

    mint = Color(0xFF62D7A5),
    gold = Color(0xFFE9B66A),
    error = Color(0xFFE47777),

    glass = Color(0x14FFFFFF),
    glassStrong = Color(0x1AFFFFFF),
    // Border 令牌：比旧的 8% 白实一档，卡片边缘在暗底上更清楚
    strokeGlass = Color(0xFF2A3948),
    strokeHairline = Color(0x1EFFFFFF),
    pressed = Color(0x1FFFFFFF),
    selectedTint = Color(0x2962D7D0),
    scrim = Color(0xCC000000),

    // 启动底色：深青墨，与青绿标志形成明度差；两个主题共用（品牌时刻不做浅色版）
    splash = Color(0xFF06222A),

    // 规范里 Focus 是一个颜色令牌：内环用它，外圈用主色做衬底
    focusRing = Color(0xFF73E5DC),
    focusGlow = Color(0xFF62D7D0),

    placeholder = listOf(
        Color(0xFF12222E), Color(0xFF132B36), Color(0xFF1A2833),
        Color(0xFF12302C), Color(0xFF2A2620), Color(0xFF1B2140),
    ),
)

/**
 * 浅色。
 *
 * ## 为什么底色不是纯白
 *
 * 电视是自发光面板，三米视距下 `#FFFFFF` 大面积刺眼（尤其晚上关灯），
 * 页底压到 `#EEF0F5`（微冷灰白），卡片反而是纯白——靠「卡片比页底亮」来分层，
 * 正好和深色的「卡片比页底浅」异曲同工。
 *
 * ## 品牌色换成深青绿
 *
 * 规范给的 Primary `#62D7D0` 在白底上只有 1.7:1，直接当文字等于看不见。
 * 浅色主题沿用同一色相、把明度压到能过 AA 的一档（实测见 [PaletteContrastTest]），
 * 功能色同理——关系不变，只是把「亮青绿」换成「墨青绿」。
 */
val LightPalette = AppPalette(
    ink0 = Color(0xFFEEF0F5),
    ink1 = Color(0xFFFFFFFF),
    ink2 = Color(0xFFE3E7EE),
    ink3 = Color(0xFFD6DCE6),

    text1 = Color(0xFF131A24),   // 15.3:1
    text2 = Color(0xFF4A5768),   // 6.5:1
    text3 = Color(0xFF5E6B7C),   // 4.8:1

    brand = Color(0xFF0E6F6A),   // 5.3:1（规范 #62D7D0 只有 1.7:1）
    brandMid = Color(0xFF0A5A56),
    brand2 = Color(0xFF166E68),  // 5.3:1

    mint = Color(0xFF12734F),    // 5.1:1
    gold = Color(0xFF8A5A12),    // 5.2:1
    error = Color(0xFFB3364A),   // 5.2:1

    glass = Color(0x0A000000),
    glassStrong = Color(0x0F000000),
    // Border 令牌的浅色版：白底上直接画 #2A3948 太重，收到 12% 黑
    strokeGlass = Color(0x1F000000),
    strokeHairline = Color(0x12000000),
    pressed = Color(0x14000000),
    selectedTint = Color(0x240E6F6A),
    scrim = Color(0xCC000000),

    // 启动页是「品牌时刻」，两个主题都保持深青墨，冷启动不会闪白
    splash = Color(0xFF06222A),

    // 浅底上亮青绿环消失，改用墨青绿环：和深色「亮环压在暗卡片上」是同一组关系
    focusRing = Color(0xFF0E6F6A),
    focusGlow = Color(0xCC0E6F6A),

    placeholder = listOf(
        Color(0xFFD7E4E8), Color(0xFFD5E0EC), Color(0xFFE7DDE4),
        Color(0xFFD8E8E0), Color(0xFFEFE6D6), Color(0xFFDDE2F0),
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
 * 当前是否深色主题。由 [ElevenTheme] 提供。
 *
 * 主视觉的遮罩与文字要按深浅色切换两套：深色下深遮罩 + 亮字（影院感），
 * 浅色下白遮罩 + 深字（浅色感）。Composable 拿不到 ElevenTheme 的入参，
 * 所以用一个 CompositionLocal 传下去。
 */
val LocalDarkTheme = staticCompositionLocalOf { true }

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
    val Fg = Color(0xFFF4F6FB)
    /** 次要前景：灰白色系（暗底角标） */
    val FgDim = Color(0xFFA9B5C4)
    /** 强调：规范 Success #62D7A5（已看标记、进度） */
    val Mint = Color(0xFF62D7A5)
    /** 强调：规范 Warning #E9B66A（偏警告语义；评分/技术角标不再用它） */
    val Gold = Color(0xFFE9B66A)
    /**
     * 主色（规范 Primary #62D7D0）的**恒亮版**。
     *
     * 压在剧照上的角标不能用主题色 [C.Brand]：浅色主题把主色压到 #0E6F6A，
     * 落在暗底角标上等于看不见。图片上的着色统一走 Media 这套恒亮前景。
     */
    val Brand = Color(0xFF62D7D0)
    /** 主色实心块上的字色：青绿很亮，配深墨才够对比（不是白色） */
    val Ink = Color(0xFF08111A)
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

    /** 普通卡片圆角：规范 8–12dp */
    val RadiusPoster = 10.dp
    val RadiusWide = 10.dp
    val RadiusEpisode = 8.dp
    val RadiusField = 10.dp
    val RadiusBadge = 4.dp
    val RadiusTag = 3.dp

    /** 大型容器圆角：规范 12–16dp（首页主视觉、弹窗、悬浮面板） */
    val RadiusHero = 16.dp

    val PosterW = 120.dp
    val PosterH = 180.dp
    val WideW = 190.dp
    val WideH = 107.dp

    /**
     * 首页主视觉高度 360dp（原 288，2.2 定版 +72）。
     *
     * 1080p 电视的 Compose 画布是 960×540dp（density 2.0），扣掉 64dp 导航还剩 476dp。
     * 360 占约七成五，是「影院感」与「下面还能看到一行」之间的取舍：继续观看已经升格成
     * 主视觉本体，页面第一屏只需要主视觉把「上次看到哪」讲清楚，底部露出最近添加一点即可。
     */
    val HeroHeight = 360.dp

    /**
     * 主视觉文案栏宽度上限 600dp。
     *
     * 简介不限宽时会横穿整屏、压到右侧背景人物的脸上；600dp 在 960dp 画布上留出
     * 约三分之一的画面给图，文字也不会排成一条细长难读的线。
     */
    val HeroTextWidth = 600.dp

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
     * 图片底边到进度条的空隙 7dp。
     *
     * 进度条是图片的**同级兄弟节点**，绘制顺序在图片之后——贴紧了就会盖掉图片底部
     * 那一圈焦点视觉。要盖住的有两样东西，加起来才是这个值：
     *
     * 1. 焦点光晕外扩 [FocusGlow] = 1.25dp；
     * 2. 焦点态卡片放大 1.06 倍，海报 180dp 的下沿再溢出 5.4dp（宽卡 3.2、选集 3.5），
     *    取三者最大值。
     *
     * 1.25 + 5.4 = 6.65，向上取整到 7dp。
     */
    val CardBarGap = 7.dp

    val SwitchTrackW = 24.dp
    val SwitchTrackH = 13.dp
    val SwitchKnob = 10.dp

    val KeySize = 33.dp
    val KeyGap = 5.dp

    /**
     * 焦点环：内环 0.75dp + 外光晕 1.25dp，视觉总宽 2dp（规范 5.2「2dp 左右视觉描边」）。
     *
     * 旧版是 0.5 / 1dp（合计 1.5dp）——2.1 系列一路收细的结果，压在 3 米视距上偏弱。
     * 2.2 把总宽提到 2dp，同时保持「内环比光晕细」的老关系（[FocusGeometryTest] 钉着）：
     * 内环勾轮廓，光晕衬底，两层加起来才是 2dp，而不是一圈 2dp 的胶带。
     *
     * 0.75dp 在 density 2.0 上是 1.5px，靠抗锯齿呈现为一条细锐的边，不会糊成色块。
     */
    val FocusRing = 0.75.dp
    val FocusGlow = 1.25.dp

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
     * 横向列表给焦点视觉让出的余量 9dp。
     *
     * LazyRow 会把自己的视口裁得干干净净，第一张卡贴在视口左边缘时，焦点态的外溢部分
     * （1.25dp 光晕 + 放大 1.06 带来的半宽溢出 + 落影）全部被切掉。
     *
     * 解法是视口左右各外扩这么多（[com.eleventv.tv.ui.design.focusOverflowRoom]），
     * 再用等量的 contentPadding 把卡片推回原位：**位置一像素不变，环有地方画**。
     * 取值依据：208dp 宽的选集卡放大 6% 后单侧溢出 6.24dp，加 1.25dp 光晕约 7.5dp，
     * 9dp 还给落影留了余地。
     */
    val FocusOverflowRoom = 9.dp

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
 * 字阶，对齐《Cinema 2.2》2.3 的六档，并按 A9F 的实际上采样做过换算。
 *
 * | 规范 | 字号区间 | 这里的令牌 |
 * |---|---|---|
 * | 首页主标题 | 34–42sp | [HeroTitle] 36sp |
 * | 页面标题 | 28–34sp | [PageTitle] 30sp |
 * | 区域标题 | 20–24sp | [SectionTitle] 22sp |
 * | 卡片标题 | 16–18sp | [CardTitle] 16sp |
 * | 正文 | 14–16sp | [Body] 14sp / [Body2] 13sp |
 * | 辅助信息 | 12–14sp | [Meta] 12sp |
 * | 小标签 | 11–12sp | [Label] 12sp |
 *
 * 旧版区域标题 17sp、卡片标题 14sp，比规范低一档；这次整体上调，下限取规范区间底部，
 * 避免一屏信息量骤减。T.Title1 / T.Title2 / T.Body1 / T.Caption 保留为别名，
 * 全项目几百处调用不用改，语义却统一到同一套字号。
 *
 * 海报角标（[Badge]）不在这条主链上：它画在 120dp 宽的海报里，
 * 跟着涨会挤掉画面，仍然是 8.5sp 的专用档。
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

    /** 启动页大字标之外最大的字：首页主视觉标题 */
    val HeroTitle = style(36f, 750, 43f, -0.02f)

    /** 页面标题（空态、错误态主标题，以及分类 / 搜索 / 系列这类整页的页名） */
    val PageTitle = style(30f, 700, 38f, -0.02f)

    /** 区域标题（「继续观看」「最近添加」与详情页小标题） */
    val SectionTitle = style(22f, 700, 28f, 0f)

    /** 卡片标题（海报下方、横版卡下方） */
    val CardTitle = style(16f, 650, 22f, 0.01f)

    val Display = style(49f, 750, 50f, -0.035f)
    val Headline = style(41f, 750, 43f, -0.030f)

    /** 旧名别名：区域标题 */
    val Title1 = SectionTitle

    /** 旧名别名：卡片标题 */
    val Title2 = CardTitle

    /**
     * 顶部导航项。
     *
     * 比正文大、比区域标题小：导航是常驻元素，太大会挤压内容区，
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

    /** 正文（简介、说明文字） */
    val Body = style(14f, 400, 22f, 0.01f)

    /** 旧名别名：正文 */
    val Body1 = Body

    /** 次级正文：卡片副信息、设置项说明 */
    val Body2 = style(13f, 400, 20f, 0.01f)

    /** 小标签 / 按钮文字 */
    val Label = style(12f, 600, 15f, 0.03f)

    /** 辅助信息（年份、时长、元信息） */
    val Meta = style(12f, 400, 17f, 0.04f)

    /** 旧名别名：辅助信息 */
    val Caption = Meta

    /**
     * 字幕基准字号（播放页与设置页字幕预览共用）。
     *
     * **刻意不复用 [Title1]**：区域标题上调到 22sp 后，若字幕还挂在同一个令牌上，
     * 用户的字幕会凭空变大 29%——这是播放体验的回归，不属于 UI 改版范围。
     *
     * 基准从 2.1 系列的 17sp/20sp 提到 19sp/22sp（实机反馈「标准偏小」+2sp）：
     * 设置里各档倍数已按新基准重算，每档实际 sp 仍是「旧档 + 2」。
     * **改这里必须同步 SettingsScreen 的字幕字号档位，否则每档大小会整体漂移。**
     */
    val Subtitle = style(19f, 650, 22f, 0.01f)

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
    /**
     * 主视觉遮罩的固定底色：不跟主题的深色（#080D15，即深色主题的 ink0）。
     * 浅色主题下也用这个值，遮罩是「压暗」海报而非「盖白」。
     */
    private val HERO_SCRIM = Color(0xFF080D15)

    /** 品牌渐变：**只用于 Logo 与焦点光晕**，不做大面积背景 */
    val Brand: Brush @Composable @ReadOnlyComposable
        get() = Brush.linearGradient(listOf(C.Brand, C.BrandMid, C.Brand2))

    /** 播放进度已播段 */
    val Progress: Brush @Composable @ReadOnlyComposable
        get() = Brush.horizontalGradient(listOf(C.Brand, C.Mint))

    /**
     * 首页 Hero 左侧遮罩。
     *
     * **跟随主题**：深色下用固定深色（影院感、文字恒亮）；浅色下用页底色（白）+
     * 更低的 alpha —— 白雾压得轻，海报从左侧透出来，文字用深色（见 HeroBanner）。
     * 之前一律用深色，浅色主题下主视觉整个变成深色卡片，用户反馈「像深色模式」。
     */
    val EdgeLeft: Brush @Composable @ReadOnlyComposable
        get() {
            val dark = LocalDarkTheme.current
            val base = if (dark) HERO_SCRIM else C.Ink0
            return Brush.horizontalGradient(
                colorStops = arrayOf(
                    // 左边缘两套主题都落成**不透明底色**：浅色下就是纯页底白，和屏幕
                    // 左边、导航栏无缝（之前浅色左边缘只 82% 白，和页面之间有层灰膜）；
                    // 深色下就是纯深底。往内再逐级透明，海报主体从左侧露出来。
                    0f to base,
                    0.24f to base.copy(alpha = if (dark) 0.94f else 0.72f),
                    0.46f to base.copy(alpha = if (dark) 0.55f else 0.30f),
                    0.70f to Color.Transparent,
                ),
            )
        }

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
     * 首页主视觉的底部遮罩：上半透、下半落到页底。
     *
     * 和 [EdgeLeft] 叠加使用——左遮罩保证标题可读，底遮罩让大图自然过渡到内容区。
     *
     * **跟随主题**（同 [EdgeLeft]）：深色下深遮罩压暗海报；浅色下白雾压得更轻、
     * 且底部不全白（0.72 而非 1.0），海报下沿能透出来——用户反馈「白色渐变盖住海报太多」。
     */
    val HeroBottom: Brush @Composable @ReadOnlyComposable
        get() {
            val dark = LocalDarkTheme.current
            val base = if (dark) HERO_SCRIM else C.Ink0
            return Brush.verticalGradient(
                colorStops = if (dark) {
                    arrayOf(
                        0f to Color.Transparent,
                        0.38f to base.copy(alpha = 0.18f),
                        0.70f to base.copy(alpha = 0.82f),
                        1f to base,
                    )
                } else {
                    // 浅色：上半完全透明，海报尽量露出来；白色只集中在底部一小条。
                    // 但**底边必须落成不透明的页底色**——主视觉底边若半透明，和下面白色
                    // 内容区之间会有一条割裂的接缝。缩小的是「盖住海报的区域」，不是底边。
                    arrayOf(
                        0f to Color.Transparent,
                        0.60f to Color.Transparent,
                        0.84f to base.copy(alpha = 0.5f),
                        1f to base,
                    )
                },
            )
        }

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
