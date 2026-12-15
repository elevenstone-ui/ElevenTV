package com.eleventv.tv.ui

import android.content.res.Resources
import androidx.annotation.StringRes
import com.eleventv.tv.R
import com.eleventv.tv.data.model.MediaFile
import java.util.Locale

/**
 * 技术信息面板的一行。
 *
 * [labelRes] 是标签的资源 id（文件 / 时长 / 容器 …），由 UI 层 `stringResource` 解析；
 * [value] 一定是**真实读到**的值。规范 3.3 要求「无法读取就显示未知或不展示，
 * 不得伪造规格」，所以这里没有「分辨率解析中」「编码未知」这类占位文案：
 * 读不到的行根本不会出现在列表里。
 */
data class TechFact(@StringRes val labelRes: Int, val value: String)

/**
 * 技术面板里需要按语言拼的文案。
 *
 * `TechFacts` 是纯函数对象（无 Context），而「3 个」「2 小时 46 分」这类写法随语言变。
 * 用接口注入：运行期由 [Resources] 实现（[TechStrings.of]），JVM 单测传一个纯 Kotlin
 * 的中文实现即可，不必为了测试引入 Robolectric。
 */
interface TechStrings {

    /** 剧集条目的文件数量，如「3 个」/「3 files」（只在多文件时用，n ≥ 2） */
    fun filesCount(n: Int): String

    /** 时长，如「2 小时 46 分」/「2 h 46 min」 */
    fun duration(ms: Long): String

    companion object {
        /** 运行期实现：所有文案取自 String Resources */
        fun of(res: Resources): TechStrings = object : TechStrings {
            override fun filesCount(n: Int): String =
                res.getString(R.string.tech_files_count_fmt, n)

            override fun duration(ms: Long): String {
                val totalMinutes = (ms / 60_000L).coerceAtLeast(0L)
                val hours = totalMinutes / 60L
                val minutes = totalMinutes % 60L
                return when {
                    hours > 0L && minutes > 0L ->
                        res.getString(R.string.tech_duration_hm_fmt, hours, minutes)

                    hours > 0L -> res.getString(R.string.tech_duration_h_fmt, hours)
                    else -> res.getString(R.string.tech_duration_m_fmt, minutes)
                }
            }
        }
    }
}

/**
 * 从真实文件信息推导详情页的技术面板（纯函数）。
 *
 * ## 为什么只能做到这几项
 *
 * [MediaFile] 里能拿到的只有文件大小、时长、文件名、`quality`、`codec` 和所属共享。
 * 其中 `quality`（分辨率标记）与 `codec`（编码标记）都是**从文件名识别**的，
 * 不是实际媒体流参数。真正的 TrackInfo（精确分辨率、帧率、码率、音频声道）
 * 只有播放时才拿得到，这里不画、也不写「未知」占位。
 *
 * 以后要补精确参数，正确路径是在播放器里采集 TrackInfo 并缓存。
 */
object TechFacts {

    /**
     * 面板内容。
     *
     * @param strings 数量与时长的本地化文案（见 [TechStrings]）
     * @param serverName 媒体来源的服务器名；拿不到就不显示这一行
     */
    fun panel(
        strings: TechStrings,
        files: List<MediaFile>,
        serverName: String? = null,
        /**
         * 本机格式兼容性结论（由 [com.eleventv.tv.ui.player.PlaybackFormats] 评估、
         * [com.eleventv.tv.ui.FormatCompatText] 渲染）；拿不到设备能力时传 null 不显示。
         */
        compatibility: String? = null,
    ): List<TechFact> {
        if (files.isEmpty()) return emptyList()
        val facts = mutableListOf<TechFact>()
        val multi = files.size > 1

        // 剧集条目一部可能几十个文件，先说清楚「这是几个文件」，后面的数字才有意义
        if (multi) facts += TechFact(R.string.tech_files, strings.filesCount(files.size))

        files.sumOf { it.sizeBytes }.takeIf { it > 0L }?.let {
            facts += TechFact(
                if (multi) R.string.tech_total_size else R.string.tech_file_size,
                size(it),
            )
        }

        // 时长按「第一个有时长的文件」算：电影就是正片，剧集是单集。
        // 不把全剧所有集加起来——那个数字（几十小时）对用户没有意义
        files.firstOrNull { it.durationMs > 0L }?.let {
            facts += TechFact(
                if (multi) R.string.tech_episode_duration else R.string.tech_duration,
                strings.duration(it.durationMs),
            )
        }

        container(files)?.let { facts += TechFact(R.string.tech_container, it) }

        files.firstNotNullOfOrNull { it.quality?.takeIf { q -> q.isNotBlank() } }
            ?.let { facts += TechFact(R.string.tech_quality, it) }

        // 编码同样来自文件名（H.265/HEVC 这类标记），没写就不出现
        files.firstNotNullOfOrNull { it.codec?.takeIf { c -> c.isNotBlank() } }
            ?.let { facts += TechFact(R.string.tech_codec, it) }

        serverName?.takeIf { it.isNotBlank() }
            ?.let { facts += TechFact(R.string.tech_source, it) }

        compatibility?.takeIf { it.isNotBlank() }
            ?.let { facts += TechFact(R.string.tech_compatibility, it) }

        return facts
    }

    /** 1.0 GB / 512 MB / 800 KB / 900 B。用 1024 进制会让「8.0 GB」和系统显示的容量对不上 */
    fun size(bytes: Long): String = when {
        bytes >= 1_000_000_000L -> oneDecimal(bytes / 1_000_000_000.0) + " GB"
        bytes >= 1_000_000L -> (bytes / 1_000_000L).toString() + " MB"
        bytes >= 1_000L -> (bytes / 1_000L).toString() + " KB"
        else -> "$bytes B"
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
