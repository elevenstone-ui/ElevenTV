package com.eleventv.tv.data.repo

import java.util.concurrent.atomic.AtomicInteger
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
    // 2.4.10 审查 P3-6：默认用单调时钟（nanoTime），系统时间回拨不会冻结中途落盘
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    /** 0 表示本轮还没有中途落盘过，首个满批直接放行 */
    private val lastSaveAt = AtomicLong(0L)

    /** 上次落盘时已完成的条目数（2.4.4 / 审查 #11）：按增量判满批，不再要求 batch 整数倍 */
    private val lastSavedCompleted = AtomicInteger(0)

    /** 每轮刮削开始时调用，避免上一轮的时间戳把本轮首个小批压掉 */
    fun reset() {
        lastSavedCompleted.set(0)
        lastSaveAt.set(0L)
    }

    /** @param completed 本轮已完成的条目数；返回 true 表示此刻应执行一次中途落盘 */
    fun due(completed: Int): Boolean {
        if (batch <= 0 || completed <= 0) return false
        // 2.4.4（审查 #11）：若某次满批恰在时间窗内被跳过，旧实现要等到下一个 batch
        // 整数倍才再有机会落盘；改为「距上次落盘又攒够 batch 条」即可，跨窗后立即放行。
        if (completed - lastSavedCompleted.get() < batch) return false
        val now = clock()
        val last = lastSaveAt.get()
        // 本轮首次放行不看作息时间；之后必须距上次满一个时间窗
        if (last != 0L && now - last < minIntervalMs) return false
        if (!lastSaveAt.compareAndSet(last, now)) return false
        lastSavedCompleted.set(completed)
        return true
    }
}
