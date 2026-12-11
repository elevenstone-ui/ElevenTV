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
     */
    fun mergeTrackPref(
        prev: TrackPref?,
        fileId: String,
        audioLabel: String?,
        subtitleLabel: String?,
        subtitleOff: Boolean,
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
}
