package com.eleventv.tv.ui.player

import com.eleventv.tv.data.model.PlaybackRecord
import com.eleventv.tv.data.model.TrackPref

/**
 * 播放器层的纯决策逻辑：不碰 Android、不碰 ExoPlayer、不碰仓储。
 *
 * 从 [PlayerState] 内联代码里抽出来的判断点——「续播该从第几秒起」。
 * 这段原先混在起播流程里，只能靠真机点播验证；抽到这里后由
 * `PlayerPolicyTest` 在 JVM 上钉住边界。
 *
 * 约定：这里只放**纯函数**——同样的输入永远同样的输出，没有副作用、
 * 没有挂起、没有平台依赖。以后播放器里任何"该不该 / 该选哪个"的分支，
 * 都优先搬到这里再写用例，而不是塞在状态机里靠人肉回归。
 */
object PlayerPolicy {

    /** 看到 95% 以上视为看完，下次从头播（与 [PlaybackRecord.finished] 同一定义）。 */
    const val NEARLY_FINISHED = 0.95f

    /**
     * 续播起点。返回 0 表示从头播。
     *
     * 归零的四种情况：
     * - 用户在设置里关了续播；
     * - 这个条目没有播放记录；
     * - 记录属于**别的文件**（换了集、换了版本、重扫后 id 变了）；
     * - 已经看到 [NEARLY_FINISHED] 以上——从 99% 接着放不如从头开始符合直觉。
     *
     * 位置为负时兜到 0：上游在容器时长异常时可能写过负值。
     */
    fun resumePositionMs(
        resumeEnabled: Boolean,
        record: PlaybackRecord?,
        targetFileId: String,
    ): Long {
        if (!resumeEnabled) return 0L
        if (record == null) return 0L
        if (record.fileId != targetFileId) return 0L
        if (record.finished) return 0L
        return record.positionMs.coerceAtLeast(0L)
    }

    /**
     * 合并一次选轨结果，产出要落盘的偏好。
     *
     * [audioLabel] / [subtitleLabel] / [subtitleOff] 为 null/false 代表
     * **本次没选这一项**，不等于「清空」：只动用户真正操作过的那一项，
     * 其余沿用 [prev] 上次记住的值。三种字幕意图分开处理：
     * - `subtitleOff=true`：用户点了关闭字幕 → 记住「关闭」，之后不再自动挂字幕；
     * - `subtitleLabel!=null`：用户选了具体一条 → 清掉关闭标记，记住这条轨道；
     * - 两者都没有：这次是音轨操作（或别的操作），字幕意图**完全沿用**上次。
     *
     * 2.4.14：`subtitleDelayMs` 同理——传 null 表示本次没调字幕偏移，沿用 [prev] 记住的值。
     */
    fun mergeTrackPref(
        prev: TrackPref?,
        fileId: String,
        audioLabel: String?,
        subtitleLabel: String?,
        subtitleOff: Boolean,
        subtitleDelayMs: Int? = null,
    ): TrackPref {
        val mergedAudio = audioLabel ?: prev?.audioLabel
        val mergedSub = when {
            // 显式选中优先于「关闭」：两者同时出现时说明调用方意图矛盾，
            // 此时按"用户选了一条"处理，与下面 mergedOff 的清零逻辑保持一致
            subtitleLabel != null -> subtitleLabel
            subtitleOff -> null
            prev?.subtitleOff == true -> null
            else -> prev?.subtitleLabel
        }
        // 显式选了一条字幕轨 = 打开了字幕，清掉「关闭」标记；否则维持原状
        val mergedOff = if (subtitleLabel != null) false else subtitleOff || (prev?.subtitleOff == true)
        return TrackPref(
            fileId = fileId,
            audioLabel = mergedAudio,
            subtitleLabel = mergedSub,
            subtitleOff = mergedOff,
            subtitleDelayMs = subtitleDelayMs ?: prev?.subtitleDelayMs ?: 0,
        )
    }

    /**
     * 播放中的定时落盘是否值得再写一次。
     *
     * 播放器 ticker 每 500ms 跳一次，[com.eleventv.tv.ui.player.PlayerState] 每 15 秒
     * 借它落一次进度；问题在于**暂停时 `PlayerState.STATE_READY` 不变**，ticker 照跳，
     * 位置却不动——每 15 秒把同一份播放记录整表序列化 + fsync 一遍，纯属白写。
     *
     * 「无变化」的判据是**文件 + 位置 + 时长三者全等**：
     * - 只比位置不够：TS / m2ts / 部分 ISO 起播时容器没时长（记 0），几十秒后才拿到真实
     *   时长，此时位置早变了、不会漏写；但「暂停在开头刚好拿到时长」这种边界会漏，
     *   所以时长必须进判据。
     * - 只比文件不够：同一部片暂停后又拖动，位置变了必须写。
     *
     * `lastPositionMs` 初值用 -1：首帧还没写过，任何合法位置都应当落盘。
     */
    fun shouldPersistProgress(
        lastFileId: String?,
        lastPositionMs: Long,
        lastDurationMs: Long,
        fileId: String,
        positionMs: Long,
        durationMs: Long,
    ): Boolean =
        lastFileId != fileId || lastPositionMs != positionMs || lastDurationMs != durationMs

    /**
     * 2.4.13：播放器回调的事件归属过滤。
     *
     * `onVideoSizeChanged` / `onRenderedFirstFrame` 只应作用于「当前期望播放的媒体」。
     * 换集时 `start()` 先登记新片，但真正的 `setMediaItem` 要等外挂字幕列目录完成
     * （最长 1.2s）；这段窗口里旧片仍在播放/缓冲，迟到的旧片尺寸或首帧事件会写进
     * 已切换成新片的 [AspectTransition]，导致快速连续切集时再次出现比例拉伸。
     * 给 MediaItem 设 `mediaId = MediaFile.id`，事件到达时先比对媒体身份即可丢弃旧事件。
     */
    fun isEventForMedia(expectedMediaId: String, currentMediaId: String?): Boolean =
        expectedMediaId.isNotEmpty() && currentMediaId == expectedMediaId

    /**
     * 视频画面比例在「起播 / 切集 / 尺寸回调 / 首帧渲染」之间的切换状态（2.4.11）。
     *
     * ## 为什么需要它
     *
     * 切集瞬间上一部片的最后一帧还留在 SurfaceView 的缓冲里。旧实现一进 `start()`
     * 就把 `videoAspect` 置 null，界面 modifier 从 `aspectRatio(旧比例)` 变成
     * `fillMaxSize()`——SurfaceView 立刻从 letterbox 撑满 16:9 屏幕，而里面还是旧帧，
     * 于是宽银幕片源被纵向拉长约 1.3 倍，一直持续到新片 `onVideoSizeChanged` 回来。
     *
     * 正确的时序是：
     * - [onMediaStart]（换集/重试/切解码器）：**保留** [displayed]，旧帧继续按原比例显示；
     * - [onVideoSize]（新片尺寸已知）：此时画面上仍是旧帧，新比例先存进 [pending]；
     * - [onFirstFrameRendered]（新片首帧真正上屏）：才把 [pending] 提交给 [displayed]。
     *
     * 首次起播时 `displayed == null`（没有任何旧画面可看），尺寸一到就直接生效，
     * 不必等首帧，避免首帧先以全屏拉伸的样子闪一下。
     *
     * 纯数据类，由 `PlayerPolicyTest` 在 JVM 上钉住时序。
     */
    data class AspectTransition(
        /** 当前界面应使用的显示比例；null = 还没有任何已知尺寸（首次起播黑屏阶段） */
        val displayed: Float? = null,
        /** 新片回报的比例，等首帧上屏后才提交；null = 尚未收到有效尺寸 */
        val pending: Float? = null,
        /** 已开始换片、但新片首帧还没渲染 */
        val awaitingFirstFrame: Boolean = false,
    ) {
        /** 新片开始：保留旧画面比例，清掉上一轮遗留的 pending */
        fun onMediaStart(): AspectTransition = copy(pending = null, awaitingFirstFrame = true)

        /**
         * 收到一次尺寸回调。[ratio] 为 null 表示未知/非法尺寸（如 prepare 时的 0×0、
         * 老平台 pixelWidthHeightRatio = 0），忽略即可，不能把已显示比例清掉。
         */
        fun onVideoSize(ratio: Float?): AspectTransition = when {
            ratio == null -> this
            // 没有旧帧可保护（首次起播）：直接生效，否则首帧会先被全屏拉一下
            displayed == null -> copy(displayed = ratio, pending = null, awaitingFirstFrame = false)
            // 新片尺寸已知但画面上仍是旧帧：先存着，等首帧上屏再切换
            awaitingFirstFrame -> copy(pending = ratio)
            else -> copy(displayed = ratio)
        }

        /** 首帧已真正渲染：把待定比例提交给界面 */
        fun onFirstFrameRendered(): AspectTransition =
            if (!awaitingFirstFrame) this
            else copy(displayed = pending ?: displayed, pending = null, awaitingFirstFrame = false)

        /**
         * 兜底提交（2.4.13）：首帧事件迟迟不来时结束等待，把待定比例（没有就保留旧比例）
         * 提交给界面。
         *
         * 纯音频 / 首帧前 EOS / 某些隧道或异常路径只走 READY 或 error 而不回调
         * `onRenderedFirstFrame`；不兜底的话 [awaitingFirstFrame] 会永远为 true，
         * 之后合法尺寸只进 pending 永不生效，新片一直按上一部的比例显示。
         * 由 `PlayerState` 在 `STATE_READY` 后延时调用（首帧正常到达会取消该兜底）。
         */
        fun forceCommit(): AspectTransition =
            if (!awaitingFirstFrame) this
            else copy(displayed = pending ?: displayed, pending = null, awaitingFirstFrame = false)
    }
}
