package com.eleventv.tv.ui

import com.eleventv.tv.data.model.MediaFile
import java.util.Locale

/**
 * 技术信息面板的一行。
 *
 * [value] 一定是**真实读到**的值。规范 3.3 要求「无法读取就显示未知或不展示，
 * 不得伪造规格」，所以这里没有「分辨率解析中」「编码未知」这类占位文案：
 * 读不到的行根本不会出现在列表里。
 */
data class TechFact(val label: String, val value: String)

/**
 * 从真实文件信息推导详情页的技术面板（纯函数）。
 *
 * ## 为什么只能做到这几项
 *
 * [MediaFile] 里能拿到的只有文件大小、时长、文件名、`quality` 文本和所属共享。
 * 分辨率、视频编码、帧率、码率、HDR 具体格式、音频编码、声道这些字段在扫描阶段
 * 就没有解析过——Media3 只有真正播放时才拿得到 TrackInfo。所以这里不画它们，
 * 而不是画一排「未知」把面板填满。
 *
 * 以后要补，正确路径是在播放器里采集 TrackInfo 并缓存，不是在这里猜文件名。
 */
object TechFacts {

    /**
     * 面板内容。
     *
     * @param serverName 媒体来源的服务器名；拿不到就不显示这一行
     */
    fun panel(files: List<MediaFile>, serverName: String? = null): List<TechFact> {
        if (files.isEmpty()) return emptyList()
        val facts = mutableListOf<TechFact>()

        // 剧集条目一部可能几十个文件，先说清楚「这是几个文件」，后面的数字才有意义
        if (files.size > 1) facts += TechFact("文件", "${files.size} 个")

        files.sumOf { it.sizeBytes }.takeIf { it > 0L }?.let {
            facts += TechFact(if (files.size > 1) "合计大小" else "文件大小", size(it))
        }

        // 时长按「第一个有时长的文件」算：电影就是正片，剧集是单集。
        // 不把全剧所有集加起来——那个数字（几十小时）对用户没有意义
        files.firstOrNull { it.durationMs > 0L }?.let {
            facts += TechFact(if (files.size > 1) "单集时长" else "时长", duration(it.durationMs))
        }

        container(files)?.let { facts += TechFact("容器", it) }

        files.firstNotNullOfOrNull { it.quality?.takeIf { q -> q.isNotBlank() } }
            ?.let { facts += TechFact("画质", it) }

        serverName?.takeIf { it.isNotBlank() }?.let { facts += TechFact("媒体来源", it) }

        return facts
    }

    /** 1.0 GB / 512 MB / 800 KB / 900 B。用 1024 进制会让「8.0 GB」和系统显示的容量对不上 */
    fun size(bytes: Long): String = when {
        bytes >= 1_000_000_000L -> oneDecimal(bytes / 1_000_000_000.0) + " GB"
        bytes >= 1_000_000L -> (bytes / 1_000_000L).toString() + " MB"
        bytes >= 1_000L -> (bytes / 1_000L).toString() + " KB"
        else -> "$bytes B"
    }

    /** 2 小时 46 分 / 45 分钟。不足一分钟按 0 分钟，不写「不到一分钟」 */
    fun duration(ms: Long): String {
        val totalMinutes = (ms / 60_000L).coerceAtLeast(0L)
        val hours = totalMinutes / 60L
        val minutes = totalMinutes % 60L
        return when {
            hours > 0L && minutes > 0L -> "$hours 小时 $minutes 分"
            hours > 0L -> "$hours 小时"
            else -> "$minutes 分钟"
        }
    }

    /**
     * 容器格式：取扩展名大写。
     *
     * 一个剧集里混着 mkv 和 mp4 时返回 null，不写「MKV / MP4」——那既不是一种格式，
     * 也占掉一整行。混装时用户更该关心的是「为什么混装」，不是这个标签。
     */
    fun container(files: List<MediaFile>): String? {
        val extensions = files
            .map { it.fileName.substringAfterLast('.', "") }
            .filter { it.isNotBlank() }
            .map { it.uppercase(Locale.US) }
            .distinct()
        return extensions.singleOrNull()
    }

    private fun oneDecimal(value: Double): String = String.format(Locale.US, "%.1f", value)
}
