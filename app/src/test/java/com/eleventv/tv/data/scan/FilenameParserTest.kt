package com.eleventv.tv.data.scan

import com.eleventv.tv.data.model.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 文件名解析的回归用例。
 *
 * 这些分支无法在电视上手工验证（要造一整套目录、插硬盘、等扫描），
 * 而规则一改就可能把一部剧拆成几十条独立条目——所以在 JVM 上钉住。
 *
 * 命名约定：`run { ... }` 里的第一个参数是文件名，第二个是共享内相对路径，
 * 与 [Scanner] 传给 [FilenameParser.parse] 的形式一致。
 */
class FilenameParserTest {

    private fun parse(
        fileName: String,
        relPath: String,
        numericEpisode: Boolean = false,
        numericEpisodeNumber: Int? = null,
        sameDirVideoFiles: Int = 1,
    ) = FilenameParser.parse(
        fileName = fileName,
        relPath = relPath,
        numericEpisode = numericEpisode,
        numericEpisodeNumber = numericEpisodeNumber,
        sameDirVideoFiles = sameDirVideoFiles,
    )

    // ---------------- 纯数字集号（本次修复的核心） ----------------

    @Test
    fun `目录里是 01 02 03 时纯数字文件名被认成集号`() {
        val p = parse("01.mkv", "剧集/Show/01.mkv", numericEpisode = true)
        assertEquals(1, p.episode ?: -1)
        assertEquals("Show", p.title)
    }

    @Test
    fun `没有目录佐证时纯数字文件名不认集号`() {
        // 电影目录里放了个 01.mkv，不能凭空变成「第 1 集」
        val p = parse("01.mkv", "电影/某片/01.mkv")
        assertNull(p.episode)
    }

    @Test
    fun `纯数字加单集标题能取出标题`() {
        val p = parse("01 婚礼.mkv", "剧集/Show/01 婚礼.mkv", numericEpisode = true)
        assertEquals(1, p.episode ?: -1)
        assertEquals("婚礼", p.episodeTitle)
        assertEquals("Show", p.title)
    }

    @Test
    fun `同一部剧的纯数字各集归到同一个键`() {
        val a = parse("01.mkv", "剧集/Show/01.mkv", numericEpisode = true)
        val b = parse("02.mkv", "剧集/Show/02.mkv", numericEpisode = true)
        assertEquals(a.mergeKey, b.mergeKey)
    }

    @Test
    fun `合集目录不顶掉各影片的自己的文件名`() {
        // /电影/宫崎骏系列/ 下有多部宫崎骏电影（同目录 ≥2 个视频）
        val p = parse("千与千寻.mkv", "电影/宫崎骏系列/千与千寻.mkv", sameDirVideoFiles = 8)
        assertEquals("千与千寻", p.title)
    }

    @Test
    fun `单片目录仍优先用目录名`() {
        // 一部影片一文件夹（目录内只有 1 个视频）→ 目录名比文件名干净，照旧优先
        val p = parse("千与千寻.2001.1080p.x264.mkv", "电影/千与千寻 (2001)/千与千寻.2001.1080p.x264.mkv")
        assertEquals("千与千寻", p.title)
    }

    // ---------------- 每集一个文件夹 ----------------

    @Test
    fun `S01E01 目录里的文件靠目录名补全季集`() {
        val p = parse("01.mkv", "剧集/Show/S01E01/01.mkv")
        assertEquals(1, p.episode ?: -1)
        assertEquals(1, p.season ?: -1)
        assertEquals("Show", p.title)
    }

    @Test
    fun `中文集目录也能补全集号`() {
        val p = parse("feature.mkv", "剧集/Show/第2集/feature.mkv")
        assertEquals(2, p.episode ?: -1)
        assertEquals("Show", p.title)
    }

    @Test
    fun `集目录不会挤进剧名`() {
        val p = parse("01.mkv", "剧集/Show/S01E02/01.mkv")
        assertEquals("Show", p.title)
    }

    // ---------------- 多季合并 ----------------

    @Test
    fun `不同季的英语季目录合并到同一个键`() {
        val s1 = parse("Show.S01E01.mkv", "剧集/Show (2019)/Season 1/Show.S01E01.mkv")
        val s2 = parse("Show.S02E01.mkv", "剧集/Show (2019)/Season 2/Show.S02E01.mkv")
        assertEquals(s1.mergeKey, s2.mergeKey)
    }

    @Test
    fun `中文季目录与英语季目录合并到同一个键`() {
        val a = parse("Show.S01E01.mkv", "剧集/Show/Season 1/Show.S01E01.mkv")
        val b = parse("Show.S02E01.mkv", "剧集/Show 第二季/Show.S02E01.mkv")
        assertEquals(a.mergeKey, b.mergeKey)
    }

    @Test
    fun `特别篇目录不会把剧名变成 Specials`() {
        val main = parse("Show.S01E01.mkv", "剧集/Show/Season 1/Show.S01E01.mkv")
        val sp = parse("Show.S00E01.mkv", "剧集/Show/Specials/Show.S00E01.mkv")
        assertEquals("Show", sp.title)
        assertEquals(main.mergeKey, sp.mergeKey)
    }

    @Test
    fun `SP 特别篇写法归到对应季的 0 集并与正片同键`() {
        // S02SP1 / S02SP01 / S2SP1 都应解析成 第2季 特别篇(ep=0)、SERIES，
        // 且 mergeKey 与第二季正片一致——否则会退化成一堆独立"电影"
        val main = parse("Show.S02E01.mkv", "剧集/Show/S02E01.mkv")
        for (sp in listOf("Show.S02SP1.mkv", "Show.S02SP01.mkv", "Show.S2SP1.mkv")) {
            val p = parse(sp, "剧集/Show/$sp")
            assertEquals(2, p.season)
            assertEquals(0, p.episode)
            assertNotEquals(MediaKind.MOVIE, p.kind)
            assertEquals(main.mergeKey, p.mergeKey)
        }
    }

    @Test
    fun `季号数字尾巴感知剥除让不同前缀的多季归到一条`() {
        // 用户真实结构：第一季目录 `蓝色星球`、第二季目录 `蓝色星球2`；
        // S2 的特别篇前缀带"2"（蓝色星球2.S2E00）、正片前缀不带"2"（蓝色星球.S2E01）。
        // 季号感知剥尾数后，两者归一化都 → 蓝色星球，mergeKey 相同 → 合并成一条。
        val s1 = parse("蓝色星球.S1E01.mkv", "剧集/蓝色星球/蓝色星球.S1E01.mkv")
        val s2ep = parse("蓝色星球.S2E01.mkv", "剧集/蓝色星球2/蓝色星球.S2E01.mkv")
        val s2sp = parse("蓝色星球2.S2E00.mkv", "剧集/蓝色星球2/蓝色星球2.S2E00.mkv")
        assertEquals(s1.mergeKey, s2ep.mergeKey)
        assertEquals(s1.mergeKey, s2sp.mergeKey) // 特别篇同键
    }

    @Test
    fun `片名本身以数字结尾且与季号不一致时不误并`() {
        // 《X2》片名含数字 2，第 1 季（尾数 2 ≠ 季号 1）→ 不剥，键保持 x2
        // 若第 2 季前缀写成 X2.S02E01（尾数 2 == 季号 2）→ 剥成 x，与 S1 的 x2 不同键
        // ——这是「季号感知」的保守取舍：宁可同剧 S2 拆出，也不错并到另一部 X2。
        val s1 = parse("X2.S01E01.mkv", "剧集/X2/X2.S01E01.mkv")
        assertEquals("x2", s1.mergeKey.removePrefix("series|").removeSuffix("|SERIES"))
    }

    @Test
    fun `花絮目录不会把剧名变成 花絮`() {
        val p = parse("Show.S01E01.mkv", "剧集/Show/花絮/Show.S01E01.mkv")
        assertEquals("Show", p.title)
    }

    // ---------------- 短剧名 ----------------

    @Test
    fun `单字符剧名不会被目录名顶掉`() {
        // 《X》这类片名长度只有 1，以前会因为「太短」回落到目录名
        val p = parse("X.S01E01.mkv", "动漫/X/Season 1/X.S01E01.mkv")
        assertEquals("X", p.title)
    }

    @Test
    fun `OVA 目录不会拆出一个叫 OVA 的条目`() {
        val main = parse("X.S01E01.mkv", "动漫/X/Season 1/X.S01E01.mkv")
        val ova = parse("X.OVA.01.mkv", "动漫/X/OVA/X.OVA.01.mkv")
        assertEquals("X", ova.title)
        assertEquals(main.mergeKey, ova.mergeKey)
    }

    // ---------------- 类型大类 ----------------

    @Test
    fun `动漫与剧集归到同一个键`() {
        // 同一部剧的个别文件因为目录名带「动漫」被判成 ANIME 时，不该拆成两条
        val series = parse("Show.S01E01.mkv", "剧集/Show/Season 1/Show.S01E01.mkv")
        val anime = parse("Show.S01E01.mkv", "动漫/Show/Season 1/Show.S01E01.mkv")
        assertEquals(series.mergeKey, anime.mergeKey)
    }

    // ---------------- 回归：不能被新规则破坏 ----------------

    @Test
    fun `电影不因为文件名是年份被当成剧集`() {
        assertNull(parse("1917.mkv", "电影/1917.mkv").episode)
        assertNull(parse("2012.mkv", "电影/2012.mkv").episode)
        assertTrue(parse("1917.mkv", "电影/1917.mkv").mergeKey.startsWith("file|"))
    }

    @Test
    fun `片名里的数字不被当成集号`() {
        // Kill Bill - 2 复仇：集号必须是前导零或带版本号才认
        assertNull(parse("[Group] Kill Bill - 2 复仇.mkv", "电影/Kill Bill/[Group] Kill Bill - 2 复仇.mkv").episode)
    }

    @Test
    fun `字幕组的 - 01 写法能认出集号与单集标题`() {
        val p = parse("[Group] Show - 01 婚礼 [1080p].mkv", "剧集/Show/[Group] Show - 01 婚礼 [1080p].mkv")
        assertEquals(1, p.episode ?: -1)
        assertEquals("婚礼", p.episodeTitle)
        assertEquals("Show", p.title)
    }

    @Test
    fun `带版本号的集号不会丢`() {
        // 曾经把版本号一起截进数字段，"12v2".toIntOrNull() 返回 null，整集丢失
        val p = parse("[Group] Show - 12v2 标题.mkv", "剧集/Show/[Group] Show - 12v2 标题.mkv")
        assertEquals(12, p.episode ?: -1)
    }

    @Test
    fun `画质标记不会被当成单集标题`() {
        val p = parse("[Group] Show - 01 [1080p].mkv", "剧集/Show/[Group] Show - 01 [1080p].mkv")
        assertEquals(1, p.episode ?: -1)
        assertNull(p.episodeTitle)
    }

    @Test
    fun `标准 SxxExx 与 1x02 仍然可识别`() {
        assertEquals(3, parse("Show.S01E03.mkv", "剧集/Show/Season 1/Show.S01E03.mkv").episode ?: -1)
        assertEquals(3, parse("Show 1x03.mkv", "剧集/Show/Show 1x03.mkv").episode ?: -1)
    }

    // ---------------- 路径工具 ----------------

    @Test
    fun `episodeFromPath 认得出集目录`() {
        assertEquals(1 to 2, FilenameParser.episodeFromPath("剧集/Show/S01E02/01.mkv"))
        assertEquals(0 to 3, FilenameParser.episodeFromPath("剧集/Show/第3集/x.mkv"))
        assertNull(FilenameParser.episodeFromPath("剧集/Show/Season 1/x.mkv"))
    }

    @Test
    fun `episodeFromPath 认得出 0 集目录（每集一文件夹的特别篇）`() {
        // 修复前 in 1..999 把 0 挡住，S01E00/ 目录会退化成一堆独立"电影"
        assertEquals(1 to 0, FilenameParser.episodeFromPath("剧集/Show/S01E00/x.mkv"))
    }

    @Test
    fun `文件名 S01E00 解析出 0 集而非电影`() {
        val p = parse("Show.S01E00.mkv", "剧集/Show/Season 1/Show.S01E00.mkv")
        assertEquals(0, p.episode)
        assertEquals(1, p.season)
        assertNotEquals(MediaKind.MOVIE, p.kind)
    }

    @Test
    fun `seriesTitleFromPath 跳过容器与季目录`() {
        assertEquals("Show", FilenameParser.seriesTitleFromPath("剧集/Show/Season 1/x.mkv"))
        assertEquals("Show", FilenameParser.seriesTitleFromPath("剧集/Show/1/x.mkv"))
        assertEquals("Show", FilenameParser.seriesTitleFromPath("剧集/Show/Extras/x.mkv"))
        assertNull(FilenameParser.seriesTitleFromPath("剧集/x.mkv"))
    }

    @Test
    fun `同名不同剧的归一化键相同但会被集号冲突拆开`() {
        // mergeKey 相同是设计如此（靠 Scanner.splitByIdentity 用集号交集区分年份），
        // 这里只确认两部的键一致，避免有人误以为「键不同才是对的」
        val a = parse("The.Office.2001.S01E01.mkv", "剧集/The Office (2001)/Season 1/The.Office.2001.S01E01.mkv")
        val b = parse("The.Office.2005.S01E01.mkv", "剧集/The Office (2005)/Season 1/The.Office.2005.S01E01.mkv")
        assertEquals(a.mergeKey, b.mergeKey)
        assertEquals(2001, a.year ?: -1)
        assertEquals(2005, b.year ?: -1)
        assertNotEquals(a.year, b.year)
    }

    // ---------------- 数字嵌在文件名任意位置 ----------------

    @Test
    fun `episodeNumbersInName 能提出嵌在中间的数字并排除了年份分辨率编码`() {
        assertEquals(listOf(7), FilenameParser.episodeNumbersInName("Show_07_xxx.mkv"))
        assertEquals(listOf(3), FilenameParser.episodeNumbersInName("xxx03xxx.2019.1080p.x264.mkv"))
        assertEquals(emptyList<Int>(), FilenameParser.episodeNumbersInName("Movie.2019.1080p.x264.mkv"))
    }

    @Test
    fun `统计端给出的集号直接生效且剧名回落到目录`() {
        val p = parse(
            "Show.EP07.Title.mkv",
            "剧集/Show/Season 1/Show.EP07.Title.mkv",
            numericEpisodeNumber = 7,
        )
        assertEquals(7, p.episode ?: -1)
        assertEquals("Show", p.title)
    }

    @Test
    fun `字幕组方括号里的纯数字集号能提出来且不误收年份和分辨率`() {
        assertEquals(
            listOf(4),
            FilenameParser.episodeNumbersInName("[GM-Team][国漫][刺客伍六七][2019][04][上篇].mkv"),
        )
        assertEquals(
            listOf(6),
            FilenameParser.episodeNumbersInName("[GM-Team][国漫][刺客伍六七][2019][06][下篇].mkv"),
        )
        // [2019] 是 4 位、[1080P] 不是纯数字，都不能当集号
        assertNull(FilenameParser.episodeNumbersInName("[GM-Team][2019][1080P].mkv").firstOrNull())
    }

    @Test
    fun `方括号集号经统计端传入后剧名回落目录`() {
        val p = parse(
            "[GM-Team][国漫][刺客伍六七][2019][04][上篇].mkv",
            "动漫/刺客伍六七/[GM-Team][国漫][刺客伍六七][2019][04][上篇].mkv",
            numericEpisodeNumber = 4,
        )
        assertEquals(4, p.episode ?: -1)
        assertEquals("刺客伍六七", p.title)
    }

    @Test
    fun `数字不在开头时也能判成集号`() {
        val a = parse("Show_01_alpha.mkv", "剧集/Show/Season 1/Show_01_alpha.mkv", numericEpisodeNumber = 1)
        val b = parse("Show_02_alpha.mkv", "剧集/Show/Season 1/Show_02_alpha.mkv", numericEpisodeNumber = 2)
        assertEquals(1, a.episode ?: -1)
        assertEquals(2, b.episode ?: -1)
        assertEquals(a.mergeKey, b.mergeKey)
    }

    // ---------------- 电影优先目录名 ----------------

    @Test
    fun `电影片名优先取最近一级目录名而不是脏文件名`() {
        val p = parse(
            "Resident.Evil.2026.AMZN.KyoGo.1080p.mkv",
            "Multimedia/Movie/Resident Evil (2026)/Resident.Evil.2026.AMZN.KyoGo.1080p.mkv",
        )
        assertNull(p.episode)
        assertEquals("Resident Evil", p.title)
    }

    @Test
    fun `电影散放在根目录时回落到文件名而非把容器名当片名`() {
        // 最近一级是 Movie（容器），不能往上把 Multimedia/共享名当成片名
        val p = parse("The.Matrix.1999.1080p.mkv", "Multimedia/Movie/The.Matrix.1999.1080p.mkv")
        assertNull(p.episode)
        assertEquals("The Matrix", p.title)
    }

    @Test
    fun `电影目录名带季号或碟号时不采用`() {
        val a = parse("Inception.2010.mkv", "Movie/Inception (2010)/Disc 1/Inception.2010.mkv")
        assertEquals("Inception", a.title)
    }

    @Test
    fun `剧集仍按原逻辑取目录名且mergeKey不变`() {
        val p = parse("Show.S01E01.1080p.mkv", "剧集/Show (2019)/Season 1/Show.S01E01.1080p.mkv")
        assertEquals("Show", p.title)
        assertEquals(1, p.episode ?: -1)
        assertTrue(p.mergeKey.startsWith("series|"))
    }

    @Test
    fun `刮削阶段可从文件路径现算干净目录名`() {
        assertEquals(
            "Resident Evil",
            FilenameParser.directoryTitle(
                "Multimedia/Movie/Resident Evil (2026)/Resident.Evil.2026.AMZN.KyoGo.mkv",
            ),
        )
        assertEquals("流浪地球", FilenameParser.directoryTitle("Movie/流浪地球 (2019)/xxx.mkv"))
    }

    @Test
    fun `刮削阶段目录名对容器与季目录返回空`() {
        assertNull(FilenameParser.directoryTitle("Multimedia/Movie/The.Matrix.1999.mkv"))
        assertNull(FilenameParser.directoryTitle("剧集/Show/Season 1/Show.S01E01.mkv"))
    }

    // ---------------- 续集罗马数字不能被当成发布组 ----------------

    @Test
    fun `续集罗马数字保留在片名里`() {
        // 现场：《电锯惊魂》1/2/3 被并成一条。II/III 全大写、长度 2–3，
        // 正好落进 GROUP_SUFFIX（"-RARBG" 那套）的形状，被当发布组剥掉了。
        val p1 = parse(
            "Saw.2004.REMASTERED.1080p.BluRay.x265-RARBG.mp4",
            "Movie/Saw.2004.REMASTERED.1080p.BluRay.x265-RARBG/Saw.2004.REMASTERED.1080p.BluRay.x265-RARBG.mp4",
        )
        val p2 = parse(
            "Saw.II.2005.1080p.BluRay.x265-RARBG.mp4",
            "Movie/Saw.II.2005.1080p.BluRay.x265-RARBG/Saw.II.2005.1080p.BluRay.x265-RARBG.mp4",
        )
        val p3 = parse(
            "Saw.III.2006.1080p.BluRay.x265-RARBG.mp4",
            "Movie/Saw.III.2006.1080p.BluRay.x265-RARBG/Saw.III.2006.1080p.BluRay.x265-RARBG.mp4",
        )
        assertEquals("Saw II", p2.title)
        assertEquals("Saw III", p3.title)
        // 归一化键必须区分续集：这正是 mergeEntries 判同用的键，相等就会并成一条
        assertNotEquals(normalizeDisplayName(p1.title), normalizeDisplayName(p2.title))
        assertNotEquals(normalizeDisplayName(p2.title), normalizeDisplayName(p3.title))
    }

    @Test
    fun `真正的发布组标记仍然被剥掉`() {
        // 修复不能误伤：带连字符的压制组照旧清掉
        val p = parse(
            "The.Matrix.1999.1080p.BluRay.x265-RARBG.mkv",
            "Movie/The.Matrix.1999.1080p.BluRay.x265-RARBG/The.Matrix.1999.1080p.BluRay.x265-RARBG.mkv",
        )
        assertEquals("The Matrix", p.title)
        // 顺手验证编码也从这条文件名里识别出来（x265）
        assertEquals("H.265", p.codec)
    }

    // ---------------- 视频编码（从文件名识别，没写就不猜） ----------------

    @Test
    fun `文件名里的编码标记被识别`() {
        assertEquals("H.265", parse("a.2160p.HEVC.mkv", "m/a.mkv").codec)
        assertEquals("H.265", parse("a.2160p.x265.mkv", "m/a.mkv").codec)
        assertEquals("H.264", parse("a.1080p.x264.mkv", "m/a.mkv").codec)
        assertEquals("H.264", parse("a.1080p.AVC.mkv", "m/a.mkv").codec)
        assertEquals("AV1", parse("a.2160p.AV1.mkv", "m/a.mkv").codec)
        assertEquals("VP9", parse("a.1080p.VP9.mkv", "m/a.mkv").codec)
    }

    @Test
    fun `文件名没写编码时返回空而不是拿扩展名猜`() {
        assertNull(parse("a.2160p.BluRay.mkv", "m/a.mkv").codec)
    }

    // ---------------- 一文件多集（2.4.19） ----------------

    @Test
    fun `连字符与连续 E 写法识别多集范围`() {
        val a = parse("Show.S01E01-E02.1080p.mkv", "剧集/Show/Show.S01E01-E02.1080p.mkv")
        assertEquals(1, a.season)
        assertEquals(1, a.episode)
        assertEquals(2, a.episodeTo)
        assertEquals("1080P", a.quality)

        val b = parse("Show.S01E01E02.1080p.mkv", "剧集/Show/Show.S01E01E02.1080p.mkv")
        assertEquals(1, b.episode)
        assertEquals(2, b.episodeTo)

        val c = parse("Show.S01E01-02.1080p.mkv", "剧集/Show/Show.S01E01-02.1080p.mkv")
        assertEquals(1, c.episode)
        assertEquals(2, c.episodeTo)
    }

    @Test
    fun `1x 与纯 E 写法也识别多集范围`() {
        val a = parse("Show.1x01-02.mkv", "剧集/Show/Show.1x01-02.mkv")
        assertEquals(1, a.season)
        assertEquals(1, a.episode)
        assertEquals(2, a.episodeTo)

        val b = parse("Show.E01-E02.mkv", "剧集/Show/Show.E01-E02.mkv")
        assertEquals(1, b.episode)
        assertEquals(2, b.episodeTo)
    }

    @Test
    fun `单集与分辨率数字不被误判为集数范围`() {
        assertNull(parse("Show.S01E01.1080p.mkv", "剧集/Show/Show.S01E01.1080p.mkv").episodeTo)
        assertNull(parse("Show.S01E01-1080p.mkv", "剧集/Show/Show.S01E01-1080p.mkv").episodeTo)
        assertNull(parse("Show.S01E01.mkv", "剧集/Show/Show.S01E01.mkv").episodeTo)
    }

    @Test
    fun `范围终点不大于起点或跨度过大时不采用`() {
        assertNull(parse("Show.S01E05-05.mkv", "剧集/Show/Show.S01E05-05.mkv").episodeTo)
        assertNull(parse("Show.S01E05-03.mkv", "剧集/Show/Show.S01E05-03.mkv").episodeTo)
        assertNull(parse("Show.S01E01-E200.mkv", "剧集/Show/Show.S01E01-E200.mkv").episodeTo)
    }

    @Test
    fun `字幕组写法与音频声道不误判范围`() {
        val dash = parse("[Group] Show - 01-02 [1080p].mkv", "剧集/Show/[Group] Show - 01-02 [1080p].mkv")
        assertEquals(1, dash.episode)
        assertEquals(2, dash.episodeTo)
        assertNull(parse("Show.S01E01 - 2.0ch.mkv", "剧集/Show/Show.S01E01 - 2.0ch.mkv").episodeTo)
        assertNull(parse("Show.S01E01 - 8bit.mkv", "剧集/Show/Show.S01E01 - 8bit.mkv").episodeTo)
    }

    @Test
    fun `特别篇与第0集不解析范围`() {
        val sp = parse("Show.S01SP01-E02.mkv", "剧集/Show/Show.S01SP01-E02.mkv")
        assertEquals(0, sp.episode)
        assertNull(sp.episodeTo)
        val zero = parse("Show.S01E00-E01.mkv", "剧集/Show/Show.S01E00-E01.mkv")
        assertEquals(0, zero.episode)
        assertNull(zero.episodeTo)
    }
}
