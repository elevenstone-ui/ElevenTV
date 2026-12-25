package com.eleventv.tv.ui.player

import android.content.Context
import androidx.annotation.StringRes
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.extractor.DefaultExtractorsFactory
import com.eleventv.tv.R
import com.eleventv.tv.LocaleHelper
import com.eleventv.tv.data.model.userText
import com.eleventv.tv.ui.labelRes
import com.eleventv.tv.ui.resolveWith
import com.eleventv.tv.data.player.HttpIoStats
import com.eleventv.tv.data.player.NfsIoStats
import com.eleventv.tv.data.player.SmbIoStats
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.eleventv.tv.data.health.PlaybackFailureKind
import com.eleventv.tv.data.health.PlayerFailureOutcome
import com.eleventv.tv.data.health.PlayerFailureReport
import com.eleventv.tv.data.health.PlayerFailureStage
import com.eleventv.tv.data.health.sanitizeDiagnosticText
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.Decoder
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.local.LocalPaths
import com.eleventv.tv.data.model.StorageProtocol
import com.eleventv.tv.data.model.TrackPref
import com.eleventv.tv.data.player.NfsDataSource
import com.eleventv.tv.data.player.SmbDataSource
import com.eleventv.tv.data.repo.episodeLabel
import com.eleventv.tv.data.webdav.SslTrust
import com.eleventv.tv.data.webdav.WebDavDataSource
import com.eleventv.tv.data.webdav.davRequestHeaders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/** OSD 的形态。 */
enum class OsdMode { Hidden, Main, Seek, Tracks, Episodes, Info }

/** 主 OSD 上的按钮。顺序即左右移动顺序。 */
enum class OsdAction(@StringRes val labelRes: Int) {
    PlayPause(R.string.osd_play_pause),
    Back10(R.string.osd_back10),
    Forward10(R.string.osd_forward10),
    Audio(R.string.osd_audio),
    Subtitle(R.string.osd_subtitle),
    Speed(R.string.osd_speed),
    Decoder(R.string.osd_decoder),
    Episodes(R.string.osd_episodes),
    Info(R.string.osd_info),
}

/** 播完界面「已播放完毕」下面的两个按钮；只在 OSD 收起时由左右键切换、OK 确认。 */
enum class EndedChoice { Replay, Back }

/** 面板里的一行。`apply` 由构建时捕获，选中即执行。 */
data class PanelOption(
    val label: String,
    val detail: String?,
    val selected: Boolean,
    val onPick: () -> Unit,
)

/**
 * 播放器状态机。
 *
 * ## 为什么不用 Compose 焦点做遥控器交互
 *
 * 全屏播放器没有滚动内容，按键语义是「句柄式」的（左右 seek、中间暂停），
 * 交给 Compose 的焦点搜索会出现「焦点跑进按钮导致左右变成移动焦点」的问题。
 * 所以这里自己维护一个 `selected` 下标，按键事件由 Activity 的 `dispatchKeyEvent`
 * 统一转进来，UI 只负责画。
 *
 * 所有对外可见字段都是 `mutableStateOf`，Compose 直接读即可重组。
 */
@UnstableApi
class PlayerState(
    private val context: Context,
    /** 数据层只以窄接口出现：读偏好 / 写进度 / 取服务器配置，共 6 个能力。 */
    private val repo: PlayerDeps,
    private val entry: LibraryEntry,
    initialFile: MediaFile,
    private val settings: AppSettings,
    private val onExit: () -> Unit,
    /**
     * 列出目标文件所在目录的文件名（suspend，内部切 IO 线程）。
     * PlayerState 在起播前调用，按目录缓存；列目录失败/超时时退回空列表，
     * 正片照常起播，只是没有外挂字幕。
     */
    private val subtitleSiblings: suspend (MediaFile) -> List<String> = { emptyList() },
    /**
     * 在播放器里切了解码方式（或解码失败自动换档）后通知调用方。
     *
     * 默认空实现 = **只对本次播放器会话生效**（换集沿用当前档位）；[com.eleventv.tv.ui.player.PlayerActivity]
     * 刻意不写回全局设置——用户明确反馈过「A 片里切了硬解，设置里也被改掉」是误伤（审查 P1-17）。
     */
    private val onDecoderChosen: (Decoder) -> Unit = {},
) : Player.Listener, PlayerHost {

    // ---- 可观察状态 ----

    var file by mutableStateOf(initialFile)
        private set

    var osd by mutableStateOf(OsdMode.Hidden)
        private set

    var selected by mutableIntStateOf(0)
        private set

    var positionMs by mutableLongStateOf(0L)
        private set

    var durationMs by mutableLongStateOf(0L)
        private set

    var bufferedMs by mutableLongStateOf(0L)
        private set

    override var isPlaying by mutableStateOf(false)
        private set

    var isBuffering by mutableStateOf(true)
        private set

    /** 缓冲超过 6 秒时给用户看的读取统计（0 字节=取流问题，有数据不出画面=解码问题） */
    var bufferHint by mutableStateOf<String?>(null)
        private set

    var cues by mutableStateOf<List<String>>(emptyList())
        private set

    /**
     * 位图字幕（PGS / VOBSUB）。
     *
     * 蓝光 REMUX 里最常见的字幕形态是「只有一张图，没有文字」——`cue.text` 为 null、
     * `cue.bitmap` 有值。以前只收 text，于是菜单里能选中「PGS 中文字幕」，
     * 画面却一个字都不出（用户会以为播放器坏了）。
     */
    var bitmapCues by mutableStateOf<List<android.graphics.Bitmap>>(emptyList())
        private set

    var error by mutableStateOf<String?>(null)
        private set

    /**
     * 错误页当前高亮的按钮：0=重试，1=换解码方式重试（仅解码类错误）/ 退出，2=退出。
     *
     * 播放页遥控器按键不走 Compose 焦点（见 [PlayerActivity.onKeyDown]），错误页的
     * 按钮若不靠它驱动高亮，左右键就切不动、OK 也按不到，用户被彻底卡在错误页。
     * 随 [error] 一起重置：start() 清 error 时也归 0。
     */
    var errorSelected by mutableIntStateOf(0)
        private set

    /**
     * 当前错误是不是解码类（解码失败 / 解码器初始化失败）。
     *
     * 只有这类错误才在错误页多给一个「换解码方式重试」按钮——网络或文件找不到时
     * 换解码器没有意义。
     */
    var errorIsDecode by mutableStateOf(false)
        private set

    /**
     * 当前错误页的诊断快照（2.4.19）：失败分类、错误码、协议、解码方式、位置与已自动恢复次数。
     * 随 [error] 一起设置/清空；为 null 表示没有可展示的诊断信息。
     */
    var errorInfo by mutableStateOf<PlaybackErrorInfo?>(null)
        private set

    var toast by mutableStateOf<String?>(null)
        private set

    /**
     * 剧集最后一集（或单片影片）已播完，界面显示常驻「已播放完毕」。
     * 重播、拖动、切集/重试时复位；还有下一集但用户关了自动连播时不置位。
     */
    var ended by mutableStateOf(false)
        private set

    /** 播完界面当前高亮的按钮（默认重播）；播完时复位 */
    var endedChoice by mutableStateOf(EndedChoice.Replay)
        private set

    /** 打开面板时快照的选项；面板关闭即清空 */
    var options by mutableStateOf<List<PanelOption>>(emptyList())
        private set

    var decoder by mutableStateOf(settings.decoder)
        private set

    /**
     * 2.4.14：当前文件的字幕时间轴偏移（毫秒，正数 = 字幕延后出现）。
     * 调整后写入该文件的轨道偏好（TrackPref.subtitleDelayMs），下次打开同一文件自动恢复。
     */
    var subtitleDelayMs by mutableIntStateOf(0)
        private set

    /** 字幕解析器读取的偏移；随 [subtitleDelayMs] 同步 */
    private val subtitleOffset = SubtitleOffsetProvider()

    /** 每次重建播放器自增，用来触发 SurfaceView 重新绑定 */
    var playerToken by mutableIntStateOf(0)
        private set

    /**
     * 当前视频的显示宽高比（含像素宽高比校正）。
     *
     * null 表示还没有任何已知尺寸（首次起播，画面还是黑的）——此时界面铺满全屏；
     * 拿到尺寸后界面用它做 letterbox，不再拉伸变形。
     *
     * 2.4.11：切集/重试/切解码器时**不再清空**这个值。旧片最后一帧还留在
     * SurfaceView 里，清空会把旧帧从 letterbox 拉成全屏（宽银幕片源纵向拉长约 1.3 倍）；
     * 新片比例先存进 [aspectTransition] 的 pending，等新片首帧真正上屏才提交。
     */
    var videoAspect by mutableStateOf<Float?>(null)
        private set

    /**
     * 画面比例的切换状态（2.4.11，纯逻辑在 [PlayerPolicy.AspectTransition]）。
     * 声明在 `player` 之前：`player` 初始化时会 buildPlayer 注册监听器。
     */
    private var aspectTransition = PlayerPolicy.AspectTransition()

    // ---- 状态面板（OsdMode.Info）----
    //
    // 数据源分三处，各自在「信息真正变化」的时机更新，避免无谓重组：
    // 分辨率来自 onVideoSizeChanged，编码/码率/动态范围来自 onTracksChanged，
    // 播放倍速来自 500ms 的进度 ticker。面板只在 osd==Info 时绘制，隐藏时这些
    // 更新不会造成可见开销。

    /** 解码出的视频分辨率（宽×高），如 "3840×2160"；未知为 null */
    var statusResolution by mutableStateOf<String?>(null)
        private set

    /** 选中视频轨的编码，如 "HEVC" / "AVC"；未知为 null */
    var statusVideoCodec by mutableStateOf<String?>(null)
        private set

    /** 选中视频轨的码率（bps）；未知为 0 */
    var statusVideoBitrate by mutableStateOf(0)
        private set

    /** 选中音频轨的展示串，如 "E-AC3 · 6ch · 448kbps"；无音频为 null */
    var statusAudioDesc by mutableStateOf<String?>(null)
        private set

    /** 动态范围标签："DV" / "HDR10" / "HDR10+" / "HLG" / "HDR" / null */
    var statusHdr by mutableStateOf<String?>(null)
        private set

    /**
     * 本次播放实际走的数据源，显示在 OSD「状态」面板里。
     *
     * 为什么需要：同一台 NAS 可以同时配 SMB 与 WebDAV 两个条目，媒体库合并后
     * 一个条目里可能既有 SMB 文件又有 WebDAV 文件（见 `mergeEntries`：合并键里
     * 没有 serverId）。用户问「到底走的是哪个」时，界面必须能直接回答，而不是
     * 靠「哪个条目排在前」这种隐式规则去猜。
     */
    val sourceLabel: String
        get() = when (boundServer?.protocol) {
            StorageProtocol.SMB ->
                context.getString(
                    R.string.player_prefetch_fmt,
                    com.eleventv.tv.data.player.PrefetchPolicy.BLOCK_BYTES / 1024 / 1024,
                )
            StorageProtocol.WEBDAV -> "WebDAV · HTTP"
            StorageProtocol.NFS -> "NFS · v3"
            StorageProtocol.LOCAL -> "本地 · 文件"
            null -> "—"
        }

    /** 当前播放倍速（来自播放器的实际值，状态面板实时显示） */
    var statusSpeed by mutableStateOf(1f)
        private set

    /**
     * 本次播放器会话选定的倍速（跨集、切解码器重建播放器后继续生效）。
     * 不写回设置：倍速是「这一部/这一场」的临时偏好，退出播放器即恢复 1×。
     */
    private var playbackSpeed = 1f

    /** 轨道类面板的标题：音轨/字幕共用「轨道」，倍速面板显示「播放倍速」 */
    var panelTitleRes by mutableStateOf(R.string.player_tracks)
        private set

    // 解码方式（自动/硬件解码/软件解码）直接用 state.decoder 即可——
    // 它是响应式 mutableStateOf，switchDecoder 时更新，面板读到的是最新值。
    // 不再另设 statusDecoderKind 字段，避免与 decoder 重复维护。

    /** 视频轨标称帧率（fps），容器没写时为 null */
    var statusFrameRate by mutableStateOf<Float?>(null)
        private set

    // ---- 内部 ----

    /**
     * 本次媒体是否已做过「自动挑简体中文字幕」。
     * onTracksChanged 在轨道就绪、以及我们设置 override 之后都会回调；
     * 不先置这个标志就应用 override，会陷入「选轨→回调→再选轨」的循环。
     * 每次 start()（换集 / 重试 / 切解码器）重置，让新文件重新自动选一次。
     */
    private var autoSubtitleApplied = false

    /** 用户在字幕面板手动选过（含「关闭字幕」）：本次媒体不再自动干预 */
    private var subtitleChosenByUser = false

    /** 本文件的字幕/音轨偏好是否已恢复（标签匹配成功或确认无此轨） */
    private var subtitleRestored = false

    /** 本文件的音轨偏好是否已恢复 */
    private var audioRestored = false

    /**
     * 从真实视频轨判出的宽色域（PQ / HLG / BT.2020）。onTracksChanged 时更新。
     * 比文件名判定准：DV 片源很多只标 `HDR10` 甚至纯片名，文件名判不出，
     * 但轨道的 transferFunction = SMPTE2084(PQ) / AribStdB67(HLG) 一定判得出。
     */
    var videoIsWideGamut by mutableStateOf(false)
        private set

    /** start() 时拉取的本文件轨道偏好快照，onTracksChanged 里消费；null 表示没有记录 */
    private var pendingTrackPref: com.eleventv.tv.data.model.TrackPref? = null

    /**
     * 当前播放器绑定的服务器（B-01）。
     *
     * 合并条目里的文件可能来自不同服务器/协议（同一部剧 S1 在 SMB、S2 在 WebDAV），
     * 换集时必须按目标文件重新解析服务器；与当前绑定不同就重建 ExoPlayer，
     * 否则会拿旧协议/旧凭证的数据源去打开新文件。
     */
    // 用 Compose 状态：跨服换集后 sourceLabel 要跟着刷新
    private var boundServer: SmbServer? by mutableStateOf(repo.serverOf(initialFile.serverId))

    /** 外挂字幕列目录专用：独立于播放器，release() 时取消，避免 Activity 销毁后回调 */
    private val subtitleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 2.4.15：下一集预加载专用作用域。只做「预列目录 + 预读开头数据」，失败静默忽略，
     * 不能影响正在播放的正片；release() 时取消。
     */
    private val preloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var preloadJob: Job? = null
    private var preloadedFileId: String? = null

    /**
     * 按「服务器|共享|目录」缓存文件名清单（B-01：带上 serverId/share，避免多服务器
     * 同名目录串用字幕清单）；同一季换集不再列目录，换到别的季目录会自动重新列。
     * 用 ConcurrentHashMap：快速换集时会有多个 IO 协程并发查/写缓存，
     * 普通 HashMap 并发写是未定义行为（ART 上可能损坏桶链）。
     */
    private val siblingCache = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    /**
     * 必须在 [init] 之前声明：init 会立刻调用 start()，而 Kotlin 按声明顺序执行
     * 属性初始化器。放在文件末尾的话，start() 里的 playGeneration++ 会被之后的
     * `= 0` 初始化器清零，导致异步起播的「代际校验」永远失配、播放器不 prepare。
     */
    private var released = false

    /**
     * Activity 已进入后台（B-13-1）：异步列外挂字幕期间若切到后台，回调回到主线程时
     * 不能把视频在后台直接拉起播放；[onHostResume] 时清掉。
     */
    @Volatile
    private var pausedByHost = false

    /** 每次 start() 递增：作废「换集 / 切解码器 / 退出前就已排队」的异步任务 */
    private var playGeneration = 0

    /** 2.4.15：本次播放是否已经自动跳过片头 / 片尾（每集各一次，换集/重试重置） */
    private var introSkippedForFile = false
    private var outroSkippedForFile = false

    private var player: ExoPlayer = buildPlayer(boundServer)
    private val handler = Handler(Looper.getMainLooper())

    /**
     * 2.4.13：当前期望播放的媒体 id（`MediaItem.mediaId = MediaFile.id`）。
     *
     * `start()` 先登记目标文件，但真正的 `setMediaItem` 要等外挂字幕列目录（最长 1.2s）；
     * 这段窗口里旧片仍在解码/缓冲，迟到的 `onVideoSizeChanged` / `onRenderedFirstFrame`
     * 会写进已切到新片的 [aspectTransition]。事件到达时用 [isEventForCurrentMedia]
     * 过滤：`setMediaItem(C)` 之前 `player.currentMediaItem` 仍是 B，旧事件天然被丢弃。
     */
    private var expectedMediaId: String = ""

    private fun isEventForCurrentMedia(): Boolean =
        PlayerPolicy.isEventForMedia(expectedMediaId, player.currentMediaItem?.mediaId)

    /**
     * 2.4.13：首帧兜底提交。纯音频、首帧前 EOS 或异常路径可能不回调
     * `onRenderedFirstFrame`；STATE_READY 后延时仍无首帧就强制提交待定比例。
     * 首帧正常到达 / 换集 / 退出时取消。
     */
    private val aspectFallback = object : Runnable {
        override fun run() {
            if (released || !isEventForCurrentMedia()) return
            applyAspectTransition(aspectTransition.forceCommit())
        }
    }

    /** 只给 SurfaceView 绑定画面用；其余控制一律走本类方法，避免 UI 直接改播放器状态 */
    internal val surfacePlayer: ExoPlayer get() = player

    private val ticker = object : Runnable {
        override fun run() {
            syncProgress()
            handler.postDelayed(this, TICK_MS)
        }
    }

    /** 所有「让进度同步循环活着」的路径统一走这里，避免重复或漏挂 */
    private fun ensureTicker() {
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    private val mainActions: List<OsdAction> = buildList {
        add(OsdAction.PlayPause)
        add(OsdAction.Back10)
        add(OsdAction.Forward10)
        add(OsdAction.Audio)
        // 按「季 × 1000 + 集」数，而不是直接数文件：SMB + WebDAV 双条目都启用时
        // 同一集会有两份文件，直接数会在一集的剧里凭空多出一个「选集」按钮
        if (entry.files.map { it.seasonNumber * 1000 + it.episodeNumber }.distinct().size > 1) {
            add(OsdAction.Episodes)
        }
        add(OsdAction.Subtitle)
        add(OsdAction.Speed)
        add(OsdAction.Decoder)
        add(OsdAction.Info)
    }

    init {
        if (boundServer == null) {
            error = context.getString(R.string.player_no_server)
            errorInfo = PlaybackErrorInfo(kind = PlaybackFailureKind.UNKNOWN)
        } else {
            start(file, resumePositionOf(file))
        }
    }

    override fun release() {
        released = true
        // 列目录可能还在 IO 线程上跑：取消掉，别让它在 Activity 销毁后
        // 回来 post 一个 setMediaItem 到已释放的播放器上
        subtitleScope.cancel()
        preloadJob?.cancel()
        preloadScope.cancel()
        handler.removeCallbacksAndMessages(null)
        saveProgress()
        runCatching { player.release() }
    }

    /**
     * Activity 进入后台。
     *
     * 必须在 onPause 就暂停并落库：TV 上按 Home 键后进程可能立刻被回收，
     * 等到 onDestroy 才保存会丢掉最后几分钟的进度。
     */
    override fun onHostPause() {
        // finish() 是异步的：onPause 完全可能晚于 onDestroy 里的 release() 到达，
        // 此时碰 player 会抛 IllegalStateException（LivePlayerState 早已加了这个守卫）。
        if (released) return
        pausedByHost = true
        runCatching { if (player.isPlaying) player.pause() }
        saveProgress()
    }

    /** 回到前台：允许后续异步起播回调恢复自动播放（B-13-1） */
    override fun onHostResume() {
        pausedByHost = false
    }

    // ---------------- 播放控制 ----------------

    fun togglePlayPause() {
        if (player.playbackState == Player.STATE_ENDED) {
            ended = false
            player.seekTo(0)
            player.play()
            // ENDED 时 ticker 被摘掉，而重播不走 start()；不在这里挂回来，
            // 进度同步、5 秒落盘、12 秒取流超时提示会一直停摆到下次换集。
            ensureTicker()
        } else if (player.isPlaying) {
            player.pause()
        } else {
            player.play()
        }
    }

    fun seekBy(deltaMs: Long) {
        // 播完后回拖/前进会离开结尾状态，常驻提示同步撤掉
        if (ended) ended = false
        val duration = if (durationMs > 0) {
            durationMs
        } else {
            player.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: 0L
        }
        // 时长未知（刚起播/直播源/容器没写 duration）时不能拿 0 当上界：
        // `coerceIn(0, 0)` 会把目标一律压成 0，按一下「前进 10 秒」反而跳回片头。
        val raw = player.currentPosition + deltaMs
        val target = if (duration > 0) raw.coerceIn(0L, duration) else raw.coerceAtLeast(0L)
        player.seekTo(target)
        positionMs = target
    }

    /** 换集（选集面板 / 自动连播）。 */
    fun playFile(target: MediaFile) {
        if (target.id == file.id) return
        saveProgress()
        file = target
        autoRetryCount = 0
        decoderFallbacks = 0
        closePanel()
        selected = 0
        start(target, 0L)
    }

    /**
     * 同一集可能有两份文件。
     *
     * 起因：同一台 NAS 同时配了 SMB 与 WebDAV 两个条目且都启用时，扫描会各收一遍，
     * 媒体库按标题合并后一个条目里同一集就有两份（「选集里每集出现两次」）。
     * 规则与单测在 [PlaybackRules.uniqueFiles]。
     */
    private fun uniqueFiles(): List<MediaFile> = PlaybackRules.uniqueFiles(entry.files, file.id)

    private fun nextEpisode(): MediaFile? = PlaybackRules.nextEpisode(uniqueFiles(), file.id)

    /** 切换解码方式：属性名 decoder 已经占用了 setDecoder 的 JVM 签名，这里换个名字 */
    fun switchDecoder(target: Decoder) {
        if (target == decoder) return
        applyDecoder(target, player.currentPosition, player.isPlaying)
    }

    /**
     * 解码失败时换一种解码方式并立刻重试。
     *
     * 只在错误页出现（[errorIsDecode]），目标档位由 [PlayerCompat.nextDecoderOnFailure]
     * 决定：自动 / 硬解失败改软解，软解失败改硬解。
     */
    fun switchDecoderAndRetry() {
        val target = PlayerCompat.nextDecoderOnFailure(decoder)
        applyDecoder(target, positionMs, autoPlay = true)
    }

    private fun applyDecoder(target: Decoder, startMs: Long, autoPlay: Boolean) {
        if (target == decoder) return
        decoder = target
        // 通知调用方；PlayerActivity 传的是空 lambda，所以切档只在本 PlayerState（本次播放器会话，
        // 含换集）内生效，不回写全局设置（审查 P1-17）。
        onDecoderChosen(target)
        // 先摘 ticker 再释放旧 player，避免释放期间的同步回调把旧状态写入新播放器；
        // ticker 在 start() 里会重新 post
        handler.removeCallbacks(ticker)
        runCatching { player.release() }
        player = buildPlayer(boundServer)
        playerToken++
        start(file, startMs, autoPlay = autoPlay)
        // 解码档位名走资源：Decoder.label 是数据层中文，英文/繁中界面下提示会夹简中
        showToast(context.getString(target.labelRes))
    }

    fun exit() {
        saveProgress()
        onExit()
    }

    /** 出错后原地重试：不换集、不丢位置 */
    fun retry() {
        // 用户手动重试重新给自动恢复预算；自动延迟回调不走这里（见 autoRestart），
        // 否则每次自动重试又把计数清零会无限循环。
        autoRetryCount = 0
        // 2.4.10 审查 P3-4：解码回退预算与网络重试预算一起复位，手动重试后仍能自动切解码
        decoderFallbacks = 0
        errorSelected = 0
        start(file, positionMs)
    }

    /** 自动退避重试的入口：保留已消耗的自动重试计数，不重置预算。 */
    private fun autoRestart() {
        errorSelected = 0
        start(file, positionMs)
    }

    /** 错误页：左右切换选中按钮，OK 激活。全消费，不给系统。 */
    private fun onHorizontalError(dir: Int): Boolean {
        errorSelected = (errorSelected + dir + errorButtonCount) % errorButtonCount
        return true
    }

    /** 错误页按钮横排，上下无目标；但仍要消费掉，避免漏给系统焦点搜索。 */
    private fun onVerticalError(dir: Int): Boolean = true

    private fun onCenterError(): Boolean {
        when (errorSelected) {
            0 -> retry()
            1 -> if (errorIsDecode) switchDecoderAndRetry() else exit()
            else -> exit()
        }
        return true
    }

    /** 错误页按钮数：解码类错误多一个「换解码方式重试」 */
    private val errorButtonCount: Int get() = if (errorIsDecode) 3 else 2

    /**
     * 设置里的字幕字号倍数，夹在可视范围内防止调出屏外。
     *
     * 上限跟着设置里的最大档走（2.6×），这里留到 3.0 而不是恰好等于它：
     * 以后再加一档时忘了改这里，表现是「选了没反应」，比直接夹死更难查。
     */
    val subtitleScale: Float get() = settings.subtitleSizeScale.coerceIn(0.6f, 3f)

    /** 字幕底衬不透明度 */
    val subtitleBgAlpha: Float get() = settings.subtitleBgAlpha.coerceIn(0f, 1f)

    /** OSD 顶部标题用的剧名 */
    val seriesTitle: String get() = entry.displayTitle

    /** 电影没有季/集：顶栏与选集面板都不该给电影打 E1 角标 */
    val isMovie: Boolean get() = entry.kind == com.eleventv.tv.data.model.MediaKind.MOVIE

    /**
     * 当前播放文件的字幕色调档：SDR（纯白）/ HDR（浅灰）/ DV（深灰）。
     *
     * DV 峰值 1000~4000 nit、白字幕更冲眼，用最深的灰；HDR10 峰值 1000 nit，
     * 灰太深反而发闷看不清，用浅一档的灰。两档分开设（用户反馈「DV 可以了、
     * HDR 太暗」）。[file] 与 [videoIsWideGamut] 都响应式，换集自动重算、
     * 轨道就绪后判定更准。
     */
    val subtitleTone: SubtitleTone
        get() = subtitleToneOf(
            com.eleventv.tv.data.scan.FilenameParser.dynamicRangeOf(file.fileName),
            videoIsWideGamut,
        )

    /**
     * 从当前视频轨判宽色域。放在 [onTracksChanged] 最前面调用：
     * - transferFunction = SMPTE2084(ST2084/PQ，HDR10/HDR10+/DV) 或 HLG；
     * - 或色域 = BT.2020。三者命中任一即宽色域。
     * 文件名判不出来的 DV（只标 HDR10 / 纯片名）在这里一定判得出。
     * SDR 源三者都不命中，保持纯白字幕。
     */
    private fun detectWideGamut(tracks: Tracks) {
        val videoGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        var wide = false
        for (group in videoGroups) {
            // 不限定 isTrackSupported：colorInfo 是 format 属性，与本机能否解码无关。
            // DV 轨在未装杜比解码的 TV 上首次 onTracksChanged 常 isSupported=false，
            // 若跳过它，宽色域就会漏判、字幕仍按纯白渲染（用户反馈「DV 没降亮度」的隐患）。
            for (i in 0 until group.length) {
                val info = group.getTrackFormat(i).colorInfo ?: continue
                if (info.colorTransfer == C.COLOR_TRANSFER_ST2084 ||
                    info.colorTransfer == C.COLOR_TRANSFER_HLG ||
                    info.colorSpace == C.COLOR_SPACE_BT2020
                ) {
                    wide = true
                    break
                }
            }
            if (wide) break
        }
        videoIsWideGamut = wide
        Log.i(TAG, "宽色域判定（轨道 colorInfo）：$wide")
    }

    /** 主 OSD 的按钮顺序，界面必须与按键处理用同一份 */
    val osdActions: List<OsdAction> get() = mainActions

    // ---------------- 按键 ----------------

    /**
     * @return true 表示已消费。返回 false 时交给系统（例如音量键）。
     */
    override fun handleKey(event: KeyEvent): Boolean {
        // 错误态：页面只剩「重试 / 退出」两个按钮，遥控器按键全在这里消化。
        // 必须放在抬起/OSD 逻辑之前——错误时 OSD 已隐藏，方向键若走系统焦点搜索，
        // 会去搜 Compose 焦点（本播放器按键不走焦点），按钮就永远选不动、OK 也按不到。
        if (error != null) {
            if (event.action != KeyEvent.ACTION_DOWN) return true
            return when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> onHorizontalError(-1)
                KeyEvent.KEYCODE_DPAD_RIGHT -> onHorizontalError(1)
                KeyEvent.KEYCODE_DPAD_UP -> onVerticalError(-1)
                KeyEvent.KEYCODE_DPAD_DOWN -> onVerticalError(1)
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                    onCenterError()
                else -> false
            }
        }

        // 只处理按下（含长按重复），抬起一律吞掉，避免和 DOWN 的语义重复
        if (event.action != KeyEvent.ACTION_DOWN) {
            return CONSUMED_KEYS.contains(event.keyCode)
        }

        // 任何操作都重新计时：OSD 隐藏靠空闲，不靠按键类型
        if (osd != OsdMode.Hidden) armAutoHide()

        return when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> {
                togglePlayPause()
                showOsd(OsdMode.Main)
                true
            }

            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (repeatSeekAllowed(event.repeatCount)) seekBy(SEEK_STEP)
                showOsd(OsdMode.Seek)
                true
            }

            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (repeatSeekAllowed(event.repeatCount)) seekBy(-SEEK_STEP)
                showOsd(OsdMode.Seek)
                true
            }

            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                onCenter()

            KeyEvent.KEYCODE_DPAD_LEFT -> onHorizontal(-1, event.repeatCount)

            KeyEvent.KEYCODE_DPAD_RIGHT -> onHorizontal(1, event.repeatCount)

            KeyEvent.KEYCODE_DPAD_UP -> onVertical(-1)

            KeyEvent.KEYCODE_DPAD_DOWN -> onVertical(1)

            else -> false
        }
    }

    private fun onCenter(): Boolean = when (osd) {
        OsdMode.Hidden -> {
            if (ended) {
                // 播完界面：OK 激活当前高亮的按钮（重播 / 返回）
                if (endedChoice == EndedChoice.Back) {
                    exit()
                } else {
                    togglePlayPause()
                    showOsd(OsdMode.Main)
                }
            } else {
                togglePlayPause()
                showOsd(OsdMode.Main)
            }
            true
        }

        OsdMode.Main -> {
            activate(mainActions.getOrNull(selected) ?: OsdAction.PlayPause)
            true
        }

        OsdMode.Seek -> {
            // 拖动过程中已经在 seek，OK 只是收起 OSD
            osd = OsdMode.Main
            armAutoHide()
            true
        }

        OsdMode.Tracks, OsdMode.Episodes -> {
            options.getOrNull(selected)?.onPick?.invoke()
            true
        }

        OsdMode.Info -> {
            // 状态面板只读：OK 关掉回到主 OSD
            closeInfo()
            true
        }
    }

    /**
     * 长按重复事件是否放行。
     *
     * 系统长按按自己的重复率发 DOWN（部分 ROM 40ms 一次），一次长按能触发上百次
     * `seekTo`。这里把重复事件按 [SEEK_REPEAT_THROTTLE_MS] 节流，首次按下
     * （`repeatCount == 0`）不受限，手感与单次按键完全一致。
     */
    private var lastSeekAt = 0L

    private fun repeatSeekAllowed(repeatCount: Int): Boolean {
        val now = SystemClock.uptimeMillis()
        if (repeatCount > 0 && now - lastSeekAt < SEEK_REPEAT_THROTTLE_MS) return false
        lastSeekAt = now
        return true
    }

    private fun onHorizontal(dir: Int, repeatCount: Int = 0): Boolean = when (osd) {
        OsdMode.Hidden -> {
            if (ended) {
                // 播完界面：左右在「重播 / 返回」两个按钮间移动，不再直接 seek；
                // 要拖进度按上/下唤出 OSD 再左右即可
                endedChoice = PlaybackRules.moveEndedChoice(dir)
            } else {
                // 节流掉的重复事件仍然返回 true（已消费），否则会漏给系统变成焦点搜索
                if (repeatSeekAllowed(repeatCount)) seekBy(dir * SEEK_STEP)
                showOsd(OsdMode.Seek)
            }
            true
        }

        OsdMode.Seek -> {
            if (repeatSeekAllowed(repeatCount)) {
                seekBy(dir * SEEK_STEP)
                armAutoHide()
            }
            true
        }

        OsdMode.Main -> {
            val size = mainActions.size
            selected = (selected + dir + size) % size
            armAutoHide()
            true
        }

        // 面板是纵向列表，左右不参与
        OsdMode.Tracks, OsdMode.Episodes -> true

        // 状态面板只读：左右不动
        OsdMode.Info -> true
    }

    private fun onVertical(dir: Int): Boolean {
        // 隐藏状态下上下都只是唤出 OSD：全屏播放器没有可滚动的列表
        if (osd == OsdMode.Hidden) {
            showOsd(OsdMode.Main)
            return true
        }

        when (osd) {
            OsdMode.Main -> {
                if (dir < 0) {
                    osd = OsdMode.Seek
                } else {
                    osd = OsdMode.Hidden
                    handler.removeCallbacks(autoHide)
                }
            }

            OsdMode.Seek -> osd = if (dir > 0) OsdMode.Main else OsdMode.Seek

            OsdMode.Tracks, OsdMode.Episodes -> {
                val size = options.size
                if (size > 0) selected = (selected + dir + size) % size
            }

            OsdMode.Info -> closeInfo()

            OsdMode.Hidden -> Unit
        }
        armAutoHide()
        return true
    }

    /** 返回键由 OnBackPressedDispatcher 转进来：Android 13+ 的返回手势走不到 onKeyDown。 */
    override fun handleBack(): Boolean = onBack()

    private fun onBack(): Boolean = when (osd) {
        OsdMode.Hidden -> {
            exit()
            true
        }

        OsdMode.Main, OsdMode.Seek -> {
            osd = OsdMode.Hidden
            handler.removeCallbacks(autoHide)
            true
        }

        OsdMode.Tracks, OsdMode.Episodes -> {
            closePanel()
            selected = 0
            armAutoHide()
            true
        }

        OsdMode.Info -> {
            closeInfo()
            true
        }
    }

    private fun activate(action: OsdAction) {
        when (action) {
            OsdAction.PlayPause -> togglePlayPause()
            OsdAction.Back10 -> seekBy(-SEEK_STEP)
            OsdAction.Forward10 -> seekBy(SEEK_STEP)
            OsdAction.Audio -> openPanel(OsdMode.Tracks, buildAudioOptions())
            OsdAction.Subtitle -> openPanel(OsdMode.Tracks, buildSubtitleOptions())
            OsdAction.Speed -> openPanel(OsdMode.Tracks, buildSpeedOptions(), R.string.osd_speed)
            OsdAction.Decoder -> {
                val next = when (decoder) {
                    Decoder.Auto -> Decoder.Hardware
                    Decoder.Hardware -> Decoder.Software
                    Decoder.Software -> Decoder.Auto
                }
                switchDecoder(next)
            }

            OsdAction.Episodes -> openPanel(OsdMode.Episodes, buildEpisodeOptions())
            OsdAction.Info -> openInfo()
        }
        armAutoHide()
    }

    private fun openPanel(
        mode: OsdMode,
        items: List<PanelOption>,
        @StringRes titleRes: Int = R.string.player_tracks,
    ) {
        panelTitleRes = titleRes
        options = items
        selected = items.indexOfFirst { it.selected }.coerceAtLeast(0)
        osd = mode
        armAutoHide()
    }

    /** 打开状态面板：不占用 [options] / [selected]，返回 Main 时高亮不丢。 */
    private fun openInfo() {
        // 打开前刷新一次，保证面板里是最新数据（不依赖下一次 ticker）
        refreshInfo()
        osd = OsdMode.Info
        handler.removeCallbacks(autoHide)
    }

    /** 关掉状态面板，回到主 OSD。selected 保持不动，焦点回到刚才按的按钮。 */
    private fun closeInfo() {
        osd = OsdMode.Main
        armAutoHide()
    }

    /**
     * 把播放器的实时状态写进 [statusResolution] / [statusVideoCodec] 等。
     *
     * 由两处驱动：
     * - 打开面板时手动刷一次（[openInfo]）；
     * - 每 500ms 的进度 ticker 调一次，面板开着时数字能实时跳（码率/缓冲/倍速都会变）。
     * 字段都是 mutableStateOf，值没变时直接赋相同引用不会触发重组，开销可忽略。
     */
    private fun refreshInfo() {
        // 分辨率
        val tracks = player.currentTracks
        var res: String? = null
        var codec: String? = null
        var bitrate = 0
        var frameRate: Float? = null
        var hdr: String? = null
        var audioDesc: String? = null
        for (group in tracks.groups) {
            when (group.type) {
                C.TRACK_TYPE_VIDEO -> {
                    for (i in 0 until group.length) {
                        if (!group.isTrackSelected(i)) continue
                        val f = group.getTrackFormat(i)
                        val w = f.width
                        val h = f.height
                        if (w > 0 && h > 0) res = "$w×$h"
                        codec = f.codecs
                        // 容器常不写码率（MKV/TS 大量为 0）：fallback 到下载字节/已播时长估算
                        if (f.bitrate > 0) {
                            bitrate = f.bitrate
                        } else {
                            bitrate = estimateBitrate()
                        }
                        // 帧率：0 / C.TIME_UNSET（2.147e9）都当未知，交给 fallback 估算
                        val fr = f.frameRate
                        if (fr > 0f && fr < 100f) frameRate = fr
                        val ci = f.colorInfo
                        if (ci != null) {
                            hdr = when {
                                // 杜比视界：文件名标 DV，或 profile 含 rpu 时最可靠
                                ci.colorTransfer == C.COLOR_TRANSFER_ST2084 &&
                                    com.eleventv.tv.data.scan.FilenameParser.dynamicRangeOf(file.fileName) == "DV" -> "DV"
                                ci.colorTransfer == C.COLOR_TRANSFER_HLG -> "HLG"
                                ci.colorTransfer == C.COLOR_TRANSFER_ST2084 -> "HDR10"
                                ci.colorSpace == C.COLOR_SPACE_BT2020 -> "HDR"
                                else -> null
                            }
                        }
                        break
                    }
                }
                C.TRACK_TYPE_AUDIO -> {
                    for (i in 0 until group.length) {
                        if (!group.isTrackSelected(i)) continue
                        val f = group.getTrackFormat(i)
                        audioDesc = buildString {
                            f.codecs?.let { append(shortenCodec(it)) }
                            if (f.channelCount > 0) append(" · ${f.channelCount}ch")
                            if (f.bitrate > 0) append(" · ${f.bitrate / 1000}kbps")
                        }.trim(' ', '·')
                        break
                    }
                }
                else -> Unit
            }
        }
        statusResolution = res
        statusVideoCodec = codec
        statusVideoBitrate = bitrate
        statusFrameRate = frameRate
        statusHdr = hdr
        statusAudioDesc = audioDesc
        statusSpeed = player.playbackParameters.speed
    }

    /**
     * 容器没写码率（MKV/TS 常见）时的兜底估算：
     * 整流码率（文件大小 ÷ 总时长，kbps）减去选中音频轨码率，近似出视频部分的码率。
     *
     * - 大小与时长都是扫描/播放时已知的可靠量，估出来稳定不跳；
     * - 音频轨码率没写（0）时减的是 0，结果略偏大（还含音频），可接受——
     *   面板是给用户看个数量级，不是测量工具；
     * - 大小或时长未知（直播流）时返回 0，面板显示 "—"。
     */
    private fun estimateBitrate(): Int {
        val size = file.sizeBytes
        val dur = durationMs
        if (size <= 0L || dur <= 0L) return 0
        val totalKbps = (size * 8 / dur).toInt()
        var audioKbps = 0
        for (g in player.currentTracks.groups) {
            if (g.type != C.TRACK_TYPE_AUDIO) continue
            for (i in 0 until g.length) {
                if (g.isTrackSelected(i)) {
                    audioKbps += g.getTrackFormat(i).bitrate.coerceAtLeast(0) / 1000
                    break
                }
            }
        }
        return ((totalKbps - audioKbps).coerceAtLeast(0)) * 1000
    }

    /** 编码名缩短：HEVC/H.265 → HEVC，AVC/H.264 → AVC，E-AC3 → E-AC3，DTS-HD MA → DTS-MA */
    private fun shortenCodec(raw: String?): String? = when {
        raw == null -> null
        raw.contains("HEVC", ignoreCase = true) || raw.contains("265", ignoreCase = true) -> "HEVC"
        raw.contains("AVC", ignoreCase = true) || raw.contains("264", ignoreCase = true) -> "AVC"
        raw.contains("E-AC3", ignoreCase = true) -> "E-AC3"
        raw.contains("DTS", ignoreCase = true) -> "DTS"
        raw.contains("AAC", ignoreCase = true) -> "AAC"
        raw.contains("FLAC", ignoreCase = true) -> "FLAC"
        raw.contains("TRUEHD", ignoreCase = true) -> "TrueHD"
        else -> raw
    }

    // ---------------- OSD 生命周期 ----------------

    private val autoHide = Runnable {
        osd = OsdMode.Hidden
        options = emptyList()
    }

    private fun armAutoHide() {
        handler.removeCallbacks(autoHide)
        // 面板（音轨/字幕/选集）不收：用户正在做多步选择，被收掉要重来。
        // 主 OSD 与进度条会停留很久不动，必须收，否则静态高亮在 OLED 上会留残影。
        when (osd) {
            OsdMode.Main -> handler.postDelayed(autoHide, AUTO_HIDE_MS)
            OsdMode.Seek -> handler.postDelayed(autoHide, SEEK_HIDE_MS)
            else -> Unit
        }
    }

    /** 关掉面板回到主 OSD：必须同时重置选中项，否则高亮会停在一个不存在的下标上 */
    private fun closePanel() {
        options = emptyList()
        osd = OsdMode.Main
        selected = 0
        armAutoHide()
    }

    private fun showOsd(mode: OsdMode) {
        // 主 OSD 与进度条之间切换时保留选中项：用户把焦点挪到「字幕」，
        // OSD 自动隐藏后再按 OK，焦点不该被弹回「播放/暂停」。
        // 只有打开面板（轨道/选集）时才重置——那是一份全新的列表。
        val keepSelection = mode != OsdMode.Tracks && mode != OsdMode.Episodes &&
            osd != OsdMode.Tracks && osd != OsdMode.Episodes
        if (!keepSelection) selected = 0
        selected = selected.coerceIn(0, (mainActions.size - 1).coerceAtLeast(0))
        osd = mode
        armAutoHide()
    }

    private val clearToast = Runnable { toast = null }

    private fun showToast(text: String) {
        toast = text
        // 连续弹提示时先撤掉上一条的清空定时，否则新提示会被上一条的回调提前清掉
        handler.removeCallbacks(clearToast)
        handler.postDelayed(clearToast, 1600)
    }

    // ---------------- 轨道 ----------------

    private fun buildAudioOptions(): List<PanelOption> {
        val result = mutableListOf<PanelOption>()
        player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.forEach { group ->
            for (i in 0 until group.length) {
                val format = group.getTrackFormat(i)
                val label = format.label
                    ?: format.language?.let { Locale.forLanguageTag(it).displayLanguage }
                    ?: context.getString(R.string.player_audio_track_fmt, result.size + 1)
                result += PanelOption(
                    label = label,
                    detail = buildString {
                        format.codecs?.let { append(it) }
                        if (format.channelCount > 0) {
                            append(" · ")
                            append(context.getString(R.string.player_channels_fmt, format.channelCount))
                        }
                        if (format.bitrate > 0) append(" · ${format.bitrate / 1000} kbps")
                    }.trim(' ', '·'),
                    selected = group.isTrackSelected(i),
                    onPick = {
                        applyOverride(group, i)
                        rememberPick(audioLabel = label)
                        closePanel()
                        showToast(context.getString(R.string.player_audio_toast_fmt, label))
                    },
                )
            }
        }
        if (result.isEmpty()) {
            result += PanelOption(context.getString(R.string.player_no_audio), null, false) { }
        }
        return result
    }

    private fun buildSubtitleOptions(): List<PanelOption> {
        val result = mutableListOf<PanelOption>()

        val subtitleGroups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        val disabled = player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)

        result += PanelOption(
            label = context.getString(R.string.player_subtitle_off),
            detail = null,
            selected = disabled || subtitleGroups.none { g -> (0 until g.length).any { g.isTrackSelected(it) } },
            onPick = {
                // 用户主动关掉了字幕，别让自动选轨又把它打开
                subtitleChosenByUser = true
                player.trackSelectionParameters = player.trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
                rememberPick(subtitleOff = true)
                closePanel()
                showToast(context.getString(R.string.player_subtitle_off_toast))
            },
        )

        subtitleGroups.forEach { group ->
            for (i in 0 until group.length) {
                val format = group.getTrackFormat(i)
                val label = trackLabelOf(group, i)
                result += PanelOption(
                    label = label,
                    detail = format.codecs,
                    selected = !disabled && group.isTrackSelected(i),
                    onPick = {
                        // 用户手动选了轨（哪怕是繁体），本次媒体不再自动干预
                        subtitleChosenByUser = true
                        applyOverride(group, i)
                        rememberPick(subtitleLabel = label)
                        closePanel()
                        showToast(context.getString(R.string.player_subtitle_toast_fmt, label))
                    },
                )
            }
        }

        if (subtitleGroups.isEmpty()) {
            result += PanelOption(
                label = context.getString(R.string.player_no_subtitle),
                detail = context.getString(R.string.player_no_subtitle_desc),
                selected = false,
            ) { }
        }

        // 2.4.14：字幕时间轴微调。点一次调 0.5 秒，面板保持打开并刷新当前偏移；
        // 偏移按文件记住，下次打开同一文件自动恢复。
        val delayText = context.getString(
            R.string.player_subtitle_delay_fmt,
            formatSubtitleDelay(subtitleDelayMs),
        )
        val minusIndex = result.size
        result += PanelOption(
            label = context.getString(R.string.player_subtitle_delay_minus),
            detail = delayText,
            selected = false,
            onPick = {
                adjustSubtitleDelay(-SUBTITLE_DELAY_STEP_MS)
                refreshSubtitlePanel(minusIndex)
            },
        )
        val plusIndex = result.size
        result += PanelOption(
            label = context.getString(R.string.player_subtitle_delay_plus),
            detail = delayText,
            selected = false,
            onPick = {
                adjustSubtitleDelay(SUBTITLE_DELAY_STEP_MS)
                refreshSubtitlePanel(plusIndex)
            },
        )
        if (subtitleDelayMs != 0) {
            val resetIndex = result.size
            result += PanelOption(
                label = context.getString(R.string.player_subtitle_delay_reset),
                detail = delayText,
                selected = false,
                onPick = {
                    resetSubtitleDelay()
                    refreshSubtitlePanel(resetIndex)
                },
            )
        }
        return result
    }

    /** 调完字幕偏移后刷新面板内容并保持焦点在刚按的那一项上 */
    private fun refreshSubtitlePanel(keepSelected: Int) {
        if (osd != OsdMode.Tracks) return
        options = buildSubtitleOptions()
        selected = keepSelected.coerceIn(0, (options.size - 1).coerceAtLeast(0))
        armAutoHide()
    }

    private fun buildSpeedOptions(): List<PanelOption> =
        SPEED_STEPS.map { speed ->
            PanelOption(
                label = speedLabel(speed),
                detail = if (speed == 1f) context.getString(R.string.player_speed_normal) else null,
                selected = kotlin.math.abs(playbackSpeed - speed) < 0.001f,
                onPick = { chooseSpeed(speed) },
            )
        }

    private fun chooseSpeed(speed: Float) {
        playbackSpeed = speed
        player.setPlaybackSpeed(speed)
        statusSpeed = speed
        closePanel()
        showToast(context.getString(R.string.player_speed_toast_fmt, speedLabel(speed)))
    }

    private fun buildEpisodeOptions(): List<PanelOption> =
        uniqueFiles()
            .sortedBy { it.seasonNumber * 1000 + it.episodeNumber }
            .map { f ->
                PanelOption(
                    // 电影不分集：不打 E1 角标，直接用片名（没有片名就留空，界面显示 detail）
                    label = f.episodeLabel(isMovie = isMovie).ifBlank { entry.displayTitle },
                    detail = f.quality,
                    selected = f.id == file.id,
                    onPick = { playFile(f) },
                )
            }

    private fun applyOverride(group: Tracks.Group, trackIndex: Int) {
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIndex))
            .build()
    }

    /**
     * 只覆盖音轨，**不碰字幕轨的启用状态**。
     *
     * [applyOverride] 为了自动挂字幕会顺手 `setTrackTypeDisabled(TEXT, false)`；
     * 若音轨恢复复用它，就会把用户手动关掉的字幕重新打开——而音轨恢复现在
     * 跑在字幕分支之前，这种副作用会直接推翻「关字幕」的用户意图。
     */
    private fun applyAudioOverride(group: Tracks.Group, trackIndex: Int) {
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIndex))
            .build()
    }

    /**
     * 轨标签的取值与面板展示保持一致（label → language → 兜底序号）。
     * 记住的选择存的就是这个人可读标签：同片重扫后 MediaTrackGroup 是新对象，
     * 只能靠标签跨会话匹配；标签对不上就静默回落自动选轨，不报错。
     */
    private fun trackLabelOf(group: Tracks.Group, index: Int): String {
        val format = group.getTrackFormat(index)
        return format.label
            ?: format.language?.let { Locale.forLanguageTag(it).displayLanguage }
            ?: if (group.type == C.TRACK_TYPE_TEXT) {
                context.getString(R.string.player_subtitle_track_fmt, index + 1)
            } else {
                context.getString(R.string.player_audio_track_fmt, index + 1)
            }
    }

    private fun findByLabel(groups: List<Tracks.Group>, label: String): Pair<Tracks.Group, Int>? {
        for (group in groups) {
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                if (trackLabelOf(group, i) == label) return group to i
            }
        }
        return null
    }

    /**
     * 恢复记住的音轨选择。字幕侧走 onTracksChanged 的 rememberSubtitle 分支，
     * 这里只补音轨 override；记的轨不在了就什么都不做（ExoPlayer 默认选第一轨）。
     *
     * 必须由 [onTracksChanged] **无条件**调用（在字幕分支之前），因为音轨恢复与
     * 字幕选轨是两个独立关注点：无文本轨、无简中字幕的片源同样要恢复音轨。
     * 原实现只在字幕分支内部调用，导致这类片源每次都回到默认第 1 条音轨。
     */
    private fun restoreAudioPref(tracks: Tracks) {
        val label = pendingTrackPref?.audioLabel
        val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        // 判断规则在 PlaybackRules（纯逻辑、有单测钉住）：轨道未就绪时不能烧掉
        // audioRestored，否则真正带齐轨道的下一次回调反而不再恢复。
        if (!PlaybackRules.shouldRestoreAudio(label, audioRestored, audioGroups.size)) return
        audioRestored = true
        val hit = findByLabel(audioGroups, label ?: return) ?: return
        applyAudioOverride(hit.first, hit.second)
        Log.i(TAG, "恢复记住的音轨：$label")
    }

    /**
     * 把用户在面板里的选择写进本文件的轨道偏好。
     * 记录后同步更新 [pendingTrackPref]：同一会话里连续切轨时，后一次不能把
     * 前一次记住的另一类轨道选择冲掉。
     */
    private fun rememberPick(
        audioLabel: String? = null,
        subtitleLabel: String? = null,
        subtitleOff: Boolean = false,
        subtitleDelayMs: Int? = null,
    ) {
        val prev = pendingTrackPref
        // 合并规则只有一份：PlayerPolicy.mergeTrackPref（已由单测覆盖）
        val updated = PlayerPolicy.mergeTrackPref(
            prev = prev,
            fileId = file.id,
            audioLabel = audioLabel,
            subtitleLabel = subtitleLabel,
            subtitleOff = subtitleOff,
            subtitleDelayMs = subtitleDelayMs,
        )
        repo.saveTrackPref(
            file.id,
            updated.audioLabel,
            updated.subtitleLabel,
            updated.subtitleOff,
            updated.subtitleDelayMs,
        )
        pendingTrackPref = updated
    }

    // ---------------- 字幕时间轴微调（2.4.14） ----------------

    /**
     * 调整当前文件的字幕偏移（正数 = 字幕延后）。
     *
     * 改完立即生效：更新解析器读取的偏移并 seek 到当前位置，文本渲染器 flush 后
     * 会按新偏移重新解析当前时间点附近的字幕；同时记住到该文件的轨道偏好里。
     */
    fun adjustSubtitleDelay(deltaMs: Int) {
        val next = (subtitleDelayMs + deltaMs).coerceIn(-SUBTITLE_DELAY_MAX_MS, SUBTITLE_DELAY_MAX_MS)
        applySubtitleDelay(next)
    }

    fun resetSubtitleDelay() = applySubtitleDelay(0)

    private fun applySubtitleDelay(next: Int) {
        if (next == subtitleDelayMs) return
        subtitleDelayMs = next
        subtitleOffset.delayMs = next
        rememberPick(subtitleDelayMs = next)
        if (!released) {
            runCatching { player.seekTo(player.currentPosition.coerceAtLeast(0L)) }
        }
    }

    // ---------------- 自动跳过片头 / 片尾（2.4.15） ----------------

    /**
     * 自动跳过片头：仅剧集、仅起播/续播到片头靠前位置时触发一次。
     * 判定规则全在 [PlaybackRules.introSkipTarget]（有单测），这里只负责 seek 与提示。
     */
    private fun maybeSkipIntro() {
        if (isMovie || !settings.autoSkipIntro || introSkippedForFile) return
        val introMs = settings.introSkipSeconds.toLong() * 1000L
        val dur = durationMs.takeIf { it > 0L }
            ?: player.duration.takeIf { it > 0L && it != C.TIME_UNSET } ?: 0L
        val pos = player.currentPosition.coerceAtLeast(0L)
        val target = PlaybackRules.introSkipTarget(pos, dur, introMs, introSkippedForFile) ?: return
        introSkippedForFile = true
        player.seekTo(target)
        positionMs = target
        Log.i(TAG, "自动跳过片头：${pos}ms → ${target}ms")
        showToast(context.getString(R.string.player_skipped_intro_fmt, settings.introSkipSeconds))
    }

    /**
     * 自动跳过片尾：仅剧集、且确实有下一集时，剩余 [AppSettings.outroSkipSeconds] 秒直接切下一集。
     * 最后一集不跳（交给正常播完流程显示「已播放完毕」）。
     */
    private fun maybeSkipOutro() {
        if (isMovie || !settings.autoSkipOutro || outroSkippedForFile) return
        if (!player.isPlaying || player.playbackState != Player.STATE_READY) return
        val outroMs = settings.outroSkipSeconds.toLong() * 1000L
        val dur = durationMs.takeIf { it > 0L }
            ?: player.duration.takeIf { it > 0L && it != C.TIME_UNSET } ?: 0L
        val pos = player.currentPosition.coerceAtLeast(0L)
        if (!PlaybackRules.shouldSkipOutro(pos, dur, outroMs, outroSkippedForFile)) return
        val next = nextEpisode() ?: return
        outroSkippedForFile = true
        val generation = playGeneration
        showToast(context.getString(R.string.player_skipped_outro))
        Log.i(TAG, "自动跳过片尾：${pos}ms（剩余 ${dur - pos}ms），下一集 ${next.fileName}")
        // 不能在 ticker 里直接 playFile：syncProgress 返回后旧 ticker 还会 postDelayed，
        // 和 start() 里的 ensureTicker 叠加成两个 ticker。post 到下一轮消息再切。
        handler.post {
            if (released || generation != playGeneration) return@post
            if (next.id == file.id) return@post
            playFile(next)
        }
    }

    // ---------------- 下一集预加载（2.4.15） ----------------

    /**
     * 当前集 READY 后安排下一集预加载：先预列下一集目录（换集时外挂字幕清单直接命中
     * [siblingCache]，省掉最长 1.2s 的等待），再预读开头 [PRELOAD_BYTES] 预热 NAS 缓存与连接。
     * 全部在 IO 协程里做，失败只记日志，绝不影响正片。
     */
    private fun scheduleNextPreload() {
        val next = nextEpisode() ?: return
        if (!PlaybackRules.shouldPreloadNext(
                preloadEnabled = settings.preloadNextEpisode,
                hasNext = true,
                nextFileId = next.id,
                preloadedFileId = preloadedFileId,
            )
        ) return
        preloadedFileId = next.id
        val generation = playGeneration
        preloadJob?.cancel()
        preloadJob = preloadScope.launch {
            delay(PRELOAD_DELAY_MS)
            if (released || generation != playGeneration) return@launch
            runCatching { siblingNamesOf(next) }
            if (released || generation != playGeneration) return@launch
            val srv = repo.serverOf(next.serverId) ?: return@launch
            runCatching { prefetchHead(srv, next) }
                .onFailure { Log.d(TAG, "下一集预加载失败（不影响播放）：${it.message}") }
        }
    }

    /** 预读下一集开头一段数据（读后即丢，只为预热 NAS 缓存与协议连接） */
    private fun prefetchHead(srv: SmbServer, target: MediaFile) {
        val source = dataSourceFactoryFor(srv).createDataSource()
        var total = 0L
        try {
            source.open(DataSpec(uriForPath(srv, target.path)))
            val buf = ByteArray(PRELOAD_CHUNK_BYTES)
            while (total < PRELOAD_BYTES && !released) {
                val want = minOf(buf.size.toLong(), PRELOAD_BYTES - total).toInt()
                val n = source.read(buf, 0, want)
                if (n == C.RESULT_END_OF_INPUT || n <= 0) break
                total += n
            }
            if (total > 0L) Log.i(TAG, "已预加载下一集 ${target.fileName} 开头 ${total / 1024}KB")
        } finally {
            runCatching { source.close() }
        }
    }

    // ---------------- 播放器构建 ----------------

    private fun buildPlayer(srv: SmbServer?): ExoPlayer {
        // 2.4.15：音频直通开关打开时改用查询设备能力的 AudioSink（见 ElevenRenderersFactory）
        val renderers = ElevenRenderersFactory(context, settings.audioPassthrough).apply {
            setEnableDecoderFallback(true)
            // PREFER：优先用扩展软解。av1 走 dav1d（这台电视没有 AV1 硬解，只能软解）；
            // 扩展不支持的格式（h264/h265 等）会自动回退到 MediaCodec 硬解，不受影响。
            setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            if (decoder != Decoder.Auto) {
                setMediaCodecSelector(codecSelector(decoder))
            }
        }

        val builder = ExoPlayer.Builder(context, renderers)
        // 没有服务器时也允许建播放器：构造函数里要先能拿到 player 才能报错，
        // 直接抛异常会让 Activity 起不来，用户连「为什么播不了」都看不到
        srv?.let {
            val extractors = DefaultExtractorsFactory()
                .setSubtitleParserFactory(OffsetSubtitleParserFactory(subtitleOffset))
            builder.setMediaSourceFactory(
                DefaultMediaSourceFactory(dataSourceFactoryFor(it), extractors),
            )
        }

        return builder
            .setLoadControl(newLoadControl())
            .setSeekBackIncrementMs(SEEK_STEP)
            .setSeekForwardIncrementMs(SEEK_STEP)
            .build()
            .also { p ->
                p.addListener(this)
                // 2.4.11：新片首帧真正渲染后才提交待定比例，避免切集期间旧帧被新比例拉伸
                p.addAnalyticsListener(object : AnalyticsListener {
                    override fun onRenderedFirstFrame(
                        eventTime: AnalyticsListener.EventTime,
                        videoDecoderCounters: Any,
                        elapsedRealtimeMs: Long,
                    ) {
                        // 2.4.13：旧片迟到的首帧事件不能提交新片的待定比例
                        if (!isEventForCurrentMedia()) return
                        handler.removeCallbacks(aspectFallback)
                        applyAspectTransition(aspectTransition.onFirstFrameRendered())
                    }
                })
            }
    }

    /**
     * 按协议构造取流数据源工厂（2.4.15 从 buildPlayer 抽出）。
     * 播放器主链路与下一集预加载共用，避免两处协议分支漂移。
     */
    private fun dataSourceFactoryFor(srv: SmbServer): DataSource.Factory = when (srv.protocol) {
        StorageProtocol.SMB -> SmbDataSource.Factory(repo.smb, srv)
        // WebDAV 用按服务器证书 pin 构建的 OkHttp 数据源（审查 2.2.27 P2）：
        // 不再修改 HttpsURLConnection 的进程级默认 SSL 配置，TLS 信任范围只限本服务器；
        // 重连、退避、Range 断点续传仍由 Media3 Loader + DataSource 契约负责。
        StorageProtocol.WEBDAV -> WebDavDataSource.Factory(
            srv.tlsFingerprint.takeIf { fp -> fp.isNotBlank() },
        )
            .setDefaultRequestProperties(srv.davRequestHeaders())
            .setUserAgent(HTTP_USER_AGENT)
            .setConnectTimeoutMs(HTTP_CONNECT_TIMEOUT_MS)
            .setReadTimeoutMs(HTTP_READ_TIMEOUT_MS)
            // 字节统计挂到 HttpIoStats：WebDAV 之前没有读取量统计，
            // 缓冲卡住时 12 秒超时判定会恒走「0 字节」分支误报读取失败
            .setTransferListener(object : TransferListener {
                override fun onTransferInitializing(dataSource: DataSource, dataSpec: DataSpec, immediate: Boolean) {}
                override fun onTransferStart(dataSource: DataSource, dataSpec: DataSpec, immediate: Boolean) {}
                override fun onBytesTransferred(
                    dataSource: DataSource,
                    dataSpec: DataSpec,
                    immediate: Boolean,
                    bytes: Int,
                ) {
                    HttpIoStats.addTransfer(bytes)
                }
                override fun onTransferEnd(dataSource: DataSource, dataSpec: DataSpec, immediate: Boolean) {}
            })
        // NFS：自研 NFSv3/TCP 数据源，内部负责分块 READ、断线重连与重开文件
        StorageProtocol.NFS -> NfsDataSource.Factory(srv)
        // 本地 / USB：直接读文件（2.4.16）
        StorageProtocol.LOCAL -> FileDataSource.Factory()
    }

    /** 按协议构造视频 / 字幕文件 URI（2.4.15 从 start 与 buildMediaItem 抽出） */
    private fun uriForPath(srv: SmbServer, path: String): android.net.Uri = when (srv.protocol) {
        StorageProtocol.SMB -> android.net.Uri.Builder()
            .scheme("smb")
            .authority(srv.id)
            .path(path)
            .build()
        // WebDAV：真实 URL 直接交给 HttpDataSource，路径里的中文/空格已在 davUrl 里编码
        StorageProtocol.WEBDAV -> srv.davUrl(path).toUri()
        // NFS：自定义 scheme 仅作标记，路径由 NfsDataSource 从 URI 解析
        StorageProtocol.NFS -> android.net.Uri.Builder()
            .scheme("nfs")
            .authority(srv.id)
            .path(path)
            .build()
        // 本地 / USB：真实文件 URI，交给 FileDataSource 读取
        StorageProtocol.LOCAL -> android.net.Uri.fromFile(LocalPaths.fileFor(srv, path))
    }

    /**
     * 缓冲策略。默认值对局域网高码率视频太保守：
     * - 起播要攒 2.5s 媒体量（4K 60Mbps ≈ 16MB）、重缓冲要攒 5s——这是「加载时长过长」的主因；
     * - min/max 50s 让缓冲区在高码率下频繁顶满又清掉。
     * 这里把起播门槛压到 1.2s（点播放到出画面的主要延迟）。
     *
     * 2.1.88 针对「大文件频繁转圈」重调（详见 [PrefetchPolicy] 与 SmbDataSource 的注释）：
     * - **重缓冲门槛 2.5s → 1.5s**：卡顿后恢复更快，转圈时间直接砍掉 40%；
     * - **字节预算 96MB → 128MB**：A9F 上可用内存够，前向缓冲更深；
     * - **`prioritizeTimeOverSizeThresholds` 改为 false（硬上限）**：原来时间优先，
     *   4K remux（100Mbps）要凑够 minBufferMs=60s 就是 750MB，分配器会一路往上爬，
     *   2GB 内存的电视上表现为 GC 抖动 / 被系统杀掉。改成大小优先后，高码率下缓冲是
     *   「细水长流」地持续加载而不是「攒满 60s 再一次停」，反而更平滑；低码率下仍是
     *   128MB 或 120s 先到，深度不变；
     * - **回退缓冲 60s → 15s**：字节预算里已播部分只留够一次误按后退（15s），
     *   其余全部给前向；
     * - **分配粒度 256KB → 1MB**：128MB / 256KB = 512 个 allocation，碎片与 GC 压力大。
     *
     * ## 为什么是函数而不是字段
     *
     * 1. **初始化顺序**：`player` 字段在构造期就会调 [buildPlayer]，引用声明在它之后的字段
     *    拿到的是 null。之前把 LoadControl 写成字段（放在文件末尾）导致每次点播放
     *    构造 PlayerState 时 NPE 闪退——「所有视频一点就退」的根因。
     * 2. **状态隔离**：DefaultLoadControl 内部有分配状态，每个 ExoPlayer 实例应各持一份，
     *    切换解码方式重建播放器时不能复用同一个。
     */
    private fun newLoadControl(): androidx.media3.exoplayer.DefaultLoadControl =
        androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ BufferTuning.MIN_BUFFER_MS,
                /* maxBufferMs = */ BufferTuning.MAX_BUFFER_MS,
                /* bufferForPlaybackMs = */ BufferTuning.BUFFER_FOR_PLAYBACK_MS,
                /* bufferForPlaybackAfterRebufferMs = */ BufferTuning.BUFFER_FOR_REBUFFER_MS,
            )
            .setTargetBufferBytes(BufferTuning.TARGET_BUFFER_BYTES)
            .setPrioritizeTimeOverSizeThresholds(BufferTuning.PRIORITIZE_TIME)
            .setBackBuffer(BufferTuning.BACK_BUFFER_MS, true)
            .setAllocator(
                androidx.media3.exoplayer.upstream.DefaultAllocator(
                    /* singleAllocator = */ true,
                    /* individualAllocationSize = */ BufferTuning.ALLOCATION_SIZE,
                ),
            )
            .build()

    /**
     * 按设置挑解码器。
     *
     * `Hardware` 只留硬件解码器（`isHardwareAccelerated`），`Software` 只留系统自带的
     * `c2.android.*` 软解。两者都不涉及打包 FFmpeg 扩展——软解走的是系统实现，
     * 兼容性够用，且不需要额外几十 MB 的 .so。
     */
    private fun codecSelector(mode: Decoder): MediaCodecSelector {
        // API 29 之前拿不到 isHardwareAccelerated，硬/软无法区分，按自动处理
        if (Build.VERSION.SDK_INT < 29) return MediaCodecSelector.DEFAULT

        return MediaCodecSelector { mimeType, requiresSecure, requiresTunneling ->
            val all = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecure, requiresTunneling)
            val filtered = all.filter { info: MediaCodecInfo ->
                val hardware = info.hardwareAccelerated
                if (mode == Decoder.Hardware) hardware else !hardware
            }
            // 过滤后为空会让播放直接失败，此时退回全部候选由 Media3 自己回退
            filtered.ifEmpty { all }
        }
    }

    private fun start(target: MediaFile, startMs: Long, autoPlay: Boolean = true) {
        // 按目标文件实时解析服务器：合并条目可能跨服务器/协议（B-01），不能沿用初始化时的 server
        val srv = repo.serverOf(target.serverId)
        if (srv == null) {
            // 2.3.9（审查 P2-6 表 P2-1 / 2.2.37 P2-1）：服务器条目已被删除（或恢复备份后消失）时
            // 不能静默 return——那样状态机停在上一刻（多为 buffering=true），用户只看到转圈。
            // 这里置明确错误并复位缓冲/播放态，同时作废排队中的异步回调与 ticker。
            playGeneration++
            ended = false
            error = context.getString(R.string.player_no_server)
            errorIsDecode = false
            errorSelected = 0
            isBuffering = false
            isPlaying = false
            errorFromStall = false
            errorInfo = PlaybackErrorInfo(
                kind = PlaybackFailureKind.UNKNOWN,
                decoder = decoder.name,
                positionMs = startMs,
            )
            repo.reportPlaybackFailure(
                PlayerFailureReport(
                    at = System.currentTimeMillis(),
                    serverId = target.serverId,
                    stage = PlayerFailureStage.START,
                    kind = PlaybackFailureKind.UNKNOWN,
                    decoder = decoder.name,
                    buffering = false,
                    positionMs = startMs,
                    outcome = PlayerFailureOutcome.FAILED,
                    detail = sanitizeDiagnosticText(context.getString(R.string.player_no_server)),
                ),
            )
            handler.removeCallbacks(ticker)
            handler.removeCallbacks(aspectFallback)
            expectedMediaId = ""
            preloadJob?.cancel()
            preloadJob = null
            preloadedFileId = null
            introSkippedForFile = false
            outroSkippedForFile = false
            // 2.4.13：没有可播内容，比例状态一并回到初始态，避免错误页背后留着上一部的比例
            aspectTransition = PlayerPolicy.AspectTransition()
            videoAspect = null
            runCatching {
                if (player.isPlaying || player.playbackState == Player.STATE_BUFFERING) player.stop()
            }
            return
        }
        if (srv != boundServer) {
            // 换了服务器/协议：旧 ExoPlayer 的 DataSource.Factory 已绑死旧 Host/协议/凭证，
            // 必须重建；playerToken 自增让 SurfaceView 重新绑定到新实例。
            boundServer = srv
            handler.removeCallbacks(ticker)
            runCatching { player.release() }
            player = buildPlayer(srv)
            playerToken++
        }
        // 每次换片 / 重试 / 切解码器都作废旧代际，让排队中的自动重试自动失效
        playGeneration++
        expectedMediaId = target.id
        handler.removeCallbacks(aspectFallback)
        // 2.4.15：换集/重试时取消上一轮预加载并重置本集的跳过标记
        preloadJob?.cancel()
        preloadJob = null
        preloadedFileId = null
        introSkippedForFile = false
        outroSkippedForFile = false
        ended = false
        error = null
        errorIsDecode = false
        errorInfo = null
        errorSelected = 0
        isBuffering = true
        durationMs = 0L
        positionMs = startMs
        // 换了媒体项 / 重试 / 重建播放器，轨道都会重新就绪：允许新一轮自动选简体中文。
        // 手动标志也必须重置：TrackSelectionOverride 是绑定具体 TrackGroup 的，
        // 换集后旧 override 本就失效；若不重置，用户在第 1 集手动选过一次，
        // 后面每一集都不再自动选，字幕反而整段消失。
        // 「关闭字幕」不靠这个标志保持——它落在 trackSelectionParameters 的
        // disabledTrackTypes 里，会跨集保留，由 onTracksChanged 再检查一次。
        autoSubtitleApplied = false
        subtitleChosenByUser = false
        // 按文件记住的轨道选择：拉一份快照，onTracksChanged 时优先按它恢复，
        // 没有记录/记的轨不在了才回落到自动挑简体中文字幕。
        pendingTrackPref = repo.trackPrefOf(target.id)
        // 2.4.14：恢复该文件记住的字幕时间轴偏移
        subtitleDelayMs = pendingTrackPref?.subtitleDelayMs ?: 0
        subtitleOffset.delayMs = subtitleDelayMs
        subtitleRestored = false
        audioRestored = false
        // 新片先按文件名兜底，等轨道就绪后 onTracksChanged 的 detectWideGamut 再覆盖。
        // 不复用上一片的状态：上一片是 HDR、这一片是 SDR 时，轨道就绪前会误判成宽色域。
        videoIsWideGamut = false
        cues = emptyList()
        bitmapCues = emptyList()
        // 2.4.11：切集不清空 videoAspect——旧片最后一帧还在 SurfaceView 里，
        // 清空会立刻从 letterbox 撑成全屏把旧帧拉长。
        // 2.4.13：onMediaStart 移到真正 setMediaItem 前（见下方协程）：字幕列目录的
        // 1.2s 窗口内播放器仍指向旧片，提前进入「等新片首帧」会把旧片迟到事件算到新片头上。
        // 状态面板字段同步复位：上一片的分辨率/码率/DV 标签不能带到新片上显示
        statusResolution = null
        statusVideoCodec = null
        statusVideoBitrate = 0
        statusAudioDesc = null
        statusHdr = null
        // 切解码器 / 跨协议换集会重建播放器，新实例默认 1×；重建后要把本次会话选定倍速补回去
        if (player.playbackParameters.speed != playbackSpeed) {
            player.setPlaybackSpeed(playbackSpeed)
        }
        statusSpeed = playbackSpeed
        statusFrameRate = null
        SmbIoStats.reset(active = srv.protocol == StorageProtocol.SMB)
        NfsIoStats.reset(active = srv.protocol == StorageProtocol.NFS)
        HttpIoStats.reset()
        stallSince = 0L
        stallReported = false
        errorFromStall = false

        val uri = uriForPath(srv, target.path)

        // 外挂字幕必须在 setMediaItem 之前查到（Media3 事后不能追加字幕轨），
        // 但列目录是网络 IO，不能放主线程等。这里先同步重置完状态（UI 立刻显示
        // buffering，不是黑屏），再在 IO 线程查一次目录，拿到结果回主线程一次起播。
        // 换集到别的季目录会自动重新列；同目录走缓存，几乎零延迟。
        val generation = playGeneration
        subtitleScope.launch {
            val siblings = siblingNamesOf(target)
            handler.post {
                // 用户快速换集 / 重试 / 退出时，旧一代的回调必须丢弃，
                // 否则会把上一集的 MediaItem 设置到当前播放器上
                if (released || generation != playGeneration) return@post
                // 2.4.13：真正换片的一刻才登记「等新片首帧」——此时旧片事件会被
                // mediaId 过滤丢弃，新片尺寸入 pending，首帧上屏后再提交
                aspectTransition = aspectTransition.onMediaStart()
                player.setMediaItem(buildMediaItem(srv, target, uri, siblings))
                player.prepare()
                if (startMs > 0L) player.seekTo(startMs)
                // 列字幕期间已切到后台：不能在后台直接起播（B-13-1）
                player.playWhenReady = autoPlay && !pausedByHost
            }
        }
        // 起播/换集/重试都必须让进度同步循环活着：ticker 在「停止自动连播的 ENDED」
        // 与 switchDecoder 里被摘除过，这里重新挂上，保证 5s 落盘 + 缓冲超时提示始终可用
        ensureTicker()
    }

    /**
     * 按目录取文件名清单，带缓存与硬超时。
     * NAS 慢或列目录失败时返回空列表：正片照常起播，只是没有外挂字幕，
     * 绝不让"找字幕"拖住播放。
     *
     * **失败不写缓存**：`null`（超时 / 异常 = 没查到）与 `emptyList`（查到了、
     * 目录里确实没别的文件）是两种语义。原来两者共用 `emptyList` 又共用同一个
     * 无 TTL 的 `siblingCache`，而超时只有 1.2 秒、NAS 机械盘唤醒却要 5~8 秒——
     * 首次列目录几乎必然超时，于是「这个目录没有字幕」被永久缓存下来，
     * 整季每一集都命中这份空表，外挂字幕集体消失直到退出播放器。
     */
    private suspend fun siblingNamesOf(target: MediaFile): List<String> {
        val dir = target.path.substringBeforeLast('/', "")
        // 缓存键带上服务器与共享（B-01）：多服务器/多协议的同名目录不能串用字幕清单
        val cacheKey = "${target.serverId}|${target.share}|$dir"
        siblingCache[cacheKey]?.let { return it }

        val names: List<String>? = withTimeoutOrNull(SUBTITLE_SCAN_TIMEOUT_MS) {
            runCatching { subtitleSiblings(target) }
                .onFailure { Log.w(TAG, "外挂字幕列目录失败：${it.message}") }
                .getOrNull()
        }
        if (names == null) {
            Log.w(TAG, "外挂字幕列目录超时或失败（${SUBTITLE_SCAN_TIMEOUT_MS}ms），不写缓存，换集时重试")
            return emptyList()
        }
        siblingCache[cacheKey] = names
        return names
    }

    /**
     * 构造 MediaItem，并挂上同目录的外挂字幕。
     *
     * 字幕必须在 setMediaItem 时一次带上：Media3 事后没有「追加字幕轨」的公开 API，
     * 重新 setMediaItem 会重新 prepare、画面黑一下、播放位置也可能丢。
     *
     * 不设 SELECTION_FLAG_DEFAULT：挂上去的轨交给 onTracksChanged 的
     * 自动选简中逻辑统一挑，避免「默认选中第一条」把繁体轨顶到前面。
     */
    private fun buildMediaItem(
        srv: com.eleventv.tv.data.model.SmbServer,
        target: MediaFile,
        videoUri: android.net.Uri,
        siblings: List<String>,
    ): MediaItem {
        val matched = matchExternalSubtitles(
            target.fileName,
            siblings,
            externalLabel = { context.getString(R.string.subtitle_external_fmt, it) },
        )
        // 2.4.13：mediaId 用作事件归属标识，见 isEventForCurrentMedia
        if (matched.isEmpty()) {
            return MediaItem.Builder()
                .setUri(videoUri)
                .setMediaId(target.id)
                .build()
        }

        val dir = target.path.substringBeforeLast('/', "")
        val configs = matched.map { sub ->
            val subPath = if (dir.isEmpty()) sub.fileName else "$dir/${sub.fileName}"
            val subUri = uriForPath(srv, subPath)
            MediaItem.SubtitleConfiguration.Builder(subUri)
                .setMimeType(sub.mimeType)
                .setLanguage(sub.language)
                .setLabel(sub.label)
                .build()
        }
        Log.i(TAG, "挂载 ${configs.size} 条外挂字幕：${matched.map { it.fileName }}")
        return MediaItem.Builder()
            .setUri(videoUri)
            .setMediaId(target.id)
            .setSubtitleConfigurations(configs)
            .build()
    }

    private fun resumePositionOf(target: MediaFile): Long {
        // 四种归零情形（关了续播 / 无记录 / 记录属于别的文件 / 已看 95% 以上）
        // 全部收在 PlayerPolicy.resumePositionMs，由单测钉住，这里只取数
        return PlayerPolicy.resumePositionMs(
            resumeEnabled = settings.resumePlayback,
            record = repo.recordOf(entry.id),
            targetFileId = target.id,
        )
    }

    /**
     * @param durable 是否做完整持久落盘（2.3.9 / 审查 P2-6 表 P2-5）：
     *   暂停 / 退出 / 播完 / 换集等关键点传 true 走整表写 + fsync；
     *   播放中 15 秒周期的兜底传 false，由仓储只追加一行增量日志（不 fsync），
     *   意外断电最多丢 15 秒进度的语义不变，但不再每 15 秒整表重写 + fsync。
     */
    private fun saveProgress(durable: Boolean = true) {
        // release() 之后读 player.currentPosition / duration 会抛 IllegalStateException
        if (released) return
        // 容器没有时长（TS / m2ts / 部分 ISO）时 duration 记 0 也要把位置落盘，
        // 否则这类片源的续播完全失效；repo 与 PlaybackRecord 已按 0 时长兜底。
        val duration = durationMs.takeIf { it > 0 }
            ?: player.duration.takeIf { it > 0 && it != C.TIME_UNSET }
            ?: 0L
        val position = player.currentPosition.takeIf { it > 0 } ?: positionMs
        if (position <= 0) return
        // 暂停时 ticker 照跳但位置不动，这里跳过重复写盘；文件/位置/时长任一变化才写
        if (!PlayerPolicy.shouldPersistProgress(
                savedFileId, savedPositionMs, savedDurationMs, file.id, position, duration,
            )
        ) {
            return
        }
        savedFileId = file.id
        savedPositionMs = position
        savedDurationMs = duration
        repo.saveProgress(entry.id, file, position, duration, durable)
    }

    private fun syncProgress() {
        durationMs = player.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: 0L
        positionMs = player.currentPosition.coerceAtLeast(0L)
        bufferedMs = player.bufferedPosition.coerceAtLeast(0L)
        isPlaying = player.isPlaying
        isBuffering = player.playbackState == Player.STATE_BUFFERING

        // 状态面板开着时随 ticker 刷新：码率 / 缓冲 / 倍速等数字才会实时跳。
        // 面板关着不刷，避免每 500ms 读一遍 currentTracks 的无谓开销。
        if (osd == OsdMode.Info) refreshInfo()

        // 卡在取流阶段时给出可判断的信息，而不是无限转圈：
        // 一个字节都没读到 = 取流/网络问题，12 秒足够判定；读到过数据只是慢，就继续等。
        when {
            player.playbackState != Player.STATE_BUFFERING -> {
                if (stallReported) Log.i(TAG, "恢复播放：${ioSummary()}")
                stallSince = 0L
                stallReported = false
                hintAt = 0L
                bufferHint = null
            }

            stallSince == 0L -> stallSince = SystemClock.elapsedRealtime()

            else -> {
                // 计时口径必须是开机时长而不是墙钟（2.2.9，P1-9）。
                // 电视盒子开机会 NTP 对时、用户也可能手动改时间：用 currentTimeMillis 时，
                // 对时那一跳会让 waited 变负（永不触发超时）或暴涨（立刻误报「读取超时」）。
                // 本文件 [HttpIoStats] 的注释里已经踩过并修过同一个坑（「把系统时钟当成了耗时」）。
                val waited = SystemClock.elapsedRealtime() - stallSince
                // 每 2 秒刷新一次统计：只在 6 秒那一刻取一次快照的话，屏幕上会一直挂着
                // 「已读 1.2 MB」这种早已过时的数字，用户没法判断到底还在不在读
                val now = System.currentTimeMillis()
                if (waited > 6_000 && now - hintAt > 2_000) {
                    // 提示里必须带协议名：SMB / WebDAV 各有自己的字节统计对象，
                    // 不带协议名时，「0.5 MB / 1 次」这种字样看不出走的是哪条链路，
                    // 排查时只能靠猜（曾经把 SMB 旧包误当成 WebDAV 版）。
                    val waitedText = context.getString(R.string.player_waited_fmt, waited / 1000)
                    bufferHint = when {
                        SmbIoStats.active ->
                            "SMB · " + SmbIoStats.summary(context.resources).ifEmpty { waitedText }
                        NfsIoStats.active -> context.getString(
                            R.string.player_nfs_fmt,
                            NfsIoStats.summary(context.resources).ifEmpty { waitedText },
                        )
                        else -> context.getString(
                            R.string.player_webdav_direct_fmt,
                            HttpIoStats.summary(context.resources).ifEmpty { waitedText },
                        )
                    }
                    hintAt = now
                }
                val currentBytes = ioBytesRead()
                if (!stallReported && waited > STALL_TIMEOUT_MS && currentBytes <= 0) {
                    stallReported = true
                    // 标记来源：这类错误是「等太久」推断出来的，连接一旦自己恢复就该撤掉。
                    // 播放器自己报的错（onPlayerError）是终局，不能这么撤。
                    errorFromStall = true
                    val tail = when {
                        SmbIoStats.active ->
                            context.getString(R.string.player_timeout_smb_fmt, SmbIoStats.summary(context.resources))
                        NfsIoStats.active ->
                            context.getString(R.string.player_timeout_nfs_fmt, NfsIoStats.summary(context.resources))
                        else -> context.getString(
                            R.string.player_timeout_webdav_fmt,
                            HttpIoStats.summary(context.resources),
                        )
                    }
                    error = context.getString(R.string.player_timeout_fmt, tail)
                    errorInfo = PlaybackErrorInfo(
                        kind = PlaybackFailureKind.TRANSIENT_NETWORK,
                        errorCodeName = "STALL_TIMEOUT",
                        protocol = boundServer?.protocol?.name ?: "",
                        decoder = decoder.name,
                        positionMs = positionMs,
                        attempts = autoRetryCount,
                        fromStall = true,
                    )
                    Log.w(TAG, "读取超时：${ioSummary()}")
                    // 2.4.10 审查 P2-3：卡顿超时也要写入播放故障报告（此前 STALL_TIMEOUT
                    // 是死枚举，健康面板与 NAS 健康记录看不到「NAS 假死 / 链路卡住」类故障）
                    repo.reportPlaybackFailure(
                        PlayerFailureReport(
                            at = System.currentTimeMillis(),
                            serverId = boundServer?.id ?: file.serverId,
                            protocol = boundServer?.protocol?.name ?: "",
                            stage = PlayerFailureStage.STALL_TIMEOUT,
                            kind = PlaybackFailureKind.TRANSIENT_NETWORK,
                            errorCode = 0,
                            errorCodeName = "STALL_TIMEOUT",
                            decoder = decoder.name,
                            buffering = true,
                            positionMs = positionMs,
                            attempt = autoRetryCount,
                            outcome = PlayerFailureOutcome.FAILED,
                            detail = sanitizeDiagnosticText(ioSummary()),
                        ),
                    )
                } else if (waited / 5_000 != (waited - TICK_MS) / 5_000) {
                    Log.i(TAG, "仍在缓冲 ${waited / 1000}s：${ioSummary()}")
                }
            }
        }

        // 每 15 秒落一次进度（2.1.91 起，原为 5 秒）：断电/拔电源最多丢 15 秒续播位置。
        // 暂停、退出、播完这三条路径都有**即时** saveProgress()，所以这里只负责「意外断电」的兜底，
        // 放宽间隔省下的是整份播放记录 JSON 的重复序列化 + fsync（几百条记录时一次几百 KB）。
        if (player.playbackState == Player.STATE_READY) {
            // 2.4.15：自动跳过片尾（仅剧集且有下一集；到阈值直接切下一集）
            maybeSkipOutro()
            ticks += 1
            // 周期兜底只追加增量日志（durable=false）；暂停/退出/播完/换集另有整表落盘
            if (ticks % (SAVE_EVERY_MS / TICK_MS).toInt() == 0) saveProgress(durable = false)
        }
    }

    private var ticks = 0

    /** 当前协议的数据源字节统计摘要（SMB / NFS / WebDAV 三选一） */
    private fun ioSummary(): String = when {
        SmbIoStats.active -> SmbIoStats.summary(context.resources)
        NfsIoStats.active -> NfsIoStats.summary(context.resources)
        else -> HttpIoStats.summary(context.resources)
    }

    private fun ioBytesRead(): Long = when {
        SmbIoStats.active -> SmbIoStats.bytesRead
        NfsIoStats.active -> NfsIoStats.bytesRead
        else -> HttpIoStats.bytesRead
    }

    /**
     * 上次落盘的「文件 / 位置 / 时长」。
     *
     * 暂停时播放器仍是 `STATE_READY`，ticker 照跳；位置不动就不该再写盘。
     * 判定逻辑在 [PlayerPolicy.shouldPersistProgress]，由单测钉住。
     */
    private var savedFileId: String? = null
    private var savedPositionMs = -1L
    private var savedDurationMs = -1L

    /**
     * 进入缓冲状态的时间点，0 表示当前不在缓冲。
     *
     * 口径是 `SystemClock.elapsedRealtime()`（开机时长，含深睡），**不是墙钟**：
     * 2.2.9 之前用的是 `System.currentTimeMillis()`，NTP 对时一跳就会把「缓冲了多久」
     * 算成负数或几十小时，误报/漏报读取超时。见 [syncProgress] 里的说明。
     */
    private var stallSince = 0L

    /** 上次刷新缓冲统计的时间，用于限制刷新频率（每 2 秒一次） */
    private var hintAt = 0L

    /** 本次缓冲是否已经报过超时，避免每 500ms 覆盖一次用户正在看的错误 */
    private var stallReported = false

    /** 本轮已用的自动重试次数；READY / 换集 / 手动重试复位（最多 AUTO_RETRY_MAX_ATTEMPTS 次） */
    private var autoRetryCount = 0

    /** 本轮已自动切换解码方式的次数；READY / 换集复位（最多 DECODER_FALLBACK_MAX 次） */
    private var decoderFallbacks = 0

    /** 当前这条错误是「缓冲太久」推断出来的（不是播放器报的），画面恢复后可以撤掉 */
    private var errorFromStall = false

    // 注：released / playGeneration 声明在上方「内部字段区」（init 之前）。
    // Kotlin 按声明顺序执行初始化器：若放在 init 之后，init 里 start() 的自增
    // 会被后面的 `= 0` 初始化器清零，异步起播的代际校验就会永久失配。

    // ---------------- Player.Listener ----------------

    /**
     * 轨道就绪时自动选中与界面语言对应的字幕。
     *
     * ## 为什么不用 setPreferredTextLanguage("zh")
     * MKV 里简体/繁体字幕的 language 常常都写成 `chi`/`zho`/`zh`，语言字段
     * 区分不了简繁，Media3 只会按顺序取第一条中文轨——结果经常默认落到不对的轨。
     * 所以按 label + language 给每条文本轨打分，用 override 精确锁定最优目标轨。
     *
     * ## 目标语言跟随界面语言（2.2.12）
     * 界面是简体 → 优先简体中文字幕；繁体 → 优先繁体中文字幕；英文 → 优先英文字幕；
     * `auto` 按系统 locale 判定（见 [subtitleTargetOf]）。目标由 [subtitleTargetOf] 解析，
     * 打分规则在 [subtitleScore]，都由 JVM 单测钉住。
     *
     * ## 为什么在这里而不是 start()
     * setMediaItem/prepare 时轨道还没解析出来，start() 里读 currentTracks 只会拿到
     * 空集合；onTracksChanged 是轨道真正就绪的标准时机。
     *
     * ## 回调循环
     * 下面写 trackSelectionParameters 会再次触发 onTracksChanged，所以必须
     * **先**把 autoSubtitleApplied 置 true 再写，否则会无限「选轨→回调→再选轨」。
     */
    override fun onTracksChanged(tracks: Tracks) {
        // 先判宽色域：放最开头，不受下面字幕的 early-return 影响。
        // DV 片源文件名常常只标 HDR10 甚至没标，只有轨道的 colorInfo（PQ/HLG/BT.2020）能确定。
        detectWideGamut(tracks)
        // 音轨恢复也必须放最前面、无条件执行：下面字幕分支有多处 early-return
        // （无文本轨、没有简中字幕、用户已关字幕），任何一处提前返回都不该
        // 连带把「音轨偏好恢复」一起跳过。两个关注点各行其道。
        restoreAudioPref(tracks)

        if (autoSubtitleApplied || subtitleChosenByUser || subtitleRestored) return
        val textGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        if (textGroups.isEmpty()) return
        // 用户主动关过字幕：disabledTrackTypes 会跨集保留，尊重这个意图，
        // 别让自动选轨通过 applyOverride 的 setTrackTypeDisabled(false) 又把它打开。
        if (player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) return
        autoSubtitleApplied = true

        // 先尝试按记住的标签恢复上次的字幕选择：标签还在就精确锁定，
        // 不在了（重刮/换轨）才回落到按界面语言打分逻辑。
        val remembered = pendingTrackPref
        if (remembered?.subtitleOff == true && remembered.subtitleLabel == null) {
            // 上次是主动关掉的字幕：直接禁用字幕轨类型，不走自动选轨
            subtitleChosenByUser = true
            subtitleRestored = true
            player.trackSelectionParameters = player.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
            Log.i(TAG, "恢复记住的「关闭字幕」选择")
            return
        }
        if (remembered?.subtitleLabel != null) {
            // 这里已由上面的 null 判断提供智能转换，不需要（也不该有）`!!`
            val hit = findByLabel(textGroups, remembered.subtitleLabel)
            if (hit != null) {
                subtitleRestored = true
                applyOverride(hit.first, hit.second)
                Log.i(TAG, "恢复记住的字幕轨：${remembered.subtitleLabel}")
                return
            }
        }

        val subtitleTarget = subtitleTargetOf(settings.uiLanguage, LocaleHelper.systemLocale())
        var bestGroup: Tracks.Group? = null
        var bestIndex = -1
        var bestScore = 0
        for (group in textGroups) {
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val format = group.getTrackFormat(i)
                val score = subtitleScore(format.label, format.language, subtitleTarget)
                if (score > bestScore) {
                    bestScore = score
                    bestGroup = group
                    bestIndex = i
                }
            }
        }
        // 没有与界面语言匹配的字幕：保持 Media3 默认，不强行选别的语言
        val target = bestGroup ?: return
        applyOverride(target, bestIndex)
        Log.i(TAG, "自动选中字幕轨（target=$subtitleTarget, score=$bestScore, track=$bestIndex）")
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_READY) {
            // 2.4.13：纯音频 / 首帧前 EOS / 异常路径可能不回调 onRenderedFirstFrame，
            // READY 后延时仍没等到首帧就强制提交待定比例（首帧正常到达会取消本任务）
            handler.removeCallbacks(aspectFallback)
            handler.postDelayed(aspectFallback, ASPECT_FIRST_FRAME_FALLBACK_MS)
            ended = false
            durationMs = player.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: 0L
            // 真正播起来了：把自动重试 / 自动切解码的次数还回去，下次断流还能再救
            autoRetryCount = 0
            decoderFallbacks = 0
            // 数据源自己重连成功、画面回来了：把「读取超时」那张错误页撤掉，
            // 否则用户会盯着一块写着「播放失败」的板子看一整部片
            if (errorFromStall) {
                errorFromStall = false
                error = null
                errorInfo = null
            }
            // 2.4.15：片头自动跳过 + 下一集预加载（都在 READY 后触发）
            maybeSkipIntro()
            scheduleNextPreload()
        }
        if (playbackState == Player.STATE_ENDED) {
            saveProgress()
            val next = nextEpisode()
            val action = PlaybackRules.afterEnded(
                hasNext = next != null,
                autoNext = settings.autoNextEpisode,
            )
            if (action == PlaybackRules.EndAction.PlayNext && next != null) {
                playFile(next)
            } else {
                // 最后一集（或单片）播完亮「已播放完毕」；还有下一集但关了自动连播不亮
                ended = action == PlaybackRules.EndAction.Finished
                if (ended) endedChoice = EndedChoice.Replay
                osd = OsdMode.Main
                selected = 0
                armAutoHide()
                // 不再自动连播：ticker 停止空转，避免 500ms 一次的无效 postDelayed 循环
                handler.removeCallbacks(ticker)
            }
        }
    }

    override fun onIsPlayingChanged(playing: Boolean) {
        isPlaying = playing
    }

    override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
        // 2.4.13：外挂字幕列目录窗口内旧片还在解码，迟到的尺寸事件属于旧 mediaId，丢弃
        if (!isEventForCurrentMedia()) return
        // 只挡 width/height 不够：部分老平台的 MediaCodec 会报 pixelWidthHeightRatio = 0
        // 或 NaN。算出来的 aspect 就是 0 / NaN，界面 `Modifier.aspectRatio(0f)` 会抛
        // IllegalArgumentException（aspectRatio must be positive），整页直接崩。
        // 异常值一律当作「未知」忽略（2.4.11 起不再清空已显示比例，保持原画面比例）。
        val ratio = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
        val valid = ratio.takeIf { it.isFinite() && it in ASPECT_SANE_RANGE } ?: run {
            if (videoSize.width > 0 || videoSize.height > 0) {
                Log.w(TAG, "异常的宽高比 $ratio（${videoSize.width}x${videoSize.height}），忽略")
            }
            null
        }
        applyAspectTransition(aspectTransition.onVideoSize(valid))
    }

    private fun applyAspectTransition(next: PlayerPolicy.AspectTransition) {
        aspectTransition = next
        videoAspect = next.displayed
    }

    override fun onCues(cueGroup: CueGroup) {
        val texts = ArrayList<String>(cueGroup.cues.size)
        val bitmaps = ArrayList<android.graphics.Bitmap>(0)
        for (cue in cueGroup.cues) {
            cue.text?.toString()?.takeIf { it.isNotBlank() }?.let { texts += it }
            cue.bitmap?.let { bitmaps += it }
        }
        // 内容不变时不赋新引用，避免字幕层无谓重组
        if (texts != cues) cues = texts
        if (bitmaps != bitmapCues) bitmapCues = bitmaps
    }

    override fun onPlayerError(e: PlaybackException) {
        // 2.4.0：先分类，再决定「自动恢复」还是「终局报错」。
        // 只有瞬态网络类错误自动退避重试（最多 2 次）、解码类错误自动换解码（最多 1 次）；
        // 鉴权/404/封装损坏/DRM/TLS 信任问题等终局错误不重试，直接展示并可写报告。
        val httpStatus = httpStatusOf(e)
        val davTlsFailure = boundServer?.let {
            it.protocol == StorageProtocol.WEBDAV && it.tls
        } == true && SslTrust.isCertificateFailure(e)
        val kind = classifyPlaybackFailure(e.errorCode, httpStatus, davTlsFailure)
        val detail = sanitizeDiagnosticText(
            rootMessage(e) ?: e.message ?: e.javaClass.simpleName,
        )
        val codeName = runCatching { PlaybackException.getErrorCodeName(e.errorCode) }
            .getOrDefault("")
        val baseReport = PlayerFailureReport(
            at = System.currentTimeMillis(),
            serverId = boundServer?.id ?: file.serverId,
            protocol = boundServer?.protocol?.name ?: "",
            stage = PlayerFailureStage.PLAYBACK,
            kind = kind,
            errorCode = e.errorCode,
            errorCodeName = codeName,
            decoder = decoder.name,
            buffering = isBuffering || player.playbackState == Player.STATE_BUFFERING,
            positionMs = player.currentPosition.takeIf { it > 0 } ?: positionMs,
            detail = detail,
        )

        // 1) 瞬态网络错误：有界退避重试。进入重试前清 error/errorFromStall 并显示缓冲，
        //    与 retry() 前置状态一致（2.3.7 回归点：缓冲超时错误不得吞掉重试）。
        if (!released && shouldAutoRetryNetwork(kind, autoRetryCount)) {
            autoRetryCount += 1
            val attempt = autoRetryCount
            val delayMs = autoRetryDelayMs(attempt)
            val generation = playGeneration
            error = null
            errorFromStall = false
            errorIsDecode = false
            errorInfo = null
            errorSelected = 0
            isBuffering = true
            repo.reportPlaybackFailure(
                baseReport.copy(attempt = attempt, outcome = PlayerFailureOutcome.AUTO_RETRY),
            )
            Log.w(
                TAG,
                "取流失败，${delayMs}ms 后自动重试（$attempt/$AUTO_RETRY_MAX_ATTEMPTS）：${e.message}",
            )
            handler.postDelayed({
                // 静置期内用户可能已换集/切解码/手动重试（generation 递增）或已释放；
                // 判定收在纯函数 shouldRunAutoRetry 里，errorFromStall 时也允许执行。
                if (shouldRunAutoRetry(
                        released = released,
                        errorIsNull = error == null,
                        errorFromStall = errorFromStall,
                        generationMatches = generation == playGeneration,
                    )
                ) {
                    autoRestart()
                }
            }, delayMs)
            return
        }

        // 2) 解码类错误：自动切到候选解码方式重试一次；第二次仍失败就落到错误页，
        //    保留原有「换解码方式重试」按钮让用户手动继续尝试。
        if (!released && shouldAutoFallbackDecoder(kind, decoderFallbacks)) {
            decoderFallbacks += 1
            val target = PlayerCompat.nextDecoderOnFailure(decoder)
            repo.reportPlaybackFailure(
                baseReport.copy(
                    attempt = decoderFallbacks,
                    outcome = PlayerFailureOutcome.DECODER_FALLBACK,
                ),
            )
            Log.w(TAG, "解码失败，自动切换解码 ${decoder.name} → ${target.name} 并重试")
            error = null
            errorFromStall = false
            errorIsDecode = false
            errorInfo = null
            errorSelected = 0
            isBuffering = true
            applyDecoder(target, positionMs.coerceAtLeast(0L), autoPlay = true)
            return
        }

        // 3) 终局错误或预算耗尽：记录失败报告并展示错误页。
        // 2.4.13：错误页背后不再等首帧，结束等待并提交已有待定比例（没有就保留旧比例）
        handler.removeCallbacks(aspectFallback)
        applyAspectTransition(aspectTransition.forceCommit())
        val failedAttempts = when (kind) {
            PlaybackFailureKind.TRANSIENT_NETWORK -> autoRetryCount
            PlaybackFailureKind.DECODER -> decoderFallbacks
            else -> 0
        }
        repo.reportPlaybackFailure(
            baseReport.copy(
                attempt = failedAttempts,
                outcome = PlayerFailureOutcome.FAILED,
            ),
        )
        errorFromStall = false
        errorIsDecode = kind == PlaybackFailureKind.DECODER
        errorInfo = PlaybackErrorInfo(
            kind = kind,
            errorCode = e.errorCode,
            errorCodeName = codeName,
            httpStatus = httpStatus,
            protocol = boundServer?.protocol?.name ?: "",
            decoder = decoder.name,
            positionMs = baseReport.positionMs,
            attempts = failedAttempts,
        )
        error = if (davTlsFailure) {
            context.getString(R.string.player_err_webdav_tls)
        } else when (kind) {
            PlaybackFailureKind.NOT_FOUND -> context.getString(R.string.player_err_file_missing)
            PlaybackFailureKind.DECODER -> context.getString(R.string.player_err_decode)
            PlaybackFailureKind.TRANSIENT_NETWORK -> context.getString(R.string.player_err_nas)
            else -> rootMessage(e) ?: context.getString(R.string.player_err_play)
        }
    }

    /**
     * 取异常链上最有信息量的那条 message。
     *
     * 从外往里走，跳过 Media3 自己的占位文案（`Source error`、`Unexpected error`），
     * 保留最内层的真实原因，例如 `HttpDataSourceException: 401` 或
     * `SmbException: STATUS_NETWORK_NAME_DELETED`。
     */
    private fun rootMessage(e: Throwable): String? {
        // 结构化文案优先：SMB / WebDAV 的异常带 AppText，按当前界面语言渲染。
        // 否则错误页会把 `read failed: …` / `PROPFIND 401 …` 这类给日志看的技术串
        // 原样贴出来（中文界面夹英文、英文界面夹中文）。
        var structured: Throwable? = e
        while (structured != null) {
            structured.userText()?.let { return it.resolveWith(context.resources) }
            structured = structured.cause
        }

        var t: Throwable? = e
        var best: String? = null
        var depth = 0
        while (t != null && depth < 8) {
            val m = t.message?.trim()
            if (!m.isNullOrEmpty() && m != "Source error" && m != "Unexpected error") best = m
            t = t.cause
            depth++
        }
        return best
    }

    private companion object {
        const val TICK_MS = 500L

        /**
         * 播放中定时落盘间隔。
         *
         * 5 秒 → 15 秒（2.1.91）：暂停 / 退出 / ENDED 都有即时落盘，这条只兜「意外断电」，
         * 放宽三倍直接省下 2/3 的整表写盘。播放记录条数上百后，一次写盘就是几百 KB。
         */
        const val SAVE_EVERY_MS = 15_000L
        const val AUTO_HIDE_MS = 4_000L
        const val SEEK_HIDE_MS = 6_000L
        const val SEEK_STEP = 10_000L
        const val TAG = "ElevenTV"

        /**
         * 外挂字幕列目录的硬超时。局域网 SMB/WebDAV 一次列目录通常几十毫秒；
         * 超时就按「没有外挂字幕」起播，绝不让找字幕拖住正片。
         * 期间 UI 是 buffering 态而不是黑屏，用户仍能看到加载反馈。
         */
        const val SUBTITLE_SCAN_TIMEOUT_MS = 1_200L

        /** 2.4.14：字幕时间轴微调步长与最大偏移（±60 秒） */
        const val SUBTITLE_DELAY_STEP_MS = 500
        const val SUBTITLE_DELAY_MAX_MS = 60_000

        /** 2.4.15：下一集预加载——READY 后延迟多久开始、预读多少字节、每次读多少 */
        const val PRELOAD_DELAY_MS = 2_000L
        const val PRELOAD_BYTES = 4L * 1024 * 1024
        const val PRELOAD_CHUNK_BYTES = 256 * 1024

        /** 可信的显示宽高比区间：超出这个范围一定是解码器给的脏数据 */
        val ASPECT_SANE_RANGE = 0.2f..6f

        /**
         * 2.4.13：STATE_READY 后等首帧的最长时间。正常首帧回调在 READY 前后几毫秒内到达；
         * 500ms 仍没来（纯音频、首帧前 EOS 等）就强制提交待定比例，避免永久卡在等待态。
         */
        const val ASPECT_FIRST_FRAME_FALLBACK_MS = 500L

        /** 缓冲多久仍一个字节都没读到就判定取流失败 */
        const val STALL_TIMEOUT_MS = 12_000L

        /**
         * 长按方向键时重复事件的 seek 节流间隔。
         *
         * onKeyDown 长按时系统会按自己的重复率持续发 DOWN（部分 ROM 40ms 一次），
         * 一次长按就能触发上百次 seekTo，播放器来不及响应、进度手感发飘。
         * 首次按下（repeatCount == 0）不受限，只过滤重复事件。
         */
        const val SEEK_REPEAT_THROTTLE_MS = 80L

        /**
         * WebDAV 的 HTTP 超时。
         *
         * 连接 15 秒：局域网握手正常在 50ms 内，15 秒已经等于「主机不可达」；
         * 读 30 秒：NAS 机械盘唤醒要 5~8 秒，留足余量，又不至于让一次哑读卡死整个播放。
         */
        const val HTTP_CONNECT_TIMEOUT_MS = 15_000
        const val HTTP_READ_TIMEOUT_MS = 30_000
        const val HTTP_USER_AGENT = "ElevenTV/2.0"

        val CONSUMED_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            KeyEvent.KEYCODE_MEDIA_REWIND,
        )
    }
}

/** 倍速面板档位。0.75× 方便补长片/慢节奏；2× 封顶，再快音频变调、字幕也难跟上 */
private val SPEED_STEPS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

/** 倍速标签：整数不补小数（1×），其余去掉末尾 0（0.75× / 1.5×） */
private fun speedLabel(speed: Float): String {
    val text = if (speed == speed.toInt().toFloat()) {
        speed.toInt().toString()
    } else {
        String.format(Locale.ROOT, "%.2f", speed).trimEnd('0').trimEnd('.')
    }
    return "$text×"
}

/**
 * 文本字幕的色调档位：宽色域源在 SDR 显示器上"白"的绝对亮度被抬得很高，纯白字幕刺眼，
 * 按源类型降成不同深浅的中性灰。
 *
 * - [SDR]：纯白（普通 SDR 源，白字观感正常）
 * - [HDR]：浅灰（HDR10 / HDR10+ / HLG，峰值 1000 nit；灰太深会发闷，浅一档刚好）
 * - [DV]：深灰（杜比视界，峰值可达 4000 nit；最冲眼，用最深的灰）
 *
 * ## 为什么 DV 与 HDR 必须分开判
 *
 * 轨道层（ExoPlayer 的 `colorInfo`）两者**都是 PQ + BT.2020**，`colorTransfer`/
 * `colorSpace` 完全一样，分不出来；唯一可靠的区分信号是**文件名标签**
 * （`dynamicRangeOf` 返回 "DV" / "HDR10+" / "HDR10" / "HDR"）。所以 DV 只认文件名
 * 的 "DV"，其余宽色域（轨道 PQ/HLG/BT2020 命中、或文件名标 HDR*）归 HDR。
 */
enum class SubtitleTone { SDR, HDR, DV }

/**
 * 纯函数版字幕色调判定：抽出来好单测。
 *
 * @param rangeLabel 文件名判出的动态范围标签（"DV" / "HDR10+" / "HDR10" / "HDR" / null）
 * @param trackWide 轨道 colorInfo 是否判出宽色域（PQ / HLG / BT.2020）
 *
 * 判定优先级：文件名 "DV" → [DV]；否则（轨道宽色域 **或** 文件名标了任意 HDR/DV 标签）
 * → [HDR]；都否则 → [SDR]。轨道还没就绪时（trackWide=false）靠文件名兜底，
 * 轨道就绪后两者任一命中即宽色域，不会漏。
 */
fun subtitleToneOf(rangeLabel: String?, trackWide: Boolean): SubtitleTone = when {
    rangeLabel == "DV" -> SubtitleTone.DV
    trackWide || rangeLabel != null -> SubtitleTone.HDR
    else -> SubtitleTone.SDR
}

/**
 * 取流失败后延迟自动重试的回调判定（2.3.7 / 审查 P1-4）。
 *
 * 单独抽成纯函数是为了用 JVM 单测钉住这个曾经的真实缺陷：
 * - [released]：播放器已释放（退出）→ 不重试；
 * - [generationMatches]：静置期内用户换集/切解码器/手动重试（`playGeneration` 已递增）
 *   → 不能拿新 file/position 去 retry，否则打断用户刚发起的操作；
 * - 错误条件：`error == null`（正常缓冲）**或** [errorFromStall]（缓冲超时推断出来的
 *   提示，可自动恢复）都允许重试。修复前只认 `error == null`，而 `onPlayerError`
 *   进入重试分支时又没有清掉超时错误，导致自动重试被静默吞掉。
 */
internal fun shouldRunAutoRetry(
    released: Boolean,
    errorIsNull: Boolean,
    errorFromStall: Boolean,
    generationMatches: Boolean,
): Boolean = !released && (errorIsNull || errorFromStall) && generationMatches
