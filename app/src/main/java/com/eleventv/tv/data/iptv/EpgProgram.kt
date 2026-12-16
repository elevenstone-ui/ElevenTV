package com.eleventv.tv.data.iptv

import kotlinx.serialization.Serializable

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
 * 纯逻辑层，不碰任何 Android 框架——[parse] 是喂进 XML 文本、吐回节目索引的纯函数，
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
 * ## 为什么用流式解析
 *
 * EPG 文件动辄几百 MB。全文读进 `DocumentBuilder`（DOM）内存会爆，用
 * `javax.xml.stream.XMLStreamReader`（JDK / Android 内置，无第三方依赖）流式读，
 * 只关心 `<programme>` 子树，其它元素原样跳过，内存平稳。
 *
 * ## 时间
 *
 * DVB 标准时间戳是 `%Y%m%d%H%M%S %z`（如 `20261216150000 +0800`）；部分生成器用
 * ISO 8601（`2026-12-16T15:00:00+08:00`）。[parseDvbDateTime] 两种都接，缺时区时
 * 按设备时区兜底；解析不出（脏数据）返回 0，不让一条坏数据毁掉整份 EPG。
 */
object XmltvParser {

    /**
     * 解析整段 XMLTV 文本，返回「频道 tvgId → 该频道所有节目（按开始时间升序）」。
     *
     * 空文本 / 解析失败 / 没有 `<programme>` 都返回空 Map（失败时保留已解析到的部分，
     * 不抛异常）。
     */
    fun parse(xml: String): Map<String, List<EpgProgram>> {
        if (xml.isBlank()) return emptyMap()

        val byChannel = LinkedHashMap<String, MutableList<EpgProgram>>()
        try {
            val factory = javax.xml.stream.XMLInputFactory.newInstance()
            val reader = factory.createXMLStreamReader(java.io.StringReader(xml))
            while (reader.hasNext()) {
                if (reader.next() == javax.xml.stream.XMLStreamConstants.START_ELEMENT &&
                    reader.localName == "programme"
                ) {
                    val prog = readProgramme(reader)
                    if (prog != null) {
                        byChannel.getOrPut(prog.channel) { ArrayList() }.add(prog)
                    }
                }
            }
            reader.close()
        } catch (_: Exception) {
            // XML 坏了 / 编码不对 / 元素名大小写不符等：不炸，返回已解析到的部分（可能为空）。
            // 刻意不 import android.util.Log——这是纯逻辑层，JVM 单测里 Log 是桩、直接调会抛异常。
        }

        for (list in byChannel.values) list.sortBy { it.startMillis }
        return byChannel
    }

    /**
     * 读一条 `<programme>` 子树，返回 [EpgProgram]（缺 channel 时 null）。
     *
     * 进入时 reader 停在 `<programme>` 的 START_ELEMENT；每个子元素都由 [readText] /
     * [skipToClose] 完整吃掉（含其自身的 START 与 END），所以一旦在子元素之间遇到
     * END_ELEMENT，就一定是 `</programme>`，结束本条。
     */
    private fun readProgramme(reader: javax.xml.stream.XMLStreamReader): EpgProgram? {
        val channel = reader.getAttributeValue(null, "channel") ?: return null
        val start = parseDvbDateTime(reader.getAttributeValue(null, "start"))
        val stop = parseDvbDateTime(reader.getAttributeValue(null, "stop"))

        var title = ""
        var desc = ""
        var episode = ""
        val categories = ArrayList<String>()

        while (reader.hasNext()) {
            when (reader.next()) {
                javax.xml.stream.XMLStreamConstants.START_ELEMENT -> {
                    when (reader.localName) {
                        "title" -> if (title.isEmpty()) title = readText(reader)
                        "desc" -> if (desc.isEmpty()) desc = readText(reader)
                        "episode-num" -> if (episode.isEmpty()) episode = readText(reader)
                        "category" -> {
                            val c = readText(reader)
                            if (c.isNotEmpty()) categories.add(c)
                        }
                        else -> skipToClose(reader)
                    }
                }
                // 子元素都已被吃干净，这里的 END 只可能是 </programme>
                javax.xml.stream.XMLStreamConstants.END_ELEMENT -> break
                else -> Unit
            }
        }

        val lengthSec = if (start > 0 && stop > start) ((stop - start) / 1000).toInt() else 0
        return EpgProgram(
            channel = channel,
            title = title,
            description = desc,
            category = categories.joinToString(" · "),
            episode = episode,
            startMillis = start,
            endMillis = stop,
            lengthSec = lengthSec,
        )
    }

    /**
     * 读一个（叶子）元素的文本。进入时 reader 停在该元素的 START_ELEMENT，
     * 调用后 reader 已越过其 END_ELEMENT。嵌套元素（罕见）的文本一并收进来。
     */
    private fun readText(reader: javax.xml.stream.XMLStreamReader): String {
        val sb = StringBuilder()
        var open = 0
        while (reader.hasNext()) {
            when (reader.next()) {
                javax.xml.stream.XMLStreamConstants.CHARACTERS -> sb.append(reader.text)
                javax.xml.stream.XMLStreamConstants.START_ELEMENT -> open++
                javax.xml.stream.XMLStreamConstants.END_ELEMENT -> {
                    if (open == 0) break
                    open--
                }
                else -> Unit
            }
        }
        return sb.toString().trim()
    }

    /** 跳过当前元素整棵子树：进入时 reader 停在该元素 START_ELEMENT，调用后已越过其 END。 */
    private fun skipToClose(reader: javax.xml.stream.XMLStreamReader) {
        var open = 0
        while (reader.hasNext()) {
            when (reader.next()) {
                javax.xml.stream.XMLStreamConstants.START_ELEMENT -> open++
                javax.xml.stream.XMLStreamConstants.END_ELEMENT -> {
                    if (open == 0) return
                    open--
                }
                else -> Unit
            }
        }
    }

    /**
     * 解析 XMLTV 时间戳为 UTC 毫秒。支持：
     * - DVB 标准：`20261216150000 +0800`（14 位紧凑年月日时分秒 + 空格 + 时区偏移）
     * - ISO 8601：`2026-12-16T15:00:00+08:00` / `...Z` / 无时区（按 0 偏移）
     *
     * 时区偏移可能跟在紧凑串后面，也可能内嵌在 ISO 尾部，统一用正则抠出来（记成
     * 「相对 UTC 的秒数」），再从原串里删掉，剩下的就是纯「本地 年月日 时分秒」。
     * 解析不出（脏数据）返回 0，不让一条坏数据毁掉整份 EPG。
     */
    fun parseDvbDateTime(s: String?): Long {
        if (s.isNullOrBlank()) return 0L
        val raw = s.trim()

        // 1) 时区偏移：`±HHMM` / `±HH:MM` / `Z`。
        val tz = Regex("""([+\-])(\d{1,2}):?(\d{2})|[Zz]""").find(raw)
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
            Regex("""(\d{4})[-/](\d{1,2})[-/](\d{1,2})(?:[T ](\d{1,2}):?(\d{0,2}):?(\d{0,2})?)?""")
                .find(local)?.groupValues?.subList(1, 7)?.map { it.ifEmpty { "0" } }
                ?: return 0L
        } else {
            val digits = local.replace(Regex("""\D"""), "")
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

        // 本地时间按 UTC 落一个时间戳，再减掉偏移（东八区 +28800s → 减回去就是 UTC）。
        // 用 java.time（minSdk 26 起原生可用）而不是 GregorianCalendar：后者整秒 set 时
        // 毫秒位会残留，跨次调用差 1ms；java.time 完全确定性。
        return try {
            java.time.LocalDateTime.of(year, month, day, hour, minute, sec)
                .atZone(java.time.ZoneOffset.UTC)
                .toInstant()
                .toEpochMilli() - offSec * 1000L
        } catch (e: java.time.DateTimeException) {
            0L // 月/日越界等脏数据：这条时间戳不可用，调用方按「没有」处理
        }
    }
}
