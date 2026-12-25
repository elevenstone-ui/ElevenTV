package com.eleventv.tv.ui.player

import androidx.media3.common.PlaybackException
import com.eleventv.tv.data.health.PlaybackFailureKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 播放故障分类与有界恢复纯逻辑单测（2.4.0）。 */
class PlayerRecoveryTest {

    @Test
    fun `网络连接失败与超时归类为可自动退避重试`() {
        for (code in listOf(
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_TIMEOUT,
        )) {
            val kind = classifyPlaybackFailure(code)
            assertEquals("code=$code", PlaybackFailureKind.TRANSIENT_NETWORK, kind)
            assertTrue(shouldAutoRetryNetwork(kind, attemptsUsed = 0))
            assertTrue(shouldAutoRetryNetwork(kind, attemptsUsed = 1))
            assertFalse("达到上限后不再自动重试", shouldAutoRetryNetwork(kind, attemptsUsed = 2))
        }
    }

    @Test
    fun `HTTP 状态细分 5xx 429 可重试 401 403 鉴权失败 404 文件不存在`() {
        val badStatus = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        assertEquals(PlaybackFailureKind.TRANSIENT_NETWORK, classifyPlaybackFailure(badStatus, 500))
        assertEquals(PlaybackFailureKind.TRANSIENT_NETWORK, classifyPlaybackFailure(badStatus, 503))
        assertEquals(PlaybackFailureKind.TRANSIENT_NETWORK, classifyPlaybackFailure(badStatus, 429))
        assertEquals(PlaybackFailureKind.TRANSIENT_NETWORK, classifyPlaybackFailure(badStatus, 408))
        assertEquals(PlaybackFailureKind.AUTH, classifyPlaybackFailure(badStatus, 401))
        assertEquals(PlaybackFailureKind.AUTH, classifyPlaybackFailure(badStatus, 403))
        assertEquals(PlaybackFailureKind.NOT_FOUND, classifyPlaybackFailure(badStatus, 404))
        assertEquals(PlaybackFailureKind.UNKNOWN, classifyPlaybackFailure(badStatus, 400))
        // 401/403/404 终局：不自动重试、不自动切解码
        assertFalse(shouldAutoRetryNetwork(classifyPlaybackFailure(badStatus, 401), 0))
        assertFalse(shouldAutoFallbackDecoder(classifyPlaybackFailure(badStatus, 404), 0))
    }

    @Test
    fun `终局错误不进入自动重试`() {
        assertEquals(
            PlaybackFailureKind.NOT_FOUND,
            classifyPlaybackFailure(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND),
        )
        assertEquals(
            PlaybackFailureKind.AUTH,
            classifyPlaybackFailure(PlaybackException.ERROR_CODE_IO_NO_PERMISSION),
        )
        assertEquals(
            PlaybackFailureKind.CLEARTEXT,
            classifyPlaybackFailure(PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED),
        )
        assertEquals(
            PlaybackFailureKind.MALFORMED_MEDIA,
            classifyPlaybackFailure(PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED),
        )
        assertEquals(
            PlaybackFailureKind.MALFORMED_MEDIA,
            classifyPlaybackFailure(PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED),
        )
        assertEquals(
            PlaybackFailureKind.DRM,
            classifyPlaybackFailure(PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED),
        )
        val terminalKinds = listOf(
            PlaybackFailureKind.NOT_FOUND,
            PlaybackFailureKind.AUTH,
            PlaybackFailureKind.CLEARTEXT,
            PlaybackFailureKind.MALFORMED_MEDIA,
            PlaybackFailureKind.DRM,
            PlaybackFailureKind.UNKNOWN,
        )
        for (kind in terminalKinds) {
            assertFalse("$kind 不应自动重试", shouldAutoRetryNetwork(kind, 0))
            assertFalse("$kind 不应自动切解码", shouldAutoFallbackDecoder(kind, 0))
        }
    }

    @Test
    fun `解码类错误允许自动切换一次且仅一次`() {
        for (code in listOf(
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        )) {
            val kind = classifyPlaybackFailure(code)
            assertEquals("code=$code", PlaybackFailureKind.DECODER, kind)
            assertTrue(shouldAutoFallbackDecoder(kind, 0))
            assertFalse("第二轮仍解码失败不得来回切档", shouldAutoFallbackDecoder(kind, 1))
            assertFalse("解码错误不走网络重试", shouldAutoRetryNetwork(kind, 0))
        }
    }

    @Test
    fun `TLS 证书失败优先归类为终局且不受错误码影响`() {
        val kind = classifyPlaybackFailure(
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            tlsCertFailure = true,
        )
        assertEquals(PlaybackFailureKind.TLS_TRUST, kind)
        assertFalse(shouldAutoRetryNetwork(kind, 0))
        assertFalse(shouldAutoFallbackDecoder(kind, 0))
    }

    @Test
    fun `退避延迟 1 秒后 3 秒封顶且不随次数无限增长`() {
        assertEquals(1_000L, autoRetryDelayMs(1))
        assertEquals(3_000L, autoRetryDelayMs(2))
        assertEquals(3_000L, autoRetryDelayMs(5))
        assertEquals(2, AUTO_RETRY_MAX_ATTEMPTS)
        assertEquals(1, DECODER_FALLBACK_MAX)
    }

    @Test
    fun `恢复建议按失败分类映射且缓冲超时走网络方向`() {
        val expected = mapOf(
            PlaybackFailureKind.TRANSIENT_NETWORK to PlaybackRecoveryHint.CHECK_NETWORK,
            PlaybackFailureKind.DECODER to PlaybackRecoveryHint.SWITCH_DECODER,
            PlaybackFailureKind.TLS_TRUST to PlaybackRecoveryHint.TRUST_CERT,
            PlaybackFailureKind.NOT_FOUND to PlaybackRecoveryHint.CHECK_FILE,
            PlaybackFailureKind.AUTH to PlaybackRecoveryHint.CHECK_AUTH,
            PlaybackFailureKind.CLEARTEXT to PlaybackRecoveryHint.CHECK_PROTOCOL,
            PlaybackFailureKind.MALFORMED_MEDIA to PlaybackRecoveryHint.CHECK_FORMAT,
            PlaybackFailureKind.DRM to PlaybackRecoveryHint.DRM_LIMITED,
            PlaybackFailureKind.UNKNOWN to PlaybackRecoveryHint.GENERIC,
        )
        // 每个枚举值都必须有明确建议，新增分类忘了配会在这里红灯
        assertEquals(PlaybackFailureKind.entries.size, expected.size)
        for (kind in PlaybackFailureKind.entries) {
            assertEquals(kind.name, expected[kind], recoveryHintFor(kind))
        }
        assertEquals(
            PlaybackRecoveryHint.CHECK_NETWORK,
            recoveryHintFor(PlaybackFailureKind.UNKNOWN, fromStall = true),
        )
    }

    @Test
    fun `诊断快照保留错误码与恢复次数供错误页展示`() {
        val info = PlaybackErrorInfo(
            kind = PlaybackFailureKind.DECODER,
            errorCode = 2000,
            errorCodeName = "ERROR_CODE_DECODING_FAILED",
            httpStatus = null,
            protocol = "SMB",
            decoder = "Hardware",
            positionMs = 125_000L,
            attempts = 1,
        )
        assertEquals(PlaybackFailureKind.DECODER, info.kind)
        assertEquals(2000, info.errorCode)
        assertEquals("Hardware", info.decoder)
        assertEquals(1, info.attempts)
        assertFalse(info.fromStall)
    }
}
