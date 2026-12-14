package com.eleventv.tv.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.eleventv.tv.R
import com.eleventv.tv.ui.components.TvButton
import com.eleventv.tv.ui.components.TvButtonVariant
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T

/**
 * 设置二级页的外壳：顶部固定「返回 + 分类名」，下面是纵向滚动的卡片流。
 *
 * ## 为什么二级页没有顶部菜单
 *
 * 规范 6 的返回层级是「二级设置 → 返回上级设置」。二级页若仍挂着主导航，返回键
 * 会被 `FocusRules.backAction` 判成「回首页」（`showNav && !home`），用户点进
 * 「播放设置」再按返回会直接掉到首页，跳过了设置首页。所以 `hasNavBar` 对
 * `SettingsSection` 返回 false，返回键走 `PopStack`，正好回到设置首页。
 *
 * 少了菜单，屏幕上沿空出来了：这里补一条**可见的返回入口**，作为遥控器返回键之外
 * 的第二条出路（也方便不熟悉 TV 返回键的人）。
 *
 * ## 标题为什么固定在 LazyColumn 外面
 *
 * 2.2.5 第一版把 header 当成 LazyColumn 的第一项，结果初始焦点一旦落到卡片中部的
 * 按钮（如「扫描媒体库」），`requestFocus` 触发 bringIntoView 整页下滚，页标题和
 * 卡片标题一起被挤出视口——进来第一眼是一张无头卡片。把 header 拎出来固定，
 * 滚动只发生在卡片区：标题永远可见，初始焦点也能稳定停在返回按钮上。
 */
@Composable
fun SettingsSectionScaffold(
    title: String,
    onBack: () -> Unit,
    content: LazyListScope.() -> Unit,
) {
    val backFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        repeat(8) {
            withFrameNanos { }
            if (runCatching { backFocus.requestFocus() }.isSuccess) return@LaunchedEffect
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(C.Ink0),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(D.Xl),
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = D.ScreenPaddingX,
                    end = D.ScreenPaddingX,
                    top = D.Xl,
                    bottom = D.Sm,
                ),
        ) {
            TvButton(
                onClick = onBack,
                label = stringResource(R.string.common_back),
                icon = R.drawable.ic_chevron_left,
                variant = TvButtonVariant.Ghost,
                focusRequester = backFocus,
            )
            TvText(title, style = T.PageTitle, color = C.Text1)
        }

        LazyColumn(
            contentPadding = PaddingValues(
                start = D.ScreenPaddingX,
                end = D.ScreenPaddingX,
                top = D.Lg,
                // 底部留够让最后一张卡滚进视口中部，避开叠在 BottomCenter 的 KeyHintBar
                // 以及电视过扫描裁掉的下边缘
                bottom = 120.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(D.X2l),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            content()
        }
    }
}
