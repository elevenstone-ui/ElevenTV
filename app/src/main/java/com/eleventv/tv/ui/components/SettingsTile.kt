package com.eleventv.tv.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.LocalDarkTheme
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.design.focusRing

/**
 * 设置首页的分类卡片（规范 3.6「分类卡片式布局」）。
 *
 * 一张卡 = 一个分类：图标 + 名称 + 一行实时摘要（条目数 / 服务器数 / 当前语言…）。
 * 摘要让用户不进二级页就知道里面是什么状态，这是「卡片式」相对「长列表」的唯一收益。
 *
 * ## 焦点视觉
 *
 * 缩放 1.04（规范 5.2 要求 1.05–1.08，卡片面积大、取低档避免与相邻卡重叠），
 * 描边与光晕由统一的 [focusRing] 画。焦点态的**亮度提升**按主题分两套：
 * 深色下卡片提到 ink3（更亮），浅色下白卡无法更亮、改用品牌淡青（selectedTint）——
 * 之前固定用 ink3，浅色下卡片反而变灰，看着像被按下。
 */
@Composable
fun SettingsTile(
    title: String,
    summary: String,
    @DrawableRes icon: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    /** 需要外部（顶部菜单↓ / 返回恢复）把焦点交给这张卡时传入 */
    requester: FocusRequester? = null,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(D.RadiusPoster)

    val background = when {
        !focused -> C.Ink1
        LocalDarkTheme.current -> C.Ink3
        else -> C.SelectedTint
    }

    Column(
        modifier = modifier
            .fillMaxHeight()
            // onFocusChanged 必须在 focusRing 之前：focusRing 内部把 clickable 与
            // 自己的焦点监听串成一条焦点链，挂在其后收不到事件
            .onFocusChanged { focused = it.hasFocus }
            .focusRing(
                onClick = onClick,
                scale = 1.04f,
                shape = shape,
                requester = requester,
            )
            // 底色必须挂在 focusRing **之后**：scale 是 graphicsLayer，只缩放其后的绘制
            .background(background, shape)
            .padding(horizontal = D.X2l, vertical = 20.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(38.dp)
                .background(C.Glass, RoundedCornerShape(10.dp)),
        ) {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                tint = if (focused) C.Brand else C.Text2,
                modifier = Modifier.size(19.dp),
            )
        }
        // 图标贴顶、文字贴底：卡片高度随屏幕变，这一档弹性让文字始终落在下沿
        Spacer(Modifier.weight(1f))
        // 标题与摘要都允许两行：英文比中文长得多（Appearance & Language / Export and
        // restore local data），限一行时会被截成「Appearance & Lang…」，卡片就失去辨识度。
        // 卡片高度按两行预算（见 SettingsScreen 的底部留白），不会溢出。
        TvText(title, style = T.Title2, color = C.Text1, maxLines = 2)
        Spacer(Modifier.height(D.Xs))
        TvText(summary, style = T.Caption, color = C.Text3, maxLines = 1)
    }
}
