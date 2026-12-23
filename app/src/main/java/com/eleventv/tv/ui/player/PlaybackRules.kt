package com.eleventv.tv.ui.player

import androidx.annotation.StringRes
import com.eleventv.tv.R
import com.eleventv.tv.data.model.MediaFile

/**
 * 播放器的**纯判断**逻辑，不碰 ExoPlayer / Context / 仓库。
 *
 * ## 为什么单独抽出来
 *
 * 全项目单测覆盖了 data 层的纯逻辑，但播放器层是 0 条——因为 `PlayerState` 的构造
 * 需要 `Context` + `ExoPlayer` + 具体仓库类，JVM 里起不来。于是「音轨偏好不恢复」
 * 这类问题只能靠打包上电视试，改一次验一次，回退一次。
 *
 * 把「怎么判」从「怎么执行」里拆出来：这里只做纯函数判断，[PlayerState] 负责
 * 把结果施加到播放器上。判断规则因此能被单测直接钉住，回归时立刻红灯。
 *
 * 真正彻底的做法是把播放器依赖收成窄接口（`PlayerDeps`），这里先做性价比最高的
 * 那一步：本轮两条与「判断」相关的缺陷（音轨恢复时机、自动连播边界）都可测了。
 */
object PlaybackRules {

    /**
     * 自动连播的「下一集」。
     *
     * 当前文件不属于这个条目（重新扫描后 id 变了）时返回 `null`——**绝不能**退回
     * 第 1 集：一次播放正常结束却跳回片头，用户会以为进度全丢了。
     */
    fun nextEpisode(files: List<MediaFile>, currentId: String): MediaFile? {
        val ordered = files.sortedBy { it.seasonNumber * 1000 + it.episodeNumber }
        val index = ordered.indexOfFirst { it.id == currentId }
        if (index < 0) return null
        return ordered.getOrNull(index + 1)
    }

    /**
     * 同一集可能有两份文件，按「季 × 1000 + 集」去重，**当前正在播的那份优先**。
     *
     * 起因：同一台 NAS 可以同时配 SMB 与 WebDAV 两个条目。两个都启用时扫描各收一遍，
     * 媒体库按标题合并（合并键里没有 serverId）后，一个条目里同一集就有两份。
     * 不去重的后果：选集列表每集出现两次、`nextEpisode` 可能原地跳到同集的另一份
     * （自动连播「卡住不前进」）。
     *
     * 当前 id 优先是为了让 nextEpisode 还能找到自己：若把正在播的第二份剔掉，
     * `nextEpisode` 会因 `indexOfFirst` 落空而返回 null，变成静默不连播。
     */
    fun uniqueFiles(files: List<MediaFile>, currentId: String): List<MediaFile> {
        val byEpisode = LinkedHashMap<Int, MediaFile>()
        for (f in files) {
            val key = f.seasonNumber * 1000 + f.episodeNumber
            if (byEpisode[key] == null || f.id == currentId) byEpisode[key] = f
        }
        return byEpisode.values.toList()
    }

    /**
     * 这一轮 `onTracksChanged` 是否该尝试恢复记住的音轨。
     *
     * 三个条件缺一不可：
     * - 还没恢复过（否则每次轨道变化都重设一遍选择）；
     * - 记住了某个音轨标签（空串视为没记住）；
     * - **音轨真的已经解析出来了**。这一条最关键：轨道未就绪时若把「已恢复」标志
     *   置上，真正带齐轨道的下一次回调反而会被标志挡住，偏好就永久不生效。
     */
    fun shouldRestoreAudio(
        rememberedLabel: String?,
        alreadyRestored: Boolean,
        audioTrackCount: Int,
    ): Boolean = !alreadyRestored && !rememberedLabel.isNullOrEmpty() && audioTrackCount > 0

    /** 自然播完后的去向，由 [afterEnded] 判定。 */
    enum class EndAction {
        /** 自动连播下一集 */
        PlayNext,

        /** 最后一集（或单片）播完：界面显示「已播放完毕」 */
        Finished,

        /** 还有下一集但关了自动连播：只回到主 OSD */
        Stay,
    }

    /**
     * `STATE_ENDED` 分支的唯一判定：
     * 没有下一集 = 最后一集播完，无论自动连播开关如何都显示「已播放完毕」；
     * 还有下一集才按开关决定自动连播，或停在 OSD 等用户操作。
     */
    fun afterEnded(hasNext: Boolean, autoNext: Boolean): EndAction = when {
        !hasNext -> EndAction.Finished
        autoNext -> EndAction.PlayNext
        else -> EndAction.Stay
    }

    /** 播完提示第二行（操作提示）的文案形态，由 [endedHint] 给出。 */
    sealed interface EndedHint {
        /** 固定文案 */
        data class Plain(@StringRes val res: Int) : EndedHint

        /** 带当前焦点动作的格式文案：`按 OK %1$s · 返回键收起 OSD`，%1$s 取 [actionRes] */
        data class Action(@StringRes val res: Int, @StringRes val actionRes: Int) : EndedHint
    }

    /**
     * 播完提示第二行随 OSD / 焦点变化：
     * - OSD 收起：焦点在「重播 / 返回」两个按钮上，左右切换、OK 确认，返回键直接退出；
     * - 主 OSD（焦点态）：OK 执行当前高亮的按钮，返回键只收起 OSD——文案跟着焦点按钮走，
     *   否则写着「按 OK 重播」而焦点其实停在「字幕」上会误导；
     * - 进度条 / 音轨面板 / 状态面板：各自的操作提示，复用面板原有的 [R.string.player_osd_hint]。
     */
    fun endedHint(osd: OsdMode, focused: OsdAction?): EndedHint = when (osd) {
        OsdMode.Hidden -> EndedHint.Plain(R.string.player_ended_hint)
        OsdMode.Main -> EndedHint.Action(
            res = R.string.player_ended_hint_osd_fmt,
            actionRes = endedActionRes(focused ?: OsdAction.PlayPause),
        )
        OsdMode.Seek -> EndedHint.Plain(R.string.player_ended_hint_osd_seek)
        OsdMode.Tracks, OsdMode.Episodes -> EndedHint.Plain(R.string.player_osd_hint)
        OsdMode.Info -> EndedHint.Plain(R.string.player_ended_hint_osd_info)
    }

    /** 主 OSD 焦点按钮在播完提示里的动作短语 */
    @StringRes
    private fun endedActionRes(action: OsdAction): Int = when (action) {
        OsdAction.PlayPause -> R.string.player_ended_act_replay
        OsdAction.Back10 -> R.string.player_ended_act_back10
        OsdAction.Forward10 -> R.string.player_ended_act_forward10
        OsdAction.Audio -> R.string.player_ended_act_audio
        OsdAction.Subtitle -> R.string.player_ended_act_subtitle
        OsdAction.Speed -> R.string.player_ended_act_speed
        OsdAction.Decoder -> R.string.player_ended_act_decoder
        OsdAction.Episodes -> R.string.player_ended_act_episodes
        OsdAction.Info -> R.string.player_ended_act_info
    }

    /** 播完界面（OSD 收起）左右键移动选中按钮：左到「重播」、右到「返回」，到头停住 */
    fun moveEndedChoice(dir: Int): EndedChoice =
        if (dir > 0) EndedChoice.Back else EndedChoice.Replay

    // ---------------- 2.4.15：自动跳过片头 / 片尾、下一集预加载 ----------------

    /** 自动跳片头只在起播/续播到很靠前的位置触发；已经看了十几秒就不该再跳 */
    const val INTRO_TRIGGER_WINDOW_MS = 10_000L

    /** 片头/片尾时长不能把整集吃光：至少给正片留这么久 */
    const val MIN_SKIP_TAIL_MS = 30_000L

    /**
     * 自动跳过片头的目标位置（毫秒）；返回 null 表示这次不跳。
     *
     * 触发条件（缺一不可）：
     * - 开关打开且这次还没跳过；
     * - [introMs] > 0；
     * - 当前就在片头范围内且靠近开头（[INTRO_TRIGGER_WINDOW_MS] 内）——用户主动拖回
     *   中间或从 30 秒处续播时不跳，避免「明明想重看这段却被弹走」；
     * - 已知时长时，片头不能长到几乎吃掉整集（留出 [MIN_SKIP_TAIL_MS] 正片）。
     */
    fun introSkipTarget(
        positionMs: Long,
        durationMs: Long,
        introMs: Long,
        alreadySkipped: Boolean,
    ): Long? {
        if (alreadySkipped || introMs <= 0L) return null
        if (positionMs < 0L || positionMs > INTRO_TRIGGER_WINDOW_MS) return null
        if (positionMs >= introMs) return null
        if (durationMs > 0L && durationMs <= introMs + MIN_SKIP_TAIL_MS) return null
        return introMs
    }

    /**
     * 是否该跳过片尾（毫秒）。只判断「到没到阈值」，跳不跳下一集由调用方看有没有下一集。
     * 已知时长过短（<= 片尾 + [MIN_SKIP_TAIL_MS]）不触发，避免几分钟的短片直接跳完。
     */
    fun shouldSkipOutro(
        positionMs: Long,
        durationMs: Long,
        outroMs: Long,
        alreadySkipped: Boolean,
    ): Boolean {
        if (alreadySkipped || outroMs <= 0L || durationMs <= 0L) return false
        if (durationMs <= outroMs + MIN_SKIP_TAIL_MS) return false
        if (positionMs < 0L) return false
        return positionMs >= durationMs - outroMs
    }

    /** 这次 READY 是否值得发起下一集预加载（同一集只预加载一次，失败不反复重试） */
    fun shouldPreloadNext(
        preloadEnabled: Boolean,
        hasNext: Boolean,
        nextFileId: String,
        preloadedFileId: String?,
    ): Boolean = preloadEnabled && hasNext && nextFileId.isNotEmpty() && nextFileId != preloadedFileId
}
