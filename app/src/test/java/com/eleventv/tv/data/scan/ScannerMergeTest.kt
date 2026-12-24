package com.eleventv.tv.data.scan

import com.eleventv.tv.data.model.CastMember
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.scrape.TmdbSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [mergeEntries] 的回归用例：同名不同写法、同 TMDB id 的条目强制合并。 */
class ScannerMergeTest {

    private fun file(id: String): MediaFile = MediaFile(
        id = id, serverId = "s1", share = "media",
        path = "/x/$id", fileName = "$id.mkv",
    )

    private fun epFile(id: String, season: Int, episode: Int): MediaFile = MediaFile(
        id = id, serverId = "s1", share = "media",
        path = "/x/$id", fileName = "$id.mkv",
        seasonNumber = season, episodeNumber = episode,
    )

    private fun entry(
        id: String,
        rawTitle: String,
        title: String? = null,
        tmdbId: Int? = null,
        files: List<MediaFile> = emptyList(),
        scrapedAt: Long = 0L,
    ) = LibraryEntry(
        id = id, kind = MediaKind.SERIES, rawTitle = rawTitle,
        title = title, tmdbId = tmdbId, files = files,
        addedAt = 0L, scrapedAt = scrapedAt,
    )

    @Test
    fun `同 TMDB id 的两条不同前缀合并成一条`() {
        // 蓝色星球（前缀不带 2）和 蓝色星球2（前缀带 2）都刮到同一部剧
        val a = entry("idA", "蓝色星球", "蓝色星球", tmdbId = 123, files = listOf(file("f1")), scrapedAt = 100L)
        val b = entry("idB", "蓝色星球2", "蓝色星球", tmdbId = 123, files = listOf(file("f2")), scrapedAt = 200L)
        val merged = mergeEntries(listOf(a, b))
        assertEquals(1, merged.size)
        val m = merged.single()
        assertEquals(listOf("f1", "f2"), m.files.map { it.id })
        assertEquals(123, m.tmdbId)
        assertTrue(m.id.isNotBlank())
    }

    @Test
    fun `没有 TMDB id 时归一化剧名兜底合并`() {
        // 两条都没刮到 TMDB（tmdbId=null），但剧名归一化后相同 → 靠兜底并
        val a = entry("idA", "蓝色星球", null, tmdbId = null, files = listOf(file("f1")))
        val b = entry("idB", "蓝色星球2", null, tmdbId = null, files = listOf(file("f2")))
        val merged = mergeEntries(listOf(a, b))
        assertEquals(1, merged.size)
    }

    @Test
    fun `不同剧不误并`() {
        val a = entry("idA", "蓝色星球", "蓝色星球", tmdbId = 1, files = listOf(file("f1")))
        val b = entry("idB", "地球脉动", "地球脉动", tmdbId = 2, files = listOf(file("f2")))
        val merged = mergeEntries(listOf(a, b))
        assertEquals(2, merged.size)
    }

    @Test
    fun `单条与空列表原样返回`() {
        val a = entry("idA", "蓝色星球")
        assertEquals(listOf(a), mergeEntries(listOf(a)))
        assertEquals(emptyList<LibraryEntry>(), mergeEntries(emptyList()))
    }

    @Test
    fun `任一条被锁定则合并结果也锁定`() {
        val a = entry("idA", "蓝色星球", "蓝色星球", tmdbId = 1).copy(matchLocked = true)
        val b = entry("idB", "蓝色星球2", "蓝色星球", tmdbId = 1)
        val m = mergeEntries(listOf(a, b)).single()
        assertTrue(m.matchLocked)
    }

    @Test
    fun `锁定条目的元数据优先于组内更晚刮削的未锁定条目`() {
        // 锁定的那条刮到正确作品；同组另一条刮得更晚但是错配结果 → 合并后必须保留锁定结果
        val locked = entry("idA", "蓝色星球", "正确剧名", tmdbId = 1, files = listOf(file("f1")), scrapedAt = 100L)
            .copy(matchLocked = true, posterUrl = "https://img/right.jpg")
        val wrong = entry("idB", "蓝色星球2", "错配剧名", tmdbId = 1, files = listOf(file("f2")), scrapedAt = 200L)
            .copy(posterUrl = "https://img/wrong.jpg")
        val m = mergeEntries(listOf(locked, wrong)).single()
        assertTrue(m.matchLocked)
        assertEquals("正确剧名", m.title)
        assertEquals("https://img/right.jpg", m.posterUrl)
    }

    @Test
    fun `手动锁定的图片合并时优先并保留锁定标记`() {
        val locked = entry("idA", "蓝色星球", "蓝色星球", tmdbId = 1, files = listOf(file("f1")), scrapedAt = 100L)
            .copy(posterUrl = "https://img/manual-poster.jpg", posterLocked = true)
        val newer = entry("idB", "蓝色星球2", "蓝色星球", tmdbId = 1, files = listOf(file("f2")), scrapedAt = 200L)
            .copy(posterUrl = "https://img/auto-poster.jpg", backdropUrl = "https://img/auto-bg.jpg")
        val m = mergeEntries(listOf(locked, newer)).single()
        assertTrue(m.posterLocked)
        assertTrue(!m.backdropLocked)
        assertEquals("https://img/manual-poster.jpg", m.posterUrl)
        // 只锁了海报：背景图仍跟随最新条目
        assertEquals("https://img/auto-bg.jpg", m.backdropUrl)
        // 未锁定组保持原规则且不误带锁标记
        val plain = entry("idC", "蓝色星球", "蓝色星球", tmdbId = 1, files = listOf(file("f3")), scrapedAt = 300L)
            .copy(posterUrl = "https://img/plain.jpg")
        val mergedPlain = mergeEntries(listOf(plain, newer)).single()
        assertTrue(!mergedPlain.posterLocked && !mergedPlain.backdropLocked)
    }

    @Test
    fun `系列封面锁与单集剧照锁在合并时保留`() {
        val shared = file("shared")
        val a = entry("idA", "蓝色星球", "蓝色星球", tmdbId = 1, files = listOf(shared.copy(stillUrl = "https://img/manual-still.jpg", stillLocked = true)), scrapedAt = 100L)
            .copy(franchise = "异形", franchisePosterUrl = "https://img/manual-cover.jpg", franchisePosterLocked = true)
        val b = entry("idB", "蓝色星球2", "蓝色星球", tmdbId = 1, files = listOf(shared.copy(stillUrl = "https://img/auto-still.jpg")), scrapedAt = 200L)
            .copy(franchise = "异形", posterUrl = "https://img/auto-poster.jpg")
        val m = mergeEntries(listOf(a, b)).single()
        assertEquals("https://img/manual-cover.jpg", m.franchisePosterUrl)
        assertTrue(m.franchisePosterLocked)
        assertEquals(1, m.files.size)
        val f = m.files.single()
        assertEquals("https://img/manual-still.jpg", f.stillUrl)
        assertTrue(f.stillLocked)
    }

    @Test
    fun `解除锁定标记在合并时保留但锁定优先`() {
        val unlocked = entry("idA", "蓝色星球", "蓝色星球", tmdbId = 1, files = listOf(file("f1")))
            .copy(matchUnlocked = true)
        val plain = entry("idB", "蓝色星球2", "蓝色星球", tmdbId = 1, files = listOf(file("f2")))
        assertTrue(mergeEntries(listOf(unlocked, plain)).single().matchUnlocked)

        val locked = plain.copy(matchLocked = true)
        val merged = mergeEntries(listOf(unlocked, locked)).single()
        assertTrue(merged.matchLocked)
        assertTrue(!merged.matchUnlocked)
    }

    // ---------------- 电影：续集不能被吞成一条 ----------------

    private fun movie(id: String, rawTitle: String, tmdbId: Int, fileName: String, year: Int) = LibraryEntry(
        id = id,
        kind = MediaKind.MOVIE,
        rawTitle = rawTitle,
        title = "电锯惊魂",
        year = year,
        tmdbId = tmdbId,
        files = listOf(
            MediaFile(
                id = "f-$id",
                serverId = "s1",
                share = "media",
                path = "Movie/$fileName/$fileName",
                fileName = fileName,
            ),
        ),
        addedAt = 0L,
        scrapedAt = 100L,
    )

    @Test
    fun `电影同 tmdbId 但年份不同不合并`() {
        // 真机现场：Saw / Saw.II / Saw.III 全被刮成 tmdbId 176，三个文件挤在一个条目里，
        // 只能播到第一部。年份签名不同 → 必须各留一条。
        val a = movie("a", "Saw 2004 REMASTERED", 176, "Saw.2004.REMASTERED.1080p.mkv", 2004)
        val b = movie("b", "Saw II", 176, "Saw.II.2005.1080p.mkv", 2005)
        val c = movie("c", "Saw III", 176, "Saw.III.2006.1080p.mkv", 2006)
        assertEquals(3, mergeEntries(listOf(a, b, c)).size)
    }

    @Test
    fun `电影同 tmdbId 同年份仍合并`() {
        // 同一部片的重复拷贝（不同压制/不同目录）该收拢，否则库里会出现两条一样的片
        val a = movie("a", "Saw", 176, "Saw.2004.1080p.mkv", 2004)
        val b = movie("b", "Saw", 176, "Saw.2004.BluRay.mkv", 2004)
        assertEquals(1, mergeEntries(listOf(a, b)).size)
    }

    // ---------------- P0-1：合并后的 id 必须带上区分因子 ----------------

    /**
     * 分组键带区分因子（剧集带 tmdbId、电影带年份签名），合并后的 id 也必须同源。
     *
     * 2.2.9 之前 id 用的是 `stableIdForMerge("merged|" + groupKeyOf(updated))`，
     * 而 `groupKeyOf` 走 `normalizeDisplayName`、会把 tmdbId 与年份签名一起抹掉：
     * 两个**不同**的分组算出**同一个** id。后果不是「显示不对」，是
     * `LazyColumn(key = { it.id })` 抛 `Key "..." was already used` —— 海报墙整页崩溃。
     */
    @Test
    fun `同名不同 tmdbId 的两部剧各带两份拷贝时合并后 id 互不相同`() {
        // 《三体》国版（tmdb 111）两份拷贝 + 美版（tmdb 222）两份拷贝。
        // 同 tmdbId 的两条各自合并成一条 → 两条；两条的 id 必须不同。
        val cnA = entry("cnA", "三体", "三体", tmdbId = 111, files = listOf(file("cn-f1"), file("cn-f2")))
        val cnB = entry("cnB", "三体", "三体", tmdbId = 111, files = listOf(file("cn-f3"), file("cn-f4")))
        val usA = entry("usA", "三体", "三体", tmdbId = 222, files = listOf(file("us-f1"), file("us-f2")))
        val usB = entry("usB", "三体", "三体", tmdbId = 222, files = listOf(file("us-f3"), file("us-f4")))

        val merged = mergeEntries(listOf(cnA, cnB, usA, usB))

        assertEquals("两个 tmdbId 应各成一条", 2, merged.size)
        assertEquals(
            "合并后的条目 id 必须互不相同，否则海报墙 LazyColumn 撞 key 崩溃",
            merged.size,
            merged.map { it.id }.distinct().size,
        )
        // 每条各自把两份拷贝的文件都收进来了
        assertTrue(merged.all { it.files.size == 4 })
    }

    @Test
    fun `同名同年份不同拷贝的电影合并后 id 与其它电影不同`() {
        // 《电锯惊魂》(2004) 两份 + (2005) 两份，且都被误刮成同一个 tmdbId 176。
        // 年份签名把它们分成两组，合并后的 id 也必须跟着分开。
        val a1 = movie("a1", "Saw", 176, "Saw.2004.1080p.mkv", 2004)
        val a2 = movie("a2", "Saw", 176, "Saw.2004.BluRay.mkv", 2004)
        val b1 = movie("b1", "Saw II", 176, "Saw.II.2005.1080p.mkv", 2005)
        val b2 = movie("b2", "Saw II", 176, "Saw.II.2005.BluRay.mkv", 2005)

        val merged = mergeEntries(listOf(a1, a2, b1, b2))

        assertEquals(2, merged.size)
        assertEquals(
            "同年份的两份拷贝合并后，两条电影的 id 不能相同",
            merged.size,
            merged.map { it.id }.distinct().size,
        )
    }

    @Test
    fun `合并后的 id 稳定 同一批输入重复调用结果一致`() {
        // id 由分组键派生（而不是「组里最后更新的那条」），所以同一批输入必须给出同一个 id：
        // 否则每次扫描 id 都漂，播放记录要靠 remapPlayback 反复救
        val a = entry("idA", "蓝色星球", "蓝色星球", tmdbId = 123, files = listOf(file("f1")))
        val b = entry("idB", "蓝色星球2", "蓝色星球", tmdbId = 123, files = listOf(file("f2")))
        val first = mergeEntries(listOf(a, b)).single().id
        val second = mergeEntries(listOf(b, a)).single().id
        assertEquals(first, second)
    }

    // ---------------- B-03：合并时演员按名字去重并截断 ----------------

    @Test
    fun `同名不同信息的演员合并后只留一条`() {
        // 一条来自 NFO、一条来自 TMDB：同名但 character/profileUrl 不同。
        // 若都留下，详情页 items(key = { it.name }) 撞 key 直接崩溃。
        val castA = listOf(CastMember(name = "张三", character = "NFO 角色", profileUrl = null))
        val castB = listOf(CastMember(name = "张三", character = "TMDB 角色", profileUrl = "https://img/a.jpg"))
        val a = entry("idA", "蓝色星球", "蓝色星球", tmdbId = 1, files = listOf(file("f1"))).copy(cast = castA)
        val b = entry("idB", "蓝色星球2", "蓝色星球", tmdbId = 1, files = listOf(file("f2"))).copy(cast = castB)

        val merged = mergeEntries(listOf(a, b)).single()

        assertEquals("同名演员必须按名字去重，否则详情页撞 key 崩溃", 1, merged.cast.size)
        assertEquals("张三", merged.cast.single().name)
    }

    @Test
    fun `合并后的演员数量不超过上限`() {
        val many = (1..30).map { CastMember(name = "演员$it", character = "角色$it") }
        val a = entry("idA", "蓝色星球", "蓝色星球", tmdbId = 1, files = listOf(file("f1"))).copy(cast = many)
        val b = entry("idB", "蓝色星球2", "蓝色星球", tmdbId = 1, files = listOf(file("f2")))
            .copy(cast = listOf(CastMember(name = "额外演员", character = "额外角色")))

        val merged = mergeEntries(listOf(a, b)).single()

        assertEquals(TmdbSource.MAX_CAST, merged.cast.size)
    }

    // ---------------- 2.4.17：同名不同剧防误合并 ----------------

    @Test
    fun `同名不同剧集号撞车且年份差大时不合并`() {
        // 两版 The Office：集号都从 S01E01 起，年份 2001 / 2005。
        // 扫描阶段 splitByIdentity 已把它们拆成两条，这里不能又按归一化剧名并回去。
        val uk = entry(
            "idA", "The Office", null, tmdbId = null,
            files = listOf(epFile("a1", 1, 1), epFile("a2", 1, 2)),
        ).copy(year = 2001)
        val us = entry(
            "idB", "The Office", null, tmdbId = null,
            files = listOf(epFile("b1", 1, 1), epFile("b2", 1, 2)),
        ).copy(year = 2005)

        val merged = mergeEntries(listOf(uk, us))

        assertEquals(2, merged.size)
        assertEquals("拆开的两条 id 必须不同", 2, merged.map { it.id }.distinct().size)
    }

    @Test
    fun `同名剧不同季集号不撞车时仍合并`() {
        // 同一部剧的两季：S1 与 S2 的集号集合不相交，年份差再大也还是同一部剧
        val s1 = entry("idA", "蓝色星球", null, files = listOf(epFile("a1", 1, 1))).copy(year = 2001)
        val s2 = entry("idB", "蓝色星球2", null, files = listOf(epFile("b1", 2, 1))).copy(year = 2017)

        assertEquals(1, mergeEntries(listOf(s1, s2)).size)
    }

    @Test
    fun `同名不同剧年份相近时仍按旧规则合并`() {
        // 年份差 ≤1 视为播出年/压制年误差，与扫描阶段 splitByIdentity 的判据保持一致
        val a = entry("idA", "The Office", null, files = listOf(epFile("a1", 1, 1))).copy(year = 2004)
        val b = entry("idB", "The Office", null, files = listOf(epFile("b1", 1, 1))).copy(year = 2005)

        assertEquals(1, mergeEntries(listOf(a, b)).size)
    }

    @Test
    fun `集号未识别的同名剧条目仍按剧名合并`() {
        // 集号识别不出的文件不参与撞车判断，保持旧兜底行为（避免把同一部剧拆散）
        val unknownEp = file("f1").copy(seasonKnown = false, episodeKnown = false)
        val unknownEp2 = file("f2").copy(seasonKnown = false, episodeKnown = false)
        val a = entry("idA", "蓝色星球", null, files = listOf(unknownEp)).copy(year = 2001)
        val b = entry("idB", "蓝色星球2", null, files = listOf(unknownEp2)).copy(year = 2017)

        assertEquals(1, mergeEntries(listOf(a, b)).size)
    }

    @Test
    fun `同名不同剧拆开的 id 不受输入顺序影响`() {
        val uk = entry("idA", "The Office", null, files = listOf(epFile("a1", 1, 1))).copy(year = 2001)
        val us = entry("idB", "The Office", null, files = listOf(epFile("b1", 1, 1))).copy(year = 2005)
        val first = mergeEntries(listOf(uk, us)).map { it.id }.toSet()
        val second = mergeEntries(listOf(us, uk)).map { it.id }.toSet()
        assertEquals(first, second)
    }
}
