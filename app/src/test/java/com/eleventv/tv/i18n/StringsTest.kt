package com.eleventv.tv.i18n

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [stringsFor] 的语言选择是纯函数（不碰 Android），单测直接喂 Locale 即可。
 * 主要守住：显式取值优先于系统 locale；auto 跟随系统；未知值回退简体。
 */
class StringsTest {

    private val zh = Locale.SIMPLIFIED_CHINESE
    private val zhTw = Locale.TRADITIONAL_CHINESE
    private val en = Locale.ENGLISH

    // ---- 显式取值：系统 locale 无关 ----
    @Test
    fun explicitZhWinsOverSystem() {
        assertEquals(ZhStrings, stringsFor("zh", en))
    }

    @Test
    fun explicitZhTwVariantsAllMapToTw() {
        assertEquals(ZhTwStrings, stringsFor("zh-TW", en))
        assertEquals(ZhTwStrings, stringsFor("zh-Hant", en))
        assertEquals(ZhTwStrings, stringsFor("zh-Hant-TW", en))
    }

    @Test
    fun explicitEnWinsOverSystem() {
        assertEquals(EnStrings, stringsFor("en", zh))
    }

    // ---- auto 跟随系统 locale ----
    @Test
    fun autoFollowsSimplifiedSystem() {
        assertEquals(ZhStrings, stringsFor("auto", zh))
    }

    @Test
    fun autoFollowsTraditionalSystem() {
        assertEquals(ZhTwStrings, stringsFor("auto", zhTw))
    }

    @Test
    fun autoNonChineseFallsBackToEnglish() {
        assertEquals(EnStrings, stringsFor("auto", en))
        assertEquals(EnStrings, stringsFor("auto", Locale("ja")))
    }

    // ---- 未知取值回退简体 ----
    @Test
    fun unknownValueFallsBackToZh() {
        assertEquals(ZhStrings, stringsFor("fr", en))
        assertEquals(ZhStrings, stringsFor("", en))
        assertEquals(ZhStrings, stringsFor("zh-XX", en)) // 中文但未知 region：仍是简中
    }

    // ---- 三个实现文案齐全，无空串 ----
    @Test
    fun allImplementationsPopulated() {
        listOf(ZhStrings, ZhTwStrings, EnStrings).forEach { s ->
            listOf(
                s.settingsAppearance, s.uiLanguage, s.uiLanguageDesc,
                s.langAuto, s.langZh, s.langZhTw, s.langEn,
            ).forEach { assertTrue("文案不能为空: $it", it.isNotBlank()) }
        }
    }
}
