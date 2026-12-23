package com.eleventv.tv.data.repo

import java.util.concurrent.atomic.AtomicLong

/**
 * 进度回调的发射节流（2.3.9 / 审查 P2-6 表 P2-3）。
 *
 * 刮削上千条时，旧实现每完成一条就 `_scrapeJob.value = JobState(...)`，StateFlow 逐条发射，
 * 直播/设置页跟着整页重组上千次。这里按「最小时间窗」合并：首条立即放行（用户马上看到
 * 进度动起来），之后距上次发射不足 [minIntervalMs] 的一律跳过，超过时间窗的下一条放行。
 *
 * 多个 worker 并发完成时用 CAS 保证同一时间窗内只有一条进度被发射；
 * 最终结果（Done / Failed / 失败清单）由调用方在循环结束后无条件写一次，不受节流影响。
 */
internal class ProgressEmitThrottle(
    private val minIntervalMs: Long,
    // 2.4.10 审查 P3-6：默认用单调时钟（nanoTime），系统时间回拨不会把节流冻结
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    /** 上次发射时刻；[NEVER] 表示本轮尚未发射过（首条必放行） */
    private val lastEmitAt = AtomicLong(NEVER)

    fun reset() {
        lastEmitAt.set(NEVER)
    }

    /**
     * @param completed 本轮已完成条数（>0）
     * @return true 表示此刻应发射一次进度
     */
    fun due(completed: Int): Boolean {
        if (completed <= 0) return false
        val now = clock()
        val last = lastEmitAt.get()
        if (last != NEVER && now - last < minIntervalMs) return false
        return lastEmitAt.compareAndSet(last, now)
    }

    private companion object {
        const val NEVER = Long.MIN_VALUE
    }
}
