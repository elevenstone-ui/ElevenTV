package com.eleventv.tv.ui

import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 数量文案（plurals）渲染回归（2.2.30 真机崩溃）。
 *
 * 真机现象：扫描有失败目录后打开「设置 → 媒体库」，`SCAN_DONE_FAILED_DIRS` 以
 * [com.eleventv.tv.data.model.AppText.Count] 渲染，但 `resolveWith` 没把 count 作为
 * 格式参数传给 `getQuantityString`，`String.format` 遇到 `%1$d` 直接抛
 * `MissingFormatArgumentException`，进程崩溃。
 *
 * JVM 单测里没有可用的 Android `Resources`，这里退一步做资源侧契约校验：
 * 1. 所有映射到 [ResRef.Plurals] 的文案在三套语言里都存在；
 * 2. 每个复数条目里的格式符都能被「count 作为唯一格式参数」正确格式化，
 *    不出现缺少参数或参数越界；
 * 3. 渲染代码确实把 count 传进了 `getQuantityString`。
 */
class AppTextPluralTest {

    private val moduleDir: File = run {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "src/main/res/values/strings.xml").exists()) {
            dir = dir.parentFile
        }
        requireNotNull(dir) { "找不到 app 模块目录（src/main/res/values/strings.xml）" }
    }

    private fun read(rel: String): String = File(moduleDir, rel).readText()

    private val locales = listOf(
        "values" to Locale.SIMPLIFIED_CHINESE,
        "values-zh-rTW" to Locale.TRADITIONAL_CHINESE,
        "values-en" to Locale.ENGLISH,
    )

    @Test
    fun `映射为复数文案的 TextId 在三套语言里都存在且带数量格式符`() {
        val mapping = Regex("""TextId\.(\w+)\s*->\s*ResRef\.Plurals\(R\.plurals\.(\w+)\)""")
            .findAll(read("src/main/java/com/eleventv/tv/ui/TextIds.kt"))
            .associate { it.groupValues[1] to it.groupValues[2] }
        assertTrue("TextIds.kt 里没有找到复数文案映射", mapping.isNotEmpty())

        for ((localeDir, _) in locales) {
            val xml = read("src/main/res/$localeDir/strings.xml")
            for ((textId, pluralName) in mapping) {
                val block = Regex("""<plurals name="$pluralName">(.*?)</plurals>""", RegexOption.DOT_MATCHES_ALL)
                    .find(xml)?.groupValues?.get(1)
                assertTrue("$localeDir 缺少复数字符串 $pluralName（来自 $textId）", block != null)
                val items = Regex("""<item[^>]*>(.*?)</item>""", RegexOption.DOT_MATCHES_ALL)
                    .findAll(block!!).map { it.groupValues[1] }.toList()
                assertTrue("$localeDir 的 $pluralName 没有任何 item", items.isNotEmpty())
                for (item in items) {
                    assertTrue("$localeDir 的 $pluralName 必须用 %1\$d 承载数量：$item", item.contains("%1\$d"))
                }
            }
        }
    }

    @Test
    fun `复数文案以 count 作为唯一格式参数可正常格式化`() {
        val mapping = Regex("""TextId\.(\w+)\s*->\s*ResRef\.Plurals\(R\.plurals\.(\w+)\)""")
            .findAll(read("src/main/java/com/eleventv/tv/ui/TextIds.kt"))
            .map { it.groupValues[2] }
            .toList()

        for ((localeDir, locale) in locales) {
            val xml = read("src/main/res/$localeDir/strings.xml")
            for (pluralName in mapping) {
                val block = Regex("""<plurals name="$pluralName">(.*?)</plurals>""", RegexOption.DOT_MATCHES_ALL)
                    .find(xml)!!.groupValues[1]
                val items = Regex("""<item quantity="(\w+)">(.*?)</item>""", RegexOption.DOT_MATCHES_ALL)
                    .findAll(block).associate { it.groupValues[1] to it.groupValues[2] }

                for (count in listOf(1, 2, 88)) {
                    // 复刻 Android Resources.getQuantityString 的选条 + String.format 行为
                    val raw = if (locale == Locale.ENGLISH) {
                        items[if (count == 1) "one" else "other"] ?: items["other"]
                    } else {
                        items["other"]
                    } ?: continue
                    val rendered = String.format(locale, raw, count)
                    assertTrue(
                        "$localeDir/$pluralName count=$count 渲染结果里应包含数量：$rendered",
                        rendered.contains(count.toString()),
                    )
                }
            }
        }
    }

    @Test
    fun `渲染层把 count 作为第一个格式参数传给 getQuantityString`() {
        val source = read("src/main/java/com/eleventv/tv/ui/AppTextUi.kt")
            .replace(Regex("""//.*"""), "")
        assertTrue(
            "AppText.Count 渲染 ResRef.Plurals 时必须传 count 作为格式参数",
            Regex("""getQuantityString\(ref\.id,\s*count,\s*count\b""").containsMatchIn(source),
        )
        assertEquals(
            "res 复数分支不应再出现只传 quantity 不传格式化参数的写法",
            0,
            Regex("""getQuantityString\(ref\.id,\s*count\s*\)""").findAll(source).count(),
        )
    }
}
