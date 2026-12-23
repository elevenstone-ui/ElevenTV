package com.eleventv.tv.data.util

import com.eleventv.tv.data.health.PlaybackFailureKind
import com.eleventv.tv.data.health.PlayerFailureOutcome
import com.eleventv.tv.data.health.PlayerFailureReport
import com.eleventv.tv.data.health.PlayerFailureStage
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.model.StorageProtocol
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedbackReportTest {

    private fun report(
        settings: AppSettings = AppSettings(
            tmdbApiKey = "tmdb-secret-key",
            tmdbReadToken = "tmdb-secret-token",
            fanartApiKey = "fanart-secret",
            imageBaseUrl = "https://nas.local/t/p",
            fanartImageBaseUrl = "https://nas.local/assets.fanart.tv",
            imageSyncToken = "sync-secret",
        ),
        servers: List<SmbServer> = listOf(
            SmbServer(
                id = "srv-1",
                name = "客厅NAS",
                host = "192.168.50.79",
                port = 5006,
                share = "media",
                username = "nas-user",
                password = "nas-password",
                protocol = StorageProtocol.WEBDAV,
                tls = true,
                tlsFingerprint = "ab".repeat(32),
            ),
            SmbServer(
                id = "srv-2",
                name = "书房",
                host = "nas.local",
                port = 445,
                share = "private-share",
                protocol = StorageProtocol.SMB,
            ),
        ),
        playerFailure: PlayerFailureReport? = PlayerFailureReport(
            at = 1_700_000_000_000L,
            stage = PlayerFailureStage.STALL_TIMEOUT,
            kind = PlaybackFailureKind.TRANSIENT_NETWORK,
            errorCodeName = "STALL_TIMEOUT",
            decoder = "Auto",
            buffering = true,
            positionMs = 123_000L,
            attempt = 1,
            outcome = PlayerFailureOutcome.FAILED,
            detail = "connect http://user:pass@192.168.50.79:5006/secret?token=abc failed",
        ),
    ): String = FeedbackReport.build(
        versionName = "2.4.12-webdav",
        versionCode = 168,
        buildStamp = "12-23 23:30",
        device = "Xiaomi MiTV",
        androidRelease = "11",
        androidSdk = 30,
        abis = listOf("arm64-v8a", "armeabi-v7a"),
        settings = settings,
        servers = servers,
        entryCount = 123,
        scrapedCount = 100,
        imageCacheBytes = 12L * 1024 * 1024,
        playerFailure = playerFailure,
        generatedAt = 1_700_000_000_000L,
    )

    @Test
    fun includesVersionDeviceAndLibrarySummary() {
        val text = report()
        assertTrue(text.contains("2.4.12-webdav（versionCode 168）"))
        assertTrue(text.contains("设备：Xiaomi MiTV"))
        assertTrue(text.contains("Android：11（API 30）"))
        assertTrue(text.contains("ABI：arm64-v8a/armeabi-v7a"))
        assertTrue(text.contains("条目：123 部，已刮削：100 部"))
        assertTrue(text.contains("图片缓存：12.0 MB"))
        assertTrue(text.contains("客厅NAS：WEBDAV :5006"))
        assertTrue(text.contains("HTTPS=是"))
        assertTrue(text.contains("证书指纹=已信任"))
        assertTrue(text.contains("书房：SMB :445"))
        assertTrue(text.contains("STALL_TIMEOUT"))
        assertTrue(text.contains("位置：123 秒"))
    }

    @Test
    fun excludesCredentialsPathsAndHostAddresses() {
        val text = report()
        listOf(
            "tmdb-secret-key",
            "tmdb-secret-token",
            "fanart-secret",
            "sync-secret",
            "nas-user",
            "nas-password",
            "192.168.50.79",
            "nas.local",
            "private-share",
            "/t/p",
            "assets.fanart.tv",
            "ab".repeat(32),
        ).forEach { secret ->
            assertFalse("report must not contain $secret", text.contains(secret))
        }
    }

    @Test
    fun sanitizesPlayerFailureDetail() {
        val text = report()
        assertFalse(text.contains("user:pass"))
        assertFalse(text.contains("token=abc"))
        assertFalse(text.contains("192.168.50.79"))
        assertTrue(text.contains("<host>"))
    }

    @Test
    fun handlesNoServersAndNoFailure() {
        val text = report(settings = AppSettings(), servers = emptyList(), playerFailure = null)
        assertTrue(text.contains("【服务器】共 0 台"))
        assertTrue(text.contains("自定义 TMDB 密钥：未配置"))
        assertTrue(text.contains("图片反代：未配置"))
        assertTrue(text.contains("【上次播放失败】\n无"))
    }
}
