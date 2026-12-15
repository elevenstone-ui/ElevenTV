package com.eleventv.tv

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.util.Locale

/**
 * 界面语言的 locale 覆盖（规范方案：走 Android String Resources）。
 *
 * 在 Application 与 Activity 的 `attachBaseContext` 里调用：把设备 locale 覆盖成
 * [uiLanguage] 对应的那套，之后 Compose 的 `stringResource` / 框架的 `getString`
 * 都会从对应的 `values` / `values-zh-rTW` / `values-en` 资源目录取值。
 * 切完语言后调用方 `recreate()` 当前 Activity，让内容树用新 locale 重新组合。
 *
 * 「UI 语言」与「媒体语言」分离：这里只动 UI 文案，数据层与刮削（TMDB/豆瓣的
 * 标题/简介语言）不读这里，切语言不影响已入库的海报与简介。
 *
 * [uiLanguage] 取值（对应 [com.eleventv.tv.data.model.AppSettings.uiLanguage]）：
 * - `auto`    跟随系统：直接返回原 context，不覆盖。
 * - `zh`      简体中文
 * - `zh-TW`   繁体中文（台湾）
 * - `en`      英文
 */
object LocaleHelper {

    /** 语言读不到的兜底值：跟随系统。 */
    const val AUTO: String = "auto"

    /**
     * 系统 locale。
     *
     * 优先从 [Resources.getSystem] 的 configuration 取——它是**系统级**资源，不受
     * 本进程 `Locale.setDefault` 的影响；`Locale.getDefault()` 只作兜底（个别机型上
     * getSystem 的配置可能还没就绪）。
     */
    private val systemDefaultLocale: Locale =
        runCatching { Resources.getSystem().configuration.locales[0] }
            .getOrNull()
            ?: Locale.getDefault()

    /**
     * 当前系统 locale（不受本进程 `Locale.setDefault` 影响）。
     *
     * 界面语言设为 `auto` 时，播放器自动选字幕要按**系统语言**挑简中/繁中/英文轨，
     * 不能读已被界面语言覆盖过的 `Locale.getDefault()`。
     */
    fun systemLocale(): Locale = systemDefaultLocale

    /**
     * 纯函数：按 [uiLanguage] 解析目标 locale；`auto` / 未知值返回 null（交给系统）。
     *
     * 繁体必须是 `Locale("zh","TW")`（region 限定符）才能命中 `values-zh-rTW`；
     * `Locale.TRADITIONAL_CHINESE` 是 `zh-Hant`（script 限定符），资源匹配走不到 -rTW。
     */
    fun localeOf(uiLanguage: String): Locale? = when (uiLanguage) {
        "zh" -> Locale.SIMPLIFIED_CHINESE
        "zh-TW", "zh-Hant", "zh-Hant-TW" -> Locale("zh", "TW")
        "en" -> Locale.ENGLISH
        else -> null
    }

    /**
     * 取一份该语言对应的 [Resources]（**Compose 里就地切语言用**）。
     *
     * `stringResource` 读的是 `LocalResources`，所以把这份 resources 提供给
     * `LocalResources` 之后，语言一变只要重组就能拿到新文案——不用 `Activity.recreate()`，
     * 也就不会出现「点一下整棵树重建、弹回首页、首页预览重新起播」的闪断。
     *
     * 调用方必须 **remember** 住返回值（每次调用都会新建一份 Resources），
     * 否则每帧重建一份，白耗内存。
     */
    fun localizedResources(base: Context, uiLanguage: String): Resources {
        // `auto` 不能用 base.resources：这份 resources 在冷启动时已被 attachBaseContext
        // 按**当时**的 uiLanguage 覆盖过（比如上次存的是 en），拿它当「系统默认」会
        // 得到英文而不是系统语言。所以 auto 也要显式按 systemDefaultLocale 造一份。
        val locale = localeOf(uiLanguage) ?: systemDefaultLocale
        Locale.setDefault(locale)
        // 必须**同时**写 localeList：只调 setLocale 时 mLocale 变了、locales 数组里
        // 还可能留着旧语言，`createConfigurationContext` 匹配资源时会按 localeList
        // 走，于是「从简中切到繁体不生效」（2026-12-14 真机复现：界面语言摘要已是
        // 繁體中文，页面文案却还是简体）。
        val config = Configuration(base.resources.configuration).apply {
            setLocales(LocaleList(locale))
            setLayoutDirection(locale)
        }
        // 用 applicationContext 派生：Activity 的 resources 在冷启动时已被
        // attachBaseContext 覆盖成「上次的语言」，从它复制 config 会把旧语言带进来。
        val ctx = base.applicationContext ?: base
        val res = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            ctx.createConfigurationContext(config).resources
        } else {
            @Suppress("DEPRECATION")
            base.resources.also { it.updateConfiguration(config, it.displayMetrics) }
        }
        return res
    }

    /** 按 [uiLanguage] 返回一个 locale 已对齐的 context；`auto` 或未知值返回原 context。 */
    fun applyLanguage(baseContext: Context, uiLanguage: String): Context = when (uiLanguage) {
        "zh" -> withLanguage(baseContext, Locale.SIMPLIFIED_CHINESE)
        // 繁体用 Locale("zh","TW")（region 限定符）才能命中 values-zh-rTW 目录；
        // Locale.TRADITIONAL_CHINESE 是 zh-Hant（script 限定符），资源匹配走不到 -zh-rTW。
        "zh-TW", "zh-Hant", "zh-Hant-TW" -> withLanguage(baseContext, Locale("zh", "TW"))
        "en" -> withLanguage(baseContext, Locale.ENGLISH)
        // auto 与任何未知值：交给系统，不覆盖
        else -> baseContext
    }

    private fun withLanguage(context: Context, locale: Locale): Context {
        Locale.setDefault(locale)
        val res = context.resources
        val config = Configuration(res.configuration).apply { setLocale(locale) }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // API 28+（这台电视是 Android 9 / API 28，走这条）：返回一个独立 Configuration
            // 的 context，不污染进程全局，attachBaseContext 挂到 Activity 上即可。
            context.createConfigurationContext(config)
        } else {
            // minSdk 26/27 没有 createConfigurationContext，回退到老方式：直接改当前
            // context 的 resources（进程内即时生效，deprecated 但这两个 API 上是标准做法）。
            @Suppress("DEPRECATION")
            res.updateConfiguration(config, res.displayMetrics)
            context
        }
    }

    /**
     * 从 `settings.json` 同步读出 `uiLanguage`。
     *
     * 在 `attachBaseContext` 里调用——这一步早于 [ElevenApp.onCreate] 的协程 `init()`，
     * 此时 [com.eleventv.tv.data.repo.LocalRepository] 还没建起来，不能走 repository；
     * 而设置文件就一个，直接读磁盘同步解析（几 KB，不到一毫秒）。
     *
     * 文件缺失 / 为空 / 损坏 / 没有该字段，一律返回 [AUTO]（交给系统），不抛异常：
     * 语言读不出来绝不能拖累启动流程。
     */
    fun readUiLanguage(context: Context): String {
        val file = File(context.filesDir, "eleventv/settings.json")
        if (!file.exists()) return AUTO
        val text = runCatching { file.readText() }.getOrNull() ?: return AUTO
        return parseUiLanguage(text)
    }

    /**
     * 纯函数：从 settings.json 的文本里抽出 `uiLanguage`（JVM 单测可直接喂 JSON 字符串）。
     * 任何解析失败 / 缺失字段都回退 [AUTO]。
     */
    fun parseUiLanguage(jsonText: String): String {
        val text = jsonText.trim()
        if (text.isEmpty()) return AUTO
        return runCatching {
            val obj = Json.decodeFromString(JsonObject.serializer(), text)
            val value = obj["uiLanguage"] as? JsonPrimitive ?: return@runCatching AUTO
            value.content.trim().takeIf { it.isNotEmpty() } ?: AUTO
        }.getOrDefault(AUTO)
    }
}
