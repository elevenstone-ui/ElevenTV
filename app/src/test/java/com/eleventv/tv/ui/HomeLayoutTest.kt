package com.eleventv.tv.ui

import com.eleventv.tv.data.model.CardType
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.Row
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeLayoutTest {

    private fun kindRow(kind: MediaKind) = Row(
        id = kind.name.lowercase(),
        title = kind.name,
        cardType = CardType.Poster,
        items = emptyList(),
        kind = kind,
    )

    private val allRows = listOf(
        Row(id = "recent", title = "最近添加"),
        kindRow(MediaKind.MOVIE),
        kindRow(MediaKind.SERIES),
        kindRow(MediaKind.ANIME),
        kindRow(MediaKind.VARIETY),
    )

    @Test
    fun 默认顺序是电影剧集动漫综艺() {
        assertEquals(
            listOf(MediaKind.MOVIE, MediaKind.SERIES, MediaKind.ANIME, MediaKind.VARIETY),
            HomeLayout.orderedKinds(emptyList()),
        )
    }

    @Test
    fun 自定义顺序生效且漏掉的类型按默认顺序补齐() {
        assertEquals(
            listOf(MediaKind.SERIES, MediaKind.MOVIE, MediaKind.ANIME, MediaKind.VARIETY),
            HomeLayout.orderedKinds(listOf("series", "movie")),
        )
    }

    @Test
    fun 不认识的键被忽略() {
        assertEquals(
            listOf(MediaKind.ANIME, MediaKind.MOVIE, MediaKind.SERIES, MediaKind.VARIETY),
            HomeLayout.orderedKinds(listOf("bogus", "anime", "anime")),
        )
    }

    @Test
    fun 隐藏的栏目不出现在可见列表里() {
        assertEquals(
            listOf(MediaKind.MOVIE, MediaKind.ANIME),
            HomeLayout.visibleKinds(emptyList(), listOf("series", "variety")),
        )
    }

    @Test
    fun apply保留非类型行在最前并按设置重排与过滤() {
        val rows = HomeLayout.apply(
            allRows,
            order = listOf("variety", "series", "movie", "anime"),
            hidden = listOf("movie"),
        )
        assertEquals(listOf("recent", "variety", "series", "anime"), rows.map { it.id })
    }

    @Test
    fun apply在全部隐藏时只剩非类型行() {
        val rows = HomeLayout.apply(
            allRows,
            order = emptyList(),
            hidden = listOf("movie", "series", "anime", "variety"),
        )
        assertEquals(listOf("recent"), rows.map { it.id })
    }

    @Test
    fun setVisible开关隐藏列表() {
        val hidden = HomeLayout.setVisible(emptyList(), MediaKind.SERIES, visible = false)
        assertEquals(listOf("series"), hidden)
        // 重复隐藏不会出现两条
        assertEquals(listOf("series"), HomeLayout.setVisible(hidden, MediaKind.SERIES, visible = false))
        assertEquals(emptyList<String>(), HomeLayout.setVisible(hidden, MediaKind.SERIES, visible = true))
    }

    @Test
    fun move上移下移交换相邻可见栏目() {
        val up = HomeLayout.move(emptyList(), emptyList(), MediaKind.SERIES, -1)
        assertEquals(listOf("series", "movie", "anime", "variety"), up)
        val down = HomeLayout.move(up, emptyList(), MediaKind.MOVIE, 1)
        assertEquals(listOf("series", "anime", "movie", "variety"), down)
    }

    @Test
    fun move跳过隐藏栏目() {
        // 隐藏剧集后，动漫上移应与电影交换，而不是和隐藏的剧集交换
        val order = listOf("movie", "series", "anime", "variety")
        val moved = HomeLayout.move(order, listOf("series"), MediaKind.ANIME, -1)
        assertEquals(listOf("anime", "series", "movie", "variety"), moved)
    }

    @Test
    fun move到边界原样返回() {
        val order = listOf("series", "movie", "anime", "variety")
        assertEquals(order, HomeLayout.move(order, emptyList(), MediaKind.SERIES, -1))
        assertEquals(order, HomeLayout.move(order, emptyList(), MediaKind.VARIETY, 1))
        assertEquals(order, HomeLayout.move(order, emptyList(), MediaKind.SERIES, 0))
    }
}
