package com.eleventv.tv.data.repo

import java.util.concurrent.atomic.AtomicLong

/**
 * 刮削中途落盘的「条数 + 时间窗」双阈值节流（2.2.30 / 性能路线图 S1）。
 *
 * 2,000 条库按旧逻辑每 20 条就整表序列化 + fsync 一次（约 100 次全表写，O(N²) 写放大）。
 * 这里把「批大小」与「最小间隔」绑在一起：完成条数是 [batch] 的整数倍、且距上次中途落盘
 * 已满 [minIntervalMs] 才放行，多个 worker 同时到达时由 CAS 保证只有一条写任务被放行。
 *
 * 调用方在任务结束时仍须无条件兜底落盘（这里只管中途节奏，不管收尾），
 * 因此异常/取消最多多丢一个时间窗（默认 10s）内的刮削结果，不影响最终一致性。
 */
internal class ScrapePacer(
    private val batch: Int,
    private val minIntervalMs: Long,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** 0 表示本轮还没有中途落盘过，首个满批直接放行 */
    private val lastSaveAt = AtomicLong(0L)

    /** 每轮刮削开始时调用，避免上一轮的时间戳把本轮首个小批压掉 */
    fun reset() {
        lastSaveAt.set(0L)
    }

    /** @param completed 本轮已完成的条目数；返回 true 表示此刻应执行一次中途落盘 */
    fun due(completed: Int): Boolean {
        if (batch <= 0 || completed <= 0 || completed % batch != 0) return false
        val now = clock()
        val last = lastSaveAt.get()
        // 本轮首次放行不看作息时间；之后必须距上次满一个时间窗
        if (last != 0L && now - last < minIntervalMs) return false
        return lastSaveAt.compareAndSet(last, now)
    }
}
