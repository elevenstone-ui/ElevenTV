package com.eleventv.tv.ui

/**
 * 海报墙的列数计算（纯函数）。
 *
 * ## 为什么不是写死 6 列
 *
 * 规范 3.2 要求「根据屏幕宽度、海报比例和焦点缩放自动计算列数，不固定写死」。
 * 写死之后，同一个 APK 在 720p 盒子上会挤出 6 列窄海报，在超宽屏上又空出半屏。
 *
 * ## 为什么不是 GridCells.Adaptive
 *
 * `Adaptive` 只保证「每格不小于 minSize」，最后一格的宽度会被拉开补齐可用宽度：
 * 864dp 里放 6 张 130dp 的卡，多出来的 84dp 会均摊进去，卡变宽但高度按 2:3 跟着变高，
 * 同一屏里海报大小一样却比别的行高出一截。这里显式求「最多能放几列」，
 * 卡片宽度由此反推，比例和行高都可控。
 */
object PosterGrid {

    /** 海报最小宽度。134dp（1080p 下 6 列）是当前观感的下限，再窄标题就两行都放不下 */
    const val MIN_POSTER_WIDTH_DP = 130f

    /** 列数上限。再多遥控器横移一屏要点十几次，反而不如按「查看全部」进分类页 */
    const val MAX_COLUMNS = 8

    /**
     * 可用宽度内最多放几列。
     *
     * 解法是「n 张卡 + n-1 个间距 ≤ 可用宽度」：
     * `n * minW + (n - 1) * gap ≤ available` → `n ≤ (available + gap) / (minW + gap)`。
     * 向下取整就是答案，至少 1 列，至多 [MAX_COLUMNS]。
     *
     * @param availableWidthDp 扣掉左右页边距之后的宽度
     */
    fun columns(
        availableWidthDp: Float,
        minPosterWidthDp: Float = MIN_POSTER_WIDTH_DP,
        gapDp: Float = 12f,
        maxColumns: Int = MAX_COLUMNS,
    ): Int {
        if (availableWidthDp <= 0f || minPosterWidthDp <= 0f) return 1
        val span = minPosterWidthDp + gapDp
        val fit = ((availableWidthDp + gapDp) / span).toInt()
        return fit.coerceIn(1, maxColumns)
    }
}
