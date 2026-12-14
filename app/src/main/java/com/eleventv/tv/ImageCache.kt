package com.eleventv.tv

import android.content.Context
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.eleventv.tv.data.scrape.Http
import java.io.File

/**
 * 海报 / 背景图的 Coil 缓存配置。
 *
 * ## 为什么必须显式配磁盘缓存
 *
 * Coil 2.x 的磁盘缓存**默认是关的**（`ImageLoader` 只开了内存缓存）。后果是每次冷启动，
 * 首页十几张 + 每个剧集几十张海报都要重新走一遍网络并解码——电视上一页六列滚起来
 * 一顿一顿，主要来源就是这个，而不是 Compose 重组。挂上磁盘缓存后第二次启动直接从本地读。
 *
 * ## 尺寸怎么定的
 *
 * - 磁盘 256MB：一张 w500 海报约 40~80KB，256MB 能装三千多张，够覆盖一整个媒体库；
 *   再大就只是占用户存储，NAS 用户虽然不缺空间，但电视的 `/data` 分区并不宽裕。
 * - 内存 20%：Coil 默认 25%，这里略收到 20%——2GB 内存的机型要给 4K 解码器留余量，
 *   海报在列表里滚动时复用靠的是 LruCache 命中率，20% 已足够覆盖一屏几十张。
 *
 * ## 目录放在 cacheDir 的理由
 *
 * 系统在存储紧张时会自动清理 `cacheDir`，海报丢了能重新下，不算用户数据；
 * 放 `filesDir` 反而会被当成「不能动的东西」占着空间。
 */
object ImageCache {

    /** 磁盘缓存目录名（位于 `context.cacheDir` 下） */
    const val DIR_NAME = "image_cache"

    /** 磁盘缓存上限：256MB */
    const val DISK_MAX_BYTES = 256L * 1024 * 1024

    /** 内存缓存占应用可用内存（`ActivityManager.memoryClass`）的比例 */
    const val MEMORY_PERCENT = 0.20

    /**
     * 构建全局 ImageLoader。
     *
     * 与刮削共用同一个 OkHttp 客户端：海报域名和刮削接口走同一套 DoH 解析缓存，
     * 否则会出现「刮削拿到了海报地址、列表却一片灰」。
     */
    fun newImageLoader(context: Context): ImageLoader =
        ImageLoader.Builder(context)
            .okHttpClient { Http.client }
            .crossfade(true)
            .memoryCache {
                MemoryCache.Builder(context)
                    .maxSizePercent(MEMORY_PERCENT)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(context.cacheDir, DIR_NAME))
                    .maxSizeBytes(DISK_MAX_BYTES)
                    .build()
            }
            .build()
}
