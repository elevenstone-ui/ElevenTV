package com.eleventv.tv.ui.player

import androidx.media3.common.PlaybackException
import com.eleventv.tv.R
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 直播错误文案映射单测（2.3.5 / 审查 P1-5）：403/404/5xx 必须展示真实 HTTP 状态码，
 * 不再把 Media3 错误码（如 2004）当状态码；404 / 超时 / 文件不存在各有专用文案。
 */
class LiveErrorCopyTest {

    @Test
    fun `bad http status shows real status code instead of media3 error code`() {
        assertEquals(
            LiveErrorCopy(R.string.live_err_forbidden_fmt, "403"),
            liveErrorCopy(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 403, "ERROR_CODE_IO_BAD_HTTP_STATUS"),
        )
        assertEquals(
            LiveErrorCopy(R.string.live_err_not_found),
            liveErrorCopy(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 404, "ERROR_CODE_IO_BAD_HTTP_STATUS"),
        )
        assertEquals(
            LiveErrorCopy(R.string.live_err_forbidden_fmt, "500"),
            liveErrorCopy(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 500, "ERROR_CODE_IO_BAD_HTTP_STATUS"),
        )
        // 取不到状态码时回退 Media3 错误名，而不是直接展示数字错误码
        assertEquals(
            LiveErrorCopy(R.string.live_err_forbidden_fmt, "ERROR_CODE_IO_BAD_HTTP_STATUS"),
            liveErrorCopy(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, null, "ERROR_CODE_IO_BAD_HTTP_STATUS"),
        )
    }

    @Test
    fun `timeout and not found have dedicated copy`() {
        assertEquals(
            LiveErrorCopy(R.string.live_err_timeout),
            liveErrorCopy(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT, null, "x"),
        )
        assertEquals(
            LiveErrorCopy(R.string.live_err_not_found),
            liveErrorCopy(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND, null, "x"),
        )
        assertEquals(
            LiveErrorCopy(R.string.live_err_unreachable),
            liveErrorCopy(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, null, "x"),
        )
    }

    @Test
    fun `generic error falls back to error code name`() {
        assertEquals(
            LiveErrorCopy(R.string.live_err_generic_fmt, "ERROR_CODE_UNSPECIFIED"),
            liveErrorCopy(PlaybackException.ERROR_CODE_UNSPECIFIED, null, "ERROR_CODE_UNSPECIFIED"),
        )
    }
}
