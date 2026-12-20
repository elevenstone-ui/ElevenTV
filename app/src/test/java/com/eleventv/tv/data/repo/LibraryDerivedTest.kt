package com.eleventv.tv.data.repo

import com.eleventv.tv.data.model.CastMember
import com.eleventv.tv.data.model.Franchise
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * 媒体库派生索引单测（2.3.9 / 审查 P2-6 表 P2-6）。
 *
 * 把原先散在 LocalRepository 各查询里的筛选/排序规则逐条对照钉住：
 * 类型桶排序、首页前 16 截断、标签/演员不区分大小写与影剧分离、系列分组与排序、
 * 最近添加的预排序（addedAt 倒序 + id 升序 + 过滤无文件条目）。
 */
class LibraryDerivedTest {

    private fun file(id: String) = MediaFile(
        id = id,
        serverId = "nas",
        share = "media",
        path = "/media/$id.mkv",
        fileName = "$id.mkv",
    )

    private fun entry(
        id: String,
        kind: MediaKind = MediaKind.MOVIE,
        addedAt: Long = 0L,
        files: Int = 1,
        genres: List<String> = emptyList(),
        cast: List<String> = emptyList(),
        franchise: String? = null,
        poster: String? = null,
        year: Int? = null,
        title: String? = null,
    ) = LibraryEntry(
        id = id,
        kind = kind,
        rawTitle = title ?: id,
        year = year,
        files = List(files) { file("$id-$it") },
        addedAt = addedAt,
        title = title,
        posterUrl = poster,
        genres = genres,
        cast = cast.map { CastMember(name = it) },
        franchise = franchise,
    )

    @Test
    fun `titlesOf sorts by addedAt desc within kind`() {
        val d = LibraryDerived(
            listOf(
                entry("m1", addedAt = 10),
                entry("s1", kind = MediaKind.SERIES, addedAt = 30),
                entry("m2", addedAt = 30),
                entry("m3", addedAt = 20),
            ),
        )
        assertEquals(listOf("m2", "m3", "m1"), d.titlesOf(MediaKind.MOVIE).map { it.id })
        assertEquals(listOf("s1"), d.titlesOf(MediaKind.SERIES).map { it.id })
        assertTrue(d.titlesOf(MediaKind.VARIETY).isEmpty())
    }

    @Test
    fun `home top keeps only the 16 most recently added per kind`() {
        val movies = (1..20).map { entry("m$it", addedAt = it.toLong()) }
        val d = LibraryDerived(movies)
        val top = d.homeTopByKind.getValue(MediaKind.MOVIE)
        assertEquals(16, top.size)
        assertEquals((20 downTo 5).map { "m$it" }, top.map { it.id })
    }

    @Test
    fun `genre titles are case insensitive, deduped per entry and split by movie or series`() {
        val d = LibraryDerived(
            listOf(
                entry("m1", addedAt = 10, genres = listOf("Sci-Fi", "sci-fi", "Action")),
                entry("m2", addedAt = 20, genres = listOf("SCI-FI")),
                entry("s1", kind = MediaKind.SERIES, addedAt = 30, genres = listOf("sci-fi")),
            ),
        )
        assertEquals(
            listOf("m2", "m1"),
            d.titlesOfGenre(" sci-fi ", moviesOnly = true).map { it.id },
        )
        assertEquals(
            "同一条目里大小写重复的标签只能出现一次",
            2,
            d.titlesOfGenre("Sci-Fi", moviesOnly = true).size,
        )
        assertEquals(listOf("s1"), d.titlesOfGenre("SCI-FI", moviesOnly = false).map { it.id })
        assertTrue("空查询返回空", d.titlesOfGenre("  ", moviesOnly = true).isEmpty())
        assertTrue(d.titlesOfGenre("Comedy", moviesOnly = true).isEmpty())
    }

    @Test
    fun `cast titles are case insensitive and split by movie or series`() {
        val d = LibraryDerived(
            listOf(
                entry("m1", addedAt = 10, cast = listOf("Tom Hanks", "tom hanks")),
                entry("m2", addedAt = 20, cast = listOf("TOM HANKS")),
                entry("s1", kind = MediaKind.SERIES, addedAt = 30, cast = listOf("Tom Hanks")),
            ),
        )
        assertEquals(listOf("m2", "m1"), d.titlesOfCast("tom hanks", moviesOnly = true).map { it.id })
        assertEquals(2, d.titlesOfCast("Tom Hanks", moviesOnly = true).size)
        assertEquals(listOf("s1"), d.titlesOfCast("TOM HANKS", moviesOnly = false).map { it.id })
        assertTrue(d.titlesOfCast(" ", moviesOnly = true).isEmpty())
    }

    @Test
    fun `franchises group movies and pick newest poster then sort by name`() {
        val d = LibraryDerived(
            listOf(
                entry("a1", addedAt = 10, franchise = " 异形 ", poster = null),
                entry("a2", addedAt = 30, franchise = "异形", poster = "p2"),
                entry("a3", addedAt = 20, franchise = "异形", poster = "p3"),
                entry("b1", addedAt = 5, franchise = "Matrix", poster = "pm"),
                entry("s1", kind = MediaKind.SERIES, addedAt = 99, franchise = "异形", poster = "ps"),
            ),
        )
        assertEquals(
            listOf(Franchise(name = "Matrix", count = 1, posterUrl = "pm"), Franchise(name = "异形", count = 3, posterUrl = "p2")),
            d.franchises,
        )
    }

    @Test
    fun `franchise locked poster overrides newest member and marks locked`() {
        val d = LibraryDerived(
            listOf(
                entry("a1", addedAt = 10, franchise = "异形", poster = "p1")
                    .copy(franchisePosterUrl = "https://img/locked.jpg", franchisePosterLocked = true),
                entry("a2", addedAt = 20, franchise = "异形", poster = "p2"),
            ),
        )
        val locked = d.franchises.single()
        assertEquals("https://img/locked.jpg", locked.posterUrl)
        assertTrue(locked.posterLocked)

        val plain = LibraryDerived(
            listOf(
                entry("a1", addedAt = 10, franchise = "异形", poster = "p1"),
                entry("a2", addedAt = 20, franchise = "异形", poster = "p2"),
            ),
        ).franchises.single()
        assertEquals("p2", plain.posterUrl)
        assertFalse(plain.posterLocked)
    }

    @Test
    fun `franchise titles follow story number then year then numeric suffix then title`() {
        val d = LibraryDerived(
            listOf(
                // storyLineNumber 由标题里的 "Episode N" 推导（星战正传/前传的集序）
                entry("star1", franchise = "Star", year = 1999, title = "Star Wars: Episode I"),
                entry("star2", franchise = "Star", year = 1980, title = "Star Wars: Episode II"),
                entry("alien1", franchise = "异形", year = 1979, title = "异形"),
                entry("alien2", franchise = "异形", year = 1986, title = "异形2"),
                entry("alien10", franchise = "异形", year = 2012, title = "异形10"),
                entry("alienX", franchise = "异形", title = "异形X"),
                entry("other", franchise = "别的", title = "别的"),
                entry("series", kind = MediaKind.SERIES, franchise = "异形", title = "异形剧"),
            ),
        )
        assertEquals(listOf("star1", "star2"), d.titlesOfFranchise("star").map { it.id })
        // 全部无故事线序号：按年升序（未识别年份的放最后），同一年再比尾编号数值与片名
        assertEquals(
            listOf("alien1", "alien2", "alien10", "alienX"),
            d.titlesOfFranchise(" 异形 ").map { it.id },
        )
        assertTrue(d.titlesOfFranchise("").isEmpty())
        assertTrue(d.titlesOfFranchise("不存在").isEmpty())
        assertNull("剧集不进入系列", d.titlesOfFranchise("异形").firstOrNull { it.id == "series" })
    }

    @Test
    fun `recent entries skip empty files and tie-break by id`() {
        val d = LibraryDerived(
            listOf(
                entry("b", addedAt = 10),
                entry("a", addedAt = 10),
                entry("c", addedAt = 30),
                entry("empty", addedAt = 40, files = 0),
            ),
        )
        // 与 HomeFeed.recentlyAdded 的排序键一致：addedAt 倒序、同刻 id 升序
        assertEquals(listOf("c", "a", "b"), d.recentEntries.map { it.id })
    }

    /** 2.4.4（审查 #2）：系列名带首尾空格时，系列列表与 titlesOfFranchise 的 key 必须一致 */
    @Test
    fun `franchise bucket keys are trimmed like franchise list and lookup`() {
        val d = LibraryDerived(
            listOf(
                entry("a1", addedAt = 10, franchise = " 异形 "),
                entry("a2", addedAt = 20, franchise = "异形"),
            ),
        )
        assertEquals("异形", d.franchises.single().name)
        assertEquals(2, d.franchises.single().count)
        assertEquals(setOf("a1", "a2"), d.titlesOfFranchise("异形").map { it.id }.toSet())
        assertEquals(setOf("a1", "a2"), d.titlesOfFranchise(" 异形 ").map { it.id }.toSet())
    }

    /** 2.4.4（审查 #10）：标签/演员索引固定 Locale.ROOT，不受土耳其语等默认 Locale 影响 */
    @Test
    fun `genre and cast indexes ignore default locale`() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val d = LibraryDerived(
                listOf(
                    entry(
                        "m1",
                        addedAt = 10,
                        genres = listOf("Sci-Fi"),
                        cast = listOf("Nick Fury"),
                    ),
                ),
            )
            assertEquals(listOf("m1"), d.titlesOfGenre("sci-fi", moviesOnly = true).map { it.id })
            assertEquals(listOf("m1"), d.titlesOfGenre("SCI-FI", moviesOnly = true).map { it.id })
            assertEquals(listOf("m1"), d.titlesOfCast("nick fury", moviesOnly = true).map { it.id })
            assertEquals(listOf("m1"), d.titlesOfCast("NICK FURY", moviesOnly = true).map { it.id })
        } finally {
            Locale.setDefault(previous)
        }
    }
}
