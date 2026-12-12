package com.eleventv.tv.ui

import com.eleventv.tv.data.model.MediaFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [TechFacts] 单测：面板只允许出现真实读到的值。 */
class TechFactsTest {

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
        assertEquals("2 小时 46 分", TechFacts.duration((2 * 60 + 46) * 60_000L))
    }

    @Test
    fun `整小时不写零分`() {
        assertEquals("3 小时", TechFacts.duration(3 * 60 * 60_000L))
    }

    @Test
    fun `不足一小时只写分钟`() {
        assertEquals("45 分钟", TechFacts.duration(45 * 60_000L))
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
        val facts = TechFacts.panel(
            listOf(file("dune.mkv", size = 8_400_000_000L, duration = (2 * 60 + 46) * 60_000L)),
        )
        val map = facts.associate { it.label to it.value }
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
        val map = TechFacts.panel(files).associate { it.label to it.value }
        assertEquals("2 个", map["文件"])
        assertEquals("2.0 GB", map["合计大小"])
        assertEquals("45 分钟", map["单集时长"])
    }

    @Test
    fun `读不到的项直接不出现而不是写未知`() {
        val facts = TechFacts.panel(listOf(file("a.mkv")))
        val labels = facts.map { it.label }
        // 没有 size / duration / quality，就该只剩容器
        assertEquals(listOf("容器"), labels)
        assertTrue(facts.none { it.value.contains("未知") })
    }

    @Test
    fun `服务器名非空时才显示来源`() {
        val withName = TechFacts.panel(listOf(file()), serverName = "客厅 NAS")
        assertTrue(withName.any { it.label == "媒体来源" && it.value == "客厅 NAS" })

        val blank = TechFacts.panel(listOf(file()), serverName = "  ")
        assertTrue(blank.none { it.label == "媒体来源" })
    }

    @Test
    fun `没有文件时面板为空`() {
        assertTrue(TechFacts.panel(emptyList()).isEmpty())
    }

    @Test
    fun `画质取第一个非空值`() {
        val files = listOf(file("a.mkv", quality = null), file("b.mkv", quality = "2160p"))
        val map = TechFacts.panel(files).associate { it.label to it.value }
        assertEquals("2160p", map["画质"])
    }

    @Test
    fun `编码取第一个非空值`() {
        val files = listOf(file("a.mkv", codec = null), file("b.mkv", codec = "H.265"))
        val map = TechFacts.panel(files).associate { it.label to it.value }
        assertEquals("H.265", map["编码"])
    }

    @Test
    fun `文件名没写编码时不出现编码行`() {
        val facts = TechFacts.panel(listOf(file("a.mkv")))
        assertTrue(facts.none { it.label == "编码" })
    }
}
