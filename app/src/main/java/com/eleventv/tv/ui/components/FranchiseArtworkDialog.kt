package com.eleventv.tv.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.eleventv.tv.R
import com.eleventv.tv.data.model.ArtworkCandidates
import com.eleventv.tv.data.model.ArtworkKind
import kotlinx.coroutines.delay
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.design.focusOverflowRoom

/**
 * 「系列」封面选择弹窗（2.4.2）。
 *
 * 与详情页 [ArtworkDialog] 同一套「候选 + 当前角标 + 锁定/解锁」交互，只提供单类图片
 * （系列在「系列」页只有封面卡）。候选来自 TMDB 系列封面及系列内各部电影已有海报，
 * 选中后同步写入该系列全部电影条目并锁定；解锁回到「最近添加且有海报的电影」默认。
 */
@Composable
fun FranchiseArtworkDialog(
    name: String,
    candidates: ArtworkCandidates?,
    loading: Boolean,
    onChoose: (String?) -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val options = candidates?.posters.orEmpty()
    val currentUrl = candidates?.posterUrl
    val locked = candidates?.posterLocked == true
    val failed = candidates?.fetchFailed == true
    val firstFocus = remember { FocusRequester() }
    val closeFocus = remember { FocusRequester() }
    // 2.4.5：加载失败的候选卡（同 ArtworkDialog，点失败卡只重试加载、不选中）
    val failedUrls = remember(options) { mutableStateListOf<String>() }
    LaunchedEffect(options) {
        while (true) {
            delay(1500)
            if (failedUrls.isNotEmpty()) {
                failedUrls.removeAll { !ArtworkLoadFailures.contains(it) }
            }
        }
    }

    TvDialog(
        title = stringResource(R.string.artwork_title_fmt, name),
        onDismiss = onDismiss,
        width = 800,
    ) {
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
                    onClick = { onChoose(null) },
                    label = stringResource(R.string.artwork_unlock_poster),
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
                            kind = ArtworkKind.POSTER,
                            isCurrent = option.url == currentUrl,
                            focusRequester = if (index == 0) firstFocus else null,
                            onLoadFailed = { url -> if (url !in failedUrls) failedUrls.add(url) },
                            onClick = { onChoose(option.url) },
                        )
                    }
                }
                TvText(
                    text = stringResource(R.string.artwork_choose_hint),
                    style = T.Caption,
                    color = C.Text3,
                    maxLines = 2,
                )
                if (failedUrls.isNotEmpty()) {
                    TvText(
                        text = stringResource(R.string.artwork_image_unavailable_hint),
                        style = T.Caption,
                        color = C.Text3,
                        maxLines = 3,
                    )
                }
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
    LaunchedEffect(loading, failed, options.size) {
        if (loading) return@LaunchedEffect
        if (!failed && options.isNotEmpty()) {
            runCatching { firstFocus.requestFocus() }
        } else {
            runCatching { closeFocus.requestFocus() }
        }
    }
}
