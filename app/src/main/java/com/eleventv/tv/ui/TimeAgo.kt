package com.eleventv.tv.ui

import android.content.res.Resources
import com.eleventv.tv.R

/**
 * 「相对时间」的文案来源。
 *
 * `TimeAgo` 是纯函数（无 Context），而「3 分钟前 / 2 hours ago」这种写法随语言变，
 * 所以把文案抽成接口：运行期用 [TimeAgo.of]，JVM 单测注入一个中文实现。
 */
interface RelativeTimeStrings {
    fun justNow(): String
    fun minutes(n: Long): String
    fun hours(n: Long): String
    fun days(n: Long): String
    fun months(n: Long): String
}

/**
 * 「相对时间」格式化（纯函数）：把毫秒时间戳变成「3 分钟前 / 2 小时前」这类
 * 一眼能读懂的文案。
 *
 * ## 为什么不用系统自带的 DateUtils
 *
 * `DateUtils.getRelativeTimeSpanString` 的文案随系统语言走，而且「约 1 小时前」带个
 * 「约」字，电视上啰嗦。这里用固定粒度：分钟 / 小时 / 天 / 月，够服务器卡片这种
 * 「上次扫描」场景用，可测、行为稳定。
 */
object TimeAgo {

    /**
     * @param now 当前毫秒时间戳
     * @param then 目标毫秒时间戳；≤0 表示「没有时间」，返回空串（由 UI 决定显示「从未」）
     */
    fun format(
        strings: RelativeTimeStrings,
        now: Long,
        then: Long,
    ): String {
        if (then <= 0L) return ""
        val minutes = ((now - then).coerceAtLeast(0L)) / 60_000L
        return when {
            minutes < 1L -> strings.justNow()
            minutes < 60L -> strings.minutes(minutes)
            minutes < 24L * 60 -> strings.hours(minutes / 60)
            minutes < 30L * 24 * 60 -> strings.days(minutes / (24 * 60))
            else -> strings.months(minutes / (30L * 24 * 60))
        }
    }

    /** 运行期实现：文案取自 String Resources */
    fun of(res: Resources): RelativeTimeStrings = object : RelativeTimeStrings {
        override fun justNow() = res.getString(R.string.time_just_now)
        override fun minutes(n: Long) = res.getString(R.string.time_minutes_ago_fmt, n)
        override fun hours(n: Long) = res.getString(R.string.time_hours_ago_fmt, n)
        override fun days(n: Long) = res.getString(R.string.time_days_ago_fmt, n)
        override fun months(n: Long) = res.getString(R.string.time_months_ago_fmt, n)
    }
}
