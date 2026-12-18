package com.eleventv.tv.ui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged

/**
 * 设置页的焦点记忆。
 *
 * ## 要解决的问题
 *
 * 设置项点击后会 `updateSettings` 写盘，仓储的 StateFlow 一变，`AppRoot` 整树重组；
 * 列表项被重建，焦点随之丢失并落到组合最靠前的顶部菜单。用户点一下「浅色主题」，
 * 光标就跑到屏幕最上面的「首页」去了，得重新一路按下来。
 *
 * 这里给每个交互控件分配一个稳定的 [FocusRequester]，控件获得焦点时记下它的 key，
 * 重组/弹窗关闭后统一还回去，焦点就停在用户刚操作的那个控件上。
 *
 * ## 为什么每个二级页各持一份
 *
 * key 只在页内唯一（`toggle_1` 在「播放」页和「媒体库」页含义不同）。页面切换时
 * 整棵子树重建，旧页的 registry 随之丢弃，返回时按新页自己的 key 重新定位，
 * 不会出现「回到设置首页却把焦点塞给某个二级页控件」的错位。
 */
class SettingsFocusState {

    private val registry = mutableMapOf<String, FocusRequester>()

    /** 最后一次获得焦点的控件 key；用来在重组后把焦点还回去 */
    var lastKey: String? = null
        private set

    fun requester(key: String): FocusRequester = registry.getOrPut(key) { FocusRequester() }

    /**
     * 挂到一个控件上：绑定 requester + 记录聚焦。
     *
     * 顺序与 ToggleRow 一致——`focusRequester` 在前、`onFocusChanged` 在后：
     * 外挂的 requester 会绑定到下游 focusRing 内部的焦点节点，`onFocusChanged`
     * 则必须挂在焦点节点上游才能收到事件（挂在 focusRing 之后会被吞掉）。
     */
    fun bind(key: String): Modifier = Modifier
        .focusRequester(requester(key))
        .onFocusChanged { if (it.isFocused) lastKey = key }

    /** 把焦点还给 lastKey；逐帧重试几次，等重组后的节点真正挂上 */
    suspend fun restore(): Boolean {
        val key = lastKey ?: return false
        val req = requester(key)
        repeat(4) {
            withFrameNanos { }
            if (runCatching { req.requestFocus() }.isSuccess) return true
        }
        return false
    }

    /**
     * 主动把「待恢复焦点」改到另一个仍存在的控件。
     *
     * 用于列表项被删除后：lastKey 指向的按钮已不在组合里，[restore] 找不到会失败，
     * 焦点只能落回页面顶部；先改指到旁边稳定存在的按钮（如导出按钮），弹窗关闭后焦点就有处可去。
     */
    fun redirectTo(key: String) {
        lastKey = key
    }
}

@Composable
fun rememberSettingsFocus(): SettingsFocusState = remember { SettingsFocusState() }

/**
 * 设置值变化后把焦点还给刚操作的控件（跳过首次，避免刚进页面就抢焦点）。
 *
 * 只监听 [trigger]：调用方传 `settings`。**不要传扫描进度**——它每秒变多次，
 * 扫描期间会反复抢焦点。
 */
@Composable
fun RestoreFocusOnSettingsChange(focus: SettingsFocusState, trigger: Any?) {
    var seenOnce by remember { mutableStateOf(false) }
    LaunchedEffect(trigger) {
        if (!seenOnce) {
            seenOnce = true
            return@LaunchedEffect
        }
        focus.restore()
    }
}

/** 弹窗由开转关时把焦点还给触发它的控件（Compose 不会自动还） */
@Composable
fun RestoreFocusOnDialogClose(focus: SettingsFocusState, anyDialogOpen: Boolean) {
    var wasOpen by remember { mutableStateOf(false) }
    LaunchedEffect(anyDialogOpen) {
        if (wasOpen && !anyDialogOpen) focus.restore()
        wasOpen = anyDialogOpen
    }
}

