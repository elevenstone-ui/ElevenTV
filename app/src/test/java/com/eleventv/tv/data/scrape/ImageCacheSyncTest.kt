package com.eleventv.tv.data.scrape

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress

/**
 * 刮削完成后推库钩子的 JVM 单测：
 * - [endpointFrom] 的 URL 推断是纯函数，覆盖自建反代 / 官方直连 / 非法输入；
 * - [upload] 用 JDK 内置 HttpServer 验证 POST 二进制体、成功/失败码与文件缺失分支。
 */
class ImageCacheSyncTest {

    @Test
    fun `endpointFrom infers origin from custom reverse proxy prefix`() {
        assertEquals(
            "http://192.168.50.79:18080/__sync",
            ImageCacheSync.endpointFrom("http://192.168.50.79:18080/t/p"),
        )
        assertEquals(
            "http://192.168.50.79:18080/__sync",
            ImageCacheSync.endpointFrom("  http://192.168.50.79:18080/t/p/  "),
        )
        assertEquals(
            "https://proxy.example.com:8443/__sync",
            ImageCacheSync.endpointFrom("https://proxy.example.com:8443/t/p"),
        )
    }

    @Test
    fun `endpointFrom skips official CDN direct and invalid inputs`() {
        assertNull(ImageCacheSync.endpointFrom(""))
        assertNull(ImageCacheSync.endpointFrom("   "))
        assertNull(ImageCacheSync.endpointFrom("not a url"))
        assertNull(ImageCacheSync.endpointFrom("ftp://192.168.50.79:18080/t/p"))
        assertNull(ImageCacheSync.endpointFrom("https://image.tmdb.org/t/p"))
        assertNull(ImageCacheSync.endpointFrom("http://assets.fanart.tv/x"))
        // 官方域名 different case 也要跳过
        assertNull(ImageCacheSync.endpointFrom("http://IMAGE.TMDB.ORG/t/p"))
        // 默认端口的 URL 解析正常（OkHttp 会补 :80）
        assertEquals(
            "http://nas.local:80/__sync",
            ImageCacheSync.endpointFrom("http://nas.local/t/p"),
        )
    }

    @Test
    fun `endpointFrom skips public image gateways but keeps self-hosted NAS`() {
        // 2.4.10 审查 P1-1：公共图片网关只做图片转存，不能向其 POST 整份 library.db
        assertNull(ImageCacheSync.endpointFrom("https://wsrv.nl/?url=image.tmdb.org/t/p"))
        assertNull(ImageCacheSync.endpointFrom("https://wsrv.nl/?url=assets.fanart.tv"))
        assertNull(ImageCacheSync.endpointFrom("https://images.weserv.nl/?url=image.tmdb.org/t/p"))
        assertNull(ImageCacheSync.endpointFrom("https://img.wsrv.nl/?url=image.tmdb.org/t/p"))
        // 自建 NAS / 内网反代保持原行为（推库给用户自己的 /__sync）
        assertEquals(
            "http://192.168.50.79:18080/__sync",
            ImageCacheSync.endpointFrom("http://192.168.50.79:18080/t/p"),
        )
        assertEquals(
            "https://nas.example.com:8443/__sync",
            ImageCacheSync.endpointFrom("https://nas.example.com:8443/assets.fanart.tv"),
        )
    }

    @Test
    fun `upload posts raw bytes and returns true on 2xx`() = runBlocking {
        val received = ByteArray(32)
        var receivedLen = -1
        var method = ""
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/__sync") { ex ->
            method = ex.requestMethod
            receivedLen = ex.requestBody.read(received)
            ex.sendResponseHeaders(200, 0)
            ex.close()
        }
        server.start()
        try {
            val tmp = File.createTempFile("eleventv-sync", ".db")
            tmp.writeBytes("SQLite format 3\u0000test-data".toByteArray())
            try {
                val port = server.address.port
                val ok = ImageCacheSync.upload(
                    "http://127.0.0.1:$port/__sync", tmp, OkHttpClient(),
                )
                assertTrue(ok)
                assertEquals("POST", method)
                assertTrue(receivedLen > 0)
                assertTrue(String(received, 0, receivedLen).startsWith("SQLite format 3"))
            } finally {
                tmp.delete()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `upload returns false on error status and missing file`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/__sync") { ex ->
            ex.sendResponseHeaders(500, -1)
            ex.close()
        }
        server.start()
        try {
            val tmp = File.createTempFile("eleventv-sync", ".db")
            tmp.writeBytes("x".toByteArray())
            try {
                val port = server.address.port
                assertFalse(
                    ImageCacheSync.upload(
                        "http://127.0.0.1:$port/__sync", tmp, OkHttpClient(),
                    ),
                )
            } finally {
                tmp.delete()
            }
        } finally {
            server.stop(0)
        }
        // 文件不存在直接 false，不发请求
        assertFalse(
            ImageCacheSync.upload(
                "http://127.0.0.1:1/__sync", File("/nonexistent/x.db"), OkHttpClient(),
            ),
        )
    }

    @Test
    fun `upload sends X-Sync-Token header only when token is configured`() = runBlocking {
        val tokens = mutableListOf<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/__sync") { ex ->
            tokens.add(ex.requestHeaders.getFirst("X-Sync-Token"))
            ex.sendResponseHeaders(200, 0)
            ex.close()
        }
        server.start()
        try {
            val tmp = File.createTempFile("eleventv-sync", ".db")
            tmp.writeBytes("abc".toByteArray())
            try {
                val endpoint = "http://127.0.0.1:${server.address.port}/__sync"
                assertTrue(ImageCacheSync.upload(endpoint, tmp, OkHttpClient(), token = "  tok123  "))
                assertTrue(ImageCacheSync.upload(endpoint, tmp, OkHttpClient()))
                assertEquals(listOf("tok123", null), tokens)
            } finally {
                tmp.delete()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `digestOf hashes file content and returns null for missing file`() {
        val tmp = File.createTempFile("eleventv-digest", ".db")
        tmp.writeBytes("same-content".toByteArray())
        try {
            val d1 = ImageCacheSync.digestOf(tmp)
            val d2 = ImageCacheSync.digestOf(tmp)
            assertEquals(32, d1?.length)
            assertEquals(d1, d2)
            tmp.writeBytes("other-content".toByteArray())
            assertTrue(ImageCacheSync.digestOf(tmp) != d1)
        } finally {
            tmp.delete()
        }
        assertNull(ImageCacheSync.digestOf(File("/nonexistent/x.db")))
    }
}
