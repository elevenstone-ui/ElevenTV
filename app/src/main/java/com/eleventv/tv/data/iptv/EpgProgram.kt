package com.eleventv.tv.data.iptv

import kotlinx.serialization.Serializable
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.IOException
import java.io.Reader
import java.io.StringReader
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import javax.xml.parsers.SAXParser
import javax.xml.parsers.SAXParserFactory

/**
 * 一条直播节目（EPG）。
 *
 * EPG = Electronic Programme Guide，来自 XMLTV 文件（DVB 格式）。
 * 一个频道（[LiveChannel.tvgId]）对应多条 [EpgProgram]，按 [startMillis] / [endMillis] 排。
 *
 * 时间统一转成 UTC 毫秒存（[startMillis] / [endMillis]），UI 层再按设备本地时区渲染——
 * 这样跨时区部署的 XMLTV 源（比如国内源 +0800、全球源 +0000）都按设备当前时区显示，
 * 不会差 8 小时。
 */
@Serializable
data class EpgProgram(
    /** 频道 id（XMLTV 的 `channel` 属性 = M3U 的 `tvg-id`） */
    val channel: String,
    /** 节目名（`<title>`），可能为空 */
    val title: String = "",
    /** 简介（`<desc>`），可能为空 */
    val description: String = "",
    /** 类别（多个 `<category>` 用「 · 」拼），可能为空 */
    val category: String = "",
    /** 集号（`<episode-num>`），可能为空 */
    val episode: String = "",
    /** 开始时间（UTC 毫秒） */
    val startMillis: Long,
    /** 结束时间（UTC 毫秒） */
    val endMillis: Long,
    /** 节目时长（秒），冗余便于 UI 直接算进度；解析不出时为 0 */
    val lengthSec: Int = 0,
) {
    val durationMs: Long get() = endMillis - startMillis
}

/**
 * 一次 [EpgService.refresh] 的结果。
 *
 * [programsByChannel] 是「频道 tvgId → 该频道所有节目（按开始时间升序）」的索引，
 * UI 按当前频道 tvgId 点查一次即可拿到「现在播什么 / 接下来播什么」，不必扫全表。
 */
data class EpgResult(
    /** tvgId → 该频道所有节目（按 startMillis 升序） */
    val programsByChannel: Map<String, List<EpgProgram>> = emptyMap(),
    /** true = 本次没拉到新数据、用的是上次缓存 */
    val stale: Boolean = false,
    /** 抓取时间（UTC 毫秒），0 = 从未成功 */
    val fetchedAt: Long = 0L,
    /** 拉取失败的状态码 / 错误码；0 = 正常 */
    val error: Int = 0,
) {
    companion object {
        fun empty(): EpgResult = EpgResult()
    }
}

/**
 * XMLTV（DVB）解析器。
 *
 * 纯逻辑层，不碰任何 Android 框架——[parse] 是喂进 XML（文本或 Reader）、吐回节目索引的纯函数，
 * 这样 JVM 单测能直接灌一段样例 XML 断言结果，不用起真机或真网（同 [M3UParser] 的套路）。
 *
 * 标准 XMLTV 长这样：
 * ```
 * <tv>
 *   <channel id="cctv1"><display-name>CCTV-1</display-name></channel>
 *   <programme start="20261216150000 +0800" stop="20261216160000 +0800" channel="cctv1">
 *     <title lang="zh">新闻联播</title>
 *     <desc lang="zh">每日晚间新闻</desc>
 *     <category lang="zh">新闻</category>
 *     <episode-num>20261216</episode-num>
 *   </programme>
 * </tv>
 * ```
 *
 * ## 为什么用 SAX
 *
 * EPG 文件动辄几百 MB。全文读进 `DocumentBuilder`（DOM）内存会爆，用
 * `javax.xml.parsers.SAXParser` 流式读，只关心 `<programme>` 子树，其它元素跳过，内存平稳。
 *
 * **不能用 `javax.xml.stream`（StAX）**：那是 Java SE 的 API，Android 运行时没有这个包，
 * 2.2.19 首次上线时真机一调 `XMLInputFactory.newInstance()` 就抛 `NoClassDefFoundError`
 * （JVM 单测却全绿，因为 JDK 自带 StAX）。SAX 在 Android 与 JDK 上都原生可用（审查 P0-1）。
 *
 * ## 时间
 *
 * DVB 标准时间戳是 `%Y%m%d%H%M%S %z`（如 `20261216150000 +0800`）；部分生成器用
 * ISO 8601（`2026-12-16T15:00:00+08:00`）。[parseDvbDateTime] 两种都接，缺时区时
 * 按设备时区解释（XMLTV 规范要求带偏移，但部分生成器省掉、写的就是本地时间）；
 * 解析不出（脏数据）返回 0，不让一条坏数据毁掉整份 EPG。
 */
object XmltvParser {

    /** 单条节目简介的最大长度：XMLTV 的 desc 动辄几百字，缓存里全量留着会让 epg_cache.json 膨胀 */
    private const val MAX_DESC_CHARS = 200

    // 正则提升到 object 级：以前每条节目编译 3~4 次，几万条就是十万次编译（审查 P1-8）
    private val TZ_REGEX = Regex("""([+\-])(\d{1,2}):?(\d{2})|[Zz]""")
    private val ISO_REGEX =
        Regex("""(\d{4})[-/](\d{1,2})[-/](\d{1,2})(?:[T ](\d{1,2}):?(\d{0,2}):?(\d{0,2})?)?""")
    private val NON_DIGIT = Regex("""\D""")

    /** SAXParserFactory 本身不是线程安全的：只在造 parser 时加锁，避免每次 parse 都做一遍 SPI 查找 */
    private val factory: SAXParserFactory by lazy {
        SAXParserFactory.newInstance().apply { isNamespaceAware = false }
    }

    private fun newParser(): SAXParser = synchronized(factory) { factory.newSAXParser() }

    /**
     * 解析整段 XMLTV 文本，返回「频道 tvgId → 该频道所有节目（按开始时间升序）」。
     *
     * 空文本 / 解析失败 / 没有 `<programme>` 都返回空 Map（XML 尾部坏了保留已解析到的部分，
     * 不抛异常）。
     */
    fun parse(xml: String): Map<String, List<EpgProgram>> =
        if (xml.isBlank()) emptyMap() else parse(StringReader(xml))

    /**
     * 从字符流解析 XMLTV（[com.eleventv.tv.data.scrape.Http.getWithMetaParsed] 边下边解析用）。
     *
     * 坏 XML（不闭合、实体错误）保留已解析到的部分；**读流出错（断流 / 超过大小上限）必须上抛**，
     * 否则半截文件会被当成成功结果写进缓存，把原来的完整节目单覆盖掉（审查 P0-2/P0-4）。
     */
    fun parse(input: Reader): Map<String, List<EpgProgram>> {
        val handler = ProgrammeHandler()
        try {
            newParser().parse(InputSource(input), handler)
        } catch (e: IOException) {
            throw e
        } catch (e: SAXException) {
            if (hasIoCause(e)) throw IOException("读取 XMLTV 失败", e)
            // XML 内容本身有问题：保留已解析到的部分，不炸
        } catch (_: Exception) {
            // 解析器实现差异等：同样按「保留已解析部分」处理
        } catch (_: LinkageError) {
            // 兜底：解析器实现异常也不该把调用方带崩
        }
        return handler.result()
    }

    private fun hasIoCause(t: Throwable): Boolean {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 16) {
            if (cur is IOException) return true
            if (cur is SAXException) {
                val inner = cur.exception
                if (inner != null && inner !== cur && hasIoCause(inner)) return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    /**
     * SAX 回调：只收集 `<programme>` 子树。
     *
     * 进入 `<programme>` 时记下 channel/start/stop；子元素里只认 title / desc / episode-num /
     * category 的文本，其余原样跳过（SAX 天然不建树，跳过零成本）；遇到 `</programme>` 收尾。
     */
    private class ProgrammeHandler : DefaultHandler() {
        private val byChannel = LinkedHashMap<String, MutableList<EpgProgram>>()
        private var inProgramme = false
        private var channel = ""
        private var start = 0L
        private var stop = 0L
        private var title = ""
        private var desc = ""
        private var episode = ""
        private val categories = ArrayList<String>()
        private val text = StringBuilder()
        private var capture: String? = null

        override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
            val name = elementName(localName, qName)
            if (!inProgramme) {
                if (name == "programme" && attributes != null) {
                    inProgramme = true
                    channel = attributes.getValue("channel")?.trim().orEmpty()
                    start = parseDvbDateTime(attributes.getValue("start"))
                    stop = parseDvbDateTime(attributes.getValue("stop"))
                    title = ""
                    desc = ""
                    episode = ""
                    categories.clear()
                    capture = null
                }
                return
            }
            if (capture != null) return
            when (name) {
                "title", "desc", "episode-num", "category" -> {
                    capture = name
                    text.setLength(0)
                }
            }
        }

        override fun characters(ch: CharArray, st: Int, length: Int) {
            if (inProgramme && capture != null) text.append(ch, st, length)
        }

        override fun endElement(uri: String?, localName: String?, qName: String?) {
            val name = elementName(localName, qName)
            if (!inProgramme) return
            val cap = capture
            if (cap != null && name == cap) {
                commit(cap, text.toString().trim())
                capture = null
                return
            }
            if (name == "programme") finishProgramme()
        }

        fun result(): Map<String, List<EpgProgram>> =
            byChannel.mapValues { (_, list) -> list.sortedBy { it.startMillis } }

        private fun commit(field: String, value: String) {
            when (field) {
                "title" -> if (title.isEmpty()) title = value
                "desc" -> if (desc.isEmpty()) desc = value
                "episode-num" -> if (episode.isEmpty()) episode = value
                "category" -> if (value.isNotEmpty()) categories.add(value)
            }
        }

        private fun finishProgramme() {
            inProgramme = false
            capture = null
            val ch = channel
            channel = ""
            if (ch.isEmpty()) return
            val lengthSec = if (start > 0 && stop > start) ((stop - start) / 1000).toInt() else 0
            val program = EpgProgram(
                channel = ch,
                title = title.trim(),
                description = truncate(desc.trim(), MAX_DESC_CHARS),
                category = categories.joinToString(" · "),
                episode = episode.trim(),
                startMillis = start,
                endMillis = stop,
                lengthSec = lengthSec,
            )
            byChannel.getOrPut(ch) { ArrayList() }.add(program)
        }

        private fun elementName(localName: String?, qName: String?): String {
            val raw = if (!localName.isNullOrEmpty()) localName else qName.orEmpty()
            return raw.substringAfter(':')
        }

        private fun truncate(s: String, max: Int): String =
            if (s.length <= max) s else s.substring(0, max).trimEnd() + "…"
    }

    /**
     * 解析 XMLTV 时间戳为 UTC 毫秒。支持：
     * - DVB 标准：`20261216150000 +0800`（14 位紧凑年月日时分秒 + 空格 + 时区偏移）
     * - ISO 8601：`2026-12-16T15:00:00+08:00` / `...Z`
     * - 不带时区：按设备时区解释（见下）
     *
     * 时区偏移可能跟在紧凑串后面，也可能内嵌在 ISO 尾部，统一用正则抠出来（记成
     * 「相对 UTC 的秒数」），再从原串里删掉，剩下的就是纯「本地 年月日 时分秒」。
     * 解析不出（脏数据）返回 0，不让一条坏数据毁掉整份 EPG。
     */
    fun parseDvbDateTime(s: String?): Long {
        if (s.isNullOrBlank()) return 0L
        val raw = s.trim()

        // 1) 时区偏移：`±HHMM` / `±HH:MM` / `Z`。
        val tz = TZ_REGEX.find(raw)
        val offSec: Int
        val local: String
        if (tz == null) {
            offSec = 0
            local = raw
        } else {
            offSec = when {
                tz.value.equals("Z", ignoreCase = true) -> 0
                else -> {
                    val sign = if (tz.groupValues[1] == "-") -1 else 1
                    val h = tz.groupValues[2].toIntOrNull() ?: 0
                    val m = tz.groupValues[3].toIntOrNull() ?: 0
                    sign * (h * 3600 + m * 60)
                }
            }
            local = raw.removeRange(tz.range).trim()
        }

        // 2) 拆「年月日 时分秒」成 6 段。带 `-`/`/` 走 ISO，否则走 DVB 紧凑（前 14 位连排）。
        val comps = if (local.contains('-') || local.contains('/')) {
            ISO_REGEX.find(local)?.groupValues?.subList(1, 7)?.map { it.ifEmpty { "0" } }
                ?: return 0L
        } else {
            val digits = local.replace(NON_DIGIT, "")
            if (digits.length < 8) return 0L
            val body = digits.substring(0, 14).padEnd(14, '0')
            listOf(
                body.substring(0, 4),
                body.substring(4, 6),
                body.substring(6, 8),
                body.substring(8, 10),
                body.substring(10, 12),
                body.substring(12, 14),
            )
        }

        val year = comps[0].toIntOrNull() ?: return 0L
        val month = comps[1].toIntOrNull() ?: 0
        val day = comps[2].toIntOrNull() ?: 0
        val hour = comps[3].toIntOrNull() ?: 0
        val minute = comps[4].toIntOrNull() ?: 0
        val sec = comps[5].toIntOrNull() ?: 0

        // 带时区：本地时间按 UTC 落一个时间戳，再减掉偏移（东八区 +28800s → 减回去就是 UTC）。
        // 不带时区：按设备时区解释——XMLTV 规范要求带偏移，但部分生成器写的是本地时间；
        // 以前按 0 偏移（UTC）解析，东八区的源会整体偏 8 小时（审查 P1-1）。
        // 用 java.time（minSdk 26 起原生可用）而不是 GregorianCalendar：后者整秒 set 时
        // 毫秒位会残留，跨次调用差 1ms；java.time 完全确定性。
        return try {
            val ldt = LocalDateTime.of(year, month, day, hour, minute, sec)
            if (tz == null) {
                ldt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            } else {
                ldt.atZone(ZoneOffset.UTC).toInstant().toEpochMilli() - offSec * 1000L
            }
        } catch (e: DateTimeException) {
            0L // 月/日越界等脏数据：这条时间戳不可用，调用方按「没有」处理
        }
    }
}
