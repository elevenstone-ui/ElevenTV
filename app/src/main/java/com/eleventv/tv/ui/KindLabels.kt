package com.eleventv.tv.ui

import androidx.annotation.StringRes
import com.eleventv.tv.R
import com.eleventv.tv.data.iptv.IptvTab
import com.eleventv.tv.data.model.Decoder
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.search.SortMode

/**
 * 枚举的展示名一律走资源，UI 层不许直接读 `MediaKind.label`。
 *
 * 数据层那几个中文 `label` 仍保留：刮削关键词、日志、`title` 归一化都在用它，
 * 换成资源会让数据层依赖 UI。界面要显示时用下面这些 `labelRes`。
 */
@get:StringRes
val MediaKind.labelRes: Int
    get() = when (this) {
        MediaKind.MOVIE -> R.string.kind_movie
        MediaKind.SERIES -> R.string.kind_series
        MediaKind.ANIME -> R.string.kind_anime
        MediaKind.VARIETY -> R.string.kind_variety
        MediaKind.DOCUMENTARY -> R.string.kind_documentary
    }

@get:StringRes
val SortMode.labelRes: Int
    get() = when (this) {
        SortMode.LATEST_ADDED -> R.string.search_sort_latest_added
        SortMode.LATEST_RELEASE -> R.string.search_sort_latest_release
        SortMode.RATING -> R.string.search_sort_rating
    }

/** 直播左栏三个栏目名。同上：`IptvTab.label` 是数据层中文，UI 只读这个。 */
@get:StringRes
val IptvTab.labelRes: Int
    get() = when (this) {
        IptvTab.FAVORITES -> R.string.live_tab_favorites
        IptvTab.DOMESTIC -> R.string.common_domestic
        IptvTab.WORLD -> R.string.common_world
    }

@get:StringRes
val TitleSort.labelRes: Int
    get() = when (this) {
        TitleSort.AddedDesc -> R.string.sort_added
        TitleSort.TitleAsc -> R.string.sort_title
        TitleSort.RatingDesc -> R.string.sort_rating
    }

/** 解码档位名。`Decoder.label` 是数据层中文，播放器状态面板只读这个。 */
@get:StringRes
val Decoder.labelRes: Int
    get() = when (this) {
        Decoder.Auto -> R.string.decoder_auto
        Decoder.Hardware -> R.string.decoder_hardware
        Decoder.Software -> R.string.decoder_software
    }
