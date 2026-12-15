package com.eleventv.tv.data.scrape

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 刮削写回的「严格语言」规则回归用例。
 *
 * 用户反馈：英文刮削后部分剧集的季简介仍残留中文。根因是旧逻辑在新结果为空时
 * `ifEmpty { entry.seasonOverviews }` / `?: entry.overview` 回填了上次（中文）的旧文案。
 * 决策是「严格按语言，没就空着」——详情结果里该语言没有的文案就清空，但请求失败
 * 的季（没拿到响应）不能被误清。
 */
class ScrapeMergeTest {

    @Test
    fun `严格模式下新文案为空会清掉旧语言文案`() {
        assertNull(mergeLocalizedText("中文旧简介", null, strict = true))
        assertNull(mergeLocalizedText("中文旧简介", "   ", strict = true))
    }

    @Test
    fun `严格模式下新文案非空直接覆盖`() {
        assertEquals("English overview", mergeLocalizedText("中文旧简介", "English overview", strict = true))
    }

    @Test
    fun `非严格模式保持只填空语义`() {
        assertEquals("中文旧简介", mergeLocalizedText("中文旧简介", null, strict = false))
        // 空白串视为没有，不能把已有简介盖成空
        assertEquals("中文旧简介", mergeLocalizedText("中文旧简介", "", strict = false))
        assertEquals("新简介", mergeLocalizedText("旧简介", "新简介", strict = false))
        assertNull(mergeLocalizedText(null, null, strict = false))
    }

    @Test
    fun `严格模式季简介全空且季已成功拉取时清空`() {
        val merged = mergeSeasonOverviews(
            previous = mapOf(1 to "第一季中文简介"),
            fresh = emptyMap(),
            fetchedSeasons = setOf(1),
            strict = true,
        )
        assertEquals(emptyMap<Int, String>(), merged)
    }

    @Test
    fun `严格模式只替换成功拉取的季、请求失败的季保留旧值`() {
        val merged = mergeSeasonOverviews(
            previous = mapOf(1 to "第一季中文", 2 to "第二季中文"),
            fresh = mapOf(1 to "Season 1 English"),
            fetchedSeasons = setOf(1),
            strict = true,
        )
        assertEquals(mapOf(1 to "Season 1 English", 2 to "第二季中文"), merged)
    }

    @Test
    fun `严格模式已拉取但该季无简介时清掉该季旧值`() {
        val merged = mergeSeasonOverviews(
            previous = mapOf(1 to "第一季中文", 2 to "第二季中文"),
            fresh = mapOf(2 to "Season 2 English"),
            fetchedSeasons = setOf(1, 2),
            strict = true,
        )
        assertEquals(mapOf(2 to "Season 2 English"), merged)
    }

    @Test
    fun `非严格模式季简介新结果为空沿用旧值`() {
        val previous = mapOf(1 to "第一季中文")
        assertEquals(
            previous,
            mergeSeasonOverviews(previous, emptyMap(), setOf(1), strict = false),
        )
        val fresh = mapOf(1 to "Season 1")
        assertEquals(fresh, mergeSeasonOverviews(previous, fresh, setOf(1), strict = false))
    }
}
