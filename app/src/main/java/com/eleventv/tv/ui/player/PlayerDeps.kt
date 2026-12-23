package com.eleventv.tv.ui.player

import com.eleventv.tv.data.health.PlayerFailureReport
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.PlaybackRecord
import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.model.TrackPref
import com.eleventv.tv.data.repo.LocalRepository
import com.eleventv.tv.data.smb.SmbPool

/**
 * 播放器状态机对数据层的**窄接口**。
 *
 * 为什么需要它：[PlayerState] 有一千七百多行，原先直接吃 `LocalRepository`
 * ——一个带 JSON 存储、SMB 连接池、十几个 StateFlow 的大家伙。结果是这个
 * 状态机的任何一个判断（续播起点、选轨合并、进度落盘）都没法脱离 Android
 * 单独跑，连「换集时该不该沿用上一条记录」这种纯逻辑都只能上真机点。
 *
 * 收窄到播放器**真正用到的 6 个能力**后，边界变清楚了：
 * - 谁在读偏好、谁在写进度，一眼可见，不再是一个 `repo` 黑洞；
 * - 纯判断搬到 [PlayerPolicy]，由 JVM 单测覆盖；
 * - 以后要接第二个数据源（比如直连 HTTP 的播放列表），只要再实现一遍
 *   这组方法，不用假装自己是一个完整的媒体库仓储。
 *
 * 实现侧：生产环境用 [RepoPlayerDeps] 包一层；测试或预览可以给假实现。
 *
 * 命名说明：接口成员与 [LocalRepository] 的公开方法同名同签名，所以适配器
 * 只是一行行转发，[PlayerState] 里的调用点也不必跟着改名。
 */
interface PlayerDeps {
    /** SMB 连接池：只有 SMB 协议的文件才用到。 */
    val smb: SmbPool

    /** 按 serverId 找回服务器配置（host / 端口 / 凭证 / 协议）。 */
    fun serverOf(serverId: String): SmbServer?

    /** 该文件上次选的音轨 / 字幕。 */
    fun trackPrefOf(fileId: String): TrackPref?

    /** 落盘一次选轨结果。 */
    fun saveTrackPref(
        fileId: String,
        audioLabel: String?,
        subtitleLabel: String?,
        subtitleOff: Boolean,
        subtitleDelayMs: Int = 0,
    )

    /** 该条目上次看到哪儿。 */
    fun recordOf(entryId: String): PlaybackRecord?

    /**
     * 落盘播放进度；durationMs 为 0 表示容器没给时长，位置仍然要存。
     *
     * [durable]（2.3.9）：默认 true 做整表持久落盘（暂停/退出/播完/换集）；
     * false 只追加增量日志、不 fsync（播放中 15 秒周期的兜底）。
     */
    fun saveProgress(
        entryId: String,
        file: MediaFile,
        positionMs: Long,
        durationMs: Long,
        durable: Boolean = true,
    )

    /** 记录最近一次播放故障诊断（2.4.0）；默认空实现供最小测试替身使用。 */
    fun reportPlaybackFailure(report: PlayerFailureReport) {}
}

/**
 * [PlayerDeps] 在 [LocalRepository] 上的实现。
 *
 * 薄薄一层转发，不做任何加工：所有语义仍由仓储负责，播放器只是不再认识
 * 仓储这个类型本身。转发方法本身没有分支，不值得测。
 */
class RepoPlayerDeps(private val repo: LocalRepository) : PlayerDeps {

    override val smb: SmbPool get() = repo.smb

    override fun serverOf(serverId: String): SmbServer? = repo.serverOf(serverId)

    override fun trackPrefOf(fileId: String): TrackPref? = repo.trackPrefOf(fileId)

    override fun saveTrackPref(
        fileId: String,
        audioLabel: String?,
        subtitleLabel: String?,
        subtitleOff: Boolean,
        subtitleDelayMs: Int,
    ) = repo.saveTrackPref(fileId, audioLabel, subtitleLabel, subtitleOff, subtitleDelayMs)

    override fun recordOf(entryId: String): PlaybackRecord? = repo.recordOf(entryId)

    override fun saveProgress(
        entryId: String,
        file: MediaFile,
        positionMs: Long,
        durationMs: Long,
        durable: Boolean,
    ) = repo.saveProgress(entryId, file, positionMs, durationMs, durable)

    override fun reportPlaybackFailure(report: PlayerFailureReport) =
        repo.reportPlaybackFailure(report)
}
