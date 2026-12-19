package com.eleventv.tv.data.webdav

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PrefetchReader] 单测（2.3.4 / 方案一）：预读填充、块内供给、跨块、EOF、大片直读、reset。
 *
 * 同时带一条与 [WebDavHttpReader] 的集成用例（假 OkHttp 响应），验证 OkHttp 流式响应
 * 经预读缓冲读取时内容正确、填充次数与字节统计符合预期。
 */
class PrefetchReaderTest {

    /** 按绝对偏移顺序供给的假源：可限制每次返回的字节数，模拟 Okio/HTTP 的碎片化返回 */
    private class FakeSource(data: ByteArray, private val maxPerCall: Int = Int.MAX_VALUE) {
        val bytes = data.copyOf()
        var pos = 0
        var calls = 0

        fun read(dst: ByteArray, off: Int, len: Int): Int {
            calls++
            if (pos >= bytes.size) return -1
            val n = minOf(len, maxPerCall, bytes.size - pos)
            System.arraycopy(bytes, pos, dst, off, n)
            pos += n
            return n
        }
    }

    private fun text(n: Int): ByteArray = ByteArray(n) { ('a' + (it % 26)).code.toByte() }

    @Test
    fun `small reads are served from memory after one fill`() {
        val data = text(16)
        val src = FakeSource(data)
        val fills = ArrayList<Int>()
        val prefetch = PrefetchReader(capBytes = 8, source = src::read, onFill = { fills += it })
        prefetch.reset(0)

        val out = ByteArray(16)
        // 8 次 2 字节小读：全部由一次 8 字节填充供给
        for (i in 0 until 4) assertEquals(2, prefetch.read(out, i * 2, 2))
        assertEquals("第一块只填充一次", listOf(8), fills)
        assertEquals(1, src.calls)

        // 跨越块边界：继续读 8 字节触发第二次填充
        for (i in 4 until 8) assertEquals(2, prefetch.read(out, i * 2, 2))
        assertEquals("第二块再填充一次", listOf(8, 8), fills)
        assertTrue("内容必须严格一致", out.contentEquals(data))

        assertEquals(-1, prefetch.read(out, 0, 2))
        assertEquals(-1, prefetch.read(out, 0, 2))
        assertEquals("EOF 后不得再触发填充", listOf(8, 8), fills)
    }

    @Test
    fun `fragmented source is coalesced into a single fill`() {
        // Okio/HTTP 流常只返回少量字节：预读块循环读满后才回调一次
        val data = text(10)
        val src = FakeSource(data, maxPerCall = 1)
        val fills = ArrayList<Int>()
        val prefetch = PrefetchReader(capBytes = 4, source = src::read, onFill = { fills += it })
        prefetch.reset(0)

        val out = ByteArray(1)
        assertEquals(1, prefetch.read(out, 0, 1))
        assertEquals("一次填充 = 4 次底层小读合并，统计只计 1 次块读", listOf(4), fills)
        assertEquals(4, src.calls)
        assertEquals('a'.code.toByte(), out[0])
    }

    @Test
    fun `eof during fill returns buffered bytes then -1`() {
        val data = text(5)
        val src = FakeSource(data)
        val fills = ArrayList<Int>()
        val prefetch = PrefetchReader(capBytes = 8, source = src::read, onFill = { fills += it })
        prefetch.reset(0)

        val out = ByteArray(10)
        assertEquals(5, prefetch.read(out, 0, 10))
        assertTrue(out.copyOf(5).contentEquals(data))
        assertEquals(listOf(5), fills)
        assertEquals(-1, prefetch.read(out, 0, 10))
        assertEquals("尾部短读也是一次填充", listOf(5), fills)
    }

    @Test
    fun `large request bypasses buffer and counts once`() {
        val data = text(20)
        val src = FakeSource(data)
        val fills = ArrayList<Int>()
        val prefetch = PrefetchReader(capBytes = 8, source = src::read, onFill = { fills += it })
        prefetch.reset(0)

        val out = ByteArray(20)
        // 请求长度 10 >= cap 8：直读进调用方缓冲
        assertEquals(10, prefetch.read(out, 0, 10))
        assertTrue(out.copyOf(10).contentEquals(data.copyOf(10)))
        assertEquals("直读只计一次填充", listOf(10), fills)
        assertEquals(10L, prefetch.position())

        // 之后的小请求从当前位置重新填充预读块
        assertEquals(3, prefetch.read(out, 10, 3))
        assertEquals(listOf(10, 8), fills)
        assertEquals(13L, prefetch.position())
        assertEquals(data[10], out[10])
        assertEquals(data[12], out[12])
    }

    @Test
    fun `reset discards buffered data and restarts at new position`() {
        val data = text(16)
        val src = FakeSource(data)
        val prefetch = PrefetchReader(capBytes = 8, source = src::read)
        prefetch.reset(0)

        val out = ByteArray(4)
        assertEquals(4, prefetch.read(out, 0, 4))
        assertEquals(4L, prefetch.position())

        // 模拟 seek：重置到偏移 12，旧缓冲必须作废
        src.pos = 12
        prefetch.reset(12)
        assertEquals(12L, prefetch.position())
        val n = prefetch.read(out, 0, 4)
        assertEquals(4, n)
        assertTrue("必须从新偏移读到数据", out.contentEquals(data.copyOfRange(12, 16)))
        assertEquals(-1, prefetch.read(out, 0, 4))
    }

    @Test
    fun `zero length read returns zero without touching source`() {
        val src = FakeSource(text(4))
        val fills = ArrayList<Int>()
        val prefetch = PrefetchReader(capBytes = 8, source = src::read, onFill = { fills += it })
        prefetch.reset(0)
        assertEquals(0, prefetch.read(ByteArray(4), 0, 0))
        assertEquals(0, src.calls)
        assertTrue(fills.isEmpty())
    }

    @Test
    fun `webdav reader stream through prefetch keeps bytes correct and counts fills`() {
        // 集成：假 OkHttp 响应 10KB，预读块 1KB，按 777 字节碎片读——内容一致，填充 10 次
        val body = ByteArray(10 * 1024) { (it % 251).toByte() }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody())
                .header("Content-Length", body.size.toString())
                .build()
        }.build()
        val reader = WebDavHttpReader(client, emptyMap(), "ua")
        val fills = ArrayList<Int>()
        val prefetch = PrefetchReader(
            capBytes = 1024,
            source = { dst, off, len -> reader.read(dst, off, len) },
            onFill = { fills += it },
        )
        assertEquals(body.size.toLong(), reader.open("https://nas.local/movie.mkv", 0, WebDavHttpReader.UNBOUNDED, emptyMap()))
        prefetch.reset(0)

        val got = java.io.ByteArrayOutputStream()
        val buf = ByteArray(777)
        while (true) {
            val n = prefetch.read(buf, 0, buf.size)
            if (n == -1) break
            got.write(buf, 0, n)
        }
        reader.close()

        assertTrue("经预读缓冲读出的字节必须与响应体完全一致", got.toByteArray().contentEquals(body))
        assertEquals("10KB / 1KB 块 = 10 次填充", 10, fills.size)
        assertEquals(body.size, fills.sum())
        assertTrue(fills.all { it == 1024 })
    }
}
