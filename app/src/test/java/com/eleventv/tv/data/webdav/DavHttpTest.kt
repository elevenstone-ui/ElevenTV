package com.eleventv.tv.data.webdav

import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test

/**
 * 用本机回环起一个假服务器，验证 [DavHttp] 真的把 `PROPFIND` 发出去了、并且能把
 * 三种响应体（Content-Length / chunked / 空）读完整。
 *
 * 之所以必须测这一层：安卓的 `HttpURLConnection` 对非标准方法是硬白名单，
 * `PROPFIND` 会在**发出前**就抛 `ProtocolException`。这类问题在单元测试里
 * 看不见（JVM 的 HttpURLConnection 不拦），只靠真机才会暴露一次——所以把
 * 「方法真的到达了服务端」变成一条断言。
 */
class DavHttpTest {

    @Test
    fun `PROPFIND 请求行与方法能到达服务端`() {
        var captured = ""
        val port = serve(
            response = "HTTP/1.1 207 Multi-Status\r\n" +
                "Content-Type: application/xml\r\n" +
                "Content-Length: 5\r\n\r\n" +
                "hello",
            capture = { captured = it },
        )

        val resp = DavHttp.exchange(
            url = "http://127.0.0.1:$port/media/Movie",
            method = "PROPFIND",
            body = "<d:propfind/>".toByteArray(),
            headers = mapOf("Depth" to "1", "Authorization" to "Basic eA=="),
            connectTimeoutMs = 2_000,
            readTimeoutMs = 2_000,
        )

        assertEquals(207, resp.code)
        assertEquals("hello", String(resp.body))
        assertTrue("请求行里没有 PROPFIND：$captured", captured.startsWith("PROPFIND /media/Movie HTTP/1.1"))
        assertTrue("Depth 头没发出去", captured.contains("Depth: 1"))
        assertTrue("Authorization 头没发出去", captured.contains("Authorization: Basic eA=="))
        // Content-Length 必须与 body 字节数一致，否则服务端会一直等剩下的字节
        assertTrue("Content-Length 与实际 body 不符", captured.contains("Content-Length: 13"))
        // 旧实现每请求都发 Connection: close，扫描目录树等于每目录重建 TCP（HTTPS 还要重握手）
        assertFalse("不应主动关闭连接，否则无法复用", captured.contains("Connection: close"))
    }

    @Test
    fun `chunked 响应体按块拼接`() {
        val port = serve(
            // 故意把标签拆在两块里，模拟真实服务器按缓冲切包
            response = "HTTP/1.1 207 Multi-Status\r\nTransfer-Encoding: chunked\r\n\r\n" +
                "5\r\n<d:pr\r\n" +
                "7\r\nopfind>\r\n" +
                "0\r\n\r\n",
        )

        val resp = DavHttp.exchange("http://127.0.0.1:$port/", "PROPFIND", ByteArray(0), emptyMap(), 2_000, 2_000)

        assertEquals(207, resp.code)
        assertEquals("<d:propfind>", String(resp.body))
    }

    @Test
    fun `没有响应体时不会卡住等待`() {
        val port = serve("HTTP/1.1 204 No Content\r\n\r\n")

        val resp = DavHttp.exchange("http://127.0.0.1:$port/", "PROPFIND", ByteArray(0), emptyMap(), 2_000, 2_000)

        assertEquals(204, resp.code)
        assertEquals(0, resp.body.size)
    }

    /**
     * 连续两次 PROPFIND 必须复用同一条 TCP 连接。
     *
     * 这是「WebDAV 每目录新建连接」优化能否成立的核心断言：假服务器只 accept 一次，
     * 若第二次请求另开连接，就会卡在没人应答的 backlog 里并最终超时。
     */
    @Test
    fun `连续 PROPFIND 复用同一条 TCP 连接`() {
        val accepts = AtomicInteger()
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        thread(isDaemon = true) {
            runCatching {
                server.accept().use { socket ->
                    accepts.incrementAndGet()
                    socket.soTimeout = 5_000
                    val input = socket.getInputStream()
                    val out = socket.getOutputStream()
                    repeat(2) {
                        readHead(input)
                        // 请求体为空，readHead 读到 \r\n\r\n 即已消费完整个请求
                        out.write(
                            "HTTP/1.1 207 Multi-Status\r\nContent-Length: 2\r\n\r\nok"
                                .toByteArray(Charsets.ISO_8859_1),
                        )
                        out.flush()
                    }
                }
            }
            runCatching { server.close() }
        }

        repeat(2) {
            val resp = DavHttp.exchange(
                url = "http://127.0.0.1:$port/media/",
                method = "PROPFIND",
                body = ByteArray(0),
                headers = emptyMap(),
                connectTimeoutMs = 2_000,
                readTimeoutMs = 2_000,
            )
            assertEquals(207, resp.code)
            assertEquals("ok", String(resp.body))
        }
        assertEquals("两次请求应复用同一条连接，实际 accept 次数不对", 1, accepts.get())
    }

    @Test
    fun `等待响应时被中断会立刻取消请求`() {
        // 2.2.20：DavHttp 改成 enqueue + CountDownLatch，线程被中断（runInterruptible 取消）
        // 就 call.cancel() 立刻返回；旧实现 execute() 必须等满 readTimeout 才肯退出。
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val accepted = java.util.concurrent.CountDownLatch(1)
        thread(isDaemon = true) {
            runCatching {
                server.accept().use {
                    accepted.countDown()
                    Thread.sleep(5_000)
                }
            }
            runCatching { server.close() }
        }
        var error: Throwable? = null
        val done = java.util.concurrent.CountDownLatch(1)
        val worker = thread(isDaemon = true) {
            try {
                DavHttp.exchange(
                    url = "http://127.0.0.1:${server.localPort}/media/",
                    method = "PROPFIND",
                    body = ByteArray(0),
                    headers = emptyMap(),
                    connectTimeoutMs = 2_000,
                    readTimeoutMs = 30_000,
                )
            } catch (e: Throwable) {
                error = e
            } finally {
                done.countDown()
            }
        }
        assertTrue("服务端应已建立连接", accepted.await(3, java.util.concurrent.TimeUnit.SECONDS))
        worker.interrupt()
        assertTrue(
            "中断后应立刻返回，而不是等 readTimeout(30s)",
            done.await(2, java.util.concurrent.TimeUnit.SECONDS),
        )
        assertTrue("应抛取消类异常（InterruptedIOException）", error is java.io.InterruptedIOException)
    }

    @Test
    fun `runInterruptible 下取消协程会打断在途请求`() = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val accepted = java.util.concurrent.CountDownLatch(1)
        thread(isDaemon = true) {
            runCatching {
                server.accept().use {
                    accepted.countDown()
                    Thread.sleep(5_000)
                }
            }
            runCatching { server.close() }
        }
        val job = launch(Dispatchers.IO) {
            runInterruptible {
                runCatching {
                    DavHttp.exchange(
                        url = "http://127.0.0.1:${server.localPort}/media/",
                        method = "PROPFIND",
                        body = ByteArray(0),
                        headers = emptyMap(),
                        connectTimeoutMs = 2_000,
                        readTimeoutMs = 30_000,
                    )
                }
            }
        }
        assertTrue("服务端应已建立连接", accepted.await(3, java.util.concurrent.TimeUnit.SECONDS))
        withTimeout(2_000) {
            job.cancel()
            job.join()
        }
        assertTrue("取消后协程应已结束", job.isCancelled)
    }

    // ---- 2.2.35 / M3：客户端缓存 + 流式响应 ----

    @Test
    fun `exchangeStream 流式回调拿到状态码 小写响应头与响应体`() {
        val port = serve(
            response = "HTTP/1.1 207 Multi-Status\r\n" +
                "Content-Type: application/xml\r\n" +
                "X-Demo: 42\r\n" +
                "Content-Length: 5\r\n\r\n" +
                "hello",
        )
        var seenCode = -1
        var seenHeaders: Map<String, String> = emptyMap()
        val text = DavHttp.exchangeStream(
            url = "http://127.0.0.1:$port/media/",
            method = "PROPFIND",
            body = "<d:propfind/>".toByteArray(),
            headers = mapOf("Depth" to "1"),
            connectTimeoutMs = 2_000,
            readTimeoutMs = 2_000,
        ) { code, headers, stream ->
            seenCode = code
            seenHeaders = headers
            String(stream.readBytes())
        }

        assertEquals(207, seenCode)
        assertEquals("42", seenHeaders["x-demo"])
        assertTrue("响应头名应统一小写", seenHeaders.containsKey("content-length"))
        assertEquals("hello", text)
    }

    @Test
    fun `exchangeStream Content-Length 超限在回调前就抛错`() {
        val port = serve(response = "HTTP/1.1 207 Multi-Status\r\nContent-Length: 5\r\n\r\nhello")
        var called = false
        val err = runCatching {
            DavHttp.exchangeStream(
                url = "http://127.0.0.1:$port/",
                method = "PROPFIND",
                body = ByteArray(0),
                headers = emptyMap(),
                connectTimeoutMs = 2_000,
                readTimeoutMs = 2_000,
                maxBodyBytes = 4,
            ) { _, _, stream ->
                called = true
                stream.readBytes()
            }
        }.exceptionOrNull()

        assertFalse("声明长度已超限时不该再进回调", called)
        assertTrue("应抛 IOException，实际 $err", err is java.io.IOException)
        assertTrue("报错应说明响应体过大：${err?.message}", err?.message.orEmpty().contains("响应体过大"))
    }

    @Test
    fun `exchangeStream chunked 超过上限在读流时抛错`() {
        val port = serve(
            response = "HTTP/1.1 207 Multi-Status\r\nTransfer-Encoding: chunked\r\n\r\n" +
                "a\r\n0123456789\r\n0\r\n\r\n",
        )
        val err = runCatching {
            DavHttp.exchangeStream(
                url = "http://127.0.0.1:$port/",
                method = "PROPFIND",
                body = ByteArray(0),
                headers = emptyMap(),
                connectTimeoutMs = 2_000,
                readTimeoutMs = 2_000,
                maxBodyBytes = 4,
            ) { _, _, stream -> String(stream.readBytes()) }
        }.exceptionOrNull()

        assertTrue("应抛 IOException，实际 $err", err is java.io.IOException)
        assertTrue("报错应说明响应体过大：${err?.message}", err?.message.orEmpty().contains("响应体过大"))
    }

    @Test
    fun `exchangeStream 上限内 chunked 正常读完`() {
        val port = serve(
            response = "HTTP/1.1 207 Multi-Status\r\nTransfer-Encoding: chunked\r\n\r\n" +
                "3\r\n<a/\r\n2\r\nb>\r\n0\r\n\r\n",
        )
        val text = DavHttp.exchangeStream(
            url = "http://127.0.0.1:$port/",
            method = "PROPFIND",
            body = ByteArray(0),
            headers = emptyMap(),
            connectTimeoutMs = 2_000,
            readTimeoutMs = 2_000,
            maxBodyBytes = 16,
        ) { _, _, stream -> String(stream.readBytes()) }

        assertEquals("<a/b>", text)
    }

    @Test
    fun `exchangeStream 等待响应时被中断同样立刻取消`() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val accepted = java.util.concurrent.CountDownLatch(1)
        thread(isDaemon = true) {
            runCatching {
                server.accept().use {
                    accepted.countDown()
                    Thread.sleep(5_000)
                }
            }
            runCatching { server.close() }
        }
        var error: Throwable? = null
        val done = java.util.concurrent.CountDownLatch(1)
        val worker = thread(isDaemon = true) {
            try {
                DavHttp.exchangeStream(
                    url = "http://127.0.0.1:${server.localPort}/media/",
                    method = "PROPFIND",
                    body = ByteArray(0),
                    headers = emptyMap(),
                    connectTimeoutMs = 2_000,
                    readTimeoutMs = 30_000,
                ) { _, _, stream -> stream.readBytes() }
            } catch (e: Throwable) {
                error = e
            } finally {
                done.countDown()
            }
        }
        assertTrue("服务端应已建立连接", accepted.await(3, java.util.concurrent.TimeUnit.SECONDS))
        worker.interrupt()
        assertTrue(
            "中断后应立刻返回，而不是等 readTimeout(30s)",
            done.await(2, java.util.concurrent.TimeUnit.SECONDS),
        )
        assertTrue("应抛取消类异常（InterruptedIOException）", error is java.io.InterruptedIOException)
    }

    @Test
    fun `请求客户端按指纹与超时缓存复用`() {
        val pin = "a".repeat(64)
        val baseBefore = DavHttp.cachedClientCountForTest()

        // 用不会与其它用例冲突的超时值，断言「缓存新增条数」而不是绝对条数
        val e1 = DavHttp.exchangeClient(null, 1_234, 2_345)
        val e2 = DavHttp.exchangeClient(null, 1_234, 2_345)
        assertSame("同 (pin, 超时) 应复用同一 exchange 客户端", e1, e2)
        assertEquals(baseBefore + 1, DavHttp.cachedClientCountForTest())

        val e3 = DavHttp.exchangeClient(null, 1_234, 2_346)
        assertNotSame("read 超时不同应各建一份", e1, e3)
        assertEquals(baseBefore + 2, DavHttp.cachedClientCountForTest())

        val pinned = DavHttp.exchangeClient(pin, 1_234, 2_345)
        assertNotSame("指纹不同不能共用客户端", e1, pinned)
        assertSame(pinned, DavHttp.exchangeClient(pin, 1_234, 2_345))
        assertEquals(baseBefore + 3, DavHttp.cachedClientCountForTest())

        val p1 = DavHttp.playbackClient(pin, 1_234, 2_345)
        val p2 = DavHttp.playbackClient(pin, 1_234, 2_345)
        assertSame("同参数 playback 客户端复用", p1, p2)
        assertNotSame("播放与 exchange 规则不同，不能共用实例", pinned, p1)
        assertEquals(baseBefore + 4, DavHttp.cachedClientCountForTest())
    }

    /** 起一个只应答一次的假 HTTP 服务器，返回端口 */
    private fun serve(response: String, capture: (String) -> Unit = {}): Int {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            runCatching {
                server.accept().use { socket ->
                    socket.soTimeout = 3_000
                    capture(readHead(socket.getInputStream()))
                    socket.getOutputStream().apply {
                        write(response.toByteArray(Charsets.ISO_8859_1))
                        flush()
                    }
                }
            }
            runCatching { server.close() }
        }
        return server.localPort
    }

    private fun readHead(input: InputStream): String {
        val sb = StringBuilder()
        while (!sb.endsWith("\r\n\r\n")) {
            val c = input.read()
            if (c == -1) break
            sb.append(c.toChar())
        }
        return sb.toString()
    }
}
