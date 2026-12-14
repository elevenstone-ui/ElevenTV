package com.eleventv.tv.ui

import com.eleventv.tv.data.model.PosterBadge
import com.eleventv.tv.data.model.TitleSummary
import java.text.Collator
import java.util.Locale

/**
 * 海报墙的筛选与排序（纯函数，无 Compose、无副作用）。
 *
 * ## 为什么抽出来
 *
 * 筛选排序的规则本身很碎：怎么算「看过」、HDR 要不要把杜比视界算进去、
 * 没有评分的条目排在哪、中文标题按什么顺序排。这些如果散在 Composable 里，
 * 只能靠翻页看结果对不对，改一个条件也不知道碰坏了谁。
 *
 * 抽成纯函数之后，每条规则都有单测，UI 只负责「把 query 传进来、把结果画出去」。
 */
object LibraryFilters {

    /**
     * 应用筛选与排序。
     *
     * 顺序固定：先按条件过滤，再排序。反过来先排再筛虽然结果一样，但排序是
     * O(n log n)，先筛掉不看的能少排一批。
     */
    fun apply(items: List<TitleSummary>, query: LibraryQuery): List<TitleSummary> {
        val filtered = items.filter { item ->
            matchesWatch(item, query.watch) &&
                matchesSpec(item, query.spec) &&
                (query.year == null || item.year == query.year) &&
                (query.genre == null || query.genre in item.genres)
        }
        return when (query.sort) {
            // 入库时间倒序：最新的在最前，同毫秒的按 id 兜底，保证每次渲染顺序一致，
            // 否则同一批片在两次组合里顺序不同，焦点会「自己飘」
            TitleSort.AddedDesc -> filtered.sortedWith(
                compareByDescending<TitleSummary> { it.addedAt }.thenBy { it.id },
            )

            // 名称升序：中文必须用 Collator 按拼音比，直接 compareTo 是按 Unicode 码位，
            // 「阿凡达」会排到「比尔」后面（码位 38463 > 27604），看着像没排序
            TitleSort.TitleAsc -> filtered.sortedWith(titleComparator())

            // 评分倒序：没有评分的排最后，不能当成 0 分插在中间——
            // 未刮削的条目整片糊在前面，比「少几个高分的」更难受
            TitleSort.RatingDesc -> filtered.sortedWith(
                compareByDescending<TitleSummary> { it.rating ?: Double.NEGATIVE_INFINITY }
                    .thenByDescending { it.addedAt }
                    .thenBy { it.id },
            )
        }
    }

    /**
     * 可选的年份，倒序（新片在前）。
     *
     * 只收真实的 [TitleSummary.year]，不生成「2020 年代」这种区间；
     * 没有年份的条目不会凭空多出一个「未知」选项——它在「全部」里照常出现。
     */
    fun years(items: List<TitleSummary>): List<Int> =
        items.mapNotNull { it.year }.distinct().sortedDescending()

    /**
     * 可选的类型，按出现次数倒序，同次数按拼音。
     *
     * 库里「剧情」往往有一两百条、「西部」只有两条，按次数排能让常用筛选排在最前，
     * 遥控器上少走几格。同次数才比拼音，保证顺序稳定。
     */
    fun genres(items: List<TitleSummary>): List<String> {
        val counts = items.flatMap { it.genres }.groupingBy { it }.eachCount()
        val collator = collator()
        return counts.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, Int>> { it.value }
                    .thenBy(collator) { it.key },
            )
            .map { it.key }
    }

    /** 中文按拼音、其余按字典序；同标题再按 id 兜底 */
    private fun titleComparator(): Comparator<TitleSummary> {
        val collator = collator()
        return Comparator { a, b ->
            val byTitle = collator.compare(a.title, b.title)
            if (byTitle != 0) byTitle else a.id.compareTo(b.id)
        }
    }

    /**
     * 取一个 [Collator]（2.2.9，P2-4）。
     *
     * `Collator.getInstance` 每次调用都要装载排序规则（中文 collation table 不小），
     * 而 [apply] 每次改筛选条件都会走一遍 [titleComparator]。
     *
     * 用 ThreadLocal 而不是 object 级单例：**Collator 不是线程安全的**
     * （内部有可变的比较状态）。目前调用都在 UI 单线程上，但 [apply] 是纯函数、
     * 以后完全可能被挪到后台排序里跑——ThreadLocal 让「单线程也对、多线程也对」
     * 这件事不依赖调用方记住一句约定。
     */
    private fun collator(): Collator =
        // `ThreadLocal.get()` 是 Java 平台类型（可空）；`withInitial` 保证非空，
        // 这里的兜底只是为了让类型确定，避免把平台类型一路传进比较器
        COLLATOR.get() ?: Collator.getInstance(Locale.CHINA)

    private val COLLATOR: ThreadLocal<Collator> = ThreadLocal.withInitial {
        Collator.getInstance(Locale.CHINA)
    }

    private fun matchesWatch(item: TitleSummary, filter: WatchFilter): Boolean = when (filter) {
        WatchFilter.All -> true
        WatchFilter.Unwatched -> !item.watched
        WatchFilter.Watched -> item.watched
    }

    private fun matchesSpec(item: TitleSummary, filter: SpecFilter): Boolean = when (filter) {
        SpecFilter.All -> true
        SpecFilter.Uhd -> PosterBadge.UHD in item.badges
        // 杜比视界也是 HDR 的一种，用户按「HDR」筛时不该把它漏掉
        SpecFilter.Hdr -> PosterBadge.HDR in item.badges || PosterBadge.DOLBY_VISION in item.badges
    }
}

/** 观看状态筛选 */
enum class WatchFilter { All, Unwatched, Watched }

/** 规格筛选。只做规范点名的 4K 与 HDR·DV，不把编码、帧率这些放进筛选项 */
enum class SpecFilter { All, Uhd, Hdr }

/** 排序方式 */
enum class TitleSort {
    /** 添加时间倒序（默认） */
    AddedDesc,

    /** 名称升序，中文按拼音 */
    TitleAsc,

    /** 评分倒序，无评分排最后 */
    RatingDesc,
}

/**
 * 海报墙当前的筛选与排序状态。
 *
 * 全部给默认值：新增筛选项时旧调用点不用改，也让「重置筛选」就是 `LibraryQuery()`。
 */
data class LibraryQuery(
    val watch: WatchFilter = WatchFilter.All,
    val spec: SpecFilter = SpecFilter.All,
    /** null = 不限年份 */
    val year: Int? = null,
    /** null = 不限类型 */
    val genre: String? = null,
    val sort: TitleSort = TitleSort.AddedDesc,
) {
    /** 是否有任何筛选在生效（排序不算） */
    val hasFilter: Boolean
        get() = watch != WatchFilter.All || spec != SpecFilter.All || year != null || genre != null
}
