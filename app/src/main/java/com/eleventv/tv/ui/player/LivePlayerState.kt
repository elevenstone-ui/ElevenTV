package com.eleventv.tv.ui.player

import android.content.Context
import com.eleventv.tv.R
import android.view.KeyEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/**
 * 直播流播放器状态机。
 *
 * 与点播 [PlayerState] 彻底解耦：直播流没有「文件」「进度」「下一集」「外挂字幕」，
 * 硬塞进那套会让一堆字段悬空、分支错乱。这里只保留直播真正需要的：
 * 全屏出画面 + 缓冲指示 + 错误态（重试/退出）+ 台名顶栏。
 *
 * 数据源固定走 Media3 的 [DefaultHttpDataSource]（直播流几乎都是 HLS），不碰 SMB 分派。
 * 可选的 [headers] 用来带 `Referer` / `User-Agent`——不少国内台 CDN 会拒 OkHttp 默认 UA。
 *
 * 实现 [PlayerHost]，让 [PlayerActivity] 的按键分发对点播 / 直播两条路径都成立。
 */
@UnstableApi
class LivePlayerState(
    private val context: Context,
    private val url: String,
    private val channelName: String,
    /** 附加请求头（如 Referer / User-Agent）；很多直播源拒裸请求，带上一组才出画面 */
    private val headers: Map<String, String> = emptyMap(),
    private val onExit: () -> Unit,
) : Player.Listener, PlayerHost {

    // ---- 可观察状态（Compose 读这些） ----

    var isBuffering by mutableStateOf(true)
        private set
    override var isPlaying by mutableStateOf(false)
        private set
    /** 播放失败时的人话原因；null = 正常播放中 */
    var error by mutableStateOf<String?>(null)
        private set
    /** 错误页当前高亮按钮：0=重试 1=退出 */
    var errorSelected by mutableIntStateOf(0)
        private set
    /**
     * 2.4.13：直播流画面比例。旧实现固定铺满，4:3 老频道会被横向拉宽；
     * 这里跟随 onVideoSizeChanged，异常/未知尺寸保持 null（退回铺满）。
     */
    var videoAspect by mutableStateOf<Float?>(null)
        private set
    /** 顶栏台名 */
    val title: String get() = channelName

    /** 屏幕外暴露给 SurfaceView 绑定的 ExoPlayer（与 [PlayerState.surfacePlayer] 同款用法） */
    internal val surfacePlayer: ExoPlayer = buildPlayer()

    @Volatile
    private var released = false

    init {
        start()
    }

    // ---------------- PlayerHost ----------------

    override fun handleKey(event: KeyEvent): Boolean {
        // 错误态：只剩「重试 / 退出」两个按钮，方向键在这里消化，避免搜到 Compose 焦点
        if (error != null) {
            if (event.action != KeyEvent.ACTION_DOWN) return true
            return when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> onHorizontalError(-1)
                KeyEvent.KEYCODE_DPAD_RIGHT -> onHorizontalError(1)
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> onCenterError()
                else -> false
            }
        }
        // 直播无 seek / 轨道 / 字幕，方向键与 OK 都不消费，交给系统（音量等）
        // 播放/暂停仍接管：媒体键切播放
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_HEADSETHOOK -> {
                    togglePlayPause()
                    return true
                }
            }
        }
        return false
    }

    override fun handleBack(): Boolean {
        // 返回键 = 退出播放（交回直播列表）。点播里这一步要先把 OSD / 错误页逐层收起，
        // 直播没有 OSD，直接 exit() 触发 onExit()（即 Activity.finish()）即可。
        // 旧实现只 return true 却没调 exit()：返回键被「消费」了但播放器不退，
        // Activity 也不 finish，表现就是「按返回没反应、遥控器全失灵」。
        exit()
        return true
    }

    override fun onHostPause() {
        if (released) return
        runCatching { surfacePlayer.pause() }
    }

    override fun release() {
        released = true
        runCatching { surfacePlayer.release() }
    }

    // ---------------- 播放控制 ----------------

    private fun start() {
        // release() 之后 ExoPlayer 的任何操作都会抛 IllegalStateException。
        // finish() 是异步的，错误页上的「重试」在 onDestroy 之后仍可能被按到一次，兜住。
        if (released) return
        error = null
        errorSelected = 0
        isBuffering = true
        val item = MediaItem.fromUri(url)
        surfacePlayer.setMediaItem(item)
        surfacePlayer.prepare()
        surfacePlayer.playWhenReady = true
    }

    /** 错误态重试：重新起播同一渠道 */
    fun retry() {
        error = null
        start()
    }

    /** 错误态退出：交回上层 */
    fun exit() = onExit()

    private fun togglePlayPause() {
        if (released) return
        runCatching {
            if (surfacePlayer.isPlaying) surfacePlayer.pause() else surfacePlayer.play()
        }
    }

    private fun onHorizontalError(dir: Int): Boolean {
        errorSelected = (errorSelected + dir + 2) % 2
        return true
    }

    private fun onCenterError(): Boolean {
        when (errorSelected) {
            0 -> retry()
            1 -> exit()
        }
        return true
    }

    private fun buildPlayer(): ExoPlayer {
        val renderers = DefaultRenderersFactory(context).apply {
            setEnableDecoderFallback(true)
            setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
        }
        val factory = DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(headers)
            .setUserAgent(headers["User-Agent"] ?: LIVE_UA)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(HTTP_CONNECT_TIMEOUT_MS)
            .setReadTimeoutMs(HTTP_READ_TIMEOUT_MS)
        return ExoPlayer.Builder(context, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(factory))
            // 直播缓冲浅一些即可：起播要快，min/max 都比点播小
            .setLoadControl(
                androidx.media3.exoplayer.DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                        /* minBufferMs = */ 20_000,
                        /* maxBufferMs = */ 60_000,
                        /* bufferForPlaybackMs = */ 1_000,
                        /* bufferForPlaybackAfterRebufferMs = */ 1_500,
                    )
                    .build(),
            )
            .build()
            .also { it.addListener(this) }
    }

    // ---------------- Player.Listener ----------------

    override fun onPlaybackStateChanged(playbackState: Int) {
        isPlaying = surfacePlayer.isPlaying
        when (playbackState) {
            Player.STATE_BUFFERING -> {
                isBuffering = true
                error = null
            }

            Player.STATE_READY -> {
                // 就绪（含暂停：暂停时 isPlaying 为 false，但仍是 READY 态）
                isBuffering = false
                error = null
            }

            else -> Unit
        }
    }

    override fun onIsPlayingChanged(playing: Boolean) {
        // 媒体键暂停/恢复直播不一定伴随 onPlaybackStateChanged（READY 态内切换），
        // 单独跟随该回调才能让界面播放态与 ExoPlayer 同步
        isPlaying = playing
    }

    override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
        val ratio = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
        val valid = ratio.takeIf {
            videoSize.width > 0 && videoSize.height > 0 &&
                it.isFinite() && it in ASPECT_SANE_RANGE
        }
        if (valid != null) videoAspect = valid
    }

    override fun onPlayerError(e: PlaybackException) {
        // 直播链接随时会挂：给明确错误态，而不是黑屏卡死。
        // 按错误码整型比对：原先比对的是不存在的常量字符串
        // "ERROR_CODE_IO_NON_200_HTTP_STATUS_CODE"（Media3 实际名为
        // ERROR_CODE_IO_BAD_HTTP_STATUS），403/404/500 永远落不到专用提示分支。
        // 2.3.5（审查 P1-5 / 2.2.37 P1-7）：HTTP 分支取真实响应状态码（403/404/500），
        // 不再把 Media3 错误码（2004 等）当状态码展示；404 与连接超时给专门文案。
        // 映射逻辑收在纯函数 [liveErrorCopy] 里，JVM 单测直接钉住分支。
        val copy = liveErrorCopy(e.errorCode, httpStatusOf(e), e.errorCodeName)
        error = if (copy.arg != null) {
            context.getString(copy.resId, copy.arg)
        } else {
            context.getString(copy.resId)
        }
        errorSelected = 0
        isBuffering = false
    }

    companion object {
        // 直播源大多拒 OkHttp 默认 UA，用一个浏览器样式的 UA 命中率更高
        private const val LIVE_UA =
            "Mozilla/5.0 (Linux; Android 10; TV) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        private const val HTTP_CONNECT_TIMEOUT_MS = 15_000
        private const val HTTP_READ_TIMEOUT_MS = 30_000
        /** 可信的显示宽高比区间，与点播 PlayerState.ASPECT_SANE_RANGE 保持一致 */
        private val ASPECT_SANE_RANGE = 0.2f..6f

        /**
         * 从 PlaybackException 的 cause 链里取 HTTP 响应状态码（403/404/500 等）；
         * 取不到返回 null（调用方回退到 errorCodeName，不展示 Media3 错误码）。
         * 遍历 cause 链（限深 5 层）以兼容 Media3 不同版本的包装差异。
         */
        internal fun httpStatusOf(e: Throwable?): Int? {
            var cur = e
            var depth = 0
            while (cur != null && depth < 5) {
                if (cur is HttpDataSource.InvalidResponseCodeException) return cur.responseCode
                cur = cur.cause
                depth++
            }
            return null
        }
    }
}

/**
 * 直播错误的文案映射结果（2.3.5 / 审查 P1-5）：资源 id + 可选格式参数。
 * 纯数据 + 纯函数，与 Android Context 解耦，便于 JVM 单测钉住每个错误分支。
 */
internal data class LiveErrorCopy(val resId: Int, val arg: String? = null)

/**
 * 直播播放错误 → 文案资源映射。
 *
 * - 坏 HTTP 状态：优先展示真实状态码（403/404/5xx）；404 走「频道不存在」专用文案，
 *   不再把 Media3 错误码（如 2004）当作状态码显示（2.2.37 P1-7 / 审查 P1-5）；
 * - 连接超时 / 文件不存在：各有专用文案；
 * - 未知错误：回退到 errorCodeName（Media3 名称，不是数字码）。
 */
internal fun liveErrorCopy(errorCode: Int, httpStatus: Int?, errorCodeName: String): LiveErrorCopy =
    when (errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ->
            LiveErrorCopy(R.string.live_err_unreachable)
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
            LiveErrorCopy(R.string.live_err_timeout)
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ->
            LiveErrorCopy(R.string.live_err_not_found)
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> when (httpStatus) {
            404 -> LiveErrorCopy(R.string.live_err_not_found)
            403 -> LiveErrorCopy(R.string.live_err_forbidden_fmt, "403")
            else -> LiveErrorCopy(R.string.live_err_forbidden_fmt, httpStatus?.toString() ?: errorCodeName)
        }
        else -> LiveErrorCopy(R.string.live_err_generic_fmt, errorCodeName)
    }
