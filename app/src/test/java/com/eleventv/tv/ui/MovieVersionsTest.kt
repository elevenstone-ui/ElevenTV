package com.eleventv.tv.ui

import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.PlaybackRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 电影多版本选择（2.4.17）的纯逻辑用例。 */
class MovieVersionsTest {

    private fun file(
        id: String,
        fileName: String = "$id.mkv",
        quality: String? = null,
        codec: String? = null,
        sizeBytes: Long = 0L,
        season: Int = 1,
        episode: Int = 1,
    ) = MediaFile(
        id = id, serverId = "s1", share = "media", path = "/x/$fileName",
        fileName = fileName, quality = quality, codec = codec, sizeBytes = sizeBytes,
        seasonNumber = season, episodeNumber = episode,
    )

    private fun movie(files: List<MediaFile>) = LibraryEntry(
        id = "m1", kind = MediaKind.MOVIE, rawTitle = "Movie", files = files,
    )

    @Test
    fun `电影多文件才算多版本`() {
        assertFalse(MovieVersions.hasVersions(movie(emptyList())))
        assertFalse(MovieVersions.hasVersions(movie(listOf(file("f1")))))
        assertTrue(MovieVersions.hasVersions(movie(listOf(file("f1"), file("f2")))))
    }

    @Test
    fun `剧集多文件不是多版本`() {
        val series = LibraryEntry(
            id = "s1", kind = MediaKind.SERIES, rawTitle = "Show",
            files = listOf(file("e1", season = 1, episode = 1), file("e2", season = 1, episode = 2)),
        )
        assertFalse(MovieVersions.hasVersions(series))
    }

    @Test
    fun `默认选中播放记录指向的版本`() {
        val files = listOf(file("f1"), file("f2"))
        val record = PlaybackRecord(entryId = "m1", fileId = "f2", positionMs = 0L, durationMs = 0L)
        assertEquals("f2", MovieVersions.initialSelectedId(movie(files), record))
    }

    @Test
    fun `没有记录时默认选主文件`() {
        val files = listOf(file("f1"), file("f2"))
        assertEquals("f1", MovieVersions.initialSelectedId(movie(files), null))
    }

    @Test
    fun `记录指向已不存在的文件时回落到主文件`() {
        val files = listOf(file("f1"), file("f2"))
        val record = PlaybackRecord(entryId = "m1", fileId = "gone", positionMs = 0L, durationMs = 0L)
        assertEquals("f1", MovieVersions.initialSelectedId(movie(files), record))
    }

    @Test
    fun `空文件列表返回 null`() {
        assertEquals(null, MovieVersions.initialSelectedId(movie(emptyList()), null))
    }

    @Test
    fun `版本标签拼画质编码与大小`() {
        val f = file("f1", quality = "4K", codec = "HEVC", sizeBytes = 8_200_000_000L)
        assertEquals("4K · HEVC · 8.2 GB", MovieVersions.label(f) { "8.2 GB" })
    }

    @Test
    fun `版本标签缺项时跳过不补占位`() {
        val f = file("f1", quality = "1080p", codec = null, sizeBytes = 0L)
        assertEquals("1080p", MovieVersions.label(f) { "0 B" })
    }

    @Test
    fun `版本标签全缺时退回文件名去扩展名`() {
        val f = file("f1", fileName = "Movie.2019.1080p.mkv")
        assertEquals("Movie.2019.1080p", MovieVersions.label(f) { "" })
    }
}
