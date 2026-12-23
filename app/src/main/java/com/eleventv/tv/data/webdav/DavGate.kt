package com.eleventv.tv.data.webdav

import com.eleventv.tv.data.model.AppText
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * WebDAV 扫描期间的共享退避闸门（每个 [WebDavStorage] 实例一份，同一台服务器上的
 * 所有并发目录请求共用）。
 *
 * ## 为什么需要（2.2.32 真机现象）
 *
 * 扫描时 5 路并发 PROPFIND 会把 NAS 的 TLS / 连接处理打满，真机上表现为连续约 10 秒
 * `TLS handshake failed` / `connect failed`。旧实现里 TLS 失败**不重试**、每个目录失败
 * 立即计入结果，一轮就丢掉 88–100 个目录（只能靠增量合并保留旧条目），而且其余 worker
 * 还在继续加压，故障窗口越拖越长。
 *
 * ## 策略
 *
 * - **失败退避**：失败后 `blockedUntil = now + 指数增长`（[baseBackoffMs] 起逐次翻倍，
 *   封顶 [maxBackoffMs]），期间所有请求在 [awaitReadyBlocking] 等待，不再继续加压；
 * - **熔断**：连续失败达到 [openAfterFailures] 次后开路，冷却 [openCooldownMs]（逐次翻倍，
 *   封顶 [maxOpenCooldownMs]），冷却结束只放行**一个**探测请求；探测成功立即复位，
 *   失败则再开更长的冷却；
 * - **持续失败兜底**：首败起超过 [giveUpAfterMs] 仍无成功，冷却窗口内的后续请求不再排队，
 *   直接以最后一次失败文案快速失败（避免 NAS 真离线时每个目录都等满重试）；
 *   冷却结束仍会放行**一个**探测请求，所以服务恢复后扫描/失败目录补扫仍能自行恢复；
 * - **可取消**：睡眠走线程中断（Scanner 用 `runInterruptible`），「停止扫描」可即时打断。
 *
 * 时间源与睡眠都可注入，便于单测不依赖真实时间。
 */
internal class DavGate(
    private val baseBackoffMs: Long = 400L,
    private val maxBackoffMs: Long = 6_400L,
    private val openAfterFailures: Int = 5,
    private val openCooldownMs: Long = 4_000L,
    private val maxOpenCooldownMs: Long = 12_000L,
    private val giveUpAfterMs: Long = 45_000L,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    /**
     * 注入的等待实现（仅单测用来推进假时钟）；为 null 时走 [gateChanged] 条件等待，
     * `onSuccess()` / `onCancelled()` 的 `signalAll()` 会立即唤醒，不必睡满旧冷却。
     */
    private val sleepMs: ((Long) -> Unit)? = null,
    /**
     * 探测请求的最长在途时间（P0-1）。超过仍没收到 `onSuccess/onFailure/onCancelled`
     * 就视为探测位丢失，由下一个等待者接管探测，避免后续请求在 50ms 轮询里永久自旋。
     * 默认 60s > 单次 WebDAV 请求的最坏耗时（connect 10s + read 30s + callTimeout 40s）。
     */
    private val probeTimeoutMs: Long = DEFAULT_PROBE_TIMEOUT_MS,
) {
    private val lock = ReentrantLock()
    private val gateChanged = lock.newCondition()
    private var consecutiveFailures = 0
    private var backoffMs = 0L
    private var open = false
    private var openCooldown = 0L
    /** 冷却截止时间；[NO_TIMESTAMP] = 当前没有阻塞窗口（单调时钟可能为负，不能用 0 做哨兵） */
    private var blockedUntil = NO_TIMESTAMP
    /** 首败时间；[NO_TIMESTAMP] = 当前没有未复位的失败 */
    private var firstFailureAt = NO_TIMESTAMP
    private var probing = false
    /** 本次探测被放行的时间（P0-1 探测超时判定用）；[NO_TIMESTAMP] = 当前没有探测在途 */
    private var probingSince = NO_TIMESTAMP
    private var lastFailureMessage = ""
    private var lastFailureText: AppText? = null

    /** 仅单测观测：当前是否处于熔断开路状态 */
    internal val isOpen: Boolean get() = lock.withLock { open }

    /**
     * 请求发出前调用：处于退避/熔断冷却窗口时阻塞等待；熔断冷却结束且没有探测在途时，
     * 由当前调用者成为探测请求。
     *
     * @throws DavException 持续失败超过 [giveUpAfterMs] 时直接拒绝（非重试）
     * @throws InterruptedIOException 等待被线程中断（协程取消）
     */
    fun awaitReadyBlocking() {
        while (true) {
            var sleep = 0L
            var waitedOnCondition = false
            lock.withLock {
                val now = nowMs()
                val givenUp = firstFailureAt != NO_TIMESTAMP && now - firstFailureAt > giveUpAfterMs
                when {
                    now < blockedUntil -> {
                        // 持续失败超过上限：冷却期间不等了，直接快速失败（冷却结束仍会放行探测）
                        if (givenUp) {
                            throw DavException(
                                "WebDAV 连续失败，已放弃等待：$lastFailureMessage",
                                text = lastFailureText,
                            )
                        }
                        sleep = blockedUntil - now
                    }
                    open && probing -> {
                        // P0-1：探测位可能因为 block() 抛出未归类异常（XmlPullParserException /
                        // IllegalArgumentException 等）或探测线程异常退出而没人归还。没有超时的话
                        // 这里会永远 50ms 轮询下去，扫描直接卡死。超过上限就由当前调用者接管探测。
                        if (probingSince == NO_TIMESTAMP || now - probingSince > probeTimeoutMs) {
                            probingSince = now
                            return
                        }
                        // 持续失败超过上限：等待者快速失败，不再空转（探测本身仍会自己收尾）
                        if (givenUp) {
                            throw DavException(
                                "WebDAV 连续失败，已放弃等待：$lastFailureMessage",
                                text = lastFailureText,
                            )
                        }
                        sleep = PROBE_POLL_MS
                    }
                    open -> {
                        probing = true
                        probingSince = now
                        return
                    }
                    else -> return
                }
                // 2.4.4（审查 #3）：默认在生产环境用条件等待（await 期间释放锁），
                // onSuccess()/onCancelled() 会 signalAll 立即唤醒；只有单测注入 sleepMs
                // 时在锁外执行假时钟睡眠，避免持锁阻塞其他线程。
                if (sleepMs == null) {
                    try {
                        gateChanged.await(sleep, TimeUnit.MILLISECONDS)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException("WebDAV 请求已取消")
                    }
                    waitedOnCondition = true
                }
            }
            if (waitedOnCondition) continue
            try {
                sleepMs?.invoke(sleep)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("WebDAV 请求已取消")
            }
        }
    }

    /** 一次可重试的传输失败：延长退避窗口；连续失败达到阈值后进入/延长熔断冷却 */
    fun onFailure(message: String, text: AppText?) {
        lock.withLock {
            val now = nowMs()
            if (consecutiveFailures == 0) firstFailureAt = now
            consecutiveFailures++
            lastFailureMessage = message
            lastFailureText = text
            probing = false
            probingSince = NO_TIMESTAMP
            if (consecutiveFailures >= openAfterFailures) {
                open = true
                openCooldown = if (openCooldown == 0L) {
                    openCooldownMs
                } else {
                    minOf(maxOpenCooldownMs, openCooldown * 2)
                }
                blockedUntil = now + openCooldown
            } else {
                backoffMs = if (backoffMs == 0L) maxOf(1L, baseBackoffMs) else minOf(maxBackoffMs, backoffMs * 2)
                blockedUntil = now + backoffMs
            }
            // 2.4.10 审查 P3-13：延长退避/熔断窗口后唤醒等待者，按新的 blockedUntil 重新计算等待，
            // 否则等待者会按旧窗口睡满（givenUp 快速失败也最多延迟一个旧冷却窗口）
            gateChanged.signalAll()
        }
    }

    /** 服务器有正常响应（成功或明确的 4xx 等业务错误）：复位退避与熔断，并唤醒等待者 */
    fun onSuccess() {
        lock.withLock {
            consecutiveFailures = 0
            backoffMs = 0L
            open = false
            openCooldown = 0L
            blockedUntil = NO_TIMESTAMP
            firstFailureAt = NO_TIMESTAMP
            probing = false
            probingSince = NO_TIMESTAMP
            lastFailureMessage = ""
            lastFailureText = null
            gateChanged.signalAll()
        }
    }

    /** 已放行的探测请求被取消：释放探测位，让下一个请求可以继续探测（不改变冷却状态） */
    fun onCancelled() {
        lock.withLock {
            probing = false
            probingSince = NO_TIMESTAMP
            gateChanged.signalAll()
        }
    }

    private companion object {
        /** 探测在途时其他等待者的轮询间隔 */
        const val PROBE_POLL_MS = 50L

        /** 探测在途的兜底超时（P0-1）：远大于单次请求的 connect + read 上限 */
        const val DEFAULT_PROBE_TIMEOUT_MS = 60_000L

        /** 未设置时间戳的哨兵：单调时钟可能从负值起步，不能沿用 0 / -1 */
        const val NO_TIMESTAMP = Long.MIN_VALUE
    }
}
