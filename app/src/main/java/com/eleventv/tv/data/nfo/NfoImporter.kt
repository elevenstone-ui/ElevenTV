package com.eleventv.tv.data.nfo

import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import java.util.Locale

/**
 * 把扫描时读到的 NFO 应用到条目上（纯逻辑，JVM 单测直接喂文本即可）。
 *
 * 约定：
 * - 电影：单文件优先找同目录 `movie.nfo`，否则找与视频同名的 `<文件名>.nfo`；
 *   多文件电影（多个版本）逐个找 `<文件名>.nfo`。
 * - 剧集：从每个文件所在目录往上找 `tvshow.nfo`（最近的一层优先）。
 * - 单集：找与视频同名的 `<文件名>.nfo`，解析 `<episodedetails>`。
 * - 应用了任意 NFO 的条目会打上 `nfoImported`、`scrapedAt`、`scrapeSource = "NFO"`：
 *   计入「已刮削」，自动刮削会跳过它，避免刚读进来的本地信息被联网结果覆盖。
 *   只有 NFO 真的改动了条目才会打标——空 NFO（`<movie/>`）不改任何字段，不会挡住联网刮削（审查 P1-14）。
 *
 * [nfoByPath] 的 key 与 [MediaFile.id] 同格式：`serverId|share|相对路径`。
 */
object NfoImporter {

    fun apply(entries: List<LibraryEntry>, nfoByPath: Map<String, String>, now: Long): List<LibraryEntry> {
        if (nfoByPath.isEmpty()) return entries
        val index = Index(nfoByPath)
        return entries.map { entry -> applyEntry(entry, index, now) }
    }

    private fun applyEntry(entry: LibraryEntry, index: Index, now: Long): LibraryEntry {
        // 用户手动锁定过匹配的条目以锁定结果为准：NFO 只在没有锁定、或用户主动重新刮削时生效，
        // 否则下次扫描就会把刚纠正的片名/海报又改回本地 NFO 里的版本。
        if (entry.matchLocked) return entry
        var result = entry
        var applied = false

        if (entry.kind == MediaKind.MOVIE) {
            findMovieMeta(entry, index)?.let { meta ->
                val next = applyMeta(result, meta)
                // 只有真的改动了条目才算「应用了 NFO」：空 `<movie/>` / 只有注释的 NFO
                // 解析出全空的 meta，以前也会打上 nfoImported + scrapedAt，永久挡住联网刮削（审查 P1-14）。
                if (next != result) {
                    result = next
                    applied = true
                }
            }
        } else {
            findTvShowMeta(entry, index)?.let { meta ->
                val next = applyMeta(result, meta)
                if (next != result) {
                    result = next
                    applied = true
                }
            }
        }

        var filesChanged = false
        val newFiles = result.files.map { file ->
            val ep = findEpisode(file, index) ?: return@map file
            val next = file.copy(
                episodeTitle = ep.title?.takeIf { it.isNotBlank() } ?: file.episodeTitle,
                episodeOverview = ep.overview?.takeIf { it.isNotBlank() } ?: file.episodeOverview,
                rating = ep.rating ?: file.rating,
                // 手动锁定的单集剧照不被 NFO 覆盖（2.4.2）：与自动刮削同一保护口径
                stillUrl = if (file.stillLocked) file.stillUrl else ep.stillUrl ?: file.stillUrl,
                seasonNumber = ep.season?.takeIf { it >= 1 } ?: file.seasonNumber,
                episodeNumber = ep.episode?.takeIf { it >= 0 } ?: file.episodeNumber,
                seasonKnown = (ep.season?.let { it >= 1 } ?: false) || file.seasonKnown,
                episodeKnown = (ep.episode?.let { it >= 0 } ?: false) || file.episodeKnown,
            )
            if (next != file) {
                applied = true
                filesChanged = true
            }
            next
        }
        if (filesChanged) {
            result = result.copy(
                files = newFiles.sortedWith(
                    compareBy({ it.seasonNumber }, { it.episodeNumber }, { it.fileName }),
                ),
            )
        }

        if (!applied) return entry
        return result.copy(
            scrapedAt = now,
            scrapeSource = "NFO",
            nfoImported = true,
        )
    }

    private fun applyMeta(entry: LibraryEntry, meta: NfoMeta): LibraryEntry = entry.copy(
        title = meta.title ?: entry.title,
        originalTitle = meta.originalTitle ?: entry.originalTitle,
        year = meta.year ?: entry.year,
        overview = meta.overview ?: entry.overview,
        rating = meta.rating ?: entry.rating,
        // 手动锁定过的图片不被 NFO 覆盖（2.4.1）：与自动刮削同一保护口径
        posterUrl = if (entry.posterLocked) entry.posterUrl else meta.posterUrl ?: entry.posterUrl,
        backdropUrl = if (entry.backdropLocked) entry.backdropUrl else meta.backdropUrl ?: entry.backdropUrl,
        genres = if (meta.genres.isNotEmpty()) meta.genres else entry.genres,
        cast = if (meta.cast.isNotEmpty()) meta.cast else entry.cast,
        runtimeMin = meta.runtimeMin ?: entry.runtimeMin,
        tmdbId = meta.tmdbId ?: entry.tmdbId,
        imdbId = meta.imdbId ?: entry.imdbId,
        doubanId = meta.doubanId ?: entry.doubanId,
        franchise = meta.franchise ?: entry.franchise,
    )

    private fun findMovieMeta(entry: LibraryEntry, index: Index): NfoMeta? {
        // 单文件电影：movie.nfo 是 Kodi 的标准命名，优先读它；没有再看与视频同名的 nfo
        if (entry.files.size == 1) {
            val file = entry.files.first()
            val p = index.find(file, "movie.nfo")
            if (p is ParsedNfo.Movie) return p.meta
        }
        for (file in entry.files) {
            val p = index.find(file, stem(file) + ".nfo")
            if (p is ParsedNfo.Movie) return p.meta
        }
        return null
    }

    private fun findTvShowMeta(entry: LibraryEntry, index: Index): NfoMeta? {
        for (file in entry.files) {
            val p = index.findInAncestors(file, "tvshow.nfo")
            if (p is ParsedNfo.TvShow) return p.meta
        }
        return null
    }

    private fun findEpisode(file: MediaFile, index: Index): NfoEpisode? =
        (index.find(file, stem(file) + ".nfo") as? ParsedNfo.Episode)?.episode

    private fun stem(file: MediaFile): String = file.fileName.substringBeforeLast('.', file.fileName)

    private class Index(private val contents: Map<String, String>) {
        /** `serverId|share|目录` → 小写文件名 → nfo 的完整 key */
        private val byDir: Map<String, Map<String, String>>
        private val parsed = HashMap<String, ParsedNfo>()

        init {
            val dirs = HashMap<String, HashMap<String, String>>()
            for (key in contents.keys) {
                val parts = splitKey(key) ?: continue
                val (serverId, share, relPath) = parts
                val dir = relPath.substringBeforeLast('/', "")
                val name = relPath.substringAfterLast('/').lowercase(Locale.ROOT)
                dirs.getOrPut("$serverId|$share|$dir") { HashMap() }[name] = key
            }
            byDir = dirs
        }

        fun find(file: MediaFile, fileName: String): ParsedNfo? {
            val dir = file.path.substringBeforeLast('/', "")
            val key = byDir["${file.serverId}|${file.share}|$dir"]
                ?.get(fileName.lowercase(Locale.ROOT))
                ?: return null
            return parsedAt(key)
        }

        /** 从文件所在目录逐层往上找（文件在根目录时也会查一次根）。 */
        fun findInAncestors(file: MediaFile, fileName: String): ParsedNfo? {
            var dir: String? = file.path.substringBeforeLast('/', "")
            val lower = fileName.lowercase(Locale.ROOT)
            while (dir != null) {
                val key = byDir["${file.serverId}|${file.share}|$dir"]?.get(lower)
                if (key != null) return parsedAt(key)
                dir = if (dir.isEmpty()) null else dir.substringBeforeLast('/', "")
            }
            return null
        }

        private fun parsedAt(key: String): ParsedNfo =
            parsed.getOrPut(key) { NfoParser.parse(contents[key].orEmpty()) }
    }

    private fun splitKey(key: String): Triple<String, String, String>? {
        val a = key.indexOf('|')
        if (a < 0) return null
        val b = key.indexOf('|', a + 1)
        if (b < 0) return null
        return Triple(key.substring(0, a), key.substring(a + 1, b), key.substring(b + 1))
    }
}
