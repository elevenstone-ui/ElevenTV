package com.eleventv.tv.ui.player

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import com.eleventv.tv.data.health.PlaybackFailureKind

/**
 * 播放失败分类与有界恢复策略（2.4.0，纯逻辑，JVM 单测覆盖）。
 *
 * 目标：只对「重试可能变好」的错误自动恢复，且严格限次/退避；配置、鉴权、文件不存在、
 * 封装损坏、DRM 等终局错误立即展示，不做无意义重试。
 */
internal const val AUTO_RETRY_MAX_ATTEMPTS = 2
internal const val DECODER_FALLBACK_MAX = 1

/** 自动重试退避：第 1 次 1 秒、第 2 次 3 秒（封顶 3 秒），避免 NAS 关机时长时间空转。 */
fun autoRetryDelayMs(attempt: Int): Long = if (attempt <= 1) 1_000L else 3_000L

/** 按 Media3 错误码 + HTTP 状态码 + TLS 证书失败标记分类。 */
fun classifyPlaybackFailure(
    errorCode: Int,
    httpStatus: Int? = null,
    tlsCertFailure: Boolean = false,
): PlaybackFailureKind {
    if (tlsCertFailure) return PlaybackFailureKind.TLS_TRUST
    return when (errorCode) {
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> when (httpStatus) {
            401, 403 -> PlaybackFailureKind.AUTH
            404, 410 -> PlaybackFailureKind.NOT_FOUND
            408, 429 -> PlaybackFailureKind.TRANSIENT_NETWORK
            in 500..599 -> PlaybackFailureKind.TRANSIENT_NETWORK
            else -> PlaybackFailureKind.UNKNOWN
        }

        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        PlaybackException.ERROR_CODE_TIMEOUT,
        -> PlaybackFailureKind.TRANSIENT_NETWORK

        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> PlaybackFailureKind.NOT_FOUND
        PlaybackException.ERROR_CODE_IO_NO_PERMISSION -> PlaybackFailureKind.AUTH
        PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED -> PlaybackFailureKind.CLEARTEXT
        PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE -> PlaybackFailureKind.MALFORMED_MEDIA

        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        -> PlaybackFailureKind.DECODER

        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
        -> PlaybackFailureKind.MALFORMED_MEDIA

        PlaybackException.ERROR_CODE_DRM_UNSPECIFIED,
        PlaybackException.ERROR_CODE_DRM_SCHEME_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED,
        PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR,
        PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED,
        PlaybackException.ERROR_CODE_DRM_DISALLOWED_OPERATION,
        PlaybackException.ERROR_CODE_DRM_SYSTEM_ERROR,
        PlaybackException.ERROR_CODE_DRM_DEVICE_REVOKED,
        PlaybackException.ERROR_CODE_DRM_LICENSE_EXPIRED,
        -> PlaybackFailureKind.DRM

        else -> PlaybackFailureKind.UNKNOWN
    }
}

/** 取异常链里 Media3 HTTP 层的真实状态码（给 [classifyPlaybackFailure] 区分 401/404/5xx）。 */
fun httpStatusOf(error: Throwable?): Int? {
    var t = error
    var depth = 0
    while (t != null && depth < 8) {
        if (t is HttpDataSource.InvalidResponseCodeException) return t.responseCode
        t = t.cause
        depth++
    }
    return null
}

/** 取流类瞬态错误是否还有自动重试预算（次数有界，不无限重试）。 */
fun shouldAutoRetryNetwork(
    kind: PlaybackFailureKind,
    attemptsUsed: Int,
    maxAttempts: Int = AUTO_RETRY_MAX_ATTEMPTS,
): Boolean = kind == PlaybackFailureKind.TRANSIENT_NETWORK && attemptsUsed < maxAttempts

/** 解码类错误是否还有自动切换解码方式的预算（每轮播放最多 1 次，避免来回切档死循环）。 */
fun shouldAutoFallbackDecoder(
    kind: PlaybackFailureKind,
    fallbacksUsed: Int,
    maxFallbacks: Int = DECODER_FALLBACK_MAX,
): Boolean = kind == PlaybackFailureKind.DECODER && fallbacksUsed < maxFallbacks
