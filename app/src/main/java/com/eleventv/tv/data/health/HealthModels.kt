package com.eleventv.tv.data.health

import com.eleventv.tv.data.scrape.FailureCategory
import kotlinx.serialization.Serializable

/** 媒体库健康问题的严重级别：严重 / 建议完善 / 仅供参考。 */
enum class HealthSeverity { CRITICAL, SUGGESTION, INFO }

/** 媒体库健康问题类型。UI 按类型映射三语文案，数据层不拼中文。 */
enum class LibraryHealthKind {
    STORAGE_FAULT,
    SCAN_FAILED,
    SCAN_FAILED_DIRS,
    UNMATCHED,
    SCRAPE_FAILED,
    WAITING_REMATCH,
    MISSING_POSTER,
    MISSING_BACKDROP,
    EPISODE_GAP,
    EPISODE_UNKNOWN,
    DUPLICATE_CANDIDATE,
}

/**
 * 媒体库健康中心的一条问题。
 *
 * [title]：条目类问题为片名（[com.eleventv.tv.data.model.LibraryEntry.displayTitle]），
 * 全局问题为失败目录路径；[missing]/[expected]/[actual] 是结构化数字，由 UI 按当前语言格式化。
 */
data class LibraryHealthIssue(
    val kind: LibraryHealthKind,
    val severity: HealthSeverity,
    val entryId: String? = null,
    val title: String = "",
    val missing: Int = 0,
    val expected: Int = 0,
    val actual: Int = 0,
    /** 刮削失败的主要类别（只有 [LibraryHealthKind.SCRAPE_FAILED] 使用） */
    val failureCategory: FailureCategory? = null,
)

/** 媒体库健康报告（纯内存派生，不落盘；随媒体库/刮削/扫描状态刷新）。 */
data class LibraryHealthReport(
    val totalEntries: Int = 0,
    val issues: List<LibraryHealthIssue> = emptyList(),
) {
    // 2.4.10 审查 P3-15：按严重级别分组一次算好，避免 UI 一次组合内多次全量遍历
    private val issuesBySeverity: Map<HealthSeverity, List<LibraryHealthIssue>> =
        issues.groupBy { it.severity }

    val criticalCount: Int get() = issuesBySeverity[HealthSeverity.CRITICAL]?.size ?: 0
    val suggestionCount: Int get() = issuesBySeverity[HealthSeverity.SUGGESTION]?.size ?: 0
    val infoCount: Int get() = issuesBySeverity[HealthSeverity.INFO]?.size ?: 0

    fun issuesOf(severity: HealthSeverity): List<LibraryHealthIssue> =
        issuesBySeverity[severity].orEmpty()

    fun countOf(kind: LibraryHealthKind): Int = issues.count { it.kind == kind }

    val isHealthy: Boolean get() = issues.isEmpty()
}

/** 上次扫描的持久化摘要：供媒体库健康中心与存储健康面板在重启后仍能展示。 */
@Serializable
data class ScanHealthRecord(
    val at: Long = 0L,
    val ok: Boolean = true,
    val failedDirs: List<String> = emptyList(),
    val skippedDeepDirs: Int = 0,
    val entryCount: Int = 0,
)

/** 单台 NAS 的最近检测状态（按需检测后缓存，不做高频后台轮询）。 */
@Serializable
data class ServerHealthRecord(
    val serverId: String,
    val lastCheckAt: Long = 0L,
    val lastOk: Boolean? = null,
    val lastOkAt: Long = 0L,
    val lastFailAt: Long = 0L,
    val latencyMs: Long = 0L,
    val lastError: String = "",
    val okCount: Int = 0,
    val failCount: Int = 0,
    val throughputMbps: Double? = null,
    val throughputAt: Long = 0L,
    val throughputMs: Long = 0L,
    val throughputBytes: Long = 0L,
)

/** NAS 健康面板的数据：全局上次扫描摘要 + 每台服务器最近状态。 */
@Serializable
data class StorageHealthData(
    val scan: ScanHealthRecord = ScanHealthRecord(),
    val servers: List<ServerHealthRecord> = emptyList(),
) {
    fun recordOf(serverId: String): ServerHealthRecord? = servers.firstOrNull { it.serverId == serverId }
}

/** 播放故障报告的错误阶段。 */
@Serializable
enum class PlayerFailureStage { START, PLAYBACK, STALL_TIMEOUT }

/** 自动恢复动作或终局结果。 */
@Serializable
enum class PlayerFailureOutcome { AUTO_RETRY, DECODER_FALLBACK, FAILED }

/**
 * 播放错误分类（与 Media3 错误码解耦的纯枚举）：
 * 只有 [TRANSIENT_NETWORK] 自动退避重试、[DECODER] 自动换解码；其余一律终局不自动重试。
 */
@Serializable
enum class PlaybackFailureKind {
    TRANSIENT_NETWORK,
    DECODER,
    TLS_TRUST,
    NOT_FOUND,
    AUTH,
    CLEARTEXT,
    MALFORMED_MEDIA,
    DRM,
    UNKNOWN,
}

/** 最近一次播放故障报告（本地持久化，不含明文凭证/完整 URL）。 */
@Serializable
data class PlayerFailureReport(
    val at: Long = 0L,
    /** 仅用于同步 NAS 健康状态，不展示也不含连接信息 */
    val serverId: String = "",
    val protocol: String = "",
    val stage: PlayerFailureStage = PlayerFailureStage.PLAYBACK,
    val kind: PlaybackFailureKind = PlaybackFailureKind.UNKNOWN,
    val errorCode: Int = 0,
    val errorCodeName: String = "",
    val decoder: String = "",
    val buffering: Boolean = false,
    val positionMs: Long = 0L,
    val attempt: Int = 0,
    val outcome: PlayerFailureOutcome = PlayerFailureOutcome.FAILED,
    /** 已脱敏的最内层错误摘要 */
    val detail: String = "",
)

private val URL_USERINFO = Regex("://[^/\\s:@]+:[^@\\s]+@")
private val URL_HOST = Regex("(?i)([a-z][a-z0-9+.-]*://)[^\\s/,:'\"<>]+")
private val URL_SECRET_QUERY =
    Regex("(?i)([?&](?:token|access_token|password|passwd|pass|pwd|api_key|apikey|key|secret)=)[^&\\s]+")
private val AUTH_HEADER = Regex("(?i)\\b(Bearer|Basic)\\s+[A-Za-z0-9+/=._~-]+")
private val WHITESPACE = Regex("\\s+")

/**
 * 脱敏错误摘要：替换 URL 主机、URL 里的密码/令牌参数、Authorization 头，压平空白并截断。
 * 纯函数，单测覆盖；报告落盘前统一经过它。
 */
fun sanitizeDiagnosticText(raw: String, maxLen: Int = 240): String {
    if (raw.isEmpty()) return ""
    var s = URL_USERINFO.replace(raw, "://***@")
    s = URL_HOST.replace(s, "$1<host>")
    s = URL_SECRET_QUERY.replace(s, "$1***")
    s = AUTH_HEADER.replace(s, "$1 ***")
    s = s.replace('\n', ' ').replace('\r', ' ')
    s = WHITESPACE.replace(s, " ").trim()
    return if (s.length > maxLen) s.take(maxLen - 1) + "…" else s
}

/**
 * 更新一次连接检测结果（纯函数，供仓储与单测共用）。
 *
 * @param count 是否累计 okCount/failCount（2.4.10 审查 P3-3）：页面自动探活传 false，
 *   只刷新最近状态/延迟/错误，不把「打开页面次数」当成健康度计数。
 */
internal fun applyServerTest(
    existing: ServerHealthRecord?,
    serverId: String,
    now: Long,
    ok: Boolean,
    latencyMs: Long,
    error: String,
    count: Boolean = true,
): ServerHealthRecord {
    val base = existing ?: ServerHealthRecord(serverId = serverId)
    return if (ok) {
        base.copy(
            lastCheckAt = now,
            lastOk = true,
            lastOkAt = now,
            latencyMs = latencyMs.coerceAtLeast(0),
            lastError = "",
            okCount = if (count) base.okCount + 1 else base.okCount,
        )
    } else {
        base.copy(
            lastCheckAt = now,
            lastOk = false,
            lastFailAt = now,
            latencyMs = latencyMs.coerceAtLeast(0),
            lastError = sanitizeDiagnosticText(error),
            failCount = if (count) base.failCount + 1 else base.failCount,
        )
    }
}

/** 更新一次测速结果（纯函数）：测速失败不改连通性状态。 */
internal fun applyServerThroughput(
    existing: ServerHealthRecord?,
    serverId: String,
    now: Long,
    mbPerSec: Double,
    bytesRead: Long,
    elapsedMs: Long,
): ServerHealthRecord {
    val base = existing ?: ServerHealthRecord(serverId = serverId)
    return base.copy(
        throughputMbps = mbPerSec,
        throughputAt = now,
        throughputMs = elapsedMs,
        throughputBytes = bytesRead,
    )
}

/** 用一份新记录替换/插入列表中的同 id 记录（保持原顺序）。 */
internal fun upsertServerHealth(
    records: List<ServerHealthRecord>,
    updated: ServerHealthRecord,
): List<ServerHealthRecord> {
    var found = false
    val out = ArrayList<ServerHealthRecord>(records.size + 1)
    for (r in records) {
        if (r.serverId == updated.serverId) {
            out += updated
            found = true
        } else {
            out += r
        }
    }
    if (!found) out += updated
    return out
}
