package com.eleventv.tv.data.model

/**
 * 数据层产出的「用户可见文案」。
 *
 * ## 为什么不在数据层直接拼中文
 *
 * 界面语言是 UI 层的事（`values-zh-rTW` / `values-en` 三套资源），数据层没有 Context。
 * 更要紧的是：成品串一旦存进 [JobState] 这类状态里，用户切了界面语言之后，那条
 * 「扫描完成：338 部」会一直留在旧语言上，直到下次扫描。这里只记「哪条文案 + 什么参数」，
 * 渲染交给界面层——状态一重组就跟着换语言。
 *
 * ## 为什么用枚举而不是 `@StringRes Int`
 *
 * 数据层引用 `R` 会让数据层反向依赖 UI（同 `ui/KindLabels.kt` 里对 `labelRes` 的处理）。
 * 枚举留在数据层、资源映射放在 `ui/TextIds.kt`，映射写成穷尽的 `when`——新增一条文案
 * 忘了给资源，编译期就报错，不会等到界面上显示成空白。
 */
sealed interface AppText {

    /**
     * 单条文案：[id] + 格式化参数。
     *
     * 参数里可以再嵌 [AppText]（比如「详情拉取失败（片名）：%2$s」的第二段本身也是一条
     * 结构化文案），渲染时先递归解开再交给资源格式化。
     */
    data class Of(val id: TextId, val args: List<Any> = emptyList()) : AppText

    /**
     * 带数量的文案，走 `plurals`。
     *
     * 中文三套里只有 `other`，英文要分 `one` / `other`——「1 folders failed」这种
     * 半吊子英文就是这么来的。
     */
    data class Count(val id: TextId, val count: Int, val args: List<Any> = emptyList()) : AppText

    /** 外部给的原文（异常 message、服务端 description）。没有对应资源时才用。 */
    data class Raw(val text: String) : AppText

    /**
     * 多段拼接。各段自带分隔符（写在资源里，翻译时按语言调整语序与标点），
     * [separator] 只在需要「列表连接符」时给（中文「、」/ 英文 ", "）。
     */
    data class Join(val parts: List<AppText>, val separator: TextId? = null) : AppText

    /** 没有文案。 */
    data object None : AppText
}

/** 单条文案的简写，省掉到处写 `AppText.Of(...)`。 */
fun text(id: TextId, vararg args: Any): AppText = AppText.Of(id, args.toList())

/** 带数量的文案的简写。 */
fun countText(id: TextId, count: Int, vararg args: Any): AppText =
    AppText.Count(id, count, args.toList())

/**
 * 数据层能产出的全部用户可见文案。
 *
 * 只加不改：改名会让 `ui/TextIds.kt` 的映射和资源键同时失配，编译期能拦住，
 * 但没必要制造这种连锁。
 */
enum class TextId {
    // ---------------- 扫描 ----------------
    SCAN_NO_SERVER,
    SCAN_ALL_DISABLED,
    SCAN_CONNECTING,
    SCAN_PROGRESS_PATH,
    SCAN_DONE_BASE,
    SCAN_DONE_ELAPSED,
    SCAN_DONE_FAILED_DIRS,
    SCAN_DONE_DEEP_DIRS,
    SCAN_EMPTY_BASE,
    SCAN_EMPTY_FAILED_DIRS,
    SCAN_EMPTY_KEPT,
    SCAN_EMPTY_NO_KEPT,
    SCAN_EMPTY_TAIL,
    SCAN_STOPPED,
    SCAN_FAILED,
    SCAN_DONE_NFO,

    // ---------------- 刮削 ----------------
    SCRAPE_NO_KEY,
    SCRAPE_ALL_DONE,
    SCRAPE_PREPARING,
    SCRAPE_PROGRESS,
    SCRAPE_NONE_OK_TOP,
    SCRAPE_NONE_OK,
    SCRAPE_DONE,
    SCRAPE_DONE_FAILED,
    SCRAPE_DONE_TOP,
    SCRAPE_CANCELLED,
    SCRAPE_FAILED,
    SCRAPE_CLEARED,

    // ---------------- NFO 导入 / 导出 ----------------
    NFO_EXPORT_DONE,
    NFO_EXPORT_FAILED,
    NFO_EXPORT_NOTHING,

    // 未命中清单的类别名（聚合用，不含片名）
    MISS_CAT_NETWORK,
    MISS_CAT_NOT_FOUND,
    MISS_CAT_DETAIL,
    MISS_CAT_NO_METADATA,

    // 单条失败原因
    MISS_NO_TITLE,
    MISS_NETWORK,
    MISS_NOT_FOUND,
    MISS_DETAIL,
    MISS_NO_POSTER,
    MISS_NONE,
    MISS_NO_REASON,

    // ---------------- Bangumi（2.4.16） ----------------
    BANGUMI_REQUEST_ERROR,

    // ---------------- TMDB 传输层 ----------------
    TMDB_NO_CRED,
    TMDB_RATE_LIMITED,
    TMDB_BAD_BODY,
    TMDB_BAD_CRED,
    TMDB_UNREACHABLE,
    TMDB_HTTP,
    TMDB_NO_USABLE_CRED,
    TMDB_REQUEST_FAILED,
    TMDB_REQUEST_ERROR,
    TMDB_PROBE_OK,
    TMDB_PROBE_ZERO_HITS,
    TMDB_PROBE_HITS,

    // ---------------- 网络诊断 ----------------
    DIAG_DOH_NAME,
    DIAG_DOH_FAIL,
    DIAG_TMDB_API,
    DIAG_TMDB_SEARCH,
    DIAG_TMDB_POSTER,
    DIAG_OK,
    DIAG_CONNECT_SNI,
    DIAG_HTTP,
    DIAG_NO_PROXY,
    DIAG_PROXY,
    DIAG_PROXY_HINT,
    DIAG_DOUBAN_IMG,
    DIAG_DOUBAN_IMG_OK,
    DIAG_CONNECT_FAIL,
    DIAG_HTTP_418,
    DIAG_FANART,
    DIAG_FANART_SKIP,
    DIAG_FANART_ASSETS,
    DIAG_FAILURE_REASON_FMT,
    DIAG_NO_FAILURE,
    DIAG_HTTP_401,
    DIAG_DOUBAN,
    DIAG_DOUBAN_OK,
    DIAG_BANGUMI,
    DIAG_BANGUMI_SKIP,

    // ---------------- 备份 / 恢复 ----------------
    BACKUP_RENAME_FAILED,
    BACKUP_EXPORT_FAILED,
    BACKUP_NOT_FOUND,
    BACKUP_NO_MANIFEST,
    BACKUP_MANIFEST_CORRUPT,
    BACKUP_FORMAT_NEWER,
    BACKUP_MISSING_ITEM,
    BACKUP_SIZE_MISMATCH,
    BACKUP_SHA_MISMATCH,
    BACKUP_READ_FAILED,
    BACKUP_TOO_LARGE,
    BACKUP_VERIFY_FAILED,
    BACKUP_READ_ITEM_FAILED,
    BACKUP_SNAPSHOT_FAILED,
    BACKUP_WRITE_FAILED,
    BACKUP_RESTORE_FAILED_ROLLED,
    BACKUP_RESTORE_FAILED,
    BACKUP_DIR_UNAVAILABLE,
    BACKUP_UNKNOWN_ENTRY,
    BACKUP_BAD_NAME,
    BACKUP_UNPARSABLE_NAME,
    BACKUP_ESCAPE_PATH,
    BACKUP_DELETE_FAILED,
    BACKUP_DELETE_BAD_NAME,

    // ---------------- SMB ----------------
    SMB_CLOSED,
    SMB_READ_FAILED,
    SMB_OPEN_SHARE_FAILED,
    SMB_LIST_DIR_FAILED,
    SMB_OPEN_PATH_FAILED,
    SMB_AUTH_FAILED,
    SMB_CONNECT_FAILED,
    SMB_SHARE_NOT_FOUND,
    SMB_CONNECT_FAILED_REASON,
    SMB_NO_SERVER,
    SMB_WRITE_FAILED,

    // ---------------- WebDAV ----------------
    DAV_SSL,
    DAV_TIMEOUT,
    DAV_CONNECT_FAILED,
    DAV_DNS,
    DAV_INTERRUPTED,
    DAV_303,
    DAV_401,
    DAV_401_NO_USER,
    DAV_403_ROOT,
    DAV_403_PATH,
    DAV_404,
    DAV_405,
    DAV_409,
    DAV_423,
    DAV_5XX,
    DAV_OTHER,
    DAV_OTHER_PLAIN,
    DAV_PATH_HINT,
    DAV_DIRS_MORE,
    DAV_HINT_NO_SUBDIR,
    DAV_HINT_DIRS_OK,
    DAV_HINT_DIRS_MISSING,
    DAV_HINT_CASE,
    DAV_HINT_QNAP,
    DAV_STATUS_400,
    DAV_STATUS_405,
    DAV_STATUS_406,
    DAV_STATUS_408,
    DAV_STATUS_413,
    DAV_STATUS_414,
    DAV_STATUS_422,
    DAV_STATUS_429,
    DAV_STATUS_501,
    DAV_STATUS_507,
    DAV_STATUS_REDIRECT,
    DAV_STATUS_SERVER_ERROR,
    DAV_TOO_LARGE,
    DAV_REDIRECT_BLOCKED,

    // ---------------- NFS ----------------
    NFS_CLOSED,
    NFS_TIMEOUT,
    NFS_CONNECT_FAILED,
    NFS_RPCBIND_FAILED,
    NFS_PORTMAP_NO_NFS,
    NFS_EXPORT_REQUIRED,
    NFS_MOUNT_FAILED,
    NFS_NOT_FOUND,
    NFS_ACCESS_DENIED,
    NFS_IS_DIR,
    NFS_NOT_DIR,
    NFS_STALE,
    NFS_IO_FAILED,
    NFS_TOO_LARGE,
    NFS_BAD_REPLY,
    NFS_BAD_PATH,

    // ---------------- 播放器数据源 ----------------
    PLAYER_SMB_URI_NO_PATH,
    PLAYER_SMB_OPEN_FAILED,
    PLAYER_SMB_ZERO_READ,
    PLAYER_SMB_CLOSED,

    // ---------------- 通用 ----------------
    /** 列表连接符：中文「、」，英文 ", "。 */
    LIST_SEP,

    /** 句子连接符：中文「；」，英文 "; "。 */
    SENTENCE_SEP,
}
