package com.eleventv.tv.ui

import com.eleventv.tv.data.model.MediaFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 同一集多份文件的取舍规则（2.4.19）。 */
class EpisodeFilesTest {

    private fun ep(
        id: String,
        season: Int = 1,
        episode: Int = 1,
        quality: String? = null,
        sizeBytes: Long = 0L,
    ) = MediaFile(
        id = id,
        serverId = "s1",
        share = "media",
        path = "/show/$id.mkv",
        fileName = "$id.mkv",
        seasonNumber = season,
        episodeNumber = episode,
        quality = quality,
        sizeBytes = sizeBytes,
    )

    @Test
    fun `同一集优先保留画质高的版本`() {
        val low = ep("low", quality = "1080P")
        val high = ep("high", quality = "4K")
        val result = EpisodeFiles.bestPerEpisode(listOf(low, high))
        assertEquals(listOf("high"), result.map { it.id })
        // 反过来传也一样
        assertEquals(listOf("high"), EpisodeFiles.bestPerEpisode(listOf(high, low)).map { it.id })
    }

    @Test
    fun `画质相同保留体积更大的版本`() {
        val small = ep("small", quality = "1080P", sizeBytes = 1_000)
        val big = ep("big", quality = "1080P", sizeBytes = 2_000)
        assertEquals(listOf("big"), EpisodeFiles.bestPerEpisode(listOf(small, big)).map { it.id })
    }

    @Test
    fun `正在播的版本即使画质更低也优先保留`() {
        val low = ep("low", quality = "720P")
        val high = ep("high", quality = "4K")
        val result = EpisodeFiles.bestPerEpisode(listOf(high, low), preferredId = "low")
        assertEquals(listOf("low"), result.map { it.id })
    }

    @Test
    fun `保持各集首次出现的顺序且不同季不混淆`() {
        val files = listOf(
            ep("s2e1", season = 2, episode = 1, quality = "1080P"),
            ep("s1e2", season = 1, episode = 2, quality = "1080P"),
            ep("s2e1_4k", season = 2, episode = 1, quality = "4K"),
            ep("s1e1", season = 1, episode = 1, quality = "1080P"),
        )
        val result = EpisodeFiles.bestPerEpisode(files)
        assertEquals(listOf("s2e1_4k", "s1e2", "s1e1"), result.map { it.id })
    }

    @Test
    fun `未知画质与同条件保留先出现的版本`() {
        val first = ep("first", quality = null)
        val second = ep("second", quality = null)
        assertEquals(listOf("first"), EpisodeFiles.bestPerEpisode(listOf(first, second)).map { it.id })
        val known = ep("known", quality = "720P")
        assertEquals(listOf("known"), EpisodeFiles.bestPerEpisode(listOf(first, known)).map { it.id })
    }

    @Test
    fun `空列表与单份文件原样返回`() {
        assertTrue(EpisodeFiles.bestPerEpisode(emptyList()).isEmpty())
        val one = ep("only")
        assertEquals(listOf("only"), EpisodeFiles.bestPerEpisode(listOf(one)).map { it.id })
    }
}
