package com.eleventv.tv.data.webdav

import com.eleventv.tv.data.model.AppText
import java.io.InterruptedIOException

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
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val sleepMs: (Long) -> Unit = { Thread.sleep(it) },
    /**
     * 探测请求的最长在途时间（P0-1）。超过仍没收到 `onSuccess/onFailure/onCancelled`
     * 就视为探测位丢失，由下一个等待者接管探测，避免后续请求在 50ms 轮询里永久自旋。
     * 默认 60s > 单次 WebDAV 请求的最坏耗时（connect 10s + read 30s + callTimeout 40s）。
     */
    private val probeTimeoutMs: Long = DEFAULT_PROBE_TIMEOUT_MS,
) {
    private val lock = Any()
    private var consecutiveFailures = 0
    private var backoffMs = 0L
    private var open = false
    private var openCooldown = 0L
    private var blockedUntil = 0L
    /** 首败时间；`-1` = 当前没有未复位的失败（用 -1 而不是 0，假时钟从 0 起步也能判定） */
    private var firstFailureAt = -1L
    private var probing = false
    /** 本次探测被放行的时间（P0-1 探测超时判定用）；`0` = 当前没有探测在途 */
    private var probingSince = 0L
    private var lastFailureMessage = ""
    private var lastFailureText: AppText? = null

    /** 仅单测观测：当前是否处于熔断开路状态 */
    internal val isOpen: Boolean get() = synchronized(lock) { open }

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
            synchronized(lock) {
                val now = nowMs()
                val givenUp = firstFailureAt >= 0L && now - firstFailureAt > giveUpAfterMs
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
                        if (probingSince <= 0L || now - probingSince > probeTimeoutMs) {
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
            }
            try {
                sleepMs(sleep)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("WebDAV 请求已取消")
            }
        }
    }

    /** 一次可重试的传输失败：延长退避窗口；连续失败达到阈值后进入/延长熔断冷却 */
    fun onFailure(message: String, text: AppText?) {
        synchronized(lock) {
            val now = nowMs()
            if (consecutiveFailures == 0) firstFailureAt = now
            consecutiveFailures++
            lastFailureMessage = message
            lastFailureText = text
            probing = false
            probingSince = 0L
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
        }
    }

    /** 服务器有正常响应（成功或明确的 4xx 等业务错误）：复位退避与熔断 */
    fun onSuccess() {
        synchronized(lock) {
            consecutiveFailures = 0
            backoffMs = 0L
            open = false
            openCooldown = 0L
            blockedUntil = 0L
            firstFailureAt = -1L
            probing = false
            probingSince = 0L
            lastFailureMessage = ""
            lastFailureText = null
        }
    }

    /** 已放行的探测请求被取消：释放探测位，让下一个请求可以继续探测（不改变冷却状态） */
    fun onCancelled() {
        synchronized(lock) {
            probing = false
            probingSince = 0L
        }
    }

    private companion object {
        /** 探测在途时其他等待者的轮询间隔 */
        const val PROBE_POLL_MS = 50L

        /** 探测在途的兜底超时（P0-1）：远大于单次请求的 connect + read 上限 */
        const val DEFAULT_PROBE_TIMEOUT_MS = 60_000L
    }
}
