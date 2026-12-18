package com.eleventv.tv.data.webdav

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * WebDAV 播放传输核心 [WebDavHttpReader] 的 JVM 回归：头透传、Range/偏移、
 * 错误映射与 416 末尾语义。用 OkHttp 拦截器构造假响应，不碰真网，也不依赖
 * Android 的 `android.net.Uri`（审查 2.2.27 P2 TLS 隔离改造）。
 */
class WebDavDataSourceTest {

    private fun fakeClient(
        code: Int,
        body: String,
        headers: Map<String, String> = emptyMap(),
        onRequest: (Request) -> Unit = {},
    ): OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        onRequest(request)
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "ERR")
            .body(body.toResponseBody())
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
    }.build()

    @Test
    fun `range 请求头与默认头透传且按请求长度读取`() {
        var seen: Request? = null
        val client = fakeClient(
            code = 206,
            body = "lity",
            headers = mapOf("Content-Range" to "bytes 5-8/10", "Content-Length" to "4"),
            onRequest = { seen = it },
        )
        val reader = WebDavHttpReader(client, mapOf("Authorization" to "Basic abc"), "ElevenTV/2.0")
        val remaining = reader.open("https://nas.local/movie.mkv", 5, 4, emptyMap())

        assertEquals(4L, remaining)
        val req = seen ?: error("请求未发出")
        assertEquals("bytes=5-8", req.header("Range"))
        assertEquals("Basic abc", req.header("Authorization"))
        assertEquals("ElevenTV/2.0", req.header("User-Agent"))
        assertEquals("identity", req.header("Accept-Encoding"))
        assertEquals("GET", req.method)

        val buf = ByteArray(16)
        val n = reader.read(buf, 0, buf.size)
        assertEquals(4, n)
        assertEquals("lity", String(buf, 0, n))
        assertEquals(-1, reader.read(buf, 0, buf.size))
        reader.close()
    }

    @Test
    fun `服务器忽略 range 返回 200 时手动跳过偏移`() {
        val client = fakeClient(
            code = 200,
            body = "0123456789",
            headers = mapOf("Content-Length" to "10"),
            onRequest = { req -> assertEquals("bytes=4-", req.header("Range")) },
        )
        val reader = WebDavHttpReader(client, emptyMap(), "ua")
        assertEquals(6L, reader.open("https://nas.local/movie.mkv", 4, WebDavHttpReader.UNBOUNDED, emptyMap()))
        val out = StringBuilder()
        val buf = ByteArray(4)
        while (true) {
            val n = reader.read(buf, 0, buf.size)
            if (n == -1) break
            out.append(String(buf, 0, n))
        }
        assertEquals("456789", out.toString())
        reader.close()
    }

    @Test
    fun `未请求偏移且长度未知时不发 Range 头`() {
        var seen: Request? = null
        val reader = WebDavHttpReader(
            fakeClient(200, "abc", headers = mapOf("Content-Length" to "3"), onRequest = { seen = it }),
            emptyMap(),
            "ua",
        )
        assertEquals(3L, reader.open("https://nas.local/a.mkv", 0, WebDavHttpReader.UNBOUNDED, emptyMap()))
        assertNull(seen?.header("Range"))
        reader.close()
    }

    @Test
    fun `非 2xx 抛 StatusException 并保留响应体`() {
        val reader = WebDavHttpReader(fakeClient(404, "not found"), emptyMap(), "ua")
        try {
            reader.open("https://nas.local/missing.mkv", 0, WebDavHttpReader.UNBOUNDED, emptyMap())
            fail("404 应抛异常")
        } catch (e: WebDavHttpReader.StatusException) {
            assertEquals(404, e.code)
            assertEquals("not found", String(e.errorBody))
            assertTrue(!e.positionOutOfRange)
        }
    }

    @Test
    fun `416 且请求位置等于文件末尾时打开成功并立即结束`() {
        val reader = WebDavHttpReader(
            fakeClient(416, "", headers = mapOf("Content-Range" to "bytes */10")),
            emptyMap(),
            "ua",
        )
        assertEquals(0L, reader.open("https://nas.local/movie.mkv", 10, WebDavHttpReader.UNBOUNDED, emptyMap()))
        assertEquals(416, reader.responseCode)
        assertEquals(-1, reader.read(ByteArray(4), 0, 4))
        reader.close()
    }

    @Test
    fun `416 且位置不在文件末尾时按超范围失败`() {
        val reader = WebDavHttpReader(
            fakeClient(416, "", headers = mapOf("Content-Range" to "bytes */10")),
            emptyMap(),
            "ua",
        )
        try {
            reader.open("https://nas.local/movie.mkv", 3, WebDavHttpReader.UNBOUNDED, emptyMap())
            fail("位置越界应抛异常")
        } catch (e: WebDavHttpReader.StatusException) {
            assertEquals(416, e.code)
            assertTrue(e.positionOutOfRange)
        }
    }

    @Test
    fun `Range 头与 Content-Range 解析`() {
        assertNull(WebDavHttpReader.buildRangeRequestHeader(0, WebDavHttpReader.UNBOUNDED))
        assertEquals("bytes=0-99", WebDavHttpReader.buildRangeRequestHeader(0, 100))
        assertEquals("bytes=10-19", WebDavHttpReader.buildRangeRequestHeader(10, 10))
        assertEquals("bytes=10-", WebDavHttpReader.buildRangeRequestHeader(10, WebDavHttpReader.UNBOUNDED))
        assertEquals(10L, WebDavHttpReader.parseDocumentSize("bytes */10"))
        assertEquals(10L, WebDavHttpReader.parseDocumentSize("bytes 2-5/10"))
        assertEquals(-1L, WebDavHttpReader.parseDocumentSize("garbage"))
        assertEquals(4L, WebDavHttpReader.parseContentLength("4", "bytes 5-8/10"))
        assertEquals(4L, WebDavHttpReader.parseContentLength(null, "bytes 5-8/10"))
        assertEquals(10L, WebDavHttpReader.parseContentLength("10", null))
    }
}
