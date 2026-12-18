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
     * 列表海报卡请求用的 TMDB 档位（2.2.30 / 性能路线图 S3）。
     *
     * 120×180dp 卡片在 2x 屏约 240×360px，w342 足够清晰；比 w500 少约三到五成流量与磁盘占用。
     */
    const val CARD_POSTER_SIZE = "w342"

    /** 匹配 TMDB 图片路径中的尺寸段（/t/p/w500/、/t/p/original/ 等），保留反代前缀与文件名 */
    private val TMDB_SIZE_SEGMENT = Regex("""(/t/p/)(?:w\d+|original)(/)""")

    /**
     * 供列表海报卡使用：把 TMDB 图片 URL 的尺寸档位收敛到 [CARD_POSTER_SIZE]。
     *
     * 只改请求 URL，不动媒体库里存的原始地址（详情大图 / 首页背景仍用原档位，也不要求全库重刮）；
     * 自建图片反代前缀（`.../t/p/w500/xxx.jpg`）同样生效；豆瓣等非 TMDB 地址原样返回。
     */
    fun cardPosterUrl(url: String): String {
        if (!url.contains("/t/p/")) return url
        return TMDB_SIZE_SEGMENT.replace(url) { m ->
            m.groupValues[1] + CARD_POSTER_SIZE + m.groupValues[2]
        }
    }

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

    /** 磁盘缓存目录（`context.cacheDir/image_cache`） */
    fun diskDir(context: Context): File = File(context.cacheDir, DIR_NAME)

    /**
     * 磁盘缓存当前占用。
     *
     * 优先用 Coil 的 `diskCache.size`：它按 journal 里的有效条目统计，不把 journal 自身
     * （几十到几百 KB）算进占用，清理后能如实归零；拿不到 loader 时才退回递归删目录统计。
     */
    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    fun diskUsageBytes(context: Context): Long {
        val loader = runCatching { coil.Coil.imageLoader(context) }.getOrNull()
        val size = runCatching { loader?.diskCache?.size }.getOrNull()
        return size ?: dirBytes(diskDir(context))
    }

    /** 纯文件遍历，拆出来方便单测用临时目录验证（不依赖 Android Context） */
    internal fun dirBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        return dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
    }

    /** 字节数转可读文本（1024 进制；设置页显示缓存占用用） */
    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1024L * 1024 * 1024 -> String.format(java.util.Locale.US, "%.1f GB", safe / (1024.0 * 1024 * 1024))
            safe >= 1024L * 1024 -> String.format(java.util.Locale.US, "%.1f MB", safe / (1024.0 * 1024))
            safe >= 1024L -> String.format(java.util.Locale.US, "%.1f KB", safe / 1024.0)
            else -> "$safe B"
        }
    }

    /**
     * 清空图片缓存（内存 + 磁盘）。
     *
     * 走 Coil 自己的 `clear()` 而不是直接删目录：磁盘缓存有 journal，
     * 绕过它删文件会让后续读写对不上账。只有在拿不到 loader（测试/异常）时才退回删目录。
     */
    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    fun clear(context: Context) {
        val loader = runCatching { coil.Coil.imageLoader(context) }.getOrNull()
        runCatching { loader?.memoryCache?.clear() }
        val disk = loader?.diskCache
        if (disk != null) {
            runCatching { disk.clear() }
        } else {
            runCatching { diskDir(context).deleteRecursively() }
        }
    }
}
