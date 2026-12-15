package com.eleventv.tv.ui.player

import android.view.KeyEvent
import androidx.media3.common.util.UnstableApi

/**
 * 播放页容器要驱动的「播放器宿主」最小契约。
 *
 * 点播（[PlayerState]）与直播（[LivePlayerState]）是两套独立的播放器状态机：
 * 点播围绕「一个文件」（续播、下一集、外挂字幕、按协议分派数据源），直播围绕「一个流
 * URL」（无进度、无下一集、固定 HTTP 数据源）。两套都不该把对方需要的状态塞进自己。
 *
 * [PlayerActivity] 只认这个接口——按键分发、生命周期释放、暂停全部走它，具体是点播还是
 * 直播它不关心。这样新增一条播放路径（直播）不必改动 Activity 里已验证的按键逻辑。
 */
@UnstableApi
interface PlayerHost {
    /** 是否正在播放（供屏保压制心跳判断：只在真播放时顶回系统屏保计时） */
    val isPlaying: Boolean

    /**
     * 遥控器按键统一入口。
     *
     * @return true = 已消费（不再上抛系统），false = 交系统处理（如音量键）
     */
    fun handleKey(event: KeyEvent): Boolean

    /** 返回键。@return true = 已吃掉（例如先关掉错误页/OSD），false = 真正退出播放页 */
    fun handleBack(): Boolean

    /** 页面暂停时回调（Activity onPause）。默认空实现，需要暂停播放器的覆写。 */
    fun onHostPause() = Unit

    /** 页面回到前台时回调（Activity onResume）。默认空实现，需要恢复状态的覆写。 */
    fun onHostResume() = Unit

    /** 释放播放器（Activity onDestroy） */
    fun release()
}
