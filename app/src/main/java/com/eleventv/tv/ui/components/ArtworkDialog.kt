package com.eleventv.tv.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.eleventv.tv.R
import com.eleventv.tv.data.model.ArtworkCandidates
import com.eleventv.tv.data.model.ArtworkKind
import com.eleventv.tv.data.model.ArtworkOption
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.design.focusOverflowRoom
import com.eleventv.tv.ui.design.focusRing

/**
 * 更换海报 / 背景图弹窗（2.4.1）。
 *
 * 只做「从刮削源候选里挑一张并锁定」：不提供上传/本地图库，也不下载图片。
 * - 上方切换「海报 / 背景图」两组候选；当前使用的那张始终排第一并带「当前」角标；
 * - 点任一张调用 [onChoose] 写回并锁定（后续自动刮削 / NFO 导入不再覆盖该类图片）；
 * - 已锁定时提供「解除锁定」按钮（[onChoose] 传 null）：只清锁、保留当前图片；
 * - 拉取失败时可重试；没有 TMDB id 时只展示当前图片并说明可先刮削/重新匹配。
 *
 * 焦点：加载完成后落到第一张候选；无候选/失败时落到「关闭」，避免 TV 上没有焦点。
 */
@Composable
fun ArtworkDialog(
    entry: LibraryEntry,
    candidates: ArtworkCandidates?,
    loading: Boolean,
    onChoose: (ArtworkKind, String?) -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    var kind by remember(entry.id) { mutableStateOf(ArtworkKind.POSTER) }
    val posters = candidates?.posters.orEmpty()
    val backdrops = candidates?.backdrops.orEmpty()
    val options = if (kind == ArtworkKind.POSTER) posters else backdrops
    val currentUrl = if (kind == ArtworkKind.POSTER) {
        candidates?.posterUrl ?: entry.posterUrl
    } else {
        candidates?.backdropUrl ?: entry.backdropUrl
    }
    val locked = if (kind == ArtworkKind.POSTER) {
        candidates?.posterLocked ?: entry.posterLocked
    } else {
        candidates?.backdropLocked ?: entry.backdropLocked
    }
    val failed = candidates?.fetchFailed == true
    val firstFocus = remember(kind) { FocusRequester() }
    val closeFocus = remember { FocusRequester() }

    TvDialog(
        title = stringResource(R.string.artwork_title_fmt, entry.displayTitle),
        onDismiss = onDismiss,
        width = 800,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(D.Md),
            modifier = Modifier.fillMaxWidth(),
        ) {
            TVFilterChip(
                label = stringResource(R.string.artwork_tab_poster_fmt, posters.size),
                selected = kind == ArtworkKind.POSTER,
                onClick = { kind = ArtworkKind.POSTER },
            )
            TVFilterChip(
                label = stringResource(R.string.artwork_tab_backdrop_fmt, backdrops.size),
                selected = kind == ArtworkKind.BACKDROP,
                onClick = { kind = ArtworkKind.BACKDROP },
            )
        }
        VSpace(D.Md)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(D.Md),
            modifier = Modifier.fillMaxWidth(),
        ) {
            TvText(
                text = stringResource(
                    if (locked) R.string.artwork_locked_hint else R.string.artwork_unlocked_hint,
                ),
                style = T.Caption,
                color = if (locked) C.Mint else C.Text3,
                maxLines = 3,
                modifier = Modifier.weight(1f),
            )
            if (locked) {
                TvButton(
                    onClick = { onChoose(kind, null) },
                    label = stringResource(
                        if (kind == ArtworkKind.POSTER) R.string.artwork_unlock_poster
                        else R.string.artwork_unlock_backdrop,
                    ),
                    icon = R.drawable.ic_refresh,
                    variant = TvButtonVariant.Ghost,
                )
            }
        }
        VSpace(D.Md)
        when {
            loading -> TvText(
                text = stringResource(R.string.artwork_loading),
                style = T.Body2,
                color = C.Text2,
            )
            failed -> {
                TvText(
                    text = stringResource(R.string.artwork_failed),
                    style = T.Body2,
                    color = C.Text2,
                    maxLines = 3,
                )
                VSpace(D.Md)
                TvButton(
                    onClick = onRetry,
                    label = stringResource(R.string.artwork_retry),
                    icon = R.drawable.ic_refresh,
                    variant = TvButtonVariant.Ghost,
                )
            }
            options.isEmpty() -> TvText(
                text = stringResource(R.string.artwork_no_candidates),
                style = T.Body2,
                color = C.Text2,
                maxLines = 3,
            )
            else -> {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(D.Md),
                    contentPadding = PaddingValues(
                        start = D.FocusOverflowRoom,
                        top = 10.dp,
                        end = D.FocusOverflowRoom,
                        bottom = 10.dp,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusOverflowRoom(D.FocusOverflowRoom),
                ) {
                    itemsIndexed(options, key = { _, option -> option.url }) { index, option ->
                        ArtworkOptionCard(
                            option = option,
                            kind = kind,
                            isCurrent = option.url == currentUrl,
                            focusRequester = if (index == 0) firstFocus else null,
                            onClick = { onChoose(kind, option.url) },
                        )
                    }
                }
                TvText(
                    text = stringResource(R.string.artwork_choose_hint),
                    style = T.Caption,
                    color = C.Text3,
                    maxLines = 2,
                )
            }
        }
        VSpace(D.Md)
        Row(
            horizontalArrangement = Arrangement.spacedBy(D.Lg, Alignment.End),
            modifier = Modifier.fillMaxWidth(),
        ) {
            TvButton(
                onClick = onDismiss,
                label = stringResource(R.string.artwork_close),
                icon = R.drawable.ic_close,
                variant = TvButtonVariant.Ghost,
                focusRequester = closeFocus,
            )
        }
    }
    LaunchedEffect(loading, failed, kind, options.size) {
        if (loading) return@LaunchedEffect
        if (!failed && options.isNotEmpty()) {
            runCatching { firstFocus.requestFocus() }
        } else {
            runCatching { closeFocus.requestFocus() }
        }
    }
}

@Composable
private fun ArtworkOptionCard(
    option: ArtworkOption,
    kind: ArtworkKind,
    isCurrent: Boolean,
    focusRequester: FocusRequester?,
    onClick: () -> Unit,
) {
    val poster = kind == ArtworkKind.POSTER
    Box(
        modifier = Modifier
            .width(if (poster) 112.dp else 208.dp)
            .height(if (poster) 168.dp else 117.dp)
            // 焦点环必须挂在卡片节点上（同 RematchCandidateRow / CastCard），requester 走参数
            .focusRing(
                onClick = onClick,
                scale = 1.05f,
                shape = RoundedCornerShape(D.RadiusPoster),
                requester = focusRequester,
            )
            .clip(RoundedCornerShape(D.RadiusPoster))
            .background(C.placeholder(option.url)),
    ) {
        AsyncImage(
            model = option.url,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        if (isCurrent) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(D.Xs)
                    .background(C.Brand, RoundedCornerShape(D.RadiusTag))
                    .padding(horizontal = D.Sm, vertical = 2.dp),
            ) {
                TvText(
                    text = stringResource(R.string.artwork_current),
                    style = T.Micro,
                    color = C.Ink0,
                    maxLines = 1,
                )
            }
        }
    }
}
