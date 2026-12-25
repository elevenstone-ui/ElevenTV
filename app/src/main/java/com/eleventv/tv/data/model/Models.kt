package com.eleventv.tv.data.model

import com.eleventv.tv.data.nfs.NfsPaths

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder as JsonDecoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * 数据模型。
 *
 * 前半部分按 `spec/api-contract.yaml` 的结构建立（字段名与契约一致，客户端可忽略未知字段）；
 * 后半部分是本地 SMB 媒体库的实体——本应用没有服务端，这些实体是契约结构在客户端的落地形态。
 */

// ==================== 契约结构 ====================

@Serializable
data class RemoteImage(
    val url: String,
    val width: Int = 0,
    val height: Int = 0,
    val blurhash: String? = null,
    @SerialName("dominantColor") val dominantColor: String? = null,
)

@Serializable
data class ImageSet(
    val poster: RemoteImage? = null,
    val backdrop: RemoteImage? = null,
    val thumbnail: RemoteImage? = null,
)

@Serializable
data class PlaybackHint(
    val episodeId: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
)

/**
 * 海报角标。
 *
 * 四种都是**文字角标**：「4K」是行业通用写法，HDR / DV 是缩写，做成图标反而认不出
 * （2.2 已删掉 `ic_badge_hdr` / `ic_badge_dolby_vision` 两张旧矢量字标）。
 *
 * [ANIME] 只在**首页主视觉**上画。海报墙里每一张卡都已经处在对应的分类页里，再贴一枚
 * 「动漫」只是重复用户已知的信息，还占掉海报左上角最显眼的位置；主视觉没有分类上下文，
 * 那枚标签才有说明作用。过滤发生在渲染层（`ui/components/Cards.kt` 的 `posterBadges`），
 * 数据层照旧给全量角标——两份 UI 共用同一份 `badges`，在数据层删会把主视觉的一起删掉。
 */
@Serializable
enum class PosterBadge {
    /** 4K / UHD */
    UHD,

    /** 任意 HDR 规格（HDR / HDR10 / HDR10+ / HLG） */
    HDR,

    /** 杜比视界 */
    DOLBY_VISION,

    /** 动漫（没有技术角标时才补上；只在主视觉上画） */
    ANIME,
}

/** 行/网格里的条目。 */
@Serializable
data class TitleSummary(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    /**
     * 结构化元信息（年份 / 类型 / 分钟 / 季集数），展示名由 UI 层按资源拼。
     *
     * 海报卡副标题不再由数据层拼「166 分钟 / 共 2 季」这种语言相关的文案；
     * `subtitle` 保留给「文案本就该由调用方定」的场景（系列卡的「N 部」）。
     */
    val meta: List<MetaItem> = emptyList(),
    val images: ImageSet = ImageSet(),
    val rating: Double? = null,
    /**
     * 海报左上角角标，按显示顺序给出。
     *
     * 分辨率与动态范围是两条独立信息，二选一必然丢掉用户想看的那条；
     * 具体画文字还是画图标由 UI 决定，模型只表达「是什么」。
     */
    val badges: List<PosterBadge> = emptyList(),
    /** 0..1 */
    val progress: Float? = null,
    val playback: PlaybackHint? = null,
    /** 本地扩展：媒体类型，客户端据此决定进哪一屏 */
    val kind: MediaKind = MediaKind.MOVIE,
    /**
     * 上映 / 首播年份，播放器与筛选排序共用。刮不到就是 null。
     *
     * 2.2.2 起从 [LibraryEntry] 透传下来：海报墙要按年份筛选，而这些判断不能靠
     * UI 再去反查实体——[TitleSummary] 是页面唯一的数据契约。
     */
    val year: Int? = null,
    /** 入库时间（毫秒），「按添加时间」排序用；老数据没有这个值时是 0 */
    val addedAt: Long = 0L,
    /** 类型标签（科幻、剧情…），按类型筛选用 */
    val genres: List<String> = emptyList(),
    /** 是否已看过：进度到 90%，或这个文件进过「看过」集合（口径同 [PlaybackRecord.watched]） */
    val watched: Boolean = false,
)

/** 首页一行。 */
@Serializable
data class Row(
    val id: String,
    val title: String,
    val cardType: CardType = CardType.Poster,
    val items: List<TitleSummary> = emptyList(),
    /** 类型行带上 [MediaKind]，UI 层按资源翻译行标题；Wide 行与「最近添加」行为 null */
    val kind: MediaKind? = null,
)

/**
 * 卡片形态。
 *
 * 只有两种：竖版海报（网格/海报墙）与横版（「继续播放」）。曾经的 `Text` 分支
 * 在渲染层从来没有实现过，留着只会让人以为「有个纯文字行的功能」。
 */
@Serializable
enum class CardType { Poster, Wide }

@Serializable
data class HomeResponse(val rows: List<Row> = emptyList())

@Serializable
data class PageInfo(val cursor: String? = null, val hasMore: Boolean = false)

@Serializable
data class PagedTitles(val items: List<TitleSummary> = emptyList(), val page: PageInfo = PageInfo())

/** 错误结构：code 决定展示哪个错误态，retryable 决定是否给「重试」。 */
@Serializable
data class Problem(
    val code: String,
    val message: String,
    val retryable: Boolean = true,
    val retryAfterMs: Long? = null,
    val traceId: String? = null,
)

// ==================== 本地媒体库实体 ====================

/** 媒体类型。首页与分类页一一对应。 */
@Serializable
enum class MediaKind {
    MOVIE, SERIES, ANIME, VARIETY, DOCUMENTARY;

    val label: String
        get() = when (this) {
            MOVIE -> "电影"
            SERIES -> "剧集"
            ANIME -> "动漫"
            VARIETY -> "综艺"
            DOCUMENTARY -> "纪录片"
        }

    companion object {
        /**
         * 按刮削到的类型标签判定归类，命中不了返回 null（沿用扫描阶段的判断）。
         *
         * 扫描只能看文件名和目录名，`/剧集/进击的巨人/` 这种命名注定被猜成剧集；
         * TMDB 的类型是这部片**实际是什么**，所以刮完以它为准。
         * 顺序即优先级：动画 > 综艺。「动画纪录片」这种极少，动画标签更具体。
         *
         * 注意：**只对「剧集形态」生效**（见 [LibraryEntry.effectiveKind]）。
         * 电影类内容（kind == MOVIE）永远留在「电影」：《灌篮高手》是动画，但它是
         * 剧场版电影，按用户的归类习惯它属于「电影」，不被 genres 拉进「动漫」。
         * 纪录片分类已移除：命中纪录片标签的剧集形态条目归入「剧集」。
         */
        fun fromGenres(genres: List<String>): MediaKind? = when {
            genres.matchesAny("动画", "动漫", "animation", "anime") -> ANIME
            genres.matchesAny("真人秀", "脱口秀", "综艺", "reality", "talk", "variety") -> VARIETY

            genres.matchesAny("纪录片", "记录片", "纪实", "documentary") -> SERIES
            else -> null
        }

        private fun List<String>.matchesAny(vararg keys: String): Boolean =
            any { genre -> keys.any { genre.contains(it, ignoreCase = true) } }
    }
}

/**
 * 一个媒体库根目录：共享内相对路径 + 用户指定的类型。
 *
 * [kind] 为 null 表示「自动」——由文件名/目录名解析推断；
 * 用户明确指定（如 Movie → 电影、Tv → 剧集）时扫描器直接采用，不再猜。
 */
@Serializable(with = MediaRootSerializer::class)
data class MediaRoot(
    val path: String,
    val kind: MediaKind? = null,
)

/**
 * [MediaRoot] 的兼容序列化。
 *
 * 旧版本把根目录存成纯字符串列表，升级后不能让用户的配置变成 `.corrupt`：
 * 反序列化时字符串与对象两种形态都接受；序列化恒写对象。
 */
object MediaRootSerializer : KSerializer<MediaRoot> {

    private val delegate = JsonElement.serializer()

    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun deserialize(decoder: JsonDecoder): MediaRoot {
        val elem = decoder.decodeSerializableValue(delegate)
        return when (elem) {
            is JsonPrimitive -> MediaRoot(path = elem.jsonPrimitive.content.trim('/'), kind = null)
            is JsonObject -> MediaRoot(
                path = elem["path"]?.jsonPrimitive?.content?.trim('/') ?: "",
                kind = elem["kind"]?.jsonPrimitive?.content?.let { name ->
                    MediaKind.entries.firstOrNull { it.name == name }
                },
            )
            else -> MediaRoot("", null)
        }
    }

    override fun serialize(encoder: Encoder, value: MediaRoot) {
        encoder.encodeSerializableValue(
            delegate,
            buildJsonObject {
                put("path", value.path)
                value.kind?.let { put("kind", it.name) }
            },
        )
    }
}

/**
 * 连接协议。
 *
 * [SMB] 走 smbj 私有栈；[WEBDAV] 走标准 HTTP，取流交给 Media3 自带的 `HttpDataSource`。
 * 后者的价值不在「功能更多」，而在**连接管理是别人写的**：重连、退避、Range 断点续传
 * 都不需要自己维护——SMB 那边每一条都要手写，且每次 NAS 抖动都要重新调参。
 *
 * [NFS] 走自研 NFSv3（ONC RPC + mountd，见 `data/nfs`）。NFS 没有密码认证，按来源 IP
 * 与 AUTH_SYS 的 uid/gid 授权；导出路径填 [SmbServer.share]，取流走 `NfsDataSource`。
 */
@Serializable
enum class StorageProtocol {
    SMB,
    WEBDAV,
    NFS,

    /**
     * 本机 / USB 存储（2.4.16）。
     *
     * 不联网：直接按绝对路径读设备上的目录（内部存储 `/storage/emulated/0`、
     * U 盘/SD 卡 `/storage/XXXX-XXXX`）。[SmbServer.host] 复用为本地根目录的绝对路径，
     * [SmbServer.share] 留空，其余网络字段忽略；Android 11+ 需要「所有文件访问权限」。
     */
    LOCAL;

    val label: String
        get() = when (this) {
            SMB -> "SMB"
            WEBDAV -> "WebDAV"
            NFS -> "NFS"
            LOCAL -> "Local"
        }

    /** 该协议的默认端口（本地存储不走网络，恒为 0） */
    val defaultPort: Int
        get() = when (this) {
            SMB -> 445
            WEBDAV -> 5005
            NFS -> 2049
            LOCAL -> 0
        }
}

/** 网络存储服务器配置（SMB 或 WebDAV）。 */
@Serializable
data class SmbServer(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = 445,
    /** 共享名，如 `media`、`video`；WebDAV 下不使用（恒为空） */
    val share: String,
    val username: String = "",
    val password: String = "",
    /** 共享内的起始路径，空 = 根（旧字段，保留兼容；新配置请用 [mediaRoots]） */
    val rootPath: String = "",
    /** 旧版多目录字段：纯路径字符串，无类型信息。保留兼容旧数据 */
    val rootPaths: List<String> = emptyList(),
    /**
     * 媒体库根目录列表：路径 + 类型映射（Movie → 电影、Tv → 剧集）。
     * 一个 NAS 上多类内容分目录存放时逐个选，扫描器逐根遍历、按指定类型归类。
     * 空表示沿用 [rootPaths] / [rootPath]。
     */
    val mediaRoots: List<MediaRoot> = emptyList(),
    val enabled: Boolean = true,
    // ---- 以下仅 WebDAV 使用 ----
    /** 连接协议。默认 SMB：旧配置反序列化后行为完全不变 */
    val protocol: StorageProtocol = StorageProtocol.SMB,
    /** 走 HTTPS。仅 WebDAV 有效；自签证书需配合 [tlsFingerprint] 显式信任 */
    val tls: Boolean = false,
    /**
     * 用户确认信任的服务器叶子证书 SHA-256 指纹（64 位小写十六进制，空 = 只信系统 CA）。
     *
     * 自签 HTTPS NAS 的证书无法通过系统信任库校验。测试连接失败时界面展示证书指纹，
     * 用户核对后信任才写入这里；之后扫描与播放只在「系统校验通过」或「叶子证书指纹
     * 与本值完全一致」时放行。旧 `servers.json` 没有该字段，反序列化自动落到空串。
     */
    val tlsFingerprint: String = "",
    /** NFS AUTH_SYS 的身份 uid（仅 NFS 使用；NFS 无密码认证，NAS 按来源 IP + uid/gid 授权） */
    val nfsUid: Int = 1000,
    /** NFS AUTH_SYS 的身份 gid（仅 NFS 使用） */
    val nfsGid: Int = 1000,
    /**
     * NFS 管线化（L2）：收发分离 + xid 多路复用，单连接允许多个请求同时在途，
     * 播放/扫描吞吐更高。默认关闭走串行（2.2.29 起的稳定路径）；老配置无此字段
     * 反序列化落到 false，行为完全不变。协议核心改动，出问题可单独关掉回退。
     */
    val nfsPipelined: Boolean = false,
    /** WebDAV 路径前缀（如 `/media`），空 = 服务器根 */
    val basePath: String = "",
    /**
     * 上次扫描成功的毫秒时间戳（0 = 从未扫过）。
     *
     * 2.2.3 起设置页的服务器卡片显示「最近扫描」。扫描是整库重建，一次扫描覆盖
     * 所有启用的服务器，所以这里只记录「这台服务器上次参与成功扫描的时刻」，
     * 不区分它这次扫到了多少。老数据没有这个字段，反序列化自动落到 0。
     */
    val lastScanAt: Long = 0,
) {
    val display: String
        get() = when {
            protocol == StorageProtocol.LOCAL -> localRootPath.ifBlank { host.trim() }
            port == 445 -> host
            else -> "$host:$port"
        }

    /** 本地存储的根目录绝对路径（仅 [StorageProtocol.LOCAL] 使用；空 = 未配置） */
    val localRootPath: String
        get() {
            val t = host.trim().replace('\\', '/')
            if (t.isEmpty()) return ""
            val collapsed = t.replace(Regex("/+"), "/")
            return if (collapsed.length > 1) collapsed.trimEnd('/') else collapsed
        }

    /**
     * WebDAV 根 URL。
     *
     * 端口按协议补默认值：从 SMB 切到 WebDAV 却没改端口时，`port` 还停在 445，
     * 直接拼进 URL 就是个必然连不上的地址——所以协议与端口不匹配时按标准端口算。
     */
    val baseUrl: String
        get() {
            val scheme = if (tls) "https" else "http"
            val standard = if (tls) 443 else 80
            val p = if (port == 445) standard else port
            val root = encodeUrlPath(basePath.trim('/'))
            return buildString {
                append(scheme).append("://").append(host.trim())
                if (p != standard) append(':').append(p)
                if (root.isNotEmpty()) append('/').append(root)
            }
        }

    /** 共享内相对路径 → 完整的 WebDAV 文件 URL */
    fun davUrl(relPath: String): String {
        val clean = encodeUrlPath(relPath.trim('/'))
        return if (clean.isEmpty()) "$baseUrl/" else "$baseUrl/$clean"
    }

    /**
     * 规范化后的 NFS 导出路径（保证前导 `/`，空串表示未填）。
     *
     * `share` 在 NFS 下复用为导出路径（如 `/volume1/media`）：它同时参与文件 id 的组成
     * （`serverId|share|path`），保持同一字段可让播放记录在协议字段升级后仍能对上。
     */
    val nfsExportPath: String
        get() = NfsPaths.normalizeExport(share)

    /** 设置页卡片展示用的 NFS 地址（不进请求，只给人看） */
    val nfsUrl: String
        get() {
            val portPart = if (port == NFS_DEFAULT_PORT || port == 445) "" else ":$port"
            return "nfs://${host.trim()}$portPart${nfsExportPath}"
        }

    /** 实际生效的扫描根：mediaRoots 优先，依次回落到旧字段 */
    val roots: List<MediaRoot>
        get() = mediaRoots.map { it.copy(path = it.path.trim('/')) }
            .filter { it.path.isNotBlank() }
            .ifEmpty {
                rootPaths.map { MediaRoot(it.trim('/')) }.filter { it.path.isNotBlank() }
            }
            .ifEmpty { listOf(MediaRoot(rootPath.trim('/'))) }

    companion object {
        /** NFS 默认端口（rpcbind 会告知 nfsd 的实际端口，这里只作配置默认值与展示省略） */
        const val NFS_DEFAULT_PORT = 2049

        /**
         * 逐段百分号编码。
         *
         * 不能整串 `URLEncoder.encode`：那会把 `/` 也编成 `%2F`，所有多级目录全部 404。
         * 也不能完全不编：中文剧名、空格、`#`、`?` 在文件名里都很常见，不编就是 400 或串味。
         */
        internal fun encodeUrlPath(path: String): String =
            path.split('/').joinToString("/") { seg ->
                java.net.URLEncoder.encode(seg, "UTF-8")
                    .replace("+", "%20")
                    .replace("%2F", "/")
            }
    }
}

/** 服务器测速结果：连通性测试顺带下载一段真实文件算出的吞吐。 */
data class ThroughputSample(
    /** 实测下载速度，MB/s（十进制，1 MB = 1_000_000 字节，与网速习惯一致） */
    val mbPerSec: Double,
    /** 实际读取的字节数 */
    val bytesRead: Long,
    /** 耗时毫秒 */
    val elapsedMs: Long,
    /** 参与测速的文件名（让用户知道量的是哪段） */
    val samplePath: String,
)

/** 单个媒体文件（一集或一部电影）。 */
@Serializable
data class MediaFile(
    /** 形如 `serverId|share|path`，全局唯一 */
    val id: String,
    val serverId: String,
    val share: String,
    val path: String,
    val fileName: String,
    val sizeBytes: Long = 0L,
    val modifiedAt: Long = 0L,
    val seasonNumber: Int = 1,
    val episodeNumber: Int = 1,
    /**
     * 一文件多集（2.4.19）：`S01E01-E02` 这类文件覆盖的最后一集；单集文件为 null。
     * 只在 [episodeNumber] 之后且大于它时才算范围，旧库 JSON 没有此字段按 null 处理。
     */
    val episodeTo: Int? = null,
    /**
     * 季号 / 集号是否真的识别出来了（文件名、目录规则、NFO 或手动指定）。
     *
     * 扫描时没识别到的统一落默认占位 1，但写 NFO 时不能把占位的 1 当成 S01E01 写出去，
     * 否则 Kodi / Jellyfin 会把未编号的视频归错季（审查 P2-4）。旧库 JSON 没有这两个
     * 字段时按默认 true 反序列化，行为与之前一致、不丢数据。
     */
    val seasonKnown: Boolean = true,
    val episodeKnown: Boolean = true,
    /** 所在媒体根目录的类型覆写（用户在引导/设置里指定的），null = 按文件名自动推断 */
    val kindOverride: MediaKind? = null,
    val durationMs: Long = 0L,
    /** 单集标题（刮削后） */
    val episodeTitle: String? = null,
    /** 单集简介 */
    val episodeOverview: String? = null,
    /** 单集剧照 */
    val stillUrl: String? = null,
    /**
     * 单集剧照手动锁定（2.4.2）。
     *
     * 同条目级 [LibraryEntry.posterLocked] 的语义：用户在详情页「更换图片 → 单集剧照」里
     * 手选剧照后置 true，自动/强制刮削、NFO 导入、扫描继承与合并都保留 [stillUrl]；
     * 「解除剧照锁定」或换作品（重新匹配/解除匹配锁定）时清掉。
     * 带默认值 false：老库反序列化自动补 false，行为不变。
     */
    val stillLocked: Boolean = false,
    /** 单集评分 */
    val rating: Double? = null,
    val quality: String? = null,
    /**
     * 视频编码，从**文件名**里的编码标记识别（H.265 / H.264 / AV1 / VP9）。
     *
     * 这是「文件名声明的编码」，不是实际媒体流编码——真正的 TrackInfo 只有播放时
     * 才拿得到。文件名没写编码时为 null，按规范不展示、不猜。
     */
    val codec: String? = null,
)

/** 一个文件覆盖的集数（2.4.19）：普通文件 1，一文件多集（`S01E01-E02`）按范围算 */
val MediaFile.episodeSpan: Int
    get() = episodeTo?.takeIf { it > episodeNumber }
        ?.let { (it - episodeNumber + 1).coerceAtMost(101) }
        ?: 1

/**
 * 参演艺人。
 *
 * 只存展示与筛选需要的三个字段：名字（同时是筛选键）、角色名、头像。
 * 不存 TMDB 人物 id 之外的扩展信息——本地库没有人物详情页，
 * 点进去是「这个人在我库里还有哪些片」。
 */
@Serializable
data class CastMember(
    val name: String,
    /** 角色名，剧集可能为空（客串、配音） */
    val character: String? = null,
    val profileUrl: String? = null,
    val personId: Int? = null,
)

/** 媒体库条目：一部电影，或一部剧（含全部季与集）。 */
@Serializable
data class LibraryEntry(
    val id: String,
    val kind: MediaKind,
    /** 原始标题（来自文件名/文件夹名），刮削前显示它 */
    val rawTitle: String,
    val year: Int? = null,
    val files: List<MediaFile> = emptyList(),
    /** 最近添加时间（取文件修改时间最大值），用于「最近添加」排序 */
    val addedAt: Long = 0L,
    // ---- 以下由刮削填充 ----
    val title: String? = null,
    val originalTitle: String? = null,
    val overview: String? = null,
    val rating: Double? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val genres: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    /**
     * 参演艺人，按演职员表（billing）顺序。
     *
     * 刮削填充；老库没有这个字段，反序列化时按空表处理（`ignoreUnknownKeys` + 默认值），
     * 重新刮一次就会出现。
     */
    val cast: List<CastMember> = emptyList(),
    val runtimeMin: Int? = null,
    val tmdbId: Int? = null,
    val imdbId: String? = null,
    val doubanId: String? = null,
    /** Bangumi 条目 id（2.4.16）：来源为 Bangumi 时写入，重新匹配弹窗据此标记「当前匹配」 */
    val bangumiId: Int? = null,
    /** 季简介：seasonNumber → overview */
    val seasonOverviews: Map<Int, String> = emptyMap(),
    val seasonPosters: Map<Int, String> = emptyMap(),
    val scrapedAt: Long = 0L,
    val scrapeSource: String? = null,
    /**
     * 全剧总集数（TMDB 的 number_of_episodes / 豆瓣的 episodes_count），剧集才有。
     * null 表示尚未刮削到或该数据源不提供；详情页据此显示「共 N 集 · 库里 M 集」。
     * 带默认值：旧版 library.json 反序列化时自动取 null，不影响 stableId / 播放记录。
     */
    val totalEpisodes: Int? = null,
    /**
     * 每季总集数（seasonNumber → 该季集数），来自 TMDB 季详情的 episodes 数组长度。
     * 多季剧集详情页按季显示「第 N 季 · 共 X 集 · 库里 Y 集」用。
     * 豆瓣源不提供；拿不到的季不出现在表里，UI 侧对该季只显示库里集数。
     * 带默认值：旧库反序列化取空表，不影响 stableId / 播放记录。
     */
    val seasonEpisodeCounts: Map<Int, Int> = emptyMap(),
    /**
     * 所属系列名（如「哈利·波特」「复仇者联盟」），来自 TMDB 的
     * `belongs_to_collection.name`，「系列」分类页按它分组。
     *
     * 只有电影会填：TMDB 的 collection 是电影系列的组织方式，剧集没有。
     * 带默认值 null：老库反序列化自动取 null，重新刮削后才出现。
     */
    val franchise: String? = null,
    /**
     * 系列封面（2.4.2）：用户在「系列」详情页手动为该系列选定的海报。
     *
     * 同一系列的所有电影条目同步写同一份值，任一条目被删/重扫仍有其他条目持有；派生
     * 系列入口优先取锁定者的 [franchisePosterUrl]。解锁时清空并回到「系列内最近添加
     * 且有海报的电影」默认规则。带默认值 null 兼容旧库。
     */
    val franchisePosterUrl: String? = null,
    /** 系列封面是否被手动锁定（2.4.2），语义同 [franchisePosterUrl]。 */
    val franchisePosterLocked: Boolean = false,
    /**
     * 手动纠正匹配后锁定。
     *
     * 刮削是「尽力而为」的自动匹配：同名不同的片/剧会被选错（错配），而自动重刮
     * 只会**再选一次同样的错**。用户在详情页从候选里手动挑了正确条目后，该字段
     * 置 true，后续的全量/单条自动刮削一律跳过这条，防止刚纠正的匹配被冲掉。
     * 想恢复自动刮削：详情页「解除锁定」。
     * 带默认值 false：老库反序列化自动补 false，行为不变。
     */
    val matchLocked: Boolean = false,
    /**
     * 用户解除匹配锁定后、等待自动刮削重新接管的标记。
     *
     * 解除锁定时条目仍保留现有海报/简介（不立刻清空），只把 [matchLocked] 置 false 并把
     * 本字段置 true：下次「刮削未刮削」或扫描后的自动刮削会把它重新纳入目标（否则它
     * 已经是 scraped 状态，永远轮不到自动匹配）。自动刮削成功写回时清回 false。
     * 带默认值 false：老库反序列化自动补 false，行为不变。
     */
    val matchUnlocked: Boolean = false,
    /**
     * 手动选定并锁定的海报（2.4.1）。
     *
     * 用户在详情页「更换图片」里挑了某张海报后置 true：后续自动刮削（含强制重刮）、
     * NFO 导入、扫描继承/合并都保留 [posterUrl]，不再覆盖。背景图同理见 [backdropLocked]。
     * 想恢复自动：详情页「更换图片」里点「解除海报锁定」（只清锁，保留当前图片）；
     * 重新匹配到另一部作品或「解除匹配锁定」时，图片锁一并清掉——换了作品，旧图不再适用。
     * 带默认值 false：老库反序列化自动补 false，行为不变。
     */
    val posterLocked: Boolean = false,
    /**
     * 手动选定并锁定的背景图（2.4.1），语义同 [posterLocked]。
     * 带默认值 false：老库反序列化自动补 false，行为不变。
     */
    val backdropLocked: Boolean = false,
    /**
     * 该条目的元数据来自扫描时读取的本地 NFO（movie.nfo / tvshow.nfo / 单集 NFO）。
     *
     * 有 NFO 的条目在扫描时就被填好并标记为已刮削，自动刮削会跳过它，
     * 避免本地整理好的信息被联网结果覆盖；重新扫描时 NFO 优先于旧刮削结果。
     * 带默认值 false：老库反序列化自动补 false，行为不变。
     */
    val nfoImported: Boolean = false,
) {
    val displayTitle: String get() = title ?: rawTitle

    /**
     * 菜单归类用的类型：**刮削到的标签优先**，没标签才用扫描阶段按文件名/目录猜的 [kind]。
     *
     * 只影响「归到哪个顶部菜单」，不影响播放形态——详情页仍按 [kind] 渲染
     * （电影是单文件、剧集按季按集），所以归类判断是派生属性，不写回 [kind]。
     * 用派生属性而不是在刮削时改写 [kind]：老库已经存了 genres，改完立即生效，
     * 不需要全库重新扫描或重新刮削。
     *
     * ## 两条硬规则（2.1.47 起）
     *
     * 1. **电影类内容恒归「电影」**：`kind == MOVIE` 时 genres 不参与。
     *    「动画」标签不再把剧场版电影（《灌篮高手》《哪吒》）拉进「动漫」，
     *    只有剧集类动漫才归「动漫」。
     * 2. **纪录片分类已移除**：扫描形态是 DOCUMENTARY 的条目归入「剧集」
     *    （纪录片大多是单季或多集的系列化内容，放在剧集里按季浏览反而顺）。
     *    [MediaKind.DOCUMENTARY] 枚举值保留——老库 JSON 里存过它，删枚举会
     *    让旧配置反序列化报错；只是不再出现在任何菜单与归类里。
     */
    val effectiveKind: MediaKind
        get() {
            if (kind == MediaKind.MOVIE) return MediaKind.MOVIE
            val fromGenres = MediaKind.fromGenres(genres)
            if (fromGenres != null) return fromGenres
            return when (kind) {
                MediaKind.DOCUMENTARY -> MediaKind.SERIES
                else -> kind
            }
        }

    /** 是否已刮削（有海报或简介即算） */
    val scraped: Boolean get() = scrapedAt > 0L

    /**
     * 剧情故事线序号（1-based），用于「系列」内按故事线排序。
     *
     * 星球大战的中文副标题（幽灵的威胁 / 帝国反击战）不带数字，按上映年或字典序都
     * 排不出 I→IX 的剧情线，只能读**英文原名**里的集序（`Episode I`…`Episode IX`，
     * 罗马数字 1~9）。普通系列（异形 / 哈利波特 / 复联）没有 Episode 编号，返回 null，
     * 排序时退化到上映年 + 片名编号，现状不变。
     *
     * 取 `originalTitle`（TMDB 的 original_title / original_name）而非 `title`：
     * 中文库的 title 往往是本地化译名，集序编号只在英文原名里稳定出现。
     */
    val storyLineNumber: Int?
        get() {
            // 只认 "Episode N"（阿拉伯或罗马数字 1~9）：星战正传/前传的集序只在
            // "Episode I…IX" 里稳定出现。刻意**不**匹配 Part / Chapter——
            // 「哈利波特与死亡圣器 第1/2部分」(Deathly Hallows Part 1/2) 的
            // "Part 1/2" 不是剧情线序号，把它当故事线会把 7 部前 6 部（null）顶到
            // 后面、2 个 Part 顶到最前，整列乱掉。
            //
            // 两个字段都查：英文原名（originalTitle）通常带 "Episode N"，但部分老数据
            // 的 originalTitle 没刮到、只刮了本地化 title；任一命中即可提取，避免漏判。
            for (source in listOfNotNull(originalTitle?.trim(), title?.trim())) {
                if (source.isBlank()) continue
                val m = STORY_LINE_NUMBER_REGEX.find(source) ?: continue
                val raw = m.groupValues[1].uppercase()
                val n = raw.toIntOrNull() ?: romanToInt(raw)
                if (n != null) return n
            }
            return null
        }

    val seasons: List<Int> get() = files.map { it.seasonNumber }.distinct().sorted()

    /** 库里实际覆盖的集数：一文件多集（2.4.19）按范围累加，不是文件个数 */
    val episodeCount: Int get() = files.sumOf { it.episodeSpan }

    /**
     * 主文件：电影用第一个，剧集用第一集。
     *
     * 2.4.18：第 0 季是特别篇，排序时排在所有正片之后——否则「只有特别篇排在最前」的条目
     * 按「播放」会先播特别篇而不是 S1E1。只有特别篇时它仍然会被选中。
     */
    val primaryFile: MediaFile? get() = files.minByOrNull { file ->
        val specialsRank = if (file.seasonNumber == 0) 1 else 0
        specialsRank * 1_000_000 + file.seasonNumber * 1000 + file.episodeNumber
    }

    fun filesOfSeason(season: Int): List<MediaFile> =
        files.filter { it.seasonNumber == season }.sortedBy { it.episodeNumber }

    companion object {
        /**
         * 抓英文原名里的剧情集序：`Episode I` / `Episode IV` / `Part II` / `Chapter 3` 等。
         * 数字部分允许阿拉伯或罗马数字（I~IX 足够，星战正传 9 部）；`-?\d*` 兜底纯数字。
         * 取的是**第一个**命中的编号——"Star Wars: Episode V - The Empire" 里的 V 就是 5。
         */
        // 只匹配 "Episode <编号>"：编号为阿拉伯或罗马数字（1~9）。
        // 刻意不含 part/chapter —— 哈利波特的 "Deathly Hallows Part 1/2" 不是剧情线。
        private val STORY_LINE_NUMBER_REGEX =
            Regex("(?i)\\bepisode\\s*(-?\\d+|IX|IV|VI|VIII|VII|II|III|V|I)\\b")

        /** 罗马数字 → int。只认 1~9（星战正传 + 前传集序够用），直接查表最稳 */
        private fun romanToInt(s: String): Int? = ROMAN_TO_INT[s.uppercase()]

        private val ROMAN_TO_INT = mapOf(
            "I" to 1, "II" to 2, "III" to 3, "IV" to 4, "V" to 5,
            "VI" to 6, "VII" to 7, "VIII" to 8, "IX" to 9,
        )
    }
}

/** 播放记录：续播与「继续播放」行的数据来源。 */
@Serializable
data class PlaybackRecord(
    val entryId: String,
    val fileId: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long = System.currentTimeMillis(),
    /**
     * 该条目下**看过**的文件 id（进度曾经到过 [WATCHED_THRESHOLD]）。
     *
     * 一个条目只保留一条播放记录，换集时 `fileId` 会被覆盖——只靠 `fileId + progress`
     * 打标记的话，看完 E02 接着看 E03，E02 的「已观看」立刻消失。所以看过哪些文件
     * 是**累积**下来的集合，扫描时按 fileId 归属重映射（见 LocalRepository.remapPlayback）。
     * 默认空：老版本 json 没有这个字段，反序列化照常。
     */
    val watchedFiles: List<String> = emptyList(),
) {
    /** 0..1 */
    val progress: Float
        get() = if (durationMs <= 0L) 0f else (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)

    /** 看到 95% 以上算看完，「继续播放」行不再显示 */
    val finished: Boolean get() = progress >= 0.95f

    /**
     * 当前这个文件是否画「已观看」标记：进度 ≥ 90%，或它已经在 [watchedFiles] 里。
     *
     * 阈值比 [finished] 早 5 个百分点，两者**故意不同**：
     * - [finished] 管的是「下次从头播」和「继续播放行要不要显示」，在 91% 时把进度清零
     *   重播是用户最容易骂人的行为，所以门槛放在 95%；
     * - 这里只管「卡片上打个已完成标记」，给早一点没关系——片尾字幕也算看了。
     */
    val watched: Boolean get() = progress >= WATCHED_THRESHOLD || fileId in watchedFiles

    companion object {
        /** 进度达到这个比例就算「看过」：打「已观看」标记，并记进 [watchedFiles] */
        const val WATCHED_THRESHOLD = 0.90f

        /**
         * 保存进度时更新看过的集合：达到阈值就记下这个文件，已经记过则原样返回。
         *
         * 纯函数，单测可钉：换了集不许把上一集的记录弄丢。
         */
        fun mergeWatched(previous: List<String>, fileId: String, progress: Float): List<String> =
            if (progress >= WATCHED_THRESHOLD && fileId !in previous) previous + fileId else previous
    }
}

/**
 * 每个视频文件记住的音轨 / 字幕选择，下次打开同一个文件时恢复。
 *
 * 标签（language / label / "off"）是匹配键：同片重新扫描后轨道还在，但
 * `MediaTrackGroup` 是新对象，不能用组引用跨会话匹配，只能靠人可读的标签。
 * `subtitleOff = true` 表示用户主动关了字幕（区别于「没记住过」）。
 * 2.4.14：`subtitleDelayMs` 记住该文件的字幕时间轴偏移（正数 = 字幕延后出现）。
 */
@Serializable
data class TrackPref(
    val fileId: String,
    val audioLabel: String? = null,
    val subtitleLabel: String? = null,
    val subtitleOff: Boolean = false,
    val subtitleDelayMs: Int = 0,
    val updatedAt: Long = System.currentTimeMillis(),
)

/** 扫描 / 刮削任务状态。 */
enum class JobStatus { Idle, Running, Done, Failed }

data class JobState(
    val status: JobStatus = JobStatus.Idle,
    /**
     * 进度 / 结果文案。存的是「资源键 + 参数」而不是成品串（见 [AppText]）：
     * 界面语言一切换，正在显示的这条状态跟着换语言。
     */
    val message: AppText = AppText.None,
    val current: Int = 0,
    val total: Int = 0,
    val error: AppText? = null,
    /**
     * 失败目录路径清单（形如「客厅NAS /TV/进击的巨人」）。扫描结果不完整时带回，
     * 让「N 个目录读取失败」不再是句没头没尾的提示——用户能直接知道是哪条路径读不动。
     * 仅作 UI 瞬态，不参与落盘，故不加进序列化。
     */
    val details: List<String> = emptyList(),
) {
    val fraction: Float
        get() = if (total <= 0) 0f else (current.toFloat() / total).coerceIn(0f, 1f)
}

/** 应用设置。 */
@Serializable
data class AppSettings(
    // 刮削
    val scrapeEnabled: Boolean = true,
    val tmdbApiKey: String = "",
    val tmdbReadToken: String = "",
    val fanartApiKey: String = "",
    /**
     * 图片 CDN 反代前缀。空 = 直连官方 `https://image.tmdb.org/t/p`。
     *
     * 国内部分网络对 image.tmdb.org 做 SNI 阻断（DNS 解析正常但 TLS 握手被掐），
     * 海报/背景图/演员头像/剧照会整片加载不出来。填一个可达的反代前缀即可全局替换，
     * 已入库的旧 URL 也在网络层被重写，不需要重刮。
     * 例如自建反代 `https://tmdb.example.com/t/p`，
     * 或公共图片服务 `https://wsrv.nl/?url=image.tmdb.org/t/p`。
     *
     * 注意：自建反代（如 NAS 上的 `http://192.168.50.79:18080/t/p`）在刮削成功后会把
     * `library.db` 快照推到同源的 `/__sync` 触发缓存预热；公共图片服务仅用于加载图片，
     * 不会收到媒体库快照（见 [com.eleventv.tv.data.scrape.ImageCacheSync.endpointFrom]）。
     */
    val imageBaseUrl: String = "",
    /**
     * Fanart 图片 CDN（`assets.fanart.tv`）反代前缀（2.4.6，可选）。
     *
     * 该域名在国内常被 TLS 重置；填一个带 `assets.fanart.tv` 的反代地址
     * （如 `https://fanart.example.com/assets.fanart.tv`）即可把 Fanart 候选图拉通。
     * 留空则直连。
     */
    val fanartImageBaseUrl: String = "",
    /**
     * 图片反代同步令牌（2.4.8，可选）：与 NAS 上 `sync_token.txt` 的内容一致时，
     * 推库请求（`POST /__sync`）会带 `X-Sync-Token` 头；留空则不带头
     * （NAS 没放令牌文件时 /__sync 不校验，两者需同时配置或同时留空）。
     */
    val imageSyncToken: String = "",
    /**
     * 豆瓣海报优先。豆瓣图片 CDN（img*.doubanio.com）在国内可达，
     * 能在 TMDB 海报 CDN 被阻断时让中文片立刻出图；关掉则用回 TMDB 高清海报。
     */
    val preferDoubanPoster: Boolean = true,
    val scrapePoster: Boolean = true,
    val scrapeBackdrop: Boolean = true,
    val scrapeSeasonOverview: Boolean = true,
    val scrapeEpisodeOverview: Boolean = true,
    /**
     * 刮削语言：`zh` 简体 / `zh-TW` 繁体 / `en` 英文。
     *
     * 与 [uiLanguage] 刻意分离：很多人界面用英文但要中文元数据，或者反过来。
     * 默认 `zh`（= 2.2.10 及以前的行为，当时把 `language=zh-CN` 写死在请求里）。
     *
     * 改它只影响**之后新刮削**的条目：标题、简介、季/集简介都是刮削那一刻写进库的，
     * 已入库的要在「媒体库 → 全部重新刮削」跑一遍才会变。已下载的海报也不受影响。
     *
     * 只作用于 TMDB（[ScrapeSources] 把它映射成 `language` 参数）。豆瓣没有语言参数，
     * 所以英文刮削下**拿不到豆瓣的中文简介**——这也正是 [preferChineseTitle] 在非中文
     * 刮削时会被停用的原因：它补的就是豆瓣那条中文文案。
     */
    val scrapeLanguage: String = "zh",
    val preferChineseTitle: Boolean = true,
    /**
     * Bangumi 动漫刮削源（2.4.16）。
     *
     * 打开后：动漫风格的条目（标题/路径含日文假名、番剧目录或字幕组方括号命名）在 TMDB
     * 命中后还会再查一次 Bangumi，用它的中文标题、简介、评分、海报与分集标题覆盖（英文
     * 刮削时不覆盖文案）；TMDB 完全没命中时也会先试 Bangumi 再降级豆瓣；「重新匹配」候选
     * 与关键词搜索同样并入 Bangumi 结果。非动漫条目不会被这条路径打扰。
     * 默认开；老设置没有此字段时走默认 true。
     */
    val bangumiScrapeEnabled: Boolean = true,
    val autoScrapeAfterScan: Boolean = true,
    /**
     * 导入本地 NFO：扫描时读取影片文件夹里的 movie.nfo / tvshow.nfo / 单集 NFO。
     *
     * 默认开：有 NFO 的条目直接使用本地元数据并跳过自动联网刮削；
     * 关掉后重新扫描即可恢复完全由 TMDB/豆瓣刮削。老设置没有此字段时走默认 true。
     */
    val nfoImportEnabled: Boolean = true,
    // 扫描
    val autoScanOnStart: Boolean = true,
    /**
     * 增量扫描。开：扫描时若某目录指纹与上次快照一致，整棵子树跳过（近零网络）。
     * 关：每次全量遍历所有目录。默认开；老设置向后兼容（无此字段走 true）。
     */
    val incrementalScan: Boolean = true,
    /**
     * 深层目录复查（2.2.37 / M4）。开：增量扫描时，三级以上文件夹子树在 24 小时 TTL 内且
     * 连续多轮未变，就不再逐层 list；根与直接子层仍每轮实扫。关掉后每次逐层核对。
     * 默认开；老设置无此字段走 true。
     */
    val incrementalDeepScan: Boolean = true,
    val minFileSizeMb: Int = 50,
    val videoExtensions: List<String> = listOf("mkv", "mp4", "avi", "ts", "m2ts", "mov", "wmv", "flv", "rmvb", "iso"),
    // 播放
    val decoder: Decoder = Decoder.Auto,
    val resumePlayback: Boolean = true,
    val subtitleSizeScale: Float = 1f,
    val subtitleBgAlpha: Float = 0.6f,
    /** 自动下一集 */
    val autoNextEpisode: Boolean = true,
    /**
     * 音频直通（2.4.15）：把设备支持的 AC3 / EAC3 / DTS 等环绕声编码直接输出给功放，
     * 而不是在电视上解码成 PCM。默认关；打开后若设备不支持某种编码，Media3 仍会自动
     * 回退为解码输出，不会导致无声。
     */
    val audioPassthrough: Boolean = false,
    /** 自动跳过片头（2.4.15）：仅剧集生效，每集开头跳到 [introSkipSeconds] */
    val autoSkipIntro: Boolean = false,
    /** 片头长度（秒）：自动跳过片头时的目标位置，也作为「跳过片头」的默认长度 */
    val introSkipSeconds: Int = 90,
    /** 自动跳过片尾（2.4.15）：仅剧集且有下一集，剩余 [outroSkipSeconds] 时直接播下一集 */
    val autoSkipOutro: Boolean = false,
    /** 片尾长度（秒） */
    val outroSkipSeconds: Int = 90,
    /** 预加载下一集（2.4.15）：播放时提前列下一集目录并预读开头数据，切集更快 */
    val preloadNextEpisode: Boolean = true,
    /**
     * 启动音效。冷启动时播放一条与启动动画对齐的提示音
     *（逐字母「叮」+ 落位音），与 [M.SPLASH_ANIM] 同步。
     * 默认开；关掉后不再打扰。老设置向后兼容（旧 json 没此字段时走默认值 true）。
     */
    val splashSound: Boolean = true,
    // 外观
    /**
     * 浅色主题。默认关（深色）。
     *
     * 只影响首页/浏览/搜索/直播/系列/设置；**播放器与详情页固定深色**，不受此项影响。
     * 老设置没此字段时走默认值 false，不崩（`JsonStore` 设了 `ignoreUnknownKeys`）。
     */
    val lightTheme: Boolean = false,
    /**
     * 界面音效。焦点移动到新元素时一声轻点、点击时一声确认。
     *
     * 默认开。播放器页不响（音效只在 MainActivity 的内容树里提供，见 [LocalUiSound]）。
     * 老设置没此字段时走默认值 true，不崩。
     */
    val uiSound: Boolean = true,
    /**
     * 首页类型栏目的显示顺序（2.4.18）：存 `MediaKind.name.lowercase()`，如
     * `["series","movie","anime","variety"]`。空列表 = 默认顺序（电影 → 剧集 → 动漫 → 综艺），
     * 漏掉的类型按默认顺序补在后面。老设置没有此字段时走默认空列表。
     */
    val homeKindOrder: List<String> = emptyList(),
    /**
     * 首页隐藏的类型栏目（2.4.18），取值同 [homeKindOrder]。空列表 = 全部显示。
     * 主视觉与「最近添加」不参与，始终显示。
     */
    val homeHiddenKinds: List<String> = emptyList(),
    // 直播
    /**
     * 国内直播源 M3U 地址。默认用 iptv-org 的中国分片，进「直播」页拉取并自动刷新。
     * 老设置没此字段时（`JsonStore` 设了 `ignoreUnknownKeys`）走默认值，不崩。
     */
    val liveDomesticUrl: String = "https://iptv-org.github.io/iptv/countries/cn.m3u",
    /** 全球直播源 M3U 地址。默认用 iptv-org 全量清单；台太多时可换成更小的聚合源 */
    val liveWorldUrl: String = "https://iptv-org.github.io/iptv/index.m3u",
    /**
     * 用户自定义的直播源（国内/全球各可加若干条）。
     *
     * 刷新某栏目时，内置源 + 该栏目的自定义源一起拉取、按频道 id 合并去重。
     * 老设置没此字段时走空列表默认值（`JsonStore` 的 `ignoreUnknownKeys` 兜底），不崩。
     */
    val liveCustomSources: List<LiveSource> = emptyList(),
    /**
     * EPG 节目单（XMLTV）源地址。默认空 = 不拉节目单，直播页显示「暂无节目单」。
     *
     * 填一个 XMLTV 地址（国内常用 `https://epg.112112.xyz/...` 或自建），直播页会拉下来解析，
     * 按 M3U 里每个频道的 `tvg-id` 匹配节目，在预览栏显示「现在播什么 / 接下来播什么」。
     * 拉取带条件请求（304 复用缓存）与失败回落缓存，同 M3U 源。
     * 老设置没此字段时（`JsonStore` 设了 `ignoreUnknownKeys`）走默认空串，不崩。
     */
    val epgUrl: String = "",
    /**
     * 界面语言：`auto` 跟随系统 / `zh` 简体 / `zh-TW` 繁体 / `en` 英文。
     *
     * 只驱动 UI 文案（Android String Resources 的 locale 覆盖）。与媒体刮削语言
     * [scrapeLanguage] **互不影响**，两者各自独立：
     *
     * - 这一项管「界面上的按钮、菜单、提示说什么语言」，切了立刻生效，不重建 Activity；
     * - [scrapeLanguage] 管「新刮削进来的片名与简介是什么语言」，切了要等下次刮削才看得到。
     *
     * 分开的理由很实在：界面用英文但想看中文片名（或者反过来）是很常见的组合，
     * 绑在一起等于逼用户二选一。改这一项不会动已刮削的海报与简介。
     * 老设置没此字段时走默认 `auto`（`JsonStore` 的 `ignoreUnknownKeys` 兜底），不崩。
     */
    val uiLanguage: String = "auto",
)

/**
 * 当前刮削语言是不是中文（`zh` / `zh-TW`）。
 *
 * 中文刮削时才成立的两件事都靠它判断：
 *
 * 1. 要不要用豆瓣的中文标题/简介补 TMDB 的结果（`Scraper.enrich`）；
 * 2. 设置页里 [AppSettings.preferChineseTitle] 那一行是否可操作。
 *
 * 写成扩展属性而不是成员：`AppSettings` 是 `@Serializable` 的数据类，多一个 getter
 * 属性虽然不会被序列化，但扩展属性更明确地表达「这是推导出来的，不是存储的字段」。
 */
val AppSettings.scrapeInChinese: Boolean
    get() = scrapeLanguage == "zh" || scrapeLanguage == "zh-TW"

/**
 * 一条自定义直播源。
 *
 * [domestic] 决定它归「国内」还是「全球」栏目（不看 URL 内容——很多源混装各国台，
 * 让用户显式选归属比按 group-title 猜稳）。[name] 仅用于设置页展示，可留空。
 */
@Serializable
data class LiveSource(
    /** 稳定 id：新增时用 `System.currentTimeMillis()` 生成 */
    val id: String,
    /** 展示名，可空 */
    val name: String = "",
    /** M3U 地址 */
    val url: String,
    /** true = 国内栏目，false = 全球栏目 */
    val domestic: Boolean = true,
)

@Serializable
enum class Decoder {
    /** ExoPlayer 默认：能硬解就硬解，失败自动回落软解 */
    Auto,
    /** 强制硬解（MediaCodec） */
    Hardware,
    /** 强制软解（FFmpeg 扩展未打包时等价于 Audio/Video 软解不可用，仅降级首选） */
    Software;

    val label: String
        get() = when (this) {
            Auto -> "自动"
            Hardware -> "硬件解码"
            Software -> "软件解码"
        }
}

/**
 * 媒体库快照。
 *
 * 只装条目本身：`entries` 是唯一真相，UI 通过 StateFlow 感知变化。
 * 曾经还有一个 `scannedAt` 字段，但从来没有被读过（init 里就被重置成 0），
 * 留着只会让人以为「界面能显示上次扫描时间」。
 */
data class LibrarySnapshot(
    val entries: List<LibraryEntry> = emptyList(),
) {
    val isEmpty: Boolean get() = entries.isEmpty()
}

/**
 * `id → 条目` 索引。
 *
 * 媒体库是整表替换的快照：扫描、合并、清除都会换一份新的 entries，所以索引不适合
 * 挂在 [LibrarySnapshot] 上做懒加载字段（`by lazy` 会给数据类塞一个 `Lazy` 字段，
 * Compose 编译器据此把整个类型判成不稳定，反而破坏重组跳过）。改为由
 * [com.eleventv.tv.data.repo.LocalRepository] 在**发布新快照时顺手建一次**，
 * 点查（`entry(id)`、续播、详情页）从 O(n) 线性扫降到 O(1)。
 *
 * 容量按 `entries.size * 2` 预分配：HashMap 默认 0.75 装载因子下这张表刚好免扩容。
 * 重复 id 保留**先出现的**那个，与旧实现 `entries.firstOrNull { it.id == id }` 语义一致。
 */
fun indexEntriesById(entries: List<LibraryEntry>): Map<String, LibraryEntry> {
    val map = HashMap<String, LibraryEntry>(entries.size * 2)
    for (e in entries) {
        if (!map.containsKey(e.id)) map[e.id] = e
    }
    return map
}

/**
 * 「系列」分类页的一个系列入口：名称 + 该系列在库里的电影数 + 代表海报。
 *
 * 非序列化实体：只在内存里算给 UI 用，不落盘。
 * 只有电影会带 [LibraryEntry.franchise]（TMDB 的 `belongs_to_collection`），
 * 所以「系列」天然就是电影系列（哈利波特、异形、复仇者联盟…）。
 */
data class Franchise(
    val name: String,
    val count: Int = 0,
    val posterUrl: String? = null,
    /** 封面是否来自用户手动锁定（2.4.2） */
    val posterLocked: Boolean = false,
)
