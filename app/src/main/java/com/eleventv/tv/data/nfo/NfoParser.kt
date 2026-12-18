package com.eleventv.tv.data.nfo

import com.eleventv.tv.data.model.CastMember
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.ByteArrayInputStream
import java.io.StringReader
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/** 电影 / 剧集 NFO 的公共元数据。 */
data class NfoMeta(
    val title: String? = null,
    val originalTitle: String? = null,
    val year: Int? = null,
    val overview: String? = null,
    val rating: Double? = null,
    val runtimeMin: Int? = null,
    val genres: List<String> = emptyList(),
    val cast: List<CastMember> = emptyList(),
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val tmdbId: Int? = null,
    val imdbId: String? = null,
    val doubanId: String? = null,
    val franchise: String? = null,
)

/** 单集 NFO（`<episodedetails>`）的元数据。 */
data class NfoEpisode(
    val title: String? = null,
    val overview: String? = null,
    val rating: Double? = null,
    val stillUrl: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
)

/** 解析结果：根标签决定这是电影、剧集、单集还是无法识别的内容。 */
sealed interface ParsedNfo {
    data class Movie(val meta: NfoMeta) : ParsedNfo
    data class TvShow(val meta: NfoMeta) : ParsedNfo
    data class Episode(val episode: NfoEpisode) : ParsedNfo
    data object Unknown : ParsedNfo
}

/**
 * 读取 Kodi / Jellyfin / Emby 风格的 NFO（XML）。
 *
 * 只解析 ElevenTV 媒体库用得到的字段；缺失字段保持 null / 空表，绝不抛异常——
 * 一个损坏的 NFO 不能拖垮整次扫描，最坏情况就是当它不存在。
 * 图片地址只接受 http(s) 链接：本机的相对路径（如 `poster.jpg`）当前无法直接加载。
 */
object NfoParser {

    private const val MAX_CAST = 12
    private val DIGITS = Regex("""\d+""")
    private val YEAR = Regex("""(?:19|20)\d{2}""")

    /**
     * 解析工厂按线程复用：每次 `newInstance` 都要重新加载并校验工厂，
     * 扫描时一次要读几百个 NFO，这笔开销会明显拖慢导入。
     * `DocumentBuilder` 本身不是线程安全的，所以每个线程各持一份、每次新建 builder。
     */
    private val factory: ThreadLocal<DocumentBuilderFactory?> = ThreadLocal.withInitial {
        runCatching {
            DocumentBuilderFactory.newInstance().also { f ->
                f.isNamespaceAware = false
                // 关键安全配置采用失败关闭（审查 2.2.27）：禁用 DTD 与外部实体的任一
                // 设置失败就返回 null，parse 按无法识别处理——宁可这条 NFO 不导入，
                // 也不在未确认防护生效的情况下继续解析。
                f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                f.setFeature("http://xml.org/sax/features/external-general-entities", false)
                f.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                // 以下为纵深防御：XInclude / 实体展开 / JAXP 1.5 外部访问限制。
                // 个别 Android 版本的工厂不支持对应属性；核心 DTD 禁止已经生效，
                // 这里设置失败不影响安全基线。
                runCatching { f.isXIncludeAware = false }
                runCatching { f.isExpandEntityReferences = false }
                runCatching { f.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "") }
                runCatching { f.setAttribute("http://javax.xml.XMLConstants/property/accessExternalSchema", "") }
            }
        }.getOrNull()
    }

    fun parse(xml: String): ParsedNfo {
        val text = xml.trim().removePrefix("\uFEFF")
        if (text.isEmpty()) return ParsedNfo.Unknown
        val builder = factory.get()?.newDocumentBuilder() ?: return ParsedNfo.Unknown
        // 即使平台解析器绕过了 DTD 开关，也不允许它去读取外部实体
        builder.setEntityResolver { _, _ -> InputSource(StringReader("")) }
        val doc = runCatching {
            builder.parse(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)))
        }.getOrNull() ?: return ParsedNfo.Unknown
        val root = doc.documentElement ?: return ParsedNfo.Unknown
        return when (root.tagName.lowercase(Locale.ROOT)) {
            "movie" -> ParsedNfo.Movie(metaOf(root))
            "tvshow" -> ParsedNfo.TvShow(metaOf(root))
            "episodedetails", "episode" -> ParsedNfo.Episode(episodeOf(root))
            else -> ParsedNfo.Unknown
        }
    }

    private fun metaOf(root: Element): NfoMeta {
        val rating = parseRating(root)
        val runtime = root.textOf("runtime")?.let { raw ->
            DIGITS.find(raw)?.value?.toIntOrNull()
        }?.takeIf { it > 0 }
        val cast = root.childElements("actor").mapNotNull { actor ->
            val name = actor.textOf("name") ?: return@mapNotNull null
            CastMember(
                name = name,
                character = actor.textOf("role") ?: actor.textOf("character"),
                profileUrl = actor.textOf("thumb")?.takeIf { isHttpUrl(it) },
            )
        }.distinctBy { it.name }.take(MAX_CAST)

        val thumbs = root.childElements("thumb")
        val poster = thumbs.firstOrNull { el ->
            val aspect = el.getAttribute("aspect").lowercase(Locale.ROOT)
            aspect.isEmpty() || aspect == "poster" || aspect == "cover"
        }?.textContent?.trim()?.takeIf { isHttpUrl(it) }
        val backdrop = root.childElements("fanart")
            .flatMap { it.childElements("thumb") }
            .mapNotNull { it.textContent?.trim()?.takeIf { url -> isHttpUrl(url) } }
            .firstOrNull()
            ?: thumbs.firstOrNull { el ->
                el.getAttribute("aspect").lowercase(Locale.ROOT) in setOf("fanart", "backdrop")
            }?.textContent?.trim()?.takeIf { isHttpUrl(it) }

        return NfoMeta(
            title = root.textOf("title"),
            originalTitle = root.textOf("originaltitle") ?: root.textOf("original_title"),
            year = root.textOf("year")?.toIntOrNull()
                ?: firstYear(root.textOf("premiered") ?: root.textOf("releasedate")),
            overview = root.textOf("plot") ?: root.textOf("outline"),
            rating = rating,
            runtimeMin = runtime,
            genres = root.allTextOf("genre"),
            cast = cast,
            posterUrl = poster,
            backdropUrl = backdrop,
            tmdbId = root.uniqueId("tmdb")?.toIntOrNull()
                ?: root.textOf("tmdbid")?.toIntOrNull(),
            imdbId = root.uniqueId("imdb")
                ?: root.textOf("imdbid")?.takeIf { it.isNotBlank() },
            doubanId = root.uniqueId("douban")?.takeIf { it.isNotBlank() }
                ?: root.textOf("doubanid")?.takeIf { it.isNotBlank() },
            franchise = root.childElements("set").firstOrNull()?.textOf("name"),
        )
    }

    private fun episodeOf(root: Element): NfoEpisode {
        val still = root.childElements("thumb")
            .mapNotNull { it.textContent?.trim()?.takeIf { url -> isHttpUrl(url) } }
            .firstOrNull()
        return NfoEpisode(
            title = root.textOf("title"),
            overview = root.textOf("plot") ?: root.textOf("outline"),
            rating = parseRating(root),
            stillUrl = still,
            season = root.textOf("season")?.toIntOrNull(),
            episode = root.textOf("episode")?.toIntOrNull(),
        )
    }

    private fun parseRating(root: Element): Double? {
        val direct = root.textOf("rating")?.toDoubleOrNull()
        if (direct != null) return normalizeRating(direct)
        // 新版 Kodi 写法：<ratings><rating><value>7.8</value></rating></ratings>
        for (r in root.childElements("ratings").flatMap { it.childElements("rating") }) {
            val value = r.textOf("value")?.toDoubleOrNull()
                ?: r.textContent?.trim()?.toDoubleOrNull()
            if (value != null) normalizeRating(value)?.let { return it }
        }
        return null
    }

    private fun normalizeRating(v: Double): Double? = when {
        v <= 0.0 -> null
        v <= 10.0 -> v
        // 少数 NFO 用百分制，顺手归一到 10 分制
        v <= 100.0 -> v / 10.0
        else -> null
    }

    private fun firstYear(date: String?): Int? =
        date?.let { YEAR.find(it)?.value?.toIntOrNull() }

    private fun Element.uniqueId(type: String): String? =
        childElements("uniqueid")
            .firstOrNull { it.getAttribute("type").equals(type, ignoreCase = true) }
            ?.textContent?.trim()?.takeIf { it.isNotEmpty() }

    private fun Element.childElements(tag: String): List<Element> {
        val out = ArrayList<Element>()
        val nodes = childNodes
        for (i in 0 until nodes.length) {
            val n = nodes.item(i)
            if (n.nodeType == Node.ELEMENT_NODE) {
                val el = n as Element
                if (el.tagName.equals(tag, ignoreCase = true)) out += el
            }
        }
        return out
    }

    private fun Element.textOf(tag: String): String? =
        childElements(tag).firstOrNull()?.textContent?.trim()?.takeIf { it.isNotEmpty() }

    private fun Element.allTextOf(tag: String): List<String> =
        childElements(tag).mapNotNull { it.textContent?.trim()?.takeIf { s -> s.isNotEmpty() } }

    private fun isHttpUrl(s: String): Boolean =
        s.startsWith("http://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true)
}
