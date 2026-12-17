package com.eleventv.tv.data.search

import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaKind
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 搜索页的纯逻辑：过滤、排序、首字母匹配。
 *
 * 全在这里而不在 UI 层，是为了能跑 JVM 单测——遥控器上的筛选/排序分支
 * 没法在电视上一个个手动验，只能靠测试兜住。
 *
 * [charInitial] 把一个字符映射成它的「首字母」（用于首字母搜索）。
 * 默认 [DefaultCharInitial] 走系统 ICU 的汉字转拼音，设备侧才有；
 * JVM 单测注入纯函数版，避免 android.jar 的 stub 返回值把测试搞挂。
 */
data class SearchCriteria(
    val kind: MediaKind? = null,          // null = 全部
    val genre: String? = null,            // null = 不限类型
    val decade: Int? = null,              // null = 不限年代；如 2020 表示 2020-2029
    val query: String = "",               // 首字母搜索串（字母/数字）
    val sort: SortMode = SortMode.LATEST_ADDED,
)

enum class SortMode {
    /** 按入库时间（addedAt）从新到旧 */
    LATEST_ADDED,
    /** 按上映年份从新到旧，无年份的排最后 */
    LATEST_RELEASE,
    /** 按评分从高到低，无评分的排最后 */
    RATING,
}

/**
 * 检索索引：把每个条目的「可匹配串」提前算好，敲字时只做 `contains`。
 *
 * ## 为什么必须预计算
 *
 * 检索串里含拼音首字母，而首字母要把标题**逐字**过一遍 ICU 转写
 * （[IcuCharInitial] → `Transliterator`）。整库几千条 × 每部标题七八个字，
 * 就是每次输入几万次转写。原来 `filterAndSort` 在过滤闭包里现算，
 * 等于**每敲一个字都把全库重转一遍**，遥控器上打字会明显掉帧（大库尤甚）。
 *
 * 索引按「媒体库快照」重建：媒体库不变时（正常浏览、连续输入）零重复计算，
 * 只有扫描出新库才重建一次。小写与拼接也一并预计算，避免每帧几万次字符串分配。
 *
 * 索引按 [LibraryEntry.id] 存；查不到 id 时（比如刚加进库还没重建索引）退回按
 * 标题字面现算，保证功能不因此失效，只是少了拼音匹配。
 */
class SearchIndex private constructor(private val haystacks: Map<String, String>) {

    /** 该条目的检索串（已小写）。 */
    fun haystackOf(entry: LibraryEntry): String = haystacks[entry.id] ?: buildString {
        append(entry.displayTitle.lowercase(Locale.ROOT)).append(' ')
        append(entry.rawTitle.lowercase(Locale.ROOT))
    }

    companion object {
        /**
         * @param initialsOf 标题 → 首字母串。设备侧传「逐字 ICU 映射」的包装，
         *        单测直接注入完整串（"三体" → "st"）。
         */
        fun build(entries: List<LibraryEntry>, initialsOf: (String) -> String): SearchIndex {
            val map = HashMap<String, String>(entries.size * 2)
            for (e in entries) {
                map[e.id] = buildString {
                    append(e.displayTitle.lowercase(Locale.ROOT)).append(' ')
                    append(e.rawTitle.lowercase(Locale.ROOT)).append(' ')
                    append(initialsOf(e.displayTitle).lowercase(Locale.ROOT))
                }
            }
            return SearchIndex(map)
        }

        /**
         * 空占位索引：索引在后台线程构建期间先用它顶着。
         *
         * 查不到条目时 [SearchIndex.haystackOf] 会退回按标题字面匹配（不走拼音），
         * 所以首帧不会因为索引未就绪而整页空白；索引就绪后重组即可补上拼音命中。
         */
        val EMPTY = SearchIndex(emptyMap())
    }
}

/**
 * 过滤并排序。
 *
 * [index] 必须由调用方缓存（媒体库不变就别重建）：它承载着拼音首字母这类
 * 「一次算、多次用」的结果，每次输入重建就退回旧实现的性能。
 */
fun filterAndSort(
    entries: List<LibraryEntry>,
    c: SearchCriteria,
    index: SearchIndex,
): List<LibraryEntry> {
    // 小写化提到循环外：原来每个条目都要把同一个 query 转一次小写
    val q = c.query.lowercase(Locale.ROOT)
    val filtering = q.isNotBlank()
    val base = entries.filter { e ->
        if (c.kind != null && e.effectiveKind != c.kind) return@filter false
        if (c.genre != null && e.genres.none { it == c.genre }) return@filter false
        if (c.decade != null) {
            val y = e.year ?: return@filter false
            if (y / 10 * 10 != c.decade) return@filter false
        }
        if (filtering && !index.haystackOf(e).contains(q)) return@filter false
        true
    }
    return when (c.sort) {
        SortMode.LATEST_ADDED -> base.sortedByDescending { it.addedAt }
        SortMode.LATEST_RELEASE -> base.sortedWith(
            compareByDescending<LibraryEntry> { it.year ?: 0 }.thenByDescending { it.addedAt },
        )
        SortMode.RATING -> base.sortedWith(
            compareByDescending<LibraryEntry> { it.rating ?: 0.0 }.thenByDescending { it.addedAt },
        )
    }
}

/** 库里出现过的类型标签（去重、按出现次数降序，遥控器一排摆不下全部就取前 [limit]）。 */
fun genreChoices(entries: List<LibraryEntry>, limit: Int = 12): List<String> {
    val freq = LinkedHashMap<String, Int>()
    for (e in entries) for (g in e.genres) freq[g] = (freq[g] ?: 0) + 1
    return freq.entries
        .sortedByDescending { it.value }
        .take(limit)
        .map { it.key }
}

/** 库里出现过的年代桶（如 2020、2010），从新到旧。无年份的条目不参与。 */
fun decadeChoices(entries: List<LibraryEntry>): List<Int> {
    val seen = LinkedHashSet<Int>()
    for (e in entries) e.year?.let { seen.add(it / 10 * 10) }
    return seen.sortedDescending()
}

/**
 * 一个字符的「首字母」。用于首字母搜索：英文字符取自身，汉字取其拼音首字母。
 *
 * 设备侧用 [IcuCharInitial]（android.icu.text.Transliterator，API 24+ 可用），
 * 这里给个纯函数默认实现：拉丁字母/数字取自身小写，其余（汉字等）原样保留。
 * 纯函数版对汉字无法转拼音，所以设备上必须换成 [IcuCharInitial] 才有意义。
 */
fun charInitial(ch: Char): String {
    // 纯函数版**不做任何转换**：字母数字取自身，其余（汉字等）原样保留。
    // 2.2.9 删掉了原来的 when 分支——`isLetterOrDigit() -> ch.toString()` 与
    // `else -> ch.toString()` 两条返回值完全相同，是死分支（P2-8）。
    // 这不是「漏了大小写转换」：转换由设备侧的 [IcuCharInitial] 负责（见其注释），
    // 这个纯函数只作为单测与降级用的默认实现。
    return ch.toString()
}

/** 标题的首字母串：逐字取首字母并拼接，便于「SMTS」匹配「三体」(san ti san?) 之类的输入。 */
fun initialsOf(title: String, mapping: (Char) -> String = ::charInitial): String =
    buildString {
        for (ch in title) append(mapping(ch))
    }

/**
 * 给「单字符 → 首字母」映射加一层字符级缓存。
 *
 * 标题里「的」「人」「大」这类字反复出现，ICU Tranliterator 逐字转写又不便宜；
 * 整库重建索引时同字只算一次。用 ConcurrentHashMap：索引现在在后台线程构建，
 * 缓存也允许以后被多个搜索/重建流程共享。
 */
internal class CachedCharMapping(private val mapping: (Char) -> String) {
    private val cache = ConcurrentHashMap<Char, String>(256)

    operator fun invoke(ch: Char): String = cache.computeIfAbsent(ch) { mapping(it) }

    internal val size: Int get() = cache.size
}

/** 设备侧的字符首字母映射：汉字走 ICU 转拼音取首字母，失败则原样。 */
class IcuCharInitial : kotlin.jvm.functions.Function1<Char, String> {
    private val transliterator: android.icu.text.Transliterator? = try {
        android.icu.text.Transliterator.getInstance("Hanyu-Pinyin/Hanyu")
    } catch (e: Exception) {
        null
    }

    // 字符级缓存：同一个汉字在整库索引构建里只做一次 ICU 转写
    private val cached = CachedCharMapping(::map)

    override fun invoke(ch: Char): String = cached(ch)

    private fun map(ch: Char): String {
        if (ch.isLetterOrDigit() && ch.code < 128) return ch.toString()
        transliterator?.let { t ->
            val pinyin = runCatching { t.transliterate(ch.toString()) }.getOrNull()
            val first = pinyin?.firstOrNull()?.takeIf { it.isLetter() }
            if (first != null) return first.toString().lowercase(Locale.ROOT)
        }
        return charInitial(ch)
    }
}
