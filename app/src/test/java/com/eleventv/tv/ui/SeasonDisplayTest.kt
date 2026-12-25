package com.eleventv.tv.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SeasonDisplayTest {

    @Test
    fun 特别篇排最后其余按季号升序() {
        assertEquals(listOf(1, 2, 3, 0), SeasonDisplay.ordered(listOf(0, 2, 1, 3)))
        assertEquals(listOf(1, 2), SeasonDisplay.ordered(listOf(2, 1)))
        assertEquals(listOf(0), SeasonDisplay.ordered(listOf(0)))
        assertEquals(emptyList<Int>(), SeasonDisplay.ordered(emptyList()))
    }

    @Test
    fun 只有特别篇时也排得出来() {
        assertEquals(listOf(0), SeasonDisplay.ordered(listOf(0, 0)))
    }

    @Test
    fun 第0季识别为特别篇() {
        assertTrue(SeasonDisplay.isSpecials(0))
        assertFalse(SeasonDisplay.isSpecials(1))
    }

    @Test
    fun 正片季排除特别篇() {
        assertEquals(listOf(1, 2), SeasonDisplay.regular(listOf(0, 1, 2)))
        assertEquals(emptyList<Int>(), SeasonDisplay.regular(listOf(0)))
    }

    @Test
    fun 集号角标特别篇用SP前缀() {
        assertEquals("SP01", SeasonDisplay.episodeBadge(seasonNumber = 0, episodeNumber = 1, seasonCount = 2))
        assertEquals("SP12", SeasonDisplay.episodeBadge(seasonNumber = 0, episodeNumber = 12, seasonCount = 3))
        assertEquals("SP", SeasonDisplay.episodeBadge(seasonNumber = 0, episodeNumber = 0, seasonCount = 2))
        // 特别篇不带季前缀，也不受多季影响
        assertEquals("SP01", SeasonDisplay.episodeBadge(seasonNumber = 0, episodeNumber = 1, seasonCount = 1))
    }

    @Test
    fun 集号角标普通季保持原样() {
        assertEquals("E03", SeasonDisplay.episodeBadge(seasonNumber = 1, episodeNumber = 3, seasonCount = 1))
        assertEquals("S2E03", SeasonDisplay.episodeBadge(seasonNumber = 2, episodeNumber = 3, seasonCount = 2))
        assertEquals("Sp", SeasonDisplay.episodeBadge(seasonNumber = 1, episodeNumber = 0, seasonCount = 1))
        assertEquals("S2Sp", SeasonDisplay.episodeBadge(seasonNumber = 2, episodeNumber = 0, seasonCount = 2))
    }

    @Test
    fun 多集文件角标带范围() {
        assertEquals("E01-02", SeasonDisplay.episodeBadge(1, 1, 1, episodeTo = 2))
        assertEquals("S2E03-04", SeasonDisplay.episodeBadge(2, 3, 2, episodeTo = 4))
        assertEquals("SP01-02", SeasonDisplay.episodeBadge(0, 1, 2, episodeTo = 2))
        // 终点不大于起点或无终点时保持单集样式
        assertEquals("E01", SeasonDisplay.episodeBadge(1, 1, 1, episodeTo = 1))
        assertEquals("E01", SeasonDisplay.episodeBadge(1, 1, 1, episodeTo = null))
        // 0 号集不带范围
        assertEquals("Sp", SeasonDisplay.episodeBadge(1, 0, 1, episodeTo = 2))
    }
}
