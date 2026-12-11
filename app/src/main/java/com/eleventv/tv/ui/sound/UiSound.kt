package com.eleventv.tv.ui.sound

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.util.Log
import androidx.compose.runtime.staticCompositionLocalOf
import com.eleventv.tv.R

/**
 * 界面音效：焦点移动的轻点与点击确认。
 *
 * ## 为什么用 SoundPool 而不是 ExoPlayer
 *
 * 启动音效（[com.eleventv.tv.ui.components.SplashSound]）用 ExoPlayer，因为它要播 1 秒的
 * 长音频、只需要响一次。界面音效正相反：35ms 的短音、遥控器连按时每秒 5~8 次、
 * 前后两声必须能**叠着响**。ExoPlayer 每次 play 都要 prepare，几十毫秒的准备延迟
 * 听起来会「慢半拍」，声音落在焦点到达之后。
 *
 * SoundPool 为短音效而生：进内存、预解码、零准备、可多流并发。代价是只吃
 * 未压缩 PCM / OGG——正好，两个音效加起来 12KB（见 `tools/make_ui_sound.py`）。
 *
 * ## 为什么走 SONIFICATION 通道
 *
 * `USAGE_ASSISTANCE_SONIFICATION` + `CONTENT_TYPE_SONIFICATION` 是系统给「操作反馈音」
 * 留的通道：跟随电视的媒体音量、系统静音时自动无声，且**不申请音频焦点**——
 * 界面音效绝不能把正在播放的视频声音压下去。
 *
 * ## 生命周期
 *
 * 只在 MainActivity 的内容树里提供（[LocalUiSound]）。播放器 Activity 不提供，
 * 所以 OSD 上的焦点移动天然没有音效，不需要在播放器里到处判断「要不要静音」。
 */
class UiSound(context: Context) {

    private val pool: SoundPool = SoundPool.Builder()
        .setMaxStreams(MAX_STREAMS)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build(),
        )
        .build()

    private val readyIds = HashSet<Int>()

    private val moveId: Int
    private val selectId: Int

    /** 由设置项同步；关闭后不再出声，但已加载的资源保留（重新打开是即时的） */
    @Volatile
    var enabled: Boolean = true

    private var lastMoveAt = 0L

    init {
        // 加载完成是异步的；未完成时 play 会静默失败，所以这里记下就绪的 id
        pool.setOnLoadCompleteListener { _, id, status ->
            if (status == 0) {
                synchronized(readyIds) { readyIds.add(id) }
            } else {
                Log.w(TAG, "界面音效加载失败：id=$id status=$status")
            }
        }
        moveId = pool.load(context, R.raw.ui_move, 1)
        selectId = pool.load(context, R.raw.ui_select, 1)
    }

    /**
     * 焦点移动到新元素。
     *
     * 有 [MOVE_DEBOUNCE_MS] 的去抖：一次按键在某些布局里会触发两次 onFocusChanged
     * （先失去旧焦点、再获得新焦点），不去抖会有「咔咔」双响。
     */
    fun focusMoved() {
        if (!enabled) return
        val now = System.currentTimeMillis()
        if (now - lastMoveAt < MOVE_DEBOUNCE_MS) return
        lastMoveAt = now
        play(moveId, volume = MOVE_VOLUME)
    }

    /** 点击 / 确认。不做去抖：用户主动按键，多响一声也是反馈。 */
    fun clicked() {
        if (!enabled) return
        play(selectId, volume = SELECT_VOLUME)
    }

    private fun play(id: Int, volume: Float) {
        if (id == 0) return
        val loaded = synchronized(readyIds) { id in readyIds }
        if (!loaded) return
        pool.play(id, volume, volume, /* priority = */ 1, /* loop = */ 0, /* rate = */ 1f)
    }

    /** Activity 销毁时释放。释放后再调用 play 不会崩（SoundPool 内部会返回 0）。 */
    fun release() {
        try {
            pool.release()
        } catch (e: Exception) {
            Log.w(TAG, "界面音效释放失败", e)
        }
    }

    private companion object {
        const val TAG = "ElevenTV"

        /** 4 条流：焦点 tick 最多叠两层，点击一声，余量给快速切换 */
        const val MAX_STREAMS = 4

        /** 焦点 tick 比点击轻，避免连续移动时「吵」 */
        const val MOVE_VOLUME = 0.42f
        const val SELECT_VOLUME = 0.68f

        const val MOVE_DEBOUNCE_MS = 28L
    }
}

/**
 * 界面音效入口，默认 null（无声）。
 *
 * 默认 null 是刻意的：只有 MainActivity 会 provide，播放器与任何不在 [UiSound] 作用域内
 * 的 Compose 内容（预览、单测）都自然静音，调用方不需要判空逻辑之外的任何开关。
 */
val LocalUiSound = staticCompositionLocalOf<UiSound?> { null }
