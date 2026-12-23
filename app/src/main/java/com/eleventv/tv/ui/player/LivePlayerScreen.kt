package com.eleventv.tv.ui.player

import android.view.SurfaceView
import android.view.ViewGroup
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import com.eleventv.tv.R
import androidx.compose.ui.res.stringResource
import com.eleventv.tv.ui.components.StateView
import com.eleventv.tv.ui.components.TvButton
import com.eleventv.tv.ui.components.TvButtonVariant
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.G
import com.eleventv.tv.ui.design.T
import kotlinx.coroutines.delay

/**
 * 直播流全屏播放界面。
 *
 * 比点播 [PlayerScreen] 轻得多：没有进度条、seek、音轨 / 字幕 / 选集面板，
 * 只保留直播真正需要的——画面 + 台名顶栏 + 缓冲指示 + 错误态（重试 / 退出）。
 * 所有状态都在 [LivePlayerState]，按键由 Activity 分发进去。
 */
@UnstableApi
@Composable
fun LivePlayerScreen(state: LivePlayerState, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        LiveVideoSurface(state)

        // 台名顶栏：起播后显示 4 秒自动淡出，避免一直压在画面上挡内容。
        // 换台（state.title 变化）时重新计时、重新显示。
        var barVisible by remember(state.title) { mutableStateOf(true) }
        LaunchedEffect(state.title) {
            barVisible = true
            delay(TOP_BAR_VISIBLE_MS)
            barVisible = false
        }
        val barAlpha by animateFloatAsState(
            targetValue = if (barVisible) 1f else 0f,
            animationSpec = tween(durationMillis = TOP_BAR_FADE_MS),
            label = "liveTopBarAlpha",
        )

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(D.Md),
            modifier = Modifier
                .align(Alignment.TopStart)
                .alpha(barAlpha)
                .background(G.OsdTop)
                .padding(horizontal = D.ScreenPaddingX, vertical = D.Xl),
        ) {
            TvText(
                text = "● LIVE",
                style = T.Caption,
                color = C.Mint,
                maxLines = 1,
            )
            TvText(
                text = state.title,
                style = T.Title2,
                color = C.Text1,
                maxLines = 1,
            )
        }

        if (state.isBuffering && state.error == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(
                        color = C.Text1.copy(alpha = 0.8f),
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(30.dp),
                    )
                    VSpace(D.Md)
                    TvText(
                        stringResource(R.string.live_connecting),
                        style = T.Caption,
                        color = C.Text3,
                        maxLines = 1,
                    )
                }
            }
        }

        state.error?.let { message ->
            StateView(
                title = stringResource(R.string.live_signal_lost),
                description = message,
                iconRes = R.drawable.ic_alert,
                action = {
                    Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
                        TvButton(
                            onClick = { state.retry() },
                            label = stringResource(R.string.common_retry),
                            icon = R.drawable.ic_refresh,
                            variant = TvButtonVariant.Primary,
                            highlighted = state.errorSelected == 0,
                        )
                        TvButton(
                            onClick = { state.exit() },
                            label = stringResource(R.string.player_exit),
                            icon = R.drawable.ic_close,
                            variant = TvButtonVariant.Ghost,
                            highlighted = state.errorSelected == 1,
                        )
                    }
                },
            )
        }
    }
}

/**
 * 台名顶栏自动隐藏相关的时长（毫秒）。
 *
 * 显示 4 秒足够看清台名，又不至于像常驻那样一直遮挡画面；淡出 400ms 与
 * 应用的 [com.eleventv.tv.ui.design.M] 焦点动效节奏接近，不生硬。
 */
private const val TOP_BAR_VISIBLE_MS = 4_000L
private const val TOP_BAR_FADE_MS = 400

/**
 * 直播画面用的 SurfaceView。
 *
 * 2.4.13：按已知宽高比居中显示（letterbox），4:3 老频道不再被横向拉宽；
 * 尺寸未知时铺满。与 [com.eleventv.tv.ui.player.PlayerScreen.VideoSurface] 同款 AndroidView，
 * 区别是直播播放器实例不重建，无需 `playerToken` 触发重绑。
 */
@UnstableApi
@Composable
private fun LiveVideoSurface(state: LivePlayerState) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val aspect = state.videoAspect
        AndroidView(
            factory = { context ->
                SurfaceView(context).apply {
                    keepScreenOn = true
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                }
            },
            update = { view ->
                runCatching { state.surfacePlayer.setVideoSurfaceView(view) }
            },
            onRelease = { view ->
                runCatching { state.surfacePlayer.clearVideoSurface() }
                view.tag = null
            },
            modifier = aspect?.takeIf { it.isFinite() && it > 0.01f }?.let { Modifier.aspectRatio(it) }
                ?: Modifier.fillMaxSize(),
        )
    }
}
