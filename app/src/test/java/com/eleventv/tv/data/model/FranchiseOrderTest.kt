package com.eleventv.tv.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 「系列」内故事线排序的数据源 [LibraryEntry.storyLineNumber] 行为契约。
 *
 * 锁死两条 2.1.50 修过的关键行为：
 * 1. 只认 "Episode N"（星战正传 I~IX），不认 Part / Chapter——
 *    哈利波特的「死亡圣器 Part 1/2」绝不能被当成剧情线序号（2.1.49 曾因此把 7 部排乱）。
 * 2. 阿拉伯数字与罗马数字（I~IX）都能转 int；title 与 originalTitle 任一字段命中即可。
 */
class FranchiseOrderTest {

    private fun entry(originalTitle: String? = null, title: String? = null) =
        LibraryEntry(id = "x", kind = MediaKind.MOVIE, rawTitle = "x",
            originalTitle = originalTitle, title = title)

    @Test
    fun starWarsEpisodesExtractRoman() {
        assertEquals(4, entry(originalTitle = "Star Wars: Episode IV - A New Hope").storyLineNumber)
        assertEquals(5, entry(originalTitle = "Star Wars: Episode V - The Empire Strikes Back").storyLineNumber)
        assertEquals(9, entry(originalTitle = "Star Wars: Episode IX - The Rise of Skywalker").storyLineNumber)
    }

    @Test
    fun starWarsEpisodesExtractArabic() {
        assertEquals(1, entry(originalTitle = "Star Wars: Episode 1 - The Phantom Menace").storyLineNumber)
        assertEquals(3, entry(originalTitle = "Star Wars: Episode 3 - Revenge of the Sith").storyLineNumber)
    }

    @Test
    fun hallowPartNotTreatedAsStoryLine() {
        // 死亡圣器分两部，"Part 1/2" 不是剧情线序号，必须为 null（退化到上映年 + 片名）
        assertNull(entry(originalTitle = "Harry Potter and the Deathly Hallows - Part 1").storyLineNumber)
        assertNull(entry(originalTitle = "Harry Potter and the Deathly Hallows - Part 2").storyLineNumber)
    }

    @Test
    fun ordinaryMoviesWithoutEpisodeAreNull() {
        assertNull(entry(originalTitle = "Alien").storyLineNumber)
        assertNull(entry(originalTitle = "Harry Potter and the Philosopher's Stone").storyLineNumber)
        assertNull(entry(originalTitle = "Avengers: Endgame").storyLineNumber)
    }

    @Test
    fun fallsBackToTitleFieldWhenOriginalMissing() {
        // 老数据 originalTitle 没刮到、只有本地化 title 时，从 title 提取
        assertEquals(6, entry(originalTitle = null, title = "Star Wars: Episode VI - Return of the Jedi").storyLineNumber)
    }

    @Test
    fun chapterNotTreatedAsStoryLine() {
        // "chapter" 同样不作数（避免误伤），只有 "episode" 生效
        assertNull(entry(originalTitle = "A Star Story Chapter 2").storyLineNumber)
    }
}
