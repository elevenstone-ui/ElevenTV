package com.eleventv.tv.data.util

import com.eleventv.tv.data.health.PlayerFailureReport
import com.eleventv.tv.data.health.sanitizeDiagnosticText
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.SmbServer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「问题反馈」用的诊断信息导出（设置 → 关于 → 使用帮助与问题反馈）。
 *
 * 纯函数拼装，只写排查问题需要的非敏感摘要：版本、构建时间、设备与系统、界面/刮削语言、
 * 解码方式、开关状态、服务器协议/端口/是否启用 HTTPS/是否信任证书、媒体库数量、
 * 图片缓存占用、上次播放失败摘要。
 *
 * **不写**用户名、密码、密钥/令牌的值、共享名与路径、主机地址（只说明是 IP 还是主机名）、
 * 播放记录。用户把这份文件贴到 Issue 里不会泄露内网地址和凭据。
 */
object FeedbackReport {

    /** 导出目录名：放在 `Android/data/com.eleventv.tv/files/feedback/` 下 */
    const val DIR_NAME = "feedback"

    fun build(
        versionName: String,
        versionCode: Int,
        buildStamp: String,
        device: String,
        androidRelease: String,
        androidSdk: Int,
        abis: List<String>,
        settings: AppSettings,
        servers: List<SmbServer>,
        entryCount: Int,
        scrapedCount: Int,
        imageCacheBytes: Long,
        playerFailure: PlayerFailureReport?,
        generatedAt: Long = System.currentTimeMillis(),
    ): String = buildString {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(generatedAt))
        appendLine("ElevenTV 反馈信息")
        appendLine("生成时间：$time")
        appendLine("应用版本：$versionName（versionCode $versionCode）")
        appendLine("构建时间：$buildStamp")
        appendLine("设备：${device.ifBlank { "未知" }}")
        appendLine("Android：${androidRelease.ifBlank { "未知" }}（API $androidSdk）")
        appendLine("ABI：${abis.joinToString("/").ifBlank { "未知" }}")
        appendLine()
        appendLine("【语言与播放】")
        appendLine("界面语言：${settings.uiLanguage}")
        appendLine("刮削语言：${settings.scrapeLanguage}")
        appendLine("解码方式：${settings.decoder.name}")
        appendLine("自动播放下一集：${yesNo(settings.autoNextEpisode)}")
        appendLine()
        appendLine("【功能开关】")
        appendLine("刮削：${yesNo(settings.scrapeEnabled)}（扫描后自动刮削：${yesNo(settings.autoScrapeAfterScan)}）")
        appendLine("Bangumi 动漫刮削源：${yesNo(settings.bangumiScrapeEnabled)}")
        appendLine("导入本地 NFO：${yesNo(settings.nfoImportEnabled)}")
        appendLine("增量扫描：${yesNo(settings.incrementalScan)}")
        appendLine("自定义 TMDB 密钥：${configured(settings.tmdbApiKey)}")
        appendLine("自定义 TMDB 令牌：${configured(settings.tmdbReadToken)}")
        appendLine("自定义 Fanart 密钥：${configured(settings.fanartApiKey)}")
        appendLine("图片反代：${configured(settings.imageBaseUrl)}")
        appendLine("Fanart 图片反代：${configured(settings.fanartImageBaseUrl)}")
        appendLine("图片同步令牌：${configured(settings.imageSyncToken)}")
        appendLine()
        appendLine("【服务器】共 ${servers.size} 台")
        servers.forEach { s ->
            val isLocal = s.protocol == com.eleventv.tv.data.model.StorageProtocol.LOCAL
            appendLine(
                "- ${s.name.ifBlank { "未命名" }}：${s.protocol.name}" +
                    // 脱敏报告不带路径：本地来源只报协议名，不写目录
                    (if (isLocal) "" else " :${s.port}，${hostKind(s.host)}") +
                    "，启用=${yesNo(s.enabled)}" +
                    (if (s.protocol == com.eleventv.tv.data.model.StorageProtocol.WEBDAV) {
                        "，HTTPS=${yesNo(s.tls)}，证书指纹=${if (s.tlsFingerprint.isNotBlank()) "已信任" else "未信任"}"
                    } else {
                        ""
                    }),
            )
        }
        appendLine()
        appendLine("【媒体库】")
        appendLine("条目：$entryCount 部，已刮削：$scrapedCount 部")
        appendLine("图片缓存：${formatMb(imageCacheBytes)}")
        appendLine()
        appendLine("【上次播放失败】")
        if (playerFailure == null) {
            appendLine("无")
        } else {
            val at = if (playerFailure.at > 0) {
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(playerFailure.at))
            } else {
                "未知时间"
            }
            appendLine("时间：$at")
            appendLine("阶段：${playerFailure.stage.name}，类型：${playerFailure.kind.name}")
            appendLine("错误码：${playerFailure.errorCodeName.ifBlank { playerFailure.errorCode.toString() }}")
            appendLine("解码方式：${playerFailure.decoder.ifBlank { "未知" }}，缓冲中：${yesNo(playerFailure.buffering)}")
            appendLine("位置：${playerFailure.positionMs / 1000} 秒，重试次数：${playerFailure.attempt}")
            appendLine("结果：${playerFailure.outcome.name}")
            val detail = sanitizeDiagnosticText(playerFailure.detail)
            if (detail.isNotBlank()) appendLine("摘要：$detail")
        }
    }

    private fun yesNo(v: Boolean): String = if (v) "是" else "否"

    private fun configured(v: String): String = if (v.isBlank()) "未配置" else "已配置"

    private fun hostKind(host: String): String {
        val h = host.trim()
        if (h.isEmpty()) return "地址未填"
        return if (h.all { it.isDigit() || it == '.' || it == ':' } || h.contains(':')) "IP 地址" else "主机名"
    }

    private fun formatMb(bytes: Long): String {
        if (bytes <= 0L) return "0 MB"
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    }
}
