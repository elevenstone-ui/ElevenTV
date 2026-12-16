package com.eleventv.tv.data.iptv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * XMLTV（EPG）解析纯逻辑的 JVM 单测。
 *
 * 直接灌一段样例 XMLTV 进 [XmltvParser.parse] / [XmltvParser.parseDvbDateTime] 断言结果，
 * 不起真机、不碰真网（同 [M3UParserTest] 的套路）。重点钉住：
 * - programme 子树解析（title / desc / category / episode-num / 时间 / 时长）
 * - 按频道 tvgId 聚合、每频道内按开始时间升序
 * - DVB 紧凑时间戳与 ISO 8601 时间戳、时区偏移换算
 * - 脏数据（缺 channel、坏时间）不炸、保留已解析部分
 */
class XmltvParserTest {

    private val sampleXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <tv>
          <channel id="cctv1">
            <display-name>CCTV-1</display-name>
          </channel>
          <programme start="20261216080000 +0800" stop="20261216090000 +0800" channel="cctv1">
            <title lang="zh">朝闻天下</title>
            <desc lang="zh">每日早间新闻</desc>
            <category lang="zh">新闻</category>
            <episode-num>20261216</episode-num>
          </programme>
          <programme start="20261216090000 +0800" stop="20261216100000 +0800" channel="cctv1">
            <title lang="zh">新闻袋袋领</title>
            <desc lang="zh">生活资讯</desc>
          </programme>
          <programme start="20261216070000 +0800" stop="20261216080000 +0800" channel="cctv1">
            <title lang="zh">新闻早班车</title>
          </programme>
        </tv>
    """.trimIndent()

    @Test
    fun `programme fields parse and are grouped by channel`() {
        val byChannel = XmltvParser.parse(sampleXml)
        val cctv = byChannel["cctv1"] ?: error("缺少 cctv1")
        assertEquals(3, cctv.size)
        // 同一频道内按开始时间升序：早班车(07:00) 应在最前
        assertEquals("新闻早班车", cctv[0].title)
        assertEquals("朝闻天下", cctv[1].title)
        assertEquals("新闻袋袋领", cctv[2].title)

        val first = cctv[1]
        assertEquals("每日早间新闻", first.description)
        assertEquals("新闻", first.category)
        assertEquals("20261216", first.episode)
    }

    @Test
    fun `programme duration is computed from start and stop`() {
        val first = XmltvParser.parse(sampleXml)["cctv1"]?.get(1)!!
        // 08:00→09:00 一小时
        assertEquals(3600, first.lengthSec)
        assertEquals(3600_000L, first.durationMs)
    }

    @Test
    fun `multiple channels each keep their own list`() {
        val xml = """
            <tv>
              <programme start="20261216080000 +0800" stop="20261216090000 +0800" channel="a">
                <title>A1</title>
              </programme>
              <programme start="20261216080000 +0800" stop="20261216090000 +0800" channel="b">
                <title>B1</title>
              </programme>
            </tv>
        """.trimIndent()
        val byChannel = XmltvParser.parse(xml)
        assertEquals(2, byChannel.size)
        assertEquals("A1", byChannel["a"]!!.single().title)
        assertEquals("B1", byChannel["b"]!!.single().title)
    }

    @Test
    fun `programme without a channel is skipped`() {
        val xml = """
            <tv>
              <programme start="20261216080000 +0800" stop="20261216090000 +0800">
                <title>no channel</title>
              </programme>
              <programme start="20261216080000 +0800" stop="20261216090000 +0800" channel="ok">
                <title>good</title>
              </programme>
            </tv>
        """.trimIndent()
        val byChannel = XmltvParser.parse(xml)
        assertTrue(byChannel.containsKey("ok"))
        // 无 channel 的节目不应进任何桶
        assertEquals(1, byChannel.values.sumOf { it.size })
    }

    @Test
    fun `blank and malformed input returns empty`() {
        assertTrue(XmltvParser.parse("").isEmpty())
        assertTrue(XmltvParser.parse("   ").isEmpty())
        // 不闭合的 XML：保留已解析到的部分，不抛
        assertTrue(XmltvParser.parse("<tv><programme start=\"20261216080000 +0800\"").isEmpty())
    }

    @Test
    fun `unrelated elements between programmes do not break the stream`() {
        // channel 元素夹在 programme 之间：流式解析要跳过，不影响节目收集
        val xml = """
            <tv>
              <channel id="x"><display-name>X</display-name></channel>
              <programme start="20261216080000 +0800" stop="20261216090000 +0800" channel="x">
                <title>P1</title>
              </programme>
            </tv>
        """.trimIndent()
        val byChannel = XmltvParser.parse(xml)
        assertEquals("P1", byChannel["x"]!!.single().title)
    }

    // ---- 时间戳解析（DVB 紧凑 + 时区偏移换算）----

    /** 与 [XmltvParser] 内部一致的 UTC 毫秒基准（month 从 1 起）。 */
    private fun utc(year: Int, month1based: Int, day: Int, h: Int = 0, m: Int = 0, s: Int = 0): Long =
        java.time.LocalDateTime.of(year, month1based, day, h, m, s)
            .atZone(java.time.ZoneOffset.UTC)
            .toInstant()
            .toEpochMilli()

    @Test
    fun `dvb compact timestamp with +0800 converts to UTC`() {
        // 2026-12-16 08:00:00 +0800 = 00:00:00 UTC
        assertEquals(utc(2026, 12, 16, 0, 0, 0), XmltvParser.parseDvbDateTime("20261216080000 +0800"))
    }

    @Test
    fun `dvb compact timestamp with -0500 shifts forward in UTC`() {
        // 2026-12-16 15:00:00 -0500 = 20:00:00 UTC
        assertEquals(utc(2026, 12, 16, 20, 0, 0), XmltvParser.parseDvbDateTime("20261216150000 -0500"))
    }

    @Test
    fun `iso 8601 timestamp with colon offset parses`() {
        assertEquals(utc(2026, 12, 16, 0, 0, 0), XmltvParser.parseDvbDateTime("2026-12-16T08:00:00+08:00"))
    }

    @Test
    fun `iso timestamp with Z is UTC`() {
        assertEquals(utc(2026, 12, 16, 0, 30, 0), XmltvParser.parseDvbDateTime("2026-12-16T00:30:00Z"))
    }

    @Test
    fun `garbage timestamp returns zero`() {
        assertEquals(0L, XmltvParser.parseDvbDateTime("not a date"))
        assertEquals(0L, XmltvParser.parseDvbDateTime(""))
        assertEquals(0L, XmltvParser.parseDvbDateTime(null))
    }

    @Test
    fun `timestamp without offset uses device time zone`() {
        // 审查 P1-1：无时区的时间戳按设备时区解释（以前按 UTC，东八区整体偏 8 小时）
        val expected = java.time.LocalDateTime.of(2026, 12, 16, 8, 0, 0)
            .atZone(java.time.ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
        assertEquals(expected, XmltvParser.parseDvbDateTime("2026-12-16T08:00:00"))
        assertEquals(expected, XmltvParser.parseDvbDateTime("20261216080000"))
    }

    @Test
    fun `parse from reader matches parse from string`() {
        // 流式入口（Http.getWithMetaParsed 用）与字符串入口结果一致
        assertEquals(XmltvParser.parse(sampleXml), XmltvParser.parse(sampleXml.reader()))
    }

    @Test
    fun `truncated xml keeps programmes parsed before the break`() {
        val truncated = """
            <tv>
              <programme start="20261216080000 +0800" stop="20261216090000 +0800" channel="cctv1">
                <title>完整一条</title>
              </programme>
              <programme start="20261216090000 +0800" stop="20261216100000 +0800" channel="cctv1">
                <title>半截
        """.trimIndent()
        val byChannel = XmltvParser.parse(truncated)
        assertEquals(1, byChannel["cctv1"]?.size)
        assertEquals("完整一条", byChannel["cctv1"]?.single()?.title)
    }

    @Test
    fun `reader io failure is rethrown instead of returning partial result`() {
        // 审查 P0-4：断流 / 超限是「读流失败」，必须上抛让上层丢弃半截结果；
        // 以前一吞了之会被 EpgService 当成成功结果写进缓存。
        val src = ("<tv><programme start=\"20261216080000 +0800\" stop=\"20261216090000 +0800\" " +
            "channel=\"c\"><title>t</title></programme><programme channel=\"c\">").toCharArray()
        val failing = object : java.io.Reader() {
            private var pos = 0
            override fun read(cbuf: CharArray, off: Int, len: Int): Int {
                if (pos >= src.size) throw java.io.IOException("断流")
                val n = minOf(len, src.size - pos)
                System.arraycopy(src, pos, cbuf, off, n)
                pos += n
                return n
            }
            override fun close() = Unit
        }
        var thrown: java.io.IOException? = null
        try {
            XmltvParser.parse(failing)
        } catch (e: java.io.IOException) {
            thrown = e
        }
        assertTrue("读流失败必须上抛 IOException", thrown != null)
    }

    @Test
    fun `overlong description is truncated`() {
        val longDesc = "长".repeat(500)
        val xml = """
            <tv>
              <programme start="20261216080000 +0800" stop="20261216090000 +0800" channel="cctv1">
                <title>长简介</title>
                <desc>$longDesc</desc>
              </programme>
            </tv>
        """.trimIndent()
        val p = XmltvParser.parse(xml)["cctv1"]!!.single()
        assertTrue("简介应被截断到 200 字左右，实际 ${p.description.length}", p.description.length <= 201)
        assertTrue(p.description.startsWith("长"))
    }
}
