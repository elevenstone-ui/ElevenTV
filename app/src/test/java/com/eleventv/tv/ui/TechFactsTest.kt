package com.eleventv.tv.ui

import com.eleventv.tv.R
import com.eleventv.tv.data.model.MediaFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [TechFacts] 单测：面板只允许出现真实读到的值。
 *
 * 面板的标签与数量/时长文案现在走 String Resources（[TechFact.labelRes] + [TechStrings]），
 * JVM 单测拿不到 Resources，所以这里注入一个纯 Kotlin 的中文实现 [ZhStrings]，
 * 再把 labelRes 映射回中文标签做断言——测的仍是「有哪些项、值对不对」。
 */
class TechFactsTest {

    private object ZhStrings : TechStrings {
        override fun filesCount(n: Int) = "$n 个"

        override fun duration(ms: Long): String {
            val totalMinutes = (ms / 60_000L).coerceAtLeast(0L)
            val hours = totalMinutes / 60L
            val minutes = totalMinutes % 60L
            return when {
                hours > 0L && minutes > 0L -> "$hours 小时 $minutes 分"
                hours > 0L -> "$hours 小时"
                else -> "$minutes 分钟"
            }
        }
    }

    /** labelRes → 简中标签，断言用 */
    private fun labelOf(id: Int): String = when (id) {
        R.string.tech_files -> "文件"
        R.string.tech_total_size -> "合计大小"
        R.string.tech_file_size -> "文件大小"
        R.string.tech_episode_duration -> "单集时长"
        R.string.tech_duration -> "时长"
        R.string.tech_container -> "容器"
        R.string.tech_quality -> "画质"
        R.string.tech_codec -> "编码"
        R.string.tech_source -> "媒体来源"
        R.string.tech_compatibility -> "兼容性"
        else -> error("unexpected labelRes $id")
    }

    private fun panel(
        files: List<MediaFile>,
        serverName: String? = null,
        compatibility: String? = null,
    ): Map<String, String> = TechFacts.panel(ZhStrings, files, serverName, compatibility)
        .associate { labelOf(it.labelRes) to it.value }

    private fun labels(files: List<MediaFile>): List<String> =
        TechFacts.panel(ZhStrings, files).map { labelOf(it.labelRes) }

    private fun file(
        name: String = "movie.mkv",
        size: Long = 0,
        duration: Long = 0,
        quality: String? = null,
        codec: String? = null,
        share: String = "Movies",
    ) = MediaFile(
        id = name,
        serverId = "srv",
        share = share,
        path = name,
        fileName = name,
        sizeBytes = size,
        durationMs = duration,
        quality = quality,
        codec = codec,
    )

    // ---- 大小 ----

    @Test
    fun `大小按十进制单位取整`() {
        assertEquals("8.4 GB", TechFacts.size(8_400_000_000L))
        assertEquals("512 MB", TechFacts.size(512_000_000L))
        assertEquals("800 KB", TechFacts.size(800_000L))
        assertEquals("900 B", TechFacts.size(900L))
    }

    // ---- 时长 ----

    @Test
    fun `时长带小时和分钟`() {
        assertEquals("2 小时 46 分", ZhStrings.duration((2 * 60 + 46) * 60_000L))
    }

    @Test
    fun `整小时不写零分`() {
        assertEquals("3 小时", ZhStrings.duration(3 * 60 * 60_000L))
    }

    @Test
    fun `不足一小时只写分钟`() {
        assertEquals("45 分钟", ZhStrings.duration(45 * 60_000L))
    }

    // ---- 容器 ----

    @Test
    fun `容器取扩展名大写`() {
        assertEquals("MKV", TechFacts.container(listOf(file("a.mkv"))))
        assertEquals("MP4", TechFacts.container(listOf(file("b.mp4"), file("c.mp4"))))
    }

    @Test
    fun `扩展名混装时不写容器`() {
        assertNull(TechFacts.container(listOf(file("a.mkv"), file("b.mp4"))))
    }

    @Test
    fun `没有扩展名时不写容器`() {
        assertNull(TechFacts.container(listOf(file("noext"))))
    }

    // ---- 面板 ----

    @Test
    fun `电影面板列出大小时长容器`() {
        val map = panel(
            listOf(file("dune.mkv", size = 8_400_000_000L, duration = (2 * 60 + 46) * 60_000L)),
        )
        assertEquals("8.4 GB", map["文件大小"])
        assertEquals("2 小时 46 分", map["时长"])
        assertEquals("MKV", map["容器"])
        // 单文件电影不写「文件 1 个」，那是废话
        assertTrue("文件" !in map)
    }

    @Test
    fun `剧集面板给文件数和单集时长`() {
        val files = listOf(
            file("s01e01.mkv", size = 1_000_000_000L, duration = 45 * 60_000L),
            file("s01e02.mkv", size = 1_000_000_000L, duration = 47 * 60_000L),
        )
        val map = panel(files)
        assertEquals("2 个", map["文件"])
        assertEquals("2.0 GB", map["合计大小"])
        assertEquals("45 分钟", map["单集时长"])
    }

    @Test
    fun `读不到的项直接不出现而不是写未知`() {
        // 没有 size / duration / quality，就该只剩容器
        assertEquals(listOf("容器"), labels(listOf(file("a.mkv"))))
        val facts = TechFacts.panel(ZhStrings, listOf(file("a.mkv")))
        assertTrue(facts.none { it.value.contains("未知") })
    }

    @Test
    fun `服务器名非空时才显示来源`() {
        val withName = panel(listOf(file()), serverName = "客厅 NAS")
        assertEquals("客厅 NAS", withName["媒体来源"])

        val blank = panel(listOf(file()), serverName = "  ")
        assertTrue("媒体来源" !in blank)
    }

    @Test
    fun `没有文件时面板为空`() {
        assertTrue(TechFacts.panel(ZhStrings, emptyList()).isEmpty())
    }

    @Test
    fun `画质取第一个非空值`() {
        val files = listOf(file("a.mkv", quality = null), file("b.mkv", quality = "2160p"))
        assertEquals("2160p", panel(files)["画质"])
    }

    @Test
    fun `编码取第一个非空值`() {
        val files = listOf(file("a.mkv", codec = null), file("b.mkv", codec = "H.265"))
        assertEquals("H.265", panel(files)["编码"])
    }

    @Test
    fun `文件名没写编码时不出现编码行`() {
        assertTrue("编码" !in panel(listOf(file("a.mkv"))))
    }

    @Test
    fun `传入兼容性结论时显示兼容性行，空则不显示`() {
        val withCompat = panel(listOf(file("a.mkv")), compatibility = "可正常播放")
        assertEquals("可正常播放", withCompat["兼容性"])
        assertTrue("兼容性" !in panel(listOf(file("a.mkv"))))
        assertTrue("兼容性" !in panel(listOf(file("a.mkv")), compatibility = "  "))
    }
}
