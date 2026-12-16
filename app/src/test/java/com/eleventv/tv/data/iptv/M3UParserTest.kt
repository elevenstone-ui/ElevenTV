package com.eleventv.tv.data.iptv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M3U 解析纯逻辑的 JVM 单测。
 *
 * 直接灌一段样例 M3U 文本进 [M3UParser.parseM3U] 断言结果，不起真机、不碰真网。
 * 重点钉住：属性两种写法（引号 / 裸值）、值带空格、缺属性兜底、id 稳定。
 */
class M3UParserTest {

    @Test
    fun `full attributes parse name logo group language`() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 tvg-id="CCTV1.official" tvg-name="CCTV-1" tvg-logo="https://logo.cctv.com/cctv1.png" group-title="China",CCTV-1
            http://example.com/cctv1.m3u8
        """.trimIndent()

        val channels = M3UParser.parseM3U(m3u)
        assertEquals(1, channels.size)
        val c = channels[0]
        assertEquals("CCTV-1", c.name)
        assertEquals("https://logo.cctv.com/cctv1.png", c.logo)
        assertEquals("China", c.group)
        assertEquals("", c.language)
        assertEquals("http://example.com/cctv1.m3u8", c.url)
        // EPG 匹配靠它：M3U 的 tvg-id 就是 XMLTV programme 的 channel 属性
        assertEquals("CCTV1.official", c.tvgId)
    }

    @Test
    fun `missing tvg-id defaults to empty`() {
        val m3u = """
            #EXTINF:-1 tvg-name="CCTV-1" ,CCTV-1
            http://example.com/cctv1.m3u8
        """.trimIndent()

        val c = M3UParser.parseM3U(m3u).single()
        assertEquals("CCTV-1", c.name)
        assertEquals("", c.tvgId)
    }

    @Test
    fun `tvg-name overrides the trailing title`() {
        // 逗号后台名和 tvg-name 不一致时，以 tvg-name 为准（更可信）
        val m3u = """
            #EXTINF:-1 tvg-name="CCTV1" tvg-logo="",CCTV 综合
            http://example.com/cctv1.m3u8
        """.trimIndent()

        val c = M3UParser.parseM3U(m3u).single()
        assertEquals("CCTV1", c.name)
    }

    @Test
    fun `trailing title used when no tvg-name`() {
        val m3u = """
            #EXTINF:-1 tvg-logo="https://a/b.png" group-title="News & More",Bloomberg TV
            http://example.com/b.m3u8
        """.trimIndent()

        val c = M3UParser.parseM3U(m3u).single()
        assertEquals("Bloomberg TV", c.name)
        // group 值里带空格与 &，裸值写法要完整取到
        assertEquals("News & More", c.group)
    }

    @Test
    fun `unquoted value stops at next space`() {
        // 裸值（不带引号）到下一个空格为止：属性之间本就空格分隔，裸值若吞空格会误吞台名。
        // 值含空格应写成带引号（见 trailing title 测试里的 "News & More"）。
        val m3u = """
            #EXTINF:-1 group-title=International,World Channel
            http://example.com/w.m3u8
        """.trimIndent()

        val c = M3UParser.parseM3U(m3u).single()
        assertEquals("International", c.group)
    }

    @Test
    fun `bare stream url with no extinf gets a fallback name`() {
        val m3u = """
            #EXTM3U
            http://example.com/mystery.m3u8
        """.trimIndent()

        val c = M3UParser.parseM3U(m3u).single()
        // 没有 EXTINF 时，流 URL 自身作为兜底名字收进来，不丢频道
        assertEquals("http://example.com/mystery.m3u8", c.name)
    }

    @Test
    fun `extinf without a following url is dropped`() {
        // EXTINF 后紧跟另一条注释行（没有流 URL），不应产生幽灵频道
        val m3u = """
            #EXTINF:-1 ,NoUrl
            #EXTVLLOP
        """.trimIndent()

        val channels = M3UParser.parseM3U(m3u)
        assertTrue(channels.isEmpty())
    }

    @Test
    fun `blank input returns empty`() {
        assertTrue(M3UParser.parseM3U("").isEmpty())
        assertTrue(M3UParser.parseM3U("   \n  ").isEmpty())
    }

    @Test
    fun `multiple channels keep order`() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 ,One
            http://a/one.m3u8
            #EXTINF:-1 ,Two
            http://a/two.m3u8
            #EXTINF:-1 ,Three
            http://a/three.m3u8
        """.trimIndent()

        val names = M3UParser.parseM3U(m3u).map { it.name }
        assertEquals(listOf("One", "Two", "Three"), names)
    }

    @Test
    fun `channel id is stable for same name and url`() {
        val a = M3UParser.channelId("CCTV-1", "http://example.com/cctv1.m3u8")
        val b = M3UParser.channelId("CCTV-1", "http://example.com/cctv1.m3u8")
        val c = M3UParser.channelId("CCTV-2", "http://example.com/cctv1.m3u8")
        assertEquals(a, b)
        assertFalse(a == c)
        assertEquals(16, a.length)
    }

    @Test
    fun `parsed channel id equals channelId helper`() {
        val m3u = """
            #EXTINF:-1 ,Channel
            http://a/c.m3u8
        """.trimIndent()
        val parsed = M3UParser.parseM3U(m3u).single()
        assertEquals(M3UParser.channelId("Channel", "http://a/c.m3u8"), parsed.id)
    }

    @Test
    fun `duplicate same-name-same-url across groups is deduped`() {
        // iptv-org 里同一台（台名+流URL 相同）常出现在多个 group-title 下，
        // 解析出的 id 会撞。下游 UI 拿 id 当 LazyColumn 的 key，撞 key 会崩。
        // 去重后只保留首次出现的那一条（首现的 group 信息），不产生重复 key。
        val m3u = """
            #EXTM3U
            #EXTINF:-1 group-title="News",BBC
            http://example.com/bbc.m3u8
            #EXTINF:-1 group-title="Sports",BBC
            http://example.com/bbc.m3u8
            #EXTINF:-1 ,Sky
            http://example.com/sky.m3u8
        """.trimIndent()

        val channels = M3UParser.parseM3U(m3u)
        assertEquals(2, channels.size)
        // 同一台两条只留首现
        assertEquals("News", channels[0].group)
        // key 唯一
        val ids = channels.map { it.id }.toSet()
        assertEquals(2, ids.size)
    }

    @Test
    fun `vlc entry directives do not wipe the extinf metadata`() {
        // 回归点：VLC / Kodi 导出的列表普遍是
        //   #EXTINF → #EXTVLCOPT → 流地址
        // 早期实现对「非 #EXTINF 的 # 行」一刀切清空暂存，于是整条元数据被丢掉，
        // 流地址行走兜底分支把 URL 自己当台名——用户看到一串 http 地址当频道名。
        val m3u = """
            #EXTM3U
            #EXTINF:-1 tvg-logo="http://x/1.png" group-title="新闻",测试台A
            #EXTVLCOPT:http-user-agent=Mozilla/5.0
            http://example.com/a.m3u8
        """.trimIndent()

        val c = M3UParser.parseM3U(m3u).single()
        assertEquals("测试台A", c.name)
        assertEquals("新闻", c.group)
        assertEquals("http://x/1.png", c.logo)
        assertEquals("http://example.com/a.m3u8", c.url)
    }

    @Test
    fun `extgrp between extinf and url supplies the group`() {
        // #EXTGRP 是「条目级」指令：它本该提供分组，不能被当成「下一段开始」把整条清掉。
        val m3u = """
            #EXTM3U
            #EXTINF:-1 ,测试台B
            #EXTGRP:体育
            http://example.com/b.m3u8
        """.trimIndent()

        val c = M3UParser.parseM3U(m3u).single()
        assertEquals("测试台B", c.name)
        assertEquals("体育", c.group)
    }

    @Test
    fun `kodiprop does not drop the channel either`() {
        val m3u = """
            #EXTINF:-1 group-title="影视",测试台C
            #KODIPROP:inputstream.adaptive.license_type=clearkey
            http://example.com/c.m3u8
        """.trimIndent()

        val c = M3UParser.parseM3U(m3u).single()
        assertEquals("测试台C", c.name)
        assertEquals("影视", c.group)
    }

    @Test
    fun `unknown directive still resets pending so urls do not cross-match`() {
        // 反向保护：真正「分段开始」类的未知指令仍要清空暂存，
        // 否则下一条裸流地址会被错配到上一条 EXTINF 的台名下。
        val m3u = """
            #EXTINF:-1 ,NoUrlChannel
            #EXT-X-SOMETHING
            http://example.com/orphan.m3u8
        """.trimIndent()

        val c = M3UParser.parseM3U(m3u).single()
        // 兜底分支：台名回落到 URL 自身，而不是被错认成 NoUrlChannel
        assertEquals("http://example.com/orphan.m3u8", c.name)
    }

    @Test
    fun `html error page lines are not turned into channels`() {
        // 源站挂了返回 200 HTML 错误页：以前每个非注释行都成假频道，现在应解析为空
        val html = """
            <!DOCTYPE html>
            <html>
            <body>
            <h1>502 Bad Gateway</h1>
            </body>
            </html>
        """.trimIndent()
        assertTrue(M3UParser.parseM3U(html).isEmpty())

        // 裸流地址（带 scheme 或绝对路径）兜底仍保留
        assertEquals(1, M3UParser.parseM3U("http://example.com/a.m3u8").size)
        assertEquals(1, M3UParser.parseM3U("/media/live/ch1.m3u8").size)
    }
}
