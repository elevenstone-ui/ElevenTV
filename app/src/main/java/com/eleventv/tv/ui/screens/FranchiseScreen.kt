package com.eleventv.tv.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.eleventv.tv.R
import com.eleventv.tv.data.model.Franchise
import com.eleventv.tv.data.model.ImageSet
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.RemoteImage
import com.eleventv.tv.data.model.TitleSummary
import com.eleventv.tv.ui.components.StateView
import com.eleventv.tv.ui.components.TvButton
import com.eleventv.tv.ui.components.TvButtonVariant
import com.eleventv.tv.ui.components.TvPosterGrid
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T

/**
 * 「系列」分类页：把电影里的系列（哈利波特、异形、复仇者联盟…）归到一起。
 *
 * 数据来自 [com.eleventv.tv.data.repo.ElevenRepository.franchises]（按 [LibraryEntry.franchise]
 * 分组的电影系列）。每个系列是一张入口卡：名称 + 片数 + 代表海报。
 *
 * 系列不是 [MediaKind]（它跨在「电影」之上、按系列名组织），所以单独一个入口，
 * 不塞进 [BrowseScreen]。点进某系列后跳到 [franchiseName] 对应的详情页。
 */
@Composable
fun FranchiseScreen(
    franchises: List<Franchise>,
    onOpenFranchise: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    focusId: String? = null,
    onFocusHandled: () -> Unit = {},
) {
    // 把系列入口转成 TitleSummary，直接复用 TvPosterGrid + PosterCard：
    // 名称当标题、片数当副标题、代表海报当封面。id 用「f::<系列名>」保证不与真实条目冲突。
    // map 的 lambda 不是 composable，文案模板先在这里取好
    val countFmt = stringResource(R.string.franchise_subtitle)
    val cards = franchises.map { f ->
        TitleSummary(
            id = "franchise::" + f.name,
            title = f.name,
            subtitle = countFmt.format(f.count),
            images = ImageSet(poster = f.posterUrl?.let { RemoteImage(url = it) }),
            kind = MediaKind.MOVIE,
        )
    }
    val restoredId = focusId?.takeIf { it in cards.map { c -> c.id } }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(C.Ink0),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(D.Lg),
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = D.ScreenPaddingX, end = D.ScreenPaddingX, top = D.Xl, bottom = D.Md),
        ) {
            TvText(stringResource(R.string.franchise_title), style = T.PageTitle, color = C.Text1)
            Box(Modifier.padding(top = D.Md)) {
                TvText(
                    text = stringResource(R.string.franchise_count, franchises.size),
                    style = T.Caption,
                    color = C.Text3,
                )
            }
            Box(Modifier.weight(1f))
            TvButton(
                onClick = onBack,
                label = stringResource(R.string.common_home),
                icon = R.drawable.ic_home,
                variant = TvButtonVariant.Ghost,
            )
        }

        if (franchises.isEmpty()) {
            StateView(
                title = stringResource(R.string.franchise_empty_title),
                description = stringResource(R.string.franchise_empty_desc),
                iconRes = R.drawable.ic_library,
                action = {
                    TvButton(
                        onClick = onBack,
                        label = stringResource(R.string.browse_action_back_home),
                        icon = R.drawable.ic_chevron_left,
                        variant = TvButtonVariant.Primary,
                    )
                },
            )
        } else {
            VSpace(D.Sm)
            TvPosterGrid(
                items = cards,
                onItemClick = { summary ->
                    // 剥掉前缀取回系列名
                    onOpenFranchise(summary.id.removePrefix("franchise::"))
                },
                modifier = Modifier.weight(1f),
                focusId = restoredId,
                onFocusHandled = onFocusHandled,
            )
        }
    }
}

/** 某系列下的全部电影（复用 BrowseScreen 的海报墙布局，标题换成系列名）。 */
@Composable
fun FranchiseDetailScreen(
    name: String,
    count: Int,
    items: List<TitleSummary>,
    onOpenTitle: (TitleSummary) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    focusId: String? = null,
    onFocusHandled: () -> Unit = {},
    /** 系列封面是否手动锁定（2.4.2），显示提示胶囊 */
    posterLocked: Boolean = false,
    /** 更换系列封面（2.4.2）：打开候选弹窗 */
    onOpenArtwork: () -> Unit = {},
) {
    var autoFocus by remember(name) { mutableStateOf(true) }

    // 空结果页没有列表接收焦点：把「待恢复的焦点」消费掉，避免残留
    LaunchedEffect(items.isEmpty()) {
        if (items.isEmpty()) onFocusHandled()
    }

    val restoredId = focusId?.takeIf { id -> items.any { it.id == id } }
    val firstId = items.firstOrNull()?.id

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(C.Ink0),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(D.Lg),
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = D.ScreenPaddingX, end = D.ScreenPaddingX, top = D.Xl, bottom = D.Md),
        ) {
            TvText(name, style = T.PageTitle, color = C.Text1, maxLines = 1)
            Box(Modifier.padding(top = D.Md)) {
                TvText(
                    text = stringResource(R.string.franchise_subtitle, count),
                    style = T.Caption,
                    color = C.Text3,
                    maxLines = 1,
                )
            }
            if (posterLocked) {
                Box(
                    modifier = Modifier
                        .background(C.Mint.copy(alpha = 0.16f), RoundedCornerShape(D.RadiusTag))
                        .padding(horizontal = D.Sm, vertical = 2.dp),
                ) {
                    TvText(
                        stringResource(R.string.detail_artwork_locked),
                        style = T.Micro,
                        color = C.Mint,
                    )
                }
            }
            Box(Modifier.weight(1f))
            TvButton(
                onClick = onOpenArtwork,
                label = stringResource(R.string.detail_artwork),
                icon = R.drawable.ic_image,
                variant = TvButtonVariant.Ghost,
            )
            TvButton(
                onClick = onBack,
                label = stringResource(R.string.common_back),
                icon = R.drawable.ic_chevron_left,
                variant = TvButtonVariant.Ghost,
            )
        }

        if (items.isEmpty()) {
            StateView(
                title = stringResource(R.string.franchise_group_empty_title, name),
                description = stringResource(R.string.franchise_group_empty_desc),
                iconRes = R.drawable.ic_library,
                action = {
                    TvButton(
                        onClick = onBack,
                        label = stringResource(R.string.common_back),
                        icon = R.drawable.ic_chevron_left,
                        variant = TvButtonVariant.Primary,
                    )
                },
            )
        } else {
            VSpace(D.Sm)
            TvPosterGrid(
                items = items,
                onItemClick = onOpenTitle,
                modifier = Modifier.weight(1f),
                focusId = restoredId ?: if (autoFocus) firstId else null,
                onFocusHandled = {
                    autoFocus = false
                    onFocusHandled()
                },
                // 本页没有顶部导航栏：不挂内容入口，首行按↑走空间导航回到顶栏控件（B-07）
                attachContentEntry = false,
            )
        }
    }
}
