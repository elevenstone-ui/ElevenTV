package com.eleventv.tv.data.iptv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 直播页预览栏 EPG 选取逻辑（二分查找 + tvgId 匹配回退）的纯逻辑单测。 */
class EpgPreviewTest {

    private fun p(title: String, start: Long, end: Long, channel: String = "c") =
        EpgProgram(channel = channel, title = title, startMillis = start, endMillis = end)

    @Test
    fun `pick finds current and next programme`() {
        val list = listOf(p("A", 0, 100), p("B", 100, 200), p("C", 200, 300))
        val pick = EpgPreview.pick(list, 150)
        assertEquals("B", pick.now?.title)
        assertEquals("C", pick.next?.title)
    }

    @Test
    fun `pick at exact start puts programme in now not next`() {
        val list = listOf(p("A", 0, 100), p("B", 100, 200))
        val pick = EpgPreview.pick(list, 100)
        assertEquals("B", pick.now?.title)
        assertNull(pick.next)
    }

    @Test
    fun `pick at exact end treats programme as finished`() {
        val list = listOf(p("A", 0, 100), p("B", 200, 300))
        val pick = EpgPreview.pick(list, 100)
        assertNull("100 已经是 A 的结束时刻，算空档", pick.now)
        assertEquals("B", pick.next?.title)
    }

    @Test
    fun `pick before first programme gives only next`() {
        val pick = EpgPreview.pick(listOf(p("A", 100, 200)), 50)
        assertNull(pick.now)
        assertEquals("A", pick.next?.title)
    }

    @Test
    fun `pick after all programmes gives nothing`() {
        val pick = EpgPreview.pick(listOf(p("A", 0, 100)), 500)
        assertNull(pick.now)
        assertNull(pick.next)
    }

    @Test
    fun `pick on empty or null list gives nothing`() {
        assertNull(EpgPreview.pick(null, 10).now)
        assertNull(EpgPreview.pick(emptyList(), 10).now)
        assertNull(EpgPreview.pick(emptyList(), 10).next)
    }

    @Test
    fun `pick works on large list binary search`() {
        // 1000 条连续节目，定位到第 500 条
        val list = (0 until 1000).map { p("P$it", it * 100L, (it + 1) * 100L) }
        val pick = EpgPreview.pick(list, 50_050L)
        assertEquals("P500", pick.now?.title)
        assertEquals("P501", pick.next?.title)
    }

    // ---- tvgId 匹配回退（审查 P2-2） ----

    @Test
    fun `channelPrograms matches exact id first`() {
        val epg = mapOf("cctv1" to listOf(p("A", 0, 100, "cctv1")))
        assertEquals("A", EpgPreview.channelPrograms(epg, "cctv1")?.single()?.title)
    }

    @Test
    fun `channelPrograms falls back to case insensitive and country suffix`() {
        val epg = mapOf("CCTV1" to listOf(p("A", 0, 100, "CCTV1")))
        assertEquals("A", EpgPreview.channelPrograms(epg, "cctv1")?.single()?.title)

        // M3U 常见 tvg-id="cctv1.cn"，XMLTV 是 channel id="cctv1"
        val epg2 = mapOf("cctv1" to listOf(p("B", 0, 100, "cctv1")))
        assertEquals("B", EpgPreview.channelPrograms(epg2, "cctv1.cn")?.single()?.title)

        // 反过来：XMLTV 带后缀，M3U 不带
        val epg3 = mapOf("CCTV1.cn" to listOf(p("C", 0, 100, "CCTV1.cn")))
        assertEquals("C", EpgPreview.channelPrograms(epg3, "cctv1")?.single()?.title)
    }

    @Test
    fun `channelPrograms returns null for unmatched or blank id`() {
        val epg = mapOf("cctv1" to listOf(p("A", 0, 100, "cctv1")))
        assertNull(EpgPreview.channelPrograms(epg, "cctv2"))
        assertNull(EpgPreview.channelPrograms(epg, ""))
        assertNull(EpgPreview.channelPrograms(epg, null))
        assertNull(EpgPreview.channelPrograms(emptyMap(), "cctv1"))
    }
}
