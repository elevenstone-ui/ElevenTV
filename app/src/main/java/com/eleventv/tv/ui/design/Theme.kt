package com.eleventv.tv.ui.design

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color

/**
 * 全局主题。
 *
 * ## 两套主题，手动切换
 *
 * 深色是默认（影院黑在 OLED 上是真黑）。浅色由设置页的开关手动打开，
 * **不跟随系统**——Android TV 的系统设置基本恒为深色，跟随系统等于永远不生效。
 *
 * ## 哪些页面固定深色
 *
 * - **播放器**（`PlayerActivity`）：OSD 遮罩压在全屏视频上，浅色会把画面糊成灰雾，
 *   暗环境里大面积白底也刺眼。
 * - **详情页**：整屏剧照靠「越往下越黑」的渐变保证简介可读，白字压不住浅底。
 *   由 `App` 在渲染详情页时套一层 `ElevenTheme(dark = true)`。
 *
 * 这两处**传死 dark = true、不读设置**，所以开关一切换它们不受影响。
 *
 * @param dark 默认 true：调用方不传时按深色处理，避免系统报告浅色时把播放器带偏
 */
@Composable
fun ElevenTheme(
    dark: Boolean = true,
    content: @Composable () -> Unit,
) {
    val palette = if (dark) DarkPalette else LightPalette
    val scheme = if (dark) darkScheme(palette) else lightScheme(palette)

    val typography = Typography(
        displayLarge = T.Display,
        headlineMedium = T.Headline,
        titleLarge = T.Title1,
        titleMedium = T.Title2,
        bodyLarge = T.Body1,
        bodyMedium = T.Body2,
        labelLarge = T.Label,
        labelSmall = T.Caption,
    )

    val shapes = Shapes(
        extraSmall = RoundedCornerShape(D.RadiusTag),
        small = RoundedCornerShape(D.RadiusTag),
        medium = RoundedCornerShape(D.RadiusEpisode),
        large = RoundedCornerShape(D.RadiusPoster),
        extraLarge = RoundedCornerShape(D.RadiusField),
    )

    // LocalPalette 与 MaterialTheme 必须一起换：只换一个会出现「C.Text1 已变黑、
    // Material 仍是深色」的混色帧
    CompositionLocalProvider(
        LocalPalette provides palette,
        LocalDarkTheme provides dark,
    ) {
        MaterialTheme(colorScheme = scheme, typography = typography, shapes = shapes, content = content)
    }
}

/**
 * 深色方案。
 *
 * `onPrimary = ink0` 是成对反转的关键：深色下墨底上白字，浅色下品牌色加深、ink0 变白，
 * 压上去自动还是白字，不用再单独定义 onBrand。
 */
private fun darkScheme(p: AppPalette): ColorScheme = darkColorScheme(
    primary = p.brand,
    onPrimary = p.ink0,
    secondary = p.brand2,
    onSecondary = p.ink0,
    tertiary = p.mint,
    background = p.ink0,
    onBackground = p.text1,
    surface = p.ink1,
    onSurface = p.text1,
    surfaceVariant = p.ink2,
    onSurfaceVariant = p.text2,
    surfaceContainer = p.ink3,
    surfaceContainerHigh = p.ink3,
    outline = p.strokeGlass,
    outlineVariant = p.strokeHairline,
    error = p.error,
    onError = p.ink0,
    scrim = Color.Black,
)

private fun lightScheme(p: AppPalette): ColorScheme = lightColorScheme(
    primary = p.brand,
    onPrimary = p.ink0,
    secondary = p.brand2,
    onSecondary = p.ink0,
    tertiary = p.mint,
    background = p.ink0,
    onBackground = p.text1,
    surface = p.ink1,
    onSurface = p.text1,
    surfaceVariant = p.ink2,
    onSurfaceVariant = p.text2,
    surfaceContainer = p.ink3,
    surfaceContainerHigh = p.ink3,
    outline = p.strokeGlass,
    outlineVariant = p.strokeHairline,
    error = p.error,
    onError = p.ink0,
    scrim = Color.Black,
)
