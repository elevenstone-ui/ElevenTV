package com.eleventv.tv.data.scan

import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [mergeEntries] 的回归用例：同名不同写法、同 TMDB id 的条目强制合并。 */
class ScannerMergeTest {

    private fun file(id: String): MediaFile = MediaFile(
        id = id, serverId = "s1", share = "media",
        path = "/x/$id", fileName = "$id.mkv",
    )

    private fun entry(
        id: String,
        rawTitle: String,
        title: String? = null,
        tmdbId: Int? = null,
        files: List<MediaFile> = emptyList(),
        scrapedAt: Long = 0L,
    ) = LibraryEntry(
        id = id, kind = MediaKind.SERIES, rawTitle = rawTitle,
        title = title, tmdbId = tmdbId, files = files,
        addedAt = 0L, scrapedAt = scrapedAt,
    )

    @Test
    fun `同 TMDB id 的两条不同前缀合并成一条`() {
        // 蓝色星球（前缀不带 2）和 蓝色星球2（前缀带 2）都刮到同一部剧
        val a = entry("idA", "蓝色星球", "蓝色星球", tmdbId = 123, files = listOf(file("f1")), scrapedAt = 100L)
        val b = entry("idB", "蓝色星球2", "蓝色星球", tmdbId = 123, files = listOf(file("f2")), scrapedAt = 200L)
        val merged = mergeEntries(listOf(a, b))
        assertEquals(1, merged.size)
        val m = merged.single()
        assertEquals(listOf("f1", "f2"), m.files.map { it.id })
        assertEquals(123, m.tmdbId)
        assertTrue(m.id.isNotBlank())
    }

    @Test
    fun `没有 TMDB id 时归一化剧名兜底合并`() {
        // 两条都没刮到 TMDB（tmdbId=null），但剧名归一化后相同 → 靠兜底并
        val a = entry("idA", "蓝色星球", null, tmdbId = null, files = listOf(file("f1")))
        val b = entry("idB", "蓝色星球2", null, tmdbId = null, files = listOf(file("f2")))
        val merged = mergeEntries(listOf(a, b))
        assertEquals(1, merged.size)
    }

    @Test
    fun `不同剧不误并`() {
        val a = entry("idA", "蓝色星球", "蓝色星球", tmdbId = 1, files = listOf(file("f1")))
        val b = entry("idB", "地球脉动", "地球脉动", tmdbId = 2, files = listOf(file("f2")))
        val merged = mergeEntries(listOf(a, b))
        assertEquals(2, merged.size)
    }

    @Test
    fun `单条与空列表原样返回`() {
        val a = entry("idA", "蓝色星球")
        assertEquals(listOf(a), mergeEntries(listOf(a)))
        assertEquals(emptyList<LibraryEntry>(), mergeEntries(emptyList()))
    }

    @Test
    fun `任一条被锁定则合并结果也锁定`() {
        val a = entry("idA", "蓝色星球", "蓝色星球", tmdbId = 1).copy(matchLocked = true)
        val b = entry("idB", "蓝色星球2", "蓝色星球", tmdbId = 1)
        val m = mergeEntries(listOf(a, b)).single()
        assertTrue(m.matchLocked)
    }

    // ---------------- 电影：续集不能被吞成一条 ----------------

    private fun movie(id: String, rawTitle: String, tmdbId: Int, fileName: String, year: Int) = LibraryEntry(
        id = id,
        kind = MediaKind.MOVIE,
        rawTitle = rawTitle,
        title = "电锯惊魂",
        year = year,
        tmdbId = tmdbId,
        files = listOf(
            MediaFile(
                id = "f-$id",
                serverId = "s1",
                share = "media",
                path = "Movie/$fileName/$fileName",
                fileName = fileName,
            ),
        ),
        addedAt = 0L,
        scrapedAt = 100L,
    )

    @Test
    fun `电影同 tmdbId 但年份不同不合并`() {
        // 真机现场：Saw / Saw.II / Saw.III 全被刮成 tmdbId 176，三个文件挤在一个条目里，
        // 只能播到第一部。年份签名不同 → 必须各留一条。
        val a = movie("a", "Saw 2004 REMASTERED", 176, "Saw.2004.REMASTERED.1080p.mkv", 2004)
        val b = movie("b", "Saw II", 176, "Saw.II.2005.1080p.mkv", 2005)
        val c = movie("c", "Saw III", 176, "Saw.III.2006.1080p.mkv", 2006)
        assertEquals(3, mergeEntries(listOf(a, b, c)).size)
    }

    @Test
    fun `电影同 tmdbId 同年份仍合并`() {
        // 同一部片的重复拷贝（不同压制/不同目录）该收拢，否则库里会出现两条一样的片
        val a = movie("a", "Saw", 176, "Saw.2004.1080p.mkv", 2004)
        val b = movie("b", "Saw", 176, "Saw.2004.BluRay.mkv", 2004)
        assertEquals(1, mergeEntries(listOf(a, b)).size)
    }
}
