package com.eleventv.tv

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [LocaleHelper.parseUiLanguage] 是纯函数（不碰 Android Context/资源），JVM 单测直接喂
 * JSON 字符串即可。主要守住：正常值、缺失字段、空文件、损坏 JSON 全部回退 `auto`，
 * 任何情况都不抛异常——语言读不出来绝不能拖累启动。
 */
class LocaleHelperTest {

    @Test
    fun parsesExplicitZh() {
        assertEquals("zh", LocaleHelper.parseUiLanguage("""{"uiLanguage":"zh"}"""))
    }

    @Test
    fun parsesExplicitZhTw() {
        assertEquals("zh-TW", LocaleHelper.parseUiLanguage("""{"uiLanguage":"zh-TW"}"""))
    }

    @Test
    fun parsesExplicitEn() {
        assertEquals("en", LocaleHelper.parseUiLanguage("""{"uiLanguage":"en"}"""))
    }

    @Test
    fun parsesAuto() {
        assertEquals("auto", LocaleHelper.parseUiLanguage("""{"uiLanguage":"auto"}"""))
    }

    @Test
    fun missingFieldFallsBackToAuto() {
        // 老 settings.json 没这字段（JsonStore 的 ignoreUnknownKeys 场景）：回退 auto
        assertEquals("auto", LocaleHelper.parseUiLanguage("""{"lightTheme":true}"""))
    }

    @Test
    fun emptyFileFallsBackToAuto() {
        assertEquals("auto", LocaleHelper.parseUiLanguage(""))
        assertEquals("auto", LocaleHelper.parseUiLanguage("   \n  "))
    }

    @Test
    fun corruptedJsonFallsBackToAuto() {
        assertEquals("auto", LocaleHelper.parseUiLanguage("{ not json"))
        assertEquals("auto", LocaleHelper.parseUiLanguage("["))
        assertEquals("auto", LocaleHelper.parseUiLanguage("{\"uiLanguage\": [1,2]}")) // 非 primitive
    }

    @Test
    fun blankValueFallsBackToAuto() {
        assertEquals("auto", LocaleHelper.parseUiLanguage("""{"uiLanguage":""}"""))
        assertEquals("auto", LocaleHelper.parseUiLanguage("""{"uiLanguage":"   "}"""))
    }

    @Test
    fun realWorldShapeWithOtherKeysParses() {
        // 真实的 settings.json 是一整份 AppSettings，uiLanguage 夹在中间；只挑它
        val json = """{"splashSound":true,"lightTheme":false,"uiLanguage":"en","tmdbApiKey":""}"""
        assertEquals("en", LocaleHelper.parseUiLanguage(json))
    }
}
