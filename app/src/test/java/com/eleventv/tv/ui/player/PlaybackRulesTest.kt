package com.eleventv.tv.ui.player

import com.eleventv.tv.R
import com.eleventv.tv.data.model.MediaFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PlaybackRules] 的回归用例。
 *
 * 这两条规则原先写在 `PlayerState` 的私有方法里，而 `PlayerState` 需要
 * Context + ExoPlayer，JVM 起不来，所以「自动连播跳回第 1 集」「无字幕轨时音轨
 * 偏好不恢复」两个真实缺陷一直只能靠上电视手动验。抽成纯函数后在这里钉住。
 */
class PlaybackRulesTest {

    private fun ep(id: String, season: Int, episode: Int) = MediaFile(
        id = id,
        serverId = "s1",
        share = "media",
        path = "/show/S$season/E$episode.mkv",
        fileName = "S${season}E$episode.mkv",
        seasonNumber = season,
        episodeNumber = episode,
    )

    // ---------------- nextEpisode ----------------

    @Test
    fun `按季集号顺序返回下一集`() {
        // 故意乱序传入：排序是规则的一部分，不能依赖调用方
        val files = listOf(ep("e2", 1, 2), ep("e1", 1, 1), ep("e3", 1, 3))
        assertEquals("e2", PlaybackRules.nextEpisode(files, "e1")?.id)
        assertEquals("e3", PlaybackRules.nextEpisode(files, "e2")?.id)
    }

    @Test
    fun `跨季时从上一季最后一集接到下一季第一集`() {
        val files = listOf(ep("s1e2", 1, 2), ep("s2e1", 2, 1))
        assertEquals("s2e1", PlaybackRules.nextEpisode(files, "s1e2")?.id)
    }

    @Test
    fun `最后一集没有下一集`() {
        val files = listOf(ep("e1", 1, 1), ep("e2", 1, 2))
        assertNull(PlaybackRules.nextEpisode(files, "e2"))
    }

    @Test
    fun `当前文件不在条目里时返回 null 而不是第 1 集`() {
        // 回归点：原实现是 `getOrNull(index + 1)`，index == -1 时命中 getOrNull(0)，
        // 于是「重扫后 id 变了」的片源播完自动连播会莫名其妙跳回片头。
        val files = listOf(ep("e1", 1, 1), ep("e2", 1, 2))
        assertNull(PlaybackRules.nextEpisode(files, "已不存在的 id"))
    }

    @Test
    fun `空文件列表不崩`() {
        assertNull(PlaybackRules.nextEpisode(emptyList(), "any"))
    }

    // ---------------- uniqueFiles ----------------

    @Test
    fun `同一集的两份文件只留一份`() {
        // 同一台 NAS 的 SMB 与 WebDAV 条目都启用时，扫描会各收一遍
        val smb = ep("smb_e1", 1, 1)
        val dav = smb.copy(id = "dav_e1", serverId = "s2", path = "/show/S1/E1.mkv")
        val files = listOf(smb, dav, ep("e2", 1, 2))

        val unique = PlaybackRules.uniqueFiles(files, "smb_e1")
        assertEquals(2, unique.size)
        assertEquals(listOf("smb_e1", "e2"), unique.map { it.id })
    }

    @Test
    fun `正在播的那份优先保留——否则自动连播会找不到自己`() {
        val smb = ep("smb_e1", 1, 1)
        val dav = smb.copy(id = "dav_e1", serverId = "s2")

        // 当前播的是第二份（WebDAV），去重后必须还是它
        val unique = PlaybackRules.uniqueFiles(listOf(smb, dav), "dav_e1")
        assertEquals(listOf("dav_e1"), unique.map { it.id })
        // 而且 nextEpisode 能正常推进到下一集，不是 null
        val withSecond = listOf(smb, dav, ep("e2", 1, 2))
        assertEquals("e2", PlaybackRules.nextEpisode(PlaybackRules.uniqueFiles(withSecond, "dav_e1"), "dav_e1")?.id)
    }

    @Test
    fun `不同季的同一集号不会被误判为重复`() {
        val s1e1 = ep("s1e1", 1, 1)
        val s2e1 = ep("s2e1", 2, 1)
        assertEquals(2, PlaybackRules.uniqueFiles(listOf(s1e1, s2e1), "s1e1").size)
    }

    @Test
    fun `去重保持原有顺序`() {
        val files = listOf(ep("a", 1, 3), ep("b", 1, 1), ep("c", 1, 2))
        assertEquals(listOf("a", "b", "c"), PlaybackRules.uniqueFiles(files, "a").map { it.id })
    }

    @Test
    fun `空列表与单份文件原样返回`() {
        assertTrue(PlaybackRules.uniqueFiles(emptyList(), "any").isEmpty())
        assertEquals(1, PlaybackRules.uniqueFiles(listOf(ep("x", 1, 1)), "x").size)
    }
    @Test
    fun `同一集多个版本时选集优先保留高画质版本`() {
        // 2.4.19：同一集放了 720P 与 4K 两个版本，去重后应留 4K 而不是看扫描顺序
        val low = ep("low", 1, 1).copy(quality = "720P", sizeBytes = 1_000)
        val high = ep("high", 1, 1).copy(quality = "4K", sizeBytes = 2_000)
        val unique = PlaybackRules.uniqueFiles(listOf(low, high), "low")
        // 正在播的那份仍必须保留，否则自动连播找不到自己
        assertEquals(listOf("low"), unique.map { it.id })
        // 当前播的不是其中任何一份时按画质取高
        assertEquals(listOf("high"), PlaybackRules.uniqueFiles(listOf(low, high), "other").map { it.id })
    }

    @Test
    fun `一文件多集按起始集参与排序与去重`() {
        val multi = ep("multi", 1, 1).copy(episodeTo = 2)
        val e3 = ep("e3", 1, 3)
        val next = PlaybackRules.nextEpisode(PlaybackRules.uniqueFiles(listOf(multi, e3), "multi"), "multi")
        assertEquals("e3", next?.id)
    }

    // ---------------- shouldRestoreAudio ----------------

    @Test
    fun `轨道就绪且记住了标签就应恢复`() {
        assertTrue(PlaybackRules.shouldRestoreAudio("国配", alreadyRestored = false, audioTrackCount = 2))
    }

    @Test
    fun `音轨尚未解析出来时不恢复 也不该烧掉已恢复标志`() {
        // 回归点：原实现先把 audioRestored 置 true 再查轨道，轨道为空就直接 return，
        // 标志已经被烧掉，真正就绪的下一次回调永远不再恢复。
        assertFalse(PlaybackRules.shouldRestoreAudio("国配", alreadyRestored = false, audioTrackCount = 0))
    }

    @Test
    fun `已经恢复过就不再重复设置`() {
        assertFalse(PlaybackRules.shouldRestoreAudio("国配", alreadyRestored = true, audioTrackCount = 2))
    }

    @Test
    fun `没有记住的标签时不动作`() {
        assertFalse(PlaybackRules.shouldRestoreAudio(null, alreadyRestored = false, audioTrackCount = 2))
        assertFalse(PlaybackRules.shouldRestoreAudio("", alreadyRestored = false, audioTrackCount = 2))
    }

    // ---------------- afterEnded ----------------

    @Test
    fun `最后一集播完显示已播放完毕，不受自动连播开关影响`() {
        assertEquals(
            PlaybackRules.EndAction.Finished,
            PlaybackRules.afterEnded(hasNext = false, autoNext = true),
        )
        assertEquals(
            PlaybackRules.EndAction.Finished,
            PlaybackRules.afterEnded(hasNext = false, autoNext = false),
        )
    }

    @Test
    fun `还有下一集时开自动连播就播下一集`() {
        assertEquals(
            PlaybackRules.EndAction.PlayNext,
            PlaybackRules.afterEnded(hasNext = true, autoNext = true),
        )
    }

    @Test
    fun `还有下一集但关了自动连播只停在主 OSD`() {
        assertEquals(
            PlaybackRules.EndAction.Stay,
            PlaybackRules.afterEnded(hasNext = true, autoNext = false),
        )
    }

    @Test
    fun `选集列表最后一项判为最后一集`() {
        val files = listOf(ep("e1", 1, 1), ep("e2", 1, 2))
        val last = files.last()
        val hasNext = PlaybackRules.nextEpisode(files, last.id) != null
        assertEquals(
            PlaybackRules.EndAction.Finished,
            PlaybackRules.afterEnded(hasNext = hasNext, autoNext = true),
        )
    }

    // ---------------- endedHint ----------------

    @Test
    fun `OSD 收起时提示左右选择 确认 返回键退出`() {
        assertEquals(
            PlaybackRules.EndedHint.Plain(R.string.player_ended_hint),
            PlaybackRules.endedHint(OsdMode.Hidden, OsdAction.PlayPause),
        )
    }

    @Test
    fun `播完界面左右键在重播与返回之间移动`() {
        // 左键落到「重播」，右键落到「返回」；只有两个按钮，到头停住不绕回
        assertEquals(EndedChoice.Replay, PlaybackRules.moveEndedChoice(-1))
        assertEquals(EndedChoice.Back, PlaybackRules.moveEndedChoice(1))
    }

    @Test
    fun `主 OSD 默认焦点在播放时提示按 OK 重播 返回键收起 OSD`() {
        assertEquals(
            PlaybackRules.EndedHint.Action(
                R.string.player_ended_hint_osd_fmt,
                R.string.player_ended_act_replay,
            ),
            PlaybackRules.endedHint(OsdMode.Main, OsdAction.PlayPause),
        )
    }

    @Test
    fun `主 OSD 焦点移到其他按钮时提示跟着焦点动作变`() {
        val expected = mapOf(
            OsdAction.Back10 to R.string.player_ended_act_back10,
            OsdAction.Forward10 to R.string.player_ended_act_forward10,
            OsdAction.Audio to R.string.player_ended_act_audio,
            OsdAction.Subtitle to R.string.player_ended_act_subtitle,
            OsdAction.Speed to R.string.player_ended_act_speed,
            OsdAction.Decoder to R.string.player_ended_act_decoder,
            OsdAction.Episodes to R.string.player_ended_act_episodes,
            OsdAction.Info to R.string.player_ended_act_info,
        )
        // 每个主 OSD 按钮都必须有对应动作短语，新增按钮忘了配会在这里红灯
        assertEquals(OsdAction.entries.size, expected.size + 1)
        for ((action, actRes) in expected) {
            assertEquals(
                PlaybackRules.EndedHint.Action(R.string.player_ended_hint_osd_fmt, actRes),
                PlaybackRules.endedHint(OsdMode.Main, action),
            )
        }
    }

    @Test
    fun `主 OSD 焦点为空时按默认重播提示`() {
        assertEquals(
            PlaybackRules.endedHint(OsdMode.Main, OsdAction.PlayPause),
            PlaybackRules.endedHint(OsdMode.Main, null),
        )
    }

    @Test
    fun `进度条 面板 状态面板各有对应提示`() {
        assertEquals(
            PlaybackRules.EndedHint.Plain(R.string.player_ended_hint_osd_seek),
            PlaybackRules.endedHint(OsdMode.Seek, OsdAction.PlayPause),
        )
        assertEquals(
            PlaybackRules.EndedHint.Plain(R.string.player_osd_hint),
            PlaybackRules.endedHint(OsdMode.Tracks, OsdAction.PlayPause),
        )
        assertEquals(
            PlaybackRules.EndedHint.Plain(R.string.player_osd_hint),
            PlaybackRules.endedHint(OsdMode.Episodes, OsdAction.PlayPause),
        )
        assertEquals(
            PlaybackRules.EndedHint.Plain(R.string.player_ended_hint_osd_info),
            PlaybackRules.endedHint(OsdMode.Info, OsdAction.PlayPause),
        )
    }

    // ---------------- introSkipTarget（2.4.15） ----------------

    @Test
    fun `起播在片头范围内就跳到片头结束`() {
        assertEquals(
            90_000L,
            PlaybackRules.introSkipTarget(
                positionMs = 1_000L,
                durationMs = 1_500_000L,
                introMs = 90_000L,
                alreadySkipped = false,
            ),
        )
    }

    @Test
    fun `超出起播触发窗口就不跳 避免续播被弹走`() {
        assertNull(
            PlaybackRules.introSkipTarget(
                positionMs = PlaybackRules.INTRO_TRIGGER_WINDOW_MS + 1,
                durationMs = 1_500_000L,
                introMs = 90_000L,
                alreadySkipped = false,
            ),
        )
        // 触发窗口边界本身仍算
        assertEquals(
            90_000L,
            PlaybackRules.introSkipTarget(
                positionMs = PlaybackRules.INTRO_TRIGGER_WINDOW_MS,
                durationMs = 1_500_000L,
                introMs = 90_000L,
                alreadySkipped = false,
            ),
        )
    }

    @Test
    fun `已跳过或片头为 0 时不重复跳`() {
        assertNull(PlaybackRules.introSkipTarget(1_000L, 1_500_000L, 90_000L, alreadySkipped = true))
        assertNull(PlaybackRules.introSkipTarget(1_000L, 1_500_000L, 0L, alreadySkipped = false))
    }

    @Test
    fun `已经在片头之后就不跳`() {
        assertNull(PlaybackRules.introSkipTarget(90_000L, 1_500_000L, 90_000L, alreadySkipped = false))
    }

    @Test
    fun `短片或片头长到吃掉整集时不跳`() {
        // 时长未知（直播/TS）：允许跳，因为没有「吃掉整集」的证据
        assertEquals(90_000L, PlaybackRules.introSkipTarget(1_000L, 0L, 90_000L, alreadySkipped = false))
        // 总长只比片头多 30 秒：不跳
        assertNull(
            PlaybackRules.introSkipTarget(
                positionMs = 1_000L,
                durationMs = 90_000L + PlaybackRules.MIN_SKIP_TAIL_MS,
                introMs = 90_000L,
                alreadySkipped = false,
            ),
        )
    }

    // ---------------- shouldSkipOutro（2.4.15） ----------------

    @Test
    fun `播放到片尾阈值就触发跳过`() {
        assertTrue(
            PlaybackRules.shouldSkipOutro(
                positionMs = 1_410_000L,
                durationMs = 1_500_000L,
                outroMs = 90_000L,
                alreadySkipped = false,
            ),
        )
        // 刚到阈值
        assertTrue(PlaybackRules.shouldSkipOutro(1_410_000L, 1_500_000L, 90_000L, alreadySkipped = false))
        // 差 1ms 不触发
        assertFalse(PlaybackRules.shouldSkipOutro(1_409_999L, 1_500_000L, 90_000L, alreadySkipped = false))
    }

    @Test
    fun `片尾时长未知或过短时不触发`() {
        assertFalse(PlaybackRules.shouldSkipOutro(1_410_000L, 0L, 90_000L, alreadySkipped = false))
        assertFalse(PlaybackRules.shouldSkipOutro(1_410_000L, 1_500_000L, 0L, alreadySkipped = false))
        // 总长 <= 片尾 + 30s：短片不直接跳完
        assertFalse(
            PlaybackRules.shouldSkipOutro(
                positionMs = 10_000L,
                durationMs = 90_000L + PlaybackRules.MIN_SKIP_TAIL_MS,
                outroMs = 90_000L,
                alreadySkipped = false,
            ),
        )
    }

    @Test
    fun `片尾只跳一次`() {
        assertFalse(PlaybackRules.shouldSkipOutro(1_410_000L, 1_500_000L, 90_000L, alreadySkipped = true))
    }

    // ---------------- shouldPreloadNext（2.4.15） ----------------

    @Test
    fun `开关打开且有下一集时预加载`() {
        assertTrue(
            PlaybackRules.shouldPreloadNext(
                preloadEnabled = true,
                hasNext = true,
                nextFileId = "e2",
                preloadedFileId = null,
            ),
        )
    }

    @Test
    fun `关闭开关 没有下一集 或已预加载过都不重复触发`() {
        assertFalse(PlaybackRules.shouldPreloadNext(false, true, "e2", null))
        assertFalse(PlaybackRules.shouldPreloadNext(true, false, "e2", null))
        assertFalse(PlaybackRules.shouldPreloadNext(true, true, "", null))
        assertFalse(PlaybackRules.shouldPreloadNext(true, true, "e2", "e2"))
        // 换到另一集时下一集 id 变了，可以再预加载
        assertTrue(PlaybackRules.shouldPreloadNext(true, true, "e3", "e2"))
    }
}
