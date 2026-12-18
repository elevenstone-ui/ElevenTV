package com.eleventv.tv.data.scan

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/**
 * 扫描目录遍历的并发闸门（2.2.32）。
 *
 * 原来 Scanner 直接持有一个固定额度的 `kotlinx.coroutines.sync.Semaphore`：并发数写死，
 * NAS 一旦过载（真机实测 5 路并发 PROPFIND 约 10 秒连续 TLS 握手失败）仍会按原额度继续
 * 施压。这里抽象成接口，由 [AdaptiveLimiter] 在失败时主动降档、连续成功后缓慢恢复。
 */
internal interface ScanLimiter {
    /** 在额度内执行 [block]；超出额度时挂起排队（可取消） */
    suspend fun <T> withPermit(block: suspend () -> T): T

    /** 一次目录列举 / NFO 读取最终失败（非取消）：降一档 */
    fun onFailure()

    /** 一次目录列举 / NFO 读取成功：累计连续成功，够了恢复一档 */
    fun onSuccess()
}

/**
 * 自适应并发限制器：在 `[minPermits]..[maxPermits]` 之间按结果调额度。
 *
 * - 失败立即减一档（最低 [minPermits]），把压力从 NAS 上撤下来；
 * - 连续成功 [recoverAfterSuccesses] 次后加一档（最高 [maxPermits]），避免长期低并发；
 * - 名额采用直接交接（release 时把名额交给队首等待者，active 不变），
 *   等待者取消时不会丢名额。
 */
internal class AdaptiveLimiter(
    private val maxPermits: Int,
    initialPermits: Int = maxPermits,
    private val minPermits: Int = 1,
    private val recoverAfterSuccesses: Int = RECOVER_AFTER_SUCCESSES,
) : ScanLimiter {

    private val lock = Any()
    private var limit = initialPermits.coerceIn(minPermits, maxPermits)
    private var active = 0
    private var successStreak = 0
    private val waiters = ArrayDeque<CompletableDeferred<Unit>>()

    /** 仅单测观测：当前并发额度 */
    internal val currentLimit: Int get() = synchronized(lock) { limit }

    /** 仅单测观测：当前持有名额数（含已交接但等待者尚未恢复的） */
    internal val activeCount: Int get() = synchronized(lock) { active }

    override suspend fun <T> withPermit(block: suspend () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }

    private suspend fun acquire() {
        val ticket: CompletableDeferred<Unit>? = synchronized(lock) {
            if (active < limit) {
                active++
                null
            } else {
                CompletableDeferred<Unit>().also { waiters.addLast(it) }
            }
        }
        if (ticket == null) return
        try {
            ticket.await()
        } catch (e: CancellationException) {
            // 还在排队 → 摘掉即可；已被 release 交接了名额（已从队列弹出）→ 归还名额
            val granted = synchronized(lock) { !waiters.remove(ticket) }
            if (granted) release()
            throw e
        }
    }

    private fun release() {
        synchronized(lock) {
            if (waiters.isNotEmpty() && active <= limit) {
                // 直接把名额交给队首（active 不变）：避免唤醒后重新抢名额被新调用插队
                waiters.removeFirst().complete(Unit)
            } else {
                active--
            }
        }
    }

    override fun onFailure() {
        synchronized(lock) {
            successStreak = 0
            if (limit > minPermits) limit--
        }
    }

    override fun onSuccess() {
        synchronized(lock) {
            if (limit >= maxPermits) return
            successStreak++
            if (successStreak < recoverAfterSuccesses) return
            successStreak = 0
            limit++
            // 额度涨了：把新增的名额交给正在排队的协程
            while (active < limit && waiters.isNotEmpty()) {
                waiters.removeFirst().complete(Unit)
                active++
            }
        }
    }

    internal companion object {
        const val RECOVER_AFTER_SUCCESSES = 8
    }
}
