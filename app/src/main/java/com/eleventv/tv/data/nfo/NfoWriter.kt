package com.eleventv.tv.data.nfo

import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile

/**
 * 把库里的元数据写成 Kodi / Jellyfin / Emby 能读的 NFO（XML）。
 *
 * 只写当前有值的字段，空字段直接省略（不写 `<plot></plot>` 这类空标签）；
 * 文本统一做 XML 转义。图片地址原样写入（与导入规则一致，仅 http/https）。
 */
object NfoWriter {

    fun movie(entry: LibraryEntry): String = buildString {
        append(HEADER)
        append("<movie>\n")
        appendMeta(entry)
        append("</movie>\n")
    }

    fun tvShow(entry: LibraryEntry): String = buildString {
        append(HEADER)
        append("<tvshow>\n")
        appendMeta(entry)
        append("</tvshow>\n")
    }

    fun episode(entry: LibraryEntry, file: MediaFile): String = buildString {
        append(HEADER)
        append("<episodedetails>\n")
        val title = file.episodeTitle?.takeIf { it.isNotBlank() }
        if (title != null) line("title", title)
        // 只写识别到的季/集号：未识别的占位 1 不能当成 S01E01 写出去，否则
        // Kodi / Jellyfin 会把未编号的视频归进第一季第一集（审查 P2-4）
        if (file.seasonKnown) line("season", file.seasonNumber.toString())
        if (file.episodeKnown) line("episode", file.episodeNumber.toString())
        file.episodeOverview?.takeIf { it.isNotBlank() }?.let { line("plot", it) }
        file.rating?.takeIf { it > 0 }?.let { line("rating", num(it)) }
        file.stillUrl?.takeIf { isHttpUrl(it) }?.let { line("thumb", it) }
        append("</episodedetails>\n")
    }

    private fun StringBuilder.appendMeta(entry: LibraryEntry) {
        (entry.title ?: entry.rawTitle).takeIf { it.isNotBlank() }?.let { line("title", it) }
        entry.originalTitle?.takeIf { it.isNotBlank() }?.let { line("originaltitle", it) }
        entry.year?.let { line("year", it.toString()) }
        entry.overview?.takeIf { it.isNotBlank() }?.let { line("plot", it) }
        entry.rating?.takeIf { it > 0 }?.let { line("rating", num(it)) }
        entry.runtimeMin?.takeIf { it > 0 }?.let { line("runtime", it.toString()) }
        entry.genres.filter { it.isNotBlank() }.forEach { line("genre", it) }
        entry.cast.filter { it.name.isNotBlank() }.forEach { member ->
            append("  <actor>\n")
            line("name", member.name, "    ")
            member.character?.takeIf { it.isNotBlank() }?.let { line("role", it, "    ") }
            member.profileUrl?.takeIf { isHttpUrl(it) }?.let { line("thumb", it, "    ") }
            append("  </actor>\n")
        }
        entry.posterUrl?.takeIf { isHttpUrl(it) }?.let {
            append("  <thumb aspect=\"poster\">").append(esc(it)).append("</thumb>\n")
        }
        entry.backdropUrl?.takeIf { isHttpUrl(it) }?.let {
            append("  <fanart>\n    <thumb>").append(esc(it)).append("</thumb>\n  </fanart>\n")
        }
        entry.franchise?.takeIf { it.isNotBlank() }?.let {
            append("  <set>\n")
            line("name", it, "    ")
            append("  </set>\n")
        }
        entry.tmdbId?.let {
            append("  <uniqueid type=\"tmdb\" default=\"true\">").append(it).append("</uniqueid>\n")
        }
        entry.imdbId?.takeIf { it.isNotBlank() }?.let {
            append("  <uniqueid type=\"imdb\">").append(esc(it)).append("</uniqueid>\n")
        }
        entry.doubanId?.takeIf { it.isNotBlank() }?.let {
            append("  <uniqueid type=\"douban\">").append(esc(it)).append("</uniqueid>\n")
        }
    }

    private fun StringBuilder.line(tag: String, value: String, indent: String = "  ") {
        append(indent).append('<').append(tag).append('>')
            .append(esc(value))
            .append("</").append(tag).append(">\n")
    }

    private fun num(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString()

    private fun isHttpUrl(s: String): Boolean =
        s.startsWith("http://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true)

    /** XML 转义，同时去掉 XML 1.0 不允许的控制字符（NFO 来自网络/手改，可能混进脏字符） */
    internal fun esc(s: String): String = buildString(s.length) {
        for (c in s) {
            when {
                c == '&' -> append("&amp;")
                c == '<' -> append("&lt;")
                c == '>' -> append("&gt;")
                c == '"' -> append("&quot;")
                c == '\'' -> append("&apos;")
                c == '\n' || c == '\r' || c == '\t' -> append(c)
                c.code < 0x20 -> Unit
                else -> append(c)
            }
        }
    }

    private const val HEADER = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
}
