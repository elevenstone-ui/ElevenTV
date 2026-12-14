package com.eleventv.tv.data.store

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

/**
 * 「单一写者 + 版本号」的落盘闸门。
 *
 * - [next] 由调用方在**取快照的同一刻**领取版本号，因此版本号严格对应快照的新旧；
 * - [write] 在互斥锁内检查「是不是已经有更新的快照写过盘了」，是就直接放弃；
 * - 结果：磁盘上的内容永远是「某一次最新的快照」，而不可能是更旧的那一份。
 *
 * 用 Mutex 而不是 Channel(CONFLATED)：Channel 也需要一个常驻消费者协程，
 * 在 `repo` 的生命周期里多一个永不平息的协程，反而不如闸门直观。
 *
 * ## 为什么 block 返回 Boolean 而不是 Unit（2.1.90 修复）
 *
 * [JsonStore.write] 写盘失败时**不抛异常、只返回 false**（磁盘满、权限异常、
 * ATOMIC_MOVE 不被支持且 rename 也失败等）。原来的 block 签名是 `() -> Unit`，
 * 调用方里的 `store.write(...)` 返回值被直接丢掉，于是失败被当成成功：
 * `written` 推进到该版本号，下一次「更旧」的快照进来会被 `version <= written`
 * 判为过期而丢弃，而磁盘上其实没有这份内容——UI 以为存住了，重启后数据回退。
 *
 * 现在 block 必须如实返回写入结果；返回 false 时版本号原地不动，
 * 并让调用方留痕。后续任意一次成功写盘都能把最新内容补上（三份存储都是整份快照，
 * 不是增量）。
 */
internal class SaveGate {

    private val mutex = Mutex()
    private val requested = AtomicLong(0)
    private val written = AtomicLong(0)

    fun next(): Long = requested.incrementAndGet()

    /**
     * 落盘。
     *
     * @return `true` = 磁盘上已有不旧于 [version] 的内容（本次写成功，或已有更新的快照写过）；
     *         `false` = 本次确实需要写、而写失败了（磁盘仍是旧内容）。
     */
    suspend fun write(version: Long, block: suspend () -> Boolean): Boolean = mutex.withLock {
        // 已经有比这份更新的快照落盘了，本次直接丢弃（不是失败）
        if (version <= written.get()) return true

        val ok = try {
            block()
        } catch (e: CancellationException) {
            // 取消不是「写失败」：继续往上抛，让协程正常退出
            throw e
        } catch (e: Throwable) {
            false
        }

        if (!ok) return false
        written.set(version)
        true
    }
}
