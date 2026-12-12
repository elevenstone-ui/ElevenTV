package com.eleventv.tv.ui

/**
 * 「相对时间」格式化（纯函数）：把毫秒时间戳变成「3 分钟前 / 2 小时前 / 昨天」这类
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
    fun format(now: Long, then: Long): String {
        if (then <= 0L) return ""
        val minutes = ((now - then).coerceAtLeast(0L)) / 60_000L
        return when {
            minutes < 1L -> "刚刚"
            minutes < 60L -> "$minutes 分钟前"
            minutes < 24L * 60 -> "${minutes / 60} 小时前"
            minutes < 30L * 24 * 60 -> "${minutes / (24 * 60)} 天前"
            else -> "${minutes / (30L * 24 * 60)} 个月前"
        }
    }
}
