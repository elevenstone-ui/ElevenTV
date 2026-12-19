package com.eleventv.tv.data.repo

import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaKind
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [libraryContentChanged] 单测（2.3.10 / 审查 四.2 / F-29）：扫描后无内容变化不触发整库备份。
 */
class LibraryContentChangedTest {

    private fun entry(id: String, title: String = id, addedAt: Long = 1L) = LibraryEntry(
        id = id,
        kind = MediaKind.MOVIE,
        rawTitle = title,
        addedAt = addedAt,
    )

    @Test
    fun `identical content yields false even when order differs`() {
        val a = listOf(entry("a", addedAt = 2), entry("b", addedAt = 1))
        val b = listOf(entry("b", addedAt = 1), entry("a", addedAt = 2))
        assertFalse("内容相同仅顺序不同不应触发整库备份", libraryContentChanged(a, b))
        assertFalse(libraryContentChanged(a, a))
    }

    @Test
    fun `added removed or modified entries yield true`() {
        val base = listOf(entry("a"), entry("b"))
        assertTrue(libraryContentChanged(base, base + entry("c")))
        assertTrue(libraryContentChanged(base, listOf(entry("a"))))
        assertTrue(libraryContentChanged(base, listOf(entry("a"), entry("b", title = "改过"))))
    }
}
