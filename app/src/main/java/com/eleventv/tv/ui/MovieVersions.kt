package com.eleventv.tv.ui

import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.PlaybackRecord

/**
 * 电影多版本（2.4.17）。
 *
 * 同一部电影在库里对应多个文件（不同画质 / 编码 / 压制版本）时，合并层会把它们收进同一个
 * [LibraryEntry]（见 `mergeEntries` 的「tmdbId + 文件年份签名」），但详情页原先只有一个
 * 播放入口、永远只播排序第一或播放记录指向的那个文件，其它版本选不到。这里把「是否多版本 /
 * 默认选哪个 / 版本标签怎么拼」抽成纯逻辑，UI 只负责渲染与选中态，JVM 单测直接覆盖。
 */
object MovieVersions {

    /** 是否展示版本选择：电影且同一部片有多个文件（剧集的多文件是分集，不算版本） */
    fun hasVersions(entry: LibraryEntry): Boolean =
        entry.kind == MediaKind.MOVIE && entry.files.size > 1

    /**
     * 默认选中的版本：播放记录指向库里的某个文件就选它（上次看的就是这个版本），
     * 否则用主文件（按季/集/文件名排序的第一个）。
     */
    fun initialSelectedId(entry: LibraryEntry, record: PlaybackRecord?): String? {
        val files = entry.files
        if (files.isEmpty()) return null
        val recorded = record?.fileId
        return files.firstOrNull { it.id == recorded }?.id
            ?: entry.primaryFile?.id
            ?: files.first().id
    }

    /**
     * 版本标签：画质 · 编码 · 大小（如 `4K · HEVC · 8.2 GB`），缺项跳过；
     * 一个都拿不到时退回文件名（去扩展名），保证每个版本都有可区分的名字。
     */
    fun label(file: MediaFile, sizeText: (Long) -> String): String {
        val parts = buildList {
            file.quality?.takeIf { it.isNotBlank() }?.let { add(it) }
            file.codec?.takeIf { it.isNotBlank() }?.let { add(it) }
            if (file.sizeBytes > 0L) add(sizeText(file.sizeBytes))
        }
        if (parts.isNotEmpty()) return parts.joinToString(" · ")
        return file.fileName.substringBeforeLast('.').ifBlank { file.fileName }
    }
}
