package com.eleventv.tv.ui.player

import java.util.Locale

/** 自动选字幕时按界面语言要匹配的目标语言。 */
internal enum class SubtitleTarget { SIMPLIFIED_CHINESE, TRADITIONAL_CHINESE, ENGLISH }

/**
 * 把界面语言（[com.eleventv.tv.data.model.AppSettings.uiLanguage]）解析成默认字幕的目标语言。
 *
 * - `zh` → 简体中文字幕
 * - `zh-TW` / `zh-Hant` → 繁体中文字幕
 * - `en` → 英文字幕
 * - `auto` 或未知值 → 按系统 locale 判定；系统语言不在支持范围时回落到简体中文
 *   （与资源默认语言 values/ 一致，保持 2.2.11 及以前的行为）
 */
internal fun subtitleTargetOf(uiLanguage: String, systemLocale: Locale? = null): SubtitleTarget =
    when (uiLanguage) {
        "zh" -> SubtitleTarget.SIMPLIFIED_CHINESE
        "zh-TW", "zh-Hant", "zh-Hant-TW" -> SubtitleTarget.TRADITIONAL_CHINESE
        "en" -> SubtitleTarget.ENGLISH
        else -> targetFromLocale(systemLocale)
    }

private fun targetFromLocale(locale: Locale?): SubtitleTarget {
    if (locale == null) return SubtitleTarget.SIMPLIFIED_CHINESE
    return when (locale.language.lowercase(Locale.ROOT)) {
        "en" -> SubtitleTarget.ENGLISH
        "zh" -> {
            val script = locale.script.lowercase(Locale.ROOT)
            val country = locale.country.uppercase(Locale.ROOT)
            if (script == "hant" || country == "TW" || country == "HK" || country == "MO") {
                SubtitleTarget.TRADITIONAL_CHINESE
            } else {
                SubtitleTarget.SIMPLIFIED_CHINESE
            }
        }
        else -> SubtitleTarget.SIMPLIFIED_CHINESE
    }
}

/**
 * 字幕轨打分：按目标语言给每条文本轨打分，> 0 才可作为默认轨自动选中，数值越大越优先。
 *
 * ## 为什么不用 Media3 的 setPreferredTextLanguage("zh")
 *
 * MKV / MP4 里简体与繁体字幕的语言标签经常都写成 `chi` / `zho` / `zh`（ISO 639-2/T），
 * 语言字段根本不带简繁信息，真正的区分写在 label 上（「简体中文」/「繁體中文」、
 * `CHS` / `CHT`）。`preferredTextLanguage` 只会按顺序挑第一条匹配语言的中文字幕，
 * 「简体 + 繁体」并存的片源十有八九默认落到不对的那条轨上。
 *
 * 2.2.12 起目标语言跟随界面语言（[subtitleTargetOf]）：简中界面选简中、繁中界面选繁中、
 * 英文界面选英文，不再写死简体中文。函数是纯 Kotlin、不依赖 Android/media3，便于 JVM 单测钉住规则。
 *
 * @return > 0 表示该轨可作为目标语言自动选中，数值越大越优先；0 = 不要选它。
 */
internal fun subtitleScore(label: String?, language: String?, target: SubtitleTarget): Int {
    val l = (label ?: "").lowercase(Locale.ROOT)
    val lang = (language ?: "").lowercase(Locale.ROOT)
    val text = "$l $lang"
    if (text.isBlank()) return 0

    val base = when (target) {
        SubtitleTarget.SIMPLIFIED_CHINESE -> {
            // 明确繁体：一票否决。必须放在通用中文判断之前——
            // 「繁體中文」也含「中文」、「zh-Hant」也含「zh」，先判通用就会误选繁体。
            if (TRADITIONAL_MARKERS.any { text.contains(it) }) return 0
            when {
                // 明确简体：最高优先（简体中文 / CHS / Simplified / zh-Hans / zh-CN …）
                SIMPLIFIED_MARKERS.any { text.contains(it) } -> SCORE_EXPLICIT
                // 只写「中文 / zh / chi / zho」没区分简繁：NAS 片源里多数就是简体，
                // 给较低分，让它在「没有明确简体轨」时也能被选上，而不是干脆不出字幕。
                GENERIC_LABEL_MARKERS.any { l.contains(it) } ||
                    lang in ISO_CHINESE_GENERIC ||
                    lang.startsWith("zh-") -> SCORE_GENERIC
                else -> 0
            }
        }

        SubtitleTarget.TRADITIONAL_CHINESE -> {
            // 与简中对称：明确简体一票否决，避免繁中界面默认挂上简体轨
            if (SIMPLIFIED_MARKERS.any { text.contains(it) }) return 0
            when {
                TRADITIONAL_MARKERS.any { text.contains(it) } -> SCORE_EXPLICIT
                // 只标通用中文的轨无法区分简繁，作为兜底候选（低于明确繁体）
                GENERIC_LABEL_MARKERS.any { l.contains(it) } ||
                    lang in ISO_CHINESE_GENERIC ||
                    lang.startsWith("zh-") -> SCORE_GENERIC
                else -> 0
            }
        }

        SubtitleTarget.ENGLISH -> when {
            ENGLISH_LABEL_MARKERS.any { l.contains(it) } ||
                l == "en" || l == "eng" ||
                lang == "en" || lang == "eng" || lang.startsWith("en-") -> SCORE_EXPLICIT
            else -> 0
        }
    }
    if (base == 0) return 0

    // Forced 轨只含少量外语对白，别让它压过同语言的完整字幕轨；
    // 但仍保留正数——片源只有一条 Forced 轨时，选它总比不出字幕好。
    return if (FORCED_MARKERS.any { l.contains(it) }) base - FORCED_PENALTY else base
}

/** 旧入口：等价于目标为简体中文的 [subtitleScore]，保留给既有调用与回归用例。 */
internal fun simplifiedChineseScore(label: String?, language: String?): Int =
    subtitleScore(label, language, SubtitleTarget.SIMPLIFIED_CHINESE)

private const val SCORE_EXPLICIT = 100
private const val SCORE_GENERIC = 50
private const val FORCED_PENALTY = 25

private val TRADITIONAL_MARKERS = listOf(
    "繁体", "繁體", "繁中", "traditional", "cht",
    "zh-hant", "zh-tw", "zh-hk", "zh-mo", "big5",
)

private val SIMPLIFIED_MARKERS = listOf(
    "简体", "簡體", "简中", "簡中", "simplified", "chs",
    "zh-hans", "zh-cn", "zh-sg", "gbk", "gb2312",
)

/** 只用于 label：短语言码交给 [ISO_CHINESE_GENERIC] 精确匹配，避免 "Chicago" 里的 "chi" 误命中 */
private val GENERIC_LABEL_MARKERS = listOf("中文", "chinese", "国语", "國語")

/** 只标「中文」、无法区分简繁的语言字段取值。注意不含 "und"（未指定） */
private val ISO_CHINESE_GENERIC = setOf("zh", "chi", "zho", "cmn")

/** 英文轨的 label 标记：不把 "eng" 放进子串匹配，避免 "Avengers" 这类标题误命中 */
private val ENGLISH_LABEL_MARKERS = listOf("english", "英文", "英语", "英語", "英字")

private val FORCED_MARKERS = listOf("forced", "强制", "強制", "仅外语", "只外语")
