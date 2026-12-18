package com.eleventv.tv.data.nfo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** NFO 解析：只认用得到的字段，坏文件不抛异常。 */
class NfoParserTest {

    @Test
    fun `解析电影 NFO 的常用字段`() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <movie>
              <title>流浪地球</title>
              <originaltitle>The Wandering Earth</originaltitle>
              <year>2019</year>
              <plot>太阳即将毁灭，人类带着地球一起逃亡。</plot>
              <rating>7.9</rating>
              <runtime>125 min</runtime>
              <genre>科幻</genre>
              <genre>灾难</genre>
              <actor><name>吴京</name><role>刘培强</role><thumb>https://img/a.jpg</thumb></actor>
              <actor><name>屈楚萧</name><role>刘启</role></actor>
              <thumb aspect="poster">https://img/poster.jpg</thumb>
              <fanart><thumb>https://img/backdrop.jpg</thumb></fanart>
              <set><name>流浪地球系列</name></set>
              <uniqueid type="tmdb" default="true">535167</uniqueid>
              <uniqueid type="imdb">tt7605074</uniqueid>
              <uniqueid type="douban">26266893</uniqueid>
            </movie>
        """.trimIndent()

        val parsed = NfoParser.parse(xml)
        assertTrue(parsed is ParsedNfo.Movie)
        val meta = (parsed as ParsedNfo.Movie).meta
        assertEquals("流浪地球", meta.title)
        assertEquals("The Wandering Earth", meta.originalTitle)
        assertEquals(2019, meta.year)
        assertEquals("太阳即将毁灭，人类带着地球一起逃亡。", meta.overview)
        assertEquals(7.9, meta.rating!!, 0.0001)
        assertEquals(125, meta.runtimeMin)
        assertEquals(listOf("科幻", "灾难"), meta.genres)
        assertEquals(2, meta.cast.size)
        assertEquals("刘培强", meta.cast[0].character)
        assertEquals("https://img/a.jpg", meta.cast[0].profileUrl)
        assertEquals("https://img/poster.jpg", meta.posterUrl)
        assertEquals("https://img/backdrop.jpg", meta.backdropUrl)
        assertEquals("流浪地球系列", meta.franchise)
        assertEquals(535167, meta.tmdbId)
        assertEquals("tt7605074", meta.imdbId)
        assertEquals("26266893", meta.doubanId)
    }

    @Test
    fun `支持新版 ratings 结构与百分制评分`() {
        val xml = """
            <movie>
              <title>测试</title>
              <ratings><rating><value>85</value></rating></ratings>
              <premiered>2021-05-01</premiered>
              <tmdbid>123</tmdbid>
            </movie>
        """.trimIndent()
        val meta = (NfoParser.parse(xml) as ParsedNfo.Movie).meta
        assertEquals(8.5, meta.rating!!, 0.0001)
        assertEquals(2021, meta.year)
        assertEquals(123, meta.tmdbId)
    }

    @Test
    fun `解析剧集 NFO`() {
        val xml = """
            <tvshow>
              <title>三体</title>
              <year>2023</year>
              <plot>纳米材料专家被卷入一场科学危机。</plot>
              <thumb aspect="poster">https://img/tv.jpg</thumb>
            </tvshow>
        """.trimIndent()
        val parsed = NfoParser.parse(xml)
        assertTrue(parsed is ParsedNfo.TvShow)
        val meta = (parsed as ParsedNfo.TvShow).meta
        assertEquals("三体", meta.title)
        assertEquals("https://img/tv.jpg", meta.posterUrl)
    }

    @Test
    fun `解析单集 NFO`() {
        val xml = """
            <episodedetails>
              <title>第一集</title>
              <season>2</season>
              <episode>5</episode>
              <plot>本集简介</plot>
              <rating>8.2</rating>
              <thumb>https://img/still.jpg</thumb>
            </episodedetails>
        """.trimIndent()
        val ep = (NfoParser.parse(xml) as ParsedNfo.Episode).episode
        assertEquals("第一集", ep.title)
        assertEquals(2, ep.season)
        assertEquals(5, ep.episode)
        assertEquals("本集简介", ep.overview)
        assertEquals(8.2, ep.rating!!, 0.0001)
        assertEquals("https://img/still.jpg", ep.stillUrl)
    }

    @Test
    fun `本地相对图片路径与非法 XML 都被忽略`() {
        val rel = NfoParser.parse(
            "<movie><title>片</title><thumb>poster.jpg</thumb></movie>",
        ) as ParsedNfo.Movie
        assertNull(rel.meta.posterUrl)
        assertEquals("片", rel.meta.title)

        assertEquals(ParsedNfo.Unknown, NfoParser.parse("<movie><title>坏文件"))
        assertEquals(ParsedNfo.Unknown, NfoParser.parse(""))
        assertEquals(ParsedNfo.Unknown, NfoParser.parse("<unknown><title>x</title></unknown>"))
    }

    @Test
    fun `拒绝带 DOCTYPE 的外部实体`() {
        val xxe = """
            <?xml version="1.0"?>
            <!DOCTYPE movie [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
            <movie><title>&xxe;</title></movie>
        """.trimIndent()
        // 不能解析出实体内容；整体按无法识别处理
        assertEquals(ParsedNfo.Unknown, NfoParser.parse(xxe))
    }

    @Test
    fun `拒绝递归实体膨胀与外部参数实体`() {
        val laughs = """
            <?xml version="1.0"?>
            <!DOCTYPE movie [
              <!ENTITY a "ha">
              <!ENTITY b "&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;">
              <!ENTITY c "&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;">
            ]>
            <movie><title>&c;</title></movie>
        """.trimIndent()
        assertEquals(ParsedNfo.Unknown, NfoParser.parse(laughs))

        val externalDtd = """
            <?xml version="1.0"?>
            <!DOCTYPE movie SYSTEM "file:///etc/passwd">
            <movie><title>坏文档</title></movie>
        """.trimIndent()
        assertEquals(ParsedNfo.Unknown, NfoParser.parse(externalDtd))
    }

    @Test
    fun `XInclude 不会读取外部文件内容`() {
        val xinclude = """
            <movie xmlns:xi="http://www.w3.org/2001/XInclude">
              <title><xi:include href="file:///etc/passwd" parse="text"/></title>
            </movie>
        """.trimIndent()
        val parsed = NfoParser.parse(xinclude)
        if (parsed is ParsedNfo.Movie) {
            val title = parsed.meta.title.orEmpty()
            assertTrue("不能读出外部文件内容：$title", !title.contains("root:"))
        }
    }
}
