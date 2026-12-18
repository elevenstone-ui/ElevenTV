package com.eleventv.tv.data.webdav

import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.model.StorageProtocol
import org.kxml2.io.KXmlParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * `WebDavStorage.list()` 走流式 PROPFIND（2.2.35 / M3）的端到端单测：
 * 用本机回环假服务器返回真实 multistatus XML，验证「回调内边收边解析」的路径与旧的
 * 整包解析结果一致，状态码 / 重定向分流也没有被改写坏。
 */
class WebDavStreamListTest {

    private fun server(port: Int, basePath: String = "media") = SmbServer(
        id = "t",
        name = "t",
        host = "127.0.0.1",
        port = port,
        share = "",
        protocol = StorageProtocol.WEBDAV,
        basePath = basePath,
    )

    @Test
    fun `list 流式解析返回子项并排除目录自身`() {
        val port = serve(
            listOf(
                "HTTP/1.1 207 Multi-Status\r\n" +
                    "Content-Type: application/xml\r\n" +
                    "Content-Length: ${MULTISTATUS.toByteArray().size}\r\n\r\n" +
                    MULTISTATUS,
            ),
        )
        val entries = dav(port).use { it.list("TV") }

        assertEquals(listOf("ShowA", "S01E01.mkv"), entries.map { it.name })
        val dir = entries.first { it.name == "ShowA" }
        assertTrue("collection 应识别为目录", dir.isDirectory)
        assertTrue("getlastmodified 应解析成功：${dir.modifiedAt}", dir.modifiedAt > 0)
        val file = entries.first { it.name == "S01E01.mkv" }
        assertFalse("无 collection 应为文件", file.isDirectory)
        assertEquals(12345L, file.sizeBytes)
        assertTrue("creationdate 应解析成功：${file.createdAt}", file.createdAt > 0)
    }

    @Test
    fun `list 404 不重试并按 notFound 抛错`() {
        val port = serve(listOf("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"))
        val err = runCatching {
            dav(port).use { it.list("TV") }
        }.exceptionOrNull()

        assertTrue("应抛 DavException，实际 $err", err is DavException)
        val dav = err as DavException
        assertTrue("404 应标 notFound", dav.notFound)
        assertFalse("404 不应被当成可重试故障", dav.retryable)
    }

    @Test
    fun `list 跟随同主机重定向后仍流式解析`() {
        val moved = MULTISTATUS.replace("/media/TV", "/media/TV2")
        val port = serve(
            listOf(
                "HTTP/1.1 301 Moved Permanently\r\n" +
                    "Location: /media/TV2\r\n" +
                    "Content-Length: 0\r\n" +
                    "Connection: close\r\n\r\n",
                "HTTP/1.1 207 Multi-Status\r\n" +
                    "Content-Type: application/xml\r\n" +
                    "Content-Length: ${moved.toByteArray().size}\r\n\r\n" +
                    moved,
            ),
        )
        val entries = dav(port).use { it.list("TV") }

        assertEquals(listOf("ShowA", "S01E01.mkv"), entries.map { it.name })
    }

    /** 被测对象：注入 kxml2 解析器（生产默认用 android.util.Xml） */
    private fun dav(port: Int) = WebDavStorage(
        server = server(port),
        newXmlParser = { KXmlParser() },
    )

    /** 起一个按顺序应答 [responses] 的假 HTTP 服务器（每个响应一条连接），返回端口 */
    private fun serve(responses: List<String>): Int {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            runCatching {
                for (response in responses) {
                    server.accept().use { socket ->
                        socket.soTimeout = 3_000
                        readHead(socket.getInputStream())
                        socket.getOutputStream().apply {
                            write(response.toByteArray(Charsets.ISO_8859_1))
                            flush()
                        }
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

    private companion object {
        val MULTISTATUS = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/media/TV/</d:href>
                <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/media/TV/ShowA/</d:href>
                <d:propstat><d:prop>
                  <d:resourcetype><d:collection/></d:resourcetype>
                  <d:getlastmodified>Thu, 17 Dec 2026 10:00:00 GMT</d:getlastmodified>
                </d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/media/TV/ShowA/S01E01.mkv</d:href>
                <d:propstat><d:prop>
                  <d:resourcetype/>
                  <d:getcontentlength>12345</d:getcontentlength>
                  <d:creationdate>2026-12-17T10:00:00Z</d:creationdate>
                </d:prop></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()
    }
}
