package com.eleventv.tv.data.search

import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 搜索页纯逻辑的 JVM 单测。
 *
 * 遥控器上的筛选/排序分支没法在电视上一个个手动验，全靠这里兜住。
 * [initialsOf] 的映射按参数注入：JVM 侧用纯函数版验证「拼音首字母串拼接」逻辑，
 * 设备侧才接 [IcuCharInitial]（android.icu，JVM 没有）。
 */
class SearchMatcherTest {

    private fun entry(
        id: String,
        kind: MediaKind = MediaKind.MOVIE,
        title: String = "",
        year: Int? = null,
        rating: Double? = null,
        addedAt: Long = 0L,
        genres: List<String> = emptyList(),
    ) = LibraryEntry(
        id = id,
        kind = kind,
        rawTitle = title,
        title = title,
        year = year,
        rating = rating,
        addedAt = addedAt,
        genres = genres,
    )

    /** 不带拼音首字母的索引（相当于「标题里没汉字」的库）。 */
    private fun indexOf(
        entries: List<LibraryEntry>,
        mapping: (String) -> String = { "" },
    ): SearchIndex = SearchIndex.build(entries, mapping)

    // ---------------- 筛选 ----------------

    @Test
    fun kindFiltersByEffectiveKind() {
        val movie = entry("m", MediaKind.MOVIE)
        val series = entry("s", MediaKind.SERIES)
        val list = listOf(series, movie)
        val result = filterAndSort(list, SearchCriteria(kind = MediaKind.MOVIE), indexOf(list))
        assertEquals(listOf(movie), result)
    }

    @Test
    fun allKindKeepsEverything() {
        val a = entry("a", MediaKind.MOVIE)
        val b = entry("b", MediaKind.SERIES)
        val list = listOf(a, b)
        val result = filterAndSort(list, SearchCriteria(kind = null), indexOf(list))
        assertEquals(2, result.size)
    }

    @Test
    fun genreFilterKeepsOnlyMatching() {
        val action = entry("1", genres = listOf("动作", "科幻"))
        val drama = entry("2", genres = listOf("剧情"))
        val list = listOf(drama, action)
        val result = filterAndSort(list, SearchCriteria(genre = "动作"), indexOf(list))
        assertEquals(listOf(action), result)
    }

    @Test
    fun decadeFilterMatchesYearBucket() {
        val recent = entry("r", year = 2024)
        val older = entry("o", year = 2019)
        val noYear = entry("n", year = null)
        val list = listOf(recent, older, noYear)
        val result = filterAndSort(list, SearchCriteria(decade = 2020), indexOf(list))
        // 无年份的条目不参与年代筛选
        assertEquals(listOf(recent), result)
    }

    @Test
    fun queryMatchesPinyinInitialsWhenInjected() {
        // 「三体」的拼音首字母串注入成 "st"；「流浪地球」注入成 "lg"
        val mapping: (String) -> String = { title ->
            when (title) {
                "三体" -> "st"
                "流浪地球" -> "lg"
                else -> title
            }
        }
        val sanyiti = entry("a", title = "三体")
        val liulang = entry("b", title = "流浪地球")
        val list = listOf(sanyiti, liulang)
        val index = indexOf(list, mapping)

        val hits = filterAndSort(list, SearchCriteria(query = "st"), index)
        assertEquals(listOf(sanyiti), hits)

        val none = filterAndSort(list, SearchCriteria(query = "zz"), index)
        assertTrue(none.isEmpty())
    }

    @Test
    fun queryEmptyMatchesAll() {
        val a = entry("a", title = "X")
        val b = entry("b", title = "Y")
        val list = listOf(a, b)
        val result = filterAndSort(list, SearchCriteria(query = ""), indexOf(list))
        assertEquals(2, result.size)
    }

    @Test
    fun queryIsCaseInsensitive() {
        val e = entry("a", title = "Blade Runner")
        val list = listOf(e)
        val result = filterAndSort(list, SearchCriteria(query = "BLADE"), indexOf(list))
        assertEquals(listOf(e), result)
    }

    // ---------------- 索引 ----------------

    @Test
    fun `索引只算一遍——连续输入不重复转写`() {
        var calls = 0
        val mapping: (String) -> String = { calls++; "st" }
        val list = (1..20).map { entry("e$it", title = "三体 $it") }

        val index = indexOf(list, mapping)
        assertEquals("建索引时每条标题算一次", 20, calls)

        // 连续输入 5 个不同关键词：索引已缓存，映射一次都不该再被调用
        for (q in listOf("s", "st", "st1", "st2", "x")) {
            filterAndSort(list, SearchCriteria(query = q), index)
        }
        assertEquals("敲字阶段不应再触发任何拼音转写", 20, calls)
    }

    @Test
    fun `索引缺条目时退回标题字面匹配`() {
        val old = entry("old", title = "旧片")
        val index = indexOf(listOf(old))
        // 新加入库、还没重建索引的条目
        val fresh = entry("new", title = "Arrival")
        val result = filterAndSort(listOf(fresh), SearchCriteria(query = "arr"), index)
        assertEquals(listOf(fresh), result)
    }

    @Test
    fun `索引串同时包含显示名与原始文件名`() {
        val e = LibraryEntry(
            id = "x",
            kind = MediaKind.MOVIE,
            rawTitle = "The.Matrix.1999.1080p",
            title = "黑客帝国",
        )
        val index = indexOf(listOf(e), { title -> if (title == "黑客帝国") "hkdg" else "" })
        // 拼音首字母
        assertEquals(listOf(e), filterAndSort(listOf(e), SearchCriteria(query = "hkdg"), index))
        // 原始文件名（英文）也要能命中：很多片没刮到中文名
        assertEquals(
            listOf(e),
            filterAndSort(listOf(e), SearchCriteria(query = "matrix"), index),
        )
    }

    // ---------------- 排序 ----------------

    @Test
    fun sortByRatingDescending() {
        val low = entry("low", rating = 5.0)
        val high = entry("high", rating = 9.0)
        val none = entry("none", rating = null)
        val list = listOf(none, low, high)
        val result = filterAndSort(list, SearchCriteria(sort = SortMode.RATING), indexOf(list))
        // 无评分的排最后；有评分的高分在前
        assertEquals(listOf(high, low, none), result)
    }

    @Test
    fun sortByLatestRelease() {
        val old = entry("old", year = 2005)
        val new = entry("new", year = 2025)
        val unknown = entry("unknown", year = null)
        val list = listOf(old, unknown, new)
        val result = filterAndSort(list, SearchCriteria(sort = SortMode.LATEST_RELEASE), indexOf(list))
        // 年份新的在前，无年份排最后
        assertEquals(listOf(new, old, unknown), result)
    }

    @Test
    fun sortByLatestAddedDescending() {
        val older = entry("o", addedAt = 100L)
        val newer = entry("n", addedAt = 200L)
        val list = listOf(older, newer)
        val result = filterAndSort(list, SearchCriteria(sort = SortMode.LATEST_ADDED), indexOf(list))
        assertEquals(listOf(newer, older), result)
    }

    // ---------------- 选项来源 ----------------

    @Test
    fun genreChoicesMostFrequentFirst() {
        val a = entry("a", genres = listOf("动作"))
        val b = entry("b", genres = listOf("动作", "剧情"))
        val c = entry("c", genres = listOf("动作", "喜剧"))
        val d = entry("d", genres = listOf("剧情"))
        val choices = genreChoices(listOf(a, b, c, d))
        assertEquals("动作", choices.first())
        assertTrue(choices.containsAll(listOf("剧情", "喜剧")))
    }

    @Test
    fun decadeChoicesDescendingAndNoYearExcluded() {
        val a = entry("a", year = 2024)
        val b = entry("b", year = 2019)
        val c = entry("c", year = null)
        val decades = decadeChoices(listOf(a, b, c))
        assertEquals(listOf(2020, 2010), decades)
    }

    @Test
    fun initialsOfConcatenatesPerChar() {
        // 自定义映射：每个汉字取首字母
        val mapping: (Char) -> String = { ch -> when (ch) { '三' -> "s"; '体' -> "t"; else -> ch.toString() } }
        assertEquals("st", initialsOf("三体", mapping))
    }

    @Test
    fun `字符级缓存让重复汉字只映射一次`() {
        var calls = 0
        val cached = CachedCharMapping { ch ->
            calls++
            when (ch) {
                '三' -> "s"
                '体' -> "t"
                else -> ch.toString()
            }
        }
        assertEquals("stst", initialsOf("三体三体", cached::invoke))
        assertEquals("同一汉字在整库中只转写一次", 2, calls)
        assertEquals(2, cached.size)
    }

    @Test
    fun `空占位索引仍可按标题字面匹配`() {
        val e = entry("a", title = "Blade Runner")
        val result = filterAndSort(listOf(e), SearchCriteria(query = "blade"), SearchIndex.EMPTY)
        assertEquals(listOf(e), result)
    }

    @Test
    fun filterAndSortCombinesKindAndQuery() {
        val sanyiti = entry("a", MediaKind.MOVIE, title = "三体")
        val sanyitidrama = entry("b", MediaKind.SERIES, title = "三体")
        val list = listOf(sanyiti, sanyitidrama)
        val index = indexOf(list) { if (it == "三体") "st" else it }
        val result = filterAndSort(
            list,
            SearchCriteria(kind = MediaKind.MOVIE, query = "st"),
            index,
        )
        assertEquals(listOf(sanyiti), result)
    }
}
