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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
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
import coil.compose.AsyncImagePainter
import com.eleventv.tv.R
import com.eleventv.tv.data.model.ArtworkCandidates
import com.eleventv.tv.data.model.ArtworkKind
import com.eleventv.tv.data.model.ArtworkOption
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.StillCandidates
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.design.focusOverflowRoom
import com.eleventv.tv.ui.design.focusRing

/** 弹窗内的候选类型页：海报 / 背景图 / 单集剧照（2.4.2）。 */
private enum class ArtworkTab { POSTER, BACKDROP, STILL }

/**
 * 更换海报 / 背景图 / 单集剧照弹窗（2.4.1 / 2.4.2）。
 *
 * 只做「从刮削源候选里挑一张并锁定」：不提供上传/本地图库，也不下载图片。
 * - 上方切换「海报 / 背景图 / 单集剧照」；当前使用的那张始终排第一并带「当前」角标；
 * - 单集剧照页先横向选季/集，再挑该集候选剧照（剧集条目才有）；
 * - 点任一张调用对应回写并锁定（后续自动刮削 / NFO 导入不再覆盖该类图片）；
 * - 已锁定时提供「解除…锁定」按钮（回调传 null）：只清锁、保留当前图片；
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
    stillFileId: String? = null,
    stillCandidates: StillCandidates? = null,
    stillLoading: Boolean = false,
    onSelectStillFile: (String) -> Unit = {},
    onChooseStill: (String, String?) -> Unit = { _, _ -> },
    onRetryStill: () -> Unit = {},
) {
    val episodes = remember(entry.id, entry.kind, entry.files) {
        if (entry.kind == MediaKind.MOVIE) {
            emptyList()
        } else {
            entry.files.distinctBy { it.id }
                .sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }, { it.fileName }))
        }
    }
    val multiSeason = remember(episodes) {
        episodes.map { it.seasonNumber }.distinct().size > 1
    }
    val selectedStill = episodes.firstOrNull { it.id == stillFileId } ?: episodes.firstOrNull()
    var tab by remember(entry.id) { mutableStateOf(ArtworkTab.POSTER) }
    val activeTab = if (tab == ArtworkTab.STILL && episodes.isEmpty()) ArtworkTab.POSTER else tab

    val posters = candidates?.posters.orEmpty()
    val backdrops = candidates?.backdrops.orEmpty()
    val stills = stillCandidates?.options.orEmpty()
    val stillTab = activeTab == ArtworkTab.STILL
    val posterTab = activeTab == ArtworkTab.POSTER
    val options = when (activeTab) {
        ArtworkTab.POSTER -> posters
        ArtworkTab.BACKDROP -> backdrops
        ArtworkTab.STILL -> stills
    }
    val currentUrl = when (activeTab) {
        ArtworkTab.POSTER -> candidates?.posterUrl ?: entry.posterUrl
        ArtworkTab.BACKDROP -> candidates?.backdropUrl ?: entry.backdropUrl
        ArtworkTab.STILL -> stillCandidates?.currentUrl ?: selectedStill?.stillUrl
    }
    val locked = when (activeTab) {
        ArtworkTab.POSTER -> candidates?.posterLocked ?: entry.posterLocked
        ArtworkTab.BACKDROP -> candidates?.backdropLocked ?: entry.backdropLocked
        ArtworkTab.STILL -> stillCandidates?.locked ?: selectedStill?.stillLocked ?: false
    }
    val failed = if (stillTab) stillCandidates?.fetchFailed == true else candidates?.fetchFailed == true
    val activeLoading = if (stillTab) stillLoading else loading
    val firstFocus = remember(activeTab) { FocusRequester() }
    val closeFocus = remember { FocusRequester() }
    // 2.4.5：当前页里已判定加载失败的候选（进程级失败记录 + 重组订阅）。只要有失败卡，
    // 底部给一句说明，让用户知道是「图源挂了」而不是还在加载或应用坏了。
    val failedUrls = remember(activeTab, options) { mutableStateListOf<String>() }
    // 卡片重试 / 加载成功时同步移除失败记录（2.4.10 审查 P3-15：不再常驻 1.5s 轮询）
    val failedImageCount = failedUrls.size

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
                selected = posterTab,
                onClick = { tab = ArtworkTab.POSTER },
            )
            TVFilterChip(
                label = stringResource(R.string.artwork_tab_backdrop_fmt, backdrops.size),
                selected = activeTab == ArtworkTab.BACKDROP,
                onClick = { tab = ArtworkTab.BACKDROP },
            )
            if (episodes.isNotEmpty()) {
                TVFilterChip(
                    label = stringResource(R.string.artwork_tab_still),
                    selected = stillTab,
                    onClick = { tab = ArtworkTab.STILL },
                )
            }
        }
        VSpace(D.Md)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(D.Md),
            modifier = Modifier.fillMaxWidth(),
        ) {
            val hintRes = when {
                stillTab -> if (locked) R.string.artwork_still_locked_hint else R.string.artwork_still_unlocked_hint
                else -> if (locked) R.string.artwork_locked_hint else R.string.artwork_unlocked_hint
            }
            TvText(
                text = stringResource(hintRes),
                style = T.Caption,
                color = if (locked) C.Mint else C.Text3,
                maxLines = 3,
                modifier = Modifier.weight(1f),
            )
            if (locked) {
                val unlockLabelRes = when (activeTab) {
                    ArtworkTab.POSTER -> R.string.artwork_unlock_poster
                    ArtworkTab.BACKDROP -> R.string.artwork_unlock_backdrop
                    ArtworkTab.STILL -> R.string.artwork_unlock_still
                }
                TvButton(
                    onClick = {
                        if (stillTab) {
                            selectedStill?.let { onChooseStill(it.id, null) }
                        } else {
                            onChoose(
                                if (posterTab) ArtworkKind.POSTER else ArtworkKind.BACKDROP,
                                null,
                            )
                        }
                    },
                    label = stringResource(unlockLabelRes),
                    icon = R.drawable.ic_refresh,
                    variant = TvButtonVariant.Ghost,
                )
            }
        }
        VSpace(D.Md)
        if (stillTab) {
            // 单集选择：横向剧集胶囊（多季带 SxxExx 前缀，特别篇 Sp，与选集卡号口径一致）
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(D.Sm),
                contentPadding = PaddingValues(
                    start = D.FocusOverflowRoom,
                    top = 6.dp,
                    end = D.FocusOverflowRoom,
                    bottom = 6.dp,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusOverflowRoom(D.FocusOverflowRoom),
            ) {
                items(episodes, key = { it.id }) { file ->
                    TVFilterChip(
                        label = stillChipLabel(file, multiSeason),
                        selected = file.id == selectedStill?.id,
                        onClick = { onSelectStillFile(file.id) },
                    )
                }
            }
            VSpace(D.Sm)
        }
        when {
            activeLoading -> TvText(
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
                    onClick = { if (stillTab) onRetryStill() else onRetry() },
                    label = stringResource(R.string.artwork_retry),
                    icon = R.drawable.ic_refresh,
                    variant = TvButtonVariant.Ghost,
                )
            }
            options.isEmpty() -> TvText(
                text = stringResource(
                    if (stillTab) R.string.artwork_no_stills else R.string.artwork_no_candidates,
                ),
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
                            kind = activeTab.toArtworkKind(),
                            isCurrent = option.url == currentUrl,
                            focusRequester = if (index == 0) firstFocus else null,
                            onLoadFailed = { url ->
                                if (url !in failedUrls) failedUrls.add(url)
                            },
                            onLoadSuccess = { url -> failedUrls.remove(url) },
                            onRetry = { url -> failedUrls.remove(url) },
                            onClick = {
                                if (stillTab) {
                                    selectedStill?.let { onChooseStill(it.id, option.url) }
                                } else {
                                    onChoose(activeTab.toArtworkKind(), option.url)
                                }
                            },
                        )
                    }
                }
                TvText(
                    text = stringResource(R.string.artwork_choose_hint),
                    style = T.Caption,
                    color = C.Text3,
                    maxLines = 2,
                )
                if (failedImageCount > 0) {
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
    LaunchedEffect(activeTab, activeLoading, failed, options.size) {
        if (activeLoading) return@LaunchedEffect
        if (!failed && options.isNotEmpty()) {
            runCatching { firstFocus.requestFocus() }
        } else {
            runCatching { closeFocus.requestFocus() }
        }
    }
}

private fun ArtworkTab.toArtworkKind(): ArtworkKind = when (this) {
    ArtworkTab.POSTER -> ArtworkKind.POSTER
    ArtworkTab.BACKDROP -> ArtworkKind.BACKDROP
    ArtworkTab.STILL -> ArtworkKind.EPISODE_STILL
}

/** 集号胶囊文字：与 [com.eleventv.tv.data.repo.episodeLabel] 的集号段一致（不含标题）。 */
private fun stillChipLabel(file: MediaFile, multiSeason: Boolean): String {
    val withSeason = multiSeason || file.seasonNumber > 1
    // 2.4.19：一文件多集写成范围（E1-2 / S1E1-2 / SP1-2）
    val range = file.episodeTo?.takeIf { it > file.episodeNumber }?.let { "-$it" }.orEmpty()
    return when {
        file.episodeNumber == 0 -> if (withSeason) "S${file.seasonNumber}Sp" else "Sp"
        // 2.4.18：第 0 季是特别篇，用 SP 前缀，和 episodeLabel 口径一致
        file.seasonNumber == 0 -> "SP${file.episodeNumber}$range"
        withSeason -> "S${file.seasonNumber}E${file.episodeNumber}$range"
        else -> "E${file.episodeNumber}$range"
    }
}

/**
 * 本进程内加载失败过的候选图片 URL（2.4.5）。
 *
 * 某张 Fanart 等外部图源地址在当前网络不可达时，Coil 的请求会先经历 DNS/TLS/超时
 * 才失败；记住失败地址后，同一个 URL 在其它条目弹窗里直接显示「图片无法加载」占位，
 * 不再每张卡都重新等一次超时。不落盘、不做永久黑名单：点击占位卡可重新加载并移除记录。
 *
 * 纯 Kotlin 对象（不依赖 Compose/Android），JVM 单测可直接验证淘汰与重试语义；
 * 上限 [MAX_FAILED_ARTWORK_URLS] 条，超出淘汰最早记录。
 */
internal object ArtworkLoadFailures {
    /** 最多记住多少条失败地址（进程级，按插入顺序淘汰） */
    const val MAX_FAILED_ARTWORK_URLS = 256

    /**
     * 失败记忆有效期（2.4.10 审查 P2-4）：超过后自动视为未失败并重新发起加载。
     * 此前是进程级永久记忆，一次网络抖动后整个进程内所有候选图都显示「无法加载」。
     */
    const val TTL_MS = 60_000L

    /** 可注入时钟（单测用）；生产用墙钟，失败记忆只做 UI 优化，不受时钟回拨影响正确性 */
    @Volatile
    internal var clock: () -> Long = { System.currentTimeMillis() }

    private val entries = object : java.util.LinkedHashMap<String, Long>(16, 0.75f, false) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Long>?,
        ): Boolean = size > MAX_FAILED_ARTWORK_URLS
    }

    fun contains(url: String): Boolean = synchronized(entries) {
        val failedAt = entries[url] ?: return false
        if (clock() - failedAt > TTL_MS) {
            entries.remove(url)
            false
        } else {
            true
        }
    }

    fun mark(url: String) {
        synchronized(entries) {
            // 先删再插，让「重试过又失败」的地址排到最新，不因仍是错误状态提前被淘汰
            entries.remove(url)
            entries[url] = clock()
        }
    }

    fun clear(url: String) {
        synchronized(entries) { entries.remove(url) }
    }

    fun clearAll() {
        synchronized(entries) { entries.clear() }
    }

    /** 当前记录数（供单测/诊断使用） */
    fun size(): Int = synchronized(entries) { entries.size }
}

/**
 * 候选图片卡片（2.4.1 / 2.4.2 共用；系列封面弹窗也复用它）。
 * 海报 2:3（112×168dp），背景图/单集剧照 16:9（208×117dp）。
 *
 * 2.4.5：图片加载失败时不再只显示一块空白占位底色——在卡片上明确提示「图片无法加载」，
 * 点击占位卡可重试（移除失败记录后 Coil 重新拉取）；这样外部图源（如 Fanart CDN）
 * 在当前网络不可达时，用户能一眼区分「图源挂了」和「图片还在加载」。
 */
@Composable
internal fun ArtworkOptionCard(
    option: ArtworkOption,
    kind: ArtworkKind,
    isCurrent: Boolean,
    focusRequester: FocusRequester?,
    onClick: () -> Unit,
    onLoadFailed: (String) -> Unit = {},
    onLoadSuccess: (String) -> Unit = {},
    onRetry: (String) -> Unit = {},
) {
    val poster = kind == ArtworkKind.POSTER
    // 失败记录是跨弹窗的进程级状态；用 state 驱动重组，Coil 状态变化会触发
    var failed by remember(option.url) { mutableStateOf(ArtworkLoadFailures.contains(option.url)) }
    // 本地重试代数：非 0 时拼成带 #retry 的请求键，让 Coil 忽略上一次的错误结果重新请求
    // （Coil 对相同 URL 会缓存失败结果，不换 key 点「重试」不会重新发请求）。
    var retryToken by remember(option.url) { mutableStateOf(0) }
    val requestModel = if (retryToken == 0) option.url else "${option.url}#eleventv-retry=$retryToken"
    Box(
        modifier = Modifier
            .width(if (poster) 112.dp else 208.dp)
            .height(if (poster) 168.dp else 117.dp)
            // 焦点环必须挂在卡片节点上（同 RematchCandidateRow / CastCard），requester 走参数
            .focusRing(
                onClick = {
                    // 2.4.5：失败占位卡点击 = 重试加载（清掉失败记录 + 换请求键），不改变选择；
                    // 有效卡片走原回调。
                    if (failed || ArtworkLoadFailures.contains(option.url)) {
                        ArtworkLoadFailures.clear(option.url)
                        retryToken += 1
                        failed = false
                        onRetry(option.url)
                    } else {
                        onClick()
                    }
                },
                scale = 1.05f,
                shape = RoundedCornerShape(D.RadiusPoster),
                requester = focusRequester,
            )
            .clip(RoundedCornerShape(D.RadiusPoster))
            .background(C.placeholder(option.url)),
    ) {
        if (!failed) {
            AsyncImage(
                model = requestModel,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                onState = { state ->
                    if (state is AsyncImagePainter.State.Error) {
                        ArtworkLoadFailures.mark(option.url)
                        failed = true
                        onLoadFailed(option.url)
                    } else if (state is AsyncImagePainter.State.Success) {
                        ArtworkLoadFailures.clear(option.url)
                        failed = false
                        onLoadSuccess(option.url)
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            // 失败占位：明确文字提示（点击由外层 focusRing 统一处理为重试，内层不再挂 clickable，
            // 否则会和焦点节点抢 OK 键）。
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.fillMaxSize(),
            ) {
                TvText(
                    text = stringResource(R.string.artwork_image_unavailable),
                    style = T.Micro,
                    color = C.Text3,
                    maxLines = 2,
                )
            }
        }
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
