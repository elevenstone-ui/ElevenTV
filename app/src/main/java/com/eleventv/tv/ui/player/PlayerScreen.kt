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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import com.eleventv.tv.R
import com.eleventv.tv.data.health.PlaybackFailureKind
import com.eleventv.tv.data.model.Decoder
import com.eleventv.tv.ui.labelRes
import com.eleventv.tv.data.repo.episodeNumberLabel
import com.eleventv.tv.ui.screens.settings.playerFailureKindRes
import com.eleventv.tv.ui.components.StateView
import com.eleventv.tv.ui.components.TvButton
import com.eleventv.tv.ui.components.TvButtonVariant
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.G
import com.eleventv.tv.ui.design.M
import com.eleventv.tv.ui.design.T
import java.util.Locale

/**
 * 全屏播放界面。
 *
 * 纯展示：所有状态都在 [PlayerState] 里，按键由 Activity 分发进去。
 * 这样 OSD 的选中项不会被 Compose 焦点抢走——遥控器的左右键要用来 seek，
 * 而不是用来在按钮之间跳。
 */
@UnstableApi
@Composable
fun PlayerScreen(state: PlayerState, modifier: Modifier = Modifier) {
    val osdAlpha by animateFloatAsState(
        targetValue = if (state.osd == OsdMode.Hidden) 0f else 1f,
        animationSpec = tween(
            durationMillis = if (state.osd == OsdMode.Hidden) M.OSD_OUT else M.OSD_IN,
            easing = M.Standard,
        ),
        label = "osdAlpha",
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        VideoSurface(state)

        // 字幕压在画面底部，OSD 出现时上移，避免被进度条盖住
        SubtitleLayer(
            state = state,
            bottomPadding = if (osdAlpha > 0.1f) 150.dp else 48.dp,
        )

        if (state.isBuffering && state.error == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(
                        color = C.Text1.copy(alpha = 0.8f),
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(30.dp),
                    )
                    // 缓冲超过 6 秒才出现：把「读到多少字节」亮出来，
                    // 0 字节＝取流/网络问题，数据很多却不出画面＝解码问题
                    state.bufferHint?.let { hint ->
                        VSpace(D.Md)
                        TvText(hint, style = T.Caption, color = C.Text3, maxLines = 2)
                    }
                }
            }
        }

        // OSD 整体淡入淡出，用 graphicsLayer 而不是条件组合，避免隐藏瞬间硬切
        if (osdAlpha > 0.001f) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = osdAlpha },
            ) {
                TopBar(state)
                Box(Modifier.weight(1f))
                if (state.osd == OsdMode.Main || state.osd == OsdMode.Seek ||
                    state.osd == OsdMode.Info) {
                    BottomBar(state)
                }
            }
        }

        if (state.osd == OsdMode.Tracks || state.osd == OsdMode.Episodes) {
            OptionPanel(
                title = if (state.osd == OsdMode.Episodes) {
                    stringResource(R.string.osd_episodes)
                } else {
                    stringResource(state.panelTitleRes)
                },
                options = state.options,
                selected = state.selected,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 64.dp),
            )
        }

        if (state.osd == OsdMode.Info) {
            StatusPanel(
                state = state,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 64.dp),
            )
        }

        // 最后一集（或单片）播完后的常驻卡片：标题 + 操作提示 + 「重播 / 返回」两个按钮。
        // 按钮不走 Compose 焦点：OSD 收起时由 PlayerState 用左右键切 endedChoice、OK 激活；
        // OSD 显示（焦点态）时按钮不高亮，第二行提示跟着 OSD 焦点按钮走
        if (state.ended) {
            val hint = PlaybackRules.endedHint(state.osd, state.osdActions.getOrNull(state.selected))
            val hintText = when (hint) {
                is PlaybackRules.EndedHint.Plain -> stringResource(hint.res)
                is PlaybackRules.EndedHint.Action -> stringResource(hint.res, stringResource(hint.actionRes))
            }
            val buttonsFocused = state.osd == OsdMode.Hidden
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .align(Alignment.Center)
                    .background(C.Scrim, RoundedCornerShape(12.dp))
                    .padding(horizontal = D.X2l, vertical = D.Lg),
            ) {
                TvText(
                    text = stringResource(R.string.player_ended),
                    style = T.Title1,
                    color = C.Text1,
                    maxLines = 1,
                )
                VSpace(D.Sm)
                TvText(
                    text = hintText,
                    style = T.Caption,
                    color = C.Text3,
                    maxLines = 1,
                )
                VSpace(D.Lg)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(D.Lg),
                ) {
                    TvButton(
                        onClick = { state.togglePlayPause() },
                        label = stringResource(R.string.player_ended_replay),
                        icon = R.drawable.ic_replay,
                        variant = TvButtonVariant.Primary,
                        highlighted = buttonsFocused && state.endedChoice == EndedChoice.Replay,
                    )
                    TvButton(
                        onClick = { state.exit() },
                        label = stringResource(R.string.common_back),
                        icon = R.drawable.ic_chevron_left,
                        variant = TvButtonVariant.Ghost,
                        highlighted = buttonsFocused && state.endedChoice == EndedChoice.Back,
                    )
                }
            }
        }

        state.toast?.let { text ->
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 88.dp)
                    .background(C.Scrim, CircleShape)
                    .padding(horizontal = D.X2l, vertical = D.Md),
            ) {
                TvText(text, style = T.Body2, color = C.Text1, maxLines = 1)
            }
        }

        state.error?.let { message ->
            val decodeError = state.errorIsDecode
            val diagnostics = state.errorInfo?.let { errorDiagnostics(it) }.orEmpty()
            StateView(
                title = stringResource(R.string.player_play_failed),
                description = message,
                errorCode = diagnostics,
                iconRes = R.drawable.ic_alert,
                action = {
                    // 遥控器按键不走 Compose 焦点（PlayerActivity.onKeyDown 全交给 state.handleKey），
                    // 所以高亮由 state.errorSelected 驱动，左右键切、OK 激活都在 PlayerState 里处理。
                    Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
                        TvButton(
                            onClick = { state.retry() },
                            label = stringResource(R.string.common_retry),
                            icon = R.drawable.ic_refresh,
                            variant = TvButtonVariant.Primary,
                            highlighted = state.errorSelected == 0,
                        )
                        // 解码失败时多给一个直接换解码方式重试的按钮：用户不必自己摸到设置里
                        if (decodeError) {
                            TvButton(
                                onClick = { state.switchDecoderAndRetry() },
                                label = stringResource(R.string.player_error_switch_decoder),
                                icon = R.drawable.ic_speed,
                                variant = TvButtonVariant.Ghost,
                                highlighted = state.errorSelected == 1,
                            )
                        }
                        TvButton(
                            onClick = { state.exit() },
                            label = stringResource(R.string.player_exit),
                            icon = R.drawable.ic_close,
                            variant = TvButtonVariant.Ghost,
                            highlighted = state.errorSelected == (if (decodeError) 2 else 1),
                        )
                    }
                },
            )
        }
    }
}

/**
 * 错误页诊断行（2.4.19）：失败类型 · 错误码 · 协议 · 解码方式 · 位置 · 已自动恢复次数，
 * 第二行给恢复建议。字段来自 [PlaybackErrorInfo]，不含凭证或完整地址。
 */
@Composable
private fun errorDiagnostics(info: PlaybackErrorInfo): String {
    val parts = buildList {
        add(stringResource(R.string.settings_player_failure_kind_fmt, stringResource(playerFailureKindRes(info.kind))))
        val code = info.errorCodeName.ifBlank {
            if (info.errorCode != 0) info.errorCode.toString() else ""
        }
        if (code.isNotBlank()) {
            val codeText = info.httpStatus?.let { "$code (HTTP $it)" } ?: code
            add(stringResource(R.string.settings_player_failure_code_fmt, codeText))
        }
        if (info.protocol.isNotBlank()) {
            val protocol = when (info.protocol) {
                "SMB" -> "SMB"
                "WEBDAV" -> "WebDAV"
                "NFS" -> "NFS"
                "LOCAL" -> stringResource(R.string.protocol_local)
                else -> info.protocol
            }
            add(stringResource(R.string.settings_player_failure_protocol_fmt, protocol))
        }
        if (info.decoder.isNotBlank()) {
            val decoder = Decoder.entries.firstOrNull { it.name == info.decoder }
                ?.let { stringResource(it.labelRes) }
                ?: info.decoder
            add(stringResource(R.string.settings_player_failure_decoder_fmt, decoder))
        }
        if (info.positionMs > 0L) {
            add(stringResource(R.string.player_diag_position_fmt, formatPlaybackPosition(info.positionMs)))
        }
        if (info.attempts > 0) {
            add(stringResource(R.string.player_diag_attempts_fmt, info.attempts))
        }
    }
    val hint = stringResource(recoveryHintRes(recoveryHintFor(info.kind, info.fromStall)))
    return parts.joinToString(" · ") + "\n" + hint
}

@Composable
private fun recoveryHintRes(hint: PlaybackRecoveryHint): Int = when (hint) {
    PlaybackRecoveryHint.CHECK_NETWORK -> R.string.player_hint_network
    PlaybackRecoveryHint.SWITCH_DECODER -> R.string.player_hint_decoder
    PlaybackRecoveryHint.TRUST_CERT -> R.string.player_hint_tls
    PlaybackRecoveryHint.CHECK_FILE -> R.string.player_hint_file
    PlaybackRecoveryHint.CHECK_AUTH -> R.string.player_hint_auth
    PlaybackRecoveryHint.CHECK_PROTOCOL -> R.string.player_hint_protocol
    PlaybackRecoveryHint.CHECK_FORMAT -> R.string.player_hint_format
    PlaybackRecoveryHint.DRM_LIMITED -> R.string.player_hint_drm
    PlaybackRecoveryHint.GENERIC -> R.string.player_hint_generic
}

private fun formatPlaybackPosition(ms: Long): String {
    val total = (ms / 1000L).coerceAtLeast(0L)
    val hours = total / 3600L
    val minutes = (total % 3600L) / 60L
    val seconds = total % 60L
    return if (hours > 0L) {
        String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.ROOT, "%d:%02d", minutes, seconds)
    }
}

/**
 * SurfaceView 而不是 Compose 的 Surface：4K 硬解直通需要稳定的原生 Surface。
 *
 * 宽高比已知时按比例居中显示（letterbox），未知时才铺满——
 * SurfaceView 不会自己保持比例，直接 MATCH_PARENT 会把 4:3 老片拉成全屏变形。
 */
@UnstableApi
@Composable
private fun VideoSurface(state: PlayerState) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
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
                // 读一次 playerToken：切换解码方式会重建播放器实例，靠它触发重新绑定。
                // 2.4.13：只有播放器实例真的换了才重新 setVideoSurfaceView——之前每次重组
                // 都无条件重绑，会把已绑定好的解码器画面输出反复解绑/重绑。
                val token = state.playerToken
                if (view.tag != token) {
                    view.tag = token
                    state.surfacePlayer.setVideoSurfaceView(view)
                }
            },
            onRelease = { view ->
                runCatching { state.surfacePlayer.clearVideoSurface() }
                view.tag = null
            },
            // 状态机已经把脏比例过滤成 null；这里再挡一次，因为 aspectRatio(0f) 是
            // 直接抛异常的写法，崩一次就是整页闪退，不值得赌上游。
            // 切集时 PlayerState 会保留上一部片的比例直到新片首帧上屏，
            // 所以这里不会在旧帧仍可见时短暂退回 fillMaxSize 造成纵向拉伸。
            modifier = aspect?.takeIf { it.isFinite() && it > 0.01f }?.let { Modifier.aspectRatio(it) }
                ?: Modifier.fillMaxSize(),
        )
    }
}

@UnstableApi
@Composable
private fun SubtitleLayer(state: PlayerState, bottomPadding: Dp) {
    val lines = state.cues
    val bitmaps = state.bitmapCues
    if (lines.isEmpty() && bitmaps.isEmpty()) return

    // 字号跟随设置（tokens 的 Subtitle 是标准档，其他档按倍数缩放）。
    // 字幕基准与区域标题**分属两个令牌**：2.2 把区域标题上调到 22sp，
    // 若字幕跟着走，用户看到的字幕会凭空大一圈。
    //
    // 行高必须跟着一起放大：Subtitle 的 lineHeight 只有 20sp，而字号放到 1.5× 就已 25.5sp，
    // 两行字幕的行盒比字还矮，会上下叠字——倍数越大叠得越厉害。以前「特大」只放大
    // fontSize，就是这个毛病；再往 2.6× 走会糊成一团，所以这里两个值必须同比例。
    val scale = state.subtitleScale
    val style = T.Subtitle.copy(
        fontSize = T.Subtitle.fontSize * scale,
        lineHeight = T.Subtitle.lineHeight * scale,
    )
    // 两侧留白按倍数收窄：固定 96dp 在巨大档下会把长句挤成四五行，贴上画面上下沿
    val sideInset = (96.dp / scale).coerceIn(32.dp, 96.dp)

    // 宽色域（HDR / 杜比视界）源里，纯白文本字幕在高光画面下格外刺眼。
    // 这类片源的内嵌字幕大多是白色，自动降一档到柔和中性灰，保留可读性、去掉冲眼。
    // 位图字幕（PGS / VOBSUB）是片源自带的已排版画面，不受这里影响。
    // 按色调档选色：SDR 纯白 / HDR 浅灰 / DV 深灰（DV 峰值亮度最高、最冲眼，灰最深）
    val subtitleColor = when (state.subtitleTone) {
        SubtitleTone.DV -> WIDE_GAMUT_SUBTITLE_COLOR_DV
        SubtitleTone.HDR -> WIDE_GAMUT_SUBTITLE_COLOR_HDR
        SubtitleTone.SDR -> Color.White
    }
    // 宽色域时灰字需要更暗的依托：DV 底衬提到 0.72，HDR 提到 0.64（浅灰依托可略低），
    // 取 max 不拉低用户设定值
    val subtitleBgAlpha = when (state.subtitleTone) {
        SubtitleTone.DV -> maxOf(state.subtitleBgAlpha, DV_SUBTITLE_BG_ALPHA)
        SubtitleTone.HDR -> maxOf(state.subtitleBgAlpha, HDR_SUBTITLE_BG_ALPHA)
        SubtitleTone.SDR -> state.subtitleBgAlpha
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(bottom = bottomPadding, start = sideInset, end = sideInset),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            // 位图字幕（PGS / VOBSUB）：本身就是「已经排版好的画面」，直接当图贴，
            // 不画底衬、不加字距——原图带着描边与阴影，再压一层黑底反而脏。
            // 但它也得跟着档位放大，否则「调大字幕」对蓝光 REMUX 完全无效；
            // 上限 100% 即还原原始尺寸（原图本就按画面宽度排的）。
            if (bitmaps.isNotEmpty()) {
                bitmaps.forEach { bitmap ->
                    androidx.compose.foundation.Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxWidth((0.72f * scale).coerceIn(0.72f, 1f)),
                    )
                }
            }
            lines.forEach { line ->
                Box(
                    modifier = Modifier
                        .background(Color.Black.copy(alpha = subtitleBgAlpha), RoundedCornerShape(4.dp))
                        .padding(horizontal = D.Md, vertical = 3.dp),
                ) {
                    TvText(
                        text = line,
                        style = style,
                        color = subtitleColor,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

@UnstableApi
@Composable
private fun TopBar(state: PlayerState) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(D.Lg),
        modifier = Modifier
            .fillMaxWidth()
            .background(G.OsdTop)
            .padding(horizontal = D.ScreenPaddingX, vertical = D.Xl),
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_chevron_left),
            contentDescription = null,
            tint = C.Text1,
            modifier = Modifier.size(16.dp),
        )
        Column(Modifier.weight(1f)) {
            // 剧名 + 单集名并排：单集名（episodeTitle）紧跟在剧名后，空间不足时单集名省略。
            // 电影没有单集名：isMovie 时只显示剧名，不挂 E1 / 「第 1 集」这种无意义尾巴。
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(D.Md),
                modifier = Modifier.fillMaxWidth(),
            ) {
                TvText(
                    text = state.seriesTitle,
                    style = T.Title1,
                    color = C.Text1,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!state.isMovie) {
                    val epNum = state.file.episodeNumber
                    val fallbackEp = if (epNum == 0) {
                        stringResource(R.string.detail_special)
                    } else {
                        stringResource(R.string.detail_episode_fmt, epNum)
                    }
                    val epName = state.file.episodeTitle?.takeIf { it.isNotBlank() } ?: fallbackEp
                    TvText(
                        text = epName,
                        style = T.Title1,
                        color = C.Text2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
            }
            // buildString 的 lambda 不是 composable 上下文，文案先在函数体里取好
            val decoderText = stringResource(
                R.string.player_decoder_fmt,
                stringResource(state.decoder.labelRes),
            )
            val specialLabel = stringResource(R.string.detail_special)
            TvText(
                text = buildString {
                    // 电影没有集号：以前只看 seasonNumber > 0（默认值就是 1，恒真），
                    // 于是电影顶栏永远挂着「E1 · 4K · 解码：自动」
                    // 第二行只放纯集号角标：单集标题已并排在上面一行（剧名后面），
                    // 走 episodeLabel() 会连标题一起再显示一遍。
                    if (!state.isMovie) append(state.file.episodeNumberLabel(specialLabel))
                    state.file.quality?.let {
                        if (isNotEmpty()) append(" · ")
                        append(it)
                    }
                    if (isNotEmpty()) append("　")
                    append(decoderText)
                },
                style = T.Caption,
                color = C.Text2,
                maxLines = 1,
            )
        }
    }
}

@UnstableApi
@Composable
private fun BottomBar(state: PlayerState) {
    val seekMode = state.osd == OsdMode.Seek

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(G.OsdBottom)
            .padding(horizontal = D.ScreenPaddingX, vertical = D.X2l),
    ) {
        // 时间 + 进度条
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(D.Xl),
        ) {
            TvText(
                text = fmtTime(state.positionMs),
                style = T.Label,
                color = C.Text1,
                maxLines = 1,
            )
            Box(Modifier.weight(1f)) {
                ProgressTrack(state, highlighted = seekMode)
            }
            TvText(
                text = fmtTime(state.durationMs),
                style = T.Label,
                color = C.Text2,
                maxLines = 1,
            )
        }

        Box(Modifier.height(D.Xl))

        // 操作条
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(D.Md),
        ) {
            state.selected.let { sel ->
                mainActionsOf(state).forEachIndexed { index, action ->
                    ActionPill(
                        action = action,
                        playing = state.isPlaying,
                        selected = !seekMode && index == sel,
                    )
                }
            }
        }
    }
}

/**
 * 主 OSD 的按钮序列。
 *
 * 必须与 [PlayerState.mainActions] 完全一致——两边不一致时，高亮会错位一格。
 * 所以这里不另写一份，而是从状态机取。
 */
@UnstableApi
private fun mainActionsOf(state: PlayerState): List<OsdAction> = state.osdActions

@Composable
private fun ActionPill(action: OsdAction, playing: Boolean, selected: Boolean) {
    val bg = if (selected) C.Text1 else C.GlassStrong
    val fg = if (selected) C.Ink0 else C.Text1

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(D.ButtonGap),
        modifier = Modifier
            .height(D.ButtonH + 4.dp)
            .clip(CircleShape)
            .background(bg)
            .padding(horizontal = D.ButtonPadH),
    ) {
        Icon(
            painter = painterResource(iconOf(action, playing)),
            contentDescription = null,
            tint = fg,
            modifier = Modifier.size(D.ButtonIcon + 1.dp),
        )
        TvText(
            text = stringResource(labelResOf(action, playing)),
            style = T.Caption.copy(fontWeight = FontWeight(600)),
            color = fg,
            maxLines = 1,
        )
    }
}

private fun iconOf(action: OsdAction, playing: Boolean): Int = when (action) {
    OsdAction.PlayPause -> if (playing) R.drawable.ic_pause else R.drawable.ic_play
    OsdAction.Back10 -> R.drawable.ic_rewind
    OsdAction.Forward10 -> R.drawable.ic_forward
    OsdAction.Audio -> R.drawable.ic_audio
    OsdAction.Subtitle -> R.drawable.ic_subtitle
    OsdAction.Speed -> R.drawable.ic_playback_speed
    OsdAction.Decoder -> R.drawable.ic_speed
    OsdAction.Episodes -> R.drawable.ic_episodes
    OsdAction.Info -> R.drawable.ic_gauge
}

/** 面板图标下方的动作名。返回资源 id：这个函数在组合之外，不能直接取字符串 */
private fun labelResOf(action: OsdAction, playing: Boolean): Int = when (action) {
    OsdAction.PlayPause -> if (playing) R.string.common_pause else R.string.common_play
    else -> action.labelRes
}

@UnstableApi
@Composable
private fun ProgressTrack(state: PlayerState, highlighted: Boolean) {
    // 时长未知（直播流、还没解析出时长）时不能拿 1L 当分母：position/1 会算出巨大值，
    // 夹到 1f 后进度条直接满格，看着像「已经播完」
    val duration = state.durationMs.takeIf { it > 0 }
    val played = duration?.let { (state.positionMs.toFloat() / it).coerceIn(0f, 1f) } ?: 0f
    val buffered = duration?.let { (state.bufferedMs.toFloat() / it).coerceIn(0f, 1f) } ?: 0f
    val trackHeight = if (highlighted) 6.dp else D.ProgressTrack

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(trackHeight),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.White.copy(alpha = 0.22f), CircleShape),
        )
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .fillMaxWidth(buffered)
                .background(Color.White.copy(alpha = 0.34f), CircleShape),
        )
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .fillMaxWidth(played)
                .background(G.Progress, CircleShape),
        )
        if (highlighted) {
            // 拖动时给出明确的落点，否则用户只能靠数字判断
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .fillMaxWidth(played)
                    .height(trackHeight),
            ) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .size(D.ProgressKnob)
                        .background(Color.White, CircleShape),
                )
            }
        }
    }
}

/** 面板单行高度与行间距。滚动定位按「行高 + 间距」的步长算，改这里就够了 */
private val PanelRowH = 46.dp
private val PanelRowGap = 2.dp

/**
 * 宽色域源文本字幕的柔和中性灰，**DV 与 HDR 分两档**（2.1.52 起）。
 *
 * DV 峰值可达 4000 nit，比 HDR10（1000 nit）更冲眼，所以：
 * - [WIDE_GAMUT_SUBTITLE_COLOR_DV] 最灰（56%）——DV 高光下压最狠（沿用 2.1.51 的值，用户已认可）
 * - [WIDE_GAMUT_SUBTITLE_COLOR_HDR] 浅一档（69%）——HDR 峰值只有 DV 的 1/4，
 *   用 DV 的深度会发闷看不清（用户反馈"HDR 里太暗"），浅一档刚好
 *
 * 想整体再调深浅，只动这两个常量。
 */
private val WIDE_GAMUT_SUBTITLE_COLOR_DV = Color(0xFF8F8F8F)
private val WIDE_GAMUT_SUBTITLE_COLOR_HDR = Color(0xFFB0B0B0)

/**
 * 宽色域时字幕底衬的额外不透明度：灰字需要更暗的依托，取 `max` 保证用户把底衬调高时不被拉低。
 * DV 比 HDR 更深一档。
 */
private const val DV_SUBTITLE_BG_ALPHA = 0.72f
private const val HDR_SUBTITLE_BG_ALPHA = 0.64f

/**
 * 轨道 / 选集面板。
 *
 * ## 为什么要自己滚动
 *
 * 多语种字幕的视频常有十几到三十几条文本轨，选集面板在长篇剧里也有几十集。
 * 原来用普通 Column 全部铺开，面板高度随条目数线性增长——超过屏幕的部分
 * 被直接画到屏幕外，**看得见的上限就是屏幕高度**，而且方向键仍能移到不可见的条目上
 * （按 OK 会切到一条看不见的字幕），用户只感觉「面板卡住 / 选中项消失」。
 *
 * 所以：限高到屏高 72%、内部竖直滚动、选中项始终滚进可视区，
 * 标题右侧给出「第 n / 共 m」让位置关系可见。
 */
@Composable
private fun OptionPanel(
    title: String,
    options: List<PanelOption>,
    selected: Int,
    modifier: Modifier = Modifier,
) {
    val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.72f).dp
    val scroll = rememberScrollState()
    var viewportHeight by remember { mutableIntStateOf(0) }

    val density = LocalDensity.current
    val rowPx = with(density) { PanelRowH.toPx() }
    val stepPx = with(density) { (PanelRowH + PanelRowGap).toPx() }

    // 只滚「让选中项刚好看得见」的最小距离，并且不用动画：
    // 遥控器长按会连续触发选中变化，动画会被反复打断，反而不如直接落位利落
    LaunchedEffect(selected, options.size, viewportHeight) {
        if (viewportHeight <= 0 || selected !in options.indices) return@LaunchedEffect
        val top = selected * stepPx
        val bottom = top + rowPx
        val target = when {
            top < scroll.value -> top
            bottom > scroll.value + viewportHeight -> bottom - viewportHeight
            else -> null
        }
        // 不夹到 scroll.maxValue：首次布局时它可能还是 0，scrollTo 内部自己会夹
        target?.let { scroll.scrollTo(it.toInt().coerceAtLeast(0)) }
    }

    Column(
        modifier = modifier
            .width(400.dp)
            .heightIn(max = maxHeight)
            .background(C.Scrim, RoundedCornerShape(12.dp))
            .padding(D.Xl),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TvText(
                text = title,
                style = T.Title2,
                color = C.Text2,
                modifier = Modifier.weight(1f),
            )
            if (options.size > 1) {
                TvText(
                    text = "${(selected + 1).coerceIn(1, options.size)}/${options.size}",
                    style = T.Caption,
                    color = C.Text3,
                    maxLines = 1,
                )
            }
        }
        Box(Modifier.height(D.Lg))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                // fill = false：条目少时面板收成内容高度，不撑成一大块空白玻璃
                .weight(1f, fill = false)
                .onSizeChanged { viewportHeight = it.height }
                .verticalScroll(scroll),
        ) {
            options.forEachIndexed { index, option ->
                PanelRow(option = option, isSelected = index == selected)
                if (index != options.lastIndex) Box(Modifier.height(PanelRowGap))
            }
        }

        Box(Modifier.height(D.Md))
        TvText(
            text = stringResource(R.string.player_osd_hint),
            style = T.Micro,
            color = C.Text3,
        )
    }
}

@Composable
private fun PanelRow(option: PanelOption, isSelected: Boolean) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(D.Md),
        modifier = Modifier
            .fillMaxWidth()
            .height(PanelRowH)
            .clip(RoundedCornerShape(D.RadiusField))
            .background(if (isSelected) C.Text1 else Color.Transparent)
            .padding(horizontal = D.Lg),
    ) {
        Column(Modifier.weight(1f)) {
            TvText(
                text = option.label,
                style = T.Body2,
                color = if (isSelected) C.Ink0 else C.Text1,
                maxLines = 1,
            )
            option.detail?.takeIf { it.isNotBlank() }?.let {
                TvText(
                    text = it,
                    style = T.Caption,
                    color = if (isSelected) C.Ink0.copy(alpha = 0.65f) else C.Text3,
                    maxLines = 1,
                )
            }
        }
        if (option.selected) {
            Icon(
                painter = painterResource(R.drawable.ic_check),
                contentDescription = null,
                tint = if (isSelected) C.Ink0 else C.Mint,
                modifier = Modifier.size(12.dp),
            )
        }
    }
}

/**
 * 状态面板：只读信息卡，贴在左侧，与轨道/选集面板（右侧）视觉对称。
 *
 * 内容实时来自 [PlayerState] 的 status* 字段——分辨率、视频编码/码率、
 * 音频、动态范围（DV/HDR）、播放倍速、缓冲。ticker 每 500ms 刷新，
 * 面板开着时这些数字会随播放状态自己跳动，无需用户操作。
 *
 * 样式沿用 OptionPanel 的 Glass 卡片：Scrim 底 + 12dp 圆角 + 400dp 宽，
 * 行用「标签（Text3）+ 值（Text1）」的左右两列，与 OSD 面板保持一致。
 */
@Composable
private fun StatusPanel(state: PlayerState, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .width(400.dp)
            .background(C.Scrim, RoundedCornerShape(12.dp))
            .padding(D.Xl),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TvText(
                text = stringResource(R.string.player_status_title),
                style = T.Title2,
                color = C.Text2,
                modifier = Modifier.weight(1f),
            )
            TvText(
                text = stringResource(R.string.player_status_close),
                style = T.Micro,
                color = C.Text3,
            )
        }
        Box(Modifier.height(D.Lg))

        StatusRow(
            label = stringResource(R.string.player_status_resolution),
            value = state.statusResolution ?: "—",
        )
        StatusRow(
            label = stringResource(R.string.player_status_video_codec),
            value = state.statusVideoCodec ?: "—",
        )
        StatusRow(
            label = stringResource(R.string.player_status_frame_rate),
            value = fmtFrameRate(state.statusFrameRate),
        )
        StatusRow(
            label = stringResource(R.string.player_status_bitrate),
            value = fmtBitrate(state.statusVideoBitrate),
        )
        StatusRow(
            label = stringResource(R.string.player_status_audio),
            value = state.statusAudioDesc ?: "—",
        )
        StatusRow(
            label = stringResource(R.string.player_status_range),
            value = state.statusHdr ?: "SDR",
        )
        // 当前解码档（自动/硬件解码/软件解码），按「解码」键切换后这里实时变
        StatusRow(
            label = stringResource(R.string.player_status_decoder),
            value = stringResource(state.decoder.labelRes),
        )
        StatusRow(
            label = stringResource(R.string.player_status_speed),
            value = fmtSpeed(state.statusSpeed),
        )
        // 同一台 NAS 可能同时配了 SMB 与 WebDAV，这里直接说明本次走的是哪个数据源，
        // 不用靠设置页条目顺序去猜
        StatusRow(
            label = stringResource(R.string.player_status_source),
            value = state.sourceLabel,
        )
        StatusRow(
            label = stringResource(R.string.player_status_buffer),
            value = if (state.isBuffering) {
                stringResource(R.string.player_buffering)
            } else {
                stringResource(R.string.player_normal)
            },
        )
    }
}

/** 一行「标签 + 值」：标签左对齐灰、值右对齐亮，未知值统一落 "—"。 */
@Composable
private fun StatusRow(label: String, value: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = D.Sm),
    ) {
        TvText(
            text = label,
            style = T.Body2,
            color = C.Text3,
            maxLines = 1,
            modifier = Modifier.width(72.dp),
        )
        TvText(
            text = value,
            style = T.Body2,
            color = C.Text1,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

/** bps → 人类可读：≥1M 显示 M，否则 k。0 / 未知显示 "—" */
private fun fmtBitrate(bps: Int): String = when {
    bps <= 0 -> "—"
    bps >= 1_000_000 -> "%.1f Mbps".format(bps / 1_000_000.0)
    else -> "${bps / 1000} kbps"
}

/** 播放倍速：整数不补小数（1×），其余最多两位并去掉末尾 0（0.75× / 1.5×） */
private fun fmtSpeed(speed: Float): String {
    val text = if (speed == speed.toLong().toFloat()) {
        speed.toLong().toString()
    } else {
        String.format(java.util.Locale.ROOT, "%.2f", speed).trimEnd('0').trimEnd('.')
    }
    return "$text×"
}

/** 帧率：整数不带小数（24/25/30），非整数保留两位（23.976/29.97/59.94）。null/0 显示 "—" */
private fun fmtFrameRate(fps: Float?): String = when {
    fps == null || fps <= 0f -> "—"
    fps == fps.toLong().toFloat() -> "${fps.toLong()}"
    else -> "%.2f".format(fps).trimEnd('0').trimEnd('.')
}


/** 秒级时间码：超过一小时显示 `H:MM:SS`，否则 `MM:SS` */
private fun fmtTime(ms: Long): String {
    val total = (ms / 1000L).coerceAtLeast(0L)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) {
        "%d:%02d:%02d".format(h, m, s)
    } else {
        "%02d:%02d".format(m, s)
    }
}
