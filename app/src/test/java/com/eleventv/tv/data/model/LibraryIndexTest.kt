package com.eleventv.tv.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 钉住 [indexEntriesById]——`entry(id)` 从线性扫改成 O(1) 点查后的语义。
 *
 * 值得测的不是「HashMap 能不能查」，而是两条**容易在重构中丢掉的旧语义**：
 * 1. 重复 id 保留**先出现的**那个（旧实现是 `firstOrNull`）；
 * 2. 查不到返回 null（旧实现也是 null），不能退化成抛异常。
 *
 * 空库也要能建索引：`LocalRepository` 启动时在 `init` 里就会发布一次空快照。
 */
class LibraryIndexTest {

    private fun entry(id: String, rawTitle: String = "片名") = LibraryEntry(
        id = id,
        kind = MediaKind.MOVIE,
        rawTitle = rawTitle,
    )

    @Test
    fun `空库建索引不崩且查不到`() {
        val index = indexEntriesById(emptyList())
        assertTrue("空库索引应为空表", index.isEmpty())
        assertNull(index["anything"])
    }

    @Test
    fun `正常库按 id 直接命中`() {
        val a = entry("a", "第一部")
        val b = entry("b", "第二部")
        val index = indexEntriesById(listOf(a, b))
        assertEquals(2, index.size)
        assertEquals("第一部", index["a"]?.rawTitle)
        assertEquals("第二部", index["b"]?.rawTitle)
    }

    @Test
    fun `查不到的 id 返回 null 而不是最近似项`() {
        val index = indexEntriesById(listOf(entry("a"), entry("b")))
        assertNull(index["c"])
        // 前缀相同也不能命中：点查必须精确
        assertNull(index["a "])
    }

    @Test
    fun `重复 id 保留先出现的那个——与旧 firstOrNull 语义一致`() {
        val first = entry("dup", "先出现的")
        val second = entry("dup", "后出现的")
        val index = indexEntriesById(listOf(first, second))
        assertEquals("重复 id 只能留一个", 1, index.size)
        assertEquals("先出现的", index["dup"]?.rawTitle)
    }

    @Test
    fun `一千条的顺序不影响命中`() {
        val many = (1..1000).map { entry("id$it", "片$it") }
        val index = indexEntriesById(many)
        assertEquals(1000, index.size)
        assertEquals("片1", index["id1"]?.rawTitle)
        assertEquals("片500", index["id500"]?.rawTitle)
        assertEquals("片1000", index["id1000"]?.rawTitle)
    }
}
