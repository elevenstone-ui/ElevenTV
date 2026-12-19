package com.eleventv.tv.data.webdav

/**
 * `withGate` 收到异常后应让 [DavGate] 进入的处理分类（2.3.10 / 审查 P3-4）。
 *
 * 从 `WebDavStorage.withGate` 抽成纯函数是为了可在 JVM 单测里钉住：
 * - 协程取消（`CancellationException`，无论线程中断位是否已置）→ 取消：不累计失败、不触发熔断；
 * - 业务明确的 HTTP 4xx 响应（`DavException.retryable == false`）→ 服务器可达：复位闸门；
 * - 其余（可重试 IO、超时、未知异常）→ 失败：按闸门退避/熔断处理。
 */
internal enum class GateOutcome { CANCELLED, SERVER_OK, FAILURE }

internal fun gateOutcomeOf(error: Throwable, interrupted: Boolean): GateOutcome = when {
    error is kotlinx.coroutines.CancellationException -> GateOutcome.CANCELLED
    interrupted -> GateOutcome.CANCELLED
    error is DavException && !error.retryable -> GateOutcome.SERVER_OK
    else -> GateOutcome.FAILURE
}
