package com.eleventv.tv.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** [TimeAgo] 单测：相对时间的分档边界。 */
class TimeAgoTest {

    private val now = 1_000_000_000_000L

    @Test
    fun `不足一分钟显示刚刚`() {
        assertEquals("刚刚", TimeAgo.format(now, now - 59_000L))
        assertEquals("刚刚", TimeAgo.format(now, now))
    }

    @Test
    fun `分钟档`() {
        assertEquals("1 分钟前", TimeAgo.format(now, now - 60_000L))
        assertEquals("59 分钟前", TimeAgo.format(now, now - 59 * 60_000L))
    }

    @Test
    fun `小时档`() {
        assertEquals("1 小时前", TimeAgo.format(now, now - 60 * 60_000L))
        assertEquals("23 小时前", TimeAgo.format(now, now - 23 * 60 * 60_000L))
    }

    @Test
    fun `天档`() {
        assertEquals("1 天前", TimeAgo.format(now, now - 24 * 60 * 60_000L))
        assertEquals("29 天前", TimeAgo.format(now, now - 29L * 24 * 60 * 60_000L))
    }

    @Test
    fun `月档`() {
        assertEquals("1 个月前", TimeAgo.format(now, now - 30L * 24 * 60 * 60_000L))
        assertEquals("3 个月前", TimeAgo.format(now, now - 90L * 24 * 60 * 60_000L))
    }

    @Test
    fun `没有时间戳返回空串由 UI 决定文案`() {
        assertEquals("", TimeAgo.format(now, 0L))
        assertEquals("", TimeAgo.format(now, -1L))
    }

    @Test
    fun `未来时间也按刚刚处理不产生负数`() {
        assertEquals("刚刚", TimeAgo.format(now, now + 10_000L))
    }
}
