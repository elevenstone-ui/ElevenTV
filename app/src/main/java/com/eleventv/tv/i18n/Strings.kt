package com.eleventv.tv.i18n

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * 自研 UI 文案体系（不走 Android String Resources）。
 *
 * ## 为什么自研
 *
 * 规范要求 UI 支持 简中 / 繁中 / 英文 / 跟随系统 四种模式，且「UI 语言」与「媒体刮削语言」
 * 必须分离。Android 的 String Resources 只能按设备 locale 挑一套，想让用户在设置里
 * 手动切换 UI 语言，得在 Application/Activity 里 `attachBaseContext` 覆盖 locale、
 * 改完再 `recreate()` 整棵内容树——电视盒子冷启动本来就慢，为切语言重启整个 UI 很糙。
 *
 * 这套把全部 UI 文案放进 Kotlin 常量（[Strings] 的三个实现），用一个
 * [LocalStrings] 把当前语言的实例提供给整棵组合树。切换语言只是换掉
 * CompositionLocal 的值 → 全树重组、文案即刻生效，不需要重启 Activity。
 *
 * ## 与媒体语言分离
 *
 * [com.eleventv.tv.data.model.AppSettings.uiLanguage] 只驱动这套 UI 文案；
 * 刮削（scrape* 那组字段、TMDB/豆瓣的标题/简介语言）读的是另一组配置，互不影响。
 *
 * ## 扩展方式
 *
 * 新增文案：在 [Strings] 接口加一个属性，然后到 [ZhStrings] / [ZhTwStrings] / [EnStrings]
 * 各补一行。默认文案（简体）是唯一「事实来源」，繁中/英文缺失时回退到简体，
 * 所以先出简中、繁/英后补也不会让 UI 崩。
 */
interface Strings {
    // ---- 外观 · 界面语言 ----
    val settingsAppearance: String
    val uiLanguage: String
    val uiLanguageDesc: String
    val langAuto: String
    val langZh: String
    val langZhTw: String
    val langEn: String
}

/** 简体（默认事实来源）。 */
object ZhStrings : Strings {
    override val settingsAppearance = "外观"
    override val uiLanguage = "界面语言"
    override val uiLanguageDesc = "切换后立即生效；不影响影片刮削语言与海报／简介语言"
    override val langAuto = "跟随系统"
    override val langZh = "简体中文"
    override val langZhTw = "繁体中文"
    override val langEn = "English"
}

/** 繁体（中文）。 */
object ZhTwStrings : Strings {
    override val settingsAppearance = "外觀"
    override val uiLanguage = "介面語言"
    override val uiLanguageDesc = "切換後立即生效；不影響影片刮削語言與海報／簡介語言"
    override val langAuto = "跟隨系統"
    override val langZh = "簡體中文"
    override val langZhTw = "繁體中文"
    override val langEn = "English"
}

/** 英文。 */
object EnStrings : Strings {
    override val settingsAppearance = "Appearance"
    override val uiLanguage = "Interface language"
    override val uiLanguageDesc = "Applies immediately; does not affect the media-scraping or poster/overview language."
    override val langAuto = "System"
    override val langZh = "Simplified Chinese"
    override val langZhTw = "Traditional Chinese"
    override val langEn = "English"
}

/**
 * 按 [AppSettings.uiLanguage] 的取值返回对应语言实例。
 *
 * `auto` 跟随系统：读设备 locale——`zh-Hant`/`zh-TW` 给繁体，其它 `zh` 给简体，
 * 非中文给英文（英文覆盖面最广）。未知取值一律回退简体。
 */
fun stringsFor(uiLanguage: String, systemLocale: java.util.Locale = java.util.Locale.getDefault()): Strings =
    when (uiLanguage) {
        "zh" -> ZhStrings
        "zh-TW", "zh-Hant", "zh-Hant-TW" -> ZhTwStrings
        "en" -> EnStrings
        // 跟随系统：zh-Hant / zh-TW 给繁体，其它 zh 给简体，非中文给英文
        "auto" -> when {
            systemLocale.language == "zh" ->
                if (systemLocale.script.orEmpty().startsWith("Hant", ignoreCase = true) ||
                    systemLocale.country.equals("TW", ignoreCase = true)
                ) ZhTwStrings else ZhStrings
            else -> EnStrings
        }
        // 任何未知取值（旧数据、手改 json）：默认简体，不崩
        else -> ZhStrings
    }

/** 当前语言的文案，默认简体。整棵内容树都从这里取词。 */
val LocalStrings = staticCompositionLocalOf<Strings> { ZhStrings }

/** 按语言把 [LocalStrings] 提供给子树——切换语言只换这个值，全树重组即生效。 */
@androidx.compose.runtime.Composable
fun LocalStringsProvider(strings: Strings, content: @androidx.compose.runtime.Composable () -> Unit) {
    CompositionLocalProvider(LocalStrings provides strings, content = content)
}
