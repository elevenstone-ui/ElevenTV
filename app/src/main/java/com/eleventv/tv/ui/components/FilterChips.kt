package com.eleventv.tv.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.design.focusRing

/**
 * 筛选胶囊（TVFilterChip）。
 *
 * 选中态用主色底 + 页底色字，和顶部菜单的色块是同一套语言：一块实色比描边更快读懂。
 * 未选中是玻璃底 + 主文字色，压在海报墙上也看得清。
 *
 * ## 焦点
 *
 * 选中项底色就是主色，而统一焦点环也是主色族，两者差不到 1.2:1。所以选中时把内环
 * 换成页底色（[C.Ink0]）、光晕用 [D.FocusGlowInverted]，环才看得见——和主按钮同一个处理。
 *
 * 高度比 [D.ChipH] 多 5dp，给 1.03 倍放大的焦点环留出上下空间，否则会被相邻行裁掉。
 */
@Composable
fun TVFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * 绑定焦点请求器。菜单↓进分类页时要落在这里，必须走 focusRing 的参数——
     * 在外部 `.then(Modifier.focusRequester(...))` 挂不到同一个焦点节点上，requestFocus 会静默失败。
     */
    requester: androidx.compose.ui.focus.FocusRequester? = null,
    /** 按键接管（左栏分类要处理「上回菜单 / 右进列表」）；返回 true 表示已消费 */
    onKeyDown: ((androidx.compose.ui.input.key.Key) -> Boolean)? = null,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .height(D.ChipH + 5.dp)
            .focusRing(
                onClick = onClick,
                scale = 1.03f,
                shape = CircleShape,
                ring = if (selected) C.Ink0 else null,
                glow = if (selected) D.FocusGlowInverted else null,
                requester = requester,
                onKeyDown = onKeyDown,
            )
            // 底色挂在 focusRing 之后：scale 只缩放它后面的绘制，
            // 挂外面会变成「环放大、胶囊原地不动」
            .background(if (selected) C.Brand else C.Glass, CircleShape)
            .padding(horizontal = D.Lg),
    ) {
        TvText(
            text = label,
            style = T.Caption.copy(fontWeight = if (selected) FontWeight(700) else FontWeight(400)),
            color = if (selected) C.Ink0 else C.Text1,
            maxLines = 1,
        )
    }
}

/**
 * 单选弹窗：年份、类型这类候选太多的筛选走这里，不占常驻焦点位。
 *
 * 打开时焦点由 [TvDialog] 落进内容区第一个 chip；选中即关闭，不用再点「确定」。
 *
 * @param options 候选项
 * @param selected 当前选中项；null 表示「全部」
 * @param allLabel 「全部」那项的文案，null 表示不提供清空入口
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TVChoiceDialog(
    title: String,
    options: List<String>,
    selected: String?,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit,
    allLabel: String? = null,
    width: Int = 720,
) {
    TvDialog(title = title, onDismiss = onDismiss, width = width) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(D.Md),
            verticalArrangement = Arrangement.spacedBy(D.Md),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (allLabel != null) {
                TVFilterChip(
                    label = allLabel,
                    selected = selected == null,
                    onClick = {
                        onSelect(null)
                        onDismiss()
                    },
                )
            }
            options.forEach { option ->
                TVFilterChip(
                    label = option,
                    selected = option == selected,
                    onClick = {
                        onSelect(option)
                        onDismiss()
                    },
                )
            }
        }
    }
}
