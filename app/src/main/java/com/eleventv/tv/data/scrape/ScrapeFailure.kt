package com.eleventv.tv.data.scrape

import com.eleventv.tv.data.model.AppText
import com.eleventv.tv.data.model.TextId
import com.eleventv.tv.data.model.text

/**
 * 一条刮削失败的**结构化**原因。
 *
 * 以前这里是一个拼好的中文串（「TMDB 搜不到「xxx」」），于是两件事都被迫靠字符串：
 * 任务栏要统计「最主要的失败原因」，只能 `startsWith` 猜前缀；「未命中清单」在英文
 * 界面下也是中文。现在类别是枚举、文案是资源，聚合看 [category]，显示看 [text]。
 */
sealed interface ScrapeFailure {

    val category: FailureCategory

    /** 显示给用户的原因（随界面语言变）。 */
    fun text(): AppText

    /** 文件名里根本没有可用作搜索的标题。归到「搜不到」一类。 */
    data object NoTitle : ScrapeFailure {
        override val category = FailureCategory.NOT_FOUND
        override fun text(): AppText = text(TextId.MISS_NO_TITLE)
    }

    /** 请求本身失败（401 / 429 / 连不上 / 5xx），[cause] 是传输层给的原因。 */
    data class RequestFailed(val cause: AppText?) : ScrapeFailure {
        override val category = FailureCategory.NETWORK
        override fun text(): AppText = text(TextId.MISS_NETWORK, cause ?: text(TextId.MISS_NO_REASON))
    }

    /** 请求成功，但 TMDB 一条都没搜到。 */
    data class NotFound(val query: String) : ScrapeFailure {
        override val category = FailureCategory.NOT_FOUND
        override fun text(): AppText = text(TextId.MISS_NOT_FOUND, query)
    }

    /** 搜到了候选，但详情接口全部失败。 */
    data class DetailFailed(val title: String, val cause: AppText?) : ScrapeFailure {
        override val category = FailureCategory.DETAIL
        override fun text(): AppText =
            text(TextId.MISS_DETAIL, title, cause ?: text(TextId.MISS_NO_REASON))
    }

    /** 命中且拉到详情，但海报和评分都没有，等于没刮到有用的东西。 */
    data class NoPosterOrScore(val title: String) : ScrapeFailure {
        override val category = FailureCategory.NO_METADATA
        override fun text(): AppText = text(TextId.MISS_NO_POSTER, title)
    }

    /** 没有任何一条原因被记下（理论上不该出现，兜底给个可读的话）。 */
    data object Unknown : ScrapeFailure {
        override val category = FailureCategory.NOT_FOUND
        override fun text(): AppText = text(TextId.MISS_NONE)
    }
}

/**
 * 失败原因的类别。任务栏只报「最主要的那一类」，所以类别必须与片名无关——
 * 每条原因都带着不同的片名，按整串分组会散成 N 组、每组 1 条。
 */
enum class FailureCategory(val label: TextId) {
    NETWORK(TextId.MISS_CAT_NETWORK),
    NOT_FOUND(TextId.MISS_CAT_NOT_FOUND),
    DETAIL(TextId.MISS_CAT_DETAIL),
    NO_METADATA(TextId.MISS_CAT_NO_METADATA),
}

/** 类别名也是文案，界面按当前语言渲染。 */
fun FailureCategory.text(): AppText = text(label)
