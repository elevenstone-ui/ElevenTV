package com.eleventv.tv.data.health

import com.eleventv.tv.data.store.PlayerFailureStore
import com.eleventv.tv.data.store.StorageHealthStore
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 诊断脱敏、NAS 健康缓存更新、播放故障存储单测（2.4.0）。 */
class HealthDiagnosticsTest {

    @Test
    fun `脱敏替换 URL 主机 用户信息 令牌与认证头`() {
        val raw = "GET https://admin:s3cret@192.168.1.10:5006/path?token=abc123&x=1 " +
            "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9 401 failed"
        val out = sanitizeDiagnosticText(raw)
        assertFalse("不得保留凭据", out.contains("s3cret"))
        assertFalse("不得保留内网地址", out.contains("192.168.1.10"))
        assertFalse("不得保留 token", out.contains("abc123"))
        assertFalse("不得保留 JWT", out.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertTrue(out.contains("https://<host>"))
        assertTrue(out.contains("token=***"))
        assertTrue(out.contains("Bearer ***"))
        assertFalse(out.contains("\n"))
    }

    @Test
    fun `脱敏压平空白并截断超长摘要`() {
        val out = sanitizeDiagnosticText("line1\n\tline2   line3 " + "x".repeat(400), maxLen = 40)
        assertFalse(out.contains("\n"))
        assertTrue(out.length <= 40)
        assertTrue(out.endsWith("…"))
        assertEquals("", sanitizeDiagnosticText(""))
    }

    @Test
    fun `连接检测成功失败分别累计并清理旧错误`() {
        val failed = applyServerTest(null, "srv", now = 100L, ok = false, latencyMs = -5, error = "HTTP 401 at https://u:p@nas/x")
        assertEquals("srv", failed.serverId)
        assertEquals(false, failed.lastOk)
        assertEquals(100L, failed.lastFailAt)
        assertEquals(0L, failed.latencyMs)
        assertEquals(1, failed.failCount)
        assertFalse(failed.lastError.contains("u:p"))
        assertFalse(failed.lastError.contains("nas"))

        val ok = applyServerTest(failed, "srv", now = 200L, ok = true, latencyMs = 35, error = "ignored")
        assertEquals(true, ok.lastOk)
        assertEquals(200L, ok.lastOkAt)
        assertEquals(35L, ok.latencyMs)
        assertEquals("", ok.lastError)
        assertEquals(1, ok.okCount)
        assertEquals(1, ok.failCount)
        assertEquals(200L, ok.lastCheckAt)
    }

    @Test
    fun `自动探活不递增健康计数只刷新最近状态`() {
        // 2.4.10 审查 P3-3：页面自动探活 count=false，不把「打开页面次数」当健康度
        val base = applyServerTest(null, "srv", 100L, true, 20L, "")
        assertEquals(1, base.okCount)
        val autoOk = applyServerTest(base, "srv", 200L, true, 15L, "", count = false)
        assertEquals("自动探活成功不递增 okCount", 1, autoOk.okCount)
        assertEquals("最近检测时间仍刷新", 200L, autoOk.lastCheckAt)
        assertEquals(15L, autoOk.latencyMs)
        val autoFail = applyServerTest(autoOk, "srv", 300L, false, 50L, "timeout", count = false)
        assertEquals("自动探活失败不递增 failCount", 0, autoFail.failCount)
        assertEquals(false, autoFail.lastOk)
        assertEquals(300L, autoFail.lastFailAt)
        // 手动检测仍正常累计
        val manual = applyServerTest(autoFail, "srv", 400L, true, 18L, "", count = true)
        assertEquals(2, manual.okCount)
    }

    @Test
    fun `测速只更新吞吐字段不影响连通性状态与次数`() {
        val base = applyServerTest(null, "srv", 100L, true, 20L, "")
        val measured = applyServerThroughput(base, "srv", 300L, 27.6, 8_388_608L, 310L)
        assertEquals(27.6, measured.throughputMbps!!, 0.001)
        assertEquals(310L, measured.throughputMs)
        assertEquals(8_388_608L, measured.throughputBytes)
        assertEquals(300L, measured.throughputAt)
        assertEquals(true, measured.lastOk)
        assertEquals(1, measured.okCount)
        assertEquals(100L, measured.lastCheckAt)
    }

    @Test
    fun `服务器健康记录按 id 替换或追加`() {
        val a = ServerHealthRecord(serverId = "a", okCount = 1)
        val b = ServerHealthRecord(serverId = "b", okCount = 2)
        val list = listOf(a, b)
        assertEquals(listOf("a", "b"), upsertServerHealth(list, a.copy(okCount = 3)).map { it.serverId })
        assertEquals(3, upsertServerHealth(list, a.copy(okCount = 3)).first().okCount)
        assertEquals(listOf("a", "b", "c"), upsertServerHealth(list, ServerHealthRecord("c")).map { it.serverId })
    }

    @Test
    fun `诊断存储往返与空文件回退`() {
        val dir = Files.createTempDirectory("eleventv-health").toFile()
        try {
            val storage = StorageHealthStore(File(dir, "storage_health.json"))
            assertEquals(StorageHealthData(), storage.read())
            val data = StorageHealthData(
                scan = ScanHealthRecord(at = 123L, ok = false, failedDirs = listOf("d1"), skippedDeepDirs = 2, entryCount = 9),
                servers = listOf(
                    ServerHealthRecord(
                        serverId = "s1", lastCheckAt = 5L, lastOk = true, lastOkAt = 5L,
                        latencyMs = 12L, okCount = 2, throughputMbps = 12.3,
                        throughputAt = 7L, throughputMs = 300L, throughputBytes = 999L,
                    ),
                ),
            )
            assertTrue(storage.write(data))
            assertEquals(data, storage.read())

            val failureStore = PlayerFailureStore(File(dir, "player_failure.json"))
            assertNull(failureStore.read())
            val report = PlayerFailureReport(
                at = 99L,
                serverId = "s1",
                protocol = "NFS",
                stage = PlayerFailureStage.PLAYBACK,
                kind = PlaybackFailureKind.TRANSIENT_NETWORK,
                errorCode = 2001,
                errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
                decoder = "Auto",
                buffering = true,
                positionMs = 61_000L,
                attempt = 2,
                outcome = PlayerFailureOutcome.AUTO_RETRY,
                detail = "connect failed",
            )
            assertTrue(failureStore.write(report))
            assertEquals(report, failureStore.read())
        } finally {
            dir.deleteRecursively()
        }
    }
}
