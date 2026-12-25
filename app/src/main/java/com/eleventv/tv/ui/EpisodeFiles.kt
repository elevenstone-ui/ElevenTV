package com.eleventv.tv.ui

import com.eleventv.tv.data.model.MediaFile

/**
 * 同一集有多份文件时的取舍（2.4.19）。
 *
 * 同一台 NAS 同时启用 SMB 与 WebDAV 时，扫描会把同一集收两遍；也可能用户在库里
 * 同时放了 1080P 与 4K 两个版本。选集列表以前用 `distinctBy { episodeNumber }`
 * 直接留第一份——扫描顺序一变，留下的是哪一版就不可预期。
 *
 * 规则（纯函数，单测可钉）：
 * 1. 正在播的那份优先（[preferredId]）——否则自动连播会找不到自己；
 * 2. 画质高的优先（4K > 1080P > 720P > 480P > 未知）；
 * 3. 画质相同看体积大的；
 * 4. 还相同保留先出现的那份（不改变原有顺序）。
 *
 * 返回顺序按「集首次出现的顺序」，同一集只留一份。
 */
object EpisodeFiles {

    private fun qualityRank(quality: String?): Int = when (quality?.uppercase()) {
        "4K", "2160P", "2160" -> 4
        "1080P", "FHD" -> 3
        "720P" -> 2
        "480P" -> 1
        else -> 0
    }

    /** [candidate] 是否严格优于 [current]（不看 [preferredId]） */
    private fun better(candidate: MediaFile, current: MediaFile): Boolean {
        val rankC = qualityRank(candidate.quality)
        val rankCur = qualityRank(current.quality)
        if (rankC != rankCur) return rankC > rankCur
        if (candidate.sizeBytes != current.sizeBytes) return candidate.sizeBytes > current.sizeBytes
        return false
    }

    /**
     * 每集只留一份文件：按 (季, 集) 归组，组内按上面的规则挑一份。
     *
     * @param preferredId 正在播的文件 id；给了就一定保留它（即使画质更低）
     */
    fun bestPerEpisode(files: List<MediaFile>, preferredId: String? = null): List<MediaFile> {
        if (files.size <= 1) return files
        // 键用 (季, 集) 对而不是 season*1000+episode：长番集号可到四位数，
        // 乘 1000 会与下一季第 0 集撞键
        val byEpisode = LinkedHashMap<Pair<Int, Int>, MediaFile>()
        for (file in files) {
            val key = file.seasonNumber to file.episodeNumber
            val current = byEpisode[key]
            if (current == null) {
                byEpisode[key] = file
                continue
            }
            if (file.id == preferredId) {
                byEpisode[key] = file
            } else if (current.id != preferredId && better(file, current)) {
                byEpisode[key] = file
            }
        }
        return byEpisode.values.toList()
    }
}
