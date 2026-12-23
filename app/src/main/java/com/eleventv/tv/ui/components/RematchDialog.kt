package com.eleventv.tv.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import androidx.compose.ui.res.stringResource
import com.eleventv.tv.R
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.scrape.ScrapeHit
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.design.focusRing
import androidx.compose.material3.Icon
import androidx.compose.ui.res.painterResource

/**
 * 重新匹配（错配纠正）弹窗。
 *
 * 自动刮削把同名片/剧选错了，重刮只会再选一遍同样的错。这个弹窗把候选摊开
 * 让用户挑正确那条，选完由调用方 [onPick] 走 `lockMatch` 写回并锁定
 * （[LibraryEntry.matchLocked]），后续全量/单条自动刮削会跳过这条。
 *
 * 候选已按相关性排序（含方案 A 的媒体类型 / 年份强校验）；当前自动匹配到的
 * 那条被放在最后（用户大概率正是要避开它）。
 *
 * **关键词搜索**（[onSearchKeyword]）：候选是文件名现算的阶梯词搜出来的，
 * 覆盖不了中英跨语言（「三体」搜不到 "Three-Body"）。搜索框输入的词交给
 * 调用方直接搜 TMDB，结果**替换**候选列表（不再合并），再点搜索框可重新
 * 调 [onRefresh] 回到自动候选。搜索中/空词时按钮禁用。
 *
 * ## 焦点
 * 打开时焦点落到第一张候选卡（[firstFocus]）。TV 上没有鼠标，若弹窗打开
 * 不给焦点，用户只能按 Back 逃出去。
 */
@Composable
fun RematchDialog(
    entry: LibraryEntry,
    candidates: List<ScrapeHit>,
    loading: Boolean,
    onPick: (ScrapeHit) -> Unit,
    onDismiss: () -> Unit,
    onSearchKeyword: (String) -> Unit,
    onRefresh: () -> Unit,
    onUnlock: (() -> Unit)? = null,
) {
    var keyword by remember { mutableStateOf("") }
    var searched by remember { mutableStateOf(false) }

    TvDialog(
        title = stringResource(R.string.rematch_title_fmt, entry.displayTitle),
        onDismiss = onDismiss,
        width = 560,
    ) {
        // 已锁定提示：允许用户直接改选新候选（自动替换锁定），也可以解除锁定回到自动匹配
        if (entry.matchLocked) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(D.Md),
            ) {
                TvText(
                    text = stringResource(R.string.rematch_locked_hint),
                    modifier = Modifier.weight(1f),
                    style = T.Caption,
                    color = C.Mint,
                    maxLines = 3,
                )
                if (onUnlock != null) {
                    TvButton(
                        onClick = onUnlock,
                        label = stringResource(R.string.detail_unlock_match),
                        icon = R.drawable.ic_refresh,
                        variant = TvButtonVariant.Ghost,
                    )
                }
            }
            VSpace(D.Md)
        }
        // 搜索行：候选列表的上方，任何状态都可用（网络故障时至少还能换词再试）
        if (!loading) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(D.Md),
            ) {
                TvTextField(
                    value = keyword,
                    onValueChange = { keyword = it },
                    modifier = Modifier.weight(1f),
                    placeholder = stringResource(R.string.rematch_search_ph),
                    onSubmit = {
                        val k = keyword.trim()
                        if (k.length >= 2) {
                            searched = true
                            onSearchKeyword(k)
                        }
                    },
                )
                if (searched) {
                    TvButton(
                        onClick = {
                            keyword = ""
                            searched = false
                            onRefresh()
                        },
                        label = stringResource(R.string.rematch_reset),
                        variant = TvButtonVariant.Ghost,
                    )
                }
            }
            VSpace(D.Md)
        }
        if (loading) {
            TvText(
                text = if (searched) {
                    stringResource(R.string.rematch_searching_fmt, keyword.trim())
                } else {
                    stringResource(R.string.rematch_loading)
                },
                style = T.Body2,
                color = C.Text2,
            )
        } else if (candidates.isEmpty()) {
            TvText(
                text = if (searched) {
                    stringResource(R.string.rematch_no_hits_fmt, keyword.trim())
                } else {
                    stringResource(R.string.rematch_no_candidates)
                },
                style = T.Body2,
                color = C.Text2,
            )
            VSpace(D.Md)
            TvButton(
                onClick = onDismiss,
                label = stringResource(R.string.common_ok),
                icon = R.drawable.ic_close,
                variant = TvButtonVariant.Ghost,
            )
        } else {
            TvText(
                text = stringResource(R.string.rematch_hint),
                style = T.Caption,
                color = C.Text3,
            )
            VSpace(D.Md)
            val firstFocus = remember { FocusRequester() }
            Column(
                verticalArrangement = Arrangement.spacedBy(D.Md),
            ) {
                candidates.forEachIndexed { index, hit ->
                    RematchCandidateRow(
                        hit = hit,
                        // 按条目实际记录的 tmdbId 标「当前匹配」，而不是假定最后一条就是它；
                        // 当前匹配不在候选里时不会误标
                        isCurrent = entry.tmdbId != null && hit.id == entry.tmdbId,
                        isFirst = index == 0,
                        focusRequester = if (index == 0) firstFocus else null,
                        onPick = { onPick(hit) },
                    )
                }
            }
            VSpace(D.Md)
            TvButton(
                onClick = onDismiss,
                label = stringResource(R.string.common_cancel),
                icon = R.drawable.ic_close,
                variant = TvButtonVariant.Ghost,
            )
            LaunchedEffect(candidates) {
                runCatching { firstFocus.requestFocus() }
            }
        }
    }
}

/**
 * 一条候选：小海报 + 标题 + 年份 + 评分。可聚焦，OK 直接选中。
 *
 * [isCurrent] 是「当前自动匹配到的那条」——把它放在候选末尾并加个灰标，
 * 让用户一眼看出「我现在就是选错了它」。
 */
@Composable
private fun RematchCandidateRow(
    hit: ScrapeHit,
    isCurrent: Boolean,
    isFirst: Boolean,
    focusRequester: FocusRequester?,
    onPick: () -> Unit,
) {
    val base = Modifier
        .fillMaxWidth()
        // 底色在焦点环之后：scale 只缩放后面的绘制，否则环会跟卡片脱开
        // requester 必须走 focusRing 的参数：外挂 .then(Modifier.focusRequester(..))
        // 与内部的 clickable 不在同一条焦点链上，requestFocus() 会静默失败
        .focusRing(
            onClick = onPick,
            scale = 1.03f,
            shape = RoundedCornerShape(D.RadiusWide),
            requester = focusRequester,
        )
        .background(C.Ink3, RoundedCornerShape(D.RadiusWide))
        .padding(D.Lg)

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = base,
    ) {
        Box(
            modifier = Modifier
                .width(54.dp)
                .height(81.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(C.placeholder(hit.id.toString())),
        ) {
            if (!hit.posterUrl.isNullOrBlank()) {
                AsyncImage(
                    model = hit.posterUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth() // fillMaxWidth 在此 54dp 容器内即占满
                        .height(81.dp),
                )
            }
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = D.Lg),
            verticalArrangement = Arrangement.spacedBy(D.Xs),
        ) {
            TvText(
                text = hit.title,
                style = T.Title2,
                color = C.Text1,
                maxLines = 1,
            )
            // 原名与译名不同时补一行，方便区分同名的不同版本（比如中英文片名混排时）
            val original = hit.originalTitle?.trim()
            if (!original.isNullOrBlank() && !original.equals(hit.title, ignoreCase = true)) {
                TvText(
                    text = original,
                    style = T.Caption,
                    color = C.Text3,
                    maxLines = 1,
                )
            }
            // buildList 的 lambda 里不调 stringResource：先在组合体里取好
            val kindLabel = if (hit.mediaType == "tv") {
                stringResource(R.string.kind_series)
            } else {
                stringResource(R.string.kind_movie)
            }
            val currentLabel = stringResource(R.string.rematch_current)
            val meta = buildList {
                hit.year?.let { add("$it") }
                hit.voteAverage?.takeIf { it > 0 }?.let { add(fmtScore(it)) }
                add(kindLabel)
                // 2.4.16：Bangumi 候选标出来源，避免与 TMDB 同名候选分不清
                if (hit.source != "TMDB") add(hit.source)
                if (isCurrent) add(currentLabel)
            }.joinToString(" · ")
            TvText(
                text = meta,
                style = T.Caption,
                color = if (isCurrent) C.Gold else C.Text3,
                maxLines = 1,
            )
        }
        if (isCurrent) {
            Icon(
                painter = painterResource(R.drawable.ic_check),
                contentDescription = null,
                tint = C.Gold,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}
